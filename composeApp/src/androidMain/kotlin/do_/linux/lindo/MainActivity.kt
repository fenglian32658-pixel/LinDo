package do_.linux.lindo

import do_.linux.lindo.ui.VerificationDialogResult
import do_.linux.lindo.ui.PlatformSessionRecovery
import do_.linux.lindo.core.network.AndroidForumRead
import do_.linux.lindo.core.network.AndroidVerificationTarget
import do_.linux.lindo.core.network.ForumConnectionStage
import coil3.disk.directory
import do_.linux.lindo.core.network.SavedAccounts
import do_.linux.lindo.core.network.AccountSessionGate

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceError
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import do_.linux.lindo.core.network.AuthenticatedUserProfile
import do_.linux.lindo.core.network.CF_MITIGATED_CHALLENGE_PREFIX
import do_.linux.lindo.core.network.CfClearanceAuthority
import do_.linux.lindo.core.network.CookieSentinel
import do_.linux.lindo.core.network.NetworkRecoveryPolicy
import do_.linux.lindo.core.network.LinuxDoRepository
import do_.linux.lindo.core.network.PlatformMediaPicker
import do_.linux.lindo.core.network.QrLoginManager
import do_.linux.lindo.core.network.UserApiKeyAuthManager
import do_.linux.lindo.ui.PlatformQrScanner
import do_.linux.lindo.core.site.LinuxDoSiteRules
import do_.linux.lindo.ui.AppAppearance
import do_.linux.lindo.ui.LinDoIconBackground
import do_.linux.lindo.ui.BackNavigationBridge
import do_.linux.lindo.ui.LinDoReadRegressionPreview
import do_.linux.lindo.ui.LinDoApp
import do_.linux.lindo.ui.LinDoBrandWordmark
import do_.linux.lindo.ui.LinDoMascotLoginTransitionView
import do_.linux.lindo.ui.LinDoLoadingIndicator
import do_.linux.lindo.ui.LinDoMascotGallery
import do_.linux.lindo.ui.LinDoMascotState
import do_.linux.lindo.ui.LinDoStatePanel
import do_.linux.lindo.ui.LocalLinDoDarkTheme
import do_.linux.lindo.ui.LinDoWelcomeScreen
import do_.linux.lindo.core.connect.ScreenTrackEngine
import do_.linux.lindo.core.connect.UserPresenceService
import do_.linux.lindo.core.copy.DebugPreviewScene
import do_.linux.lindo.core.copy.LinDoAuthCopy
import do_.linux.lindo.core.copy.LinDoCommonCopy
import do_.linux.lindo.core.copy.LinDoMessagesCopy
import do_.linux.lindo.core.copy.LinDoNetworkCopy
import do_.linux.lindo.core.diagnostics.DiagnosticCategory
import do_.linux.lindo.core.diagnostics.LinDoDiagnosticLogger
import do_.linux.lindo.core.update.AppUpdateManager
import do_.linux.lindo.ui.PlatformWebLoginHost
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONArray
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.cancel

internal data class HandoffVerifyMetadata(
    val preVerifyClearances: Set<String> = emptySet(),
    val backupClearance: String? = null,
    val backupWasChallenged: Boolean = false,
    val backupRawCfSpecs: List<String> = emptyList()
)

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

private fun getCookieValue(rawCookieHeader: String?, targetName: String): String? {
    return getAllCookieValues(rawCookieHeader, targetName).lastOrNull()
}

private fun hasCookieNamed(rawCookieHeader: String?, targetName: String): Boolean {
    val v = getCookieValue(rawCookieHeader, targetName) ?: return false
    return !(targetName == "_t" && v == "demo_session_token")
}

private fun csrfOwnerTag(rawCookieHeader: String?): String {
    val t = getCookieValue(rawCookieHeader, "_t")?.takeUnless { it == "demo_session_token" }.orEmpty()
    val fs = getCookieValue(rawCookieHeader, "_forum_session").orEmpty()
    return if (t.isEmpty() && fs.isEmpty()) "" else "${t.hashCode()}_${t.length}_${fs.hashCode()}_${fs.length}"
}

private fun releaseNativeWebView(view: WebView, rendererGone: Boolean = false) {
    (view.parent as? ViewGroup)?.removeView(view)
    if (!rendererGone) {
        view.stopLoading()
        view.removeJavascriptInterface("LinDoJsBridge")
        view.webChromeClient = null
        view.webViewClient = WebViewClient()
        view.loadUrl("about:blank")
    }
    view.destroy()
}

class MainActivity : ComponentActivity() {
    internal enum class WebViewHostRole {
        API_BRIDGE,
        SILENT_VERIFY,
        INTERACTIVE_MODAL,
        CONNECT_PROBE
    }

    internal fun interface WebViewTestInterceptor {
        fun intercept(role: WebViewHostRole, request: WebResourceRequest): android.webkit.WebResourceResponse?
    }

    companion object {
        private const val REBUILD_ABORTED_STATUS = -2
        private const val REBUILD_ABORTED_BODY = "__REBUILD_ABORTED__"
        private const val BRIDGE_BOOTSTRAP_PATH = "/__lindo_bridge__"
        private const val BRIDGE_BOOTSTRAP_URL = "https://linux.do/__lindo_bridge__"
        private const val BRIDGE_BOOTSTRAP_HTML =
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"referrer\" content=\"origin\"><link rel=\"icon\" href=\"data:,\"><title>Lindo</title></head><body></body></html>"

        private fun createSyntheticBridgeOriginResponse(): android.webkit.WebResourceResponse =
            android.webkit.WebResourceResponse(
                "text/html",
                "utf-8",
                200,
                "OK",
                mapOf("Cache-Control" to "no-store"),
                java.io.ByteArrayInputStream(BRIDGE_BOOTSTRAP_HTML.toByteArray(Charsets.UTF_8))
            )
        private const val ROTATED_PROFILE_PREFIX = "lindo_net_"

        @Volatile
        internal var activeInstance: MainActivity? = null

        @Volatile
        private var activeWebViewProfileName: String = androidx.webkit.Profile.DEFAULT_PROFILE_NAME

        @Volatile
        private var activeProfileCookieManager: CookieManager? = null

        @Volatile
        private var rotatedProfileSeq: Int = 0

        @Volatile
        private var lastProfileRotateAtMs: Long = 0L

        internal fun isMultiProfileSupported(): Boolean = runCatching {
            androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)
        }.getOrDefault(false)

        internal fun currentProfileName(): String = activeWebViewProfileName

        internal fun currentWebViewCookieManager(): CookieManager =
            activeProfileCookieManager ?: CookieManager.getInstance()

        /**
         * 专用后台 Looper 线程处理所有 Android `CookieManager` IPC（getCookie / setCookie / flush），
         * 彻底撤离 UI 主线程，杜绝 120Hz 滚动与 vsync 竞争。
         */
        private val cookieIoThread: android.os.HandlerThread by lazy {
            android.os.HandlerThread("LindoCookieIo").apply { start() }
        }

        private val cookieIoHandler: android.os.Handler by lazy {
            android.os.Handler(cookieIoThread.looper)
        }

        internal val cookieIoDispatcher: kotlinx.coroutines.CoroutineDispatcher by lazy {
            object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    cookieIoHandler.post(block)
                }
            }
        }

        internal fun postOnCookieIo(block: () -> Unit) {
            cookieIoHandler.post { runCatching(block) }
        }

        internal suspend fun <T> runOnCookieIo(block: suspend () -> T): T =
            withContext(cookieIoDispatcher) { block() }

        internal fun bindWebViewToActiveProfile(wv: WebView) {
            val profileName = activeWebViewProfileName
            if (profileName != androidx.webkit.Profile.DEFAULT_PROFILE_NAME && isMultiProfileSupported()) {
                runCatching { androidx.webkit.WebViewCompat.setProfile(wv, profileName) }
            }
        }

        /** 单实例静默→前台原位升舱暂存池：防止静默验证检测到交互式 Turnstile 后销毁并二次重载 `/challenge` */
        @Volatile
        private var handoffVerifyWebView: WebView? = null
        @Volatile
        private var handoffVerifyWebViewAtMs: Long = 0L
        @Volatile
        private var handoffVerifyTransportSig: String = ""
        @Volatile
        private var handoffVerifyMetadata: HandoffVerifyMetadata = HandoffVerifyMetadata()
        @Volatile
        private var lastTakenHandoffMetadata: HandoffVerifyMetadata? = null
        private val modalSessionNonceCounter = java.util.concurrent.atomic.AtomicLong(1L)

        /** 仅在 androidInstrumentedTest 中使用的内存级拦截钩子；生产环境恒为 null，绝不触碰系统网络或 VPN。 */
        @Volatile
        internal var webViewTestInterceptor: WebViewTestInterceptor? = null

        /** 仅在测试中记录首轮挑战提交跳转后（`postChallengeNavCount >= 1`）完成前遮罩意外提前跌落的次数。 */
        @Volatile
        internal var postChallengeMaskDropCountForTest: Int = 0

        internal fun nextModalSessionNonce(): Long = modalSessionNonceCounter.getAndIncrement()
        internal fun currentModalSessionNonceForTest(): Long = modalSessionNonceCounter.get() - 1L
        internal fun isApiWebViewReadyForTest(): Boolean {
            val inst = activeInstance ?: return false
            return inst.apiWebView != null && inst.apiWebViewReady.isCompleted && inst.apiWebViewOriginHealthy
        }
        internal fun currentApiWebViewGenerationForTest(): Long = activeInstance?.apiWebViewGeneration ?: 0L

        internal fun discardHandoffVerifyWebView() {
            handoffVerifyMetadata = HandoffVerifyMetadata()
            lastTakenHandoffMetadata = null
            val prev = handoffVerifyWebView ?: return
            handoffVerifyWebView = null
            handoffVerifyTransportSig = ""
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                runCatching { releaseNativeWebView(prev) }
            } else {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    runCatching { releaseNativeWebView(prev) }
                }
            }
        }

        internal fun stashHandoffVerifyWebView(
            wv: WebView,
            preVerifyClearances: Set<String> = emptySet(),
            backupClearance: String? = null,
            backupWasChallenged: Boolean = false,
            backupRawCfSpecs: List<String> = emptyList()
        ) {
            val prev = handoffVerifyWebView
            if (prev != null && prev !== wv) {
                runCatching { releaseNativeWebView(prev) }
            }
            (wv.parent as? ViewGroup)?.removeView(wv)
            handoffVerifyWebView = wv
            handoffVerifyWebViewAtMs = System.currentTimeMillis()
            handoffVerifyTransportSig = activeInstance?.activeTransportSignature.orEmpty()
            handoffVerifyMetadata = HandoffVerifyMetadata(
                preVerifyClearances = preVerifyClearances,
                backupClearance = backupClearance,
                backupWasChallenged = backupWasChallenged,
                backupRawCfSpecs = backupRawCfSpecs
            )
            // 8s 安全 TTL：若前台弹窗因用户切走/取消未接管，自动回收防止 WebView 泄漏或复用过期挑战态
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (handoffVerifyWebView === wv && System.currentTimeMillis() - handoffVerifyWebViewAtMs >= 7_500L) {
                    handoffVerifyWebView = null
                    handoffVerifyTransportSig = ""
                    handoffVerifyMetadata = HandoffVerifyMetadata()
                    runCatching { releaseNativeWebView(wv) }
                }
            }, 8_000L)
        }

        internal fun takeHandoffVerifyWebView(): WebView? {
            val wv = handoffVerifyWebView ?: return null
            val savedSig = handoffVerifyTransportSig
            val savedMeta = handoffVerifyMetadata
            handoffVerifyWebView = null
            handoffVerifyTransportSig = ""
            handoffVerifyMetadata = HandoffVerifyMetadata()
            val curSig = activeInstance?.activeTransportSignature.orEmpty()
            val sigChanged = savedSig.isNotEmpty() && curSig.isNotEmpty() && savedSig != curSig
            if (System.currentTimeMillis() - handoffVerifyWebViewAtMs > 8_000L || sigChanged) {
                lastTakenHandoffMetadata = null
                runCatching { releaseNativeWebView(wv) }
                return null
            }
            lastTakenHandoffMetadata = savedMeta
            (wv.parent as? ViewGroup)?.removeView(wv)
            return wv
        }

        internal fun consumeLastTakenHandoffMetadata(): HandoffVerifyMetadata? {
            val saved = lastTakenHandoffMetadata
            lastTakenHandoffMetadata = null
            return saved
        }

        /**
         * 严格按白名单仅迁移 Discourse 账号会话 Cookie（`_t` / `_forum_session` / `authentication_data`），
         * 并逐条 await `ValueCallback<Boolean>` 后再 `flush()`；
         * **严禁手工合成或回写 `cf_clearance` / `__cf_bm` / `_cfuvid`**，避免丢失 CHIPS `Partitioned` 属性导致持续 403！
         */
        internal suspend fun copySessionCookiesInto(sourceRaw: String, targetCm: CookieManager) {
            withContext(cookieIoDispatcher) {
                runCatching {
                    targetCm.setAcceptCookie(true)
                    val merged = LinkedHashMap<String, String>()
                    if (sourceRaw.isNotBlank()) {
                        sourceRaw.split(';').forEach { segment ->
                            val trimmed = segment.trim()
                            val eq = trimmed.indexOf('=')
                            if (eq > 0) {
                                val name = trimmed.substring(0, eq).trim()
                                val value = trimmed.substring(eq + 1).trim()
                                if (name.isNotEmpty() && value.isNotEmpty() &&
                                    do_.linux.lindo.core.network.NetworkPolicyEngine.isSessionCookieAllowedForProfileMigration(name)
                                ) {
                                    merged[name] = value
                                }
                            }
                        }
                    }
                    CookieSentinel.resolveWinningCookies(targetHost = "linux.do").forEach { (name, cookie) ->
                        if (name.isNotBlank() && cookie.value.isNotBlank() &&
                            cookie.value != "demo_session_token" &&
                            do_.linux.lindo.core.network.NetworkPolicyEngine.isSessionCookieAllowedForProfileMigration(name)
                        ) {
                            merged.putIfAbsent(name, cookie.value)
                        }
                    }
                    for ((name, value) in merged) {
                        if (value == "demo_session_token") continue
                        val cookieStr = "$name=$value; Path=/; Max-Age=5184000; Secure; HttpOnly; SameSite=Lax"
                        withTimeoutOrNull(3_000L) {
                            suspendCancellableCoroutine<Unit> { cont ->
                                targetCm.setCookie("https://linux.do", cookieStr) {
                                    if (cont.isActive) cont.resume(Unit)
                                }
                            }
                        }
                    }
                    targetCm.flush()
                }
            }
        }

        internal fun mirrorActiveCookiesToDefaultProfile() {
            if (activeWebViewProfileName == androidx.webkit.Profile.DEFAULT_PROFILE_NAME) return
            postOnCookieIo {
                val src = runCatching { currentWebViewCookieManager().getCookie("https://linux.do").orEmpty() }.getOrDefault("")
                if (src.isNotBlank()) {
                    val defaultCm = CookieManager.getInstance()
                    defaultCm.setAcceptCookie(true)
                    src.split(';').forEach { segment ->
                        val trimmed = segment.trim()
                        val eq = trimmed.indexOf('=')
                        if (eq > 0) {
                            val name = trimmed.substring(0, eq).trim()
                            val value = trimmed.substring(eq + 1).trim()
                            if (value.isNotEmpty() && value != "demo_session_token" &&
                                do_.linux.lindo.core.network.NetworkPolicyEngine.isSessionCookieAllowedForProfileMigration(name)
                            ) {
                                defaultCm.setCookie("https://linux.do", "$name=$value; Path=/; Max-Age=5184000; Secure; HttpOnly; SameSite=Lax", null)
                            }
                        }
                    }
                    defaultCm.flush()
                }
            }
        }

        internal fun cleanupStaleRotatedProfilesOnStartup() {
            activeWebViewProfileName = androidx.webkit.Profile.DEFAULT_PROFILE_NAME
            activeProfileCookieManager = null
            if (!isMultiProfileSupported()) return
            runCatching {
                val store = androidx.webkit.ProfileStore.getInstance()
                val stale = store.allProfileNames.filter { it.startsWith(ROTATED_PROFILE_PREFIX) }
                for (name in stale) {
                    runCatching { store.deleteProfile(name) }
                }
            }
        }
    }

    private var debugPreviewGeneration by mutableStateOf(0)

    internal val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val verificationTarget = AndroidVerificationTarget()
    private var passedWebSession: Long? = null
    private val iconManager by lazy { AndroidAppIconManager(this) }

    private val prefs by lazy {
        KeystorePreferences(this)
    }

    // 常驻同源 Chromium WebView 引擎：共享 BoringSSL JA3/JA4 指纹、cf_clearance、_t 与 CSRF Token
    @Volatile
    internal var apiWebView: WebView? = null
    @Volatile
    private var apiWebViewGeneration: Long = 0L
    private var apiWebViewHost: android.widget.FrameLayout? = null
    @Volatile
    private var apiWebViewReady = CompletableDeferred<Boolean>()
    private val apiWebViewDocEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    private var apiWebViewOriginHealthy: Boolean = false
    @Volatile private var apiMainDocumentCommitted = false
    @Volatile private var apiMainDocumentFailed = false
    @Volatile
    private var apiWebViewCommitSignal: CompletableDeferred<Boolean>? = null
    // Only callbacks following the requested main-frame navigation can release its barrier.
    private var restoreNavigationStarted = false
    private val rebuildApiWebViewMutex = kotlinx.coroutines.sync.Mutex()
    private val apiWebViewNavMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile
    private var apiWebViewNavBarrier: CompletableDeferred<Boolean>? = null
    private val consecutiveBridgeFailures = java.util.concurrent.atomic.AtomicInteger(0)
    private val consecutiveTimeoutBlackholeCount = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var lastApiWebViewRebuildAtMs: Long = 0L
    @Volatile
    private var pendingTransportRecycleOnNextUse: Boolean = false
    private data class PendingHttpMeta(
        val isBackground: Boolean,
        val isRead: Boolean,
        val createdAtWallMs: Long,
        val docEpoch: Long = 0L
    )
    private val pendingHttpCallbacks = ConcurrentHashMap<String, CompletableDeferred<Pair<Int, String>>>()
    private val pendingHttpMeta = ConcurrentHashMap<String, PendingHttpMeta>()
    private val pendingHttpRetryAfter = ConcurrentHashMap<String, String>()
    private val pendingBinaryCallbacks = ConcurrentHashMap<String, CompletableDeferred<Triple<Int, String, String>>>()
    private val pendingBootstrapCallbacks = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val pendingUploadPayloads = ConcurrentHashMap<String, ByteArray>()
    private val sessionBootstrapMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile
    private var activeSessionBootstrapDeferred: CompletableDeferred<Boolean>? = null
    @Volatile
    internal var lastVerifyCookieSyncJob: kotlinx.coroutines.Job? = null

    internal suspend fun awaitVerifyCompletionCookieSync(timeoutMs: Long = 2_500L) {
        val job = lastVerifyCookieSyncJob ?: return
        if (job.isActive) {
            withTimeoutOrNull(timeoutMs) { job.join() }
        }
    }

    internal fun triggerSessionBootstrapAsync(
        reason: String,
        force: Boolean = false,
        delayMs: Long = 0L
    ) {
        if (isFinishing || isDestroyed || !UserApiKeyAuthManager.isAuthorized()) return
        activityScope.launch {
            if (delayMs > 0L) delay(delayMs)
            if (isFinishing || isDestroyed || !UserApiKeyAuthManager.isAuthorized()) return@launch
            runCatching {
                ensureDiscourseSessionBootstrap(reason = reason, force = force, maxWaitMs = 9_500L)
            }
        }
    }

    /**
     * Same-origin `_rt` session cookie bootstrap:
     * Executes the lightweight Discourse FingerprintJS initializer inside the same-origin `apiWebView`
     * so `linux.do` natively mints & refreshes the `HttpOnly` `_rt` session cookie in Chromium `CookieManager`.
     */
    internal suspend fun ensureDiscourseSessionBootstrap(
        reason: String,
        force: Boolean = false,
        maxWaitMs: Long = 9_500L
    ): Boolean {
        if (isFinishing || isDestroyed || !UserApiKeyAuthManager.isAuthorized()) return false
        activeSessionBootstrapDeferred?.takeIf { it.isActive }?.let { inflight ->
            return withTimeoutOrNull(maxWaitMs) { inflight.await() } ?: false
        }
        return sessionBootstrapMutex.withLock {
            if (isFinishing || isDestroyed || !UserApiKeyAuthManager.isAuthorized()) return@withLock false
            val entryGen = UserApiKeyAuthManager.sessionGeneration
            val preCookies = runOnCookieIo {
                val cm = MainActivity.currentWebViewCookieManager()
                ensureAuthCookiesInWebKit(cm)
            }
            val currentT = getCookieValue(preCookies, "_t")
                ?: CookieSentinel.resolveWinningCookies(targetHost = "linux.do")["_t"]?.value
            val hasRtNow = hasCookieNamed(preCookies, "_rt")
            val nowMs = System.currentTimeMillis()
            if (!do_.linux.lindo.core.network.DiscourseSessionBootstrap.shouldRun(
                    nowMs = nowMs,
                    isAuthorized = UserApiKeyAuthManager.isAuthorized(),
                    currentToken = currentT,
                    hasRtCookie = hasRtNow,
                    force = force
                )
            ) {
                return@withLock hasRtNow
            }
            val flight = CompletableDeferred<Boolean>()
            activeSessionBootstrapDeferred = flight
            try {
                suspend fun runSingleAttempt(forceFresh: Boolean): do_.linux.lindo.core.network.SessionBootstrapOutcome {
                    if (apiWebView == null && !isFinishing && !isDestroyed) {
                        withContext(Dispatchers.Main) {
                            if (apiWebView == null && !isFinishing && !isDestroyed) {
                                initPersistentApiWebView()
                            }
                        }
                    }
                    val ready = withTimeoutOrNull(5_000L) { apiWebViewReady.await() } == true && apiWebViewOriginHealthy
                    if (!ready) {
                        return do_.linux.lindo.core.network.SessionBootstrapOutcome(
                            ok = false,
                            phase = "webview_not_ready",
                            error = "origin_not_ready"
                        )
                    }
                    apiWebViewNavBarrier?.let {
                        if (!it.await()) {
                            return do_.linux.lindo.core.network.SessionBootstrapOutcome(
                                ok = false,
                                phase = "nav_barrier",
                                error = "origin_nav_failed"
                            )
                        }
                    }
                    val reqId = "boot_${UUID.randomUUID()}"
                    val cb = CompletableDeferred<String>()
                    pendingBootstrapCallbacks[reqId] = cb
                    val jsTimeoutMs = (maxWaitMs - 800L).coerceIn(2_500L, 9_500L)
                    val script = do_.linux.lindo.core.network.DiscourseSessionBootstrap.buildBootstrapScript(
                        reqId = reqId,
                        freshPlugin = forceFresh,
                        hardTimeoutMs = jsTimeoutMs
                    )
                    do_.linux.lindo.core.network.DiscourseSessionBootstrap.markAttemptStarted()
                    try {
                        val dispatched = withContext(Dispatchers.Main) {
                            val wv = apiWebView ?: return@withContext false
                            attachApiWebViewInTinyHost(wv)
                            if (UserPresenceService.isForeground) {
                                wv.onResume()
                                wv.resumeTimers()
                            }
                            wv.evaluateJavascript(script, null)
                            true
                        }
                        if (!dispatched) {
                            return do_.linux.lindo.core.network.SessionBootstrapOutcome(
                                ok = false,
                                phase = "webview_null",
                                error = "apiWebView_null"
                            )
                        }
                        val rawJson = withTimeoutOrNull(maxWaitMs.coerceAtLeast(3_000L)) { cb.await() }
                            ?: return do_.linux.lindo.core.network.SessionBootstrapOutcome(
                                ok = false,
                                phase = "timeout",
                                error = "kotlin_timeout"
                            )
                        val obj = runCatching { JSONObject(rawJson) }.getOrNull()
                            ?: return do_.linux.lindo.core.network.SessionBootstrapOutcome(
                                ok = false,
                                phase = "decode",
                                error = "invalid_json"
                            )
                        return do_.linux.lindo.core.network.SessionBootstrapOutcome(
                            ok = obj.optBoolean("ok", false),
                            cfBlocked = obj.optBoolean("cfBlocked", false),
                            status = if (obj.has("status") && !obj.isNull("status")) obj.optInt("status") else null,
                            phase = obj.optString("phase").takeIf { it.isNotBlank() },
                            pluginUrl = obj.optString("plugin").takeIf { it.isNotBlank() },
                            endpoint = obj.optString("endpoint").takeIf { it.isNotBlank() },
                            csrf = obj.optString("csrf").takeIf { it.isNotBlank() },
                            scannedCount = if (obj.has("scannedCount")) obj.optInt("scannedCount") else null,
                            discoverMs = if (obj.has("discoverMs")) obj.optLong("discoverMs") else null,
                            collectMs = if (obj.has("collectMs")) obj.optLong("collectMs") else null,
                            postMs = if (obj.has("postMs")) obj.optLong("postMs") else null,
                            error = obj.optString("error").takeIf { it.isNotBlank() }
                        )
                    } finally {
                        pendingBootstrapCallbacks.remove(reqId)
                    }
                }

                val hadCachedPlugin = !do_.linux.lindo.core.network.DiscourseSessionBootstrap.lastMatchedPluginUrl.isNullOrBlank() &&
                    !do_.linux.lindo.core.network.DiscourseSessionBootstrap.forceFreshPlugin
                var outcome = runSingleAttempt(forceFresh = do_.linux.lindo.core.network.DiscourseSessionBootstrap.forceFreshPlugin)
                if (!outcome.ok && hadCachedPlugin && (outcome.status == 404 || outcome.phase == "discover")) {
                    do_.linux.lindo.core.network.DiscourseSessionBootstrap.recordOutcome(outcome, currentT)
                    outcome = runSingleAttempt(forceFresh = true)
                }
                if (UserApiKeyAuthManager.sessionGeneration != entryGen) {
                    flight.complete(false)
                    return@withLock false
                }
                do_.linux.lindo.core.network.DiscourseSessionBootstrap.recordOutcome(outcome, currentT)
                if (outcome.ok) {
                    if (!outcome.pluginUrl.isNullOrBlank()) {
                        runCatching { prefs.edit().putString("discourse_fp_plugin_url", outcome.pluginUrl).apply() }
                    }
                    outcome.csrf?.takeIf { it.isNotBlank() }?.let { LinuxDoRepository.updateCsrfToken(it) }
                    val syncedCookies = runOnCookieIo {
                        val cm = MainActivity.currentWebViewCookieManager()
                        runCatching { cm.flush() }
                        cm.getCookie("https://linux.do").orEmpty()
                    }
                    if (syncedCookies.isNotBlank()) {
                        CookieSentinel.syncFromAuthoritativeBrowserCookieString(syncedCookies)
                    }
                    val hasRtAfter = hasCookieNamed(syncedCookies, "_rt")
                    LinDoDiagnosticLogger.info(
                        DiagnosticCategory.AUTH,
                        "SessionBootstrap",
                        "Discourse runtime session bootstrap succeeded (reason=$reason, hasRt=$hasRtAfter, status=${outcome.status}, discoverMs=${outcome.discoverMs}, postMs=${outcome.postMs})"
                    )
                    flight.complete(true)
                    true
                } else {
                    if (outcome.phase != "discover" || MainActivity.webViewTestInterceptor == null) {
                        LinDoDiagnosticLogger.warn(
                            DiagnosticCategory.AUTH,
                            "SessionBootstrap",
                            "Discourse runtime session bootstrap incomplete (reason=$reason, phase=${outcome.phase}, status=${outcome.status}, cfBlocked=${outcome.cfBlocked})"
                        )
                    }
                    flight.complete(false)
                    false
                }
            } catch (ce: CancellationException) {
                flight.complete(false)
                throw ce
            } catch (_: Throwable) {
                flight.complete(false)
                false
            } finally {
                if (activeSessionBootstrapDeferred === flight) {
                    activeSessionBootstrapDeferred = null
                }
            }
        }
    }
    // 控制同源 Chromium WebView 并发槽位（对齐真实浏览器节流节奏，防止多路并发 fetch 触发 Cloudflare 瞬时突发挑战或挤占同源连接池）：
    // - 前台交互请求专享 3 路并发槽位，后台静默预取/曝光上报隔离在独立 2 路槽位；
    // - 同源二进制图片桥接收敛为 4+2+2=8 路，确保帖子配图/表情不会饿死同源 API/发帖请求。
    private val webViewForegroundHttpSemaphore = kotlinx.coroutines.sync.Semaphore(3)
    private val webViewBackgroundHttpSemaphore = kotlinx.coroutines.sync.Semaphore(2)
    private val webViewEmojiSemaphore = kotlinx.coroutines.sync.Semaphore(4)
    private val webViewAvatarSemaphore = kotlinx.coroutines.sync.Semaphore(2)
    private val webViewMediaSemaphore = kotlinx.coroutines.sync.Semaphore(2)
    private val silentTimingReqIds = ConcurrentHashMap.newKeySet<String>()
    /** 用户点开「安全校验中…」胶囊：请求静默轮次立即把同一 WebView 交棒给验证面板 */
    @Volatile
    private var silentPanelRequested: Boolean = false
    /** 首个前台等待者加入当前静默轮次的时间（0 = 当前轮次纯后台预热） */
    private val silentForegroundJoinedAtMs = java.util.concurrent.atomic.AtomicLong(0L)
    /** 是否有主动前台写请求（发帖/回复/助力等）加入当前验证轮次 */
    private val silentForegroundWriteJoined = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun checkIsUserActivelyTypingNow(nowMs: Long = System.currentTimeMillis()): Boolean {
        val owner = UserApiKeyAuthManager.currentUser?.username.orEmpty()
        val latestDraftMs = if (owner.isNotBlank()) {
            runCatching {
                do_.linux.lindo.core.compose.LocalComposerDrafts.all(owner).maxOfOrNull { it.updatedAt } ?: 0L
            }.getOrDefault(0L)
        } else 0L
        return do_.linux.lindo.core.network.NetworkPolicyEngine.isUserActivelyTyping(
            nowMs = nowMs,
            latestDraftUpdatedAtMs = latestDraftMs
        )
    }
    private var silentVerifyHost: android.widget.FrameLayout? = null
    private var connectProbeHost: android.widget.FrameLayout? = null
    private val connectProbeWebViewMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile
    internal var apiWebViewBootstrapChallenged: Boolean = false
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
    private var pauseWebViewJob: Job? = null
    @Volatile
    private var lastPausedAtEpochMs: Long = 0L
    private var pendingMediaPickCallback: ((fileName: String, mimeType: String, bytes: ByteArray) -> Unit)? = null
    private var pendingMultiMediaPickCallback: ((List<do_.linux.lindo.ui.PickedMediaFile>) -> Unit)? = null
    private var pendingWebFileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var pendingLogExportContent: String? = null
    private var pendingLogExportCallback: ((Boolean, String) -> Unit)? = null
    private var pendingApkInstallFile: java.io.File? = null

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
        val pendingApk = pendingApkInstallFile ?: return
        if (!pendingApk.exists()) {
            pendingApkInstallFile = null
            return
        }
        val allowed = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            packageManager.canRequestPackageInstalls()
        } else {
            true
        }
        if (allowed) {
            pendingApkInstallFile = null
            runCatching { launchApkViewInstaller(pendingApk) }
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

    private val webFileChooserLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = pendingWebFileChooserCallback
        pendingWebFileChooserCallback = null
        if (callback == null) return@registerForActivityResult
        val uris = if (result.resultCode == android.app.Activity.RESULT_OK) {
            result.data?.clipData?.let { clip ->
                (0 until clip.itemCount)
                    .mapNotNull { idx -> clip.getItemAt(idx)?.uri }
                    .takeIf { it.isNotEmpty() }
                    ?.toTypedArray()
            }
                ?: WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
                ?: result.data?.data?.let { arrayOf(it) }
        } else {
            null
        }
        callback.onReceiveValue(uris)
    }

    private fun launchWebFileChooser(
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: WebChromeClient.FileChooserParams?
    ): Boolean {
        if (filePathCallback == null) return false
        pendingWebFileChooserCallback?.onReceiveValue(null)
        pendingWebFileChooserCallback = filePathCallback
        return runCatching {
            val allowMultiple = fileChooserParams?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
            val intent = (fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }).apply {
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
            }
            webFileChooserLauncher.launch(intent)
            true
        }.getOrElse {
            pendingWebFileChooserCallback = null
            filePathCallback.onReceiveValue(null)
            false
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

    private var lastObservedCookieSnapshot: String = ""
    private var lastCookieFlushEpochMs: Long = 0L

    inner class LinDoJsBridge {
        @JavascriptInterface
        fun onHttpResult(reqId: String, status: Int, body: String) {
            pendingHttpCallbacks.remove(reqId)?.complete(status to body)
        }

        @JavascriptInterface
        fun onHttpResultWithMeta(reqId: String, status: Int, body: String, cfMitigated: String) {
            onHttpResultWithRetryAfter(reqId, status, body, cfMitigated, "")
        }

        @JavascriptInterface
        fun onHttpResultWithRetryAfter(reqId: String, status: Int, body: String, cfMitigated: String, retryAfter: String) {
            onHttpResultFull(reqId, status, body, cfMitigated, retryAfter, "")
        }

        @JavascriptInterface
        fun onHttpResultFull(
            reqId: String,
            status: Int,
            body: String,
            cfMitigated: String,
            retryAfter: String,
            loggedOutHeader: String
        ) {
            val isChallengeMitigated = cfMitigated.contains("challenge", ignoreCase = true)
            val isPendingActive = pendingHttpCallbacks.containsKey(reqId)
            val isTiming = silentTimingReqIds.contains(reqId)

            if (status in 200..299 && !isChallengeMitigated) {
                do_.linux.lindo.core.network.NetworkPolicyEngine.timeoutBlackholeDetector.noteHealthyResponse()
                if (!isTiming) {
                    do_.linux.lindo.core.network.NetworkPolicyEngine.apiTokenBucket.onSuccess2xx()
                    do_.linux.lindo.core.network.NetworkPolicyEngine.cf429Classifier.noteHealthy2xx()
                }
                if (loggedOutHeader.equals("true", ignoreCase = true) && UserApiKeyAuthManager.isAuthorized()) {
                    LinuxDoRepository.scheduleAuthVerificationIfNeeded()
                }
            }

            // 403 / 429 / 503 只要带真实 `cf-mitigated: challenge` 信号且非源站 JSON 响应体一律如实打标，
            // 同时对所有 429（含 Cloudflare 速率挑战型 429）触发 AIMD 令牌桶降速并记录 Retry-After。
            val tagAsChallenge = isChallengeMitigated && status in setOf(403, 429, 503) && !body.trimStart().startsWith("{")
            if (isPendingActive && status == 429 && !isTiming) {
                do_.linux.lindo.core.network.NetworkPolicyEngine.apiTokenBucket.onTrue429()
                val cleanRetryAfter = retryAfter.trim()
                if (cleanRetryAfter.isNotEmpty()) {
                    pendingHttpRetryAfter[reqId] = cleanRetryAfter
                }
            }

            val taggedBody = if (tagAsChallenge) {
                "$CF_MITIGATED_CHALLENGE_PREFIX$body"
            } else {
                body
            }
            pendingHttpCallbacks.remove(reqId)?.complete(status to taggedBody)
        }

        @JavascriptInterface
        fun onBinaryResult(reqId: String, status: Int, contentType: String, base64Body: String) {
            pendingBinaryCallbacks.remove(reqId)?.complete(Triple(status, contentType, base64Body))
        }

        @JavascriptInterface
        fun onSessionBootstrapResult(reqId: String, payloadJson: String) {
            pendingBootstrapCallbacks.remove(reqId)?.complete(payloadJson)
        }

        @JavascriptInterface
        fun getUploadByteLength(reqId: String): Int = pendingUploadPayloads[reqId]?.size ?: -1

        @JavascriptInterface
        fun readUploadChunkBase64(reqId: String, offset: Int, length: Int): String {
            val data = pendingUploadPayloads[reqId] ?: return ""
            if (offset < 0 || offset >= data.size || length <= 0) return ""
            val end = (offset + length).coerceAtMost(data.size)
            return android.util.Base64.encodeToString(data, offset, end - offset, android.util.Base64.NO_WRAP)
        }

        @JavascriptInterface
        fun onCsrfTokenUpdated(token: String) {
            val clean = token.trim()
            if (clean.isNotEmpty()) {
                LinuxDoRepository.updateCsrfToken(clean)
                runCatching { MainActivity.currentWebViewCookieManager().flush() }
            } else {
                LinuxDoRepository.updateCsrfToken(null)
            }
        }

        @JavascriptInterface
        fun onBootstrapChallengeDetected() {
            apiWebViewBootstrapChallenged = true
            LinuxDoRepository.updateCsrfToken(null)
        }

        @JavascriptInterface
        fun onPreloadedUserDetected(userJson: String) {
            if (userJson.isBlank()) return
            runCatching {
                val u = JSONObject(userJson)
                val cleanUsername = u.optString("username").trim()
                if (cleanUsername.isNotBlank() && cleanUsername != "linuxdo_user") {
                    val userId = u.optInt("id", 0)
                    val displayName = u.optString("name").ifBlank { cleanUsername }
                    val rawTpl = u.optString("avatar_template")
                    val avatarUrl = LinuxDoSiteRules.resolveStaticAvatarUrl(rawTpl, 120)
                    val animatedAvatar = LinuxDoSiteRules.resolveAnimatedAvatarUrl(u.optString("animated_avatar"))
                        ?: UserApiKeyAuthManager.currentUser?.takeIf { it.username.equals(cleanUsername, true) }?.animatedAvatar
                    val trustLevel = u.optInt("trust_level", 1)
                    val title = u.optString("title", "")
                    activityScope.launch {
                        val rawCookies = MainActivity.currentWebViewCookieManager().getCookie("https://linux.do").orEmpty()
                        if (rawCookies.isNotBlank()) {
                            CookieSentinel.syncFromAuthoritativeBrowserCookieString(rawCookies)
                        }
                        UserApiKeyAuthManager.recordWebSessionLogin(
                            username = cleanUsername,
                            displayName = displayName,
                            avatarUrl = avatarUrl,
                            trustLevel = trustLevel,
                            userId = userId,
                            animatedAvatar = animatedAvatar,
                            userTitle = title
                        )
                        persistSessionToDisk()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        NetworkRecoveryPolicy.androidEnabled = true
        activeInstance = this
        cleanupStaleRotatedProfilesOnStartup()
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
        runCatching {
            val pkgInfo = packageManager.getPackageInfo(packageName, 0)
            val installedCode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode
            }
            LinDoDiagnosticLogger.bindInstalledVersion(pkgInfo.versionName, installedCode)
        }
        LinDoDiagnosticLogger.configurePersistence(
            directory = java.io.File(filesDir, "logs"),
            platformInfo = "Android SDK ${android.os.Build.VERSION.SDK_INT} (${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL})"
        )
        LinDoDiagnosticLogger.installUncaughtExceptionHandler()
        do_.linux.lindo.core.network.SmartDohDns.vpnOrProxyDetector = {
            do_.linux.lindo.ech.EchGatewayManager.isUpstreamFakeIpDetected() ||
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
        AppUpdateManager.apkInstaller = { apkFile ->
            runCatching {
                if (!hasCompatibleApkSignature(apkFile)) {
                    pendingApkInstallFile = null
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
                    pendingApkInstallFile = apkFile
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
                    pendingApkInstallFile = null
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

        // 1. 注册待授权 RSA 私钥同步持久化钩子，并恢复持久化的登录状态与 WebView Cookie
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
        AppAppearance.appearance = prefs.getString("ui_appearance", null)
            ?: if (prefs.contains("ui_dark_theme")) { if (UserApiKeyAuthManager.uiDarkTheme) "dark" else "light" } else "system"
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
        do_.linux.lindo.core.compose.LocalComposerDrafts.onPersist = { encoded -> prefs.edit().putString("composer_drafts", encoded).apply() }
        do_.linux.lindo.core.connect.ConnectReportCache.restore(prefs.getString("connect_report_cache", null))
        do_.linux.lindo.core.connect.ConnectReportCache.onPersist = { encoded -> prefs.edit().putString("connect_report_cache", encoded).apply() }

        // Initialize BoringSSL ECH + DoH + physical-socket gateway before booting the shared WebView.
        do_.linux.lindo.ech.EchGatewayManager.initialize(applicationContext) {
            pendingTransportRecycleOnNextUse = true
            runOnUiThread {
                abortPendingHttpRequests("ech_route_changed") { true }
            }
            dispatchNetworkRestoreRecycle()
        }
        initPersistentApiWebView()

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
        do_.linux.lindo.core.network.NetworkPolicyEngine.liveRuntimeMetaProvider = {
            Triple(
                activeWebViewProfileName,
                apiWebViewGeneration.toInt(),
                activeTransportSignature.ifBlank { "none" }
            )
        }
        UserApiKeyAuthManager.onPrepareManualRecovery = {
            ensureHealthyApiWebView(forceCheck = false)
            runOnCookieIo {
                val cm = MainActivity.currentWebViewCookieManager()
                ensureAuthCookiesInWebKit(cm)
            }
        }
        UserApiKeyAuthManager.onRequestClearancePrewarm = null
        do_.linux.lindo.ui.PlatformSessionRecovery.verifySession = {
            verifyInteractiveChallengeSession()
        }
        // Keep PlatformSessionRecovery.checkForumConnection = null in Android production runtime (matching Desktop):
        // once Cloudflare verification confirms a rotated cf_clearance or clean origin pass, release waiters immediately
        // without blocking on a redundant secondary /latest.json GET gate!
        PlatformSessionRecovery.checkForumConnection = null
        do_.linux.lindo.ui.PlatformSessionRecovery.onExpandVerifyPill = {
            do_.linux.lindo.core.network.NetworkPolicyEngine.clearUserDismissedVerify()
            do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator.clearCooldownForManualVerify()
            LinuxDoRepository.clearChallengeCooldown()
            if (do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator.isActive()) {
                // 静默轮次进行中：标记请求升舱，同时启动 verifyInteractiveChallengeSession 合流兜底，
                // 杜绝静默轮次刚退出探测循环尚未 finishFlight 时点击被静默吞掉！
                silentPanelRequested = true
            }
            activityScope.launch { verifyInteractiveChallengeSession() }
        }
        UserApiKeyAuthManager.onPrepareFreshAuthExchange = {
            withContext(Dispatchers.Main) {
                val cm = MainActivity.currentWebViewCookieManager()
                nukeAuthCookieVariantsInWebKit(cm)
                CookieSentinel.clearAuthCookiesOnly()
                apiWebView?.evaluateJavascript(
                    "window.__lindoCsrf = null; window.__lindoCsrfPromise = null; window.__lindoCsrfCookieOwner = null; window.__lindoIgnoreDomCsrf = true;",
                    null
                )
            }
        }
        UserApiKeyAuthManager.onPersistReadTopics = { encoded ->
            runCatching {
                prefs.edit().putString("read_topic_posts", encoded).apply()
            }
        }
        UserApiKeyAuthManager.onSyncCookieToPlatform = { rawSetCookie ->
            runCatching {
                val cm = MainActivity.currentWebViewCookieManager()
                cm.setCookie("https://linux.do", rawSetCookie)
                cm.flush()
            }
        }
        UserApiKeyAuthManager.onLogoutPlatformClear = {
            do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator.resetOnSessionChange()
            do_.linux.lindo.core.network.DiscourseSessionBootstrap.reset()
            activityScope.launch(Dispatchers.Main.immediate) { passedWebSession = null; PlatformSessionRecovery.forumConnection.reset() }
            runCatching {
                // 仅清除 Discourse 账号会话 Cookie (_t / _forum_session / authentication_data / _rt)，保留 Cloudflare 信任通行证 (cf_clearance / __cf_bm / _cfuvid)
                val cm = MainActivity.currentWebViewCookieManager()
                val managersToClear = if (cm !== CookieManager.getInstance()) listOf(cm, CookieManager.getInstance()) else listOf(cm)
                for (mgr in managersToClear) {
                    for (origin in listOf("https://linux.do", "https://www.linux.do")) {
                        for (name in listOf("_t", "_forum_session", "authentication_data", "_rt")) {
                            mgr.setCookie(origin, "$name=; Max-Age=0; Path=/; Secure; HttpOnly")
                            mgr.setCookie(origin, "$name=; Max-Age=0; Path=/; Secure")
                            mgr.setCookie(origin, "$name=; Max-Age=0; Domain=.linux.do; Path=/; Secure; HttpOnly")
                            mgr.setCookie(origin, "$name=; Max-Age=0; Domain=.linux.do; Path=/; Secure")
                            mgr.setCookie(origin, "$name=; Max-Age=0; Domain=linux.do; Path=/; Secure; HttpOnly")
                        }
                    }
                    mgr.flush()
                }
                runOnUiThread {
                    apiWebView?.evaluateJavascript(
                        "window.__lindoCsrf = null; window.__lindoCsrfPromise = null; window.__lindoCsrfCookieOwner = null; window.__lindoIgnoreDomCsrf = true;",
                        null
                    )
                }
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

        // 5. 注册内置 WebView 登录器
        PlatformWebLoginHost.webLoginRenderer = { initialUrl, onDismiss, onLoginSuccess ->
            val isVerifyUrl = remember(initialUrl) {
                do_.linux.lindo.core.network.webPagePurpose(initialUrl) == do_.linux.lindo.core.network.WebPagePurpose.VERIFICATION
            }
            val modalSessionNonce = remember { MainActivity.nextModalSessionNonce() }
            val resolvedModalUrl = initialUrl
            val oneShotForceRefresh = remember(initialUrl, modalSessionNonce) {
                PlatformWebLoginHost.consumeOneShotForceRefresh(isVerifyUrl)
            }
            val openedClearance = remember(initialUrl, modalSessionNonce) {
                runCatching {
                    getCookieValue(MainActivity.currentWebViewCookieManager().getCookie("https://linux.do"), "cf_clearance")
                }.getOrNull()
            }
            val openedClearanceWasChallenged = remember(initialUrl, modalSessionNonce, openedClearance) {
                !openedClearance.isNullOrBlank() && CfClearanceAuthority.isChallenged(openedClearance)
            }
            val openedRawCfSpecs = remember(initialUrl, modalSessionNonce) {
                snapshotRawCfCookieSpecs(MainActivity.currentWebViewCookieManager())
            }
            val openedAllClearances = remember(initialUrl, modalSessionNonce) {
                runCatching {
                    getAllCookieValues(MainActivity.currentWebViewCookieManager().getCookie("https://linux.do").orEmpty(), "cf_clearance").toSet()
                }.getOrDefault(emptySet())
            }
            val initialModalClearances = remember(initialUrl, modalSessionNonce, openedClearance, openedAllClearances) {
                buildSet {
                    openedClearance?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                    openedAllClearances.forEach { v -> v.trim().takeIf { it.isNotEmpty() }?.let { add(it) } }
                    CookieSentinel.resolveWinningCookies(targetHost = "linux.do")["cf_clearance"]?.value
                        ?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                    CfClearanceAuthority.incumbent?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                    CfClearanceAuthority.challenged?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }
            val handoffOverrideMeta = remember(initialUrl, modalSessionNonce) {
                mutableStateOf<HandoffVerifyMetadata?>(null)
            }
            val modalProbedFailedClearances = remember(initialUrl, modalSessionNonce) {
                java.util.Collections.synchronizedSet(LinkedHashSet<String>())
            }
            fun currentEffectiveModalInitialClearances(): Set<String> =
                handoffOverrideMeta.value?.preVerifyClearances ?: initialModalClearances
            fun currentEffectiveOpenedClearance(): String? =
                handoffOverrideMeta.value?.backupClearance ?: openedClearance
            fun currentEffectiveOpenedWasChallenged(): Boolean =
                handoffOverrideMeta.value?.backupWasChallenged ?: openedClearanceWasChallenged
            fun currentEffectiveOpenedRawCfSpecs(): List<String> =
                handoffOverrideMeta.value?.backupRawCfSpecs?.takeIf { it.isNotEmpty() } ?: openedRawCfSpecs
            fun currentPurgedStaleClearances(): Set<String> =
                if (isVerifyUrl && oneShotForceRefresh) currentEffectiveModalInitialClearances() else emptySet()
            fun resetPostVerifyGuardsAndRefreshOriginAsync(
                cm: CookieManager,
                effectiveCookies: String,
                canPromoteVerified: Boolean,
                csrfUpdatedInModal: Boolean = false
            ) {
                if (effectiveCookies.isNotBlank() && (hasCookieNamed(effectiveCookies, "cf_clearance") || oneShotForceRefresh)) {
                    CookieSentinel.syncFromAuthoritativeBrowserCookieString(effectiveCookies, verified = canPromoteVerified)
                }
                LinuxDoRepository.clearChallengeCooldown()
                do_.linux.lindo.core.network.NetworkPolicyEngine.clearCsrfCooldown()
                do_.linux.lindo.core.network.NetworkPolicyEngine.cf429Classifier.reset()
                do_.linux.lindo.core.network.NetworkPolicyEngine.backgroundChallengeTracker.reset()
                if (!do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator.isActive()) {
                    do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator.recordManualVerifyCompleted()
                }
                PlatformSessionRecovery.forumConnection.reset()
                apiWebViewBootstrapChallenged = false
                // `/challenge` 返回源站 404 时不含 HTML meta csrf，但同一 `_t` 会话下既有缓存 CSRF 仍然有效；
                // 严禁在 `!csrfUpdatedInModal` 时把有效 CSRF 置 null（避免紧随其后的发帖/回复重放额外多发一次 GET /session/csrf.json）。
                val preservedCsrf = LinuxDoRepository.getCachedCsrfToken().orEmpty()
                val syncCsrfSnippet = if (preservedCsrf.isNotBlank()) {
                    val quoted = JSONObject.quote(preservedCsrf)
                    if (csrfUpdatedInModal) {
                        "window.__lindoCsrf = $quoted;"
                    } else {
                        "if (!window.__lindoCsrf) { window.__lindoCsrf = $quoted; }"
                    }
                } else {
                    ""
                }
                runOnUiThread {
                    apiWebView?.evaluateJavascript(
                        "$syncCsrfSnippet window.__lindoCsrfPromise = null; window.__lindoCsrfCooldownUntil = 0;",
                        null
                    )
                }
                val priorSyncJob = lastVerifyCookieSyncJob
                lastVerifyCookieSyncJob = activityScope.launch(cookieIoDispatcher) {
                    priorSyncJob?.join()
                    runCatching { cm.flush() }
                    val latest = runCatching { ensureAuthCookiesInWebKit(cm) }.getOrDefault("")
                    if (latest.isNotBlank()) {
                        val baseline = currentEffectiveModalInitialClearances()
                        val observedNow = getAllCookieValues(latest, "cf_clearance")
                        val rotatedInSync = do_.linux.lindo.core.network.CfClearanceAuthority.selectRotatedVerifyCandidate(
                            observedClearances = observedNow,
                            initialClearances = baseline,
                            purgedStaleClearances = currentPurgedStaleClearances(),
                            probedFailedClearances = modalProbedFailedClearances.toSet()
                        )
                        val hasRotated = rotatedInSync != null
                        val stripSet = when {
                            currentPurgedStaleClearances().isNotEmpty() -> currentPurgedStaleClearances()
                            hasRotated -> baseline
                            else -> emptySet()
                        }
                        val cleaned = if (stripSet.isNotEmpty()) {
                            do_.linux.lindo.core.network.ManualForceRefreshPolicy.stripRejectedStaleClearance(
                                rawCookies = latest,
                                purgedStaleClearances = stripSet
                            )
                        } else latest
                        if (cleaned.isNotBlank()) {
                            val purgedAfterSync = currentPurgedStaleClearances()
                            val promoteAfterSync = canPromoteVerified ||
                                getAllCookieValues(cleaned, "cf_clearance").any { cf ->
                                    !CfClearanceAuthority.isChallenged(cf) &&
                                        cf !in purgedAfterSync &&
                                        cf !in modalProbedFailedClearances
                                }
                            CookieSentinel.syncFromAuthoritativeBrowserCookieString(cleaned, verified = promoteAfterSync)
                            if (rotatedInSync != null) {
                                CfClearanceAuthority.noteVerifyRotated(rotatedInSync)
                            }
                        }
                    }
                    persistSessionToDisk()
                }
                // 仅当常驻 apiWebView 尚未就绪或掉源、且无活跃 VerifyCoordinator 接力协程（避免与收尾串联流程并发重载腰斩请求）时才恢复同源上下文；
                // 常驻桥接已健康时绝不执行 forceReload（避免触发 onPageStarted -> doc_nav / doc_nav_aborted 腰斩 _rt Bootstrap 与写重放）。
                if (!do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator.isActive() &&
                    (!apiMainDocumentCommitted || !apiWebViewOriginHealthy)
                ) {
                    activityScope.launch { refreshApiWebViewOriginAfterVerify(forceReload = false) }
                }
            }
            AndroidWebLoginModal(
                initialUrl = resolvedModalUrl,
                sessionNonce = modalSessionNonce,
                openedClearance = openedClearance,
                openedClearanceWasChallenged = openedClearanceWasChallenged,
                openedRawCfSpecs = openedRawCfSpecs,
                openedAllClearances = openedAllClearances,
                forceRefresh = oneShotForceRefresh,
                onHandoffMetadataResolved = { meta ->
                    handoffOverrideMeta.value = meta
                },
                onRecordProbedFailedClearance = { badCf ->
                    modalProbedFailedClearances.add(badCf)
                },
                onDismiss = dismissed@{
                    NetworkRecoveryPolicy.androidVerifying = false
                    MainActivity.discardHandoffVerifyWebView()
                    if (isVerifyUrl) {
                        val cm = MainActivity.currentWebViewCookieManager()
                        val latestCookies = runCatching { cm.getCookie("https://linux.do").orEmpty() }.getOrDefault("")
                        val purgedStaleSet = currentPurgedStaleClearances()
                        val baselineInitial = currentEffectiveModalInitialClearances()
                        val rawObservedCfs = getAllCookieValues(latestCookies, "cf_clearance")
                        val rotatedDuringModal = do_.linux.lindo.core.network.ManualForceRefreshPolicy.shouldCompleteVerifyOnUserDismiss(
                            observedClearances = rawObservedCfs,
                            initialClearances = baselineInitial,
                            purgedStaleClearances = purgedStaleSet,
                            probedFailedClearances = modalProbedFailedClearances.toSet()
                        )
                        val stripSet = when {
                            purgedStaleSet.isNotEmpty() -> purgedStaleSet
                            rotatedDuringModal -> baselineInitial
                            else -> emptySet()
                        }
                        val effectiveCookies = if (stripSet.isNotEmpty()) {
                            do_.linux.lindo.core.network.ManualForceRefreshPolicy.stripRejectedStaleClearance(
                                rawCookies = latestCookies,
                                purgedStaleClearances = stripSet
                            )
                        } else {
                            latestCookies
                        }
                        if (rotatedDuringModal) {
                            do_.linux.lindo.core.network.CfClearanceAuthority.selectRotatedVerifyCandidate(
                                observedClearances = rawObservedCfs,
                                initialClearances = baselineInitial,
                                purgedStaleClearances = purgedStaleSet,
                                probedFailedClearances = modalProbedFailedClearances.toSet()
                            )?.let { do_.linux.lindo.core.network.CfClearanceAuthority.noteVerifyRotated(it) }
                            clearTempPreVerifyCfBackup()
                            resetPostVerifyGuardsAndRefreshOriginAsync(cm, effectiveCookies, canPromoteVerified = true)
                            LinDoDiagnosticLogger.info(
                                DiagnosticCategory.AUTH,
                                "SiteVerify",
                                "Verification modal closed after cf_clearance rotation; completing immediately (session=$modalSessionNonce, profile=${MainActivity.currentProfileName()})"
                            )
                            passedWebSession = modalSessionNonce
                            onLoginSuccess()
                            return@dismissed
                        }
                        // 仅当进入验证前备份的 cf_clearance 未被真实 403 挑战证伪时才原样恢复（保留原始 Partitioned 属性并同步确认健康），
                        // 严禁把已被服务端 403 拒绝的死票据洗白塞回 WebKit！
                        val effBackupCf = currentEffectiveOpenedClearance()
                        val effBackupChallenged = currentEffectiveOpenedWasChallenged()
                        val effBackupSpecs = currentEffectiveOpenedRawCfSpecs()
                        if (!oneShotForceRefresh && !effBackupChallenged && !effBackupCf.isNullOrBlank()) {
                            activityScope.launch {
                                restoreBackupCfClearanceInWebKit(
                                    cookieManager = cm,
                                    backupCf = effBackupCf,
                                    backupWasChallenged = false,
                                    rawCookieSpecs = effBackupSpecs
                                )
                            }
                        }
                        if (!do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator.isActive()) {
                            do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator.recordRoundFailure(null)
                        }
                        PlatformSessionRecovery.forumConnection.discardUnfinishedVerification()
                        onDismiss()
                        return@dismissed
                    }
                    runCatching {
                        val cm = MainActivity.currentWebViewCookieManager()
                        val latestCookies = cm.getCookie("https://linux.do").orEmpty()
                        val purgedStaleSet = currentPurgedStaleClearances()
                        val effectiveCookies = if (purgedStaleSet.isNotEmpty()) {
                            do_.linux.lindo.core.network.ManualForceRefreshPolicy.stripRejectedStaleClearance(
                                rawCookies = latestCookies,
                                purgedStaleClearances = purgedStaleSet
                            )
                        } else {
                            latestCookies
                        }
                        val latestClearance = getCookieValue(effectiveCookies, "cf_clearance")
                        val rotated = !latestClearance.isNullOrBlank() &&
                            latestClearance !in currentEffectiveModalInitialClearances() &&
                            latestClearance !in purgedStaleSet &&
                            !CfClearanceAuthority.isChallenged(latestClearance)
                        if (effectiveCookies.isNotBlank()) {
                            CookieSentinel.syncFromAuthoritativeBrowserCookieString(effectiveCookies, verified = rotated)
                        }
                        if (rotated) {
                            LinuxDoRepository.clearChallengeCooldown()
                            val freshCsrf = JSONObject.quote(LinuxDoRepository.getCachedCsrfToken().orEmpty())
                            runOnUiThread {
                                apiWebView?.evaluateJavascript(
                                    "window.__lindoCsrf = $freshCsrf || null; window.__lindoCsrfPromise = null;",
                                    null
                                )
                            }
                        }
                        activityScope.launch(cookieIoDispatcher) {
                            runCatching { cm.flush() }
                            persistSessionToDisk()
                        }
                    }
                    onDismiss()
                },
                onLoginSuccess = {
                    NetworkRecoveryPolicy.androidVerifying = false
                    val cm = MainActivity.currentWebViewCookieManager()
                    val latestCookies = runCatching { cm.getCookie("https://linux.do").orEmpty() }.getOrDefault("")
                    val purgedStaleSet = currentPurgedStaleClearances()
                    val baselineInitial = currentEffectiveModalInitialClearances()
                    val rawObservedAfterSuccess = getAllCookieValues(latestCookies, "cf_clearance")
                    val hasRotatedAfterSuccess = do_.linux.lindo.core.network.CfClearanceAuthority.selectRotatedVerifyCandidate(
                        observedClearances = rawObservedAfterSuccess,
                        initialClearances = baselineInitial,
                        purgedStaleClearances = purgedStaleSet,
                        probedFailedClearances = modalProbedFailedClearances.toSet()
                    ) != null
                    val stripSet = when {
                        purgedStaleSet.isNotEmpty() -> purgedStaleSet
                        hasRotatedAfterSuccess -> baselineInitial
                        else -> emptySet()
                    }
                    val effectiveCookies = if (stripSet.isNotEmpty()) {
                        do_.linux.lindo.core.network.ManualForceRefreshPolicy.stripRejectedStaleClearance(
                            rawCookies = latestCookies,
                            purgedStaleClearances = stripSet
                        )
                    } else {
                        latestCookies
                    }
                    val observedAfterSuccess = getAllCookieValues(effectiveCookies, "cf_clearance")
                    val canPromoteVerified = !isVerifyUrl || observedAfterSuccess.any {
                        !CfClearanceAuthority.isChallenged(it) &&
                            it !in purgedStaleSet &&
                            it !in modalProbedFailedClearances
                    }
                    if (isVerifyUrl) {
                        if (hasRotatedAfterSuccess) {
                            clearTempPreVerifyCfBackup()
                        }
                        val hasFreshModalCsrf = !LinuxDoRepository.getCachedCsrfToken().isNullOrBlank()
                        resetPostVerifyGuardsAndRefreshOriginAsync(
                            cm = cm,
                            effectiveCookies = effectiveCookies,
                            canPromoteVerified = canPromoteVerified,
                            csrfUpdatedInModal = hasFreshModalCsrf
                        )
                        passedWebSession = modalSessionNonce
                        onLoginSuccess()
                    } else {
                        if (effectiveCookies.isNotBlank()) {
                            CookieSentinel.syncFromAuthoritativeBrowserCookieString(effectiveCookies, verified = canPromoteVerified)
                        }
                        LinuxDoRepository.clearChallengeCooldown()
                        val freshCsrf = JSONObject.quote(LinuxDoRepository.getCachedCsrfToken().orEmpty())
                        runOnUiThread {
                            apiWebView?.evaluateJavascript(
                                "window.__lindoCsrf = $freshCsrf || window.__lindoCsrf || null; window.__lindoCsrfPromise = null;",
                                null
                            )
                        }
                        lastVerifyCookieSyncJob = activityScope.launch(cookieIoDispatcher) {
                            runCatching { cm.flush() }
                            runCatching { ensureAuthCookiesInWebKit(cm) }
                            persistSessionToDisk()
                        }
                        if (do_.linux.lindo.core.network.webPagePurpose(resolvedModalUrl) == do_.linux.lindo.core.network.WebPagePurpose.LOGIN) {
                            triggerSessionBootstrapAsync(reason = "web_login", force = true, delayMs = 1_500L)
                        }
                        onLoginSuccess()
                    }
                },
                onLaunchFileChooser = ::launchWebFileChooser
            )
        }

        // 6. 注册异步 Promise 级 WebView HTTP 执行器与 JSON 兜底器 + 媒体文件选择器与 Multipart 上传器
        UserApiKeyAuthManager.webViewHttpExecutor = { url, method, formParams, headers ->
            AccountSessionGate.read { executeHttpViaWebViewBridge(url, method, formParams, headers) }
        }
        UserApiKeyAuthManager.webViewJsonFetcher = { targetUrl ->
            AccountSessionGate.read { executeHttpViaWebViewBridge(targetUrl, "GET", null, emptyMap())?.second }
        }
        UserApiKeyAuthManager.webViewBinaryFetcher = { targetUrl ->
            AccountSessionGate.read { fetchBinaryViaWebViewBridge(targetUrl) }
        }
        UserApiKeyAuthManager.webViewConnectHtmlFetcher = { allowInteractiveEscalation ->
            AccountSessionGate.read { fetchConnectPageHtmlViaWebView(allowInteractiveEscalation) }
        }
        PlatformMediaPicker.launchPicker = { mimeType, onPicked ->
            pendingMediaPickCallback = onPicked
            runCatching {
                mediaPickerLauncher.launch(mimeType.ifBlank { "*/*" })
            }
        }
        do_.linux.lindo.ui.PlatformRichMediaBridge.pickMultipleMedia = { mimeType, onPicked ->
            pendingMultiMediaPickCallback = onPicked
            runCatching {
                multiMediaPickerLauncher.launch(mimeType.ifBlank { "image/*" })
            }
        }
        do_.linux.lindo.ui.PlatformRichMediaBridge.saveImageToGallery = { url, fileName ->
            saveImageToAndroidGallery(applicationContext, url, fileName)
        }
        do_.linux.lindo.ui.PlatformRichMediaBridge.audioControllerFactory = {
            AndroidMediaPlayerAudioController(applicationContext)
        }
        do_.linux.lindo.ui.PlatformRichMediaBridge.inlineVideoPlayerContent = { url, onOpenExternal ->
            AndroidInlineVideoPlayer(url = url, onOpenExternal = onOpenExternal)
        }
        PlatformMediaPicker.webViewBinaryUploadExecutor = { fileName, mimeType, rawBytes ->
            AccountSessionGate.read { executeMultipartUploadViaWebViewBridge(fileName, mimeType, rawBytes) }
        }
        PlatformMediaPicker.webViewUploadExecutor = { fileName, mimeType, base64Bytes ->
            AccountSessionGate.read { executeMultipartUploadViaWebViewBridge(fileName, mimeType, base64Bytes) }
        }

        SavedAccounts.refreshBrowserCookies = {
            runOnCookieIo {
                val cm = MainActivity.currentWebViewCookieManager()
                runCatching { cm.flush() }
                CookieSentinel.syncFromAuthoritativeBrowserCookieString(cm.getCookie("https://linux.do").orEmpty())
            }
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
            val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT)
                else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
            enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        }
        setContent {
            val currentIntent = remember(debugPreviewGeneration) { intent }
            val isDebuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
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
                        AndroidWebLoginModal(openedLink!!, { openedLink = null }, { openedLink = null }, ::launchWebFileChooser)
                    } else {
                        LinDoReadRegressionPreview(previewScene.wireKey, cooked, closePreview, { openedLink = it })
                    }
                }
                DebugPreviewScene.WEB,
                DebugPreviewScene.WEB_CRASH,
                DebugPreviewScene.CONNECT -> {
                    val targetUrl = when (previewScene) {
                        DebugPreviewScene.WEB_CRASH -> "chrome://crash"
                        DebugPreviewScene.CONNECT -> "https://connect.linux.do/"
                        else -> "https://linux.do/"
                    }
                    AndroidWebLoginModal(
                        initialUrl = targetUrl,
                        onDismiss = closePreview,
                        onLoginSuccess = closePreview,
                        onLaunchFileChooser = ::launchWebFileChooser
                    )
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
        if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent.getBooleanExtra("lindo.import_cookies", false)) {
            activityScope.launch {
                importPrivateDebugCookies()
            }
        }

        if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent.getBooleanExtra("lindo.self_test", false)) {
            activityScope.launch {
                val reportFile = java.io.File(filesDir, "network-self-test.log")
                fun logLine(msg: String) {
                    runCatching {
                        reportFile.appendText("[${System.currentTimeMillis()}] $msg\n")
                    }
                }
                runCatching { reportFile.writeText("") }
                withContext(Dispatchers.Main) {
                    apiWebView?.onResume()
                    apiWebView?.resumeTimers()
                }
                val startCookies = withContext(Dispatchers.Main) {
                    runCatching { MainActivity.currentWebViewCookieManager().getCookie("https://linux.do").orEmpty() }.getOrDefault("")
                }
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
                val endCookies = withContext(Dispatchers.Main) {
                    runCatching { MainActivity.currentWebViewCookieManager().getCookie("https://linux.do").orEmpty() }.getOrDefault("")
                }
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

        // 将常驻同源 apiWebView 挂载在 1x1 零透明度无交互容器内：
        // 1. 保持 isAttachedToWindow == true 且 windowVisibility == VISIBLE，防止后台切回或锁屏唤醒后 Blink 调度器/Promise 被系统冻结；
        // 2. 1x1 极微尺寸 + alpha=0f 绝不命中各家国产 ROM 对「全屏可见 WebView」的 60Hz 降频规则，保障主界面满血 120Hz/144Hz。
        window.decorView.post {
            requestHighRefreshRateDisplay()
            runCatching {
                apiWebView?.let { attachApiWebViewInTinyHost(it) }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        window.decorView.post {
            requestHighRefreshRateDisplay()
            runCatching {
                apiWebView?.onResume()
                apiWebView?.resumeTimers()
            }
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

    private fun attachApiWebViewInTinyHost(wv: WebView) {
        if (wv !== apiWebView) return
        if (isFinishing || isDestroyed) return
        val decorGroup = window?.decorView as? ViewGroup ?: return
        val dm = resources.displayMetrics
        val viewportW = dm.widthPixels.coerceAtLeast(360)
        val viewportH = dm.heightPixels.coerceAtLeast(640)
        val host = apiWebViewHost?.takeIf { it.parent === decorGroup } ?: object : android.widget.FrameLayout(this) {
            override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean = false
        }.apply {
            // 与 ensureSilentVerifyHost 对齐使用 0.01f（避免 Android HWUI 对 alpha = 0f 执行剔除节流导致 FingerprintJS/定时器异常）
            alpha = 0.01f
            clipChildren = true
            clipToPadding = true
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            layoutParams = ViewGroup.LayoutParams(1, 1)
            decorGroup.addView(this)
            apiWebViewHost = this
        }
        if (wv.parent !== host) {
            (wv.parent as? ViewGroup)?.removeView(wv)
            host.removeAllViews()
            host.addView(wv, android.widget.FrameLayout.LayoutParams(viewportW, viewportH))
        }
    }

    private suspend fun rebuildApiWebView(
        reason: String,
        force: Boolean = false,
        expectedGeneration: Long? = null
    ): Boolean {
        if (isFinishing || isDestroyed) return false
        return rebuildApiWebViewMutex.withLock {
            if (isFinishing || isDestroyed) return@withLock false
            if (expectedGeneration != null &&
                !pendingTransportRecycleOnNextUse &&
                apiWebView != null &&
                apiWebViewReady.isCompleted &&
                apiWebViewOriginHealthy &&
                apiWebViewGeneration != expectedGeneration
            ) {
                return@withLock true
            }
            val now = System.currentTimeMillis()
            if (!force && apiWebView != null && apiWebViewReady.isCompleted && now - lastApiWebViewRebuildAtMs < 2_500L) {
                return@withLock true
            }
            lastApiWebViewRebuildAtMs = now
            pendingTransportRecycleOnNextUse = false
            consecutiveBridgeFailures.set(0)
            val pendingHttpCount = pendingHttpCallbacks.size
            android.util.Log.i("LinDoNetwork", "Rebuilding persistent API WebView ($reason)")
            LinDoDiagnosticLogger.warn(
                DiagnosticCategory.NETWORK,
                "WebViewBridge",
                "Rebuild apiWebView (reason=$reason, gen=$apiWebViewGeneration, abortedHttp=$pendingHttpCount, net=${activeTransportSignature.ifBlank { "none" }})"
            )
            withContext(Dispatchers.Main) {
                runCatching {
                    val cm = MainActivity.currentWebViewCookieManager()
                    cm.flush()
                    val cookies = cm.getCookie("https://linux.do").orEmpty()
                    if (cookies.isNotBlank()) {
                        CookieSentinel.syncFromAuthoritativeBrowserCookieString(cookies)
                    }
                }
                val old = apiWebView
                apiWebView = null
                // 用非级联中止哨兵唤醒挂起回调而非 cancel() 或 0，确保外层 executeHttp 安静在已重建实例上自愈重试且不触发二次连环重建
                pendingHttpCallbacks.values.forEach { it.complete(REBUILD_ABORTED_STATUS to REBUILD_ABORTED_BODY) }
                pendingHttpCallbacks.clear()
                pendingHttpMeta.clear()
                pendingBinaryCallbacks.values.forEach { it.complete(Triple(REBUILD_ABORTED_STATUS, "", "")) }
                pendingBinaryCallbacks.clear()
                pendingBootstrapCallbacks.values.forEach { it.complete("""{"ok":false,"phase":"aborted","error":"webview_rebuild"}""") }
                pendingBootstrapCallbacks.clear()
                if (old != null) {
                    runCatching { releaseNativeWebView(old) }
                }
                apiWebViewReady = CompletableDeferred()
                initPersistentApiWebView()
            }
            withTimeoutOrNull(8_000L) { apiWebViewReady.await() } == true
        }
    }

    /**
     * 进程内无感重置 Chromium NetworkContext / QuicSessionPool / ClientSocketPool：
     * 通过 androidx.webkit ProfileStore 轮换到全新隔离 Profile（同步全部会话与 CF Cookie，并双向回写 Default），
     * 彻底破除 Android WebView 在 VPN 切节点或 WiFi↔5G 切换后的进程级连接池黑洞，同时 100% 保持 Chromium BoringSSL TLS 指纹。
     */
    private suspend fun rotateWebViewNetworkProfile(
        reason: String,
        expectedGeneration: Long
    ): Boolean {
        if (isFinishing || isDestroyed || !isMultiProfileSupported()) return false
        if (do_.linux.lindo.core.network.EchRoutingPolicy.snapshot.active) return false
        if (do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator.isActive()) return false
        return rebuildApiWebViewMutex.withLock {
            if (isFinishing || isDestroyed) return@withLock false
            if (do_.linux.lindo.core.network.EchRoutingPolicy.snapshot.active ||
                do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator.isActive()
            ) {
                return@withLock false
            }
            if (apiWebView != null && apiWebViewReady.isCompleted && apiWebViewGeneration != expectedGeneration) {
                return@withLock true
            }
            val now = System.currentTimeMillis()
            if (now - lastProfileRotateAtMs < 300_000L) {
                return@withLock false
            }
            val oldProfileName = activeWebViewProfileName
            val nextProfileName = "$ROTATED_PROFILE_PREFIX${++rotatedProfileSeq}"
            val pendingHttpCount = pendingHttpCallbacks.size
            val prevCm = currentWebViewCookieManager()
            val snapshotCookies = runOnCookieIo {
                runCatching { prevCm.flush() }
                runCatching { prevCm.getCookie("https://linux.do").orEmpty() }.getOrDefault("")
            }
            if (snapshotCookies.isNotBlank()) {
                CookieSentinel.syncFromAuthoritativeBrowserCookieString(snapshotCookies)
                if (oldProfileName != androidx.webkit.Profile.DEFAULT_PROFILE_NAME) {
                    copySessionCookiesInto(snapshotCookies, CookieManager.getInstance())
                }
            }
            val createdPair = withContext(Dispatchers.Main) {
                runCatching {
                    val store = androidx.webkit.ProfileStore.getInstance()
                    val newProfile = store.getOrCreateProfile(nextProfileName)
                    store to newProfile.cookieManager
                }.getOrNull()
            } ?: return@withLock false
            val (store, newCm) = createdPair
            // 严格等待所有会话 Cookie 的 ValueCallback 提交完毕后再激活并初始化新 WebView（绝不回写 cf_clearance）
            copySessionCookiesInto(snapshotCookies, newCm)

            val switched = withContext(Dispatchers.Main) {
                runCatching {
                    takeHandoffVerifyWebView()?.let { runCatching { releaseNativeWebView(it) } }
                    clearTempPreVerifyCfBackup()
                    CfClearanceAuthority.reset()
                    CookieSentinel.removeCookieByName("cf_clearance", domain = "linux.do")
                    activeWebViewProfileName = nextProfileName
                    activeProfileCookieManager = newCm
                    lastProfileRotateAtMs = now
                    lastApiWebViewRebuildAtMs = now
                    pendingTransportRecycleOnNextUse = false
                    consecutiveBridgeFailures.set(0)
                    consecutiveTimeoutBlackholeCount.set(0)
                    do_.linux.lindo.core.network.NetworkPolicyEngine.timeoutBlackholeDetector.markProfileRotated(now)

                    val old = apiWebView
                    apiWebView = null
                    pendingHttpCallbacks.values.forEach { it.complete(REBUILD_ABORTED_STATUS to REBUILD_ABORTED_BODY) }
                    pendingHttpCallbacks.clear()
                    pendingHttpMeta.clear()
                    pendingBinaryCallbacks.values.forEach { it.complete(Triple(REBUILD_ABORTED_STATUS, "", "")) }
                    pendingBinaryCallbacks.clear()
                    pendingBootstrapCallbacks.values.forEach { it.complete("""{"ok":false,"phase":"aborted","error":"profile_rotate"}""") }
                    pendingBootstrapCallbacks.clear()
                    if (old != null) {
                        runCatching { releaseNativeWebView(old) }
                    }
                    if (oldProfileName.startsWith(ROTATED_PROFILE_PREFIX)) {
                        runCatching { store.deleteProfile(oldProfileName) }
                    }
                    apiWebViewReady = CompletableDeferred()
                    initPersistentApiWebView()
                    true
                }.getOrDefault(false)
            }
            if (switched) {
                LinDoDiagnosticLogger.warn(
                    DiagnosticCategory.NETWORK,
                    "WebViewBridge",
                    "Rotated Chromium network profile ($oldProfileName -> $nextProfileName, reason=$reason, abortedHttp=$pendingHttpCount, net=${activeTransportSignature.ifBlank { "none" }})"
                )
                withTimeoutOrNull(8_000L) { apiWebViewReady.await() } == true
            } else {
                false
            }
        }
    }

    private suspend fun ensureHealthyApiWebView(forceCheck: Boolean = false) {
        if (isFinishing || isDestroyed) return
        apiWebViewNavBarrier?.let {
            it.await()
            return
        }
        if (apiWebView != null && !pendingTransportRecycleOnNextUse && !apiWebViewReady.isCompleted) {
            withTimeoutOrNull(8_000L) { apiWebViewReady.await() }
        }
        val observedGen = apiWebViewGeneration
        val current = apiWebView
        if (current == null || pendingTransportRecycleOnNextUse || !apiWebViewOriginHealthy) {
            val forceRecycle = pendingTransportRecycleOnNextUse || !apiWebViewOriginHealthy
            if (pendingTransportRecycleOnNextUse) {
                do_.linux.lindo.ech.EchGatewayManager.awaitReconcileAndProxyReady()
            }
            rebuildApiWebView(
                reason = when {
                    current == null -> "missing_webview"
                    pendingTransportRecycleOnNextUse -> "network_changed_recycle"
                    else -> "unhealthy_origin_doc"
                },
                force = forceRecycle,
                expectedGeneration = observedGen
            )
            return
        }
        withContext(Dispatchers.Main) {
            runCatching {
                attachApiWebViewInTinyHost(current)
                if (UserPresenceService.isForeground) {
                    current.onResume()
                    current.resumeTimers()
                }
            }
        }
        if (!forceCheck) return
        val pingDeferred = CompletableDeferred<Boolean>()
        withContext(Dispatchers.Main) {
            runCatching {
                val live = apiWebView
                if (live == null) {
                    pingDeferred.complete(false)
                } else {
                    live.evaluateJavascript(
                        "(function(){return (window.location && window.location.origin === 'https://linux.do' && window.location.protocol === 'https:') ? 'ok' : 'bad';})();"
                    ) { res ->
                        pingDeferred.complete(decodeJsStringResult(res) == "ok")
                    }
                }
            }.onFailure {
                pingDeferred.complete(false)
            }
        }
        val alive = withTimeoutOrNull(1_200L) { pingDeferred.await() } == true
        if (!alive) {
            rebuildApiWebView(reason = "js_origin_liveness_failed", force = false, expectedGeneration = observedGen)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initPersistentApiWebView() {
        if (apiWebView != null) return
        runCatching {
            val wv = WebView(this)
            bindWebViewToActiveProfile(wv)
            // 严禁手动删改 "; wv" 或覆盖 userAgentString：
            // 所有 WebView 保持原生 User-Agent，避免应用自行制造 UA / Client Hints 差异；是否放行仍由站点决定
            val nativeUa = wv.settings.userAgentString
            UserApiKeyAuthManager.customUserAgent = nativeUa
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            val cm = currentWebViewCookieManager()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, true)

            apiWebViewBootstrapChallenged = false
            apiWebViewOriginHealthy = false
            apiMainDocumentCommitted = false
            // 仅在文档完成提交且 V8 已确认处于 https://linux.do 同源上下文后才清空挑战 DOM；
            // 严禁在 onPageCommitVisible / 加载中途调用 live.stopLoading() 或 window.stop()，
            // 否则 Chromium NavigationController 会中止初始导航并将 window.location 回退到 about:blank！
            fun neutralizeBootstrapChallengePage(target: WebView?) {
                val live = target ?: return
                live.evaluateJavascript(
                    """
                    (function() {
                        try {
                            if (!window.location || window.location.origin !== 'https://linux.do' || window.location.protocol !== 'https:') {
                                return 'not_ready';
                            }
                            if (document && document.documentElement) {
                                document.documentElement.innerHTML = '<head><title>LinDo Bridge</title></head><body></body>';
                            }
                        } catch (_) {}
                        window.__lindoCsrf = null;
                        window.__lindoCsrfPromise = null;
                        window.__lindoIgnoreDomCsrf = true;
                        return 'ok';
                    })();
                    """.trimIndent(),
                    null
                )
                live.evaluateJavascript(installBinaryBridgeHelperJs, null)
            }
            fun confirmCommittedLinuxDoOrigin(
                target: WebView?,
                neutralizeChallengeDom: Boolean,
                onOriginVerified: (() -> Unit)? = null
            ) {
                val live = target ?: return
                if (live !== apiWebView) return
                live.evaluateJavascript(
                    "(function(){return (window.location && window.location.origin === 'https://linux.do' && window.location.protocol === 'https:') ? 'ok' : 'bad';})();"
                ) { raw ->
                    if (live !== apiWebView) return@evaluateJavascript
                    if (decodeJsStringResult(raw) != "ok") return@evaluateJavascript
                    val becameCommitted = !apiMainDocumentCommitted || !apiWebViewOriginHealthy
                    apiMainDocumentCommitted = true
                    apiWebViewOriginHealthy = true
                    if (becameCommitted) {
                        apiWebViewDocEpoch.incrementAndGet()
                    }
                    if (apiWebViewBootstrapChallenged && neutralizeChallengeDom) {
                        neutralizeBootstrapChallengePage(live)
                    } else {
                        live.evaluateJavascript(installBinaryBridgeHelperJs, null)
                    }
                    onOriginVerified?.invoke()
                    if (restoreNavigationStarted) apiWebViewCommitSignal?.complete(true)
                    if (!apiWebViewReady.isCompleted) {
                        apiWebViewReady.complete(true)
                    }
                }
            }
            wv.addJavascriptInterface(LinDoJsBridge(), "LinDoJsBridge")
            wv.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): android.webkit.WebResourceResponse? {
                    if (request != null &&
                        request.isForMainFrame &&
                        request.url?.scheme.equals("https", ignoreCase = true) &&
                        request.url?.host.equals("linux.do", ignoreCase = true) &&
                        request.url?.path == BRIDGE_BOOTSTRAP_PATH
                    ) {
                        return createSyntheticBridgeOriginResponse()
                    }
                    if (request != null) {
                        MainActivity.webViewTestInterceptor?.intercept(MainActivity.WebViewHostRole.API_BRIDGE, request)?.let { return it }
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (view != null && view !== apiWebView) return
                    if (apiWebViewCommitSignal != null && url?.startsWith(BRIDGE_BOOTSTRAP_URL, ignoreCase = true) == true) {
                        restoreNavigationStarted = true
                    }
                    apiMainDocumentFailed = false
                    apiMainDocumentCommitted = false
                    apiWebViewOriginHealthy = false
                    val nextEpoch = apiWebViewDocEpoch.incrementAndGet()
                    // 捕获非预期主文档跳转，立即结算旧 docEpoch 挂起请求，杜绝 V8 上下文销毁后盲等 19s/28.5s
                    if (pendingHttpMeta.isNotEmpty()) {
                        val staleIds = pendingHttpMeta.entries
                            .filter { it.value.docEpoch in 1L until nextEpoch }
                            .map { it.key }
                        for (staleId in staleIds) {
                            val meta = pendingHttpMeta.remove(staleId)
                            val cb = pendingHttpCallbacks.remove(staleId) ?: continue
                            if (meta?.isRead == true) {
                                cb.complete(REBUILD_ABORTED_STATUS to REBUILD_ABORTED_BODY)
                            } else {
                                cb.complete(0 to "[BRIDGE_DIAG:doc_nav_aborted] oldEpoch=${meta?.docEpoch ?: 0L} newEpoch=$nextEpoch")
                            }
                        }
                    }
                    if (pendingBinaryCallbacks.isNotEmpty()) {
                        val binIds = pendingBinaryCallbacks.keys.toList()
                        for (binId in binIds) {
                            pendingBinaryCallbacks.remove(binId)?.complete(Triple(REBUILD_ABORTED_STATUS, "", ""))
                        }
                    }
                    if (pendingBootstrapCallbacks.isNotEmpty()) {
                        val bootIds = pendingBootstrapCallbacks.keys.toList()
                        for (bootId in bootIds) {
                            pendingBootstrapCallbacks.remove(bootId)?.complete("""{"ok":false,"phase":"aborted","error":"doc_nav"}""")
                        }
                    }
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    if (view != null && view !== apiWebView) return
                    if (do_.linux.lindo.core.network.AndroidWebViewBridgeContract.isValidLinuxDoDocumentUrl(url)) {
                        confirmCommittedLinuxDoOrigin(view, neutralizeChallengeDom = false)
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: android.webkit.WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    if (view != null && view !== apiWebView) return
                    if (request?.isForMainFrame == true &&
                        request.url?.host.equals("linux.do", ignoreCase = true)
                    ) {
                        val status = errorResponse?.statusCode ?: 0
                        apiMainDocumentFailed = status >= 400
                        val cfHdr = errorResponse?.responseHeaders?.entries?.firstOrNull {
                            it.key.equals("cf-mitigated", ignoreCase = true)
                        }?.value.orEmpty()
                        if (status in setOf(403, 429, 503) && cfHdr.equals("challenge", ignoreCase = true)) {
                            apiWebViewBootstrapChallenged = true
                        }
                        if (apiMainDocumentCommitted &&
                            do_.linux.lindo.core.network.AndroidWebViewBridgeContract.isValidLinuxDoDocumentUrl(view?.url)
                        ) {
                            confirmCommittedLinuxDoOrigin(view, neutralizeChallengeDom = false)
                        }
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (view != null && view !== apiWebView) return
                    if (request?.isForMainFrame == true &&
                        request.url?.host.equals("linux.do", ignoreCase = true)
                    ) {
                        // 主框架网络错误会落入 chrome-error://chromewebdata/（origin === "null"）：
                        // 严禁将其标为 true 放行，否则后续所有同源 fetch() 将以 3~8ms TypeError: Failed to fetch 连续报错！
                        apiMainDocumentFailed = true
                        apiWebViewOriginHealthy = false
                        apiWebViewCommitSignal?.complete(false)
                        if (!apiWebViewReady.isCompleted) {
                            apiWebViewReady.complete(false)
                        }
                    }
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: android.webkit.SslErrorHandler?,
                    error: android.net.http.SslError?
                ) {
                    val host = error?.url?.let { runCatching { Uri.parse(it).host }.getOrNull() }
                    if (do_.linux.lindo.ech.EchGatewayManager.verifyWebViewSslError(error, host)) {
                        handler?.proceed()
                    } else {
                        handler?.cancel()
                    }
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (apiWebView !== view) {
                        runCatching { releaseNativeWebView(view, rendererGone = true) }
                        return true
                    }
                    LinDoDiagnosticLogger.error(
                        DiagnosticCategory.SYSTEM,
                        "WebViewBridge",
                        "Persistent apiWebView renderer process gone (didCrash=${detail.didCrash()}, gen=$apiWebViewGeneration, pendingHttp=${pendingHttpCallbacks.size})"
                    )
                    apiWebView = null
                    apiWebViewOriginHealthy = false
                    apiWebViewCommitSignal?.complete(false)
                    pendingHttpCallbacks.values.forEach { it.complete(REBUILD_ABORTED_STATUS to REBUILD_ABORTED_BODY) }
                    pendingHttpCallbacks.clear()
                    pendingHttpMeta.clear()
                    pendingBinaryCallbacks.values.forEach { it.complete(Triple(REBUILD_ABORTED_STATUS, "", "")) }
                    pendingBinaryCallbacks.clear()
                    pendingBootstrapCallbacks.values.forEach { it.complete("""{"ok":false,"phase":"aborted","error":"renderer_gone"}""") }
                    pendingBootstrapCallbacks.clear()
                    releaseNativeWebView(view, rendererGone = true)
                    apiWebViewReady = CompletableDeferred()
                    activityScope.launch {
                        delay(200L)
                        if (apiWebView == null && UserPresenceService.isForeground && !isFinishing && !isDestroyed) {
                            initPersistentApiWebView()
                        }
                    }
                    return true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (view != null && view !== apiWebView) return
                    val validLinuxDoDoc = do_.linux.lindo.core.network.AndroidWebViewBridgeContract.isValidLinuxDoDocumentUrl(url)
                    if (!validLinuxDoDoc) {
                        if (url?.startsWith("chrome-error://", ignoreCase = true) == true) {
                            apiWebViewOriginHealthy = false
                            apiWebViewCommitSignal?.complete(false)
                            if (!apiWebViewReady.isCompleted) {
                                apiWebViewReady.complete(false)
                            }
                        }
                        return
                    }
                    val cookies = cm.getCookie("https://linux.do").orEmpty()
                    if (cookies.isNotBlank()) {
                        CookieSentinel.syncFromAuthoritativeBrowserCookieString(cookies)
                    }
                    confirmCommittedLinuxDoOrigin(view, neutralizeChallengeDom = true) {
                        if (apiWebViewBootstrapChallenged) {
                            if (!CfClearanceAuthority.hasHealthyIncumbent() &&
                                do_.linux.lindo.core.network.SilentVerifyPolicy.shouldAllowProactivePrewarm(
                                    isAuthorized = UserApiKeyAuthManager.isAuthorized(),
                                    reason = "cold_start"
                                )
                            ) {
                                scheduleSilentChallengePrewarmIfNeeded(delayMs = 600L, reason = "cold_start")
                            }
                            return@confirmCommittedLinuxDoOrigin
                        }
                        val seeded = LinuxDoRepository.getCachedCsrfToken().orEmpty()
                        val ownerTag = csrfOwnerTag(cookies)
                        val allowDomCsrf = hasCookieNamed(cookies, "_t") || !UserApiKeyAuthManager.isAuthorized()
                        view?.evaluateJavascript(
                            """
                            (function() {
                                try {
                                    var isChl = !!document.querySelector('#challenge-running,#challenge-stage,#challenge-form,.cf-turnstile,iframe[src*="challenges.cloudflare.com"]') ||
                                        /^(Just a moment|请稍候)/i.test(document.title || '');
                                    if (isChl) {
                                        try {
                                            if (document && document.documentElement) {
                                                document.documentElement.innerHTML = '<head><title>LinDo Bridge</title></head><body></body>';
                                            }
                                        } catch (_) {}
                                        window.__lindoCsrf = null;
                                        window.__lindoCsrfPromise = null;
                                        window.__lindoIgnoreDomCsrf = true;
                                        if (window.LinDoJsBridge && window.LinDoJsBridge.onBootstrapChallengeDetected) {
                                            window.LinDoJsBridge.onBootstrapChallengeDetected();
                                        }
                                        return 'challenge';
                                    }
                                    var sp = document.getElementById('d-splash');
                                    if (sp) sp.remove();
                                    if (window.MessageBus && typeof window.MessageBus.stop === 'function') window.MessageBus.stop();
                                    var owner = ${JSONObject.quote(ownerTag)};
                                    var ownerChanged = (window.__lindoCsrfCookieOwner !== owner);
                                    if (ownerChanged) {
                                        window.__lindoCsrf = null;
                                        window.__lindoCsrfPromise = null;
                                        window.__lindoCsrfCookieOwner = owner;
                                    }
                                    var m = document.querySelector('meta[name="csrf-token"]');
                                    var domCsrf = (m && m.content) ? m.content : '';
                                    var allowDom = $allowDomCsrf;
                                    var seeded = ${JSONObject.quote(seeded)};
                                    if (domCsrf && allowDom) {
                                        window.__lindoIgnoreDomCsrf = false;
                                        window.__lindoCsrf = domCsrf;
                                        if (window.LinDoJsBridge && window.LinDoJsBridge.onCsrfTokenUpdated) {
                                            window.LinDoJsBridge.onCsrfTokenUpdated(domCsrf);
                                        }
                                    } else if (seeded && !window.__lindoCsrf && !ownerChanged) {
                                        window.__lindoCsrf = seeded;
                                    }
                                    return domCsrf ? 'ready' : 'no_csrf';
                                } catch (_) {
                                    return 'err';
                                }
                            })();
                            """.trimIndent(),
                            null
                        )
                        if (apiWebViewBootstrapChallenged &&
                            !hasCookieNamed(cookies, "cf_clearance") &&
                            UserApiKeyAuthManager.isAuthorized()
                        ) {
                            scheduleSilentChallengePrewarmIfNeeded(delayMs = 800L, reason = "cold_start")
                        }
                    }
                }
            }
            apiWebView = wv
            apiWebViewGeneration += 1L
            attachApiWebViewInTinyHost(wv)
            val dm = resources.displayMetrics
            val viewportW = dm.widthPixels.coerceAtLeast(360)
            val viewportH = dm.heightPixels.coerceAtLeast(640)
            wv.measure(
                View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(viewportH, View.MeasureSpec.EXACTLY)
            )
            wv.layout(0, 0, viewportW, viewportH)
            if (UserPresenceService.isForeground) {
                wv.onResume()
                wv.resumeTimers()
            }
            // 通过 shouldInterceptRequest 内存级返回 https://linux.do/__lindo_bridge__ 同源空文档（不发起外部网络请求），
            // 避免联网加载 /about 在 VPN 握手或触发挑战时造成 8s~16s 空转等待与 chrome-error:// 掉源。
            if (do_.linux.lindo.ech.EchGatewayManager.hasPendingProxyOverride()) {
                activityScope.launch(Dispatchers.Main.immediate) {
                    do_.linux.lindo.ech.EchGatewayManager.awaitPendingProxyOverride(600L)
                    if (apiWebView === wv && !isFinishing && !isDestroyed) {
                        loadBridgeOriginDocument(wv)
                    }
                }
            } else {
                loadBridgeOriginDocument(wv)
            }
        }.onFailure {
            apiWebView = null
            apiWebViewOriginHealthy = false
            if (!apiWebViewReady.isCompleted) {
                apiWebViewReady.complete(false)
            }
            android.util.Log.w("LinDoNetwork", "Could not initialize API WebView", it)
        }
    }

    private fun loadBridgeOriginDocument(wv: WebView) {
        wv.loadUrl(BRIDGE_BOOTSTRAP_URL)
    }

    /**
     * 过盾成功拿到新 `cf_clearance` 或检测到 `origin_lost` 后，确保常驻 `apiWebView` 处于健康同源文档上下文：
     * - 快路径：已处于健康同源文档时仅清理冷却标记，绝不重载文档腰斩在途 `fetch()`；
     * - 重载路径：使用内存级 `loadBridgeOriginDocument` 秒级恢复同源上下文，零网络阻塞。
     */
    internal suspend fun refreshApiWebViewOriginAfterVerify(forceReload: Boolean = false): Boolean =
        apiWebViewNavMutex.withLock {
            if (isFinishing || isDestroyed) return@withLock false
            val target = withContext(Dispatchers.Main) {
                if (apiWebView == null) initPersistentApiWebView()
                apiWebView
            } ?: return@withLock false
            if (!forceReload && !apiWebViewReady.isCompleted) {
                withTimeoutOrNull(3_000L) { apiWebViewReady.await() }
            }
            suspend fun documentReady(): Boolean = withContext(Dispatchers.Main) {
                val ready = apiWebView === target && apiWebViewOriginHealthy &&
                    apiMainDocumentCommitted &&
                    do_.linux.lindo.core.network.AndroidWebViewBridgeContract.isValidLinuxDoDocumentUrl(target.url)
                if (ready) {
                    apiWebViewBootstrapChallenged = false
                    apiMainDocumentFailed = false
                    target.evaluateJavascript("window.__lindoCsrfCooldownUntil = 0;", null)
                }
                ready
            }
            if (!forceReload && documentReady()) return@withLock true
            val drainDeadline = System.currentTimeMillis() + 1_200L
            while (System.currentTimeMillis() < drainDeadline &&
                (pendingHttpCallbacks.isNotEmpty() ||
                    pendingBinaryCallbacks.isNotEmpty() ||
                    pendingBootstrapCallbacks.isNotEmpty())
            ) {
                delay(50L)
            }
            val barrier = CompletableDeferred<Boolean>()
            val commitSignal = CompletableDeferred<Boolean>()
            val epochBefore = apiWebViewDocEpoch.get()
            apiWebViewNavBarrier = barrier
            try {
                withContext(Dispatchers.Main) {
                    if (apiWebView === target) {
                        restoreNavigationStarted = false
                        apiWebViewCommitSignal = commitSignal
                        apiWebViewBootstrapChallenged = false
                        apiMainDocumentFailed = false
                        loadBridgeOriginDocument(target)
                    } else commitSignal.complete(false)
                }
                val committed = withTimeoutOrNull(8_000L) { commitSignal.await() } == true
                val ready = committed && apiWebViewDocEpoch.get() > epochBefore && documentReady()
                barrier.complete(ready)
                ready
            } finally {
                if (apiWebViewCommitSignal === commitSignal) apiWebViewCommitSignal = null
                if (!barrier.isCompleted) barrier.complete(false)
                if (apiWebViewNavBarrier === barrier) apiWebViewNavBarrier = null
            }
        }

    @Volatile
    private var lastPrewarmFinishedAtMs: Long = 0L

    private suspend fun checkVerifiedForumConnection(explicitRetry: Boolean): Boolean = withContext(Dispatchers.Main.immediate) {
        val generation = UserApiKeyAuthManager.sessionGeneration
        val round = do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator.currentRound()
        val modalSession = passedWebSession
        var bootstrapNeedsVerification = false
        PlatformSessionRecovery.forumConnection.check(
            generation, verificationTarget.get(round, generation), explicitRetry,
            { UserApiKeyAuthManager.sessionGeneration }, { reply -> bootstrapNeedsVerification || isChallengeResponse(reply) }
        ) { request ->
            try {
                // The persistent Android WebView needs a committed forum document to issue a same-origin read.
                when {
                    !refreshApiWebViewOriginAfterVerify() -> {
                        bootstrapNeedsVerification = apiWebViewBootstrapChallenged
                        null
                    }
                    else -> {
                        LinuxDoRepository.clearChallengeCooldown()
                        do_.linux.lindo.core.network.NetworkPolicyEngine.clearCsrfCooldown()
                        executeHttpViaWebViewBridge(request.url, "GET", null, request.headers,
                            allowSilentChallengeRetry = false, allowOriginLostRetry = true)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }.also {
            if (it && passedWebSession == modalSession) passedWebSession = null
            LinDoDiagnosticLogger.info(DiagnosticCategory.NETWORK, "SiteVerify",
                "Forum connection result (session=${modalSession ?: "background"}, round=$round, ready=$it, retry=$explicitRetry, stage=${PlatformSessionRecovery.forumConnection.stage})")
        }
    }

    /**
     * 废除一切主动静默预热（`cold_start` / `resume` / `composer_open` / `background_challenge`），
     * 仅在实际前台请求撞到真实 Cloudflare 挑战或用户主动点击验证时才按需访问 `/challenge`。
     */
    @Suppress("UNUSED_PARAMETER")
    private fun scheduleSilentChallengePrewarmIfNeeded(
        delayMs: Long = 800L,
        reason: String = "prewarm"
    ) = Unit

    @Suppress("UNUSED_PARAMETER")
    private fun requestClearancePrewarmFromCore(reason: String) = Unit

    /**
     * 静默验证专用宿主：保留在屏幕可视坐标 `(0, 0)` 内的 `1x1` 裁剪容器（`alpha = 0.01f`、零触摸拦截），
     * 内部子 `WebView` 仍按真实移动端卡片尺寸 `(viewportW, viewportH)` 测量与排版。
     * 注意：严禁使用 `translationX = -10_000f` / `View.INVISIBLE` / `alpha = 0f` 移出屏幕可视边界，
     * 否则 Android HWUI `RenderNode` 会将其快速剔除（跳过 `AwContents.onDraw` 与帧合成），导致 Turnstile 非交互算力校验停摆！
     */
    private fun ensureSilentVerifyHost(): ViewGroup? {
        val decorGroup = window?.decorView as? ViewGroup ?: return null
        silentVerifyHost?.takeIf { it.parent === decorGroup }?.let { return it }
        val host = object : android.widget.FrameLayout(this@MainActivity) {
            override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean = false
        }.apply {
            alpha = 0.01f
            clipChildren = true
            clipToPadding = true
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            layoutParams = ViewGroup.LayoutParams(1, 1)
        }
        decorGroup.addView(host)
        silentVerifyHost = host
        return host
    }

    private fun ensureConnectProbeHost(): ViewGroup? {
        val decorGroup = window?.decorView as? ViewGroup ?: return null
        connectProbeHost?.takeIf { it.parent === decorGroup }?.let { return it }
        val host = object : android.widget.FrameLayout(this@MainActivity) {
            override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean = false
        }.apply {
            alpha = 0.01f
            clipChildren = true
            clipToPadding = true
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            layoutParams = ViewGroup.LayoutParams(1, 1)
        }
        decorGroup.addView(host)
        connectProbeHost = host
        return host
    }

    /**
     * 通过独立 `1x1` 硬件加速顶层 WebView 导航读取 `https://connect.linux.do/` 真实 DOM：
     * - 跨子域 `connect.linux.do` -> `linux.do/session/sso_provider` -> `connect.linux.do` 必须走顶层文档导航才能携带 `SameSite=Lax` 会话并绕开跨域 `fetch` 的 CORP/CORS 阻断；
     * - 遇到非交互 Turnstile 挑战时静默等待最多 8s 自动放行；仅当确认需人工点击且 `allowInteractiveEscalation == true` 时直接在内置弹窗打开 `https://connect.linux.do/`（严禁调用主站 `/challenge` 预删 `linux.do` 的健康 `cf_clearance`！）。
     */
    private suspend fun fetchConnectPageHtmlViaWebView(
        allowInteractiveEscalation: Boolean
    ): String? {
        if (isFinishing || isDestroyed || !UserApiKeyAuthManager.isAuthorized()) return null
        return connectProbeWebViewMutex.withLock {
            if (isFinishing || isDestroyed || !UserApiKeyAuthManager.isAuthorized()) return@withLock null
            val firstOutcome = runSingleConnectProbePass()
            if (!firstOutcome.first.isNullOrBlank()) {
                return@withLock firstOutcome.first
            }
            if (firstOutcome.second && allowInteractiveEscalation && !isFinishing && !isDestroyed) {
                val modalHtml = awaitEmbeddedConnectInteractiveModal()
                if (!modalHtml.isNullOrBlank()) {
                    return@withLock modalHtml
                }
            }
            null
        }
    }

    private suspend fun awaitEmbeddedConnectInteractiveModal(): String? = withContext(Dispatchers.Main) {
        if (isFinishing || isDestroyed) return@withContext null
        val opener = do_.linux.lindo.ui.PlatformSessionRecovery.openEmbeddedConnectModal
            ?: return@withContext null
        val result = CompletableDeferred<String?>()
        val detach = opener { result.complete(it) }
        try {
            withTimeoutOrNull(120_000L) { result.await() }
        } finally {
            detach()
        }
    }

    private suspend fun runSingleConnectProbePass(): Pair<String?, Boolean> {
        if (isFinishing || isDestroyed) return null to false
        runOnCookieIo {
            val cm = MainActivity.currentWebViewCookieManager()
            ensureAuthCookiesInWebKit(cm)
            runCatching { cm.flush() }
        }
        val wakeSignal = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
        val mainFrameFailed = java.util.concurrent.atomic.AtomicBoolean(false)
        val jsInteractiveBegin = java.util.concurrent.atomic.AtomicBoolean(false)
        val cfInteractiveListenerJs = """
            (function(){
              if(window.__lindoConnectCfHooked)return;
              window.__lindoConnectCfHooked=true;
              window.addEventListener('message',function(e){
                try{
                  var d=e&&e.data;
                  if(typeof d==='string'){
                    var t=d.trim();
                    if(t==='interactiveBegin'||t==='interactive-begin'||t==='interactiveTimeout'){
                      console.log('__lindo_connect_cf_interactive__');return;
                    }
                    if(t.charAt(0)==='{'){d=JSON.parse(t);}
                  }
                  if(d&&d.source==='cloudflare-challenge'&&(d.event==='interactiveBegin'||d.event==='interactiveTimeout')){
                    console.log('__lindo_connect_cf_interactive__');
                  }
                }catch(_){}
              },false);
            })();
        """.trimIndent()

        var probeWv: WebView? = null
        var extractedHtml: String? = null
        var needsInteractiveVerify = false
        try {
            val created = withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext false
                val host = ensureConnectProbeHost() ?: return@withContext false
                val cm = currentWebViewCookieManager()
                val dm = resources.displayMetrics
                val viewportW = minOf((dm.widthPixels - (32f * dm.density).toInt()).coerceAtLeast(320), (480f * dm.density).toInt()).coerceAtLeast(320)
                val viewportH = minOf((dm.heightPixels * 0.65f).toInt().coerceAtLeast(420), (520f * dm.density).toInt()).coerceAtLeast(420)
                val preferredUa = apiWebView?.settings?.userAgentString?.takeIf { it.isNotBlank() }
                    ?: UserApiKeyAuthManager.customUserAgent?.takeIf { it.isNotBlank() }
                val wv = WebView(this@MainActivity).apply {
                    bindWebViewToActiveProfile(this)
                    isFocusable = false
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        useWideViewPort = false
                        loadWithOverviewMode = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        if (!preferredUa.isNullOrBlank()) {
                            userAgentString = preferredUa
                        }
                    }
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(this, true)
                    if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
                        runCatching {
                            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                                this,
                                cfInteractiveListenerJs,
                                setOf("https://connect.linux.do", "https://linux.do", "https://challenges.cloudflare.com")
                            )
                        }
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage?): Boolean {
                            if (consoleMessage?.message() == "__lindo_connect_cf_interactive__") {
                                jsInteractiveBegin.set(true)
                                wakeSignal.trySend(Unit)
                                return true
                            }
                            return super.onConsoleMessage(consoleMessage)
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): android.webkit.WebResourceResponse? {
                            if (request != null) {
                                MainActivity.webViewTestInterceptor?.intercept(MainActivity.WebViewHostRole.CONNECT_PROBE, request)?.let { return it }
                            }
                            return super.shouldInterceptRequest(view, request)
                        }
                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            mainFrameFailed.set(true)
                            wakeSignal.trySend(Unit)
                            if (probeWv === view) probeWv = null
                            releaseNativeWebView(view, rendererGone = true)
                            return true
                        }
                        override fun onPageCommitVisible(view: WebView?, url: String?) {
                            super.onPageCommitVisible(view, url)
                            wakeSignal.trySend(Unit)
                        }
                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            wakeSignal.trySend(Unit)
                        }
                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: android.webkit.WebResourceError?
                        ) {
                            super.onReceivedError(view, request, error)
                            if (request?.isForMainFrame == true) {
                                mainFrameFailed.set(true)
                                wakeSignal.trySend(Unit)
                            }
                        }
                        override fun onReceivedSslError(
                            view: WebView?,
                            handler: android.webkit.SslErrorHandler?,
                            error: android.net.http.SslError?
                        ) {
                            val hostName = error?.url?.let { runCatching { Uri.parse(it).host }.getOrNull() }
                            if (do_.linux.lindo.ech.EchGatewayManager.verifyWebViewSslError(error, hostName)) {
                                handler?.proceed()
                            } else {
                                handler?.cancel()
                            }
                        }
                    }
                }
                probeWv = wv
                host.removeAllViews()
                host.addView(wv, android.widget.FrameLayout.LayoutParams(viewportW, viewportH))
                wv.onResume()
                wv.resumeTimers()
                wv.loadUrl("https://connect.linux.do/")
                true
            }
            if (!created) return null to false

            val startMs = System.currentTimeMillis()
            val deadlineMs = startMs + 12_500L
            var clickedLogin = false
            var clickedApprove = false
            var challengeFirstSeenMs = 0L

            while (System.currentTimeMillis() < deadlineMs && !mainFrameFailed.get() && !isFinishing && !isDestroyed) {
                withTimeoutOrNull(250L) { wakeSignal.receive() }
                val activeWv = probeWv ?: break
                val script = do_.linux.lindo.core.connect.ConnectDomProbeContract.buildConnectProbeScript(
                    allowClickLogin = !clickedLogin,
                    allowClickApprove = !clickedApprove
                )
                val rawEval = withContext(Dispatchers.Main) {
                    if (probeWv !== activeWv || isFinishing || isDestroyed) return@withContext null
                    val deferred = CompletableDeferred<String?>()
                    activeWv.evaluateJavascript(script) { res -> deferred.complete(res) }
                    withTimeoutOrNull(1_500L) { deferred.await() }
                }
                val jsonText = decodeJsStringResult(rawEval)
                val obj = jsonText?.let { runCatching { JSONObject(it) }.getOrNull() } ?: continue
                if (obj.optBoolean("autoClickedLogin", false)) {
                    clickedLogin = true
                }
                if (obj.optBoolean("autoClickedApprove", false)) {
                    clickedApprove = true
                }
                if (obj.optBoolean("hasMarkers", false)) {
                    val html = obj.optString("html", "")
                    if (html.isNotBlank()) {
                        extractedHtml = html
                        break
                    }
                }
                if (obj.optBoolean("stuckForumLogin", false)) {
                    needsInteractiveVerify = true
                    break
                }
                if (obj.optBoolean("isChallenge", false)) {
                    val now = System.currentTimeMillis()
                    if (challengeFirstSeenMs == 0L) challengeFirstSeenMs = now
                    if (jsInteractiveBegin.get() || (now - challengeFirstSeenMs) >= do_.linux.lindo.core.network.SilentVerifyPolicy.FOREGROUND_BUDGET_MS) {
                        needsInteractiveVerify = true
                        break
                    }
                } else {
                    challengeFirstSeenMs = 0L
                }
            }

            if (!extractedHtml.isNullOrBlank()) {
                runOnCookieIo {
                    val cm = MainActivity.currentWebViewCookieManager()
                    runCatching { cm.flush() }
                    val latest = cm.getCookie("https://linux.do").orEmpty()
                    if (latest.isNotBlank()) {
                        CookieSentinel.syncFromAuthoritativeBrowserCookieString(latest)
                    }
                }
            }
        } finally {
            val wvToClean = probeWv
            probeWv = null
            if (wvToClean != null) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    runCatching { releaseNativeWebView(wvToClean) }
                }
            }
            wakeSignal.close()
        }
        return extractedHtml to needsInteractiveVerify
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
        if (!launched) {
            UserApiKeyAuthManager.openExternalUrlLauncher?.invoke(url)
        }
    }

    private suspend fun awaitEmbeddedVerificationModal(): VerificationDialogResult = withContext(Dispatchers.Main) {
        if (isFinishing || isDestroyed) return@withContext VerificationDialogResult.Unavailable
        val opener = do_.linux.lindo.ui.PlatformSessionRecovery.openEmbeddedVerifyModal
            ?: return@withContext VerificationDialogResult.Unavailable
        val result = CompletableDeferred<VerificationDialogResult>()
        val detach = opener { result.complete(it) }
        try {
            withTimeoutOrNull(120_000L) { result.await() } ?: VerificationDialogResult.Expired
        } finally {
            detach()
        }
    }

    /**
     * Android 统一前台交互过盾入口（`PlatformSessionRecovery.verifySession`）：
     * - 若静默轮次已在跑，把该轮升舱并合流等待结果，杜绝重复开窗；
     * - 否则以 `MANUAL` 绕过冷却单飞弹出内置验证窗并等待结果。
     */
    private suspend fun verifyInteractiveChallengeSession(allowFollowerRetry: Boolean = true): Boolean {
        if (isFinishing || isDestroyed) return false
        if (PlatformSessionRecovery.forumConnection.stage == ForumConnectionStage.Checking) return false
        PlatformSessionRecovery.forumConnection.clearIfNotChecking()
        do_.linux.lindo.core.network.NetworkPolicyEngine.clearUserDismissedVerify()
        val callerDeadline = kotlin.coroutines.coroutineContext[do_.linux.lindo.core.network.ActiveCallDeadlineContext]?.deadline
        val coordinator = do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator
        val modalBeforeJoin = MainActivity.currentModalSessionNonceForTest()
        coordinator.clearCooldownForManualVerify()
        if (coordinator.isActive()) {
            silentPanelRequested = true
        }
        callerDeadline?.pause()
        try {
            return when (
                val decision = coordinator.joinOrStart(
                    requested = do_.linux.lindo.core.network.VerifyPresentation.MANUAL,
                    nowMs = System.currentTimeMillis()
                )
            ) {
                is do_.linux.lindo.core.network.VerifyJoin.Follower -> {
                    val followerPassed = decision.deferred.await().passed
                    if (followerPassed) {
                        awaitVerifyCompletionCookieSync()
                        true
                    } else if (allowFollowerRetry && MainActivity.currentModalSessionNonceForTest() == modalBeforeJoin) {
                        // 刚合流的后台静默轮次在升舱前已退出/失败且未曾打开交互面板：立即重新作为 MANUAL Leader 弹出面板，杜绝点击无反应！
                        verifyInteractiveChallengeSession(allowFollowerRetry = false)
                    } else {
                        false
                    }
                }
                is do_.linux.lindo.core.network.VerifyJoin.RecentPass -> true
                is do_.linux.lindo.core.network.VerifyJoin.BlockedByCooldown -> false
                is do_.linux.lindo.core.network.VerifyJoin.Leader -> {
                    var passed = false
                    var abandoned = false
                    try {
                        val result = awaitEmbeddedVerificationModal()
                        passed = result == VerificationDialogResult.Passed
                        abandoned = result == VerificationDialogResult.Expired || result == VerificationDialogResult.Dismissed ||
                            PlatformSessionRecovery.forumConnection.stage != ForumConnectionStage.Idle
                    } catch (ce: CancellationException) {
                        abandoned = true
                        throw ce
                    } finally {
                        if (passed) {
                            withContext(kotlinx.coroutines.NonCancellable) {
                                awaitVerifyCompletionCookieSync()
                                do_.linux.lindo.core.network.NetworkPolicyEngine.clearVerifyAttentionAndSnooze()
                                do_.linux.lindo.core.network.NetworkPolicyEngine.cf429Classifier.reset()
                                do_.linux.lindo.core.network.NetworkPolicyEngine.backgroundChallengeTracker.reset()
                                LinuxDoRepository.clearChallengeCooldown()
                                PlatformSessionRecovery.forumConnection.reset()
                                refreshApiWebViewOriginAfterVerify(forceReload = false)
                            }
                        }
                        coordinator.finishFlight(
                            round = decision.round,
                            passed = passed,
                            finalPresentation = do_.linux.lindo.core.network.VerifyPresentation.MANUAL,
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

    /**
     * 单飞静默 `/challenge` 通行证刷新与前台优雅升舱：
     * - 非交互托管挑战自动放行：等待重定向真正落地源站并提取新 CSRF 后再释放 `tempWv`，全程 0 胶囊、0 弹窗；
     * - 一旦确认需要人工点击（`interactiveBegin` 或 `widget == true` 满 3.5s 未自动通过）：
     *   - 正在打字（`< 2.5s`）：暂缓收键盘，展示右下角小提示框并保活 `tempWv`，停笔 `>= 2.5s` 或点提示框 / 点发送立即交棒弹出；
     *   - 点 `×` 180s 免打扰期：非主动写操作保留右下角「需安全确认」小提示框；主动写操作兜底弹出；
     *   - 其余前台状态：直接主动原位交棒弹出「安全确认」（仅当 `interactiveBegin` 或 `widget == true` 已挂载时才无重载交棒撤遮罩）。
     */
    private suspend fun silentRevalidateChallenge(
        previousClearance: String? = null,
        previousClearanceChallengedByCaller: Boolean = false,
        hadUnchallengedClearanceBeforeVerify: Boolean = false,
        preserveHealthyClearanceOn429: Boolean = false,
        trigger: do_.linux.lindo.core.network.SilentVerifyTrigger = do_.linux.lindo.core.network.SilentVerifyTrigger.FOREGROUND,
        reason: String = "foreground_challenge",
        isForegroundWrite: Boolean = false,
        originalRead: AndroidForumRead? = null
    ): Boolean {
        val isForegroundCaller = trigger == do_.linux.lindo.core.network.SilentVerifyTrigger.FOREGROUND
        if (!isForegroundCaller) return false
        if (PlatformSessionRecovery.forumConnection.stage != ForumConnectionStage.Idle) return false
        if (isFinishing || isDestroyed) return false
        val callerDeadline = kotlin.coroutines.coroutineContext[do_.linux.lindo.core.network.ActiveCallDeadlineContext]?.deadline
        val coordinator = do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator
        // 用户自己打开着验证面板（不属于任何静默轮次）时，不再并发起第二个静默 WebView
        if (NetworkRecoveryPolicy.verifying && !coordinator.isActive()) return false
        // 用户刚主动关闭验证面板的 180s 免打扰窗口内，非写操作立即 0ms 跳过，绝不清除票据或重复请求 `/challenge` 加剧 429 限流
        if (!isForegroundWrite &&
            !silentPanelRequested &&
            !coordinator.isActive() &&
            do_.linux.lindo.core.network.NetworkPolicyEngine.isProactiveVerifySnoozed()
        ) {
            do_.linux.lindo.core.network.NetworkPolicyEngine.updateVerifyAttentionNeeded(true)
            withContext(Dispatchers.Main) {
                do_.linux.lindo.ui.PlatformSessionRecovery.verifyPillVisible = true
            }
            return false
        }
        val initialPres = do_.linux.lindo.core.network.VerifyPresentation.BLOCKING
        callerDeadline?.pause()
        try {
            val activeRound = when (
                val decision = coordinator.joinOrStart(
                    requested = initialPres,
                    nowMs = System.currentTimeMillis()
                )
            ) {
                is do_.linux.lindo.core.network.VerifyJoin.Leader -> decision.round
                is do_.linux.lindo.core.network.VerifyJoin.BlockedByCooldown -> {
                    if (decision.ineffective || previousClearanceChallengedByCaller) {
                        do_.linux.lindo.core.network.NetworkPolicyEngine.updateVerifyAttentionNeeded(true)
                        withContext(Dispatchers.Main) {
                            do_.linux.lindo.ui.PlatformSessionRecovery.verifyPillVisible = true
                        }
                    }
                    return false
                }
                is do_.linux.lindo.core.network.VerifyJoin.RecentPass -> return true
                is do_.linux.lindo.core.network.VerifyJoin.Follower -> {
                    verificationTarget.offer(decision.round, UserApiKeyAuthManager.sessionGeneration, originalRead)
                    silentForegroundJoinedAtMs.compareAndSet(0L, System.currentTimeMillis())
                    if (isForegroundWrite) silentForegroundWriteJoined.set(true)
                    val followerPassed = decision.deferred.await().passed
                    if (followerPassed) {
                        awaitVerifyCompletionCookieSync()
                    }
                    return followerPassed
                }
            }
            val startAt = System.currentTimeMillis()
            val canSaveTempBackupBeforePurge = hadUnchallengedClearanceBeforeVerify ||
                (!previousClearance.isNullOrBlank() &&
                    previousClearance != unconfirmedRestoredTempCf &&
                    !CfClearanceAuthority.isChallenged(previousClearance))
            if (previousClearanceChallengedByCaller) {
                CfClearanceAuthority.noteChallenged(previousClearance)
            }
            verificationTarget.offer(activeRound, UserApiKeyAuthManager.sessionGeneration, originalRead)
            silentForegroundJoinedAtMs.compareAndSet(0L, startAt)
            if (isForegroundWrite) silentForegroundWriteJoined.set(true)

            var succeeded = false
            var abandoned = false
            var finalPres = initialPres
            var foregroundDialogPassed = false
            var silentVerifyEffective = false
            var outcome = "unknown"
            val verifyStartUrl = "https://linux.do/challenge"
            val verifyTargetFamily = "/challenge"
            var pillShown = false
            var keepAttentionPillOnExit = false
            var tempWv: WebView? = null
            var effectiveTrigger = trigger
            val originLanded = java.util.concurrent.atomic.AtomicBoolean(false)
            val originLandedAtMs = java.util.concurrent.atomic.AtomicLong(0L)
            val mainFrameFailed = java.util.concurrent.atomic.AtomicBoolean(false)
            val jsConsoleInteractiveBegin = java.util.concurrent.atomic.AtomicBoolean(false)
            val jsConsoleWidgetDom = java.util.concurrent.atomic.AtomicBoolean(false)
            val silentChallengeSeen = java.util.concurrent.atomic.AtomicBoolean(false)
            val silentPostChallengeNavCount = java.util.concurrent.atomic.AtomicInteger(0)
            val silentDocumentReady = java.util.concurrent.atomic.AtomicBoolean(false)
            val probeWakeSignal = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
            var interactiveWidgetReady = false
            var widgetFirstSeenAtMs = 0L
            var freshCfDetectedAtMs = 0L
            var silentActiveCandidateKey: String? = null
            var silentCandidateNavBaseline = 0
            var silentCandidateTransientRetries = 0
            var silentNextProbeAllowedAtMs = 0L
            var typingHoldStartedAtMs = 0L
            var backupClearanceValue: String? = previousClearance?.trim()?.takeIf { it.isNotEmpty() }
            var backupWasChallenged: Boolean = previousClearanceChallengedByCaller ||
                (!backupClearanceValue.isNullOrBlank() && CfClearanceAuthority.isChallenged(backupClearanceValue))
            var backupRawCfSpecs: List<String> = emptyList()
            var keptHealthyClearanceOnOpen = false
            var silentFallbackMainSiteTried = false
            val initialSilentClearances = java.util.Collections.synchronizedSet(LinkedHashSet<String>()).apply {
                previousClearance?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                CookieSentinel.resolveWinningCookies(targetHost = "linux.do")["cf_clearance"]?.value
                    ?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                CfClearanceAuthority.incumbent?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                CfClearanceAuthority.challenged?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            }
            val silentProbedFailedCfs = HashSet<String>()
            val silentNoRepollKeys = HashSet<String>()
            try {
                val compactFrameJs = buildVerificationCompactFrameJs(isDark = AppAppearance.dark)
                runOnCookieIo {
                    val cm = MainActivity.currentWebViewCookieManager()
                    val preRaw = runCatching { cm.getCookie("https://linux.do").orEmpty() }.getOrDefault("")
                    val observed = getAllCookieValues(preRaw, "cf_clearance")
                    observed.forEach { initialSilentClearances.add(it) }
                    if (backupClearanceValue == null) {
                        backupClearanceValue = observed.lastOrNull()
                            ?: CookieSentinel.resolveWinningCookies(targetHost = "linux.do")["cf_clearance"]?.value
                    }
                    if (!backupClearanceValue.isNullOrBlank() && CfClearanceAuthority.isChallenged(backupClearanceValue)) {
                        backupWasChallenged = true
                    }
                    backupRawCfSpecs = snapshotRawCfCookieSpecs(cm)
                    if (preserveHealthyClearanceOn429 &&
                        !backupWasChallenged &&
                        !backupClearanceValue.isNullOrBlank() &&
                        !CfClearanceAuthority.isChallenged(backupClearanceValue)
                    ) {
                        // 共享 VPN 下 HTTP 429 属于速率限流而非 403 票据证伪：保留健康 cf_clearance 加载 /challenge，
                        // 若真弹盾则过盾自然覆盖新票，若已恢复 404 + /session/csrf.json 200 则无损保票，若被强杀也绝不丢票！
                        keptHealthyClearanceOnOpen = true
                    } else {
                        // 403/503 硬挑战打开 `/challenge` 前先落盘临时兜底备份再清除失效 cf_clearance，杜绝残留死票直接命中 404 造成假通过。
                        purgeCfCookiesInWebKit(
                            cm,
                            saveTempBackup = canSaveTempBackupBeforePurge || !backupWasChallenged
                        )
                    }
                    ensureAuthCookiesInWebKit(cm)
                }
                val created = withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext false
                    val host = ensureSilentVerifyHost() ?: return@withContext false
                    val cm = currentWebViewCookieManager()
                    val dm = resources.displayMetrics
                    val viewportW = minOf(
                        (dm.widthPixels - (32f * dm.density).toInt()).coerceAtLeast(300),
                        (460f * dm.density).toInt()
                    ).coerceAtLeast(300)
                    val viewportH = minOf(
                        (dm.heightPixels * 0.62f).toInt().coerceAtLeast(360),
                        (420f * dm.density).toInt()
                    ).coerceAtLeast(360)
                    val wv = WebView(this@MainActivity).apply {
                        bindWebViewToActiveProfile(this)
                        isFocusable = false
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            databaseEnabled = true
                            useWideViewPort = false
                            loadWithOverviewMode = false
                            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        }
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(this, true)
                        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
                            runCatching {
                                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                                    this,
                                    compactFrameJs,
                                    setOf("https://linux.do")
                                )
                            }
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage?): Boolean {
                                val msg = consoleMessage?.message().orEmpty()
                                if (msg == "__lindo_cf_interactive_begin__") {
                                    jsConsoleInteractiveBegin.set(true)
                                    jsConsoleWidgetDom.set(true)
                                    silentChallengeSeen.set(true)
                                    probeWakeSignal.trySend(Unit)
                                    return true
                                }
                                if (msg == "__lindo_cf_widget_dom__") {
                                    jsConsoleWidgetDom.set(true)
                                    silentChallengeSeen.set(true)
                                    return true
                                }
                                return super.onConsoleMessage(consoleMessage)
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): android.webkit.WebResourceResponse? {
                                if (request != null) {
                                    MainActivity.webViewTestInterceptor?.intercept(MainActivity.WebViewHostRole.SILENT_VERIFY, request)?.let { return it }
                                }
                                return super.shouldInterceptRequest(view, request)
                            }
                            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                mainFrameFailed.set(true)
                                probeWakeSignal.trySend(Unit)
                                if (tempWv === view) tempWv = null
                                releaseNativeWebView(view, rendererGone = true)
                                return true
                            }
                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                silentDocumentReady.set(false)
                                if (silentChallengeSeen.get()) {
                                    silentPostChallengeNavCount.incrementAndGet()
                                    probeWakeSignal.trySend(Unit)
                                }
                            }
                            override fun onPageCommitVisible(view: WebView?, url: String?) {
                                super.onPageCommitVisible(view, url)
                                silentDocumentReady.set(true)
                                view?.evaluateJavascript(compactFrameJs, null)
                                probeWakeSignal.trySend(Unit)
                            }
                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                silentDocumentReady.set(true)
                                view?.evaluateJavascript(compactFrameJs, null)
                                probeWakeSignal.trySend(Unit)
                            }
                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: android.webkit.WebResourceError?
                            ) {
                                super.onReceivedError(view, request, error)
                                if (request?.isForMainFrame == true) {
                                    mainFrameFailed.set(true)
                                    probeWakeSignal.trySend(Unit)
                                }
                            }
                            override fun onReceivedHttpError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                errorResponse: android.webkit.WebResourceResponse?
                            ) {
                                super.onReceivedHttpError(view, request, errorResponse)
                                if (request?.isForMainFrame == true) {
                                    val status = errorResponse?.statusCode ?: 0
                                    if (status in setOf(502, 504)) {
                                        mainFrameFailed.set(true)
                                        probeWakeSignal.trySend(Unit)
                                    } else if (request.url?.host.equals("linux.do", ignoreCase = true) &&
                                        status == 404 &&
                                        errorResponse?.responseHeaders?.entries?.none {
                                            it.key.equals("cf-mitigated", ignoreCase = true) &&
                                                it.value.contains("challenge", ignoreCase = true)
                                        } != false
                                    ) {
                                        // `/challenge` 在源站返回非挑战 404 即代表入口当前已无盾
                                        originLandedAtMs.compareAndSet(0L, System.currentTimeMillis())
                                        originLanded.set(true)
                                        probeWakeSignal.trySend(Unit)
                                    }
                                }
                            }
                            override fun onReceivedSslError(
                                view: WebView?,
                                handler: android.webkit.SslErrorHandler?,
                                error: android.net.http.SslError?
                            ) {
                                val host = error?.url?.let { runCatching { Uri.parse(it).host }.getOrNull() }
                                if (do_.linux.lindo.ech.EchGatewayManager.verifyWebViewSslError(error, host)) {
                                    handler?.proceed()
                                } else {
                                    handler?.cancel()
                                }
                            }
                        }
                    }
                    tempWv = wv
                    host.removeAllViews()
                    host.addView(wv, android.widget.FrameLayout.LayoutParams(viewportW, viewportH))
                    wv.onResume()
                    wv.resumeTimers()
                    wv.loadUrl(verifyStartUrl)
                    true
                }
                if (!created) {
                    outcome = "abandoned:host_unavailable"
                    abandoned = true
                    return false
                }

                suspend fun evalJs(wv: WebView, script: String): String? = withTimeoutOrNull(1_500L) {
                    suspendCancellableCoroutine<String?> { cont ->
                        wv.evaluateJavascript(script) { raw -> if (cont.isActive) cont.resume(raw) }
                    }
                }

                var cfErrorRecoveries = 0
                while (true) {
                    withTimeoutOrNull(200L) { probeWakeSignal.receive() }
                    val now = System.currentTimeMillis()
                    val fgJoinedAt = silentForegroundJoinedAtMs.get()
                    effectiveTrigger = if (isForegroundCaller || fgJoinedAt > 0L) {
                        do_.linux.lindo.core.network.SilentVerifyTrigger.FOREGROUND
                    } else {
                        do_.linux.lindo.core.network.SilentVerifyTrigger.PREWARM
                    }
                    val elapsed = if (effectiveTrigger == do_.linux.lindo.core.network.SilentVerifyTrigger.FOREGROUND && fgJoinedAt > 0L) {
                        now - fgJoinedAt
                    } else {
                        now - startAt
                    }
                    val effectiveIsForegroundWrite = isForegroundWrite || silentForegroundWriteJoined.get()
                    val signal = withContext(Dispatchers.Main) {
                        val wv = tempWv ?: return@withContext do_.linux.lindo.core.network.SilentProbeSignal.GONE
                        if (mainFrameFailed.get()) return@withContext do_.linux.lindo.core.network.SilentProbeSignal.GONE
                        val latestCookies = runCatching { currentWebViewCookieManager().getCookie("https://linux.do").orEmpty() }.getOrDefault("")
                        val allObservedCfs = getAllCookieValues(latestCookies, "cf_clearance")
                        val freshCf = allObservedCfs.lastOrNull()
                        val rotatedCandidate = CfClearanceAuthority.selectRotatedVerifyCandidate(
                            observedClearances = allObservedCfs,
                            initialClearances = initialSilentClearances.toSet(),
                            probedFailedClearances = silentProbedFailedCfs
                        )
                        val cfRotatedNow = rotatedCandidate != null
                        if (rotatedCandidate != silentActiveCandidateKey) {
                            silentActiveCandidateKey = rotatedCandidate
                            freshCfDetectedAtMs = if (rotatedCandidate != null) now else 0L
                            silentCandidateTransientRetries = 0
                            silentNextProbeAllowedAtMs = 0L
                        }

                        val parsed = decodeJsStringResult(evalJs(wv, do_.linux.lindo.core.network.webVerificationProbeScript()))
                            ?.let { runCatching { JSONObject(it) }.getOrNull() }

                        if (parsed?.optBoolean("challenge") == true ||
                            parsed?.optBoolean("widget") == true ||
                            parsed?.optBoolean("stageDom") == true
                        ) {
                            silentChallengeSeen.set(true)
                        }

                        if (parsed?.optBoolean("cfErrorPage") == true) {
                            if (cfErrorRecoveries < 2) {
                                cfErrorRecoveries += 1
                                widgetFirstSeenAtMs = 0L
                                interactiveWidgetReady = false
                                freshCfDetectedAtMs = 0L
                                silentActiveCandidateKey = null
                                silentCandidateNavBaseline = 0
                                silentCandidateTransientRetries = 0
                                silentNextProbeAllowedAtMs = 0L
                                jsConsoleInteractiveBegin.set(false)
                                jsConsoleWidgetDom.set(false)
                                silentChallengeSeen.set(false)
                                silentPostChallengeNavCount.set(0)
                                silentDocumentReady.set(false)
                                originLanded.set(false)
                                originLandedAtMs.set(0L)
                                do_.linux.lindo.ech.EchGatewayManager.rotateStickyIpAsync()
                                purgeCfCookiesInWebKit(currentWebViewCookieManager(), saveTempBackup = false)
                                if (tempWv === wv && !mainFrameFailed.get()) {
                                    wv.loadUrl(verifyStartUrl)
                                }
                                return@withContext do_.linux.lindo.core.network.SilentProbeSignal.PENDING
                            }
                            return@withContext do_.linux.lindo.core.network.SilentProbeSignal.GONE
                        }

                        if (parsed?.optBoolean("origin404") == true) {
                            originLanded.set(true)
                            originLandedAtMs.compareAndSet(0L, now)
                        }

                        if (originLanded.get()) {
                            if (!silentDocumentReady.get()) {
                                val landedAt = originLandedAtMs.get()
                                if (landedAt <= 0L || (now - landedAt) < 4_500L) {
                                    return@withContext do_.linux.lindo.core.network.SilentProbeSignal.PENDING
                                }
                            }
                            val csrfFromProbe = parsed?.optString("csrf").orEmpty().ifBlank {
                                decodeJsStringResult(
                                    evalJs(
                                        wv,
                                        "(function(){var m=document.querySelector('meta[name=\"csrf-token\"]');return (m&&m.content)?m.content:'';})();"
                                    )
                                ).orEmpty().trim()
                            }
                            if (cfRotatedNow) {
                                if (csrfFromProbe.isNotBlank()) {
                                    LinuxDoRepository.updateCsrfToken(csrfFromProbe)
                                }
                                return@withContext do_.linux.lindo.core.network.SilentProbeSignal.PASSED
                            }
                            val onChallengePath = wv.url.orEmpty().contains("/challenge", ignoreCase = true)
                            if (!onChallengePath && csrfFromProbe.isNotBlank()) {
                                LinuxDoRepository.updateCsrfToken(csrfFromProbe)
                                return@withContext do_.linux.lindo.core.network.SilentProbeSignal.PASSED
                            }
                            // 当 `/challenge` 返回 404 且无新 cf_clearance（或保留旧未拉黑票据但需确认源站放行）时，
                            // 必须通过同源 `/session/csrf.json` XHR 验证源站确实放行，严禁零票盲目判 PASSED！
                            val csrfXhrObj = decodeJsStringResult(evalJs(wv, do_.linux.lindo.core.network.forceRefreshCsrfProbeScript()))
                                ?.let { runCatching { JSONObject(it) }.getOrNull() }
                            val landedAt = originLandedAtMs.get()
                            if (csrfXhrObj == null || csrfXhrObj.optBoolean("pending", false)) {
                                if (landedAt > 0L && (now - landedAt) < 4_500L) {
                                    return@withContext do_.linux.lindo.core.network.SilentProbeSignal.PENDING
                                }
                                return@withContext do_.linux.lindo.core.network.SilentProbeSignal.GONE
                            }
                            val csrfProbeStatus = csrfXhrObj.optInt("status", 0)
                            if (csrfXhrObj.optBoolean("ok", false) && !csrfXhrObj.optBoolean("challenged", false)) {
                                csrfXhrObj.optString("csrf").takeIf { it.isNotBlank() }?.let { LinuxDoRepository.updateCsrfToken(it) }
                                return@withContext do_.linux.lindo.core.network.SilentProbeSignal.PASSED
                            }
                            // 若因 429 保票打开 /challenge 直达源站 404，且 /session/csrf.json 仍返回 429（速率限流而非 403 拒票），
                            // 绝不删毁健康 cf_clearance，直接保票收尾交由外层退避冷却处理！
                            if (keptHealthyClearanceOnOpen && csrfProbeStatus == 429) {
                                return@withContext do_.linux.lindo.core.network.SilentProbeSignal.PASSED
                            }
                            if (keptHealthyClearanceOnOpen && (csrfProbeStatus == 403 || csrfProbeStatus == 503)) {
                                keptHealthyClearanceOnOpen = false
                                backupWasChallenged = true
                                CfClearanceAuthority.noteChallenged(backupClearanceValue)
                                purgeCfCookiesInWebKit(currentWebViewCookieManager(), saveTempBackup = false)
                            }
                            if (!silentFallbackMainSiteTried) {
                                silentFallbackMainSiteTried = true
                                originLanded.set(false)
                                originLandedAtMs.set(0L)
                                silentDocumentReady.set(false)
                                if (tempWv === wv && !mainFrameFailed.get()) {
                                    wv.loadUrl("https://linux.do/")
                                }
                                return@withContext do_.linux.lindo.core.network.SilentProbeSignal.PENDING
                            }
                            return@withContext do_.linux.lindo.core.network.SilentProbeSignal.GONE
                        }

                        if (parsed?.optBoolean("ok") == true) {
                            parsed.optString("csrf").takeIf { it.isNotBlank() }?.let { LinuxDoRepository.updateCsrfToken(it) }
                            return@withContext do_.linux.lindo.core.network.SilentProbeSignal.PASSED
                        }

                        // 若 Turnstile 已签发新 cf_clearance 且当前候选已完成挑战重定向（或持续停留挑战页 >= 2.2s），
                        // 在文档已就绪时通过同源 /session/csrf.json XHR 验证票据有效性，严禁把 429/5xx 当作 403 死票拉黑！
                        val effectiveSilentCandidateNavs = (silentPostChallengeNavCount.get() - silentCandidateNavBaseline).coerceAtLeast(0)
                        val silentStageKey = if (rotatedCandidate != null) "$rotatedCandidate#$effectiveSilentCandidateNavs" else ""
                        if (rotatedCandidate != null &&
                            silentDocumentReady.get() &&
                            now >= silentNextProbeAllowedAtMs &&
                            silentStageKey !in silentNoRepollKeys &&
                            (effectiveSilentCandidateNavs >= 1 || (freshCfDetectedAtMs > 0L && (now - freshCfDetectedAtMs) >= 2_200L))
                        ) {
                            val xhrRaw = decodeJsStringResult(
                                evalJs(wv, do_.linux.lindo.core.network.rotatedClearanceXhrProbeScript(rotatedCandidate, silentCandidateTransientRetries))
                            )?.let { runCatching { JSONObject(it) }.getOrNull() }
                            if (xhrRaw != null && !xhrRaw.optBoolean("pending", false)) {
                                val xhrStatus = xhrRaw.optInt("status", 0)
                                val xhrChallenged = xhrRaw.optBoolean("challenged", false)
                                val xhrOutcome = do_.linux.lindo.core.network.ManualForceRefreshPolicy.evaluateRotatedXhrProbe(
                                    status = xhrStatus,
                                    challenged = xhrChallenged,
                                    candidateRotated = true,
                                    candidatePostChallengeNavs = effectiveSilentCandidateNavs,
                                    transientRetryCount = silentCandidateTransientRetries,
                                    maxTransientRetries = 1
                                )
                                if (xhrStatus !in 200..299 || xhrChallenged) {
                                    LinDoDiagnosticLogger.warn(
                                        DiagnosticCategory.AUTH,
                                        "SilentVerify",
                                        "Rotated cf_clearance XHR probe non-2xx (status=$xhrStatus, challenged=$xhrChallenged, candidateRotated=true, navs=$effectiveSilentCandidateNavs, attempt=$silentCandidateTransientRetries, outcome=$xhrOutcome)"
                                    )
                                }
                                when (xhrOutcome) {
                                    do_.linux.lindo.core.network.RotatedXhrProbeOutcome.CONFIRMED_PASS,
                                    do_.linux.lindo.core.network.RotatedXhrProbeOutcome.ADOPT_ROTATED_UNDER_RATE_LIMIT -> {
                                        xhrRaw.optString("csrf").takeIf { it.isNotBlank() }?.let { LinuxDoRepository.updateCsrfToken(it) }
                                        return@withContext do_.linux.lindo.core.network.SilentProbeSignal.PASSED
                                    }
                                    do_.linux.lindo.core.network.RotatedXhrProbeOutcome.REJECT_MARK_CHALLENGED -> {
                                        silentProbedFailedCfs.add(rotatedCandidate)
                                        CfClearanceAuthority.noteChallenged(rotatedCandidate)
                                        silentActiveCandidateKey = null
                                        freshCfDetectedAtMs = 0L
                                        silentCandidateTransientRetries = 0
                                        silentNextProbeAllowedAtMs = 0L
                                        silentCandidateNavBaseline = silentPostChallengeNavCount.get()
                                    }
                                    do_.linux.lindo.core.network.RotatedXhrProbeOutcome.REJECT_DO_NOT_REPOLL -> {
                                        silentNoRepollKeys.add(silentStageKey)
                                    }
                                    do_.linux.lindo.core.network.RotatedXhrProbeOutcome.TRANSIENT_ABORT_RETRYABLE -> {
                                        if (xhrStatus == 429 || xhrStatus in 500..599) {
                                            silentCandidateTransientRetries += 1
                                            silentNextProbeAllowedAtMs = now + 1_500L
                                        }
                                    }
                                }
                            }
                        }

                        val jsInteractive = jsConsoleInteractiveBegin.get() ||
                            parsed?.optBoolean("interactive") == true ||
                            decodeJsStringResult(evalJs(wv, "window.__lindoTurnstileInteractiveBegin === true ? '1' : '0'")) == "1"
                        val hasWidget = jsConsoleWidgetDom.get() ||
                            parsed?.optBoolean("widget") == true ||
                            parsed?.optBoolean("stageDom") == true
                        if (hasWidget) {
                            interactiveWidgetReady = true
                            if (widgetFirstSeenAtMs == 0L) widgetFirstSeenAtMs = now
                        } else {
                            widgetFirstSeenAtMs = 0L
                        }
                        if (jsInteractive) interactiveWidgetReady = true
                        val mountedMs = if (widgetFirstSeenAtMs > 0L) now - widgetFirstSeenAtMs else 0L
                        if (do_.linux.lindo.core.network.SilentVerifyPolicy.isInteractiveConfirmed(jsInteractive, mountedMs)) {
                            return@withContext do_.linux.lindo.core.network.SilentProbeSignal.INTERACTIVE_REQUIRED
                        }
                        do_.linux.lindo.core.network.SilentProbeSignal.PENDING
                    }
                    if (!pillShown && do_.linux.lindo.core.network.SilentVerifyPolicy.shouldShowPill(effectiveTrigger, elapsed)) {
                        pillShown = true
                        withContext(Dispatchers.Main) { do_.linux.lindo.ui.PlatformSessionRecovery.verifyPillVisible = true }
                    }
                    val snoozedNow = do_.linux.lindo.core.network.NetworkPolicyEngine.isProactiveVerifySnoozed(nowMs = now)
                    val typingNow = checkIsUserActivelyTypingNow(nowMs = now)
                    val step = do_.linux.lindo.core.network.SilentVerifyPolicy.decide(
                        trigger = effectiveTrigger,
                        signal = signal,
                        elapsedMs = elapsed,
                        appForeground = UserPresenceService.isForeground,
                        userRequestedPanel = silentPanelRequested,
                        isForegroundWrite = effectiveIsForegroundWrite,
                        isUserDismissSnoozed = snoozedNow,
                        isUserActivelyTyping = typingNow
                    )
                    when (step) {
                        do_.linux.lindo.core.network.SilentVerifyStep.Continue -> continue
                        do_.linux.lindo.core.network.SilentVerifyStep.HoldForTyping -> {
                            if (typingHoldStartedAtMs == 0L) typingHoldStartedAtMs = now
                            keepAttentionPillOnExit = true
                            pillShown = true
                            do_.linux.lindo.core.network.NetworkPolicyEngine.updateVerifyAttentionNeeded(true)
                            withContext(Dispatchers.Main) {
                                do_.linux.lindo.ui.PlatformSessionRecovery.verifyPillVisible = true
                            }
                            if ((now - typingHoldStartedAtMs) >= 90_000L) {
                                outcome = "abandoned:typing_hold_cap"
                                abandoned = true
                                break
                            }
                            continue
                        }
                        do_.linux.lindo.core.network.SilentVerifyStep.Pass -> {
                            keepAttentionPillOnExit = false
                            outcome = "passed"
                            break
                        }
                        is do_.linux.lindo.core.network.SilentVerifyStep.Escalate -> {
                            keepAttentionPillOnExit = false
                            // 仅当 interactiveBegin 已触发或探针确认 widget == true 时才无重载交棒 tempWv 并撤遮罩，彻底根治 00:00 空白窗！
                            withContext(Dispatchers.Main) {
                                tempWv?.let { wv ->
                                    tempWv = null
                                    val canHandoff = interactiveWidgetReady &&
                                        !mainFrameFailed.get() &&
                                        wv.url?.startsWith("https://linux.do") == true
                                    if (canHandoff) {
                                        stashHandoffVerifyWebView(
                                            wv = wv,
                                            preVerifyClearances = initialSilentClearances.toSet(),
                                            backupClearance = backupClearanceValue,
                                            backupWasChallenged = backupWasChallenged,
                                            backupRawCfSpecs = backupRawCfSpecs
                                        )
                                    } else {
                                        runCatching { releaseNativeWebView(wv) }
                                    }
                                }
                                do_.linux.lindo.ui.PlatformSessionRecovery.verifyPillVisible = false
                                pillShown = false
                            }
                            finalPres = do_.linux.lindo.core.network.VerifyPresentation.BLOCKING
                            val result = awaitEmbeddedVerificationModal()
                            foregroundDialogPassed = result == VerificationDialogResult.Passed
                            abandoned = result == VerificationDialogResult.Expired || result == VerificationDialogResult.Dismissed ||
                                PlatformSessionRecovery.forumConnection.stage != ForumConnectionStage.Idle
                            outcome = when (result) {
                                VerificationDialogResult.Passed -> "passed_after_escalate:${step.reason}"
                                VerificationDialogResult.Expired -> "abandoned:dialog_expired"
                                VerificationDialogResult.Dismissed -> "abandoned:user_dismissed"
                                VerificationDialogResult.Unavailable -> "failed:dialog_unavailable"
                            }
                            break
                        }
                        is do_.linux.lindo.core.network.SilentVerifyStep.Abandon -> {
                            if (step.reason == "snoozed_by_user_dismiss" || step.reason == "background_requires_user") {
                                keepAttentionPillOnExit = true
                                do_.linux.lindo.core.network.NetworkPolicyEngine.updateVerifyAttentionNeeded(true)
                                withContext(Dispatchers.Main) {
                                    do_.linux.lindo.ui.PlatformSessionRecovery.verifyPillVisible = true
                                }
                            } else if (step.reason == "app_backgrounded" &&
                                signal == do_.linux.lindo.core.network.SilentProbeSignal.INTERACTIVE_REQUIRED
                            ) {
                                do_.linux.lindo.core.network.NetworkPolicyEngine.pendingInteractiveVerifyFromBackground = true
                            }
                            outcome = "abandoned:${step.reason}"
                            abandoned = true
                            break
                        }
                        is do_.linux.lindo.core.network.SilentVerifyStep.Fail -> {
                            outcome = "failed:${step.reason}"
                            break
                        }
                    }
                }

                if (foregroundDialogPassed) {
                    awaitVerifyCompletionCookieSync()
                    succeeded = true
                } else if (outcome == "passed") {
                    var latest = runOnCookieIo {
                        val cm = MainActivity.currentWebViewCookieManager()
                        runCatching { cm.flush() }
                        cm.getCookie("https://linux.do").orEmpty()
                    }
                    var allFinalCfs = getAllCookieValues(latest, "cf_clearance")
                    val freshCf = allFinalCfs.firstOrNull { it !in initialSilentClearances }
                    val hasNewClearance = !freshCf.isNullOrBlank()
                    var restoredUnchallengedBackup = false
                    // 仅当进入验证前备份的 cf_clearance 未被真实 403 挑战证伪、且 `/challenge` 在源站直接返回 404 时才原样恢复（保留 Partitioned 属性）；
                    // 若旧票据已被服务端 403 拒绝（backupWasChallenged == true），严禁将其塞回 WebKit 引发写请求死循环！
                    if (!hasNewClearance &&
                        allFinalCfs.isEmpty() &&
                        !backupClearanceValue.isNullOrBlank() &&
                        !backupWasChallenged &&
                        !CfClearanceAuthority.isChallenged(backupClearanceValue)
                    ) {
                        restoreBackupCfClearanceInWebKit(
                            cookieManager = MainActivity.currentWebViewCookieManager(),
                            backupCf = backupClearanceValue,
                            backupWasChallenged = false,
                            rawCookieSpecs = backupRawCfSpecs
                        )
                        restoredUnchallengedBackup = true
                        latest = runOnCookieIo {
                            MainActivity.currentWebViewCookieManager().getCookie("https://linux.do").orEmpty()
                        }
                        allFinalCfs = getAllCookieValues(latest, "cf_clearance")
                    }
                    val preservedUnchallengedIncumbent = !hasNewClearance &&
                        !backupWasChallenged &&
                        allFinalCfs.any { !CfClearanceAuthority.isChallenged(it) }
                    val cleanLatest = if (hasNewClearance) {
                        do_.linux.lindo.core.network.ManualForceRefreshPolicy.stripRejectedStaleClearance(
                            rawCookies = latest,
                            purgedStaleClearances = initialSilentClearances.toSet()
                        )
                    } else {
                        latest
                    }
                    if (cleanLatest.isNotBlank()) {
                        CookieSentinel.syncFromAuthoritativeBrowserCookieString(
                            cleanLatest,
                            verified = hasNewClearance || restoredUnchallengedBackup || preservedUnchallengedIncumbent
                        )
                    }
                    if (hasNewClearance && !freshCf.isNullOrBlank()) {
                        CfClearanceAuthority.noteVerifyRotated(freshCf)
                        clearTempPreVerifyCfBackup()
                    } else if (preservedUnchallengedIncumbent && !backupClearanceValue.isNullOrBlank()) {
                        CfClearanceAuthority.confirmHealthy(backupClearanceValue)
                    }
                    succeeded = true
                    silentVerifyEffective = hasNewClearance || restoredUnchallengedBackup || preservedUnchallengedIncumbent
                    outcome = if (hasNewClearance) "passed:rotated" else "passed:clean_origin_verified"
                }
                if (succeeded) {
                    keepAttentionPillOnExit = false
                    apiWebViewBootstrapChallenged = false
                    do_.linux.lindo.core.network.NetworkPolicyEngine.clearCsrfCooldown()
                    do_.linux.lindo.core.network.NetworkPolicyEngine.clearVerifyAttentionAndSnooze()
                    do_.linux.lindo.core.network.NetworkPolicyEngine.cf429Classifier.reset()
                    do_.linux.lindo.core.network.NetworkPolicyEngine.backgroundChallengeTracker.reset()
                    LinuxDoRepository.clearChallengeCooldown()
                    PlatformSessionRecovery.forumConnection.reset()
                    refreshApiWebViewOriginAfterVerify(forceReload = false)
                    if (UserApiKeyAuthManager.isAuthorized()) {
                        val mustAwaitBootstrapBeforeReplay = isForegroundWrite || silentForegroundWriteJoined.get()
                        if (mustAwaitBootstrapBeforeReplay) {
                            ensureDiscourseSessionBootstrap(reason = "cf_recover_write", force = true, maxWaitMs = 9_000L)
                        }
                    }
                    withContext(Dispatchers.Main) {
                        do_.linux.lindo.ui.PlatformSessionRecovery.verifyPillVisible = false
                    }
                } else if (backupClearanceValue != null && !backupWasChallenged) {
                    // 仅当验证前票据未被真实 403 挑战证伪时才原样恢复回 WebKit
                    restoreBackupCfClearanceInWebKit(
                        cookieManager = MainActivity.currentWebViewCookieManager(),
                        backupCf = backupClearanceValue,
                        backupWasChallenged = false,
                        rawCookieSpecs = backupRawCfSpecs
                    )
                }
            } catch (cancelled: CancellationException) {
                outcome = "abandoned:cancelled"
                abandoned = true
                if (backupClearanceValue != null && !backupWasChallenged) {
                    runCatching {
                        withContext(kotlinx.coroutines.NonCancellable) {
                            restoreBackupCfClearanceInWebKit(
                                cookieManager = MainActivity.currentWebViewCookieManager(),
                                backupCf = backupClearanceValue,
                                backupWasChallenged = false,
                                rawCookieSpecs = backupRawCfSpecs
                            )
                        }
                    }
                }
                throw cancelled
            } catch (err: Throwable) {
                outcome = "failed:${err::class.java.simpleName}"
                succeeded = false
                if (backupClearanceValue != null && !backupWasChallenged) {
                    runCatching {
                        restoreBackupCfClearanceInWebKit(
                            cookieManager = MainActivity.currentWebViewCookieManager(),
                            backupCf = backupClearanceValue,
                            backupWasChallenged = false,
                            rawCookieSpecs = backupRawCfSpecs
                        )
                    }
                }
            } finally {
                val preservePill = keepAttentionPillOnExit || do_.linux.lindo.core.network.NetworkPolicyEngine.verifyAttentionNeeded
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    tempWv?.let { wv ->
                        tempWv = null
                        runCatching { releaseNativeWebView(wv) }
                    }
                    if (pillShown && !preservePill) {
                        do_.linux.lindo.ui.PlatformSessionRecovery.verifyPillVisible = false
                    }
                }
                verificationTarget.release(activeRound)
                coordinator.finishFlight(
                    round = activeRound,
                    passed = succeeded,
                    finalPresentation = finalPres,
                    abandoned = abandoned && !succeeded
                )
                silentForegroundJoinedAtMs.set(0L)
                silentForegroundWriteJoined.set(false)
                silentPanelRequested = false
                val elapsedMs = System.currentTimeMillis() - startAt
                val hasLiveCfNow = !CookieSentinel.resolveWinningCookies(targetHost = "linux.do")["cf_clearance"]?.value.isNullOrBlank()
                val summary = "round=$activeRound trigger=${effectiveTrigger.name.lowercase()} reason=$reason outcome=$outcome effective=${silentVerifyEffective || foregroundDialogPassed} target=$verifyTargetFamily elapsed=${elapsedMs}ms hasCf=$hasLiveCfNow profile=$activeWebViewProfileName net=${activeTransportSignature.ifBlank { "none" }}"
                if (succeeded || outcome.startsWith("skipped:")) {
                    LinDoDiagnosticLogger.info(DiagnosticCategory.AUTH, "SilentVerify", "Cloudflare verification completed ($summary)")
                } else {
                    LinDoDiagnosticLogger.warn(DiagnosticCategory.AUTH, "SilentVerify", "Silent verification not completed ($summary)")
                }
            }
            if (succeeded) {
                if (!foregroundDialogPassed) withContext(Dispatchers.Main) {
                    do_.linux.lindo.ui.PlatformSessionRecovery.onSilentVerifyPassed?.invoke()
                }
                LinuxDoRepository.drainPendingNotificationReadsAsync()
            }
            return succeeded
        } finally {
            callerDeadline?.resume()
        }
    }

    private suspend fun executeHttpViaWebViewBridge(
        url: String,
        method: String,
        formParams: Map<String, String>?,
        headers: Map<String, String>,
        allowSilentChallengeRetry: Boolean = true,
        allowOriginLostRetry: Boolean = true,
        allowRebuildRetry: Boolean = true,
        allow429BurstRetry: Boolean = true
    ): Pair<Int, String>? {
        val isRead = method.equals("GET", true) || method.equals("HEAD", true)
        val isBackground = headers.entries.any {
            it.key.equals("Discourse-Background", ignoreCase = true) && it.value.equals("true", ignoreCase = true)
        }
        val coordinator = do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator
        val callerDeadline = kotlin.coroutines.coroutineContext[do_.linux.lindo.core.network.ActiveCallDeadlineContext]?.deadline
        // 验证进行中时静默后台请求直接放弃，前台请求排队等待当前验证完成
        if (NetworkRecoveryPolicy.verifying || coordinator.isActive()) {
            if (isBackground) {
                return 0 to "[BRIDGE_DIAG:silent_blocked_during_verify]"
            }
            if (allowSilentChallengeRetry && coordinator.isActive()) {
                callerDeadline?.pause()
                try {
                    coordinator.awaitActiveFlightIfAny(upgradeTo = do_.linux.lindo.core.network.VerifyPresentation.BLOCKING)
                    awaitVerifyCompletionCookieSync()
                } finally {
                    callerDeadline?.resume()
                }
            }
        }
        val isPauseFlushAllowed = url.contains("/topics/timings", ignoreCase = true) && pauseWebViewJob?.isActive == true
        // App 已切入后台/Doze 休眠态时，跳过所有非切后台瞬时 flush 的后台请求，杜绝 WebView 冻结导致假超时或唤醒风暴
        if (!UserPresenceService.isForeground && isBackground && !isPauseFlushAllowed) {
            return 0 to "[BRIDGE_DIAG:app_paused] skippedInBg=true bg=true fg=false gen=$apiWebViewGeneration net=${activeTransportSignature.ifBlank { "none" }}"
        }
        if (pendingTransportRecycleOnNextUse && !isFinishing && !isDestroyed) {
            val recycleGen = apiWebViewGeneration
            do_.linux.lindo.ech.EchGatewayManager.awaitReconcileAndProxyReady()
            rebuildApiWebView(reason = "pending_network_recycle", force = true, expectedGeneration = recycleGen)
        }
        if (apiWebView == null && !isFinishing && !isDestroyed) {
            withContext(Dispatchers.Main) {
                if (apiWebView == null && !isFinishing && !isDestroyed) {
                    initPersistentApiWebView()
                }
            }
        }
        if (apiWebView == null) {
            return 0 to "[BRIDGE_DIAG:webview_null_pre] fg=${UserPresenceService.isForeground} gen=$apiWebViewGeneration net=${activeTransportSignature.ifBlank { "none" }}"
        }
        val preWaitGen = apiWebViewGeneration
        val preReadyStartMs = System.currentTimeMillis()
        val isReady = withTimeoutOrNull(8_000L) { apiWebViewReady.await() }
        if (isReady != true || !apiWebViewOriginHealthy) {
            val preReadyWaitMs = System.currentTimeMillis() - preReadyStartMs
            if (!UserPresenceService.isForeground) {
                return 0 to "[BRIDGE_DIAG:app_paused] readyWait=${preReadyWaitMs}ms bg=$isBackground fg=false gen=$preWaitGen net=${activeTransportSignature.ifBlank { "none" }}"
            }
            val recovered = !isFinishing && !isDestroyed &&
                rebuildApiWebView(
                    reason = if (isReady == false) "bootstrap_origin_error" else "ready_await_timeout",
                    force = isReady == false,
                    expectedGeneration = preWaitGen
                ) &&
                apiWebViewOriginHealthy
            if (!recovered) {
                return 0 to "[BRIDGE_DIAG:webview_not_ready_pre] readyWait=${preReadyWaitMs}ms fg=${UserPresenceService.isForeground} gen=$preWaitGen net=${activeTransportSignature.ifBlank { "none" }}"
            }
        }

        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Pair<Int, String>>()

        val formBodyEncoded = if (!formParams.isNullOrEmpty()) {
            do_.linux.lindo.core.network.formEntries(formParams).joinToString("&") { (k, v) ->
                "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
            }
        } else {
            ""
        }

        val sessionCookieManager = MainActivity.currentWebViewCookieManager()
        var preExecCookies = ensureAuthCookiesInWebKit(sessionCookieManager)
        if (!isRead &&
            !isBackground &&
            !url.contains("/session/otp/", ignoreCase = true) &&
            !url.contains("/user-api-key/revoke", ignoreCase = true) &&
            UserApiKeyAuthManager.isAuthorized() &&
            hasCookieNamed(preExecCookies, "_t") &&
            !hasCookieNamed(preExecCookies, "_rt")
        ) {
            callerDeadline?.pause()
            try {
                val forcePreWriteBootstrap = CfClearanceAuthority.hasHealthyIncumbent() ||
                    do_.linux.lindo.core.network.DiscourseSessionBootstrap.lastAttemptAtMs <= 0L ||
                    (System.currentTimeMillis() - do_.linux.lindo.core.network.DiscourseSessionBootstrap.lastAttemptAtMs) >= 15_000L
                ensureDiscourseSessionBootstrap(
                    reason = "pre_write_missing_rt",
                    force = forcePreWriteBootstrap,
                    maxWaitMs = 7_500L
                )
            } finally {
                callerDeadline?.resume()
            }
            preExecCookies = ensureAuthCookiesInWebKit(sessionCookieManager)
        }
        val hasBrowserSessionCookie = hasCookieNamed(preExecCookies, "_t")
        val preferredReferer = headers.entries.firstOrNull {
            it.key.equals("Referer", ignoreCase = true)
        }?.value?.takeIf { it.startsWith("https://linux.do/") } ?: "https://linux.do/"

        val sanitizedHeaders = do_.linux.lindo.core.network.AndroidWebViewBridgeContract.sanitizeJsHeaders(
            rawHeaders = headers,
            hasBrowserSessionCookie = hasBrowserSessionCookie
        )
        val initialCachedCsrf = LinuxDoRepository.getCachedCsrfToken().orEmpty()
        val currentCsrfOwner = csrfOwnerTag(preExecCookies)
        val reqIdQuoted = JSONObject.quote(reqId)
        val timeoutBudget = do_.linux.lindo.core.network.AndroidWebViewBridgeContract.computeTimeouts(
            isRead = isRead,
            isBackground = isBackground
        )
        val jsCode = do_.linux.lindo.core.network.AndroidWebViewBridgeContract.buildHttpBridgeScript(
            do_.linux.lindo.core.network.AndroidHttpBridgeConfig(
                reqId = reqId,
                url = url,
                method = method,
                headers = sanitizedHeaders,
                formBodyEncoded = formBodyEncoded,
                preferredReferer = preferredReferer,
                csrfOwnerTag = currentCsrfOwner,
                initialCachedCsrf = initialCachedCsrf,
                csrfInCooldown = false,
                csrfFallbackErrorMsg = LinDoNetworkCopy.JS_BRIDGE_VERIFY_SESSION_FAILED.text,
                timeouts = timeoutBudget
            )
        )

        val httpSemaphore = if (isBackground) {
            webViewBackgroundHttpSemaphore
        } else {
            webViewForegroundHttpSemaphore
        }
        val bridgeTimeoutMs = timeoutBudget.kotlinTimeoutMs
        val queueStartMs = System.currentTimeMillis()
        httpSemaphore.acquire()
        val queueWaitMs = System.currentTimeMillis() - queueStartMs
        var readyWaitMs = 0L
        var completedFromJs = false
        var rawRetryAfter: String? = null
        var bridgeResult: Pair<Int, String>? = null
        var dispatchedWv: WebView? = null
        var observedGen = apiWebViewGeneration
        fun buildKotlinDiagContext(): String {
            val netSig = activeTransportSignature.ifBlank { "none" }
            return "queueWait=${queueWaitMs}ms readyWait=${readyWaitMs}ms bg=$isBackground fg=${UserPresenceService.isForeground} gen=$observedGen inflight=${pendingHttpCallbacks.size} consecFail=${consecutiveBridgeFailures.get()} net=$netSig"
        }
        try {
            if (apiWebView == null && !isFinishing && !isDestroyed) {
                withContext(Dispatchers.Main) {
                    if (apiWebView == null && !isFinishing && !isDestroyed) {
                        initPersistentApiWebView()
                    }
                }
            }
            if (!apiWebViewReady.isCompleted || !apiWebViewOriginHealthy) {
                val postAcquireGen = apiWebViewGeneration
                val readyStartMs = System.currentTimeMillis()
                val readyAfterAcquire = withTimeoutOrNull(8_000L) { apiWebViewReady.await() }
                readyWaitMs = System.currentTimeMillis() - readyStartMs
                if (readyAfterAcquire != true || !apiWebViewOriginHealthy) {
                    if (!UserPresenceService.isForeground) {
                        return 0 to "[BRIDGE_DIAG:app_paused] ${buildKotlinDiagContext()}"
                    }
                    val recovered = !isFinishing && !isDestroyed &&
                        rebuildApiWebView(
                            reason = if (readyAfterAcquire == false) "bootstrap_origin_error" else "ready_await_timeout",
                            force = readyAfterAcquire == false,
                            expectedGeneration = postAcquireGen
                        ) &&
                        apiWebViewOriginHealthy
                    if (!recovered) {
                        return 0 to "[BRIDGE_DIAG:webview_not_ready] ${buildKotlinDiagContext()}"
                    }
                }
            }
            apiWebViewNavBarrier?.let { if (!it.await()) return 0 to "[BRIDGE_DIAG:origin_not_ready]" }
            if (isBackground && (NetworkRecoveryPolicy.verifying || coordinator.isActive())) {
                return 0 to "[BRIDGE_DIAG:silent_blocked_during_verify]"
            }
            val isSilentTimingUrl = url.contains("/topics/timings", ignoreCase = true)
            if (isSilentTimingUrl) silentTimingReqIds.add(reqId)
            val createdWallMs = System.currentTimeMillis()
            pendingHttpCallbacks[reqId] = deferred
            pendingHttpMeta[reqId] = PendingHttpMeta(
                isBackground = isBackground,
                isRead = isRead,
                createdAtWallMs = createdWallMs,
                docEpoch = apiWebViewDocEpoch.get()
            )
            // 将 CookieManager 读写下沉到专用 HandlerThread（CookieIoThread），主线程零 Binder/SQLite 竞争
            runOnCookieIo {
                val preCm = MainActivity.currentWebViewCookieManager()
                val cookieStr = ensureAuthCookiesInWebKit(preCm)
                if (cookieStr.isNotBlank()) {
                    CookieSentinel.syncFromAuthoritativeBrowserCookieString(cookieStr)
                }
            }
            val launched = withContext(Dispatchers.Main) {
                val liveWv = apiWebView ?: return@withContext false
                dispatchedWv = liveWv
                observedGen = apiWebViewGeneration
                pendingHttpMeta[reqId] = PendingHttpMeta(
                    isBackground = isBackground,
                    isRead = isRead,
                    createdAtWallMs = createdWallMs,
                    docEpoch = apiWebViewDocEpoch.get()
                )
                attachApiWebViewInTinyHost(liveWv)
                if (UserPresenceService.isForeground) {
                    liveWv.onResume()
                    liveWv.resumeTimers()
                }
                liveWv.evaluateJavascript(jsCode, null)
                true
            }
            if (!launched) {
                return 0 to "[BRIDGE_DIAG:webview_null] ${buildKotlinDiagContext()}"
            }

            val response = withTimeoutOrNull(bridgeTimeoutMs) {
                deferred.await()
            }
            if (response != null) {
                completedFromJs = true
            }
            bridgeResult = response
            // 认证/写请求回包后的 Cookie 同步必须在返回前完成（避免上层立即读 CookieSentinel 时出现竞态空读）；
            // 普通读 GET 继续走异步 CookieIoThread 投递，保持列表滑动零阻塞。
            val mustAwaitCookieSync = !isRead || url.contains("/session/", ignoreCase = true)
            val syncResponseCookies = {
                val cm = runCatching { MainActivity.currentWebViewCookieManager() }.getOrNull()
                val latestCookies = runCatching { cm?.getCookie("https://linux.do") }.getOrNull().orEmpty()
                if (latestCookies.isNotBlank()) {
                    CookieSentinel.syncFromAuthoritativeBrowserCookieString(latestCookies)
                    val now = System.currentTimeMillis()
                    val sessionRotated = hasCookieNamed(latestCookies, "_t") &&
                        getCookieValue(latestCookies, "_t") != getCookieValue(lastObservedCookieSnapshot, "_t")
                    if (sessionRotated || !isRead || (latestCookies != lastObservedCookieSnapshot && now - lastCookieFlushEpochMs > 5_000L)) {
                        lastObservedCookieSnapshot = latestCookies
                        lastCookieFlushEpochMs = now
                        runCatching { cm?.flush() }
                    }
                    if (sessionRotated && UserApiKeyAuthManager.currentUser != null) {
                        UserApiKeyAuthManager.persistSessionQuietly()
                    }
                } else if (!isRead) {
                    runCatching { cm?.flush() }
                }
            }
            if (mustAwaitCookieSync) {
                runOnCookieIo { syncResponseCookies() }
                if (url.contains("/session/otp/", ignoreCase = true) && bridgeResult?.first in setOf(200, 302)) {
                    triggerSessionBootstrapAsync(reason = "otp_login", force = true, delayMs = 1_500L)
                }
            } else {
                postOnCookieIo { syncResponseCookies() }
            }
        } finally {
            silentTimingReqIds.remove(reqId)
            pendingHttpCallbacks.remove(reqId)
            pendingHttpMeta.remove(reqId)
            rawRetryAfter = pendingHttpRetryAfter.remove(reqId)
            val targetWv = dispatchedWv
            if (!completedFromJs && targetWv != null) {
                runOnUiThread {
                    if (targetWv === apiWebView) {
                        runCatching {
                            targetWv.evaluateJavascript(
                                "if(window.__lindoCancelHttp)window.__lindoCancelHttp($reqIdQuoted);",
                                null
                            )
                        }
                    }
                }
            }
            httpSemaphore.release()
        }

        if (bridgeResult?.first == REBUILD_ABORTED_STATUS) {
            if (allowRebuildRetry &&
                isRead &&
                !isFinishing &&
                !isDestroyed &&
                !url.contains("/session/otp/", ignoreCase = true)
            ) {
                return executeHttpViaWebViewBridge(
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

        if (bridgeResult != null && bridgeResult!!.first > 0) {
            consecutiveBridgeFailures.set(0)
            consecutiveTimeoutBlackholeCount.set(0)
            if (bridgeResult!!.first in 200..299 && !isChallengeResponse(bridgeResult)) {
                unconfirmedRestoredTempCf = null
            }
        } else if (!completedFromJs) {
            do_.linux.lindo.ech.EchGatewayManager.rotateStickyIpAsync()
            // 仅在 JS 硬上限（jsHardCapMs）之后再过 6s 仍彻底无回调（Blink/渲染进程真挂死）时才重建 WebView；
            // 若当前为后台请求超时且存在在途前台请求（尤其写操作），严禁立即 rebuildApiWebView 腰斩在途前台请求！
            if (UserPresenceService.isForeground) {
                consecutiveBridgeFailures.incrementAndGet()
                val hasInFlightForeground = pendingHttpMeta.values.any { !it.isBackground }
                if (isBackground && hasInFlightForeground) {
                    pendingTransportRecycleOnNextUse = true
                    LinDoDiagnosticLogger.warn(
                        DiagnosticCategory.NETWORK,
                        "WebViewBridge",
                        "Deferred apiWebView rebuild on background timeout to protect in-flight foreground request (gen=$observedGen)"
                    )
                } else {
                    activityScope.launch {
                        rebuildApiWebView(reason = "js_bridge_no_callback", expectedGeneration = observedGen)
                    }
                }
            }
            return 0 to "[BRIDGE_DIAG:kotlin_timeout] timeout=${bridgeTimeoutMs}ms ${buildKotlinDiagContext()}"
        }

        if (bridgeResult != null && bridgeResult!!.first == 0) {
            val rawZero = bridgeResult!!.second
            if (rawZero.startsWith("[BRIDGE_DIAG:origin_lost]")) {
                apiWebViewOriginHealthy = false
                if (allowOriginLostRetry && UserPresenceService.isForeground && !isFinishing && !isDestroyed) {
                    val restored = refreshApiWebViewOriginAfterVerify(forceReload = true)
                    if (restored && isRead && !url.contains("/session/otp/", ignoreCase = true)) {
                        return executeHttpViaWebViewBridge(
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
            if (isRealNetTimeoutOrDrop && do_.linux.lindo.core.network.EchRoutingPolicy.snapshot.active) {
                do_.linux.lindo.ech.EchGatewayManager.rotateStickyIpAsync()
            }
            val enriched = if (rawZero.startsWith("[BRIDGE_DIAG:")) {
                "$rawZero ${buildKotlinDiagContext()} profile=$activeWebViewProfileName"
            } else {
                "[BRIDGE_DIAG:js_status_zero] ${buildKotlinDiagContext()} profile=$activeWebViewProfileName" + (if (rawZero.isNotBlank()) " raw=$rawZero" else "")
            }
            return 0 to enriched
        }

        // 真实非挑战 429 若服务端明确给出 <= 30s 的 Retry-After，幂等读等待后重放一次；否则原样返回服务端报错
        if (allowSilentChallengeRetry &&
            isRead &&
            !isBackground &&
            bridgeResult?.first == 429 &&
            !isChallengeResponse(bridgeResult) &&
            !rawRetryAfter.isNullOrBlank()
        ) {
            val waitMs = do_.linux.lindo.core.network.NetworkPolicyEngine.parseRetryAfterMillis(retryAfterHeader = rawRetryAfter)
            if (waitMs in 1_000L..30_000L) {
                callerDeadline?.pause()
                try {
                    delay(waitMs)
                } finally {
                    callerDeadline?.resume()
                }
                return executeHttpViaWebViewBridge(
                    url = url,
                    method = method,
                    formParams = formParams,
                    headers = headers,
                    allowSilentChallengeRetry = false,
                    allowOriginLostRetry = allowOriginLostRetry
                )
            }
        }

        // 真实挑战单次重放规则：
        // 1) 前台请求命中真实 Cloudflare 403/429/503 挑战 → 合并进入 `/challenge` 单飞验证（60s/30s 冷却期内直接跳过，不弹窗）；
        // 2) 验证通过后原请求只重放一次（`allowSilentChallengeRetry = false` 结构性防死循环）；
        // 3) 重放仍命中挑战 → 进入 60s `INEFFECTIVE_COOLDOWN_MS`，如实返回响应（操作类提示「验证未生效，请稍后重试」）。
        if (allowSilentChallengeRetry && !isBackground && isChallengeResponse(bridgeResult)) {
            val cleanPath = LinDoDiagnosticLogger.sanitizeUrl(url)
                .removePrefix("https://linux.do")
                .substringBefore('?')
                .ifBlank { "/" }
            if (bridgeResult?.first == 429 &&
                allow429BurstRetry &&
                !coordinator.isInCooldown() &&
                !NetworkRecoveryPolicy.verifying
            ) {
                val hasHealthyIncumbent = CfClearanceAuthority.hasHealthyIncumbent()
                when (val cf429Decision = do_.linux.lindo.core.network.NetworkPolicyEngine.cf429Classifier.classify(hasHealthyIncumbent)) {
                    is do_.linux.lindo.core.network.Cf429Decision.ShortCooldown -> {
                        val retryHeaderWaitMs = rawRetryAfter?.takeIf { it.isNotBlank() }?.let {
                            do_.linux.lindo.core.network.NetworkPolicyEngine.parseRetryAfterMillis(retryAfterHeader = it)
                        }?.coerceIn(1_000L, 5_000L) ?: 0L
                        val waitMs = maxOf(cf429Decision.cooldownMs, retryHeaderWaitMs)
                        LinDoDiagnosticLogger.info(
                            DiagnosticCategory.NETWORK,
                            "Cf429Guard",
                            "First burst 429 challenge with healthy cf_clearance (${method.uppercase()} $cleanPath); backing off ${waitMs}ms without purging clearance"
                        )
                        callerDeadline?.pause()
                        try {
                            delay(waitMs)
                        } finally {
                            callerDeadline?.resume()
                        }
                        return executeHttpViaWebViewBridge(
                            url = url,
                            method = method,
                            formParams = formParams,
                            headers = headers,
                            allowSilentChallengeRetry = allowSilentChallengeRetry,
                            allowOriginLostRetry = allowOriginLostRetry,
                            allowRebuildRetry = allowRebuildRetry,
                            allow429BurstRetry = false
                        )
                    }
                    do_.linux.lindo.core.network.Cf429Decision.EscalateVerify -> Unit
                }
            }
            val isRateLimit429Challenge = bridgeResult?.first == 429
            val staleCf = CookieSentinel.resolveWinningCookies(targetHost = "linux.do")["cf_clearance"]?.value
            val hadUnchallengedBefore403 = !staleCf.isNullOrBlank() &&
                staleCf != unconfirmedRestoredTempCf &&
                !CfClearanceAuthority.isChallenged(staleCf)
            val triggerReason = (if (isRead) "foreground_read:" else "foreground_write:") + "${method.uppercase()} $cleanPath"
            val originalRead = AndroidForumRead.fromRequest(url, method, headers)
            if (silentRevalidateChallenge(
                    previousClearance = staleCf,
                    previousClearanceChallengedByCaller = !isRateLimit429Challenge,
                    hadUnchallengedClearanceBeforeVerify = hadUnchallengedBefore403,
                    preserveHealthyClearanceOn429 = isRateLimit429Challenge && CfClearanceAuthority.hasHealthyIncumbent(),
                    trigger = do_.linux.lindo.core.network.SilentVerifyTrigger.FOREGROUND,
                    reason = triggerReason,
                    isForegroundWrite = !isRead,
                    originalRead = originalRead
                )
            ) {
                originalRead?.response?.let { return it }
                val passedRound = coordinator.lastPassedRound()
                val replayResult = executeHttpViaWebViewBridge(
                    url = url,
                    method = method,
                    formParams = formParams,
                    headers = headers,
                    allowSilentChallengeRetry = false,
                    allowOriginLostRetry = allowOriginLostRetry,
                    allow429BurstRetry = false
                )
                if (isChallengeResponse(replayResult)) {
                    val postReplayCf = CookieSentinel.resolveWinningCookies(targetHost = "linux.do")["cf_clearance"]?.value
                    val freshlyRotatedInThisRound = !postReplayCf.isNullOrBlank() && postReplayCf != staleCf
                    // 仅当重放仍携带旧票据且非 429 速率限流（即真实 403/503 硬挑战拒票）时才标记 challenged；
                    // 若系新旋转票据或遇到 429 速率限流，仅由 VerifyCoordinator 启动 60s 防循环冷却，绝不拉黑健康 cf_clearance！
                    if (!freshlyRotatedInThisRound && replayResult?.first != 429) {
                        CfClearanceAuthority.noteChallenged(postReplayCf)
                    }
                    val coolMs = coordinator.recordIneffectiveClearance(passedRound)
                    do_.linux.lindo.core.network.NetworkPolicyEngine.updateVerifyAttentionNeeded(true)
                    withContext(Dispatchers.Main) {
                        do_.linux.lindo.ui.PlatformSessionRecovery.verifyPillVisible = true
                    }
                    LinDoDiagnosticLogger.warn(
                        DiagnosticCategory.AUTH,
                        "SiteVerify",
                        "Origin /challenge passed but retry still challenged (${method.uppercase()} $cleanPath -> ${replayResult?.first}, rotatedCf=$freshlyRotatedInThisRound), entering ${coolMs / 1000}s cooldown"
                    )
                }
                return replayResult
            }
        }

        return bridgeResult
    }

    private val installBinaryBridgeHelperJs = """
        if (typeof window.__lindoFetchBinary !== 'function') {
            window.__lindoActiveBinary = window.__lindoActiveBinary || {};
            window.__lindoCancelBinary = window.__lindoCancelBinary || function(id) {
                const fn = window.__lindoActiveBinary && window.__lindoActiveBinary[id];
                if (fn) {
                    delete window.__lindoActiveBinary[id];
                    try { fn(); } catch (_) {}
                }
            };
            window.__lindoFetchBinary = async function(reqId, targetUrl, forceCache, skipRetry, maxBytes) {
                let cancelled = false;
                let activeCtrl = null;
                window.__lindoActiveBinary[reqId] = function() {
                    cancelled = true;
                    if (activeCtrl) {
                        try { activeCtrl.abort(); } catch (_) {}
                    }
                };
                function reportBin(status, ct, b64) {
                    if (cancelled) return;
                    window.LinDoJsBridge.onBinaryResult(reqId, status, ct || '', b64 || '');
                }
                try {
                    let isSameOrigin = true;
                    try {
                        isSameOrigin = new URL(targetUrl, window.location.origin).origin === window.location.origin;
                    } catch (_) {}
                    const maxAttempts = skipRetry ? 1 : 2;
                    const cacheMode = forceCache ? 'force-cache' : 'default';
                    let resp = null;
                    let ct = 'image/png';
                    let buf = null;
                    for (let attempt = 0; attempt < maxAttempts; attempt++) {
                        if (cancelled) return;
                        const attemptCtrl = new AbortController();
                        activeCtrl = attemptCtrl;
                        // 超时覆盖 headers + arrayBuffer() 全过程，防止慢图卡死在响应体流式读取阶段并长期占死 Chromium 同源连接
                        const attemptTimer = setTimeout(() => {
                            try { attemptCtrl.abort(); } catch (_) {}
                        }, 8500);
                        try {
                            const credMode = isSameOrigin ? 'same-origin' : 'omit';
                            const binOpts = {
                                method: 'GET',
                                credentials: credMode,
                                cache: cacheMode,
                                referrerPolicy: 'strict-origin-when-cross-origin',
                                signal: attemptCtrl.signal
                            };
                            if (isSameOrigin && window.location.origin === 'https://linux.do') {
                                binOpts.referrer = 'https://linux.do/';
                            }
                            resp = await fetch(targetUrl, binOpts);
                            if (!resp) continue;
                            if (!resp.ok) {
                                if (resp.status !== 502 && resp.status !== 503 && resp.status !== 504) {
                                    reportBin(resp.status, '', '');
                                    return;
                                }
                                continue;
                            }
                            ct = (resp.headers.get('Content-Type') || 'image/png').toLowerCase();
                            if (ct.includes('text/html')) {
                                const htmlFailStatus = resp.status >= 400 ? resp.status : 415;
                                reportBin(htmlFailStatus, ct, '');
                                return;
                            }
                            const clHeader = parseInt(resp.headers.get('Content-Length') || '0', 10);
                            if (!isNaN(clHeader) && clHeader > maxBytes) {
                                reportBin(-2, ct, '');
                                return;
                            }
                            buf = await resp.arrayBuffer();
                            break;
                        } catch (e) {
                            buf = null;
                            if (cancelled || attempt + 1 >= maxAttempts) throw e;
                        } finally {
                            clearTimeout(attemptTimer);
                            if (activeCtrl === attemptCtrl) activeCtrl = null;
                        }
                        await new Promise(r => setTimeout(r, 200));
                    }
                    if (!resp || !resp.ok || !buf) {
                        reportBin(resp ? resp.status : 0, '', '');
                        return;
                    }
                    if (buf.byteLength > maxBytes) {
                        reportBin(-2, ct, '');
                        return;
                    }
                    const bytes = new Uint8Array(buf);
                    const chunkSize = 0x6000;
                    const parts = [];
                    for (let i = 0; i < bytes.length; i += chunkSize) {
                        parts.push(String.fromCharCode.apply(null, bytes.subarray(i, i + chunkSize)));
                    }
                    const b64 = btoa(parts.join(''));
                    reportBin(resp.status, ct, b64);
                } catch (err) {
                    reportBin(0, '', '');
                } finally {
                    if (window.__lindoActiveBinary) {
                        delete window.__lindoActiveBinary[reqId];
                    }
                }
            };
        }
    """.trimIndent()

    private suspend fun fetchBinaryViaWebViewBridge(
        url: String
    ): UserApiKeyAuthManager.BinaryHttpPayload? {
        if (LinuxDoRepository.shouldPauseForSiteVerification(url)) {
            return null
        }
        if (pendingTransportRecycleOnNextUse && !isFinishing && !isDestroyed) {
            val recycleGen = apiWebViewGeneration
            do_.linux.lindo.ech.EchGatewayManager.awaitReconcileAndProxyReady()
            rebuildApiWebView(reason = "pending_network_recycle", force = true, expectedGeneration = recycleGen)
        }
        if (apiWebView == null && !isFinishing && !isDestroyed) {
            withContext(Dispatchers.Main) {
                if (apiWebView == null && !isFinishing && !isDestroyed) {
                    initPersistentApiWebView()
                }
            }
        }
        if (apiWebView == null) return null
        val preBinWaitGen = apiWebViewGeneration
        val isReady = withTimeoutOrNull(8_000L) { apiWebViewReady.await() }
        if (isReady != true || !apiWebViewOriginHealthy) {
            if (!UserPresenceService.isForeground) return null
            val recovered = !isFinishing && !isDestroyed &&
                rebuildApiWebView(
                    reason = if (isReady == false) "bootstrap_origin_error" else "ready_await_timeout",
                    force = isReady == false,
                    expectedGeneration = preBinWaitGen
                ) &&
                apiWebViewOriginHealthy
            if (!recovered) return null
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

        suspend fun invokeOnce(injectHelperFirst: Boolean): Triple<Int, String, String>? {
            val reqId = UUID.randomUUID().toString()
            val deferred = CompletableDeferred<Triple<Int, String, String>>()
            val quotedReq = JSONObject.quote(reqId)
            val quotedUrl = JSONObject.quote(url)
            val callExpr = "if (typeof window.__lindoFetchBinary === 'function') { window.__lindoFetchBinary($quotedReq, $quotedUrl, $forceCache, $skipRetry, $maxBridgeBytes); } else { window.LinDoJsBridge.onBinaryResult($quotedReq, -3, '', ''); }"
            pendingBinaryCallbacks[reqId] = deferred
            var done = false
            var dispatchedWv: WebView? = null
            return try {
                if (!apiWebViewReady.isCompleted) {
                    val ready = withTimeoutOrNull(4500L) { apiWebViewReady.await() } == true
                    if (!ready) return null
                }
                apiWebViewNavBarrier?.let { if (!it.await()) return null }
                val liveWv = withContext(Dispatchers.Main) {
                    val wv = apiWebView ?: return@withContext null
                    dispatchedWv = wv
                    attachApiWebViewInTinyHost(wv)
                    if (injectHelperFirst) {
                        wv.evaluateJavascript(installBinaryBridgeHelperJs, null)
                    }
                    wv.evaluateJavascript(callExpr, null)
                    wv
                }
                if (liveWv == null) return null
                val out = withTimeoutOrNull(12_500L) {
                    deferred.await()
                }
                if (out != null) done = true
                out
            } finally {
                pendingBinaryCallbacks.remove(reqId)
                val targetWv = dispatchedWv
                if (!done && targetWv != null) {
                    runOnUiThread {
                        if (targetWv === apiWebView) {
                            runCatching {
                                targetWv.evaluateJavascript("if(window.__lindoCancelBinary)window.__lindoCancelBinary($quotedReq);", null)
                            }
                        }
                    }
                }
            }
        }

        var fgYieldMs = 0L
        while (fgYieldMs < 240L && LinuxDoRepository.hasInFlightForegroundApi()) {
            delay(80L)
            fgYieldMs += 80L
        }
        val mediaLaneSemaphore = when {
            "/images/emoji/" in lowerUrl || "/svg-sprite/" in lowerUrl || "twemoji" in lowerUrl || "noto" in lowerUrl -> webViewEmojiSemaphore
            "/user_avatar/" in lowerUrl || "/letter_avatar" in lowerUrl -> webViewAvatarSemaphore
            else -> webViewMediaSemaphore
        }
        mediaLaneSemaphore.acquire()
        val rawTriple = try {
            val mediaPaceDelayMs = do_.linux.lindo.core.network.NetworkPolicyEngine.mediaTokenBucket.reserveDelayMs()
            if (mediaPaceDelayMs > 0L) delay(mediaPaceDelayMs)
            val first = invokeOnce(injectHelperFirst = false)
            if (first != null && first.first == -3) {
                invokeOnce(injectHelperFirst = true)
            } else {
                first
            }
        } finally {
            mediaLaneSemaphore.release()
        } ?: return null

        val (status, contentType, b64Body) = rawTriple
        if (status in 200..299) {
            do_.linux.lindo.core.network.NetworkPolicyEngine.mediaTokenBucket.onSuccess2xx()
        } else if (status == 429) {
            do_.linux.lindo.core.network.NetworkPolicyEngine.mediaTokenBucket.onTrue429()
        }
        if (status <= 0) return null
        if (status !in 200..299) {
            return UserApiKeyAuthManager.BinaryHttpPayload(status, contentType, ByteArray(0))
        }
        if (b64Body.isEmpty()) return null
        return withContext(Dispatchers.Default) {
            try {
                val decoded = android.util.Base64.decode(b64Body, android.util.Base64.DEFAULT)
                if (decoded.isEmpty()) null else UserApiKeyAuthManager.BinaryHttpPayload(status, contentType, decoded)
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun isChallengeResponse(candidate: Pair<Int, String>?): Boolean {
        if (candidate == null) return false
        return candidate.first in setOf(403, 429, 503) &&
            !LinuxDoRepository.isLocalPausedVerificationResponse(candidate.second) &&
            (candidate.second.startsWith(CF_MITIGATED_CHALLENGE_PREFIX) ||
                do_.linux.lindo.core.network.looksLikeCloudflareChallenge(candidate.second))
    }

    private suspend fun executeMultipartUploadViaWebViewBridge(
        fileName: String,
        mimeType: String,
        base64Bytes: String
    ): Pair<Int, String>? {
        val rawBytes = withContext(Dispatchers.Default) {
            runCatching { android.util.Base64.decode(base64Bytes, android.util.Base64.DEFAULT) }.getOrNull()
        } ?: return null
        return executeMultipartUploadViaWebViewBridge(fileName, mimeType, rawBytes)
    }

    private suspend fun executeMultipartUploadViaWebViewBridge(
        fileName: String,
        mimeType: String,
        rawBytes: ByteArray
    ): Pair<Int, String>? {
        val coordinator = do_.linux.lindo.core.network.NetworkPolicyEngine.verifyCoordinator
        val callerDeadline = kotlin.coroutines.coroutineContext[do_.linux.lindo.core.network.ActiveCallDeadlineContext]?.deadline
        if (coordinator.isActive()) {
            callerDeadline?.pause()
            try {
                coordinator.awaitActiveFlightIfAny(upgradeTo = do_.linux.lindo.core.network.VerifyPresentation.BLOCKING)
            } finally {
                callerDeadline?.resume()
            }
        }
        if (UserApiKeyAuthManager.isAuthorized()) {
            val preUploadCookies = ensureAuthCookiesInWebKit(MainActivity.currentWebViewCookieManager())
            if (hasCookieNamed(preUploadCookies, "_t") && !hasCookieNamed(preUploadCookies, "_rt")) {
                callerDeadline?.pause()
                try {
                    val forceUploadBootstrap = CfClearanceAuthority.hasHealthyIncumbent() ||
                        do_.linux.lindo.core.network.DiscourseSessionBootstrap.lastAttemptAtMs <= 0L ||
                        (System.currentTimeMillis() - do_.linux.lindo.core.network.DiscourseSessionBootstrap.lastAttemptAtMs) >= 15_000L
                    ensureDiscourseSessionBootstrap(
                        reason = "pre_write_missing_rt",
                        force = forceUploadBootstrap,
                        maxWaitMs = 7_500L
                    )
                } finally {
                    callerDeadline?.resume()
                }
            }
        }
        val first = uploadOnce(fileName, mimeType, rawBytes)
        if (!isChallengeResponse(first) || NetworkRecoveryPolicy.verifying) return first
        val isUpload429 = first?.first == 429
        val staleCf = CookieSentinel.resolveWinningCookies(targetHost = "linux.do")["cf_clearance"]?.value
        val hadUnchallengedBeforeUploadVerify = !staleCf.isNullOrBlank() &&
            staleCf != unconfirmedRestoredTempCf &&
            !CfClearanceAuthority.isChallenged(staleCf)
        if (!isUpload429) {
            CfClearanceAuthority.noteChallenged(staleCf)
        }
        val passed = silentRevalidateChallenge(
            previousClearance = staleCf,
            previousClearanceChallengedByCaller = !isUpload429,
            hadUnchallengedClearanceBeforeVerify = hadUnchallengedBeforeUploadVerify,
            preserveHealthyClearanceOn429 = isUpload429 && CfClearanceAuthority.hasHealthyIncumbent(),
            trigger = do_.linux.lindo.core.network.SilentVerifyTrigger.FOREGROUND,
            reason = "foreground_write:POST /uploads.json",
            isForegroundWrite = true
        )
        if (!passed) return first
        val round = coordinator.lastPassedRound()
        val replay = uploadOnce(fileName, mimeType, rawBytes)
        if (isChallengeResponse(replay)) {
            val postReplayCf = CookieSentinel.resolveWinningCookies(targetHost = "linux.do")["cf_clearance"]?.value
            val freshlyRotatedInThisRound = !postReplayCf.isNullOrBlank() && postReplayCf != staleCf
            if (!freshlyRotatedInThisRound && replay?.first != 429) {
                CfClearanceAuthority.noteChallenged(postReplayCf)
            }
            val coolMs = coordinator.recordIneffectiveClearance(round)
            do_.linux.lindo.core.network.NetworkPolicyEngine.updateVerifyAttentionNeeded(true)
            withContext(Dispatchers.Main) {
                do_.linux.lindo.ui.PlatformSessionRecovery.verifyPillVisible = true
            }
            LinDoDiagnosticLogger.warn(
                DiagnosticCategory.AUTH,
                "SiteVerify",
                "Origin /challenge passed but upload retry still challenged (POST /uploads.json -> ${replay?.first}), entering ${coolMs / 1000}s cooldown"
            )
        }
        return replay
    }

    private suspend fun uploadOnce(fileName: String, mimeType: String, rawBytes: ByteArray): Pair<Int, String>? {
        if (pendingTransportRecycleOnNextUse && !isFinishing && !isDestroyed) {
            val recycleGen = apiWebViewGeneration
            do_.linux.lindo.ech.EchGatewayManager.awaitReconcileAndProxyReady()
            rebuildApiWebView(reason = "pending_network_recycle", force = true, expectedGeneration = recycleGen)
        }
        if (apiWebView == null && !isFinishing && !isDestroyed) {
            withContext(Dispatchers.Main) {
                if (apiWebView == null && !isFinishing && !isDestroyed) {
                    initPersistentApiWebView()
                }
            }
        }
        if (apiWebView == null) return null
        val preWaitGen = apiWebViewGeneration
        val isReady = withTimeoutOrNull(8_000L) { apiWebViewReady.await() }
        if (isReady != true || !apiWebViewOriginHealthy) {
            val recovered = UserPresenceService.isForeground &&
                !isFinishing &&
                !isDestroyed &&
                rebuildApiWebView(
                    reason = if (isReady == false) "bootstrap_origin_error" else "ready_await_timeout",
                    force = isReady == false,
                    expectedGeneration = preWaitGen
                ) &&
                apiWebViewOriginHealthy
            if (!recovered) {
                return null
            }
        }

        val reqId = UUID.randomUUID().toString()
        val reqIdQuoted = JSONObject.quote(reqId)
        val deferred = CompletableDeferred<Pair<Int, String>>()

        webViewForegroundHttpSemaphore.acquire()
        var completedFromJs = false
        var dispatchedWv: WebView? = null
        try {
            pendingUploadPayloads[reqId] = rawBytes
            pendingHttpCallbacks[reqId] = deferred
            if (apiWebView == null && !isFinishing && !isDestroyed) {
                withContext(Dispatchers.Main) {
                    if (apiWebView == null && !isFinishing && !isDestroyed) {
                        initPersistentApiWebView()
                    }
                }
            }
            if (!apiWebViewReady.isCompleted || !apiWebViewOriginHealthy) {
                val postAcquireGen = apiWebViewGeneration
                val readyAfterAcquire = withTimeoutOrNull(8_000L) { apiWebViewReady.await() }
                if (readyAfterAcquire != true || !apiWebViewOriginHealthy) {
                    val recovered = UserPresenceService.isForeground &&
                        !isFinishing &&
                        !isDestroyed &&
                        rebuildApiWebView(
                            reason = if (readyAfterAcquire == false) "bootstrap_origin_error" else "ready_await_timeout",
                            force = readyAfterAcquire == false,
                            expectedGeneration = postAcquireGen
                        ) &&
                        apiWebViewOriginHealthy
                    if (!recovered) {
                        return null
                    }
                }
            }

            apiWebViewNavBarrier?.let { if (!it.await()) return null }
            val launched = withContext(Dispatchers.Main) {
                val liveWv = apiWebView ?: return@withContext false
                dispatchedWv = liveWv
                attachApiWebViewInTinyHost(liveWv)
                if (UserPresenceService.isForeground) {
                    liveWv.onResume()
                    liveWv.resumeTimers()
                }
                val cm = MainActivity.currentWebViewCookieManager()
                val cookieStr = ensureAuthCookiesInWebKit(cm)
                if (cookieStr.isNotBlank()) {
                    CookieSentinel.syncFromAuthoritativeBrowserCookieString(cookieStr)
                }
                val initialCachedCsrf = LinuxDoRepository.getCachedCsrfToken().orEmpty()
                val currentCsrfOwner = csrfOwnerTag(cookieStr)
                val hasBrowserSessionCookie = hasCookieNamed(cookieStr, "_t")

                val jsCode = """
                    (async function() {
                        window.__lindoActiveHttp = window.__lindoActiveHttp || {};
                        window.__lindoCancelHttp = window.__lindoCancelHttp || function(id) {
                            const cancelFn = window.__lindoActiveHttp && window.__lindoActiveHttp[id];
                            if (cancelFn) {
                                delete window.__lindoActiveHttp[id];
                                try { cancelFn(); } catch (_) {}
                            }
                        };
                        const reqKey = $reqIdQuoted;
                        let cancelledByKotlin = false;
                        const controller = new AbortController();
                        window.__lindoActiveHttp[reqKey] = function() {
                            cancelledByKotlin = true;
                            try { controller.abort(); } catch (_) {}
                        };
                        const timer = setTimeout(() => {
                            try { controller.abort(); } catch (_) {}
                        }, 90000);
                        let csrfLastStatus = 0;
                        let csrfLastBody = '';
                        let csrfLastMitigated = '';
                        let csrfLastRetryAfter = '';
                        function reportUpload(status, body, cfMitigated, retryAfter) {
                            if (cancelledByKotlin) return;
                            if (window.LinDoJsBridge && window.LinDoJsBridge.onHttpResultWithRetryAfter) {
                                window.LinDoJsBridge.onHttpResultWithRetryAfter(reqKey, status, body || '', cfMitigated || '', retryAfter || '');
                            } else if (window.LinDoJsBridge && window.LinDoJsBridge.onHttpResultWithMeta) {
                                window.LinDoJsBridge.onHttpResultWithMeta(reqKey, status, body || '', cfMitigated || '');
                            } else if (window.LinDoJsBridge) {
                                window.LinDoJsBridge.onHttpResult(reqKey, status, body || '');
                            }
                        }
                        async function refreshCsrfToken(forceFresh) {
                            if (!forceFresh) {
                                const metaCsrf = document.querySelector('meta[name="csrf-token"]');
                                const cached = window.__lindoCsrf || (metaCsrf && metaCsrf.content);
                                if (cached) return cached;
                            }
                            try {
                                const csrfOpts = {
                                    headers: { 'Accept': 'application/json, text/javascript, */*; q=0.01', 'X-Requested-With': 'XMLHttpRequest' },
                                    credentials: 'include',
                                    cache: 'no-cache',
                                    referrerPolicy: 'strict-origin-when-cross-origin',
                                    signal: controller.signal
                                };
                                if (window.location.origin === 'https://linux.do') {
                                    csrfOpts.referrer = 'https://linux.do/';
                                }
                                const csrfResp = await fetch('https://linux.do/session/csrf.json', csrfOpts);
                                csrfLastStatus = csrfResp.status || 0;
                                csrfLastMitigated = csrfResp.headers.get('cf-mitigated') || '';
                                csrfLastRetryAfter = csrfResp.headers.get('Retry-After') || '';
                                if (csrfResp.ok && !csrfLastMitigated) {
                                    const csrfData = await csrfResp.json();
                                    if (csrfData && csrfData.csrf) {
                                        window.__lindoCsrf = csrfData.csrf;
                                        if (window.LinDoJsBridge && window.LinDoJsBridge.onCsrfTokenUpdated) {
                                            window.LinDoJsBridge.onCsrfTokenUpdated(csrfData.csrf);
                                        }
                                        return csrfData.csrf;
                                    }
                                } else {
                                    csrfLastBody = await csrfResp.text();
                                }
                            } catch (_) {}
                            return '';
                        }
                        try {
                            const hdrs = {
                                'Accept': 'application/json, text/javascript, */*; q=0.01',
                                'X-Requested-With': 'XMLHttpRequest',
                                'Discourse-Present': 'true'
                            };
                            if ($hasBrowserSessionCookie) {
                                hdrs['Discourse-Logged-In'] = 'true';
                            }
                            const currentOwner = ${JSONObject.quote(currentCsrfOwner)};
                            let ownerChanged = false;
                            if (window.__lindoCsrfCookieOwner !== currentOwner) {
                                ownerChanged = true;
                                window.__lindoCsrf = null;
                                window.__lindoCsrfPromise = null;
                                window.__lindoCsrfCookieOwner = currentOwner;
                            }
                            const kotlinCsrf = ${JSONObject.quote(initialCachedCsrf)};
                            if (!kotlinCsrf) {
                                window.__lindoCsrf = null;
                            } else if (!ownerChanged) {
                                window.__lindoCsrf = kotlinCsrf;
                            }
                            const csrf = await refreshCsrfToken(false);
                            if (!csrf) {
                                reportUpload(csrfLastStatus || 0, csrfLastBody, csrfLastMitigated, csrfLastRetryAfter);
                                return;
                            }
                            hdrs['X-CSRF-Token'] = csrf;
                            const totalLen = (window.LinDoJsBridge && window.LinDoJsBridge.getUploadByteLength)
                                ? window.LinDoJsBridge.getUploadByteLength(reqKey)
                                : -1;
                            if (totalLen < 0) {
                                reportUpload(0, '', '');
                                return;
                            }
                            const chunkBytes = 196608;
                            const chunks = [];
                            for (let offset = 0; offset < totalLen; offset += chunkBytes) {
                                if (cancelledByKotlin) return;
                                const chunkB64 = window.LinDoJsBridge.readUploadChunkBase64(reqKey, offset, chunkBytes);
                                if (!chunkB64) {
                                    reportUpload(0, '', '');
                                    return;
                                }
                                const binStr = atob(chunkB64);
                                const len = binStr.length;
                                const part = new Uint8Array(len);
                                for (let i = 0; i < len; i++) {
                                    part[i] = binStr.charCodeAt(i);
                                }
                                chunks.push(part);
                            }
                            const blob = new Blob(chunks, { type: ${JSONObject.quote(mimeType)} });
                            function buildFormData() {
                                const fd = new FormData();
                                fd.append('type', 'composer');
                                fd.append('synchronous', 'true');
                                fd.append('files[]', blob, ${JSONObject.quote(fileName)});
                                return fd;
                            }
                            function buildUploadOpts() {
                                const uo = {
                                    method: 'POST',
                                    headers: hdrs,
                                    body: buildFormData(),
                                    credentials: 'include',
                                    referrerPolicy: 'strict-origin-when-cross-origin',
                                    signal: controller.signal
                                };
                                if (window.location.origin === 'https://linux.do') {
                                    uo.referrer = 'https://linux.do/';
                                }
                                return uo;
                            }
                            let resp = await fetch('https://linux.do/uploads.json', buildUploadOpts());
                            let text = await resp.text();
                            let cfMitigated = (resp && resp.headers && resp.headers.get('cf-mitigated')) || '';
                            if (!cfMitigated && (resp.status === 403 || resp.status === 422) && /csrf|invalid authenticity token|bad csrf/i.test(text)) {
                                window.__lindoCsrf = null;
                                if (window.LinDoJsBridge && window.LinDoJsBridge.onCsrfTokenUpdated) {
                                    window.LinDoJsBridge.onCsrfTokenUpdated('');
                                }
                                const freshCsrf = await refreshCsrfToken(true);
                                if (freshCsrf) {
                                    hdrs['X-CSRF-Token'] = freshCsrf;
                                    resp = await fetch('https://linux.do/uploads.json', buildUploadOpts());
                                    text = await resp.text();
                                    cfMitigated = (resp && resp.headers && resp.headers.get('cf-mitigated')) || '';
                                } else if (csrfLastMitigated || csrfLastStatus === 403 || csrfLastStatus === 503 || csrfLastStatus === 429) {
                                    reportUpload(csrfLastStatus || resp.status, csrfLastBody || text, csrfLastMitigated, csrfLastRetryAfter);
                                    return;
                                }
                            }
                            reportUpload(resp.status, text, cfMitigated, resp.headers.get('Retry-After'));
                        } catch (err) {
                            reportUpload(0, '', '');
                        } finally {
                            clearTimeout(timer);
                            if (window.__lindoActiveHttp) {
                                delete window.__lindoActiveHttp[reqKey];
                            }
                        }
                    })();
                """.trimIndent()

                liveWv.evaluateJavascript(jsCode, null)
                true
            }
            if (!launched) return null

            val response = withTimeoutOrNull(92_000L) {
                deferred.await()
            }
            if (response != null) {
                completedFromJs = true
            }
            val cm = runCatching { MainActivity.currentWebViewCookieManager() }.getOrNull()
            val latestCookies = runCatching { cm?.getCookie("https://linux.do") }.getOrNull().orEmpty()
            if (latestCookies.isNotBlank()) {
                CookieSentinel.syncFromAuthoritativeBrowserCookieString(latestCookies)
                lastObservedCookieSnapshot = latestCookies
                lastCookieFlushEpochMs = System.currentTimeMillis()
            }
            runCatching { cm?.flush() }
            if (response?.first == REBUILD_ABORTED_STATUS) return null
            return response
        } finally {
            pendingUploadPayloads.remove(reqId)
            pendingHttpCallbacks.remove(reqId)
            val targetWv = dispatchedWv
            if (!completedFromJs && targetWv != null) {
                runOnUiThread {
                    if (targetWv === apiWebView) {
                        runCatching {
                            targetWv.evaluateJavascript(
                                "if(window.__lindoCancelHttp)window.__lindoCancelHttp($reqIdQuoted);",
                                null
                            )
                        }
                    }
                }
            }
            webViewForegroundHttpSemaphore.release()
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
            println("LinDoAuth: handleIncomingAuthIntent received auth_redirect URI")
            val handled = UserApiKeyAuthManager.handleAuthRedirectUri(dataUri)
            // 清空 intent.data 防止旋转或重建重复消费一次性 OTP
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

    private suspend fun replaceAccountCookies(raw: String) = withContext(Dispatchers.Main) {
        passedWebSession = null
        clearTempPreVerifyCfBackup()
        PlatformSessionRecovery.forumConnection.reset()
        val cm = MainActivity.currentWebViewCookieManager()
        nukeAuthCookieVariantsInWebKit(cm)
        suspend fun set(origin: String, value: String) = suspendCancellableCoroutine<Unit> { continuation ->
            cm.setCookie(origin, value) { if (continuation.isActive) continuation.resume(Unit) }
        }
        for (host in listOf("linux.do", "connect.linux.do", "credit.linux.do", "cdk.linux.do", "hub.linux.do", "lottery.linux.do")) {
            val origin = "https://$host"
            val names = cm.getCookie(origin).orEmpty().split(';').map { it.trim().substringBefore('=') }.toSet() + setOf("_t", "_forum_session")
            for (name in names.filter { it.isNotBlank() && it !in CookieSentinel.cfTrustCookieNames }) {
                set(origin, "$name=; Max-Age=0; Path=/; Secure; HttpOnly")
                set(origin, "$name=; Max-Age=0; Domain=$host; Path=/; Secure; HttpOnly")
                set(origin, "$name=; Max-Age=0; Domain=.$host; Path=/; Secure; HttpOnly")
            }
        }
        raw.split(';').map { it.trim() }.filter { it.substringBefore('=') in setOf("_t", "_forum_session") }.forEach {
            val attr = if (it.startsWith("_t=")) {
                "Path=/; Max-Age=5184000; Secure; HttpOnly; SameSite=Lax"
            } else {
                "Path=/; Secure; HttpOnly; SameSite=Lax"
            }
            set("https://linux.do", "$it; $attr")
        }
        cm.flush()
        val expected = getCookieValue(raw, "_t").orEmpty()
        check(getCookieValue(cm.getCookie("https://linux.do"), "_t").orEmpty() == expected) { "Account cookie replacement failed" }
        check(rebuildApiWebView(reason = "account_changed", force = true)) { "Account transport did not become ready" }
    }

    private fun restoreSessionFromDisk() {
        runCatching {
            // 始终使用与系统 WebView 100% 原生一致的 User-Agent（不删改 "; wv"），
            // 确保与底层 Sec-CH-UA Client Hints 及 cf_clearance 签名完全吻合；
            // 若系统 Android System WebView 发生升级导致 UA 变化，立即异步清理绑定旧 UA 的失效 cf_clearance。
            val nativeUa = WebSettings.getDefaultUserAgent(this)
            val previousPersistedUa = prefs.getString("user_agent", null)
            UserApiKeyAuthManager.customUserAgent = nativeUa
            val uaUpgraded = !previousPersistedUa.isNullOrBlank() && previousPersistedUa != nativeUa
            if (uaUpgraded) {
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

            // 恢复跳转到系统浏览器前生成的 RSA 私钥与 nonce
            val savedPendingPrivKey = prefs.getString("pending_rsa_priv_b64", null)
            val savedPendingNonce = prefs.getString("pending_rsa_nonce", null)
            UserApiKeyAuthManager.restorePendingPrivateKeyBase64(savedPendingPrivKey, savedPendingNonce, prefs.getLong("pending_rsa_created_at", 0L))

            // 恢复用户的阅读密度/字号、深色模式、动效与主题色偏好（默认官方黑白黄，标准字号默认 0.92f）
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
            // 移动端默认对半分栏：分隔线与折叠屏铰链对齐，仍可拖拽调整
            UserApiKeyAuthManager.uiSplitFraction = prefs.getFloat("ui_split_fraction", 0.5f).coerceIn(0.28f, 0.62f)
            UserApiKeyAuthManager.uiWideSplitEnabled = prefs.getBoolean("ui_wide_split", true)
            LinuxDoRepository.restoreReadTopics(prefs.getString("read_topic_posts", null))
            do_.linux.lindo.core.network.DiscourseSessionBootstrap.restoreCachedPluginUrl(
                prefs.getString("discourse_fp_plugin_url", null)
            )

            val savedApiKey = prefs.getString("api_key", null)
            val username = prefs.getString("username", null)
            val displayName = prefs.getString("display_name", null)
            val avatarTemplate = prefs.getString("avatar_template", null)
            val trustLevel = prefs.getInt("trust_level", 1)
            val userId = prefs.getInt("user_id", 0)
            val userTitle = prefs.getString("user_title", null)

            // 彻底过滤掉旧版假占位符 linuxdo_user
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

            val cookieManager = MainActivity.currentWebViewCookieManager()
            cookieManager.setAcceptCookie(true)
            if (uaUpgraded) {
                clearTempPreVerifyCfBackup()
                LinDoDiagnosticLogger.info(
                    DiagnosticCategory.AUTH,
                    "WebViewUaUpgrade",
                    "System WebView UA updated; purging stale UA-bound CF cookies"
                )
                activityScope.launch {
                    runCatching { purgeCfCookiesInWebKit(cookieManager, saveTempBackup = false) }
                }
            }
            // 始终以原生 Chromium WebKit SQLite CookieJar 为权威源（原生保留真实过期时间与 SameSite/HttpOnly 属性）；
            // 若上次因 403 预删 cf_clearance 打开验证窗期间被系统/用户强杀导致 WebKit 无票，且一次性临时备份未过期，兜底恢复一次并立即清除备份标记。
            var webKitCookies = cookieManager.getCookie("https://linux.do").orEmpty()
            if (!uaUpgraded && !hasCookieNamed(webKitCookies, "cf_clearance")) {
                if (consumeAndRestoreTempPreVerifyCfBackupSync(cookieManager)) {
                    webKitCookies = cookieManager.getCookie("https://linux.do").orEmpty()
                }
            }
            val savedCookies = prefs.getString("raw_cookies", "").orEmpty()
            // Seed the account in memory even when Chromium currently returns only analytics/CF cookies.
            // The request bridge awaits CookieManager.setCookie before sending the first request.
            val authoritativeCookies = do_.linux.lindo.core.network.sessionCookiesForRestore(webKitCookies, savedCookies)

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

    private suspend fun nukeAuthCookieVariantsInWebKit(cookieManager: CookieManager) =
        withContext(Dispatchers.Main) {
            suspend fun expire(origin: String, cookieStr: String) = withTimeoutOrNull(3_000L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    cookieManager.setCookie(origin, cookieStr) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
            val authNames = listOf("_t", "_forum_session", "authentication_data", "_rt")
            for (origin in listOf("https://linux.do", "https://www.linux.do")) {
                for (name in authNames) {
                    expire(origin, "$name=; Max-Age=0; Path=/; Secure; HttpOnly")
                    expire(origin, "$name=; Max-Age=0; Path=/; Secure")
                    expire(origin, "$name=; Max-Age=0; Domain=linux.do; Path=/; Secure; HttpOnly")
                    expire(origin, "$name=; Max-Age=0; Domain=.linux.do; Path=/; Secure; HttpOnly")
                    expire(origin, "$name=; Max-Age=0; Domain=.linux.do; Path=/; Secure")
                }
            }
            cookieManager.flush()
        }

    private suspend fun ensureAuthCookiesInWebKit(cookieManager: CookieManager): String =
        withContext(cookieIoDispatcher) {
            // 始终在专用 LindoCookieIo HandlerThread 上操作 CookieManager（零主线程 Binder/SQLite 竞争），
            // 并保持 Chromium CookieManager 原生管理 cf_clearance / __cf_bm / _cfuvid（保留真实 Partitioned / Expires 属性），严禁手动删改或合成重插。
            suspend fun setCanonicalHostCookie(value: String) = kotlinx.coroutines.withTimeout(5_000L) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    cookieManager.setCookie("https://linux.do", value) { accepted ->
                        if (continuation.isActive) {
                            if (accepted) continuation.resume(Unit)
                            else continuation.resumeWith(Result.failure(IllegalStateException("Session cookie restore failed")))
                        }
                    }
                }
            }
            val latestCookies = cookieManager.getCookie("https://linux.do").orEmpty()
            val tValues = getAllCookieValues(latestCookies, "_t").filter { it != "demo_session_token" }

            // 1. 未登录 / 已过期状态下若 Chromium CookieManager 仍残留失效 _t，立即彻底清除，杜绝回流至 CookieSentinel 造成无限「登录已过期」
            if (!UserApiKeyAuthManager.isAuthorized()) {
                if (tValues.isNotEmpty()) {
                    nukeAuthCookieVariantsInWebKit(cookieManager)
                    return@withContext cookieManager.getCookie("https://linux.do").orEmpty()
                }
                return@withContext latestCookies
            }

            // 2. 正常单条 _t 快路径（零额外写开销）
            if (tValues.size == 1) {
                return@withContext latestCookies
            }

            // 3. 检测到多条重复 _t（如旧 Domain=.linux.do 与新 Host-Only linux.do 并存）：清除全部变体并仅重写入唯一胜出的 Host-Only _t！
            if (tValues.size > 1) {
                LinDoDiagnosticLogger.warn(
                    DiagnosticCategory.AUTH,
                    "CookieSweep",
                    "Collapsed ${tValues.size} duplicate _t variants in Chromium CookieManager"
                )
                val winning = CookieSentinel.resolveWinningCookies(targetHost = "linux.do")
                val winnerT = winning["_t"]?.value?.takeIf { it in tValues } ?: tValues.last()
                val fsValues = getAllCookieValues(latestCookies, "_forum_session")
                val winnerFs = winning["_forum_session"]?.value?.takeIf { it in fsValues } ?: fsValues.lastOrNull()
                val rtValues = getAllCookieValues(latestCookies, "_rt")
                val winnerRt = winning["_rt"]?.value?.takeIf { it in rtValues } ?: rtValues.lastOrNull()
                nukeAuthCookieVariantsInWebKit(cookieManager)
                setCanonicalHostCookie("_t=$winnerT; Path=/; Max-Age=5184000; Secure; HttpOnly; SameSite=Lax")
                if (!winnerFs.isNullOrBlank()) {
                    setCanonicalHostCookie("_forum_session=$winnerFs; Path=/; Secure; HttpOnly; SameSite=Lax")
                }
                if (!winnerRt.isNullOrBlank()) {
                    setCanonicalHostCookie("_rt=$winnerRt; Path=/; Secure; HttpOnly; SameSite=Lax")
                }
                cookieManager.flush()
                return@withContext cookieManager.getCookie("https://linux.do").orEmpty()
            }

            // 4. 已登录但 WebKit 意外丢失 _t：从加密持久化快照恢复规范 Host-Only _t
            val winning = CookieSentinel.resolveWinningCookies(targetHost = "linux.do")
            val savedT = winning["_t"]?.value?.takeIf { it.isNotBlank() && it != "demo_session_token" }
                ?: return@withContext latestCookies
            setCanonicalHostCookie("_t=$savedT; Path=/; Max-Age=5184000; Secure; HttpOnly; SameSite=Lax")
            winning["_forum_session"]?.value?.takeIf { it.isNotBlank() }?.let { fs ->
                setCanonicalHostCookie("_forum_session=$fs; Path=/; Secure; HttpOnly; SameSite=Lax")
            }
            if (!hasCookieNamed(latestCookies, "_rt")) {
                winning["_rt"]?.value?.takeIf { it.isNotBlank() }?.let { rt ->
                    setCanonicalHostCookie("_rt=$rt; Path=/; Secure; HttpOnly; SameSite=Lax")
                }
            }
            cookieManager.flush()
            val restored = cookieManager.getCookie("https://linux.do").orEmpty()
            check(hasCookieNamed(restored, "_t")) { "Session cookie is not ready" }
            restored
        }

    private fun persistSessionToDisk() {
        runCatching {
            val cookieManager = MainActivity.currentWebViewCookieManager()
            cookieManager.flush()
            // Persist the latest browser snapshot without rewriting persistent cookies as session-only cookies.
            val latestWebKitCookies = cookieManager.getCookie("https://linux.do").orEmpty()
            if (latestWebKitCookies.isNotBlank()) {
                CookieSentinel.syncFromAuthoritativeBrowserCookieString(latestWebKitCookies)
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
            val manager = MainActivity.currentWebViewCookieManager()
            manager.setAcceptCookie(true)
            suspend fun set(value: String) = suspendCancellableCoroutine<Unit> { continuation ->
                manager.setCookie("https://linux.do/", value) {
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
            val accepted = mutableListOf<String>()
            for (index in 0 until entries.length()) {
                val cookie = entries.getJSONObject(index)
                if (cookie.optString("domain").removePrefix(".") != "linux.do") continue
                if (cookie.has("expirationDate") && cookie.optDouble("expirationDate") * 1000 < System.currentTimeMillis()) continue
                val name = cookie.optString("name")
                val value = cookie.optString("value")
                if (name.isBlank() || value.isBlank() || name.any { it in "\r\n;=" } || value.any { it in "\r\n;" }) continue
                set("$name=; Max-Age=0; Path=/; Secure")
                set("$name=; Max-Age=0; Domain=.linux.do; Path=/; Secure")
                val domain = if (cookie.optBoolean("hostOnly", true)) "" else "; Domain=.linux.do"
                val httpOnly = if (cookie.optBoolean("httpOnly")) "; HttpOnly" else ""
                set("$name=$value; Path=/${domain}; Secure$httpOnly")
                accepted += "$name=$value"
            }
            manager.flush()
            CookieSentinel.clear()
            CookieSentinel.ingestRawCookieString(accepted.joinToString("; "))
            prefs.edit().putString("raw_cookies", accepted.joinToString("; ")).apply()
            rebuildApiWebView(reason = "debug_cookie_import", force = true)
            withContext(Dispatchers.IO) { LinuxDoRepository.fetchCurrentUserProfile() }
            persistSessionToDisk()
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

    private fun saveTempPreVerifyCfBackupSync(cookieManager: CookieManager) {
        runCatching {
            val raw = cookieManager.getCookie("https://linux.do").orEmpty()
            val curCf = getCookieValue(raw, "cf_clearance")?.trim()?.takeIf { it.isNotEmpty() } ?: return
            if (curCf == unconfirmedRestoredTempCf) return
            val specs = snapshotRawCfCookieSpecs(cookieManager)
            val matchingSpec = specs.lastOrNull { rawSpec ->
                val pair = rawSpec.substringBefore(';').trim()
                pair.substringBefore('=').trim() == "cf_clearance" &&
                    pair.substringAfter('=', "").trim() == curCf
            } ?: "cf_clearance=$curCf; Domain=.linux.do; Path=/; Secure; HttpOnly; SameSite=None; Partitioned"
            prefs.edit()
                .putString("pre_verify_temp_cf_value", curCf)
                .putString("pre_verify_temp_cf_spec", matchingSpec)
                .putLong("pre_verify_temp_cf_saved_at_ms", System.currentTimeMillis())
                .commit()
        }
    }

    private fun consumeAndRestoreTempPreVerifyCfBackupSync(cookieManager: CookieManager): Boolean {
        return runCatching {
            val savedCf = prefs.getString("pre_verify_temp_cf_value", null)?.trim().orEmpty()
            val savedSpec = prefs.getString("pre_verify_temp_cf_spec", null)?.trim().orEmpty()
            val savedAtMs = prefs.getLong("pre_verify_temp_cf_saved_at_ms", 0L)
            clearTempPreVerifyCfBackup()
            if (savedCf.isEmpty() || savedAtMs <= 0L) return false
            val ageMs = System.currentTimeMillis() - savedAtMs
            if (ageMs !in 0L..(2L * 3600_000L)) return false
            val specToApply = savedSpec.ifEmpty {
                "cf_clearance=$savedCf; Domain=.linux.do; Path=/; Secure; HttpOnly; SameSite=None; Partitioned"
            }
            // Dispatch setCookie onto dedicated LindoCookieIo HandlerThread so ValueCallback runs immediately
            // (~1-3ms) without deadlocking Looper.getMainLooper() during cold-start onCreate!
            if (android.os.Looper.myLooper() == cookieIoThread.looper) {
                cookieManager.setCookie("https://linux.do", specToApply)
                runCatching { cookieManager.flush() }
            } else {
                val latch = java.util.concurrent.CountDownLatch(1)
                cookieIoHandler.post {
                    runCatching {
                        cookieManager.setCookie("https://linux.do", specToApply) {
                            runCatching { cookieManager.flush() }
                            latch.countDown()
                        }
                    }.onFailure { latch.countDown() }
                }
                latch.await(1_500L, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            unconfirmedRestoredTempCf = savedCf
            CfClearanceAuthority.confirmHealthy(savedCf)
            LinDoDiagnosticLogger.info(
                DiagnosticCategory.AUTH,
                "CfBackupRestore",
                "Restored one-shot temporary pre-verify cf_clearance backup on cold start (age=${ageMs / 1000}s)"
            )
            true
        }.getOrDefault(false)
    }

    internal suspend fun purgeCfCookiesInWebKit(
        cookieManager: CookieManager,
        saveTempBackup: Boolean = true
    ) =
        withContext(cookieIoDispatcher) {
            if (saveTempBackup) {
                saveTempPreVerifyCfBackupSync(cookieManager)
            }
            val cfCookieNames = do_.linux.lindo.core.network.ManualForceRefreshPolicy.CF_PURGEABLE_COOKIE_NAMES
            val jobs = ArrayList<Pair<String, String>>(32)
            for (origin in listOf("https://linux.do", "https://www.linux.do")) {
                for (name in cfCookieNames) {
                    jobs += origin to "$name=; Max-Age=0; Path=/; Secure; HttpOnly"
                    jobs += origin to "$name=; Max-Age=0; Path=/; Secure"
                    jobs += origin to "$name=; Max-Age=0; Path=/; Secure; HttpOnly; SameSite=None; Partitioned"
                    jobs += origin to "$name=; Max-Age=0; Path=/; Secure; SameSite=None; Partitioned"
                    jobs += origin to "$name=; Max-Age=0; Domain=linux.do; Path=/; Secure; HttpOnly"
                    jobs += origin to "$name=; Max-Age=0; Domain=.linux.do; Path=/; Secure; HttpOnly"
                    jobs += origin to "$name=; Max-Age=0; Domain=.linux.do; Path=/; Secure"
                    jobs += origin to "$name=; Max-Age=0; Domain=.linux.do; Path=/; Secure; HttpOnly; SameSite=None; Partitioned"
                    jobs += origin to "$name=; Max-Age=0; Domain=.linux.do; Path=/; Secure; SameSite=None; Partitioned"
                }
            }
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.GET_COOKIE_INFO)) {
                val infos = runCatching {
                    androidx.webkit.CookieManagerCompat.getCookieInfo(cookieManager, "https://linux.do")
                }.getOrDefault(emptyList())
                for (rawSetCookie in infos) {
                    val firstPart = rawSetCookie.substringBefore(';').trim()
                    val cName = firstPart.substringBefore('=').trim()
                    if (cName in cfCookieNames) {
                        val attrs = rawSetCookie.substringAfter(';', "").trim()
                        jobs += "https://linux.do" to do_.linux.lindo.core.network.ManualForceRefreshPolicy.buildExpiredSetCookieSpec(
                            cookieName = cName,
                            rawAttrs = attrs
                        )
                    }
                }
            }
            if (jobs.isNotEmpty()) {
                withTimeoutOrNull(2_500L) {
                    suspendCancellableCoroutine<Unit> { cont ->
                        val remaining = java.util.concurrent.atomic.AtomicInteger(jobs.size)
                        for ((origin, spec) in jobs) {
                            cookieManager.setCookie(origin, spec) {
                                if (remaining.decrementAndGet() == 0 && cont.isActive) {
                                    cont.resume(Unit)
                                }
                            }
                        }
                    }
                }
            }
            runCatching { cookieManager.flush() }
            CookieSentinel.purgeCfCookiesOnly(domain = "linux.do")
            CfClearanceAuthority.clearIncumbent()
        }

    internal fun snapshotRawCfCookieSpecs(cookieManager: CookieManager): List<String> {
        if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.GET_COOKIE_INFO)) {
            return emptyList()
        }
        return runCatching {
            androidx.webkit.CookieManagerCompat.getCookieInfo(cookieManager, "https://linux.do")
                .filter { raw ->
                    raw.substringBefore(';').substringBefore('=').trim() == "cf_clearance"
                }
        }.getOrDefault(emptyList())
    }

    internal suspend fun restoreBackupCfClearanceInWebKit(
        cookieManager: CookieManager,
        backupCf: String?,
        backupWasChallenged: Boolean = false,
        rawCookieSpecs: List<String> = emptyList()
    ) {
        val clean = backupCf?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (backupWasChallenged || CfClearanceAuthority.isChallenged(clean)) return
        withContext(cookieIoDispatcher) {
            val current = runCatching { getCookieValue(cookieManager.getCookie("https://linux.do").orEmpty(), "cf_clearance") }.getOrNull()
            if (current.isNullOrBlank()) {
                val matchingSpec = rawCookieSpecs.lastOrNull { raw ->
                    val pair = raw.substringBefore(';').trim()
                    pair.substringBefore('=').trim() == "cf_clearance" &&
                        pair.substringAfter('=', "").trim() == clean
                } ?: "cf_clearance=$clean; Domain=.linux.do; Path=/; Secure; HttpOnly; SameSite=None; Partitioned"
                withTimeoutOrNull(1_500L) {
                    suspendCancellableCoroutine<Unit> { cont ->
                        cookieManager.setCookie("https://linux.do", matchingSpec) {
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                }
                runCatching { cookieManager.flush() }
            }
            CfClearanceAuthority.confirmHealthy(clean)
            CookieSentinel.ingestRawCookieString("cf_clearance=$clean", domain = "linux.do", hostOnly = false)
        }
    }

    private suspend fun handleNetworkRestoreRecycle() {
        do_.linux.lindo.ech.EchGatewayManager.awaitReconcileAndProxyReady()
        val routeFlipped = do_.linux.lindo.ech.EchGatewayManager.consumeRouteStackFlip()
        pendingVpnRouteFlipped = false
        if (routeFlipped) {
            discardHandoffVerifyWebView()
            pendingTransportRecycleOnNextUse = true
        }
        ensureHealthyApiWebView(forceCheck = false)
        withContext(Dispatchers.Main) {
            UserApiKeyAuthManager.notifyNetworkRestored()
        }
    }

    private fun dispatchNetworkRestoreRecycle() {
        do_.linux.lindo.ech.EchGatewayManager.refreshStatusAsync()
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
                val effectiveSig = do_.linux.lindo.core.network.NetworkPolicyEngine.normalizeEffectiveNetworkSignature(rawSig)
                val physNow = do_.linux.lindo.core.network.NetworkPolicyEngine.extractPhysicalTransportSet(rawSig)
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
                // VPN 活跃且 tun 接口与 DNS 不变时：
                // 1) 三星 77ms 内的 wifi,vpn <-> cell,vpn 瞬态抖动不立即触发切网；
                // 2) 若物理承载真正发生持续迁移（如走出门从 Wi-Fi 切换到 5G 并保持 >= 2.0s），执行无感连接池回收与票据轮换放行！
                if (!wasInterrupted && effectiveSig == lastCommittedEffectiveNetSig) {
                    if (physNow.isNotEmpty() &&
                        lastCommittedPhysicalTransports.isNotEmpty() &&
                        physNow != lastCommittedPhysicalTransports
                    ) {
                        physicalUplinkDebounceJob?.cancel()
                        physicalUplinkDebounceJob = activityScope.launch {
                            delay(2_000L)
                            val settledRaw = activeTransportSignature
                            val settledPhys = do_.linux.lindo.core.network.NetworkPolicyEngine.extractPhysicalTransportSet(settledRaw)
                            if (settledPhys.isEmpty() || settledPhys == lastCommittedPhysicalTransports) return@launch
                            val prevPhys = lastCommittedPhysicalTransports
                            lastCommittedPhysicalTransports = settledPhys
                            discardHandoffVerifyWebView()
                            pendingTransportRecycleOnNextUse = true
                            do_.linux.lindo.core.network.NetworkPolicyEngine.resetOnNetworkChange()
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
                    val settledEffective = do_.linux.lindo.core.network.NetworkPolicyEngine.normalizeEffectiveNetworkSignature(settledRaw)
                    if (!wasInterrupted && settledEffective == lastCommittedEffectiveNetSig) return@launch
                    val prevSig = lastCommittedEffectiveNetSig.ifBlank { "none" }
                    lastCommittedEffectiveNetSig = settledEffective
                    lastCommittedPhysicalTransports = do_.linux.lindo.core.network.NetworkPolicyEngine.extractPhysicalTransportSet(settledRaw)
                    if (prevSig != "none" && prevSig.contains("vpn") != settledEffective.contains("vpn")) {
                        pendingVpnRouteFlipped = true
                    }
                    do_.linux.lindo.core.network.NetworkPolicyEngine.resetOnNetworkChange()
                    PlatformSessionRecovery.forumConnection.clearIfNotChecking()
                    val healthLine = do_.linux.lindo.core.network.NetworkPolicyEngine.buildHealthSnapshot(
                        profileName = activeWebViewProfileName,
                        webViewGeneration = apiWebViewGeneration.toInt(),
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
                val effectiveSig = do_.linux.lindo.core.network.NetworkPolicyEngine.normalizeEffectiveNetworkSignature(rawSig)
                activeTransportSignature = rawSig
                if (lastCommittedEffectiveNetSig.isNotEmpty() && effectiveSig != lastCommittedEffectiveNetSig) {
                    networkChangeDebounceJob?.cancel()
                    networkChangeDebounceJob = activityScope.launch {
                        delay(400L)
                        val settledRaw = activeTransportSignature.ifBlank { rawSig }
                        val settledEffective = do_.linux.lindo.core.network.NetworkPolicyEngine.normalizeEffectiveNetworkSignature(settledRaw)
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
            lastCommittedEffectiveNetSig = do_.linux.lindo.core.network.NetworkPolicyEngine.normalizeEffectiveNetworkSignature(activeTransportSignature)
            lastCommittedPhysicalTransports = do_.linux.lindo.core.network.NetworkPolicyEngine.extractPhysicalTransportSet(activeTransportSignature)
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
        takeHandoffVerifyWebView()?.let { runCatching { releaseNativeWebView(it) } }
        pauseWebViewJob?.cancel()
        pauseWebViewJob = null
        activityScope.cancel()
        pendingMediaPickCallback = null
        pendingMultiMediaPickCallback = null
        pendingQrImageCallback = null
        pendingWebFileChooserCallback?.onReceiveValue(null)
        pendingWebFileChooserCallback = null
        pendingUploadPayloads.clear()
        pendingHttpCallbacks.values.forEach { it.cancel() }
        pendingHttpCallbacks.clear()
        pendingHttpMeta.clear()
        pendingBinaryCallbacks.values.forEach { it.cancel() }
        pendingBinaryCallbacks.clear()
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
            UserApiKeyAuthManager.webViewConnectHtmlFetcher = null
            PlatformMediaPicker.launchPicker = null
            PlatformMediaPicker.webViewBinaryUploadExecutor = null
            PlatformMediaPicker.webViewUploadExecutor = null
            PlatformWebLoginHost.webLoginRenderer = null
            PlatformQrScanner.scannerContent = null
            PlatformQrScanner.pickImageAndDecodeQr = null
            UserApiKeyAuthManager.onRequestClearancePrewarm = null
            do_.linux.lindo.ui.PlatformSessionRecovery.verifySession = null
            PlatformSessionRecovery.checkForumConnection = null
            PlatformSessionRecovery.forumConnection.reset()
            do_.linux.lindo.ui.PlatformSessionRecovery.onExpandVerifyPill = null
        }
        apiWebView?.let { releaseNativeWebView(it) }
        apiWebView = null
        apiWebViewHost?.let { host ->
            (host.parent as? ViewGroup)?.removeView(host)
        }
        apiWebViewHost = null
        silentVerifyHost?.let { host ->
            (host.parent as? ViewGroup)?.removeView(host)
        }
        silentVerifyHost = null
        connectProbeHost?.let { host ->
            (host.parent as? ViewGroup)?.removeView(host)
        }
        connectProbeHost = null
        iconManager.flushPendingOnBackground(isChangingConfigurations)
        super.onDestroy()
    }

    private fun abortPendingHttpRequests(
        tag: String,
        extraInfo: String = "",
        predicate: (PendingHttpMeta) -> Boolean
    ): Int {
        val toAbort = mutableListOf<String>()
        for ((reqId, meta) in pendingHttpMeta.entries) {
            if (predicate(meta)) {
                toAbort += reqId
            }
        }
        if (toAbort.isEmpty()) return 0
        val nowWall = System.currentTimeMillis()
        var aborted = 0
        val wv = apiWebView
        for (reqId in toAbort) {
            val meta = pendingHttpMeta.remove(reqId)
            val deferred = pendingHttpCallbacks.remove(reqId)
            if (deferred != null && !deferred.isCompleted) {
                val ageMs = meta?.let { (nowWall - it.createdAtWallMs).coerceAtLeast(0L) } ?: 0L
                val diag = buildString {
                    append("[BRIDGE_DIAG:")
                    append(tag)
                    append("] wallAge=")
                    append(ageMs)
                    append("ms")
                    if (extraInfo.isNotBlank()) {
                        append(' ')
                        append(extraInfo)
                    }
                }
                if (deferred.complete(0 to diag)) {
                    aborted++
                }
                if (wv != null) {
                    val quoted = JSONObject.quote(reqId)
                    runOnUiThread {
                        if (wv === apiWebView) {
                            runCatching {
                                wv.evaluateJavascript("if(window.__lindoCancelHttp)window.__lindoCancelHttp($quoted);", null)
                            }
                        }
                    }
                }
            }
        }
        return aborted
    }

    override fun onResume() {
        super.onResume()
        tryResumePendingApkInstall()
        pauseWebViewJob?.cancel()
        pauseWebViewJob = null
        val pausedAt = lastPausedAtEpochMs
        lastPausedAtEpochMs = 0L
        UserPresenceService.setAppForeground(true)
        do_.linux.lindo.ech.EchGatewayManager.refreshStatusAsync()
        requestHighRefreshRateDisplay()
        runCatching {
            apiWebView?.onResume()
            apiWebView?.resumeTimers()
        }
        val pausedMs = if (pausedAt > 0L) (System.currentTimeMillis() - pausedAt).coerceAtLeast(0L) else 0L
        var reapedStale = 0
        if (pausedMs >= 60_000L) {
            // 休眠满 60s（如通勤切网解锁）：清理休眠前暂存的旧网络 WebView 与挂起验证窗，杜绝拿着旧网络态反复卡盾
            discardHandoffVerifyWebView()
            do_.linux.lindo.ui.PlatformSessionRecovery.dismissStaleVerifyModalOnLongResume?.invoke()
        }
        if (pausedMs >= 15_000L) {
            val nowWall = System.currentTimeMillis()
            reapedStale = abortPendingHttpRequests(
                tag = "stale_after_pause",
                extraInfo = "pausedMs=${pausedMs}ms"
            ) { meta ->
                val ageMs = nowWall - meta.createdAtWallMs
                val maxAge = if (meta.isRead || meta.isBackground) 12_000L else 20_000L
                ageMs >= maxAge
            }
        }
        if (pausedMs >= 5_000L || reapedStale > 0) {
            LinDoDiagnosticLogger.info(
                DiagnosticCategory.SYSTEM,
                "Lifecycle",
                "App resumed after ${pausedMs / 1000L}s (reapedStale=$reapedStale, pendingHttp=${pendingHttpCallbacks.size}, net=${activeTransportSignature.ifBlank { "none" }}, gen=$apiWebViewGeneration)"
            )
        }
        if (pausedMs >= 300_000L) {
            // 深度休眠满 5 分钟：标记在下次发请求前内存级无损刷新常驻 apiWebView（保留 CookieManager 全部票据），防止复用僵尸连接超时
            pendingTransportRecycleOnNextUse = true
        }
        if (pausedMs >= 60_000L) {
            activityScope.launch {
                ensureHealthyApiWebView(forceCheck = false)
                runOnCookieIo {
                    runCatching { ensureAuthCookiesInWebKit(MainActivity.currentWebViewCookieManager()) }
                }
            }
        }
        val hadPendingInteractive = do_.linux.lindo.core.network.NetworkPolicyEngine.consumePendingInteractiveVerify()
        // 空闲临期（>= 10.5h）无感静默续期：即使当前票据仍“健康”也强制换新
        if (do_.linux.lindo.core.network.NetworkPolicyEngine.shouldTriggerNearExpirySilentRefresh(
                ageSecs = CfClearanceAuthority.ageSecs(),
                activeFgRequests = LinuxDoRepository.inFlightForegroundCount(),
                isVerifying = NetworkRecoveryPolicy.verifying
            )
        ) {
            scheduleSilentChallengePrewarmIfNeeded(delayMs = 2_000L, reason = "near_expiry")
        } else if (hadPendingInteractive) {
            scheduleSilentChallengePrewarmIfNeeded(delayMs = 450L, reason = "resume_pending_interactive")
        } else if (pausedMs >= 5_000L && UserApiKeyAuthManager.isAuthorized()) {
            scheduleSilentChallengePrewarmIfNeeded(delayMs = 1_200L, reason = "resume")
        }
    }

    override fun onPause() {
        lastPausedAtEpochMs = System.currentTimeMillis()
        val firstPoppedBatch = ScreenTrackEngine.flushCurrentTopic()
        UserPresenceService.setAppForeground(false)
        runCatching {
            do_.linux.lindo.core.compose.LocalComposerDrafts.flushPendingPersist()
            currentWebViewCookieManager().flush()
            mirrorActiveCookiesToDefaultProfile()
            persistSessionToDisk()
        }
        // 切后台前主动释放仍在途的后台轮询/草稿及图片二进制拉取，杜绝 WebView 冻结后占死并发槽位
        abortPendingHttpRequests(tag = "app_paused") { meta -> meta.isBackground && meta.isRead }
        if (pendingBinaryCallbacks.isNotEmpty()) {
            val wv = apiWebView
            val binIds = pendingBinaryCallbacks.keys.toList()
            for (binId in binIds) {
                pendingBinaryCallbacks.remove(binId)?.complete(Triple(0, "", ""))
                if (wv != null) {
                    val q = JSONObject.quote(binId)
                    runCatching { wv.evaluateJavascript("if(window.__lindoCancelBinary)window.__lindoCancelBinary($q);", null) }
                }
            }
        }
        val hasTimingFlush = firstPoppedBatch != null || ScreenTrackEngine.hasPendingWork()
        pauseWebViewJob?.cancel()
        if (hasTimingFlush && UserApiKeyAuthManager.isAuthorized() && apiWebView != null) {
            pauseWebViewJob = activityScope.launch {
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
                        runCatching { apiWebView?.onPause() }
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
            runCatching { apiWebView?.onPause() }
        }
        super.onPause()
    }

    override fun onStop() {
        abortPendingHttpRequests(tag = "app_paused") { meta -> meta.isBackground }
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
                do_.linux.lindo.core.network.NetworkPolicyEngine.noteUserTyping()
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

/**
 * 在 `/session/otp/<token>` 页面自动提交 Discourse OTP POST 确认表单以立即完成会话兑换
 */
private val AUTO_SUBMIT_OTP_FORM_JS = """
    (function() {
        try {
            if (window.location.pathname.indexOf('/session/otp/') === 0) {
                var form = document.querySelector('form[action*="/session/otp/"]')
                    || document.querySelector('form[method="post"]')
                    || document.querySelector('form');
                if (form && !window.__lindoOtpSubmitted) {
                    window.__lindoOtpSubmitted = true;
                    var btn = form.querySelector('input[type="submit"], button[type="submit"], .btn-primary, button');
                    if (btn) {
                        btn.click();
                    } else {
                        form.submit();
                    }
                }
            }
        } catch (e) {}
    })();
""".trimIndent()

internal fun buildVerificationCompactFrameJs(isDark: Boolean): String {
    val bg = if (isDark) "#1A1E28" else "#FFFFFF"
    return """
        (function() {
          try {
            var emitConsole = (typeof console !== 'undefined' && console.debug) ? console.debug.bind(console) : function() {};
            var signalWidgetDom = function() {
              window.__lindoTurnstileWidgetDom = true;
              if (!window.__lindoCfWidgetDomNotified) {
                window.__lindoCfWidgetDomNotified = true;
                try { emitConsole('__lindo_cf_widget_dom__'); } catch (_) {}
              }
            };
            var signalInteractiveBegin = function() {
              window.__lindoTurnstileInteractiveBegin = true;
              window.__lindoTurnstileWidgetDom = true;
              if (!window.__lindoCfInteractiveNotified) {
                window.__lindoCfInteractiveNotified = true;
                try { emitConsole('__lindo_cf_interactive_begin__'); } catch (_) {}
              }
            };
            var isTurnstileInteractiveMessage = function(d) {
              if (!d) return false;
              if (typeof d === 'object') {
                return d.source === 'cloudflare-challenge' &&
                  (d.event === 'interactiveBegin' || d.event === 'interactiveTimeout');
              }
              if (typeof d === 'string') {
                var t = d.trim();
                if (t === 'interactiveBegin' || t === 'interactive-begin' || t === 'interactiveTimeout') {
                  return true;
                }
                if (t.charAt(0) === '{') {
                  try {
                    var obj = JSON.parse(t);
                    return !!(obj && obj.source === 'cloudflare-challenge' &&
                      (obj.event === 'interactiveBegin' || obj.event === 'interactiveTimeout'));
                  } catch (_) {}
                }
              }
              return false;
            };
            var checkChallengeDom = function() {
              try {
                if (document.querySelector('#challenge-stage, .cf-turnstile, #turnstile-wrapper, iframe[src*="challenges.cloudflare.com"]')) {
                  signalWidgetDom();
                  return true;
                }
              } catch (_) {}
              return false;
            };
            if (!window.__lindoTurnstileInteractiveHook) {
              window.__lindoTurnstileInteractiveHook = true;
              window.__lindoTurnstileInteractiveBegin = false;
              window.__lindoTurnstileWidgetDom = false;
              window.addEventListener('message', function(ev) {
                try {
                  if (isTurnstileInteractiveMessage(ev && ev.data)) {
                    signalInteractiveBegin();
                  }
                } catch (_) {}
              }, true);
              if (!checkChallengeDom() && typeof MutationObserver !== 'undefined') {
                var attachMo = function() {
                  if (checkChallengeDom() || !document.documentElement) return;
                  var mo = new MutationObserver(function() {
                    if (checkChallengeDom()) {
                      try { mo.disconnect(); } catch (_) {}
                    }
                  });
                  mo.observe(document.documentElement, { childList: true, subtree: true });
                };
                if (document.documentElement) {
                  attachMo();
                } else {
                  document.addEventListener('DOMContentLoaded', attachMo, { once: true });
                }
              }
            } else {
              checkChallengeDom();
            }
            if (!window.__lindoCompactVerifyMaskInstalled) {
              window.__lindoCompactVerifyMaskInstalled = true;
              var notifyUnloading = function() {
                try {
                  if (location.origin === 'https://linux.do' && location.pathname.indexOf('/challenge') === 0) {
                    emitConsole('__lindo_cf_unloading__');
                  }
                } catch (_) {}
              };
              window.addEventListener('beforeunload', notifyUnloading, true);
              window.addEventListener('pagehide', notifyUnloading, true);
            }
            var styleId = '__lindo_cf_theme_bg';
            if ((document.head || document.body) && !document.getElementById(styleId)) {
              var st = document.createElement('style');
              st.id = styleId;
              st.textContent = 'html, body { background: $bg !important; overflow-x: hidden !important; } #d-splash { opacity: 0 !important; pointer-events: none !important; }';
              (document.head || document.documentElement).appendChild(st);
            }
          } catch (e) {}
        })();
    """.trimIndent()
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun AndroidWebLoginModal(
    initialUrl: String,
    onDismiss: () -> Unit,
    onLoginSuccess: () -> Unit,
    onLaunchFileChooser: ((ValueCallback<Array<Uri>>?, WebChromeClient.FileChooserParams?) -> Boolean)? = null,
    openedClearance: String? = null,
    openedClearanceWasChallenged: Boolean = false,
    openedRawCfSpecs: List<String> = emptyList(),
    openedAllClearances: Set<String> = emptySet(),
    forceRefresh: Boolean = false,
    sessionNonce: Long = 0L,
    onHandoffMetadataResolved: ((HandoffVerifyMetadata) -> Unit)? = null,
    onRecordProbedFailedClearance: ((String) -> Unit)? = null
) {
    val purpose = remember(initialUrl, sessionNonce) { do_.linux.lindo.core.network.webPagePurpose(initialUrl) }
    val isVerificationFlow = purpose == do_.linux.lindo.core.network.WebPagePurpose.VERIFICATION
    val isLoginFlow = purpose == do_.linux.lindo.core.network.WebPagePurpose.LOGIN
    val isConnectAutoExtractFlow = remember(initialUrl, sessionNonce) {
        initialUrl.startsWith("https://connect.linux.do", ignoreCase = true) &&
            initialUrl.substringAfter('#', "").equals("lindo-connect-verify", ignoreCase = true)
    }
    val effectiveForceRefresh = isVerificationFlow && forceRefresh
    // `#lindo-verify` 与 `#lindo-connect-verify` 仅作客户端内部路由用途，发送给 WebView 网络栈时始终剥离 fragment。
    val networkInitialUrl = remember(initialUrl, isVerificationFlow, isConnectAutoExtractFlow) {
        when {
            isVerificationFlow -> initialUrl.substringBefore('#').ifBlank { "https://linux.do/challenge" }
            isConnectAutoExtractFlow -> initialUrl.substringBefore('#').ifBlank { "https://connect.linux.do/" }
            else -> initialUrl
        }
    }
    val baseInitialClearances = remember(initialUrl, sessionNonce, openedClearance, openedAllClearances) {
        buildSet {
            openedClearance?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            openedAllClearances.forEach { v -> v.trim().takeIf { it.isNotEmpty() }?.let { add(it) } }
            CookieSentinel.resolveWinningCookies(targetHost = "linux.do")["cf_clearance"]?.value
                ?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            CfClearanceAuthority.incumbent?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            CfClearanceAuthority.challenged?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }
    }
    var handoffMeta by remember(initialUrl, sessionNonce) { mutableStateOf<HandoffVerifyMetadata?>(null) }
    val probedFailedClearances = remember(initialUrl, sessionNonce) { LinkedHashSet<String>() }
    val probedNon2xxNoRepollKeys = remember(initialUrl, sessionNonce) { LinkedHashSet<String>() }
    fun currentEffectiveInitialClearances(): Set<String> = handoffMeta?.preVerifyClearances ?: baseInitialClearances
    fun currentEffectiveOpenedClearance(): String? = handoffMeta?.backupClearance ?: openedClearance
    fun currentEffectiveOpenedWasChallenged(): Boolean {
        val effCf = currentEffectiveOpenedClearance()
        val rawChallenged = handoffMeta?.backupWasChallenged ?: openedClearanceWasChallenged
        return !effCf.isNullOrBlank() && (rawChallenged || CfClearanceAuthority.isChallenged(effCf) || effectiveForceRefresh)
    }
    fun currentEffectiveOpenedRawCfSpecs(): List<String> =
        handoffMeta?.backupRawCfSpecs?.takeIf { it.isNotEmpty() } ?: openedRawCfSpecs
    val purgedStaleClearances = remember(
        initialUrl,
        sessionNonce,
        isVerificationFlow,
        effectiveForceRefresh,
        handoffMeta,
        baseInitialClearances
    ) {
        if (!isVerificationFlow || !effectiveForceRefresh) emptySet()
        else (handoffMeta?.preVerifyClearances ?: baseInitialClearances)
    }
    fun sanitizeCookiesForSync(raw: String): String {
        if (!isVerificationFlow) return raw
        val baseline = currentEffectiveInitialClearances()
        val observed = getAllCookieValues(raw, "cf_clearance")
        val hasRotated = CfClearanceAuthority.selectRotatedVerifyCandidate(
            observedClearances = observed,
            initialClearances = baseline,
            purgedStaleClearances = purgedStaleClearances,
            probedFailedClearances = probedFailedClearances
        ) != null
        val stripSet = when {
            purgedStaleClearances.isNotEmpty() -> purgedStaleClearances
            hasRotated -> baseline
            else -> emptySet()
        }
        if (stripSet.isEmpty()) return raw
        return do_.linux.lindo.core.network.ManualForceRefreshPolicy.stripRejectedStaleClearance(
            rawCookies = raw,
            purgedStaleClearances = stripSet
        )
    }
    fun resolveFreshClearanceForForceRefresh(raw: String): String? {
        val allCf = getAllCookieValues(raw, "cf_clearance")
        return allCf.firstOrNull { it !in purgedStaleClearances } ?: allCf.firstOrNull()
    }
    var forceRefreshCsrfStatus by remember(initialUrl, sessionNonce) { mutableStateOf<Int?>(null) }
    var forceRefreshCsrfChallenged by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var forceRefreshCsrfValue by remember(initialUrl, sessionNonce) { mutableStateOf<String?>(null) }
    var forceRefreshCsrfProbeStartedAtMs by remember(initialUrl, sessionNonce) { mutableStateOf(0L) }
    var rotatedCfProbeStartedAtMs by remember(initialUrl, sessionNonce) { mutableStateOf(0L) }
    var rotatedCfConfirmInFlight by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var rotatedCfFirstSeenAtMs by remember(initialUrl, sessionNonce) { mutableStateOf(0L) }
    var activeRotatedCandidateKey by remember(initialUrl, sessionNonce) { mutableStateOf<String?>(null) }
    var candidateNavBaseline by remember(initialUrl, sessionNonce) { mutableStateOf(0) }
    var candidateTransientRetries by remember(initialUrl, sessionNonce) { mutableStateOf(0) }
    var rotatedCfNextProbeAllowedAtMs by remember(initialUrl, sessionNonce) { mutableStateOf(0L) }
    var rejected403CandidateCount by remember(initialUrl, sessionNonce) { mutableStateOf(0) }
    var sawPostChallengeConfirmMaskInModal by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var connectClickedLogin by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var connectClickedApprove by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var connectProbeInFlight by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var rotatedCfSettleScheduled by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var lastPostChallengeNavAtMs by remember(initialUrl, sessionNonce) { mutableStateOf(0L) }
    val modalScope = remember {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
    DisposableEffect(modalScope) {
        onDispose { modalScope.cancel() }
    }

    var verificationExpanded by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var interactiveChallengeActive by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var challengeWidgetMounted by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var challengeStageMounted by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var verificationPageSettledVisible by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var challengeSeenInModal by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var postChallengeNavCount by remember(initialUrl, sessionNonce) { mutableStateOf(0) }
    var modalWebViewGeneration by remember(initialUrl, sessionNonce) { mutableStateOf(0) }
    var showVerifyChannelRepairHint by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var verificationNavigatingAway by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var challengeOrigin404Reached by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var origin404CsrfCheckBusyAtMs by remember(initialUrl, sessionNonce) { mutableStateOf(0L) }
    var postChallengeDocReadyAtMs by remember(initialUrl, sessionNonce) { mutableStateOf(0L) }
    var keptRecentRotatedClearanceOnOpen by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var staleClearancePurgedInModal by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var fallbackMainSiteTried by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var pageProgress by remember(initialUrl, sessionNonce) { mutableStateOf(0) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var usedHandoffWebView by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var completed by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var verificationProbeStartedAtMs by remember { mutableStateOf(0L) }
    var csrfSyncedInModal by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var loginDocumentReady by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var loginNavigationEpoch by remember(initialUrl, sessionNonce) { mutableStateOf(0) }
    var confirmingLogin by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var loginProbeRunning by remember(initialUrl, sessionNonce) { mutableStateOf(false) }
    var loginRateLimitEvent by remember(initialUrl, sessionNonce) { mutableStateOf<String?>(null) }
    var pageLoadError by remember { mutableStateOf<String?>(null) }
    var rendererGone by remember { mutableStateOf(false) }
    var pendingUrl by remember { mutableStateOf<String?>(null) }
    var initialLoadDispatched by remember(initialUrl, sessionNonce) { mutableStateOf(false) }

    fun currentCandidatePostChallengeNavs(): Int =
        (postChallengeNavCount - candidateNavBaseline).coerceAtLeast(0)

    fun isHoldingPostChallengeConfirmMask(nowMs: Long = System.currentTimeMillis()): Boolean {
        val candidateNavs = currentCandidatePostChallengeNavs()
        if (!isVerificationFlow || completed || pageLoadError != null || candidateNavs < 1) return false
        val latestRaw = runCatching {
            MainActivity.currentWebViewCookieManager().getCookie("https://linux.do").orEmpty()
        }.getOrDefault("")
        val hasCandidate = CfClearanceAuthority.selectRotatedVerifyCandidate(
            observedClearances = getAllCookieValues(latestRaw, "cf_clearance"),
            initialClearances = currentEffectiveInitialClearances(),
            purgedStaleClearances = purgedStaleClearances,
            probedFailedClearances = probedFailedClearances
        ) != null
        val elapsedMs = if (lastPostChallengeNavAtMs > 0L) (nowMs - lastPostChallengeNavAtMs).coerceAtLeast(0L) else 0L
        val docReadyElapsedMs = if (postChallengeDocReadyAtMs > 0L) (nowMs - postChallengeDocReadyAtMs).coerceAtLeast(0L) else 0L
        val probeOrBackoffInFlight = rotatedCfConfirmInFlight || (rotatedCfNextProbeAllowedAtMs > nowMs && hasCandidate)
        return do_.linux.lindo.core.network.ManualForceRefreshPolicy.shouldHoldPostChallengeConfirmMask(
            postChallengeNavCount = candidateNavs,
            elapsedSincePostChallengeNavMs = elapsedMs,
            hasUnfailedRotatedCandidate = hasCandidate,
            isRotatedProbeInFlight = probeOrBackoffInFlight,
            documentReady = loginDocumentReady,
            elapsedSinceDocReadyMs = docReadyElapsedMs
        )
    }
    val isDark = LocalLinDoDarkTheme.current
    val modalKeyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val modalFocusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val modalLocalView = androidx.compose.ui.platform.LocalView.current

    LaunchedEffect(initialUrl, isVerificationFlow) {
        if (isVerificationFlow) {
            runCatching { modalFocusManager.clearFocus(force = true) }
            runCatching { modalKeyboardController?.hide() }
            runCatching {
                val imm = modalLocalView.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.hideSoftInputFromWindow(modalLocalView.windowToken, 0)
            }
        }
    }

    fun reloadVerificationPage() {
        if (completed) return
        pendingUrl = networkInitialUrl
        pageLoadError = null
        rendererGone = false
        usedHandoffWebView = false
        interactiveChallengeActive = false
        challengeWidgetMounted = false
        challengeStageMounted = false
        verificationPageSettledVisible = false
        challengeSeenInModal = false
        postChallengeNavCount = 0
        candidateNavBaseline = 0
        lastPostChallengeNavAtMs = 0L
        postChallengeDocReadyAtMs = 0L
        keptRecentRotatedClearanceOnOpen = false
        showVerifyChannelRepairHint = false
        verificationNavigatingAway = false
        sawPostChallengeConfirmMaskInModal = false
        challengeOrigin404Reached = false
        origin404CsrfCheckBusyAtMs = 0L
        fallbackMainSiteTried = false
        // Invariant 2: NEVER reset staleClearancePurgedInModal to false on manual ↻ reload,
        // preventing repeated purging of a freshly issued cf_clearance / __cf_bm in the same modal!
        forceRefreshCsrfStatus = null
        forceRefreshCsrfChallenged = false
        forceRefreshCsrfValue = null
        forceRefreshCsrfProbeStartedAtMs = 0L
        rotatedCfProbeStartedAtMs = 0L
        rotatedCfConfirmInFlight = false
        rotatedCfFirstSeenAtMs = 0L
        activeRotatedCandidateKey = null
        candidateTransientRetries = 0
        rotatedCfNextProbeAllowedAtMs = 0L
        rejected403CandidateCount = 0
        probedNon2xxNoRepollKeys.clear()
        verificationProbeStartedAtMs = 0L
        initialLoadDispatched = false
        pageProgress = 0
        modalWebViewGeneration++
    }

    fun tryFallbackToMainSiteOnce(targetWebView: WebView?, purgeStaleFirst: Boolean): Boolean {
        if (!isVerificationFlow || completed || fallbackMainSiteTried || targetWebView == null) return false
        fallbackMainSiteTried = true
        val fallbackUrl = "https://linux.do/"
        pendingUrl = fallbackUrl
        pageLoadError = null
        interactiveChallengeActive = false
        challengeWidgetMounted = false
        challengeStageMounted = false
        verificationPageSettledVisible = false
        verificationNavigatingAway = false
        challengeOrigin404Reached = false
        origin404CsrfCheckBusyAtMs = 0L
        lastPostChallengeNavAtMs = 0L
        postChallengeDocReadyAtMs = 0L
        rotatedCfConfirmInFlight = false
        forceRefreshCsrfStatus = null
        forceRefreshCsrfChallenged = false
        forceRefreshCsrfValue = null
        forceRefreshCsrfProbeStartedAtMs = 0L
        verificationProbeStartedAtMs = 0L
        if (purgeStaleFirst) {
            staleClearancePurgedInModal = true
            MainActivity.activeInstance?.activityScope?.launch(Dispatchers.Main) {
                runCatching {
                    MainActivity.activeInstance?.purgeCfCookiesInWebKit(
                        MainActivity.currentWebViewCookieManager(),
                        saveTempBackup = !effectiveForceRefresh
                    )
                }
                if (!completed && webViewRef === targetWebView) {
                    targetWebView.loadUrl(fallbackUrl)
                }
            }
        } else {
            targetWebView.loadUrl(fallbackUrl)
        }
        return true
    }

    fun retryPage() {
        if (isVerificationFlow) {
            if (!completed) reloadVerificationPage()
            return
        }
        val view = webViewRef
        val url = (if (pageLoadError != null) pendingUrl else view?.url) ?: initialUrl
        pendingUrl = url
        pageLoadError = null
        rendererGone = false
        usedHandoffWebView = false
        interactiveChallengeActive = false
        verificationPageSettledVisible = false
        verificationNavigatingAway = false
        challengeOrigin404Reached = false
        confirmingLogin = false
        loginRateLimitEvent = null
        if (view?.url == url) view.reload() else view?.loadUrl(url)
    }

    fun completeSiteVerification(
        freshCsrf: String? = null,
        userJson: JSONObject? = null
    ) {
        if (completed) return
        interactiveChallengeActive = false
        rotatedCfConfirmInFlight = false
        do_.linux.lindo.core.network.NetworkPolicyEngine.clearCsrfCooldown()
        freshCsrf?.takeIf { it.isNotBlank() }?.let { csrf ->
            csrfSyncedInModal = true
            LinuxDoRepository.updateCsrfToken(csrf)
        }
        completed = true
        val cm = MainActivity.currentWebViewCookieManager()
        val latestAfterVerify = runCatching { cm.getCookie("https://linux.do").orEmpty() }.getOrDefault("")
        val effectiveAfterVerify = sanitizeCookiesForSync(latestAfterVerify)
        val allObservedAfterVerify = getAllCookieValues(effectiveAfterVerify, "cf_clearance")
        val rotatedAfterVerify = CfClearanceAuthority.selectRotatedVerifyCandidate(
            observedClearances = allObservedAfterVerify,
            initialClearances = currentEffectiveInitialClearances(),
            purgedStaleClearances = purgedStaleClearances,
            probedFailedClearances = probedFailedClearances
        )
        val effOpenedClearance = currentEffectiveOpenedClearance()
        val effOpenedWasChallenged = currentEffectiveOpenedWasChallenged()
        val effOpenedRawCfSpecs = currentEffectiveOpenedRawCfSpecs()
        var latestCf = rotatedAfterVerify ?: getCookieValue(effectiveAfterVerify, "cf_clearance")
        val restoredHealthyBackup = !effectiveForceRefresh &&
            latestCf.isNullOrBlank() &&
            challengeOrigin404Reached &&
            !challengeSeenInModal &&
            !effOpenedClearance.isNullOrBlank() &&
            !effOpenedWasChallenged &&
            !CfClearanceAuthority.isChallenged(effOpenedClearance)
        if (restoredHealthyBackup) {
            latestCf = effOpenedClearance
            CfClearanceAuthority.confirmHealthy(effOpenedClearance)
            CookieSentinel.ingestRawCookieString("cf_clearance=$effOpenedClearance", domain = "linux.do", hostOnly = false)
        }
        val ticketOutcome = if (rotatedAfterVerify != null) {
            do_.linux.lindo.core.network.VerifyTicketOutcome.ROTATED
        } else if (restoredHealthyBackup) {
            do_.linux.lindo.core.network.VerifyTicketOutcome.EXISTING_VALID
        } else {
            CfClearanceAuthority.evaluateVerifyOutcome(
                freshClearance = latestCf,
                previousClearance = effOpenedClearance,
                previousWasChallenged = effOpenedWasChallenged
            )
        }
        val isUnchangedPurgedStale = !restoredHealthyBackup &&
            effectiveForceRefresh &&
            !latestCf.isNullOrBlank() &&
            latestCf in purgedStaleClearances
        val canPromoteAsVerified = !isUnchangedPurgedStale &&
            latestCf !in probedFailedClearances &&
            (ticketOutcome == do_.linux.lindo.core.network.VerifyTicketOutcome.ROTATED ||
                ticketOutcome == do_.linux.lindo.core.network.VerifyTicketOutcome.EXISTING_VALID)
        if (effectiveAfterVerify.isNotBlank() && !restoredHealthyBackup) {
            CookieSentinel.syncFromAuthoritativeBrowserCookieString(effectiveAfterVerify, verified = canPromoteAsVerified)
        }
        if (rotatedAfterVerify != null) {
            CfClearanceAuthority.noteVerifyRotated(rotatedAfterVerify)
            MainActivity.activeInstance?.clearTempPreVerifyCfBackup()
        }
        if (restoredHealthyBackup && !effOpenedClearance.isNullOrBlank()) {
            CfClearanceAuthority.confirmHealthy(effOpenedClearance)
            CookieSentinel.ingestRawCookieString("cf_clearance=$effOpenedClearance", domain = "linux.do", hostOnly = false)
        }
        userJson?.let { u ->
            val uname = u.optString("username").trim()
            val uid = u.optInt("id", 0)
            val curAccount = UserApiKeyAuthManager.currentUser?.username
            if (uname.isNotBlank() && uname != "linuxdo_user" && uid > 0 &&
                (curAccount == null || curAccount.equals(uname, ignoreCase = true))
            ) {
                UserApiKeyAuthManager.recordWebSessionLogin(
                    username = uname,
                    displayName = u.optString("name").ifBlank { uname },
                    avatarUrl = LinuxDoSiteRules.resolveStaticAvatarUrl(u.optString("avatar_template"), 144),
                    trustLevel = u.optInt("trust_level", 1),
                    userId = uid,
                    animatedAvatar = LinuxDoSiteRules.resolveAnimatedAvatarUrl(u.optString("animated_avatar")),
                    userTitle = u.optString("title", "")
                )
            }
        }
        val hasCfAfterVerify = !latestCf.isNullOrBlank()
        val verifyEffective = rotatedAfterVerify != null ||
            restoredHealthyBackup ||
            (!latestCf.isNullOrBlank() && latestCf !in purgedStaleClearances && !CfClearanceAuthority.isChallenged(latestCf))
        LinDoDiagnosticLogger.info(
            DiagnosticCategory.AUTH,
            "SiteVerify",
            "Cloudflare verification completed (session=$sessionNonce, hasCf=$hasCfAfterVerify, effective=$verifyEffective, target=/challenge, origin404=$challengeOrigin404Reached, profile=${MainActivity.currentProfileName()}, handoff=$usedHandoffWebView)"
        )
        MainActivity.activeInstance?.let { inst ->
            inst.lastVerifyCookieSyncJob = inst.activityScope.launch(MainActivity.cookieIoDispatcher) {
                if (restoredHealthyBackup && !effOpenedClearance.isNullOrBlank()) {
                    inst.restoreBackupCfClearanceInWebKit(
                        cookieManager = cm,
                        backupCf = effOpenedClearance,
                        backupWasChallenged = false,
                        rawCookieSpecs = effOpenedRawCfSpecs
                    )
                }
                runCatching { cm.flush() }
                MainActivity.mirrorActiveCookiesToDefaultProfile()
                UserApiKeyAuthManager.persistSessionQuietly()
            }
        }
        onLoginSuccess()
    }

    fun handleUserDismiss() = onDismiss()

    BackHandler {
        if (!isVerificationFlow && pageLoadError == null && webViewRef?.canGoBack() == true) webViewRef?.goBack() else handleUserDismiss()
    }

    fun completeWithUserObject(u: JSONObject) {
        if (completed) return
        val username = u.optString("username").trim()
        if (username.isBlank() || username == "linuxdo_user") return
        val userId = u.optInt("id", 0)
        if (userId <= 0) return
        val displayName = u.optString("name").ifBlank { username }
        val rawTpl = u.optString("avatar_template").ifBlank { u.optString("avatar") }
        val avatarUrl = LinuxDoSiteRules.resolveStaticAvatarUrl(rawTpl, 144)
        val title = u.optString("title", "")
        val trust = if (u.has("trust_level")) u.optInt("trust_level", 1) else u.optInt("trust", 1)

        completed = true
        val cookieManager = MainActivity.currentWebViewCookieManager()
        cookieManager.flush()
        MainActivity.mirrorActiveCookiesToDefaultProfile()
        val rawCookies = cookieManager.getCookie("https://linux.do").orEmpty()
        CookieSentinel.syncFromAuthoritativeBrowserCookieString(rawCookies, verified = true)
        LinDoDiagnosticLogger.info(DiagnosticCategory.AUTH, "WebLogin", "Session authenticated via in-app WebView")
        UserApiKeyAuthManager.onSessionAuthenticated(
            profile = AuthenticatedUserProfile(
                userId = userId,
                username = username,
                displayName = displayName,
                avatarTemplate = avatarUrl,
                animatedAvatar = LinuxDoSiteRules.resolveAnimatedAvatarUrl(u.optString("animated_avatar")),
                userTitle = title,
                trustLevel = trust
            ),
            rawCookies = rawCookies
        )
        onLoginSuccess()
    }

    fun tryExtractSessionAndComplete(webView: WebView?, isPageFinished: Boolean = false) {
        if (completed || webView == null) return
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            webView.post { tryExtractSessionAndComplete(webView, isPageFinished) }
            return
        }
        val cookieManager = MainActivity.currentWebViewCookieManager()
        val rawCookies = cookieManager.getCookie("https://linux.do").orEmpty()

        // 若当前在 /session/otp/ 兑换页，仅在此路径下自动触发表单 POST 提交
        if (webView.url?.contains("/session/otp/") == true) {
            webView.evaluateJavascript(AUTO_SUBMIT_OTP_FORM_JS, null)
        }

        // 无论是否为登录流，只要页面加载完成，立即同步刷盘最新 Cookie（如通过 Cloudflare 验证后的 cf_clearance）
        if (isPageFinished) {
            val latestSynced = sanitizeCookiesForSync(cookieManager.getCookie("https://linux.do").orEmpty().ifBlank { rawCookies })
            if (latestSynced.isNotBlank()) {
                CookieSentinel.syncFromAuthoritativeBrowserCookieString(latestSynced)
            }
        }
        if ((isConnectAutoExtractFlow || isPageFinished) &&
            !connectProbeInFlight &&
            (isConnectAutoExtractFlow || webView.url?.startsWith("https://connect.linux.do") == true)
        ) {
            val activeUsername = UserApiKeyAuthManager.currentUser?.username?.trim().orEmpty()
            connectProbeInFlight = true
            val probeScript = do_.linux.lindo.core.connect.ConnectDomProbeContract.buildConnectProbeScript(
                allowClickLogin = isConnectAutoExtractFlow && !connectClickedLogin,
                allowClickApprove = isConnectAutoExtractFlow && !connectClickedApprove
            )
            webView.evaluateJavascript(probeScript) { rawConnect ->
                connectProbeInFlight = false
                if (completed || webView !== webViewRef) return@evaluateJavascript
                val connectObj = decodeJsStringResult(rawConnect)?.let { runCatching { JSONObject(it) }.getOrNull() }
                if (connectObj?.optBoolean("autoClickedLogin", false) == true) {
                    connectClickedLogin = true
                }
                if (connectObj?.optBoolean("autoClickedApprove", false) == true) {
                    connectClickedApprove = true
                }
                if (connectObj?.optBoolean("hasMarkers", false) == true) {
                    val connectHtml = connectObj.optString("html", "")
                    if (connectHtml.isNotBlank()) {
                        if (activeUsername.isNotEmpty()) {
                            val baseline = UserApiKeyAuthManager.fullProfileCache?.let { p ->
                                do_.linux.lindo.core.connect.ConnectProfileBaselineSummary(
                                    trustLevel = p.trustLevel,
                                    daysVisited = p.daysVisited,
                                    topicsEntered = p.topicsEntered,
                                    postsReadCount = p.postsReadCount,
                                    postCount = p.postCount,
                                    likesGiven = p.likesGiven,
                                    likesReceived = p.likesReceived,
                                    timeReadSeconds = p.timeReadSeconds
                                )
                            }
                            do_.linux.lindo.core.connect.ConnectStatsParser.parseConnectHtml(connectHtml, baseline)?.let { parsed ->
                                do_.linux.lindo.core.connect.ConnectReportCache.put(activeUsername, parsed)
                            }
                        }
                        if (isConnectAutoExtractFlow && !completed) {
                            completed = true
                            val latestMainCookies = cookieManager.getCookie("https://linux.do").orEmpty()
                            if (latestMainCookies.isNotBlank()) {
                                CookieSentinel.syncFromAuthoritativeBrowserCookieString(latestMainCookies)
                            }
                            do_.linux.lindo.ui.PlatformSessionRecovery.completeEmbeddedConnectModal?.invoke(connectHtml)
                        }
                    }
                }
            }
        }

        val nowVerifyProbeMs = System.currentTimeMillis()
        val observedVerifyCfs = if (isVerificationFlow) getAllCookieValues(rawCookies, "cf_clearance") else emptyList()
        val rotatedCandidateNow = if (isVerificationFlow) {
            CfClearanceAuthority.selectRotatedVerifyCandidate(
                observedClearances = observedVerifyCfs,
                initialClearances = currentEffectiveInitialClearances(),
                purgedStaleClearances = purgedStaleClearances,
                probedFailedClearances = probedFailedClearances
            )
        } else null

        // 绝不将中间态 Cookie 出现或续期作为直接完成信号（避免提前 stopLoading 腰斩 `/challenge?__cf_chl_f_tk=...` 最后一步提交重定向）；
        // 当 `/challenge` 主框架抵达源站 404 时：
        // - 若已拿到新轮换的 `cf_clearance` 或存在未被挑战的健康备份，立即完成；
        // - 若当前零票据（`rotatedCandidateNow == null`），必须通过同源 `/session/csrf.json` XHR 验证源站真实放行后再完成，
        //   若 `/session/csrf.json` 仍返回 403/挑战则回退主站一次触发真实挑战框，杜绝裸 404 零票假通过！
        if (isVerificationFlow && challengeOrigin404Reached && !completed) {
            val canRestoreUnchallengedBackup = !effectiveForceRefresh &&
                !keptRecentRotatedClearanceOnOpen &&
                !challengeSeenInModal &&
                !currentEffectiveOpenedClearance().isNullOrBlank() &&
                !currentEffectiveOpenedWasChallenged()
            if (rotatedCandidateNow != null || canRestoreUnchallengedBackup) {
                completeSiteVerification()
                return
            }
            if (!loginDocumentReady) return
            if (origin404CsrfCheckBusyAtMs == 0L || (nowVerifyProbeMs - origin404CsrfCheckBusyAtMs) >= 1_200L) {
                origin404CsrfCheckBusyAtMs = nowVerifyProbeMs
                val checkEpoch = loginNavigationEpoch
                webView.evaluateJavascript(do_.linux.lindo.core.network.forceRefreshCsrfProbeScript()) { rawProbe ->
                    if (checkEpoch != loginNavigationEpoch || webView !== webViewRef || completed) return@evaluateJavascript
                    origin404CsrfCheckBusyAtMs = 0L
                    val probeObj = decodeJsStringResult(rawProbe)?.let { runCatching { JSONObject(it) }.getOrNull() }
                    if (probeObj == null || probeObj.optBoolean("pending", false)) {
                        return@evaluateJavascript
                    }
                    val probeStatus = probeObj.optInt("status", 0)
                    val probeChallenged = probeObj.optBoolean("challenged", false)
                    if (probeObj.optBoolean("ok", false) && !probeChallenged) {
                        completeSiteVerification(freshCsrf = probeObj.optString("csrf"))
                    } else if (probeStatus <= 0) {
                        modalScope.launch {
                            delay(650L)
                            if (!completed && webViewRef === webView) {
                                tryExtractSessionAndComplete(webView)
                            }
                        }
                    } else if (keptRecentRotatedClearanceOnOpen &&
                        (probeStatus == 429 || (probeStatus in 500..599 && !probeChallenged))
                    ) {
                        // /challenge 已无盾直达源站 404，/session/csrf.json 仅因共享 VPN 速率限流返回 429 或非挑战 5xx（非 403 拒票）：严禁删毁在位健康票据！
                        completeSiteVerification()
                    } else if (keptRecentRotatedClearanceOnOpen && (probeStatus == 403 || probeChallenged)) {
                        keptRecentRotatedClearanceOnOpen = false
                        staleClearancePurgedInModal = true
                        CfClearanceAuthority.noteChallenged(currentEffectiveOpenedClearance())
                        challengeOrigin404Reached = false
                        origin404CsrfCheckBusyAtMs = 0L
                        forceRefreshCsrfStatus = null
                        forceRefreshCsrfChallenged = false
                        forceRefreshCsrfValue = null
                        forceRefreshCsrfProbeStartedAtMs = 0L
                        modalScope.launch {
                            runCatching {
                                MainActivity.activeInstance?.purgeCfCookiesInWebKit(
                                    MainActivity.currentWebViewCookieManager(),
                                    saveTempBackup = false
                                )
                            }
                            if (!completed && webViewRef === webView) {
                                webView.loadUrl(networkInitialUrl)
                            }
                        }
                    } else if (keptRecentRotatedClearanceOnOpen) {
                        completeSiteVerification()
                    } else if (!tryFallbackToMainSiteOnce(webView, purgeStaleFirst = false)) {
                        verificationNavigatingAway = false
                        pageLoadError = "安全验证未生效，请点击右上角刷新重试"
                    }
                }
            }
            return
        }

        if (rotatedCandidateNow != activeRotatedCandidateKey) {
            activeRotatedCandidateKey = rotatedCandidateNow
            rotatedCfFirstSeenAtMs = if (rotatedCandidateNow != null) nowVerifyProbeMs else 0L
            candidateTransientRetries = 0
            rotatedCfNextProbeAllowedAtMs = 0L
            rotatedCfConfirmInFlight = false
        }
        val effectiveCandidateNavs = currentCandidatePostChallengeNavs()
        val candidateStageKey = if (rotatedCandidateNow != null) "$rotatedCandidateNow#$effectiveCandidateNavs" else ""
        val readyToConfirmRotatedCf = isVerificationFlow &&
            loginDocumentReady &&
            rotatedCandidateNow != null &&
            pageLoadError == null &&
            nowVerifyProbeMs >= rotatedCfNextProbeAllowedAtMs &&
            candidateStageKey !in probedNon2xxNoRepollKeys &&
            (effectiveCandidateNavs >= 1 || (rotatedCfFirstSeenAtMs > 0L && (nowVerifyProbeMs - rotatedCfFirstSeenAtMs) >= 2_200L))
        if (readyToConfirmRotatedCf &&
            (rotatedCfProbeStartedAtMs == 0L || (nowVerifyProbeMs - rotatedCfProbeStartedAtMs) >= 1_500L)
        ) {
            val candidateToProbe = rotatedCandidateNow!!
            val attemptToRun = candidateTransientRetries
            rotatedCfProbeStartedAtMs = nowVerifyProbeMs
            rotatedCfConfirmInFlight = true
            val xhrEpoch = loginNavigationEpoch
            webView.evaluateJavascript(
                do_.linux.lindo.core.network.rotatedClearanceXhrProbeScript(candidateToProbe, attemptToRun)
            ) { rawXhr ->
                if (xhrEpoch != loginNavigationEpoch || webView !== webViewRef || completed) return@evaluateJavascript
                val xhrObj = decodeJsStringResult(rawXhr)?.let { runCatching { JSONObject(it) }.getOrNull() }
                if (xhrObj == null || xhrObj.optBoolean("pending", false)) {
                    rotatedCfProbeStartedAtMs = 0L
                    val isPending = xhrObj?.optBoolean("pending", false) == true
                    rotatedCfConfirmInFlight = isPending
                    if (isPending) {
                        modalScope.launch {
                            delay(180L)
                            if (!completed && webViewRef === webView) {
                                tryExtractSessionAndComplete(webView)
                            }
                        }
                    }
                    return@evaluateJavascript
                }
                rotatedCfProbeStartedAtMs = 0L
                rotatedCfConfirmInFlight = false
                val xhrStatus = xhrObj.optInt("status", 0)
                val xhrChallenged = xhrObj.optBoolean("challenged", false)
                val navsAtResult = currentCandidatePostChallengeNavs()
                val xhrOutcome = do_.linux.lindo.core.network.ManualForceRefreshPolicy.evaluateRotatedXhrProbe(
                    status = xhrStatus,
                    challenged = xhrChallenged,
                    candidateRotated = true,
                    candidatePostChallengeNavs = navsAtResult,
                    transientRetryCount = attemptToRun,
                    maxTransientRetries = 1
                )
                if (xhrStatus !in 200..299 || xhrChallenged) {
                    LinDoDiagnosticLogger.warn(
                        DiagnosticCategory.AUTH,
                        "SiteVerify",
                        "Rotated cf_clearance XHR probe non-2xx (session=$sessionNonce, status=$xhrStatus, challenged=$xhrChallenged, candidateRotated=true, navs=$navsAtResult, attempt=$attemptToRun, outcome=$xhrOutcome)"
                    )
                }
                when (xhrOutcome) {
                    do_.linux.lindo.core.network.RotatedXhrProbeOutcome.CONFIRMED_PASS -> {
                        LinDoDiagnosticLogger.info(
                            DiagnosticCategory.AUTH,
                            "SiteVerify",
                            "Rotated cf_clearance confirmed via /session/csrf.json XHR; completing without secondary /challenge loop (session=$sessionNonce, navs=$navsAtResult)"
                        )
                        completeSiteVerification(freshCsrf = xhrObj.optString("csrf"))
                    }
                    do_.linux.lindo.core.network.RotatedXhrProbeOutcome.ADOPT_ROTATED_UNDER_RATE_LIMIT -> {
                        LinDoDiagnosticLogger.info(
                            DiagnosticCategory.AUTH,
                            "SiteVerify",
                            "Adopting freshly rotated cf_clearance after post-submit 429 rate-limit on /session/csrf.json without secondary shield loop (session=$sessionNonce, navs=$navsAtResult)"
                        )
                        CfClearanceAuthority.noteVerifyRotated(candidateToProbe)
                        completeSiteVerification()
                    }
                    do_.linux.lindo.core.network.RotatedXhrProbeOutcome.TRANSIENT_ABORT_RETRYABLE -> {
                        if (xhrStatus == 429 || xhrStatus in 500..599) {
                            candidateTransientRetries = attemptToRun + 1
                            rotatedCfNextProbeAllowedAtMs = System.currentTimeMillis() + 1_500L
                            modalScope.launch {
                                delay(1_520L)
                                if (!completed && webViewRef === webView) {
                                    tryExtractSessionAndComplete(webView)
                                }
                            }
                        }
                    }
                    do_.linux.lindo.core.network.RotatedXhrProbeOutcome.REJECT_DO_NOT_REPOLL -> {
                        // 5xx 或未完成提交跳转时的 429：绝不加入 modalProbedFailedClearances，保证点 × 或后续跳转仍能认领新票！
                        probedNon2xxNoRepollKeys.add("$candidateToProbe#$navsAtResult")
                    }
                    do_.linux.lindo.core.network.RotatedXhrProbeOutcome.REJECT_MARK_CHALLENGED -> {
                        probedFailedClearances.add(candidateToProbe)
                        onRecordProbedFailedClearance?.invoke(candidateToProbe)
                        CfClearanceAuthority.noteChallenged(candidateToProbe)
                        rejected403CandidateCount += 1
                        activeRotatedCandidateKey = null
                        rotatedCfFirstSeenAtMs = 0L
                        candidateTransientRetries = 0
                        rotatedCfNextProbeAllowedAtMs = 0L
                        candidateNavBaseline = postChallengeNavCount
                        lastPostChallengeNavAtMs = 0L
                        postChallengeDocReadyAtMs = 0L
                        sawPostChallengeConfirmMaskInModal = false
                        verificationNavigatingAway = false
                        if (rejected403CandidateCount >= 2) {
                            pageLoadError = "安全验证暂未生效，请稍后重试"
                        }
                    }
                }
            }
        }

        val verifyProbeBusy = verificationProbeStartedAtMs > 0L && (nowVerifyProbeMs - verificationProbeStartedAtMs) < 1_500L
        if (isVerificationFlow && pageLoadError == null && !verifyProbeBusy) {
            verificationProbeStartedAtMs = nowVerifyProbeMs
            val probeEpoch = loginNavigationEpoch
            webView.evaluateJavascript(do_.linux.lindo.core.network.webVerificationProbeScript()) { raw ->
                if (probeEpoch != loginNavigationEpoch || webView !== webViewRef) return@evaluateJavascript
                verificationProbeStartedAtMs = 0L
                if (!completed) {
                    val result = decodeJsStringResult(raw)?.let { runCatching { JSONObject(it) }.getOrNull() }
                    if (result?.optBoolean("cfErrorPage") == true) {
                        pageLoadError = "验证页面暂时无法加载，请稍后重试"
                        return@evaluateJavascript
                    }
                    val isChallengeNow = result?.optBoolean("challenge") == true
                    val hasWidgetNow = result?.optBoolean("widget") == true || result?.optBoolean("interactive") == true
                    val hasStageDomNow = result?.optBoolean("stageDom") == true
                    if (isChallengeNow || hasWidgetNow || hasStageDomNow) {
                        challengeSeenInModal = true
                    }
                    if (isChallengeNow) {
                        if (!isHoldingPostChallengeConfirmMask()) {
                            verificationNavigatingAway = false
                        }
                        webView.evaluateJavascript(buildVerificationCompactFrameJs(isDark), null)
                    }
                    if (hasWidgetNow) {
                        challengeWidgetMounted = true
                        showVerifyChannelRepairHint = false
                    }
                    if (hasStageDomNow) {
                        challengeStageMounted = true
                        showVerifyChannelRepairHint = false
                    }
                    interactiveChallengeActive = isChallengeNow ||
                        challengeWidgetMounted ||
                        challengeStageMounted ||
                        verificationPageSettledVisible ||
                        showVerifyChannelRepairHint
                    if (result?.optBoolean("ok") == true) {
                        val isProbeOrigin404 = challengeOrigin404Reached || result.optBoolean("origin404", false)
                        if (isProbeOrigin404) {
                            challengeOrigin404Reached = true
                            val rawNow = runCatching { cookieManager.getCookie("https://linux.do").orEmpty() }.getOrDefault("")
                            val rotatedInCallback = CfClearanceAuthority.selectRotatedVerifyCandidate(
                                observedClearances = getAllCookieValues(rawNow, "cf_clearance"),
                                initialClearances = currentEffectiveInitialClearances(),
                                purgedStaleClearances = purgedStaleClearances,
                                probedFailedClearances = probedFailedClearances
                            )
                            val canRestoreBackupNow = !effectiveForceRefresh &&
                                !keptRecentRotatedClearanceOnOpen &&
                                !challengeSeenInModal &&
                                !currentEffectiveOpenedClearance().isNullOrBlank() &&
                                !currentEffectiveOpenedWasChallenged()
                            if (rotatedInCallback != null || canRestoreBackupNow) {
                                completeSiteVerification(
                                    freshCsrf = result.optString("csrf"),
                                    userJson = result.optJSONObject("user")
                                )
                            } else {
                                // 零票或保留新票命中 /challenge 404：严禁跳过 /session/csrf.json XHR 盲目判 Passed，交由 challengeOrigin404Reached 分支实测确认！
                                verificationNavigatingAway = true
                                tryExtractSessionAndComplete(webView)
                            }
                        } else {
                            completeSiteVerification(
                                freshCsrf = result.optString("csrf"),
                                userJson = result.optJSONObject("user")
                            )
                        }
                    }
                }
            }
        }
        if (!isLoginFlow) {
            val latestCookies = sanitizeCookiesForSync(cookieManager.getCookie("https://linux.do").orEmpty().ifBlank { rawCookies })
            if (latestCookies.isNotBlank()) {
                CookieSentinel.syncFromAuthoritativeBrowserCookieString(latestCookies)
            }
            // 若用户已完成安全验证并进入真实主站 HTML（含 Discourse meta csrf-token），同步最新 CSRF Token 至仓库
            if (isPageFinished &&
                webView.url?.startsWith("https://linux.do") == true &&
                hasCookieNamed(latestCookies, "_t")
            ) {
                webView.evaluateJavascript(
                    "(function(){var m=document.querySelector('meta[name=\"csrf-token\"]');return (m&&m.content)?m.content:'';})();"
                ) { raw ->
                    val csrf = decodeJsStringResult(raw)?.trim().orEmpty()
                    if (csrf.isNotEmpty()) {
                        csrfSyncedInModal = true
                        LinuxDoRepository.updateCsrfToken(csrf)
                    }
                }
            }
            return
        }

        // An unchanged _t is normal when the browser already has a valid session.
        // Confirm the real user instead of requiring cookie rotation or trusting _t alone.
        if (pageLoadError != null || loginProbeRunning || (!loginDocumentReady && webView.progress < 100)) return
        val probeEpoch = loginNavigationEpoch
        loginProbeRunning = true
        val owner = getCookieValue(rawCookies, "_t").orEmpty().let { "${it.hashCode()}_${it.length}" }
        webView.evaluateJavascript(do_.linux.lindo.core.network.webLoginSessionProbeScript(owner)) { raw ->
            if (probeEpoch != loginNavigationEpoch) return@evaluateJavascript
            loginProbeRunning = false
            if (completed || webView !== webViewRef) return@evaluateJavascript
            val currentT = cookieManager.getCookie("https://linux.do").orEmpty().let { getCookieValue(it, "_t").orEmpty() }
            if (owner != "${currentT.hashCode()}_${currentT.length}") return@evaluateJavascript
            val result = runCatching { JSONObject(decodeJsStringResult(raw).orEmpty()) }.getOrNull()
                ?: return@evaluateJavascript
            val event = result.optInt("rateLimitAttempt", 0)
            if (event > 0 && loginRateLimitEvent != "$owner:$event") {
                loginRateLimitEvent = "$owner:$event"
                LinuxDoRepository.noteRetryAfter(result.optString("retryAfter"))
            }
            confirmingLogin = result.optString("state") == "waiting"
            when (result.optString("state")) {
                "ready" -> {
                    result.optString("csrf").takeIf { it.isNotBlank() }?.let {
                        csrfSyncedInModal = true
                        LinuxDoRepository.updateCsrfToken(it)
                    }
                    result.optJSONObject("user")?.let(::completeWithUserObject)
                }
                "error" -> pageLoadError = if (event > 0) "网站暂时繁忙，请稍后重试" else "暂时无法确认登录状态，请重试"
            }
        }
    }

    // 每个 initialUrl / 通道重建代数仅分发一次导航（确保 Cloudflare Turnstile 提交重定向至 https://linux.do/ 后绝不因重组被二次 loadUrl 打断）
    // 使用绑定真实 Android 主线程 Looper 的 modalScope（而非 Compose 测试虚拟时钟），确保 LindoCookieIo 切回后恒在 UI 主线程驱动 WebView
    DisposableEffect(webViewRef, initialUrl, sessionNonce, modalWebViewGeneration) {
        val wv = webViewRef
        val loadJob = if (wv != null && !initialLoadDispatched && initialUrl.isNotBlank()) {
            initialLoadDispatched = true
            pendingUrl = networkInitialUrl
            pageLoadError = null
            modalScope.launch {
                if ((isLoginFlow && (!UserApiKeyAuthManager.isAuthorized() || SavedAccounts.adding)) ||
                    initialUrl.contains("/session/otp/", ignoreCase = true)
                ) {
                    runCatching {
                        val cm = MainActivity.currentWebViewCookieManager()
                        for (origin in listOf("https://linux.do", "https://www.linux.do")) {
                            for (name in listOf("_t", "_forum_session", "authentication_data", "_rt")) {
                                for (spec in listOf(
                                    "$name=; Max-Age=0; Path=/; Secure; HttpOnly",
                                    "$name=; Max-Age=0; Path=/; Secure",
                                    "$name=; Max-Age=0; Domain=linux.do; Path=/; Secure; HttpOnly",
                                    "$name=; Max-Age=0; Domain=.linux.do; Path=/; Secure; HttpOnly",
                                    "$name=; Max-Age=0; Domain=.linux.do; Path=/; Secure"
                                )) {
                                    suspendCancellableCoroutine<Unit> { cont ->
                                        cm.setCookie(origin, spec) { if (cont.isActive) cont.resume(Unit) }
                                    }
                                }
                            }
                        }
                        cm.flush()
                        CookieSentinel.clearAuthCookiesOnly()
                    }
                } else if (!SavedAccounts.adding && UserApiKeyAuthManager.isAuthorized()) {
                    runCatching {
                        val cm = MainActivity.currentWebViewCookieManager()
                        val cur = cm.getCookie("https://linux.do").orEmpty()
                        val tList = getAllCookieValues(cur, "_t").filter { it != "demo_session_token" }
                        if (tList.size > 1) {
                            val winning = CookieSentinel.resolveWinningCookies(targetHost = "linux.do")
                            val winnerT = winning["_t"]?.value?.takeIf { it in tList } ?: tList.last()
                            for (origin in listOf("https://linux.do", "https://www.linux.do")) {
                                for (spec in listOf(
                                    "_t=; Max-Age=0; Path=/; Secure; HttpOnly",
                                    "_t=; Max-Age=0; Domain=linux.do; Path=/; Secure; HttpOnly",
                                    "_t=; Max-Age=0; Domain=.linux.do; Path=/; Secure; HttpOnly"
                                )) {
                                    suspendCancellableCoroutine<Unit> { cont ->
                                        cm.setCookie(origin, spec) { if (cont.isActive) cont.resume(Unit) }
                                    }
                                }
                            }
                            suspendCancellableCoroutine<Unit> { cont ->
                                cm.setCookie("https://linux.do", "_t=$winnerT; Path=/; Max-Age=5184000; Secure; HttpOnly; SameSite=Lax") {
                                    if (cont.isActive) cont.resume(Unit)
                                }
                            }
                            cm.flush()
                        } else if (tList.isEmpty()) {
                            val winning = CookieSentinel.resolveWinningCookies(targetHost = "linux.do")
                            val savedT = winning["_t"]?.value?.takeIf { it.isNotBlank() && it != "demo_session_token" }
                            if (savedT != null) {
                                suspendCancellableCoroutine<Unit> { cont ->
                                    cm.setCookie("https://linux.do", "_t=$savedT; Path=/; Max-Age=5184000; Secure; HttpOnly; SameSite=Lax") {
                                        if (cont.isActive) cont.resume(Unit)
                                    }
                                }
                                winning["_forum_session"]?.value?.takeIf { it.isNotBlank() }?.let { fs ->
                                    suspendCancellableCoroutine<Unit> { cont ->
                                        cm.setCookie("https://linux.do", "_forum_session=$fs; Path=/; Secure; HttpOnly; SameSite=Lax") {
                                            if (cont.isActive) cont.resume(Unit)
                                        }
                                    }
                                }
                                if (!hasCookieNamed(cur, "_rt")) {
                                    winning["_rt"]?.value?.takeIf { it.isNotBlank() }?.let { rt ->
                                        suspendCancellableCoroutine<Unit> { cont ->
                                            cm.setCookie("https://linux.do", "_rt=$rt; Path=/; Secure; HttpOnly; SameSite=Lax") {
                                                if (cont.isActive) cont.resume(Unit)
                                            }
                                        }
                                    }
                                }
                                cm.flush()
                            }
                        }
                    }
                }
                if (usedHandoffWebView) {
                    // 已从静默验证原位交接同一 WebView 实例（进入静默阶段前已清过旧票据）：零二次重载，直接探测并展示交互框
                    if (!completed && webViewRef === wv) {
                        tryExtractSessionAndComplete(wv)
                    }
                } else {
                    // 首次打开 `/challenge` 前：若当前持有未被 403 证伪的健康票据或 30s 内刚旋转的新票据（如 429 限流期或用户点「去验证」），
                    // 先原样保留并在 404 时经 `/session/csrf.json` XHR 实测确认（仅在 403 拒票时单次清除重拉）；其余场景先删除失效票据。
                    if (isVerificationFlow && !staleClearancePurgedInModal) {
                        val openedCf = currentEffectiveOpenedClearance()
                        val preserveUnchallengedHealthy = !effectiveForceRefresh &&
                            !currentEffectiveOpenedWasChallenged() &&
                            !openedCf.isNullOrBlank() &&
                            (CfClearanceAuthority.isFreshlyRotatedWithin(openedCf, maxAgeMs = 30_000L) ||
                                CfClearanceAuthority.hasHealthyIncumbent())
                        if (preserveUnchallengedHealthy) {
                            keptRecentRotatedClearanceOnOpen = true
                            staleClearancePurgedInModal = true
                        } else {
                            staleClearancePurgedInModal = true
                            runCatching {
                                MainActivity.activeInstance?.purgeCfCookiesInWebKit(
                                    MainActivity.currentWebViewCookieManager(),
                                    saveTempBackup = !effectiveForceRefresh
                                )
                            }
                        }
                    }
                    if (!completed && webViewRef === wv) {
                        wv.loadUrl(networkInitialUrl)
                    }
                }
            }
        } else null
        onDispose { loadJob?.cancel() }
    }

    // Network changes and slow rendering may offer a retry, but never navigate a visible page.
    LaunchedEffect(webViewRef, loginNavigationEpoch, isVerificationFlow, completed, challengeWidgetMounted,
        challengeStageMounted, challengeOrigin404Reached, pageLoadError) {
        if (isVerificationFlow && webViewRef != null && !completed && !challengeWidgetMounted &&
            !challengeStageMounted && !challengeOrigin404Reached && pageLoadError == null) {
            delay(6_000L)
            showVerifyChannelRepairHint = true
        }
    }

    // Once a verification document has committed/finished without 404,
    // never keep an opaque spinner hiding the WebView for 12s; reveal within 800ms ONLY when not confirming a post-Turnstile rotated cf_clearance.
    LaunchedEffect(isVerificationFlow, loginNavigationEpoch, loginDocumentReady, completed, challengeOrigin404Reached) {
        if (isVerificationFlow && loginDocumentReady && !completed && !challengeOrigin404Reached) {
            delay(800L)
            if (!completed && !challengeOrigin404Reached) {
                verificationPageSettledVisible = true
                if (!isHoldingPostChallengeConfirmMask()) {
                    verificationNavigatingAway = false
                }
                interactiveChallengeActive = true
                val targetWv = webViewRef
                if (targetWv != null && !challengeSeenInModal && forceRefreshCsrfProbeStartedAtMs == 0L) {
                    forceRefreshCsrfProbeStartedAtMs = System.currentTimeMillis()
                    val epochAtProbe = loginNavigationEpoch
                    repeat(6) {
                        if (completed || epochAtProbe != loginNavigationEpoch || webViewRef !== targetWv) return@LaunchedEffect
                        val rawProbe = withTimeoutOrNull(1_500L) {
                            suspendCancellableCoroutine<String?> { cont ->
                                targetWv.evaluateJavascript(do_.linux.lindo.core.network.forceRefreshCsrfProbeScript()) { r ->
                                    if (cont.isActive) cont.resume(r)
                                }
                            }
                        }
                        val probeObj = decodeJsStringResult(rawProbe)?.let { runCatching { JSONObject(it) }.getOrNull() }
                        if (probeObj != null && !probeObj.optBoolean("pending", false)) {
                            forceRefreshCsrfStatus = probeObj.optInt("status", 0)
                            forceRefreshCsrfChallenged = probeObj.optBoolean("challenged", false)
                            forceRefreshCsrfValue = probeObj.optString("csrf").takeIf { it.isNotBlank() }
                            if (probeObj.optBoolean("ok", false) && !forceRefreshCsrfChallenged) {
                                completeSiteVerification(freshCsrf = forceRefreshCsrfValue)
                            }
                            return@LaunchedEffect
                        }
                        delay(350L)
                    }
                }
            }
        }
    }

    // Prevent verificationNavigatingAway from permanently masking a non-completing post-Turnstile page,
    // while strictly holding the mask until rotated cf_clearance XHR confirmation finishes (or hits its 4.5s cap).
    LaunchedEffect(isVerificationFlow, verificationNavigatingAway, loginNavigationEpoch, loginDocumentReady, completed) {
        if (isVerificationFlow && verificationNavigatingAway && loginDocumentReady && !completed) {
            delay(1_200L)
            while (!completed && verificationNavigatingAway && isHoldingPostChallengeConfirmMask()) {
                delay(250L)
            }
            if (!completed && !isHoldingPostChallengeConfirmMask() && !challengeOrigin404Reached) {
                verificationNavigatingAway = false
            }
        }
    }

    // 仅在登录、验证或 Connect 交互提取流开启时轮询探测完成状态（验证流 240ms 敏捷检测）
    DisposableEffect(webViewRef, completed, isLoginFlow, isVerificationFlow, isConnectAutoExtractFlow) {
        val pollJob = if ((isLoginFlow || isVerificationFlow || isConnectAutoExtractFlow) && !completed && webViewRef != null) {
            val pollDelayMs = when {
                isVerificationFlow -> 240L
                isConnectAutoExtractFlow -> 350L
                else -> 650L
            }
            modalScope.launch {
                while (!completed && webViewRef != null) {
                    delay(pollDelayMs)
                    tryExtractSessionAndComplete(webViewRef)
                }
            }
        } else null
        onDispose { pollJob?.cancel() }
    }

    DisposableEffect(isVerificationFlow) {
        if (isVerificationFlow) NetworkRecoveryPolicy.androidVerifying = true
        onDispose {
            if (isVerificationFlow) {
                NetworkRecoveryPolicy.androidVerifying = false
                LinDoDiagnosticLogger.info(DiagnosticCategory.AUTH, "SiteVerify", "Verification window closed (session=$sessionNonce, completed=$completed)")
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (!isVerificationFlow) runCatching {
                val cm = MainActivity.currentWebViewCookieManager()
                val latest = sanitizeCookiesForSync(cm.getCookie("https://linux.do").orEmpty())
                if (latest.isNotBlank()) {
                    CookieSentinel.syncFromAuthoritativeBrowserCookieString(latest)
                }
                if ((initialUrl.startsWith("https://linux.do/", ignoreCase = true) || initialUrl.equals("https://linux.do", ignoreCase = true)) &&
                    !csrfSyncedInModal &&
                    !completed
                ) {
                    LinuxDoRepository.updateCsrfToken(null)
                }
            }
            webViewRef = null
        }
    }

    val barBg = when {
        isVerificationFlow && isDark -> androidx.compose.ui.graphics.Color(0xFF1A1E28)
        isDark -> androidx.compose.ui.graphics.Color(0xFF13161C)
        else -> androidx.compose.ui.graphics.Color(0xFFF4F6F8)
    }
    val barFg = if (isDark) androidx.compose.ui.graphics.Color(0xFFF3F4F6) else androidx.compose.ui.graphics.Color(0xFF161A22)
    val barSubFg = if (isDark) androidx.compose.ui.graphics.Color(0xFFA1A8B5) else androidx.compose.ui.graphics.Color(0xFF4F5665)
    val barBorder = if (isDark) androidx.compose.ui.graphics.Color(0xFF232833) else androidx.compose.ui.graphics.Color(0xFFD9DCE2)
    val currentPageTitle = do_.linux.lindo.core.network.webPageToolbarLabel(
        initialUrl, pendingUrl ?: initialUrl
    )

    do_.linux.lindo.ui.VerificationPageSurface(
        verification = isVerificationFlow,
        expanded = verificationExpanded,
        onDismiss = ::handleUserDismiss
    ) {
        Column(Modifier.fillMaxSize().background(barBg)) {
            if (isVerificationFlow) {
                // 紧凑无分割线「🛡️ 安全确认」顶栏（与 PC 端视觉严格一致）
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .zIndex(1f)
                        .background(barBg)
                        .padding(start = 16.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    androidx.compose.material3.Icon(
                        imageVector = do_.linux.lindo.ui.components.LinDoIcons.ShieldCheck,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = do_.linux.lindo.ui.LocalPalette.current.brandGold
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = "安全确认",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = barFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    androidx.compose.material3.IconButton(
                        onClick = ::retryPage,
                        modifier = Modifier.size(34.dp).testTag("verify_modal_refresh_button")
                    ) {
                        androidx.compose.material3.Icon(
                            imageVector = do_.linux.lindo.ui.components.LinDoIcons.Refresh,
                            contentDescription = LinDoAuthCopy.REFRESH_WEB_PAGE.text,
                            modifier = Modifier.size(15.dp),
                            tint = barSubFg
                        )
                    }
                    androidx.compose.material3.IconButton(
                        onClick = ::handleUserDismiss,
                        modifier = Modifier.size(34.dp).testTag("verify_modal_close_button")
                    ) {
                        androidx.compose.material3.Icon(
                            imageVector = do_.linux.lindo.ui.components.LinDoIcons.Close,
                            contentDescription = LinDoAuthCopy.CLOSE_WEB_PAGE.text,
                            modifier = Modifier.size(15.5.dp),
                            tint = barSubFg
                        )
                    }
                }
                if (showVerifyChannelRepairHint && !completed) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(barBorder.copy(alpha = 0.55f))
                            .clickable {
                                reloadVerificationPage()
                            }
                            .padding(horizontal = 16.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "页面加载较慢，可以继续等待或重新加载",
                            fontSize = 12.sp,
                            color = barSubFg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "重新加载",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = do_.linux.lindo.ui.LocalPalette.current.brandGold,
                            maxLines = 1
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .zIndex(1f)
                        .background(barBg)
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    androidx.compose.material3.IconButton(onClick = ::handleUserDismiss) {
                        androidx.compose.material3.Icon(
                            imageVector = do_.linux.lindo.ui.components.LinDoIcons.Close,
                            contentDescription = LinDoAuthCopy.CLOSE_WEB_PAGE.text,
                            modifier = Modifier.size(18.dp),
                            tint = barFg
                        )
                    }
                    Text(
                        text = currentPageTitle,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Normal,
                        color = barSubFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    androidx.compose.material3.IconButton(onClick = ::retryPage) {
                        androidx.compose.material3.Icon(
                            imageVector = do_.linux.lindo.ui.components.LinDoIcons.Refresh,
                            contentDescription = LinDoAuthCopy.REFRESH_WEB_PAGE.text,
                            modifier = Modifier.size(16.5.dp),
                            tint = barSubFg
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(0.5.dp)
                        .zIndex(1f)
                        .background(barBorder)
                )

                Box(Modifier.fillMaxWidth().height(2.dp)) {
                    if (pageProgress in 0..99 && pageLoadError == null) {
                        androidx.compose.material3.LinearProgressIndicator(
                            progress = { pageProgress / 100f }, modifier = Modifier.fillMaxSize(),
                            color = do_.linux.lindo.ui.LocalPalette.current.accent,
                            trackColor = androidx.compose.ui.graphics.Color.Transparent
                        )
                    }
                }
            }

            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds(), contentAlignment = Alignment.Center) {
                if (!rendererGone) androidx.compose.runtime.key(modalWebViewGeneration) {
                    AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        // Explicit forceRefresh from Settings MUST NOT reuse a pre-purge handoff WebView
                        val handedOff = if (isVerificationFlow && !effectiveForceRefresh) MainActivity.takeHandoffVerifyWebView() else null
                        if (handedOff != null) {
                            MainActivity.consumeLastTakenHandoffMetadata()?.let { meta ->
                                handoffMeta = meta
                                onHandoffMetadataResolved?.invoke(meta)
                            }
                            usedHandoffWebView = true
                            staleClearancePurgedInModal = true
                            challengeSeenInModal = true
                            challengeWidgetMounted = true
                            interactiveChallengeActive = true
                            if (handedOff.progress >= 100) {
                                loginDocumentReady = true
                            } else {
                                val handoffEpoch = loginNavigationEpoch
                                handedOff.evaluateJavascript(
                                    "typeof document !== 'undefined' && !!document && document.readyState !== 'loading'"
                                ) { rawReady ->
                                    if (handoffEpoch == loginNavigationEpoch && webViewRef === handedOff && rawReady == "true") {
                                        loginDocumentReady = true
                                    }
                                }
                            }
                            pageProgress = 100
                        }
                        (handedOff ?: WebView(ctx)).apply {
                            if (handedOff == null) {
                                MainActivity.bindWebViewToActiveProfile(this)
                            }
                            isFocusable = true
                            isFocusableInTouchMode = true
                            alpha = 1f
                            setBackgroundColor(barBg.toArgb())
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            val cleanUa = settings.userAgentString
                            UserApiKeyAuthManager.customUserAgent = cleanUa

                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                databaseEnabled = true
                                // 保持 WebView 原生 User-Agent 与 Sec-CH-UA Client Hints 完全一致，不暴露任何 window.LinDoJsBridge 全局变量；
                                // 统一使用原生移动端 CSS 视口渲染，避免登录流与验证流切换桌面级 980px 视口引发视口特征突变。
                                useWideViewPort = false
                                loadWithOverviewMode = false
                                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            }

                            val cookieManager = MainActivity.currentWebViewCookieManager()
                            cookieManager.setAcceptCookie(true)
                            cookieManager.setAcceptThirdPartyCookies(this, true)
                            if (isVerificationFlow &&
                                handedOff == null &&
                                androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)
                            ) {
                                runCatching {
                                    androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                                        this,
                                        buildVerificationCompactFrameJs(isDark),
                                        setOf("https://linux.do")
                                    )
                                }
                            }

                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    if (view === webViewRef) pageProgress = newProgress
                                }
                                override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage?): Boolean {
                                    val msg = consoleMessage?.message().orEmpty()
                                    if (isVerificationFlow && viewOrSelfMatches()) {
                                        if (msg == "__lindo_cf_widget_dom__" || msg == "__lindo_cf_interactive_begin__") {
                                            challengeSeenInModal = true
                                            challengeWidgetMounted = true
                                            if (!isHoldingPostChallengeConfirmMask()) {
                                                verificationNavigatingAway = false
                                            }
                                            showVerifyChannelRepairHint = false
                                            interactiveChallengeActive = true
                                            return true
                                        }
                                        if (msg == "__lindo_cf_unloading__") {
                                            if (interactiveChallengeActive || challengeWidgetMounted) {
                                                verificationNavigatingAway = true
                                            }
                                            return true
                                        }
                                    }
                                    return super.onConsoleMessage(consoleMessage)
                                }
                                private fun viewOrSelfMatches(): Boolean = !completed && webViewRef != null
                                override fun onShowFileChooser(
                                    webView: WebView?,
                                    filePathCallback: ValueCallback<Array<Uri>>?,
                                    fileChooserParams: FileChooserParams?
                                ): Boolean {
                                    val handler = onLaunchFileChooser ?: return false
                                    return handler(filePathCallback, fileChooserParams)
                                }
                            }

                            setDownloadListener { url, _, _, _, _ ->
                                if (!url.isNullOrBlank()) {
                                    UserApiKeyAuthManager.openExternalUrlLauncher?.invoke(url)
                                }
                            }

                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): android.webkit.WebResourceResponse? {
                                    if (request != null) {
                                        MainActivity.webViewTestInterceptor?.intercept(MainActivity.WebViewHostRole.INTERACTIVE_MODAL, request)?.let { return it }
                                    }
                                    return super.shouldInterceptRequest(view, request)
                                }
                                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                    if (webViewRef === view) {
                                        webViewRef = null
                                        rendererGone = true
                                        pageLoadError = LinDoAuthCopy.WEB_MODAL_CRASHED.text
                                    }
                                    releaseNativeWebView(view, rendererGone = true)
                                    return true
                                }
                                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                    super.onReceivedError(view, request, error)
                                    if (view === webViewRef && request?.isForMainFrame == true) {
                                        val code = error?.errorCode ?: WebViewClient.ERROR_UNKNOWN
                                        // 忽略 Cloudflare Turnstile 挑战表单提交重定向中断时偶发上报的 ERROR_UNKNOWN (-1)，防止误盖错误遮罩导致重复刷新
                                        if (isVerificationFlow && code == WebViewClient.ERROR_UNKNOWN && request.isRedirect) {
                                            return
                                        }
                                        val failedUrl = request.url.toString()
                                        if (failedUrl == pendingUrl || failedUrl == view?.url || request.isRedirect) {
                                            pendingUrl = failedUrl
                                            pageLoadError = LinDoCommonCopy.NETWORK_CONNECTION_FAILED.text
                                        }
                                    }
                                }

                                override fun onReceivedSslError(
                                    view: WebView?,
                                    handler: android.webkit.SslErrorHandler?,
                                    error: android.net.http.SslError?
                                ) {
                                    val host = error?.url?.let { runCatching { Uri.parse(it).host }.getOrNull() }
                                    if (do_.linux.lindo.ech.EchGatewayManager.verifyWebViewSslError(error, host)) {
                                        handler?.proceed()
                                    } else {
                                        handler?.cancel()
                                    }
                                }

                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    val target = request?.url?.toString() ?: return false
                                    if (target.startsWith("discourse://auth_redirect", ignoreCase = true) ||
                                        target.startsWith("lindo://auth_redirect", ignoreCase = true)
                                    ) {
                                        // The shared OTP collector is the sole consumer of this one-time token.
                                        if (!UserApiKeyAuthManager.handleAuthRedirectUri(target)) {
                                            pageLoadError = "授权已失效，请重新登录"
                                        }
                                        return true
                                    }
                                    val scheme = request.url?.scheme?.lowercase().orEmpty()
                                    if (scheme == "blob" || scheme == "data" || scheme == "about" || scheme == "javascript") {
                                        return false
                                    }
                                    if (scheme == "intent") {
                                        runCatching {
                                            val parsedIntent = Intent.parseUri(target, Intent.URI_INTENT_SCHEME).apply {
                                                addCategory(Intent.CATEGORY_BROWSABLE)
                                                component = null
                                                selector = null
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                            val fallbackUrl = parsedIntent.getStringExtra("browser_fallback_url")
                                            try {
                                                view?.context?.startActivity(parsedIntent)
                                            } catch (_: android.content.ActivityNotFoundException) {
                                                if (!fallbackUrl.isNullOrBlank() &&
                                                    (fallbackUrl.startsWith("https://", ignoreCase = true) ||
                                                        fallbackUrl.startsWith("http://", ignoreCase = true))
                                                ) {
                                                    view?.loadUrl(fallbackUrl)
                                                }
                                            }
                                        }
                                        return true
                                    }
                                    if (scheme.isNotBlank() && scheme != "http" && scheme != "https") {
                                        UserApiKeyAuthManager.openExternalUrlLauncher?.invoke(target)
                                        return true
                                    }
                                    if (view === webViewRef && request.isForMainFrame && !request.isRedirect &&
                                        (scheme == "http" || scheme == "https")
                                    ) {
                                        pendingUrl = target
                                        pageLoadError = null
                                    }
                                    return false
                                }

                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    super.onPageStarted(view, url, favicon)
                                    if (view === webViewRef) {
                                        pageProgress = 0
                                        loginDocumentReady = false
                                        loginNavigationEpoch++
                                        loginProbeRunning = false
                                        verificationProbeStartedAtMs = 0L
                                        confirmingLogin = false
                                        challengeOrigin404Reached = false
                                        origin404CsrfCheckBusyAtMs = 0L
                                        postChallengeDocReadyAtMs = 0L
                                        forceRefreshCsrfStatus = null
                                        forceRefreshCsrfChallenged = false
                                        forceRefreshCsrfValue = null
                                        forceRefreshCsrfProbeStartedAtMs = 0L
                                        rotatedCfProbeStartedAtMs = 0L
                                        rotatedCfConfirmInFlight = false
                                        if (isVerificationFlow) {
                                            if (challengeSeenInModal || interactiveChallengeActive) {
                                                postChallengeNavCount++
                                                lastPostChallengeNavAtMs = System.currentTimeMillis()
                                                verificationNavigatingAway = true
                                            }
                                            interactiveChallengeActive = false
                                            challengeWidgetMounted = false
                                            challengeStageMounted = false
                                            verificationPageSettledVisible = false
                                            showVerifyChannelRepairHint = false
                                        }
                                        if (url != null &&
                                            (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))
                                        ) {
                                            pendingUrl = url
                                        }
                                        pageLoadError = null
                                    }
                                }

                                override fun onReceivedHttpError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    errorResponse: android.webkit.WebResourceResponse?
                                ) {
                                    super.onReceivedHttpError(view, request, errorResponse)
                                    if (view === webViewRef && request?.isForMainFrame == true) {
                                        val status = errorResponse?.statusCode ?: 0
                                        if (status in setOf(502, 504)) {
                                            pendingUrl = request.url.toString()
                                            pageLoadError = LinDoCommonCopy.NETWORK_CONNECTION_FAILED.text
                                            return
                                        }
                                        if (isVerificationFlow &&
                                            request.url?.host.equals("linux.do", ignoreCase = true) &&
                                            status == 404 &&
                                            errorResponse?.responseHeaders?.entries?.none {
                                                it.key.equals("cf-mitigated", ignoreCase = true) &&
                                                    it.value.contains("challenge", ignoreCase = true)
                                            } != false
                                        ) {
                                            challengeOrigin404Reached = true
                                            interactiveChallengeActive = false
                                            val rawNow = runCatching { cookieManager.getCookie("https://linux.do").orEmpty() }.getOrDefault("")
                                            val rotatedNow = CfClearanceAuthority.selectRotatedVerifyCandidate(
                                                observedClearances = getAllCookieValues(rawNow, "cf_clearance"),
                                                initialClearances = currentEffectiveInitialClearances(),
                                                purgedStaleClearances = purgedStaleClearances,
                                                probedFailedClearances = probedFailedClearances
                                            )
                                            val canRestoreUnchallengedBackup = !effectiveForceRefresh &&
                                                !keptRecentRotatedClearanceOnOpen &&
                                                !challengeSeenInModal &&
                                                !currentEffectiveOpenedClearance().isNullOrBlank() &&
                                                !currentEffectiveOpenedWasChallenged()
                                            if (rotatedNow != null || canRestoreUnchallengedBackup) {
                                                completeSiteVerification()
                                            } else {
                                                // 零票或保留新票命中 404 时保持恢复遮罩，等待 onPageCommitVisible / onPageFinished 执行同源 `/session/csrf.json` XHR 实测确认
                                                verificationNavigatingAway = true
                                            }
                                        }
                                    }
                                }

                                override fun onPageCommitVisible(view: WebView?, url: String?) {
                                    super.onPageCommitVisible(view, url)
                                    if (view === webViewRef) {
                                        loginDocumentReady = true
                                        if (isVerificationFlow) {
                                            if (currentCandidatePostChallengeNavs() >= 1 && postChallengeDocReadyAtMs == 0L) {
                                                postChallengeDocReadyAtMs = System.currentTimeMillis()
                                            }
                                            view?.evaluateJavascript(buildVerificationCompactFrameJs(isDark), null)
                                        }
                                    }
                                    tryExtractSessionAndComplete(view)
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    if (view === webViewRef && url == view?.url) {
                                        loginDocumentReady = true
                                        if (isVerificationFlow) {
                                            if (currentCandidatePostChallengeNavs() >= 1 && postChallengeDocReadyAtMs == 0L) {
                                                postChallengeDocReadyAtMs = System.currentTimeMillis()
                                            }
                                            view?.evaluateJavascript(buildVerificationCompactFrameJs(isDark), null)
                                        }
                                    }
                                    tryExtractSessionAndComplete(view, isPageFinished = true)
                                }
                            }

                            webViewRef = this
                        }
                    },
                    update = { view ->
                        view.importantForAccessibility = if (pageLoadError != null) {
                            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        } else {
                            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                        }
                    },
                    onRelease = { view ->
                        if (webViewRef === view) webViewRef = null
                        if (!rendererGone) releaseNativeWebView(view)
                    }
                )
                }
                val showRecoveryConfirmMaskNow = isVerificationFlow && (completed || verificationNavigatingAway) && pageLoadError == null
                val candidatePostChallengeNavsForMask = currentCandidatePostChallengeNavs()
                androidx.compose.runtime.SideEffect {
                    if (candidatePostChallengeNavsForMask >= 1 && showRecoveryConfirmMaskNow) {
                        sawPostChallengeConfirmMaskInModal = true
                    } else if (sawPostChallengeConfirmMaskInModal && candidatePostChallengeNavsForMask >= 1 && !completed && pageLoadError == null && !showRecoveryConfirmMaskNow) {
                        MainActivity.postChallengeMaskDropCountForTest++
                    }
                }
                if ((confirmingLogin || (isVerificationFlow && (completed || verificationNavigatingAway || (!interactiveChallengeActive && !verificationPageSettledVisible && !showVerifyChannelRepairHint)))) && pageLoadError == null) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .let { mod -> if (showRecoveryConfirmMaskNow) mod.testTag("verify_modal_recovery_mask") else mod }
                            .background(barBg)
                            .pointerInput(Unit) {
                                awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        LinDoLoadingIndicator(
                            label = when {
                                isVerificationFlow && (completed || verificationNavigatingAway) -> "安全确认已完成，正在恢复…"
                                isVerificationFlow -> "正在加载安全确认…"
                                else -> "正在完成登录…"
                            }
                        )
                    }
                }
                val loadError = pageLoadError
                if (loadError != null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Box(Modifier.matchParentSize().background(barBg).pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) awaitPointerEvent().changes.forEach { it.consume() }
                            }
                        })
                        CompositionLocalProvider(LocalLinDoDarkTheme provides isDark) {
                            if (isLoginFlow) {
                                LinDoMascotLoginTransitionView(
                                    isDark = isDark, progress = Float.NaN, statusTitle = loadError,
                                    onCancel = onDismiss, onRetry = ::retryPage
                                )
                            } else {
                                LinDoStatePanel(
                                    state = LinDoMascotState.NetworkError, detail = loadError, onRetry = ::retryPage
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun decodeJsStringResult(raw: String?): String? {
    if (raw.isNullOrBlank() || raw == "null") return null
    return runCatching {
        JSONObject("{\"v\":$raw}").optString("v")
    }.getOrNull()
}
