package do_.linux.lindo

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import coil3.disk.directory
import do_.linux.lindo.core.connect.ScreenTrackEngine
import do_.linux.lindo.core.connect.UserPresenceService
import do_.linux.lindo.core.copy.DebugPreviewScene
import do_.linux.lindo.core.copy.LinDoMessagesCopy
import do_.linux.lindo.core.copy.LinDoNetworkCopy
import do_.linux.lindo.core.diagnostics.DiagnosticCategory
import do_.linux.lindo.core.diagnostics.LinDoDiagnosticLogger
import do_.linux.lindo.core.network.AccountSessionGate
import do_.linux.lindo.core.network.ActiveCallDeadlineContext
import do_.linux.lindo.core.network.AndroidForumRead
import do_.linux.lindo.core.network.AndroidVerificationEnginePolicy
import do_.linux.lindo.core.network.AndroidVerificationTarget
import do_.linux.lindo.core.network.AndroidWebViewBridgeContract
import do_.linux.lindo.core.network.AuthenticatedUserProfile
import do_.linux.lindo.core.network.BridgeCallDiagSink
import do_.linux.lindo.core.network.CF_MITIGATED_CHALLENGE_PREFIX
import do_.linux.lindo.core.network.CallDeadline
import do_.linux.lindo.core.network.CfClearanceAuthority
import do_.linux.lindo.core.network.CookieSentinel
import do_.linux.lindo.core.network.EchRoutingPolicy
import do_.linux.lindo.core.network.ForegroundChallenge429Action
import do_.linux.lindo.core.network.ForumConnectionStage
import do_.linux.lindo.core.network.LinuxDoRepository
import do_.linux.lindo.core.network.NetworkPolicyEngine
import do_.linux.lindo.core.network.NetworkRecoveryPolicy
import do_.linux.lindo.core.network.PlatformMediaPicker
import do_.linux.lindo.core.network.QrLoginManager
import do_.linux.lindo.core.network.SavedAccounts
import do_.linux.lindo.core.network.SmartDohDns
import do_.linux.lindo.core.network.UserApiKeyAuthManager
import do_.linux.lindo.core.network.VerifyJoin
import do_.linux.lindo.core.network.VerifyPresentation
import do_.linux.lindo.core.network.WebPagePurpose
import do_.linux.lindo.core.network.formEntries
import do_.linux.lindo.core.network.looksLikeCloudflareChallenge
import do_.linux.lindo.core.network.sessionCookiesForRestore
import do_.linux.lindo.core.network.webPagePurpose
import do_.linux.lindo.core.site.LinuxDoSiteRules
import do_.linux.lindo.core.update.AppUpdateManager
import do_.linux.lindo.ech.EchGatewayManager
import do_.linux.lindo.gecko.AndroidGeckoWebModal
import do_.linux.lindo.gecko.GeckoBridgeEngine
import do_.linux.lindo.gecko.GeckoCookieSnapshot
import do_.linux.lindo.gecko.GeckoCookieStore
import do_.linux.lindo.gecko.GeckoRuntimeHost
import do_.linux.lindo.ui.AppAppearance
import do_.linux.lindo.ui.BackNavigationBridge
import do_.linux.lindo.ui.BrandThemeOption
import do_.linux.lindo.ui.LinDoApp
import do_.linux.lindo.ui.LinDoIconBackground
import do_.linux.lindo.ui.LinDoMascotGallery
import do_.linux.lindo.ui.LinDoReadRegressionPreview
import do_.linux.lindo.ui.LinDoWelcomeScreen
import do_.linux.lindo.ui.LocalLinDoDarkTheme
import do_.linux.lindo.ui.LocalPalette
import do_.linux.lindo.ui.PlatformQrScanner
import do_.linux.lindo.ui.PlatformRichMediaBridge
import do_.linux.lindo.ui.PlatformSessionRecovery
import do_.linux.lindo.ui.PlatformWebLoginHost
import do_.linux.lindo.ui.VerificationDialogResult
import do_.linux.lindo.ui.buildLinDoPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.mozilla.geckoview.GeckoSession
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private fun getAllCookieValues(rawCookieHeader: String?, targetName: String): List<String> {
    if (rawCookieHeader.isNullOrBlank()) return emptyList()
    val values = mutableListOf<String>()
    rawCookieHeader.split(';').forEach { segment ->
        val trimmed = segment.trim()
        val eq = trimmed.indexOf('=')
        if (eq > 0) {
            val name = trimmed.substring(0, eq).trim()
            if (name == targetName) {
                trimmed.substring(eq + 1).trim().takeIf { it.isNotEmpty() }?.let { values += it }
            }
        }
    }
    return values
}

private fun getCookieValue(rawCookieHeader: String?, targetName: String): String? =
    getAllCookieValues(rawCookieHeader, targetName).lastOrNull()

private fun hasCookieNamed(rawCookieHeader: String?, targetName: String): Boolean {
    val v = getCookieValue(rawCookieHeader, targetName) ?: return false
    return !(targetName == "_t" && v == "demo_session_token")
}

private fun csrfOwnerTag(rawCookieHeader: String?): String {
    val t = getCookieValue(rawCookieHeader, "_t")?.takeUnless { it == "demo_session_token" }.orEmpty()
    val fs = getCookieValue(rawCookieHeader, "_forum_session").orEmpty()
    return if (t.isEmpty() && fs.isEmpty()) "" else "${t.hashCode()}_${t.length}_${fs.hashCode()}_${fs.length}"
}

class MainActivity : ComponentActivity() {
    companion object {
        @Volatile
        internal var activeInstance: MainActivity? = null

        @Volatile
        internal var activeModalSession: GeckoSession? = null

        @Volatile
        internal var activeModalUrl: String = ""

        @Volatile
        internal var activeModalTitle: String = ""

        internal fun clearActiveModalSession(session: GeckoSession) {
            if (activeModalSession === session) {
                activeModalSession = null
                activeModalUrl = ""
                activeModalTitle = ""
            }
        }

        private val modalSessionNonceCounter = AtomicLong(1L)

        internal fun nextModalSessionNonce(): Long = modalSessionNonceCounter.getAndIncrement()
        internal fun currentModalSessionNonceForTest(): Long = modalSessionNonceCounter.get() - 1L

        internal fun isBridgeReadyForTest(): Boolean = GeckoBridgeEngine.isReadyNow()
        internal fun currentBridgeGenerationForTest(): Long = GeckoBridgeEngine.bridgeGeneration

        internal suspend fun sanitizeStaleClearanceCookiesBeforeVerify(
            forcePurge: Boolean = false
        ): AndroidVerificationEnginePolicy.ClearanceHygieneReport =
            GeckoCookieStore.sanitizeStaleClearanceBeforeVerify(forcePurge = forcePurge)
    }

    private var debugPreviewGeneration by mutableStateOf(0)

    internal val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val verificationTarget = AndroidVerificationTarget()
    @Volatile private var verificationPage: Pair<Long, String>? = null
    private var lastCompletedVerificationWindow = 0L
    private var passedWebSession: Long? = null
    private val iconManager by lazy { AndroidAppIconManager(this) }

    private val prefs by lazy {
        KeystorePreferences(this)
    }

    private val consecutiveBridgeFailures = AtomicInteger(0)
    @Volatile
    private var pendingTransportRecycleOnNextUse: Boolean = false
    @Volatile
    internal var lastVerifyCookieSyncJob: Job? = null
    private val replySessionTrace = ReplySessionTrace()

    internal suspend fun awaitVerifyCompletionCookieSync(timeoutMs: Long = 2_500L) {
        val job = lastVerifyCookieSyncJob ?: return
        if (job.isActive) {
            withTimeoutOrNull(timeoutMs) { job.join() }
        }
    }

    private suspend fun awaitReplySessionSync(request: String, deadline: CallDeadline?): Boolean {
        var job = lastVerifyCookieSyncJob ?: return true
        if (job.isCompleted) return true
        LinDoDiagnosticLogger.info(DiagnosticCategory.AUTH, "ReplySession", "Waiting for cookie sync (request=$request)")
        val budget = deadline ?: CallDeadline.forRequest(isRead = false, isBackground = false)
        return withTimeoutOrNull(budget.remainingMs()) {
            while (!job.isCompleted) {
                job.join()
                job = lastVerifyCookieSyncJob ?: break
            }
            true
        } ?: false
    }

    // 控制同源 GeckoView 并发槽位（对齐真实浏览器节流节奏，防止多路并发 fetch 触发 Cloudflare 瞬时突发挑战或挤占同源连接池）：
    // - 前台交互请求专享 3 路并发槽位，后台静默预取/曝光上报隔离在独立 2 路槽位；
    // - 同源二进制图片桥接收敛为 4+2+2=8 路，确保帖子配图/表情不会饿死同源 API/发帖请求。
    private val bridgeForegroundHttpSemaphore = Semaphore(3)
    private val bridgeBackgroundHttpSemaphore = Semaphore(2)
    private val bridgeEmojiSemaphore = Semaphore(4)
    private val bridgeAvatarSemaphore = Semaphore(2)
    private val bridgeMediaSemaphore = Semaphore(2)

    private var pendingQrImageCallback: ((Result<String>) -> Unit)? = null

