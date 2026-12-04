package do_.linux.lindo.gecko

import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.SystemClock
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import do_.linux.lindo.ExternalDownloadHandler
import do_.linux.lindo.MainActivity
import do_.linux.lindo.SiteAttachmentDownloadControl
import do_.linux.lindo.core.connect.UserPresenceService
import do_.linux.lindo.core.diagnostics.DiagnosticCategory
import do_.linux.lindo.core.diagnostics.LinDoDiagnosticLogger
import do_.linux.lindo.core.network.AndroidVerificationEnginePolicy
import do_.linux.lindo.core.network.AuthenticatedUserProfile
import do_.linux.lindo.core.network.CookieSentinel
import do_.linux.lindo.core.network.NetworkRecoveryPolicy
import do_.linux.lindo.core.network.UserApiKeyAuthManager
import do_.linux.lindo.core.network.WebPagePurpose
import do_.linux.lindo.core.network.webPagePurpose
import do_.linux.lindo.core.network.webPageToolbarLabel
import do_.linux.lindo.core.site.LinuxDoSiteRules
import do_.linux.lindo.ui.LocalPalette
import do_.linux.lindo.ui.VerificationModalScaffold
import do_.linux.lindo.ui.WebModalInlineBanner
import do_.linux.lindo.ui.verificationModalSurfaceColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.WebResponse
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val VERIFICATION_HELP_DELAY_MS = 12_000L
private const val SHOW_HELP_AFTER_CHALLENGES = 3
private const val RELOAD_DEBOUNCE_MS = 700L
private const val RELOAD_IN_FLIGHT_MAX_MS = 5_000L
private val CF_RAY_REGEX = Regex("[a-fA-F0-9]{12,24}(?:-[A-Za-z0-9]{2,8})?")

private class ModalGeckoSessionHolder(
    val session: GeckoSession,
    val pagePort: GeckoPagePortHandle?,
    val hasCommittedDocument: AtomicBoolean = AtomicBoolean(false)
) {
    val initialLoadFired = AtomicBoolean(false)
    val attachedView = AtomicReference<GeckoView?>(null)
}