    private val qrImagePickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        val callback = pendingQrImageCallback
        pendingQrImageCallback = null
        if (callback == null || uri == null) return@registerForActivityResult
        activityScope.launch(Dispatchers.IO) {
            val decoded = runCatching {
                AndroidQrDecoder.decodeFromImageUri(applicationContext, uri)
            }.getOrNull()
            withContext(Dispatchers.Main) {
                if (decoded != null) {
                    callback(Result.success(decoded))
                } else {
                    callback(Result.failure(IllegalStateException("未能从图片中识别到有效二维码")))
                }
            }
        }
    }

    private var connectivityCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var activeValidatedNetworkHandle: Long = 0L
    @Volatile
    private var activeTransportSignature: String = ""
    @Volatile
    private var hadNetworkInterruption: Boolean = false
    @Volatile
    private var lastNetworkRestoreNotifyAtMs: Long = 0L
    @Volatile
    private var trailingNetworkRestoreJob: Job? = null
    @Volatile
    private var networkChangeDebounceJob: Job? = null
    @Volatile
    private var physicalUplinkDebounceJob: Job? = null
    @Volatile
    private var lastCommittedEffectiveNetSig: String = ""
    @Volatile
    private var lastCommittedPhysicalTransports: String = ""
    @Volatile
    private var pendingVpnRouteFlipped: Boolean = false
    @Volatile
    private var pauseBridgeJob: Job? = null
    @Volatile
    private var lastPausedAtEpochMs: Long = 0L
    private var pendingMediaPickCallback: ((fileName: String, mimeType: String, bytes: ByteArray) -> Unit)? = null
    private var pendingMultiMediaPickCallback: ((List<do_.linux.lindo.ui.PickedMediaFile>) -> Unit)? = null
    private var pendingLogExportContent: String? = null
    private var pendingLogExportCallback: ((Boolean, String) -> Unit)? = null
    private var pendingApkInstall: Pair<java.io.File, String>? = null

    private fun extractSigningDigests(pkg: android.content.pm.PackageInfo?): Set<String> {
        if (pkg == null) return emptySet()
        val rawSigs = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val info = pkg.signingInfo
            when {
                info == null -> emptyArray()
                info.hasMultipleSigners() -> info.apkContentsSigners
                else -> info.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION")
            pkg.signatures
        } ?: emptyArray()
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return rawSigs.mapNotNull { sig ->
            runCatching {
                md.reset()
                md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
            }.getOrNull()
        }.toSet()
    }

    private fun hasCompatibleApkSignature(apkFile: java.io.File): Boolean = runCatching {
        val installedPkg = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(
                packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(
                    android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES.toLong()
                )
            )
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.GET_SIGNATURES)
        }

        val archivePkg = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                android.content.pm.PackageManager.PackageInfoFlags.of(
                    android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES.toLong()
                )
            )
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(apkFile.absolutePath, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(apkFile.absolutePath, android.content.pm.PackageManager.GET_SIGNATURES)
        }

        val installedDigests = extractSigningDigests(installedPkg)
        val archiveDigests = extractSigningDigests(archivePkg)
        if (installedDigests.isEmpty() || archiveDigests.isEmpty()) {
            true
        } else {
            installedDigests.intersect(archiveDigests).isNotEmpty()
        }
    }.getOrDefault(true)

    private fun saveApkToSystemDownloads(apkFile: java.io.File): Boolean = runCatching {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return@runCatching false
        val resolver = applicationContext.contentResolver
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, apkFile.name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive")
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return@runCatching false
        try {
            resolver.openOutputStream(uri)?.use { out ->
                apkFile.inputStream().use { input -> input.copyTo(out) }
                out.flush()
            } ?: return@runCatching false
            val done = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)
            true
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            false
        }
    }.getOrDefault(false)

    private fun launchApkViewInstaller(apkFile: java.io.File) {
        val apkUri = androidx.core.content.FileProvider.getUriForFile(
            applicationContext,
            "${applicationContext.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val host = activeInstance
        if (host != null && !host.isFinishing && !host.isDestroyed) {
            host.startActivity(installIntent)
        } else {
            applicationContext.startActivity(installIntent)
        }
    }

    private fun tryResumePendingApkInstall() {
        val (pendingApk, expected) = pendingApkInstall ?: return
        if (!pendingApk.exists()) {
            pendingApkInstall = null
            return
        }
        val allowed = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            packageManager.canRequestPackageInstalls()
        } else {
            true
        }
        if (allowed) {
            pendingApkInstall = null
            activityScope.launch {
                val valid = withContext(Dispatchers.IO) { runCatching { AppUpdateManager.cachedFileMatches(pendingApk, expected) }.getOrDefault(false) }
                if (valid) runCatching { launchApkViewInstaller(pendingApk) }
                else android.widget.Toast.makeText(applicationContext, "安装包校验失败，请重新下载", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    private val unknownAppSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        tryResumePendingApkInstall()
    }

    private val logExportDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        val content = pendingLogExportContent
        val cb = pendingLogExportCallback
        pendingLogExportContent = null
        pendingLogExportCallback = null
        if (cb == null) return@registerForActivityResult
        if (uri == null || content == null) {
            cb(false, LinDoMessagesCopy.EXPORT_CANCELLED.text)
            return@registerForActivityResult
        }
        activityScope.launch(Dispatchers.IO) {
            val result = runCatching {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                    out.flush()
                } ?: error(LinDoMessagesCopy.CANNOT_WRITE_TARGET_FILE.text)
            }
            withContext(Dispatchers.Main) {
                if (result.isSuccess) {
                    LinDoDiagnosticLogger.info(
                        DiagnosticCategory.SYSTEM,
                        "LogExport",
                        "Exported diagnostic report via SAF (${content.length} chars)"
                    )
                    cb(true, LinDoMessagesCopy.EXPORT_SUCCESS_ANDROID.text)
                } else {
                    cb(
                        false,
                        LinDoMessagesCopy.EXPORT_FAILED_REASON.format(
                            result.exceptionOrNull()?.message ?: LinDoMessagesCopy.WRITE_ERROR_SHORT.text
                        )
                    )
                }
            }
        }
    }

    private val multiMediaPickerLauncher = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris: List<Uri> ->
        val callback = pendingMultiMediaPickCallback
        pendingMultiMediaPickCallback = null
        if (uris.isEmpty() || callback == null) return@registerForActivityResult
        activityScope.launch(Dispatchers.IO) {
            val maxUploadBytes = 20L * 1024L * 1024L
            val picked = mutableListOf<do_.linux.lindo.ui.PickedMediaFile>()
            for ((idx, uri) in uris.take(9).withIndex()) {
                val item = runCatching {
                    val cr = contentResolver
                    val mime = cr.getType(uri) ?: "image/png"
                    var displayName = "upload_${System.currentTimeMillis()}_$idx.png"
                    var reportedSize = -1L
                    cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                                cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                            }
                            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                                reportedSize = cursor.getLong(sizeIdx)
                            }
                        }
                    }
                    if (reportedSize > maxUploadBytes) return@runCatching null
                    val bytes = cr.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > maxUploadBytes) return@use null
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    } ?: return@runCatching null
                    if (bytes.isEmpty()) null else do_.linux.lindo.ui.PickedMediaFile(displayName, mime, bytes)
                }.getOrNull()
                if (item != null) picked += item
            }
            if (picked.isNotEmpty()) {
                withContext(Dispatchers.Main) { callback(picked) }
            }
        }
    }

    private val mediaPickerLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        val callback = pendingMediaPickCallback
        pendingMediaPickCallback = null
        if (uri == null || callback == null) return@registerForActivityResult
        activityScope.launch(Dispatchers.IO) {
            val maxUploadBytes = 20L * 1024L * 1024L
            var oversize = false
            val readResult = runCatching {
                val cr = contentResolver
                val mime = cr.getType(uri) ?: "image/png"
                var displayName = "upload_${System.currentTimeMillis()}"
                var reportedSize = -1L
                cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                            val name = cursor.getString(nameIdx)
                            if (!name.isNullOrBlank()) displayName = name
                        }
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            reportedSize = cursor.getLong(sizeIdx)
                        }
                    }
                }
                if (reportedSize > maxUploadBytes) {
                    oversize = true
                    return@runCatching Triple(displayName, mime, ByteArray(0))
                }
                val bytes = cr.openInputStream(uri)?.use { input ->
                    val out = java.io.ByteArrayOutputStream(
                        if (reportedSize in 1..maxUploadBytes) reportedSize.toInt() else 64 * 1024
                    )
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxUploadBytes) {
                            oversize = true
                            return@use ByteArray(0)
                        }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                } ?: ByteArray(0)
                Triple(displayName, mime, bytes)
            }
            withContext(Dispatchers.Main) {
                when {
                    oversize -> {
                        android.widget.Toast.makeText(
                            this@MainActivity,
                            LinDoMessagesCopy.ATTACHMENT_OVER_20MB.text,
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                    readResult.isSuccess && readResult.getOrNull()?.third?.isNotEmpty() == true -> {
                        val (displayName, mime, bytes) = readResult.getOrThrow()
                        callback(displayName, mime, bytes)
                    }
                    else -> {
                        android.widget.Toast.makeText(
                            this@MainActivity,
                            LinDoMessagesCopy.CANNOT_READ_ATTACHMENT.text,
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    // Store only _rt presence and non-secret metadata, never cookie values.
    private val rtObserveLock = Any()
    private var lastRtPresent: Boolean? = null
    private var lastRtStage = "none"
    private var lastRtSampleMs = 0L
    private var lastRtSession = -1L

    private fun observeRuntimeCookie(snapshot: GeckoCookieSnapshot, stage: String) {
        synchronized(rtObserveLock) {
            val now = android.os.SystemClock.elapsedRealtime()
            val profile = "gecko_default"
            val generation = UserApiKeyAuthManager.sessionGeneration
            val present = snapshot.hasValidCookie("_rt")
            val sameSession = generation == lastRtSession
            if (!sameSession || present != lastRtPresent || stage == "bootstrap_result") {
                val attrs = if (present) {
                    snapshot.entries
                        .filter { it.name == "_rt" }
                        .joinToString("|") { entry ->
                            val exp = entry.expirationDate?.let { it.toLong().toString() } ?: "session"
                            "expires=$exp,hostOnly=${entry.hostOnly},httpOnly=${entry.httpOnly}"
                        }
                        .ifEmpty { "unavailable" }
                } else {
                    "none"
                }
                LinDoDiagnosticLogger.info(
                    DiagnosticCategory.AUTH,
                    "RuntimeCookie",
                    "Browser observation (stage=$stage, present=$present, emptyHeader=${snapshot.rawHeader.isBlank()}, previous=${if (sameSession) lastRtStage else "none"}, previousPresent=${lastRtPresent.takeIf { sameSession }}, gapMs=${if (sameSession) now - lastRtSampleMs else 0}, profile=$profile, sessionGen=$generation, bridgeGen=${GeckoBridgeEngine.bridgeGeneration}, $attrs)"
                )
            }
            lastRtPresent = present
            lastRtStage = stage
            lastRtSampleMs = now
            lastRtSession = generation
        }
    }

    private fun sampleRuntimeCookie(stage: String) {
        activityScope.launch {
            runCatching { GeckoCookieStore.readSnapshot("https://linux.do/") }
                .onSuccess { observeRuntimeCookie(it, stage) }
        }
    }

    @Volatile
    private var lastObservedCookieSnapshot: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        val startupMs = android.os.SystemClock.elapsedRealtime()
        LinDoDiagnosticLogger.info(
            DiagnosticCategory.SYSTEM,
            "Startup",
            "Activity created (restored=${savedInstanceState != null}, deepLink=${intent?.data != null}, engine=geckoview)"
        )
        NetworkRecoveryPolicy.androidEnabled = true
        activeInstance = this
        UserApiKeyAuthManager.requireBrowserTransportOnly = true
        UserApiKeyAuthManager.platformHandlesChallengeAndRateLimit = true
        coil3.SingletonImageLoader.setSafe { context ->
            coil3.ImageLoader.Builder(context)
                .memoryCache {
                    coil3.memory.MemoryCache.Builder()
                        .maxSizePercent(context, 0.22)
                        .build()
                }
                .diskCache {
                    coil3.disk.DiskCache.Builder()
                        .directory(java.io.File(cacheDir, "lindo_image_cache"))
                        .maxSizeBytes(128L * 1024L * 1024L)
                        .build()
                }
                .components {
                    add(coil3.network.ktor3.KtorNetworkFetcherFactory(httpClient = { LinuxDoRepository.imageHttpClient }))
                    add(coil3.svg.SvgDecoder.Factory())
                    if (android.os.Build.VERSION.SDK_INT >= 28) add(coil3.gif.AnimatedImageDecoder.Factory())
                    else add(coil3.gif.GifDecoder.Factory())
                }
                .build()
        }
        val initialDark = runCatching { prefs.getBoolean("ui_dark_theme", false) }.getOrDefault(false)
        val initialBarStyle = if (initialDark) {
            SystemBarStyle.dark(Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        }
        enableEdgeToEdge(
            statusBarStyle = initialBarStyle,
            navigationBarStyle = initialBarStyle
        )
        super.onCreate(savedInstanceState)

        val isDebuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

        SmartDohDns.vpnOrProxyDetector = {
            EchGatewayManager.isUpstreamFakeIpDetected() ||
                runCatching {
                    val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    val activeNet = cm?.activeNetwork
                    val caps = activeNet?.let { cm.getNetworkCapabilities(it) }
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                }.getOrDefault(false)
        }
        val updatePrefs = prefs
        AppUpdateManager.lastPromptedRelease = updatePrefs.getString("last_prompted_release", "").orEmpty()
        AppUpdateManager.persistPromptedRelease = { release ->
            updatePrefs.edit().putString("last_prompted_release", release).apply()
        }
        AppUpdateManager.cacheDirProvider = { java.io.File(cacheDir, "updates") }
        activityScope.launch(Dispatchers.IO) {
            AppUpdateManager.cleanupObsoleteCache()
        }
        runCatching {
            val savedTrustedHosts = prefs.getString("trusted_ext_hosts_v1", "")
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            LinuxDoSiteRules.hydrateTrustedExternalHosts(savedTrustedHosts)
        }
        LinuxDoSiteRules.onPersistTrustedHosts = { hostSet ->
            runCatching {
                prefs.edit()
                    .putString("trusted_ext_hosts_v1", hostSet.take(200).joinToString(","))
                    .apply()
            }
        }
        AppUpdateManager.apkInstaller = { apkFile, expected ->
            runCatching {
                if (!hasCompatibleApkSignature(apkFile)) {
                    pendingApkInstall = null
                    val exported = saveApkToSystemDownloads(apkFile)
                    if (exported) {
                        error("当前旧版测试包签名不一致，无法直接覆盖。新安装包已保存至系统「下载」目录，请先卸载旧版再安装（后续版本均可直接升级）")
                    } else {
                        error("当前旧版测试包签名不一致，请先卸载旧版后再下载安装新版本（后续版本均可直接升级）")
                    }
                }
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                    !packageManager.canRequestPackageInstalls()
                ) {
                    pendingApkInstall = apkFile to expected
                    runOnUiThread {
                        android.widget.Toast.makeText(
                            applicationContext,
                            "请先允许安装未知应用，授权后将自动继续升级",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        val settingsIntent = Intent(
                            android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")
                        )
                        val host = activeInstance
                        if (host != null && !host.isFinishing && !host.isDestroyed) {
                            host.unknownAppSourcesLauncher.launch(settingsIntent)
                        } else {
                            settingsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            applicationContext.startActivity(settingsIntent)
                        }
                    }
                } else {
                    pendingApkInstall = null
                    launchApkViewInstaller(apkFile)
                }
            }
        }
        LinDoDiagnosticLogger.exportSaveHandler = { suggestedFileName, content, onResult ->
            runOnUiThread {
                try {
                    pendingLogExportContent = content
                    pendingLogExportCallback = onResult
                    logExportDocumentLauncher.launch(suggestedFileName)
                } catch (err: Throwable) {
                    pendingLogExportContent = null
                    pendingLogExportCallback = null
                    onResult(false, LinDoMessagesCopy.CANNOT_OPEN_FILE_PICKER.format(err.message ?: err::class.simpleName))
                }
            }
        }
        requestHighRefreshRateDisplay()
        var appIcon by mutableStateOf(iconManager.initialIcon())

        // 1. 注册待授权 RSA 私钥同步持久化钩子，并恢复持久化的登录状态与缓存会话
        UserApiKeyAuthManager.onPersistPendingKey = { pkB64, nonce ->
            runCatching {
                prefs.edit()
                    .putString("pending_rsa_priv_b64", pkB64)
                    .putString("pending_rsa_nonce", nonce)
                    .putLong("pending_rsa_created_at", UserApiKeyAuthManager.pendingAuthorizationCreatedAt())
                    .putString("client_id", UserApiKeyAuthManager.getClientId())
                    .commit()
            }
        }
        UserApiKeyAuthManager.onPersistQrClientId = { savedQrId ->
            runCatching { prefs.edit().putString("qr_client_id", savedQrId).apply() }
        }
        restoreSessionFromDisk()
        LinDoDiagnosticLogger.info(
            DiagnosticCategory.SYSTEM,
            "Startup",
            "Session restored (authorized=${UserApiKeyAuthManager.isAuthorized()}, elapsedMs=${android.os.SystemClock.elapsedRealtime() - startupMs})"
        )
        AppAppearance.appearance = prefs.getString("ui_appearance", null)
            ?: if (prefs.contains("ui_dark_theme")) {
                if (UserApiKeyAuthManager.uiDarkTheme) "dark" else "light"
            } else {
                "system"
            }
        AppAppearance.iconAppearance = appIcon.background.appearanceMode
        AppAppearance.onPersist = {
            prefs.edit().putString("ui_appearance", AppAppearance.appearance)
                .putString("ui_icon_appearance", AppAppearance.iconAppearance).apply()
        }
        AppAppearance.onApplyIconAppearance = { mode ->
            val background = LinDoIconBackground.fromAppearance(mode)
            val nextIcon = appIcon.copy(background = background)
            iconManager.apply(appIcon, nextIcon).also { applied ->
                if (applied) {
                    appIcon = nextIcon
                }
            }
        }
        do_.linux.lindo.core.compose.LocalComposerDrafts.restore(prefs.getString("composer_drafts", null))
        do_.linux.lindo.core.compose.LocalComposerDrafts.onPersist = { encoded ->
            prefs.edit().putString("composer_drafts", encoded).apply()
        }
        do_.linux.lindo.core.connect.ConnectReportCache.restore(prefs.getString("connect_report_cache", null))
        do_.linux.lindo.core.connect.ConnectReportCache.onPersist = { encoded ->
            prefs.edit().putString("connect_report_cache", encoded).apply()
        }

        // 2. 启动 GeckoRuntime + 内置 WebExtension + 无头同源桥接引擎，再初始化零-MITM ECH TCP 透传网关
        GeckoBridgeEngine.initialize(
            context = applicationContext,
            isDark = initialDark,
            isDebuggable = isDebuggable
        )
        EchGatewayManager.initialize(applicationContext) {
            pendingTransportRecycleOnNextUse = true
            runOnUiThread {
                GeckoBridgeEngine.abortPendingHttpRequests("ech_route_changed") { _, _, _ -> true }
            }
            dispatchNetworkRestoreRecycle()
        }
        activityScope.launch {
            if (GeckoRuntimeHost.awaitExtension(timeoutMs = 10_000L) != null) {
                val snapshot = runCatching { GeckoCookieStore.readSnapshot("https://linux.do/") }.getOrNull()
                if (snapshot != null) {
                    observeRuntimeCookie(snapshot, "startup")
                    if (snapshot.rawHeader.isNotBlank()) {
                        CookieSentinel.syncFromAuthoritativeBrowserCookieString(snapshot.rawHeader)
                    }
                }
            }
        }

        // 3. 注册系统浏览器 & Chrome Custom Tabs 授权跳转桥接器
        UserApiKeyAuthManager.openExternalUrlLauncher = { url: String ->
            runCatching {
                val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(browserIntent)
            }
        }
        UserApiKeyAuthManager.openAuthTabLauncher = { url: String ->
            launchBrowserAuthCustomTab(url)
        }
        PlatformQrScanner.scannerContent = { onDecodedText, onError ->
            AndroidQrScannerPreview(onDecodedText = onDecodedText, onError = onError)
        }
        PlatformQrScanner.pickImageAndDecodeQr = { onResult ->
            pendingQrImageCallback = onResult
            runCatching { qrImagePickerLauncher.launch("image/*") }.onFailure { err ->
                pendingQrImageCallback = null
                onResult(Result.failure(IllegalStateException(err.message ?: "无法打开相册")))
            }
        }

        // 4. 注册会话变更与 UI 偏好持久化钩子
        UserApiKeyAuthManager.onPersistSession = { _, _ ->
            persistSessionToDisk()
        }
        UserApiKeyAuthManager.onPersistUiPrefs = { fontScale, darkTheme, enableAnimations ->
            runCatching {
                prefs.edit()
                    .putFloat("ui_font_scale_v4", fontScale)
                    .putBoolean("ui_dark_theme", darkTheme)
                    .putBoolean("ui_enable_animations", enableAnimations)
                    .apply()
            }
        }
        UserApiKeyAuthManager.onPersistHomeSearchExpanded = { expanded ->
            prefs.edit().putBoolean("ui_home_search_expanded", expanded).apply()
        }
        UserApiKeyAuthManager.onPersistThemeAndDensity = { themeAccent, compactFeed ->
            runCatching {
                prefs.edit()
                    .putString("ui_theme_accent", themeAccent)
                    .putBoolean("ui_compact_feed", compactFeed)
                    .apply()
            }
        }
        UserApiKeyAuthManager.onPersistWideSplit = { enabled ->
            runCatching { prefs.edit().putBoolean("ui_wide_split", enabled).apply() }
        }
        UserApiKeyAuthManager.onPersistSplitFraction = { splitFraction ->
            runCatching {
                prefs.edit()
                    .putFloat("ui_split_fraction", splitFraction)
                    .apply()
            }
        }
        registerNetworkRecoveryMonitor()
        NetworkPolicyEngine.liveRuntimeMetaProvider = {
            Triple(
                "gecko_default",
                GeckoBridgeEngine.bridgeGeneration.toInt(),
                activeTransportSignature.ifBlank { "none" }
            )
        }
        NetworkPolicyEngine.tempCfBackupProvider = null
        UserApiKeyAuthManager.onPrepareManualRecovery = {
            ensureHealthyBridge(forceReload = false)
            runCatching {
                val snap = GeckoCookieStore.ensureAuthCookies(
                    isAuthorized = UserApiKeyAuthManager.isAuthorized(),
                    stage = "manual_recovery"
                )
                observeRuntimeCookie(snap, "manual_recovery")
            }
        }
        UserApiKeyAuthManager.onRequestClearancePrewarm = null
        PlatformSessionRecovery.verifySession = {
            verifyInteractiveChallengeSession()
        }
        // Keep PlatformSessionRecovery.checkForumConnection = null in Android production runtime (matching Desktop).
        PlatformSessionRecovery.checkForumConnection = null
        PlatformSessionRecovery.onExpandVerifyPill = {
            NetworkPolicyEngine.clearUserDismissedVerify()
            NetworkPolicyEngine.verifyCoordinator.clearCooldownForManualVerify()
            LinuxDoRepository.clearChallengeCooldown()
            activityScope.launch { verifyInteractiveChallengeSession() }
        }
        UserApiKeyAuthManager.onPrepareFreshAuthExchange = {
            GeckoCookieStore.clearSessionCookies(reason = "fresh_login")
            CookieSentinel.clearAuthCookiesOnly()
            GeckoBridgeEngine.clearCachedCsrf()
        }
        UserApiKeyAuthManager.onPersistReadTopics = { encoded ->
            runCatching {
                prefs.edit().putString("read_topic_posts", encoded).apply()
            }
        }
        UserApiKeyAuthManager.onSyncCookieToPlatform = { rawSetCookie ->
            activityScope.launch {
                runCatching { GeckoCookieStore.setRawSetCookieHeader("https://linux.do/", rawSetCookie) }
            }
        }
        UserApiKeyAuthManager.onLogoutPlatformClear = {
            NetworkPolicyEngine.verifyCoordinator.resetOnSessionChange()
            activityScope.launch(Dispatchers.Main.immediate) {
                passedWebSession = null
                PlatformSessionRecovery.forumConnection.reset()
            }
            GeckoBridgeEngine.clearCachedCsrf()
            activityScope.launch {
                // 仅清除 Discourse 账号会话 Cookie (_t / _forum_session / authentication_data / _rt)，保留 Cloudflare 通行证
                runCatching { GeckoCookieStore.clearSessionCookies(reason = "logout") }
            }
            runCatching {
                val remainingCookies = CookieSentinel.buildCookieHeader(targetHost = "linux.do")
                clearTempPreVerifyCfBackup()
                prefs.edit().apply {
                    remove("api_key")
                    remove("username")
                    remove("display_name")
                    remove("avatar_template")
                    remove("animated_avatar")
                    remove("user_id")
                    remove("user_title")
                    remove("can_use_templates")
                    remove("trust_level")
                    remove("unread_notifications")
                    remove("read_topic_posts")
                    remove("composer_drafts")
                    if (remainingCookies.isBlank()) {
                        remove("raw_cookies")
                    } else {
                        putString("raw_cookies", remainingCookies)
                    }
                }.apply()
            }
        }

        // 5. 注册内置 GeckoView 登录与站点验证弹窗
        PlatformWebLoginHost.webLoginRenderer = { initialUrl, onDismiss, onLoginSuccess ->
            val window = remember(initialUrl) { MainActivity.nextModalSessionNonce() }
            val verifying = webPagePurpose(initialUrl) == WebPagePurpose.VERIFICATION
            AndroidGeckoWebModal(
                initialUrl = initialUrl,
                onDismiss = {
                    if (verifying) verificationPage = null
                    onDismiss()
                },
                onLoginSuccess = { session ->
                    if (verifying) {
                        lastCompletedVerificationWindow = window
                        verificationPage = null
                    }
                    lastVerifyCookieSyncJob = activityScope.launch {
                        val snapshot = runCatching { GeckoCookieStore.readSnapshot("https://linux.do/posts.json") }.getOrNull()
                        replySessionTrace.windowCompleted(window, session, snapshot)
                        if (snapshot != null && snapshot.rawHeader.isNotEmpty()) {
                            CookieSentinel.syncFromAuthoritativeBrowserCookieString(snapshot.rawHeader, verified = verifying)
                        }
                        persistSessionToDisk(snapshot)
                    }
                    passedWebSession = window
                    onLoginSuccess()
                },
                verifyPageUrl = verificationPage?.takeIf { it.first == UserApiKeyAuthManager.sessionGeneration }?.second
            )
        }

        // 6. 注册 GeckoView 无头同源 HTTP 执行器、二进制媒体拉取器与 Multipart 上传器
        UserApiKeyAuthManager.webViewHttpExecutor = { url, method, formParams, headers ->
            AccountSessionGate.read { executeHttpViaGeckoBridge(url, method, formParams, headers) }
        }
        UserApiKeyAuthManager.webViewJsonFetcher = { targetUrl ->
            AccountSessionGate.read { executeHttpViaGeckoBridge(targetUrl, "GET", null, emptyMap())?.second }
        }
        UserApiKeyAuthManager.webViewBinaryFetcher = { targetUrl ->
            AccountSessionGate.read { fetchBinaryViaGeckoBridge(targetUrl) }
        }
        PlatformMediaPicker.launchPicker = { mimeType, onPicked ->
            pendingMediaPickCallback = onPicked
            runCatching {
                mediaPickerLauncher.launch(mimeType.ifBlank { "*/*" })
            }
        }
        PlatformRichMediaBridge.pickMultipleMedia = { mimeType, onPicked ->
            pendingMultiMediaPickCallback = onPicked
            runCatching {
                multiMediaPickerLauncher.launch(mimeType.ifBlank { "image/*" })
            }
        }
        PlatformRichMediaBridge.saveImageToGallery = { url, fileName ->
            saveImageToAndroidGallery(applicationContext, url, fileName)
        }
        PlatformRichMediaBridge.audioControllerFactory = {
            AndroidMediaPlayerAudioController(applicationContext)
        }
        PlatformRichMediaBridge.inlineVideoPlayerContent = { url, onOpenExternal ->
            AndroidInlineVideoPlayer(url = url, onOpenExternal = onOpenExternal)
        }
        PlatformMediaPicker.webViewBinaryUploadExecutor = { fileName, mimeType, rawBytes ->
            AccountSessionGate.read { executeMultipartUploadViaGeckoBridge(fileName, mimeType, rawBytes) }
        }
        PlatformMediaPicker.webViewUploadExecutor = { fileName, mimeType, base64Bytes ->
            AccountSessionGate.read { executeMultipartUploadViaGeckoBridge(fileName, mimeType, base64Bytes) }
        }

        SavedAccounts.refreshBrowserCookies = {
            val snapshot = GeckoCookieStore.readSnapshot("https://linux.do/")
            CookieSentinel.syncFromAuthoritativeBrowserCookieString(snapshot.rawHeader)
        }
        SavedAccounts.replaceBrowserCookies = { cookies -> replaceAccountCookies(cookies) }
        SavedAccounts.configure(prefs.getString("saved_accounts", null)) { encoded ->
            check(prefs.edit().putString("saved_accounts", encoded).commit()) { "Could not save account list" }
        }

        activityScope.launch { SavedAccounts.recoverPendingSwitch() }

        // 7. 检查冷启动是否由 discourse://auth_redirect 唤起
        handleIncomingAuthIntent(intent)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val consumed = BackNavigationBridge.dispatchBack()
                    if (!consumed) {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        )

        val systemAnimationsEnabled = android.provider.Settings.Global.getFloat(
            contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        ) > 0f
        val updateSystemBars: (Boolean) -> Unit = { dark ->
            GeckoRuntimeHost.updatePreferredColorScheme(dark)
            val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT)
            else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
            enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        }
        setContent {
            LaunchedEffect(Unit) {
                LinDoDiagnosticLogger.info(
                    DiagnosticCategory.SYSTEM,
                    "Startup",
                    "First composition ready (elapsedMs=${android.os.SystemClock.elapsedRealtime() - startupMs})"
                )
            }
            val currentIntent = remember(debugPreviewGeneration) { intent }
            val previewScene = if (isDebuggable) {
                DebugPreviewScene.fromKey(
                    currentIntent?.getStringExtra("lindo.preview")
                        ?: currentIntent?.getStringExtra("lindo_preview")
                )
            } else {
                null
            }
            val closePreview: () -> Unit = {
                intent.removeExtra("lindo.preview")
                intent.removeExtra("lindo_preview")
                intent.removeExtra("lindo.brand_preview")
                debugPreviewGeneration++
            }
            when (previewScene) {
                DebugPreviewScene.ICON -> {
                    InstalledIconPreview(iconManager.component(appIcon))
                }
                DebugPreviewScene.WELCOME -> {
                    var dark by remember { mutableStateOf(false) }
                    LaunchedEffect(dark) { updateSystemBars(dark) }
                    LinDoWelcomeScreen(
                        isDark = dark,
                        onPrimaryWebLogin = closePreview,
                        onBrowserOneClickAuth = closePreview,
                        onToggleDark = { dark = !dark },
                        onOpenAppIcon = closePreview,
                        onGuestBrowse = closePreview
                    )
                }
                DebugPreviewScene.RICH,
                DebugPreviewScene.SEARCH,
                DebugPreviewScene.BOOKMARKS,
                DebugPreviewScene.NOTIFICATIONS,
                DebugPreviewScene.DRAFTS,
                DebugPreviewScene.HISTORY,
                DebugPreviewScene.ACTIVITY,
                DebugPreviewScene.MESSAGES -> {
                    var openedLink by remember { mutableStateOf<String?>(null) }
                    val cooked = remember {
                        java.io.File(filesDir, "lindo-rich-preview.html")
                            .takeIf { it.isFile && it.length() < 262144 }
                            ?.readText()
                            .orEmpty()
                    }
                    if (openedLink != null) {
                        AndroidGeckoWebModal(
                            initialUrl = openedLink!!,
                            onDismiss = { openedLink = null },
                            onLoginSuccess = { openedLink = null }
                        )
                    } else {
                        LinDoReadRegressionPreview(previewScene.wireKey, cooked, closePreview, { openedLink = it })
                    }
                }
                DebugPreviewScene.WEB,
                DebugPreviewScene.WEB_CRASH,
                DebugPreviewScene.CONNECT -> {
                    val targetUrl = when (previewScene) {
                        DebugPreviewScene.WEB_CRASH -> "about:crashcontent"
                        DebugPreviewScene.CONNECT -> "https://connect.linux.do/"
                        else -> "https://linux.do/"
                    }
                    val previewDark = AppAppearance.resolveDark(
                        AppAppearance.appearance,
                        (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                            android.content.res.Configuration.UI_MODE_NIGHT_YES
                    )
                    val previewPalette = remember(previewDark) {
                        buildLinDoPalette(isDark = previewDark, option = BrandThemeOption.WARM_ORANGE)
                    }
                    LaunchedEffect(previewDark) { updateSystemBars(previewDark) }
                    CompositionLocalProvider(
                        LocalLinDoDarkTheme provides previewDark,
                        LocalPalette provides previewPalette
                    ) {
                        AndroidGeckoWebModal(
                            initialUrl = targetUrl,
                            onDismiss = { closePreview() },
                            onLoginSuccess = { closePreview() }
                        )
                    }
                }
                null -> {
                    if (isDebuggable && currentIntent?.getBooleanExtra("lindo.brand_preview", false) == true) {
                        LinDoMascotGallery(
                            onClose = closePreview,
                            onThemeChanged = updateSystemBars,
                            systemAnimationsEnabled = systemAnimationsEnabled
                        )
                    } else {
                        LinDoApp(
                            onThemeChanged = updateSystemBars,
                            systemAnimationsEnabled = systemAnimationsEnabled,
                            appIcon = appIcon,
                            onApplyAppIcon = { selected ->
                                iconManager.apply(appIcon, selected).also { applied ->
                                    if (applied) {
                                        appIcon = selected
                                        AppAppearance.iconAppearance = selected.background.appearanceMode
                                        AppAppearance.onPersist?.invoke()
                                        android.widget.Toast.makeText(
                                            this@MainActivity,
                                            LinDoMessagesCopy.SWITCH_ICON_APPLIED.text,
                                            android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            },
                            imageCacheDir = java.io.File(cacheDir, "lindo_image_cache"),
                            onUnreadStateChanged = { unreadCount, _ ->
                                runCatching {
                                    if (UserApiKeyAuthManager.isAuthorized()) {
                                        prefs.edit().putInt("unread_notifications", unreadCount.coerceAtLeast(0)).apply()
                                    }
                                }
                            },
                            addPlatformImageDecoders = {
                                if (android.os.Build.VERSION.SDK_INT >= 28) add(coil3.gif.AnimatedImageDecoder.Factory())
                                else add(coil3.gif.GifDecoder.Factory())
                            }
                        )
                    }
                }
            }
        }

        // Explicit debug-only, app-private import. Never put session values in Intent extras or logs.
        if (isDebuggable && intent.getBooleanExtra("lindo.import_cookies", false)) {
            activityScope.launch {
                importPrivateDebugCookies()
            }
        }

        if (isDebuggable && intent.getBooleanExtra("lindo.self_test", false)) {
            activityScope.launch {
                val reportFile = java.io.File(filesDir, "network-self-test.log")
                fun logLine(msg: String) {
                    runCatching {
                        reportFile.appendText("[${System.currentTimeMillis()}] $msg\n")
                    }
                }
                runCatching { reportFile.writeText("") }
                GeckoBridgeEngine.setActive(true)
                GeckoBridgeEngine.awaitReady(timeoutMs = 10_000L)
                val startCookies = runCatching { GeckoCookieStore.readSnapshot("https://linux.do/").rawHeader }.getOrDefault("")
                logLine("START has_cf_clearance=${startCookies.contains("cf_clearance=")} cookie_len=${startCookies.length}")
                val topics = runCatching {
                    withContext(Dispatchers.IO) {
                        LinuxDoRepository.fetchTopics(
                            path = "/latest.json?no_definitions=true",
                            categoryId = null,
                            page = 0
                        )
                    }
                }.getOrElse { e ->
                    logLine("ERROR fetchTopics: ${e::class.simpleName}: ${e.message}")
                    emptyList()
                }
                val endCookies = runCatching { GeckoCookieStore.readSnapshot("https://linux.do/").rawHeader }.getOrDefault("")
                logLine("RESULT topics_count=${topics.size} has_cf_clearance=${endCookies.contains("cf_clearance=")}")
                topics.take(3).forEachIndexed { idx, t ->
                    logLine("TOPIC[$idx] id=${t.id} title=${t.title} posts=${t.postsCount}")
                }
                if (topics.isNotEmpty()) {
                    val page1 = runCatching {
                        withContext(Dispatchers.IO) {
                            LinuxDoRepository.fetchTopics(
                                path = "/latest.json?no_definitions=true",
                                categoryId = null,
                                page = 1
                            )
                        }
                    }.getOrDefault(emptyList())
                    logLine("PAGE1 topics_count=${page1.size}")
                    val detail = runCatching {
                        withContext(Dispatchers.IO) {
                            LinuxDoRepository.fetchTopicDetail(topics.first().id, topics.first())
                        }
                    }.getOrNull()
                    logLine("DETAIL id=${detail?.id} posts=${detail?.posts?.size ?: 0}")
                }
            }
        }

        window.decorView.post {
            requestHighRefreshRateDisplay()
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        GeckoRuntimeHost.onConfigurationChanged(newConfig)
        window.decorView.post {
            requestHighRefreshRateDisplay()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            requestHighRefreshRateDisplay()
        }
    }

    /**
     * 主动向系统 WindowManager 申请当前物理分辨率下的最高刷新率档位（自适应 60 / 90 / 120 / 144 / 165Hz 高刷屏，含双折叠内外屏切换）
     */
    private fun requestHighRefreshRateDisplay() {
        runCatching {
            @Suppress("DEPRECATION")
            val activeDisplay = if (android.os.Build.VERSION.SDK_INT >= 30) {
                display ?: windowManager.defaultDisplay
            } else {
                windowManager.defaultDisplay
            } ?: return
            val modes = activeDisplay.supportedModes
            if (modes.isNullOrEmpty()) return
            val currentMode = activeDisplay.mode
            val sameResModes = modes.filter {
                it.physicalWidth == currentMode.physicalWidth &&
                    it.physicalHeight == currentMode.physicalHeight
            }
            val bestMode = (sameResModes.ifEmpty { modes.toList() })
                .maxByOrNull { it.refreshRate } ?: return
            val lp = window.attributes
            if (lp.preferredDisplayModeId != bestMode.modeId ||
                lp.preferredRefreshRate != bestMode.refreshRate
            ) {
                lp.preferredDisplayModeId = bestMode.modeId
                lp.preferredRefreshRate = bestMode.refreshRate
                window.attributes = lp
            }
            if (android.os.Build.VERSION.SDK_INT >= 35) {
                window.frameRateBoostOnTouchEnabled = true
            }
        }
    }

    private suspend fun ensureHealthyBridge(forceReload: Boolean = false): Boolean {
        if (isFinishing || isDestroyed) return false
        if (pendingTransportRecycleOnNextUse) {
            pendingTransportRecycleOnNextUse = false
            EchGatewayManager.awaitReconcileAndProxyReady()
            return GeckoBridgeEngine.rebuildBridgeSession(reason = "network_changed_recycle", force = true)
        }
        return GeckoBridgeEngine.ensureHealthy(forceReload = forceReload)
    }

    private fun launchBrowserAuthCustomTab(url: String) {
        val targetUri = Uri.parse(url)
        val launched = runCatching {
            val isDark = UserApiKeyAuthManager.uiDarkTheme || AppAppearance.resolveDark(
                AppAppearance.appearance,
                (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
            )
            val barColor = if (isDark) 0xFF14161A.toInt() else 0xFFF4F6F8.toInt()
            val colorScheme = if (isDark) CustomTabsIntent.COLOR_SCHEME_DARK else CustomTabsIntent.COLOR_SCHEME_LIGHT
            val colorParams = CustomTabColorSchemeParams.Builder()
                .setToolbarColor(barColor)
                .setNavigationBarColor(barColor)
                .build()
            val customTabsIntent = CustomTabsIntent.Builder()
                .setColorScheme(colorScheme)
                .setDefaultColorSchemeParams(colorParams)
                .setShowTitle(true)
                .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                .build()
            customTabsIntent.launchUrl(this, targetUri)
            true
        }.getOrDefault(false)
        if (!launched) startActivity(Intent(Intent.ACTION_VIEW, targetUri))
    }

    private fun canPresentSiteVerification(isReply: Boolean): Boolean {
        if (!UserPresenceService.isForeground || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return false
        if (SavedAccounts.adding || UserApiKeyAuthManager.pendingOtpToken != null || PlatformSessionRecovery.forumConnection.stage != ForumConnectionStage.Idle) return false
        if (!isReply && NetworkPolicyEngine.isUserActivelyTyping()) return false
        val coordinator = NetworkPolicyEngine.verifyCoordinator
        return !coordinator.isActive() && coordinator.recentPassRoundForReply() == null && !NetworkPolicyEngine.isProactiveVerifySnoozed()
    }

    private suspend fun awaitEmbeddedVerificationModal(): VerificationDialogResult = withContext(Dispatchers.Main) {
        if (isFinishing || isDestroyed) return@withContext VerificationDialogResult.Unavailable
        val opener = PlatformSessionRecovery.openEmbeddedVerifyModal
            ?: return@withContext VerificationDialogResult.Unavailable
        val result = CompletableDeferred<VerificationDialogResult>()
        val detach = opener { result.complete(it) }
        try {
            result.await()
        } finally {
            detach()
        }
    }

    /** An explicit tap may reopen the site. A server-triggered prompt respects dismissal and cooldown. */
    private suspend fun verifyInteractiveChallengeSession(
        allowFollowerRetry: Boolean = true,
        presentation: VerifyPresentation = VerifyPresentation.MANUAL
    ): Boolean {
        if (isFinishing || isDestroyed) return false
        if (PlatformSessionRecovery.forumConnection.stage == ForumConnectionStage.Checking) return false
        val manual = presentation == VerifyPresentation.MANUAL
        if (manual) {
            PlatformSessionRecovery.forumConnection.clearIfNotChecking()
            NetworkPolicyEngine.clearUserDismissedVerify()
        }
        val callerDeadline = kotlin.coroutines.coroutineContext[ActiveCallDeadlineContext]?.deadline
        val coordinator = NetworkPolicyEngine.verifyCoordinator
        val modalBeforeJoin = MainActivity.currentModalSessionNonceForTest()
        if (manual) coordinator.clearCooldownForManualVerify()
        callerDeadline?.pause()
        try {
            return when (
                val decision = coordinator.joinOrStart(
                    requested = presentation,
                    nowMs = System.currentTimeMillis()
                )
            ) {
                is VerifyJoin.Follower -> {
                    val followerPassed = decision.deferred.await().passed
                    if (followerPassed) {
                        awaitVerifyCompletionCookieSync()
                        true
                    } else if (manual && allowFollowerRetry && MainActivity.currentModalSessionNonceForTest() == modalBeforeJoin) {
                        verifyInteractiveChallengeSession(allowFollowerRetry = false)
                    } else {
                        false
                    }
                }
                is VerifyJoin.RecentPass -> true
                is VerifyJoin.BlockedByCooldown -> false
                is VerifyJoin.Leader -> {
                    var passed = false
                    var abandoned = false
                    try {
                        val result = awaitEmbeddedVerificationModal()
                        passed = result == VerificationDialogResult.Passed
                        abandoned = result == VerificationDialogResult.Unavailable ||
                            result == VerificationDialogResult.Expired ||
                            result == VerificationDialogResult.Dismissed ||
                            PlatformSessionRecovery.forumConnection.stage != ForumConnectionStage.Idle
                    } catch (ce: CancellationException) {
                        abandoned = true
                        throw ce
                    } finally {
                        if (passed) {
                            withContext(NonCancellable) {
                                awaitVerifyCompletionCookieSync()
                                NetworkPolicyEngine.clearVerifyAttentionAndSnooze()
                                NetworkPolicyEngine.cf429Classifier.reset()
                                NetworkPolicyEngine.backgroundChallengeTracker.reset()
                                LinuxDoRepository.clearChallengeCooldown()
                                LinuxDoRepository.clearLocalChallengeRateLimitCooldown()
                                PlatformSessionRecovery.forumConnection.reset()
                                GeckoBridgeEngine.ensureHealthy(forceReload = false)
                            }
                        }
                        coordinator.finishFlight(
                            round = decision.round,
                            passed = passed,
                            finalPresentation = presentation,
                            abandoned = abandoned && !passed
                        )
                    }
                    if (passed) {
                        LinuxDoRepository.drainPendingNotificationReadsAsync()
                    }
                    passed
                }
            }
        } finally {
            callerDeadline?.resume()
        }
    }

    private suspend fun executeHttpViaGeckoBridge(
        url: String,
        method: String,
        formParams: Map<String, String>?,
        headers: Map<String, String>,
        allowSilentChallengeRetry: Boolean = true,
        allowOriginLostRetry: Boolean = true,
        allowRebuildRetry: Boolean = true
    ): Pair<Int, String>? {
        val requestAccount = UserApiKeyAuthManager.sessionGeneration
        val isRead = method.equals("GET", true) || method.equals("HEAD", true)
        val isBackground = headers.entries.any {
            it.key.equals("Discourse-Background", ignoreCase = true) && it.value.equals("true", ignoreCase = true)
        }
        val coordinator = NetworkPolicyEngine.verifyCoordinator
        val callerDeadline = kotlin.coroutines.coroutineContext[ActiveCallDeadlineContext]?.deadline

        // 验证进行中时静默后台请求直接放弃，前台请求排队等待当前验证完成
        if (NetworkRecoveryPolicy.verifying || coordinator.isActive()) {
            if (NetworkRecoveryPolicy.androidVerifying || isBackground) {
                return 0 to "[BRIDGE_DIAG:silent_blocked_during_verify]"
            }
            if (allowSilentChallengeRetry && coordinator.isActive()) {
                callerDeadline?.pause()
                try {
                    coordinator.awaitActiveFlightIfAny(upgradeTo = VerifyPresentation.BLOCKING)
                    awaitVerifyCompletionCookieSync()
                } finally {
                    callerDeadline?.resume()
                }
            }
        }

        val isPauseFlushAllowed = url.contains("/topics/timings", ignoreCase = true) && pauseBridgeJob?.isActive == true
        if (!UserPresenceService.isForeground && isBackground && !isPauseFlushAllowed) {
            return 0 to "[BRIDGE_DIAG:app_paused] skippedInBg=true bg=true fg=false gen=${GeckoBridgeEngine.bridgeGeneration} net=${activeTransportSignature.ifBlank { "none" }}"
        }

        if (pendingTransportRecycleOnNextUse && !isFinishing && !isDestroyed) {
            pendingTransportRecycleOnNextUse = false
            EchGatewayManager.awaitReconcileAndProxyReady()
            GeckoBridgeEngine.rebuildBridgeSession(reason = "pending_network_recycle", force = true)
        }

        val preWaitGen = GeckoBridgeEngine.bridgeGeneration
        val preReadyStartMs = System.currentTimeMillis()
        if (!GeckoBridgeEngine.isReadyNow()) {
            val ready = GeckoBridgeEngine.awaitReady(timeoutMs = 8_000L)
            if (!ready) {
                val preReadyWaitMs = System.currentTimeMillis() - preReadyStartMs
                if (!UserPresenceService.isForeground) {
                    return 0 to "[BRIDGE_DIAG:app_paused] readyWait=${preReadyWaitMs}ms bg=$isBackground fg=false gen=$preWaitGen net=${activeTransportSignature.ifBlank { "none" }}"
                }
                val recovered = !isFinishing && !isDestroyed &&
                    GeckoBridgeEngine.rebuildBridgeSession(reason = "ready_await_timeout", force = false)
                if (!recovered) {
                    return 0 to "[BRIDGE_DIAG:bridge_not_ready_pre] readyWait=${preReadyWaitMs}ms fg=${UserPresenceService.isForeground} gen=$preWaitGen net=${activeTransportSignature.ifBlank { "none" }}"
                }
            }
        }

        val reqId = UUID.randomUUID().toString()
        val formBodyEncoded = if (!formParams.isNullOrEmpty()) {
            formEntries(formParams).joinToString("&") { (k, v) ->
                "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
            }
        } else {
            ""
        }

        val isReply = method.equals("POST", true) &&
            url.substringBefore('?') == "https://linux.do/posts.json" &&
            formParams?.containsKey("topic_id") == true
        if (isReply && !awaitReplySessionSync(reqId.take(8), callerDeadline)) {
            return 0 to "[BRIDGE_DIAG:reply_session_sync_timeout] request=${reqId.take(8)}"
        }

        val route = url.substringBefore('?').substringBefore('#').substringAfter("://").substringAfter('/', "").substringBefore('/').take(32)
        val traceRequest = "${method.uppercase()} /$route #${reqId.take(8)}"
        val preSnapshot = GeckoCookieStore.ensureAuthCookies(
            isAuthorized = UserApiKeyAuthManager.isAuthorized(),
            stage = "before $traceRequest"
        )
        observeRuntimeCookie(preSnapshot, "before $traceRequest")
        val preExecCookies = preSnapshot.rawHeader
        val hasBrowserSessionCookie = preSnapshot.hasValidCookie("_t")
        val preferredReferer = headers.entries.firstOrNull {
            it.key.equals("Referer", ignoreCase = true)
        }?.value?.takeIf { it.startsWith("https://linux.do/") } ?: "https://linux.do/"

        val sanitizedHeaders = AndroidWebViewBridgeContract.sanitizeJsHeaders(
            rawHeaders = headers,
            hasBrowserSessionCookie = hasBrowserSessionCookie
        )
        val initialCachedCsrf = LinuxDoRepository.getCachedCsrfToken().orEmpty()
        val currentCsrfOwner = csrfOwnerTag(preExecCookies)
        val timeoutBudget = AndroidWebViewBridgeContract.computeTimeouts(
            isRead = isRead,
            isBackground = isBackground
        )

        val httpSemaphore = if (isBackground) bridgeBackgroundHttpSemaphore else bridgeForegroundHttpSemaphore
        val queueStartMs = System.currentTimeMillis()
        httpSemaphore.acquire()
        val queueWaitMs = System.currentTimeMillis() - queueStartMs
        var readyWaitMs = 0L
        var rawRetryAfter: String? = null
        var bridgeResult: Pair<Int, String>? = null
        var verificationWindowAtDispatch = 0L
        var observedGen = GeckoBridgeEngine.bridgeGeneration
        var targetDispatched = false
        var responseSource = "unknown"
        var cfRay = ""
        var server = ""
        var csrfSource = ""

        val preCfVal = preSnapshot.lastValueOf("cf_clearance")
            ?: CookieSentinel.resolveWinningCookies(targetHost = "linux.do")["cf_clearance"]?.value
        val carriedCfTag = LinDoDiagnosticLogger.secretTag("cf", preCfVal)
        val carriedHasRt = preSnapshot.hasValidCookie("_rt")
        val safeRefererPath = LinDoDiagnosticLogger.sanitizeUrl(preferredReferer)
            .removePrefix("https://linux.do")
            .ifBlank { "/" }
        val callerDiagSink = kotlin.coroutines.coroutineContext[BridgeCallDiagSink]
        callerDiagSink?.let { sink ->
            sink.cfTag = carriedCfTag
            sink.hasRt = carriedHasRt
            sink.csrfMode = if (initialCachedCsrf.isNotBlank()) "cached" else "none"
            sink.refPath = safeRefererPath
            sink.isBackground = isBackground
        }

        fun buildKotlinDiagContext(): String {
            val netSig = activeTransportSignature.ifBlank { "none" }
            return "queueWait=${queueWaitMs}ms readyWait=${readyWaitMs}ms bg=$isBackground fg=${UserPresenceService.isForeground} gen=$observedGen inflight=${GeckoBridgeEngine.pendingHttpCount()} consecFail=${consecutiveBridgeFailures.get()} net=$netSig"
        }

        var dispatchedClearances: List<String> = emptyList()
        val isSilentTimingUrl = url.contains("/topics/timings", ignoreCase = true)
        try {
            if (!GeckoBridgeEngine.isReadyNow()) {
                val readyStartMs = System.currentTimeMillis()
                val readyAfterAcquire = GeckoBridgeEngine.awaitReady(timeoutMs = 8_000L)
                readyWaitMs = System.currentTimeMillis() - readyStartMs
                if (!readyAfterAcquire) {
                    if (!UserPresenceService.isForeground) {
                        return 0 to "[BRIDGE_DIAG:app_paused] ${buildKotlinDiagContext()}"
                    }
                    val recovered = !isFinishing && !isDestroyed &&
                        GeckoBridgeEngine.rebuildBridgeSession(reason = "ready_await_timeout", force = false)
                    if (!recovered) {
                        return 0 to "[BRIDGE_DIAG:bridge_not_ready] ${buildKotlinDiagContext()}"
                    }
                }
            }
            if (NetworkRecoveryPolicy.androidVerifying || (isBackground && coordinator.isActive())) {
                return 0 to "[BRIDGE_DIAG:silent_blocked_during_verify]"
            }
            if (isReply && !awaitReplySessionSync(reqId.take(8), callerDeadline)) {
                return 0 to "[BRIDGE_DIAG:reply_session_sync_timeout] request=${reqId.take(8)}"
            }

            val preDispatchGen = GeckoBridgeEngine.bridgeGeneration
            val preDispatchSessionId = preDispatchGen.toInt()
            val replyContext = if (isReply) replySessionTrace.prepareReply(preDispatchSessionId, preDispatchGen) else null
            val dispatchSnapshot = GeckoCookieStore.ensureAuthCookies(
                isAuthorized = UserApiKeyAuthManager.isAuthorized(),
                stage = "dispatch $traceRequest"
            )
            dispatchedClearances = dispatchSnapshot.valuesOf("cf_clearance")
            if (dispatchSnapshot.rawHeader.isNotBlank()) {
                CookieSentinel.syncFromAuthoritativeBrowserCookieString(dispatchSnapshot.rawHeader)
            }
            val replyCookies = replyContext?.let { replySessionTrace.readCookies(dispatchSnapshot) }

            if (NetworkRecoveryPolicy.androidVerifying) {
                return 0 to "[BRIDGE_DIAG:silent_blocked_during_verify] ${buildKotlinDiagContext()}"
            }

            verificationWindowAtDispatch = lastCompletedVerificationWindow
            observedGen = GeckoBridgeEngine.bridgeGeneration
            if (UserPresenceService.isForeground) {
                GeckoBridgeEngine.setActive(true)
            }
            if (isReply) {
                replySessionTrace.beforeDispatch(
                    sessionId = observedGen.toInt(),
                    sampled = replyContext,
                    cookies = replyCookies,
                    fallbackSnapshot = dispatchSnapshot,
                    request = reqId.take(8),
                    generation = observedGen
                )
            }

            val resp = GeckoBridgeEngine.executeHttp(
                url = url,
                method = method,
                formBodyEncoded = formBodyEncoded,
                headers = sanitizedHeaders,
                preferredReferer = preferredReferer,
                csrfOwnerTag = currentCsrfOwner,
                initialCachedCsrf = initialCachedCsrf,
                csrfFallbackErrorMsg = LinDoNetworkCopy.JS_BRIDGE_VERIFY_SESSION_FAILED.text,
                timeouts = timeoutBudget,
                isBackground = isBackground,
                isRead = isRead,
                onCsrfUpdated = { token ->
                    val clean = token.trim()
                    LinuxDoRepository.updateCsrfToken(clean.takeIf { it.isNotEmpty() })
                }
            )

            cfRay = resp.cfRay.trim()
            server = resp.server.trim()
            csrfSource = resp.csrfSource.trim()
            responseSource = when (resp.responseSource) {
                "target", "csrf", "local" -> resp.responseSource
                else -> "unknown"
            }
            targetDispatched = resp.targetDispatched
            rawRetryAfter = resp.retryAfter.trim().takeIf { it.isNotEmpty() }

            val isChallengeMitigated = resp.cfMitigated.contains("challenge", ignoreCase = true)
            if (resp.status in 200..299 && !isChallengeMitigated) {
                NetworkPolicyEngine.timeoutBlackholeDetector.noteHealthyResponse()
                if (!isSilentTimingUrl) {
                    NetworkPolicyEngine.apiTokenBucket.onSuccess2xx()
                    NetworkPolicyEngine.cf429Classifier.noteHealthy2xx()
                }
                if (resp.loggedOutHeader.equals("true", ignoreCase = true) && UserApiKeyAuthManager.isAuthorized()) {
                    LinuxDoRepository.scheduleAuthVerificationIfNeeded()
                }
            }

            val tagAsChallenge = isChallengeMitigated &&
                resp.status in setOf(403, 429, 503) &&
                !resp.body.trimStart().startsWith("{")
            if (!isSilentTimingUrl && resp.status == 429) {
                NetworkPolicyEngine.apiTokenBucket.onTrue429()
                val errorJson = resp.body.takeIf { !isChallengeMitigated && it.trimStart().startsWith("{") }
                LinuxDoRepository.recordServerRateLimit(resp.retryAfter, errorJson)
            }

            val taggedBody = if (tagAsChallenge) {
                "$CF_MITIGATED_CHALLENGE_PREFIX${resp.body}"
            } else {
                resp.body
            }
            bridgeResult = resp.status to taggedBody

            val mustAwaitCookieSync = !isRead || url.contains("/session/", ignoreCase = true)
            suspend fun syncResponseCookies() {
                val latestSnapshot = runCatching { GeckoCookieStore.readSnapshot("https://linux.do/") }.getOrNull()
                if (latestSnapshot != null) {
                    observeRuntimeCookie(latestSnapshot, "after $traceRequest status=${resp.status}")
                    val latestCookies = latestSnapshot.rawHeader
                    if (latestCookies.isNotBlank()) {
                        CookieSentinel.syncFromAuthoritativeBrowserCookieString(latestCookies)
                        val sessionRotated = hasCookieNamed(latestCookies, "_t") &&
                            getCookieValue(latestCookies, "_t") != getCookieValue(lastObservedCookieSnapshot, "_t")
                        lastObservedCookieSnapshot = latestCookies
                        if (sessionRotated && UserApiKeyAuthManager.currentUser != null) {
                            UserApiKeyAuthManager.persistSessionQuietly()
                        }
                    }
                }
            }
            if (mustAwaitCookieSync) {
                syncResponseCookies()
            } else {
                activityScope.launch { syncResponseCookies() }
            }
        } finally {
            if (isReply) {
                LinDoDiagnosticLogger.info(
                    DiagnosticCategory.NETWORK,
                    "PostSubmit",
                    "Reply transport result (request=${reqId.take(8)}, targetDispatched=$targetDispatched, source=$responseSource, status=${bridgeResult?.first ?: 0}, retryAfter=${rawRetryAfter?.take(64) ?: "none"})"
                )
            }
            callerDiagSink?.let { sink ->
                cfRay.takeIf { it.isNotBlank() }?.let { sink.cfRay = it }
                server.takeIf { it.isNotBlank() }?.let { sink.server = it }
                csrfSource.takeIf { it.isNotBlank() }?.let { sink.csrfMode = it }
                rawRetryAfter?.takeIf { it.isNotBlank() }?.let { sink.retryAfter = it }
            }
            httpSemaphore.release()
        }

        val resolvedResult = bridgeResult ?: return 0 to "[BRIDGE_DIAG:empty_bridge_result] ${buildKotlinDiagContext()}"
        if (resolvedResult.first == GeckoBridgeEngine.REBUILD_ABORTED_STATUS) {
            if (allowRebuildRetry &&
                isRead &&
                !isFinishing &&
                !isDestroyed &&
                !url.contains("/session/otp/", ignoreCase = true)
            ) {
                return executeHttpViaGeckoBridge(
                    url = url,
                    method = method,
                    formParams = formParams,
                    headers = headers,
                    allowSilentChallengeRetry = allowSilentChallengeRetry,
                    allowOriginLostRetry = allowOriginLostRetry,
                    allowRebuildRetry = false
                )
            }
            return 0 to "[BRIDGE_DIAG:rebuild_aborted] ${buildKotlinDiagContext()}"
        }

        if (resolvedResult.first > 0) {
            consecutiveBridgeFailures.set(0)
            if (resolvedResult.first in 200..299 && !isChallengeResponse(resolvedResult)) {
                unconfirmedRestoredTempCf = null
            }
        } else if (resolvedResult.first == 0) {
            val rawZero = resolvedResult.second
            if (rawZero.startsWith("[BRIDGE_DIAG:kotlin_timeout]") || rawZero.startsWith("[BRIDGE_DIAG:port_disconnected]")) {
                EchGatewayManager.rotateStickyIpAsync()
                if (UserPresenceService.isForeground) {
                    consecutiveBridgeFailures.incrementAndGet()
                    activityScope.launch {
                        GeckoBridgeEngine.rebuildBridgeSession(reason = "bridge_no_callback", force = false)
                    }
                }
            }
            if (rawZero.startsWith("[BRIDGE_DIAG:origin_lost]")) {
                if (allowOriginLostRetry && UserPresenceService.isForeground && !isFinishing && !isDestroyed) {
                    val restored = GeckoBridgeEngine.ensureHealthy(forceReload = true)
                    if (restored && isRead && !url.contains("/session/otp/", ignoreCase = true)) {
                        return executeHttpViaGeckoBridge(
                            url = url,
                            method = method,
                            formParams = formParams,
                            headers = headers,
                            allowSilentChallengeRetry = allowSilentChallengeRetry,
                            allowOriginLostRetry = false
                        )
                    }
                }
            }
            val isRealNetTimeoutOrDrop = rawZero.startsWith("[BRIDGE_DIAG:js_timeout]") ||
                rawZero.startsWith("[BRIDGE_DIAG:csrf_timeout]") ||
                rawZero.startsWith("[BRIDGE_DIAG:js_fetch_err]") ||
                rawZero.startsWith("[BRIDGE_DIAG:csrf_net_err]")
            if (isRealNetTimeoutOrDrop && EchRoutingPolicy.snapshot.active) {
                EchGatewayManager.rotateStickyIpAsync()
            }
            val enriched = if (rawZero.startsWith("[BRIDGE_DIAG:")) {
                "$rawZero ${buildKotlinDiagContext()} profile=gecko_default"
            } else {
                "[BRIDGE_DIAG:js_status_zero] ${buildKotlinDiagContext()} profile=gecko_default" +
                    (if (rawZero.isNotBlank()) " raw=$rawZero" else "")
            }
            return 0 to enriched
        }

        if (isChallengeResponse(resolvedResult) && !isBackground) {
            if (resolvedResult.first == 429) {
                withContext(Dispatchers.Main.immediate) {
                    if (requestAccount != UserApiKeyAuthManager.sessionGeneration || NetworkRecoveryPolicy.androidVerifying) return@withContext
                    if (verificationWindowAtDispatch != lastCompletedVerificationWindow) {
                        LinDoDiagnosticLogger.info(
                            DiagnosticCategory.NETWORK,
                            "SiteVerify",
                            "Challenge-429 response arrived after verification completed (method=$method, status=429)"
                        )
                        return@withContext
                    }
                    when (
                        val action = NetworkPolicyEngine.handleForegroundChallenge429(
                            status = 429,
                            rawBody = resolvedResult.second,
                            retryAfterHeader = rawRetryAfter,
                            hasHealthyIncumbent = CfClearanceAuthority.hasHealthyIncumbent()
                        )
                    ) {
                        ForegroundChallenge429Action.Ignore -> Unit
                        is ForegroundChallenge429Action.ShortCooldown -> {
                            LinuxDoRepository.noteForegroundChallenge429ShortCooldown(action.cooldownMs)
                            LinDoDiagnosticLogger.info(
                                DiagnosticCategory.NETWORK,
                                "SiteVerify",
                                "Foreground challenge-429 protected healthy incumbent with short cooldown (${action.cooldownMs}ms, method=$method, streak=${NetworkPolicyEngine.cf429Classifier.currentConsecutiveHits()})"
                            )
                        }
                        ForegroundChallenge429Action.EscalatePassiveAttention -> {
                            val topic = if (isReply) formParams?.get("topic_id")?.toLongOrNull()?.takeIf { it > 0 } else null
                            val page = topic?.let { "https://linux.do/t/$it" } ?: AndroidForumRead.fromRequest(url, method, headers)?.pageUrl()
                            if (topic != null || verificationPage?.first != requestAccount) {
                                verificationPage = page?.let { requestAccount to it }
                            }
                            LinDoDiagnosticLogger.info(
                                DiagnosticCategory.NETWORK,
                                "SiteVerify",
                                "Foreground challenge-429 escalated to passive verify attention (method=$method, streak=${NetworkPolicyEngine.cf429Classifier.currentConsecutiveHits()}, autoPopup=false)"
                            )
                        }
                    }
                }
            } else {
                withContext(Dispatchers.Main.immediate) {
                    if (requestAccount != UserApiKeyAuthManager.sessionGeneration || NetworkRecoveryPolicy.androidVerifying) return@withContext
                    if (verificationWindowAtDispatch != lastCompletedVerificationWindow) {
                        LinDoDiagnosticLogger.info(
                            DiagnosticCategory.NETWORK,
                            "SiteVerify",
                            "Challenge response arrived after verification completed (method=$method, status=${resolvedResult.first})"
                        )
                        return@withContext
                    }
                    dispatchedClearances.forEach { CfClearanceAuthority.noteChallenged(it) }
                    ScreenTrackEngine.pauseAndDropForSiteVerification()
                    val topic = if (isReply) formParams?.get("topic_id")?.toLongOrNull()?.takeIf { it > 0 } else null
                    val page = topic?.let { "https://linux.do/t/$it" } ?: AndroidForumRead.fromRequest(url, method, headers)?.pageUrl()
                    if (topic != null || verificationPage?.first != requestAccount) {
                        verificationPage = page?.let { requestAccount to it }
                    }
                    NetworkPolicyEngine.updateVerifyAttentionNeeded(true)
                    LinDoDiagnosticLogger.info(
                        DiagnosticCategory.NETWORK,
                        "SiteVerify",
                        "Site requested verification (method=$method, status=${resolvedResult.first}, replay=false)"
                    )
                    if (page != null && resolvedResult.first == 403 && resolvedResult.second.startsWith(CF_MITIGATED_CHALLENGE_PREFIX) &&
                        canPresentSiteVerification(isReply)
                    ) {
                        activityScope.launch(Dispatchers.Main.immediate) {
                            verifyInteractiveChallengeSession(presentation = VerifyPresentation.BLOCKING)
                        }
                    }
                }
            }
        }
        return resolvedResult
    }

    private suspend fun fetchBinaryViaGeckoBridge(
        url: String
    ): UserApiKeyAuthManager.BinaryHttpPayload? {
        if (LinuxDoRepository.shouldPauseForSiteVerification(url)) {
            return null
        }
        if (pendingTransportRecycleOnNextUse && !isFinishing && !isDestroyed) {
            pendingTransportRecycleOnNextUse = false
            EchGatewayManager.awaitReconcileAndProxyReady()
            GeckoBridgeEngine.rebuildBridgeSession(reason = "pending_network_recycle", force = true)
        }
        if (!GeckoBridgeEngine.isReadyNow()) {
            val ready = GeckoBridgeEngine.awaitReady(timeoutMs = 8_000L)
            if (!ready) {
                if (!UserPresenceService.isForeground) return null
                val recovered = !isFinishing && !isDestroyed &&
                    GeckoBridgeEngine.rebuildBridgeSession(reason = "ready_await_timeout", force = false)
                if (!recovered) return null
            }
        }

        val maxBridgeBytes = 15 * 1024 * 1024
        val lowerUrl = url.lowercase()
        val forceCache = "/user_avatar/" in lowerUrl ||
            "/letter_avatar_proxy/" in lowerUrl ||
            "/images/emoji/" in lowerUrl ||
            "/svg-sprite/" in lowerUrl
        val skipRetry = "/letter_avatar_proxy/" in lowerUrl ||
            "/images/emoji/" in lowerUrl ||
            "/svg-sprite/" in lowerUrl

        var fgYieldMs = 0L
        while (fgYieldMs < 240L && LinuxDoRepository.hasInFlightForegroundApi()) {
            delay(80L)
            fgYieldMs += 80L
        }
        val mediaLaneSemaphore = when {
            "/images/emoji/" in lowerUrl || "/svg-sprite/" in lowerUrl || "twemoji" in lowerUrl || "noto" in lowerUrl -> bridgeEmojiSemaphore
            "/user_avatar/" in lowerUrl || "/letter_avatar" in lowerUrl -> bridgeAvatarSemaphore
            else -> bridgeMediaSemaphore
        }
        mediaLaneSemaphore.acquire()
        val resp = try {
            val mediaPaceDelayMs = NetworkPolicyEngine.mediaTokenBucket.reserveDelayMs()
            if (mediaPaceDelayMs > 0L) delay(mediaPaceDelayMs)
            GeckoBridgeEngine.fetchBinary(
                url = url,
                forceCache = forceCache,
                skipRetry = skipRetry,
                maxBytes = maxBridgeBytes,
                timeoutMs = 12_500L
            )
        } finally {
            mediaLaneSemaphore.release()
        } ?: return null

        if (resp.status in 200..299) {
            NetworkPolicyEngine.mediaTokenBucket.onSuccess2xx()
        } else if (resp.status == 429) {
            NetworkPolicyEngine.mediaTokenBucket.onTrue429()
        }
        if (resp.status <= 0) return null
        if (resp.status !in 200..299) {
            return UserApiKeyAuthManager.BinaryHttpPayload(resp.status, resp.contentType, ByteArray(0))
        }
        if (resp.bytes.isEmpty()) return null
        return UserApiKeyAuthManager.BinaryHttpPayload(resp.status, resp.contentType, resp.bytes)
    }

    fun isChallengeResponse(candidate: Pair<Int, String>?): Boolean {
        if (candidate == null) return false
        return candidate.first in setOf(403, 429, 503) &&
            !LinuxDoRepository.isLocalPausedVerificationResponse(candidate.second) &&
            (candidate.second.startsWith(CF_MITIGATED_CHALLENGE_PREFIX) ||
                looksLikeCloudflareChallenge(candidate.second))
    }

    private suspend fun executeMultipartUploadViaGeckoBridge(
        fileName: String,
        mimeType: String,
        base64Bytes: String
    ): Pair<Int, String>? {
        val rawBytes = withContext(Dispatchers.Default) {
            runCatching { android.util.Base64.decode(base64Bytes, android.util.Base64.DEFAULT) }.getOrNull()
        } ?: return null
        return executeMultipartUploadViaGeckoBridge(fileName, mimeType, rawBytes)
    }

    private suspend fun executeMultipartUploadViaGeckoBridge(
        fileName: String,
        mimeType: String,
        rawBytes: ByteArray
    ): Pair<Int, String>? {
        val coordinator = NetworkPolicyEngine.verifyCoordinator
        val callerDeadline = kotlin.coroutines.coroutineContext[ActiveCallDeadlineContext]?.deadline
        if (coordinator.isActive()) {
            callerDeadline?.pause()
            try {
                coordinator.awaitActiveFlightIfAny(upgradeTo = VerifyPresentation.BLOCKING)
                awaitVerifyCompletionCookieSync()
            } finally {
                callerDeadline?.resume()
            }
        }
        if (pendingTransportRecycleOnNextUse && !isFinishing && !isDestroyed) {
            pendingTransportRecycleOnNextUse = false
            EchGatewayManager.awaitReconcileAndProxyReady()
            GeckoBridgeEngine.rebuildBridgeSession(reason = "pending_network_recycle", force = true)
        }
        if (!GeckoBridgeEngine.isReadyNow()) {
            val ready = GeckoBridgeEngine.awaitReady(timeoutMs = 8_000L)
            if (!ready) {
                val recovered = UserPresenceService.isForeground &&
                    !isFinishing &&
                    !isDestroyed &&
                    GeckoBridgeEngine.rebuildBridgeSession(reason = "ready_await_timeout", force = false)
                if (!recovered) return null
            }
        }

        bridgeForegroundHttpSemaphore.acquire()
        return try {
            val snapshot = GeckoCookieStore.ensureAuthCookies(
                isAuthorized = UserApiKeyAuthManager.isAuthorized(),
                stage = "upload"
            )
            if (snapshot.rawHeader.isNotBlank()) {
                CookieSentinel.syncFromAuthoritativeBrowserCookieString(snapshot.rawHeader)
            }
            val initialCachedCsrf = LinuxDoRepository.getCachedCsrfToken().orEmpty()
            val currentCsrfOwner = csrfOwnerTag(snapshot.rawHeader)
            val hasBrowserSessionCookie = snapshot.hasValidCookie("_t")
            if (UserPresenceService.isForeground) {
                GeckoBridgeEngine.setActive(true)
            }
            val resp = GeckoBridgeEngine.uploadMultipart(
                fileName = fileName,
                mimeType = mimeType,
                rawBytes = rawBytes,
                hasBrowserSessionCookie = hasBrowserSessionCookie,
                csrfOwnerTag = currentCsrfOwner,
                initialCachedCsrf = initialCachedCsrf,
                onCsrfUpdated = { token ->
                    val clean = token.trim()
                    LinuxDoRepository.updateCsrfToken(clean.takeIf { it.isNotEmpty() })
                },
                timeoutMs = 92_000L
            )
            val afterSnapshot = runCatching { GeckoCookieStore.readSnapshot("https://linux.do/") }.getOrNull()
            if (afterSnapshot != null && afterSnapshot.rawHeader.isNotBlank()) {
                CookieSentinel.syncFromAuthoritativeBrowserCookieString(afterSnapshot.rawHeader)
                lastObservedCookieSnapshot = afterSnapshot.rawHeader
            }
            if (resp.status == GeckoBridgeEngine.REBUILD_ABORTED_STATUS) return null
            val isChallengeMitigated = resp.cfMitigated.contains("challenge", ignoreCase = true)
            if (resp.status == 429) {
                NetworkPolicyEngine.apiTokenBucket.onTrue429()
                val errorJson = resp.body.takeIf { !isChallengeMitigated && it.trimStart().startsWith("{") }
                LinuxDoRepository.recordServerRateLimit(resp.retryAfter, errorJson)
            }
            val tagAsChallenge = isChallengeMitigated &&
                resp.status in setOf(403, 429, 503) &&
                !resp.body.trimStart().startsWith("{")
            val body = if (tagAsChallenge) "$CF_MITIGATED_CHALLENGE_PREFIX${resp.body}" else resp.body
            resp.status to body
        } finally {
            bridgeForegroundHttpSemaphore.release()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        debugPreviewGeneration++
        setIntent(intent)
        handleIncomingAuthIntent(intent)
    }

    private fun handleIncomingAuthIntent(intent: Intent?) {
        val dataUri = intent?.data?.toString() ?: return
        if (dataUri.startsWith("discourse://auth_redirect") ||
            dataUri.startsWith("lindo://auth_redirect")
        ) {
            val handled = UserApiKeyAuthManager.handleAuthRedirectUri(dataUri) {
                android.widget.Toast.makeText(this, "授权返回缺少有效的一次性登录码，请重新授权", android.widget.Toast.LENGTH_LONG).show()
            }
            LinDoDiagnosticLogger.info(DiagnosticCategory.AUTH, "BrowserAuth", "Browser callback processed (accepted=$handled)")
            intent.data = null
            if (handled) {
                persistSessionToDisk()
            }
        } else if (QrLoginManager.isQrLoginUri(dataUri)) {
            val accepted = QrLoginManager.acceptScannedQrPayload(dataUri)
            intent.data = null
            if (accepted.isSuccess) {
                persistSessionToDisk()
            } else {
                LinDoDiagnosticLogger.warn(
                    DiagnosticCategory.AUTH,
                    "QrLogin",
                    "Rejected incoming QR deep link: ${accepted.exceptionOrNull()?.message ?: "invalid"}"
                )
            }
        }
    }

    private suspend fun replaceAccountCookies(raw: String) {
        withContext(Dispatchers.Main) {
            passedWebSession = null
            clearTempPreVerifyCfBackup()
            PlatformSessionRecovery.forumConnection.reset()
        }
        GeckoBridgeEngine.clearCachedCsrf()
        val replaced = GeckoCookieStore.replaceAccountCookies(raw)
        check(replaced) { "Account cookie replacement failed" }
        val expected = getCookieValue(raw, "_t").orEmpty()
        val after = GeckoCookieStore.readSnapshot("https://linux.do/")
        check(after.lastValueOf("_t").orEmpty() == expected) { "Account cookie replacement failed" }
        check(GeckoBridgeEngine.rebuildBridgeSession(reason = "account_changed", force = true)) {
            "Account transport did not become ready"
        }
    }

    private fun restoreSessionFromDisk() {
        runCatching {
            val nativeUa = GeckoRuntimeHost.defaultUserAgent()
            val previousPersistedUa = prefs.getString("user_agent", null)
            UserApiKeyAuthManager.customUserAgent = nativeUa
            if (!previousPersistedUa.isNullOrBlank() && previousPersistedUa != nativeUa) {
                prefs.edit().putString("user_agent", nativeUa).apply()
            }

            val savedClientId = prefs.getString("client_id", null)
            if (!savedClientId.isNullOrBlank()) {
                UserApiKeyAuthManager.restoreClientId(savedClientId)
            } else {
                prefs.edit().putString("client_id", UserApiKeyAuthManager.getClientId()).apply()
            }
            val savedQrClientId = prefs.getString("qr_client_id", null)
            if (!savedQrClientId.isNullOrBlank()) {
                UserApiKeyAuthManager.restoreQrClientId(savedQrClientId)
            } else {
                prefs.edit().putString("qr_client_id", UserApiKeyAuthManager.getOrCreateQrClientId()).apply()
            }

            val savedPendingPrivKey = prefs.getString("pending_rsa_priv_b64", null)
            val savedPendingNonce = prefs.getString("pending_rsa_nonce", null)
            UserApiKeyAuthManager.restorePendingPrivateKeyBase64(savedPendingPrivKey, savedPendingNonce, prefs.getLong("pending_rsa_created_at", 0L))

            UserApiKeyAuthManager.uiFontScale = AppAppearance.restoreFontScale(
                if (prefs.contains("ui_font_scale_v4")) prefs.getFloat("ui_font_scale_v4", 1f) else null,
                if (prefs.contains("ui_font_scale_v3")) prefs.getFloat("ui_font_scale_v3", 1f) else null,
                prefs.getFloat("ui_font_scale_v2", 0.92f)
            )
            UserApiKeyAuthManager.uiDarkTheme = prefs.getBoolean("ui_dark_theme", false)
            UserApiKeyAuthManager.uiEnableAnimations = prefs.getBoolean("ui_enable_animations", true)
            UserApiKeyAuthManager.uiThemeAccent = prefs.getString("ui_theme_accent", "WARM_ORANGE") ?: "WARM_ORANGE"
            UserApiKeyAuthManager.uiCompactFeed = prefs.getBoolean("ui_compact_feed", true)
            UserApiKeyAuthManager.uiHomeSearchExpanded = prefs.getBoolean("ui_home_search_expanded", true)
            UserApiKeyAuthManager.uiSplitFraction = prefs.getFloat("ui_split_fraction", 0.5f).coerceIn(0.28f, 0.62f)
            UserApiKeyAuthManager.uiWideSplitEnabled = prefs.getBoolean("ui_wide_split", true)
            LinuxDoRepository.restoreReadTopics(prefs.getString("read_topic_posts", null))
            prefs.edit().remove("discourse_fp_plugin_url").apply()

            val savedApiKey = prefs.getString("api_key", null)
            val username = prefs.getString("username", null)
            val displayName = prefs.getString("display_name", null)
            val avatarTemplate = prefs.getString("avatar_template", null)
            val trustLevel = prefs.getInt("trust_level", 1)
            val userId = prefs.getInt("user_id", 0)
            val userTitle = prefs.getString("user_title", null)

            val userProfile = if (!username.isNullOrBlank() && username != "linuxdo_user") {
                AuthenticatedUserProfile(
                    userId = userId,
                    username = username,
                    displayName = displayName ?: username,
                    avatarTemplate = avatarTemplate.orEmpty(),
                    animatedAvatar = prefs.getString("animated_avatar", null),
                    userTitle = userTitle,
                    canUseTemplates = if (prefs.contains("can_use_templates")) prefs.getBoolean("can_use_templates", false) else null,
                    trustLevel = trustLevel
                )
            } else {
                null
            }

            clearTempPreVerifyCfBackup()
            val cachedBrowserCookies = GeckoCookieStore.cachedSnapshot.rawHeader
            val savedCookies = prefs.getString("raw_cookies", "").orEmpty()
            val authoritativeCookies = sessionCookiesForRestore(cachedBrowserCookies, savedCookies)

            UserApiKeyAuthManager.restorePersistedSession(
                profile = userProfile,
                apiKey = savedApiKey,
                rawCookies = authoritativeCookies
            )
            if (UserApiKeyAuthManager.isAuthorized()) {
                prefs.getInt("unread_notifications", 0)
                    .takeIf { it > 0 }
                    ?.let { UserApiKeyAuthManager.updateCachedUnreadNotifications(it) }
            }
        }
    }

    private fun persistSessionToDisk(snapshotOverride: GeckoCookieSnapshot? = null) {
        runCatching {
            val latestBrowserCookies = (snapshotOverride ?: GeckoCookieStore.cachedSnapshot).rawHeader
            if (latestBrowserCookies.isNotBlank()) {
                CookieSentinel.syncFromAuthoritativeBrowserCookieString(latestBrowserCookies)
            }

            val editor = prefs.edit()
            val user = UserApiKeyAuthManager.currentUser?.takeIf { it.username != "linuxdo_user" }
            val apiKey = UserApiKeyAuthManager.getApiKey()
            val mergedCookieHeader = CookieSentinel.buildCookieHeader(targetHost = "linux.do")
            if (mergedCookieHeader.isNotBlank() &&
                (user != null || !apiKey.isNullOrBlank() || hasCookieNamed(mergedCookieHeader, "_t"))
            ) {
                editor.putString("raw_cookies", mergedCookieHeader)
            } else {
                editor.remove("raw_cookies")
            }
            editor.putString("api_key", apiKey)
            val pendingPrivKey = UserApiKeyAuthManager.exportPendingPrivateKeyBase64()
            editor.putString("pending_rsa_priv_b64", pendingPrivKey)
            editor.putString("client_id", UserApiKeyAuthManager.getClientId())
            editor.putString("user_agent", UserApiKeyAuthManager.customUserAgent)
            if (user != null) {
                editor.putInt("user_id", user.userId)
                editor.putString("username", user.username)
                editor.putString("display_name", user.displayName)
                editor.putString("avatar_template", user.avatarTemplate)
                editor.putString("animated_avatar", user.animatedAvatar)
                editor.putString("user_title", user.userTitle)
                if (user.canUseTemplates == null) editor.remove("can_use_templates")
                else editor.putBoolean("can_use_templates", user.canUseTemplates)
                editor.putInt("trust_level", user.trustLevel)
                editor.putInt("unread_notifications", UserApiKeyAuthManager.cachedUnreadNotificationCount)
            } else {
                editor.remove("user_id")
                editor.remove("username")
                editor.remove("display_name")
                editor.remove("avatar_template")
                editor.remove("animated_avatar")
                editor.remove("user_title")
                editor.remove("can_use_templates")
                editor.remove("trust_level")
                if (UserApiKeyAuthManager.isAuthorized()) {
                    editor.putInt("unread_notifications", UserApiKeyAuthManager.cachedUnreadNotificationCount)
                } else {
                    editor.remove("unread_notifications")
                }
            }
            check(editor.commit()) { "Could not persist account session" }
        }
    }

    private suspend fun importPrivateDebugCookies() {
        val source = java.io.File(filesDir, "lindo-session-import.json")
        if (!source.isFile) return
        try {
            val entries = withContext(Dispatchers.IO) { JSONArray(source.readText()) }
            GeckoRuntimeHost.awaitExtension(timeoutMs = 10_000L)
            val accepted = GeckoCookieStore.importDebugCookieEntries(entries)
            CookieSentinel.clear()
            if (accepted.isNotEmpty()) {
                val joined = accepted.joinToString("; ")
                CookieSentinel.ingestRawCookieString(joined)
                prefs.edit().putString("raw_cookies", joined).apply()
            }
            GeckoBridgeEngine.rebuildBridgeSession(reason = "debug_cookie_import", force = true)
            withContext(Dispatchers.IO) { LinuxDoRepository.fetchCurrentUserProfile() }
            val latest = runCatching { GeckoCookieStore.readSnapshot("https://linux.do/") }.getOrNull()
            persistSessionToDisk(latest)
            UserApiKeyAuthManager.onAuthStateChanged?.invoke()
        } finally {
            withContext(Dispatchers.IO) { source.delete() }
        }
    }

    private fun computeTransportSignature(
        cm: ConnectivityManager,
        network: Network?,
        caps: NetworkCapabilities?
    ): String {
        if (network == null || caps == null) return ""
        val transports = buildList {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cell")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("eth")
        }.joinToString(",")
        val lp = runCatching { cm.getLinkProperties(network) }.getOrNull()
        val iface = lp?.interfaceName.orEmpty()
        val dns = lp?.dnsServers?.joinToString(",") { it.hostAddress.orEmpty() }.orEmpty()
        return "$transports|$iface|$dns"
    }

    @Volatile
    private var unconfirmedRestoredTempCf: String? = null

    internal fun clearTempPreVerifyCfBackup() {
        unconfirmedRestoredTempCf = null
        runCatching {
            if (prefs.contains("pre_verify_temp_cf_value") ||
                prefs.contains("pre_verify_temp_cf_spec") ||
                prefs.contains("pre_verify_temp_cf_saved_at_ms")
            ) {
                prefs.edit()
                    .remove("pre_verify_temp_cf_value")
                    .remove("pre_verify_temp_cf_spec")
                    .remove("pre_verify_temp_cf_saved_at_ms")
                    .commit()
            }
        }
    }

    private suspend fun handleNetworkRestoreRecycle() {
        EchGatewayManager.awaitReconcileAndProxyReady()
        val routeFlipped = EchGatewayManager.consumeRouteStackFlip()
        pendingVpnRouteFlipped = false
        if (routeFlipped) {
            pendingTransportRecycleOnNextUse = true
        }
        ensureHealthyBridge(forceReload = false)
        withContext(Dispatchers.Main) {
            UserApiKeyAuthManager.notifyNetworkRestored()
        }
    }

    private fun dispatchNetworkRestoreRecycle() {
        EchGatewayManager.refreshStatusAsync()
        val now = System.currentTimeMillis()
        val elapsed = now - lastNetworkRestoreNotifyAtMs
        if (elapsed >= 2_500L) {
            trailingNetworkRestoreJob?.cancel()
            trailingNetworkRestoreJob = null
            lastNetworkRestoreNotifyAtMs = now
            activityScope.launch {
                handleNetworkRestoreRecycle()
            }
        } else {
            val waitMs = (2_500L - elapsed).coerceAtLeast(600L)
            trailingNetworkRestoreJob?.cancel()
            trailingNetworkRestoreJob = activityScope.launch {
                delay(waitMs)
                lastNetworkRestoreNotifyAtMs = System.currentTimeMillis()
                handleNetworkRestoreRecycle()
            }
        }
    }

    private fun registerNetworkRecoveryMonitor() {
        if (connectivityCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                if (network.networkHandle == activeValidatedNetworkHandle) {
                    val prevSig = activeTransportSignature.ifBlank { "none" }
                    activeValidatedNetworkHandle = 0L
                    activeTransportSignature = ""
                    hadNetworkInterruption = true
                    LinDoDiagnosticLogger.warn(
                        DiagnosticCategory.NETWORK,
                        "NetMonitor",
                        "Active network lost (prev=$prevSig)"
                    )
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val hasValidatedInternet =
                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (!hasValidatedInternet) {
                    if (network.networkHandle == activeValidatedNetworkHandle) {
                        hadNetworkInterruption = true
                    }
                    return
                }
                val handle = network.networkHandle
                val rawSig = computeTransportSignature(cm, network, networkCapabilities)
                val effectiveSig = NetworkPolicyEngine.normalizeEffectiveNetworkSignature(rawSig)
                val physNow = NetworkPolicyEngine.extractPhysicalTransportSet(rawSig)
                if (activeValidatedNetworkHandle == 0L && !hadNetworkInterruption) {
                    activeValidatedNetworkHandle = handle
                    activeTransportSignature = rawSig
                    lastCommittedEffectiveNetSig = effectiveSig
                    lastCommittedPhysicalTransports = physNow
                    return
                }
                val wasInterrupted = hadNetworkInterruption
                activeValidatedNetworkHandle = handle
                activeTransportSignature = rawSig
                hadNetworkInterruption = false
                if (!wasInterrupted && effectiveSig == lastCommittedEffectiveNetSig) {
                    if (physNow.isNotEmpty() &&
                        lastCommittedPhysicalTransports.isNotEmpty() &&
                        physNow != lastCommittedPhysicalTransports
                    ) {
                        physicalUplinkDebounceJob?.cancel()
                        physicalUplinkDebounceJob = activityScope.launch {
                            delay(2_000L)
                            val settledRaw = activeTransportSignature
                            val settledPhys = NetworkPolicyEngine.extractPhysicalTransportSet(settledRaw)
                            if (settledPhys.isEmpty() || settledPhys == lastCommittedPhysicalTransports) return@launch
                            val prevPhys = lastCommittedPhysicalTransports
                            lastCommittedPhysicalTransports = settledPhys
                            pendingTransportRecycleOnNextUse = true
                            NetworkPolicyEngine.resetOnNetworkChange()
                            PlatformSessionRecovery.forumConnection.clearIfNotChecking()
                            LinDoDiagnosticLogger.info(
                                DiagnosticCategory.NETWORK,
                                "NetMonitor",
                                "Physical uplink changed under VPN ($prevPhys -> $settledPhys, raw=$settledRaw)"
                            )
                            dispatchNetworkRestoreRecycle()
                        }
                    } else if (physNow == lastCommittedPhysicalTransports) {
                        physicalUplinkDebounceJob?.cancel()
                    }
                    return
                }
                physicalUplinkDebounceJob?.cancel()
                networkChangeDebounceJob?.cancel()
                networkChangeDebounceJob = activityScope.launch {
                    delay(400L)
                    val settledRaw = activeTransportSignature.ifBlank { rawSig }
                    val settledEffective = NetworkPolicyEngine.normalizeEffectiveNetworkSignature(settledRaw)
                    if (!wasInterrupted && settledEffective == lastCommittedEffectiveNetSig) return@launch
                    val prevSig = lastCommittedEffectiveNetSig.ifBlank { "none" }
                    lastCommittedEffectiveNetSig = settledEffective
                    lastCommittedPhysicalTransports = NetworkPolicyEngine.extractPhysicalTransportSet(settledRaw)
                    if (prevSig != "none" && prevSig.contains("vpn") != settledEffective.contains("vpn")) {
                        pendingVpnRouteFlipped = true
                    }
                    NetworkPolicyEngine.resetOnNetworkChange()
                    PlatformSessionRecovery.forumConnection.clearIfNotChecking()
                    val healthLine = NetworkPolicyEngine.buildHealthSnapshot(
                        profileName = "gecko_default",
                        webViewGeneration = GeckoBridgeEngine.bridgeGeneration.toInt(),
                        networkSignature = settledRaw
                    ).toDiagnosticLine()
                    LinDoDiagnosticLogger.info(
                        DiagnosticCategory.NETWORK,
                        "NetMonitor",
                        "Network changed ($prevSig -> $settledEffective, raw=$settledRaw, interrupted=$wasInterrupted) [$healthLine]"
                    )
                    dispatchNetworkRestoreRecycle()
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
                if (network.networkHandle != activeValidatedNetworkHandle || activeValidatedNetworkHandle == 0L) return
                val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return
                val hasValidatedInternet =
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (!hasValidatedInternet) return
                val rawSig = computeTransportSignature(cm, network, caps)
                val effectiveSig = NetworkPolicyEngine.normalizeEffectiveNetworkSignature(rawSig)
                activeTransportSignature = rawSig
                if (lastCommittedEffectiveNetSig.isNotEmpty() && effectiveSig != lastCommittedEffectiveNetSig) {
                    networkChangeDebounceJob?.cancel()
                    networkChangeDebounceJob = activityScope.launch {
                        delay(400L)
                        val settledRaw = activeTransportSignature.ifBlank { rawSig }
                        val settledEffective = NetworkPolicyEngine.normalizeEffectiveNetworkSignature(settledRaw)
                        if (settledEffective == lastCommittedEffectiveNetSig) return@launch
                        val prevSig = lastCommittedEffectiveNetSig
                        lastCommittedEffectiveNetSig = settledEffective
                        if (prevSig.contains("vpn") != settledEffective.contains("vpn")) {
                            pendingVpnRouteFlipped = true
                        }
                        LinDoDiagnosticLogger.info(
                            DiagnosticCategory.NETWORK,
                            "NetMonitor",
                            "Link properties changed ($prevSig -> $settledEffective, raw=$settledRaw)"
                        )
                        dispatchNetworkRestoreRecycle()
                    }
                }
            }
        }
        val initialNet = runCatching { cm.activeNetwork }.getOrNull()
        val initialCaps = runCatching { initialNet?.let { cm.getNetworkCapabilities(it) } }.getOrNull()
        val initiallyValidated = initialCaps != null &&
            initialCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            initialCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        if (initiallyValidated && initialNet != null) {
            activeValidatedNetworkHandle = initialNet.networkHandle
            activeTransportSignature = computeTransportSignature(cm, initialNet, initialCaps)
            lastCommittedEffectiveNetSig = NetworkPolicyEngine.normalizeEffectiveNetworkSignature(activeTransportSignature)
            lastCommittedPhysicalTransports = NetworkPolicyEngine.extractPhysicalTransportSet(activeTransportSignature)
            hadNetworkInterruption = false
        } else {
            activeValidatedNetworkHandle = 0L
            activeTransportSignature = ""
            lastCommittedEffectiveNetSig = ""
            lastCommittedPhysicalTransports = ""
            hadNetworkInterruption = true
        }
        runCatching {
            cm.registerDefaultNetworkCallback(callback)
            connectivityCallback = callback
        }
    }

    private fun unregisterNetworkRecoveryMonitor() {
        networkChangeDebounceJob?.cancel()
        networkChangeDebounceJob = null
        physicalUplinkDebounceJob?.cancel()
        physicalUplinkDebounceJob = null
        trailingNetworkRestoreJob?.cancel()
        trailingNetworkRestoreJob = null
        val cb = connectivityCallback ?: return
        connectivityCallback = null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    override fun onDestroy() {
        unregisterNetworkRecoveryMonitor()
        pauseBridgeJob?.cancel()
        pauseBridgeJob = null
        activityScope.cancel()
        pendingMediaPickCallback = null
        pendingMultiMediaPickCallback = null
        pendingQrImageCallback = null
        if (activeInstance === this) {
            activeInstance = null
            SavedAccounts.refreshBrowserCookies = null
            SavedAccounts.replaceBrowserCookies = null
            AppAppearance.onPersist = null
            AppAppearance.onApplyIconAppearance = null
            do_.linux.lindo.core.compose.LocalComposerDrafts.onPersist = null
            do_.linux.lindo.core.connect.ConnectReportCache.onPersist = null
            UserApiKeyAuthManager.onPersistPendingKey = null
            UserApiKeyAuthManager.openExternalUrlLauncher = null
            UserApiKeyAuthManager.openAuthTabLauncher = null
            UserApiKeyAuthManager.onPersistQrClientId = null
            UserApiKeyAuthManager.onPersistSession = null
            UserApiKeyAuthManager.onPersistReadTopics = null
            UserApiKeyAuthManager.onPersistUiPrefs = null
            UserApiKeyAuthManager.onPersistThemeAndDensity = null
            UserApiKeyAuthManager.onPersistHomeSearchExpanded = null
            UserApiKeyAuthManager.onPersistSplitFraction = null
            UserApiKeyAuthManager.onPrepareManualRecovery = null
            UserApiKeyAuthManager.onPrepareFreshAuthExchange = null
            UserApiKeyAuthManager.onSyncCookieToPlatform = null
            UserApiKeyAuthManager.onLogoutPlatformClear = null
            UserApiKeyAuthManager.webViewHttpExecutor = null
            UserApiKeyAuthManager.webViewJsonFetcher = null
            UserApiKeyAuthManager.webViewBinaryFetcher = null
            PlatformMediaPicker.launchPicker = null
            PlatformMediaPicker.webViewBinaryUploadExecutor = null
            PlatformMediaPicker.webViewUploadExecutor = null
            PlatformWebLoginHost.webLoginRenderer = null
            PlatformQrScanner.scannerContent = null
            PlatformQrScanner.pickImageAndDecodeQr = null
            UserApiKeyAuthManager.onRequestClearancePrewarm = null
            PlatformSessionRecovery.verifySession = null
            PlatformSessionRecovery.checkForumConnection = null
            PlatformSessionRecovery.forumConnection.reset()
            PlatformSessionRecovery.onExpandVerifyPill = null
            if (!isChangingConfigurations) {
                GeckoBridgeEngine.shutdownBridgeSession()
            }
        }
        iconManager.flushPendingOnBackground(isChangingConfigurations)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        sampleRuntimeCookie("resume")
        tryResumePendingApkInstall()
        pauseBridgeJob?.cancel()
        pauseBridgeJob = null
        val pausedAt = lastPausedAtEpochMs
        lastPausedAtEpochMs = 0L
        UserPresenceService.setAppForeground(true)
        EchGatewayManager.refreshStatusAsync()
        requestHighRefreshRateDisplay()
        GeckoBridgeEngine.setActive(true)
        runCatching { activeModalSession?.setActive(true) }

        val pausedMs = if (pausedAt > 0L) (System.currentTimeMillis() - pausedAt).coerceAtLeast(0L) else 0L
        var reapedStale = 0
        if (pausedMs >= 60_000L && !NetworkRecoveryPolicy.androidVerifying) {
            PlatformSessionRecovery.dismissStaleVerifyModalOnLongResume?.invoke()
        }
        if (pausedMs >= 15_000L) {
            reapedStale = GeckoBridgeEngine.abortPendingHttpRequests(
                tag = "stale_after_pause",
                extraInfo = "pausedMs=${pausedMs}ms"
            ) { isBg, isRead, ageMs ->
                val maxAge = if (isRead || isBg) 12_000L else 20_000L
                ageMs >= maxAge
            }
        }
        if (pausedMs >= 5_000L || reapedStale > 0) {
            LinDoDiagnosticLogger.info(
                DiagnosticCategory.SYSTEM,
                "Lifecycle",
                "App resumed after ${pausedMs / 1000L}s (reapedStale=$reapedStale, pendingHttp=${GeckoBridgeEngine.pendingHttpCount()}, net=${activeTransportSignature.ifBlank { "none" }}, gen=${GeckoBridgeEngine.bridgeGeneration})"
            )
        }
        if (pausedMs >= 300_000L) {
            pendingTransportRecycleOnNextUse = true
        }
        if (pausedMs >= 60_000L) {
            activityScope.launch {
                ensureHealthyBridge(forceReload = false)
                runCatching {
                    val snap = GeckoCookieStore.ensureAuthCookies(
                        isAuthorized = UserApiKeyAuthManager.isAuthorized(),
                        stage = "resume_long"
                    )
                    observeRuntimeCookie(snap, "resume_long")
                }
            }
        }
        NetworkPolicyEngine.consumePendingInteractiveVerify()
    }

    override fun onPause() {
        sampleRuntimeCookie("pause")
        lastPausedAtEpochMs = System.currentTimeMillis()
        val firstPoppedBatch = ScreenTrackEngine.flushCurrentTopic()
        UserPresenceService.setAppForeground(false)
        runCatching {
            do_.linux.lindo.core.compose.LocalComposerDrafts.flushPendingPersist()
            persistSessionToDisk()
        }
        // 切后台前主动释放仍在途的后台轮询/草稿及图片二进制拉取
        GeckoBridgeEngine.abortPendingHttpRequests(tag = "app_paused") { isBg, isRead, _ -> isBg && isRead }
        GeckoBridgeEngine.abortPendingBinaryRequests()
        val hasTimingFlush = firstPoppedBatch != null || ScreenTrackEngine.hasPendingWork()
        pauseBridgeJob?.cancel()
        if (hasTimingFlush && UserApiKeyAuthManager.isAuthorized() && GeckoBridgeEngine.isReadyNow()) {
            pauseBridgeJob = activityScope.launch {
                try {
                    withTimeoutOrNull(500L) {
                        var next = firstPoppedBatch ?: ScreenTrackEngine.popNextSendableBatch()
                        while (next != null) {
                            val batch = next
                            var status: Int? = null
                            try {
                                status = LinuxDoRepository.sendTopicTimings(batch)
                            } finally {
                                ScreenTrackEngine.onBatchSendResult(batch, status)
                            }
                            if (status == null || status !in 200..299) break
                            next = ScreenTrackEngine.popNextSendableBatch()
                        }
                    }
                } finally {
                    if (!UserPresenceService.isForeground) {
                        GeckoBridgeEngine.setActive(false)
                        runCatching { activeModalSession?.setActive(false) }
                    }
                }
            }
        } else {
            if (firstPoppedBatch != null) {
                ScreenTrackEngine.consolidateBatch(
                    firstPoppedBatch.topicId,
                    firstPoppedBatch.topicTimeMs,
                    firstPoppedBatch.timingsMs
                )
            }
            GeckoBridgeEngine.setActive(false)
            runCatching { activeModalSession?.setActive(false) }
        }
        super.onPause()
    }

    override fun onStop() {
        GeckoBridgeEngine.abortPendingHttpRequests(tag = "app_paused") { isBg, _, _ -> isBg }
        super.onStop()
        iconManager.flushPendingOnBackground(isChangingConfigurations)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        UserPresenceService.markUserActivity()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN &&
            event.keyCode != android.view.KeyEvent.KEYCODE_BACK &&
            event.keyCode != android.view.KeyEvent.KEYCODE_VOLUME_UP &&
            event.keyCode != android.view.KeyEvent.KEYCODE_VOLUME_DOWN
        ) {
            val imeOpen = runCatching {
                androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView)
                    ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
            }.getOrDefault(false)
            if (imeOpen) {
                NetworkPolicyEngine.noteUserTyping()
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