@Composable
internal fun AndroidGeckoWebModal(
    initialUrl: String,
    onDismiss: (GeckoSession?) -> Unit,
    onLoginSuccess: (GeckoSession?) -> Unit,
    verifyPageUrl: String? = null
) {
    val purpose = remember(initialUrl) { webPagePurpose(initialUrl) }
    val verifying = purpose == WebPagePurpose.VERIFICATION
    val login = purpose == WebPagePurpose.LOGIN
    val forumUrl = remember(initialUrl, verifyPageUrl) {
        AndroidVerificationEnginePolicy.resolveVerificationStartUrl(verifyPageUrl)
    }
    val startUrl = if (verifying) forumUrl else initialUrl
    val context = LocalContext.current
    val palette = LocalPalette.current
    val surfaceColorArgb = verificationModalSurfaceColor(palette, verifying).toArgb()
    val isDark = palette.isDark
    val isDebuggable = remember(context) {
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }
    val modalScope = rememberCoroutineScope()

    var sessionRecreationKey by remember(initialUrl) { mutableIntStateOf(0) }
    var reloadTrigger by remember(initialUrl) { mutableIntStateOf(0) }
    var challengeResponses by remember(initialUrl) { mutableIntStateOf(0) }
    var attempt by remember(initialUrl) { mutableIntStateOf(0) }
    var slow by remember(initialUrl) { mutableStateOf(false) }
    val showRecovery = slow || challengeResponses >= SHOW_HELP_AFTER_CHALLENGES
    var sawChallenge by remember(initialUrl) { mutableStateOf(false) }
    var progress by remember(initialUrl) { mutableIntStateOf(15) }
    var isLoading by remember(initialUrl) { mutableStateOf(true) }
    var pageError by remember(initialUrl) { mutableStateOf<String?>(null) }
    var sessionCrashed by remember(initialUrl) { mutableStateOf(false) }
    var currentUrl by remember(initialUrl) { mutableStateOf(startUrl) }
    var host by remember(initialUrl) { mutableStateOf(Uri.parse(startUrl).host.orEmpty()) }
    var completed by remember(initialUrl) { mutableStateOf(false) }
    var dismissed by remember(initialUrl) { mutableStateOf(false) }
    var loginRetry by remember(initialUrl) { mutableIntStateOf(0) }
    var canRetryLookup by remember(initialUrl) { mutableStateOf(false) }
    var loginHint by remember(initialUrl) { mutableStateOf<String?>(null) }

    val epochGate = remember(initialUrl) { AndroidVerificationEnginePolicy.VerificationEpochGate() }
    val probeEvents = remember(initialUrl) { Channel<Long>(Channel.CONFLATED) }
    val lastReloadAtNs = remember(initialUrl) { AtomicLong(0L) }
    val reloadInFlight = remember(initialUrl) { AtomicBoolean(false) }
    val reloadInFlightSinceNs = remember(initialUrl) { AtomicLong(0L) }
    val pendingForcePurgeOnReload = remember(initialUrl) { AtomicBoolean(false) }
    val externalDownloadHandlerRef = remember(initialUrl) { AtomicReference<ExternalDownloadHandler?>(null) }
    val pendingFilePromptRef = remember(initialUrl) {
        AtomicReference<Pair<GeckoSession.PromptDelegate.FilePrompt, GeckoResult<GeckoSession.PromptDelegate.PromptResponse>>?>(null)
    }

    val onClose by rememberUpdatedState(onDismiss)
    val onSuccess by rememberUpdatedState(onLoginSuccess)

    val filePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { activityResult ->
        val pending = pendingFilePromptRef.getAndSet(null) ?: return@rememberLauncherForActivityResult
        val (prompt, geckoResult) = pending
        if (activityResult.resultCode != Activity.RESULT_OK) {
            runCatching { geckoResult.complete(prompt.dismiss()) }
            return@rememberLauncherForActivityResult
        }
        val data = activityResult.data
        val uris = buildList {
            data?.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let(::add)
                }
            }
            if (isEmpty()) {
                data?.data?.let(::add)
            }
        }
        if (uris.isEmpty()) {
            runCatching { geckoResult.complete(prompt.dismiss()) }
            return@rememberLauncherForActivityResult
        }
        runCatching {
            val response = if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE) {
                prompt.confirm(context, uris.toTypedArray())
            } else {
                prompt.confirm(context, uris.first())
            }
            geckoResult.complete(response)
        }.onFailure {
            runCatching { geckoResult.complete(prompt.dismiss()) }
        }
    }

    // Create GeckoSession OUTSIDE VerificationModalScaffold / BoxWithConstraints so multi-pass subcomposition
    // can never double-fire pre-verify clearance checks or double-load the initial URL.
    val sessionHolder = remember(initialUrl, sessionRecreationKey) {
        val runtime = GeckoRuntimeHost.ensureRuntime(
            context = context.applicationContext,
            isDark = isDark,
            isDebuggable = isDebuggable
        )
        val settings = GeckoSessionSettings.Builder()
            .useTrackingProtection(false)
            .build()
        val session = GeckoSession(settings)
        val hasCommittedDocumentRef = AtomicBoolean(false)
        val pagePortRef = AtomicReference<GeckoPagePortHandle?>(null)

        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLoadRequest(
                s: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny> {
                val uri = request.uri
                if (initialUrl.equals("about:crashcontent", ignoreCase = true) &&
                    uri.equals("about:crashcontent", ignoreCase = true)
                ) {
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW)
                }
                val scheme = runCatching { Uri.parse(uri).scheme }.getOrNull()
                val allowed = AndroidVerificationEnginePolicy.shouldAllowModalNavigation(
                    isForMainFrame = true,
                    scheme = scheme,
                    fullUrl = uri
                )
                return GeckoResult.fromValue(if (allowed) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
            }

            override fun onSubframeLoadRequest(
                s: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny> = GeckoResult.fromValue(AllowOrDeny.ALLOW)

            override fun onLocationChange(
                s: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean
            ) {
                val target = url.orEmpty()
                if (target.isNotBlank()) {
                    currentUrl = target
                    MainActivity.activeModalUrl = target
                    val nextHost = runCatching { Uri.parse(target).host.orEmpty() }.getOrDefault("")
                    if (nextHost.isNotBlank()) host = nextHost
                }
            }

            override fun onNewSession(s: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                val scheme = runCatching { Uri.parse(uri).scheme }.getOrNull()
                if (AndroidVerificationEnginePolicy.shouldAllowModalNavigation(
                        isForMainFrame = true,
                        scheme = scheme,
                        fullUrl = uri
                    )
                ) {
                    s.loadUri(uri)
                }
                return GeckoResult.fromValue(null)
            }

            override fun onLoadError(
                s: GeckoSession,
                uri: String?,
                error: WebRequestError
            ): GeckoResult<String>? {
                if (completed || dismissed) return GeckoResult.fromValue(null)
                val failedUrl = uri.orEmpty()
                if (failedUrl.startsWith("about:crashcontent", ignoreCase = true)) {
                    return GeckoResult.fromValue(null)
                }
                if (error.code == WebRequestError.ERROR_UNKNOWN_PROTOCOL) {
                    return GeckoResult.fromValue(null)
                }
                epochGate.onMainFrameNetworkError(epochGate.currentEpoch())
                reloadInFlight.set(false)
                isLoading = false
                progress = 100
                pageError = "页面加载失败，请检查网络后重新加载。"
                LinDoDiagnosticLogger.warn(
                    DiagnosticCategory.NETWORK,
                    "SiteVerify",
                    "Visible page network error (cat=${error.category}, code=${error.code}, verifying=$verifying, host=${runCatching { Uri.parse(failedUrl).host.orEmpty() }.getOrDefault("")})"
                )
                return GeckoResult.fromValue(null)
            }
        }

        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(s: GeckoSession, url: String) {
                pagePortRef.get()?.resetForNavigation()
                currentUrl = url
                MainActivity.activeModalUrl = url
                val nextHost = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")
                if (nextHost.isNotBlank()) host = nextHost
                isLoading = true
                progress = progress.coerceAtLeast(10)
                pageError = null
                if (verifying) {
                    val epoch = epochGate.onPageStarted(url)
                    LinDoDiagnosticLogger.info(
                        DiagnosticCategory.NETWORK,
                        "SiteVerify",
                        "Visible page navigation (page=$epoch, forumHost=${host == "linux.do"})"
                    )
                }
            }

            override fun onPageStop(s: GeckoSession, success: Boolean) {
                reloadInFlight.set(false)
                isLoading = false
                progress = 100
                if (success) {
                    hasCommittedDocumentRef.set(true)
                }
                if (verifying && success) {
                    val epoch = epochGate.currentEpoch()
                    epochGate.onMainFrameFinished(epoch)
                    probeEvents.trySend(epoch)
                }
            }

            override fun onProgressChange(s: GeckoSession, progressVal: Int) {
                progress = progressVal.coerceIn(0, 100)
                if (progressVal >= 100) {
                    isLoading = false
                }
            }
        }

        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(s: GeckoSession, title: String?) {
                MainActivity.activeModalTitle = title.orEmpty()
            }

            override fun onFirstContentfulPaint(s: GeckoSession) {
                hasCommittedDocumentRef.set(true)
                if (!verifying) return
                val epoch = epochGate.currentEpoch()
                epochGate.onMainFrameCommitted(epoch)
                if (epochGate.shouldEvaluateCommittedForum(epoch)) {
                    probeEvents.trySend(epoch)
                }
            }

            override fun onCrash(s: GeckoSession) {
                LinDoDiagnosticLogger.error(
                    DiagnosticCategory.SYSTEM,
                    "SiteVerify",
                    "Modal GeckoSession content process crashed (verifying=$verifying)"
                )
                reloadInFlight.set(false)
                sessionCrashed = true
                isLoading = false
                progress = 100
                pageError = "页面渲染异常中断，请点击重新加载。"
            }

            override fun onKill(s: GeckoSession) {
                LinDoDiagnosticLogger.error(
                    DiagnosticCategory.SYSTEM,
                    "SiteVerify",
                    "Modal GeckoSession content process killed (verifying=$verifying)"
                )
                reloadInFlight.set(false)
                sessionCrashed = true
                isLoading = false
                progress = 100
                pageError = "页面渲染异常中断，请点击重新加载。"
            }

            override fun onExternalResponse(s: GeckoSession, response: WebResponse) {
                val handler = externalDownloadHandlerRef.get()
                if (!verifying && !login && handler != null) {
                    handler.onExternalResponse(response)
                } else {
                    modalScope.launch(Dispatchers.IO) {
                        runCatching { response.body?.close() }
                    }
                }
            }
        }

        session.promptDelegate = object : GeckoSession.PromptDelegate {
            override fun onFilePrompt(
                s: GeckoSession,
                prompt: GeckoSession.PromptDelegate.FilePrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                pendingFilePromptRef.getAndSet(prompt to result)?.let { (oldPrompt, oldResult) ->
                    runCatching { oldResult.complete(oldPrompt.dismiss()) }
                }
                val allowMultiple = prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE
                val validMimes = prompt.mimeTypes
                    ?.mapNotNull { it?.trim()?.takeIf { m -> m.isNotEmpty() } }
                    .orEmpty()
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = if (validMimes.size == 1) validMimes.first() else "*/*"
                    if (validMimes.size > 1) {
                        putExtra(Intent.EXTRA_MIME_TYPES, validMimes.toTypedArray())
                    }
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
                }
                runCatching {
                    filePickerLauncher.launch(intent)
                }.onFailure {
                    pendingFilePromptRef.compareAndSet(prompt to result, null)
                    runCatching { result.complete(prompt.dismiss()) }
                }
                return result
            }
        }

        session.open(runtime)
        session.setActive(UserPresenceService.isForeground)
        val pagePort = if (verifying || login) {
            GeckoRuntimeHost.attachPageObserver(session) {
                if (verifying && !completed && !dismissed) {
                    val ep = epochGate.currentEpoch()
                    if (epochGate.shouldEvaluateCommittedForum(ep)) {
                        probeEvents.trySend(ep)
                    }
                }
            }
        } else {
            null
        }
        pagePortRef.set(pagePort)
        ModalGeckoSessionHolder(
            session = session,
            pagePort = pagePort,
            hasCommittedDocument = hasCommittedDocumentRef
        )
    }

    LaunchedEffect(isDark) {
        GeckoRuntimeHost.updatePreferredColorScheme(isDark)
    }

    fun completeWithUserObject(u: JSONObject, rawCookies: String) {
        if (completed || dismissed) return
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
        CookieSentinel.syncFromAuthoritativeBrowserCookieString(rawCookies)
        LinDoDiagnosticLogger.info(DiagnosticCategory.AUTH, "WebLogin", "Session authenticated via in-app GeckoView")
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
        onSuccess(sessionHolder.session)
    }

    suspend fun finishVerification() {
        if (completed || dismissed) return
        completed = true
        NetworkRecoveryPolicy.androidVerifying = false
        runCatching { sessionHolder.session.stop() }
        val snapshot = withTimeoutOrNull(1_500L) {
            runCatching { GeckoCookieStore.readSnapshot("https://linux.do/") }.getOrNull()
        }
        if (snapshot != null && snapshot.rawHeader.isNotEmpty()) {
            CookieSentinel.syncFromAuthoritativeBrowserCookieString(snapshot.rawHeader, verified = true)
        }
        onSuccess(sessionHolder.session)
    }

    fun closePage() {
        if (completed || dismissed) return
        dismissed = true
        if (verifying) NetworkRecoveryPolicy.androidVerifying = false
        onClose(sessionHolder.session)
    }

    fun triggerReload() {
        if (completed || dismissed) return
        val nowNs = System.nanoTime()
        val lastNs = lastReloadAtNs.get()
        if (lastNs != 0L && (nowNs - lastNs) / 1_000_000L < RELOAD_DEBOUNCE_MS) {
            return
        }
        if (reloadInFlight.get() && pageError == null &&
            (nowNs - reloadInFlightSinceNs.get()) / 1_000_000L < RELOAD_IN_FLIGHT_MAX_MS
        ) {
            return
        }
        lastReloadAtNs.set(nowNs)
        reloadInFlight.set(true)
        reloadInFlightSinceNs.set(nowNs)

        slow = false
        attempt++
        val hadChallenge = challengeResponses > 0 || sawChallenge
        challengeResponses = 0
        pageError = null
        isLoading = true
        progress = 15

        if (sessionCrashed || !sessionHolder.session.isOpen) {
            sessionCrashed = false
            reloadInFlight.set(false)
            pendingForcePurgeOnReload.set(false)
            reloadTrigger = 0
            sessionRecreationKey++
            return
        }
        if (verifying) {
            LinDoDiagnosticLogger.info(DiagnosticCategory.NETWORK, "SiteVerify", "User reloaded the verification page")
            pendingForcePurgeOnReload.set(hadChallenge)
            reloadTrigger++
        } else {
            if (currentUrl.isBlank()) {
                sessionHolder.session.loadUri(startUrl)
            } else {
                sessionHolder.session.reload()
            }
        }
    }

    BackHandler { closePage() }

    DisposableEffect(initialUrl) {
        if (verifying) {
            NetworkRecoveryPolicy.androidVerifying = true
            LinDoDiagnosticLogger.info(
                DiagnosticCategory.NETWORK,
                "SiteVerify",
                "Visible verification page opened (engine=geckoview, target=${LinDoDiagnosticLogger.sanitizeUrl(startUrl)})"
            )
        }
        onDispose {
            probeEvents.close()
            if (verifying) {
                NetworkRecoveryPolicy.androidVerifying = false
                LinDoDiagnosticLogger.info(
                    DiagnosticCategory.NETWORK,
                    "SiteVerify",
                    "Visible verification page closed (forumReached=$completed, challengeObserved=$sawChallenge)"
                )
            }
        }
    }

    DisposableEffect(sessionHolder) {
        MainActivity.activeModalSession = sessionHolder.session
        MainActivity.activeModalUrl = startUrl
        MainActivity.activeModalTitle = ""

        val unregisterHttp = if (verifying) {
            GeckoBridgeEngine.registerMainFrameHttpListener { event ->
                if (completed || dismissed) return@registerMainFrameHttpListener
                val parsed = runCatching { Uri.parse(event.url) }.getOrNull() ?: return@registerMainFrameHttpListener
                if (!parsed.scheme.equals("https", ignoreCase = true) ||
                    !parsed.host.equals("linux.do", ignoreCase = true)
                ) {
                    return@registerMainFrameHttpListener
                }
                if (parsed.path == "/__lindo_bridge__") return@registerMainFrameHttpListener
                if (event.statusCode in 200..399 && !event.isChallenge) {
                    // Clear any stale 403/429 pendingError buffered from a late previous-epoch event.
                    epochGate.onMainFrameHttpError(event.url, event.statusCode, challenged = false)
                    return@registerMainFrameHttpListener
                }
                if (event.statusCode < 400 && !event.isChallenge) return@registerMainFrameHttpListener

                // Synchronously record HTTP challenge/error into VerificationEpochGate to avoid race with FCP/onPageStop.
                epochGate.onMainFrameHttpError(event.url, event.statusCode, event.isChallenge)

                // Guardrail #1: mark observed cf_clearance challenged so explicit user reload purges stale clearance.
                if (event.isChallenge && (event.statusCode == 403 || event.statusCode == 429)) {
                    modalScope.launch {
                        runCatching { GeckoCookieStore.noteModalClearanceChallenged() }
                    }
                }
                modalScope.launch(Dispatchers.Main.immediate) {
                    if (completed || dismissed) return@launch
                    if (event.isChallenge) sawChallenge = true
                    if (event.isChallenge && (event.statusCode == 403 || event.statusCode == 429)) {
                        challengeResponses++
                    }
                    val ray = event.cfRay.takeIf { CF_RAY_REGEX.matches(it) }
                    LinDoDiagnosticLogger.info(
                        DiagnosticCategory.NETWORK,
                        "SiteVerify",
                        "Visible page HTTP error (status=${event.statusCode}, challenge=${event.isChallenge}, responses=$challengeResponses, ray=${ray ?: "none"})"
                    )
                }
            }
        } else {
            null
        }

        onDispose {
            unregisterHttp?.invoke()
            MainActivity.clearActiveModalSession(sessionHolder.session)
            pendingFilePromptRef.getAndSet(null)?.let { (prompt, res) ->
                runCatching { res.complete(prompt.dismiss()) }
            }
            sessionHolder.pagePort?.detach()
            sessionHolder.attachedView.getAndSet(null)?.let { view ->
                runCatching { view.releaseSession() }
            }
            runCatching { sessionHolder.session.stop() }
            runCatching { sessionHolder.session.close() }
        }
    }

    LaunchedEffect(verifying, attempt) {
        if (verifying) {
            delay(VERIFICATION_HELP_DELAY_MS)
            slow = true
        }
    }

    // Single-shot initial load per GeckoSession outside BoxWithConstraints subcomposition.
    LaunchedEffect(sessionHolder) {
        if (completed || dismissed) return@LaunchedEffect
        if (!sessionHolder.initialLoadFired.compareAndSet(false, true)) return@LaunchedEffect
        GeckoRuntimeHost.awaitExtension(timeoutMs = 5_000L)
        if (completed || dismissed || !sessionHolder.session.isOpen) return@LaunchedEffect
        if (verifying) {
            GeckoCookieStore.sanitizeStaleClearanceBeforeVerify(forcePurge = false)
            if (completed || dismissed || !sessionHolder.session.isOpen) return@LaunchedEffect
            sessionHolder.session.loadUri(forumUrl)
        } else {
            sessionHolder.session.loadUri(startUrl)
        }
    }

    // Explicit user reload for verification: purge challenged/stale cf_clearance before reloading.
    LaunchedEffect(sessionHolder, reloadTrigger) {
        if (reloadTrigger == 0 || !verifying) return@LaunchedEffect
        if (completed || dismissed) {
            reloadInFlight.set(false)
            return@LaunchedEffect
        }
        val forcePurge = pendingForcePurgeOnReload.getAndSet(false)
        try {
            if (forcePurge) {
                runCatching { GeckoCookieStore.noteModalClearanceChallenged() }
            }
            GeckoCookieStore.sanitizeStaleClearanceBeforeVerify(forcePurge = forcePurge)
            if (completed || dismissed || !sessionHolder.session.isOpen) {
                reloadInFlight.set(false)
                return@LaunchedEffect
            }
            sessionHolder.session.loadUri(forumUrl)
        } catch (_: Throwable) {
            reloadInFlight.set(false)
        }
    }

    // Isolated content-page-observer.js probe loop (zero page-world JS injection).
    LaunchedEffect(sessionHolder) {
        if (!verifying && !login) return@LaunchedEffect
        val pagePort = sessionHolder.pagePort ?: return@LaunchedEffect

        if (verifying) {
            var lastPageState = ""
            while (!completed && !dismissed && sessionHolder.session.isOpen) {
                var observedEpoch = runCatching { probeEvents.receive() }.getOrNull() ?: break
                var nullPortRetries = 0
                while (!completed && !dismissed && sessionHolder.session.isOpen) {
                    if (observedEpoch != epochGate.currentEpoch()) break
                    val probe = pagePort.probeVerify(timeoutMs = 1_500L)
                    if (completed || dismissed || !sessionHolder.session.isOpen) return@LaunchedEffect
                    if (observedEpoch != epochGate.currentEpoch()) break
                    val isChallenge = probe?.challenge == true
                    val isForum = probe?.forum == true
                    val pageState = when {
                        isChallenge -> "challenge"
                        isForum -> "forum"
                        else -> "waiting"
                    }
                    if (isChallenge) sawChallenge = true
                    if (probe != null) {
                        nullPortRetries = 0
                        if (pageState != lastPageState) {
                            lastPageState = pageState
                            val view = sessionHolder.attachedView.get()
                            LinDoDiagnosticLogger.info(
                                DiagnosticCategory.NETWORK,
                                "SiteVerify",
                                "Visible page state (state=$pageState, viewportPx=${view?.width ?: 0}x${view?.height ?: 0})"
                            )
                        }
                    }
                    if (epochGate.canCompleteVerification(
                            observedEpoch,
                            isForumDocument = isForum,
                            isChallengeDocument = isChallenge
                        )
                    ) {
                        finishVerification()
                        return@LaunchedEffect
                    }
                    // Zero probes during active Turnstile or after non-streaming load completes,
                    // except up to 2 bounded retries when probe == null (observer port swapping post-redirect).
                    val canRetryNullPort = probe == null && nullPortRetries < 2
                    if (isChallenge ||
                        host != "linux.do" ||
                        !epochGate.shouldEvaluateCommittedForum(observedEpoch) ||
                        (!isLoading && !canRetryNullPort)
                    ) {
                        break
                    }
                    if (probe == null && !isLoading) {
                        nullPortRetries++
                    }
                    val nextEvent = withTimeoutOrNull(500L) { probeEvents.receive() }
                    if (nextEvent != null) {
                        if (nextEvent != observedEpoch) nullPortRetries = 0
                        observedEpoch = nextEvent
                    }
                }
            }
            return@LaunchedEffect
        }

        // Login mode: probe isolated content-page-observer.js for authenticated user & verify _t cookie.
        var owner = UUID.randomUUID().toString()
        var handledRetry = loginRetry
        var identityReadySince = 0L
        while (!completed && !dismissed && sessionHolder.session.isOpen) {
            if (handledRetry != loginRetry) {
                handledRetry = loginRetry
                owner = UUID.randomUUID().toString()
            }
            val probe = pagePort.probeLogin(owner = owner, timeoutMs = 1_500L)
            if (completed || dismissed || !sessionHolder.session.isOpen) return@LaunchedEffect
            if (probe != null) {
                val state = probe.state
                canRetryLookup = state in setOf("guest", "lookupChallenge", "denied") ||
                    (state == "error" && !probe.hasRateLimitAttempt)
                loginHint = when (state) {
                    "guest" -> "站点尚未确认登录账号，完成网页登录后可重新确认。"
                    "lookupChallenge" -> "站点要求进一步确认，请按站点页面提示操作，完成后重新确认。"
                    "denied" -> "站点拒绝了登录状态查询，可重新确认。"
                    "error" -> if (probe.hasRateLimitAttempt) "站点暂时限制了登录状态查询，请稍后重试。"
                        else "暂时无法确认登录状态，可重新确认。"
                    else -> null
                }
                if (state == "ready") {
                    val userJson = probe.userJson
                    if (userJson != null) {
                        val snapshot = runCatching { GeckoCookieStore.readSnapshot("https://linux.do/") }.getOrNull()
                        if (snapshot != null && snapshot.hasValidCookie("_t")) {
                            completeWithUserObject(userJson, snapshot.rawHeader)
                        }
                    }
                    if (!completed) {
                        val now = SystemClock.elapsedRealtime()
                        if (identityReadySince == 0L) identityReadySince = now
                        if (now - identityReadySince >= 3_000L) {
                            loginHint = "站点已识别账号，浏览器尚未保存登录会话。可在此页继续等待或关闭后重新登录。"
                        }
                    }
                } else {
                    identityReadySince = 0L
                }
            }
            delay(250L)
        }
    }

    val toolbarTitle = if (verifying) "安全确认" else webPageToolbarLabel(initialUrl, currentUrl.ifBlank { startUrl })

    VerificationModalScaffold(
        purpose = purpose,
        host = host,
        toolbarTitle = toolbarTitle,
        progress = progress,
        isLoading = isLoading,
        expanded = false,
        showRecoveryHint = verifying && showRecovery,
        errorMessage = pageError,
        onReload = ::triggerReload,
        onDismiss = ::closePage,
        headerExtraContent = {
            loginHint?.let { hint ->
                WebModalInlineBanner(
                    message = hint,
                    actionLabel = if (canRetryLookup) "重新确认登录" else null,
                    onAction = if (canRetryLookup) {
                        {
                            canRetryLookup = false
                            loginHint = null
                            loginRetry++
                        }
                    } else null
                )
            }
            if (!verifying && !login) {
                val handler = SiteAttachmentDownloadControl {
                    // A direct attachment navigation leaves no document behind the save controls.
                    if (!sessionHolder.hasCommittedDocument.get()) closePage()
                }
                SideEffect {
                    externalDownloadHandlerRef.set(handler)
                }
            }
        }
    ) {
        key(sessionHolder) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { viewContext ->
                    GeckoView(viewContext).also { view ->
                        view.layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        // TextureView prevents SurfaceView from punching through rounded card corners / error overlay.
                        view.setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW)
                        view.coverUntilFirstPaint(surfaceColorArgb)
                        view.setBackgroundColor(surfaceColorArgb)
                        val prev = sessionHolder.attachedView.getAndSet(view)
                        if (prev != null && prev !== view) {
                            runCatching { prev.releaseSession() }
                        }
                        if (sessionHolder.session.isOpen) {
                            view.setSession(sessionHolder.session)
                        }
                    }
                },
                onRelease = { view ->
                    sessionHolder.attachedView.compareAndSet(view, null)
                    runCatching { view.releaseSession() }
                },
                update = { view ->
                    view.setBackgroundColor(surfaceColorArgb)
                }
            )
        }
    }
}
