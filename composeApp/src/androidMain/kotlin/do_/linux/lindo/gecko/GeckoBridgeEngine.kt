package do_.linux.lindo.gecko

import android.content.Context
import android.util.Base64
import do_.linux.lindo.core.diagnostics.DiagnosticCategory
import do_.linux.lindo.core.diagnostics.LinDoDiagnosticLogger
import do_.linux.lindo.core.network.AndroidBridgeTimeoutBudget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequestError
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

data class GeckoMainFrameHttpEvent(
    val url: String,
    val statusCode: Int,
    val cfMitigated: String,
    val cfRay: String,
    val isChallenge: Boolean,
    val timestampMs: Long = System.currentTimeMillis()
)

data class GeckoPageProbeResult(
    val state: String,
    val forum: Boolean = false,
    val challenge: Boolean = false,
    val widgetVisible: Boolean = false,
    val csrf: String = "",
    val guest: Boolean = false,
    val userJson: JSONObject? = null,
    val retryAfter: String = "",
    val hasRateLimitAttempt: Boolean = false
)

data class GeckoHttpResponse(
    val status: Int,
    val body: String,
    val cfMitigated: String = "",
    val retryAfter: String = "",
    val loggedOutHeader: String = "",
    val cfRay: String = "",
    val server: String = "",
    val csrfSource: String = "",
    val responseSource: String = "local",
    val targetDispatched: Boolean = false
)

data class GeckoBinaryResponse(
    val status: Int,
    val contentType: String,
    val bytes: ByteArray
)

enum class GeckoRequestRole {
    API_BRIDGE,
    INTERACTIVE_MODAL
}

data class GeckoTestResponse(
    val status: Int,
    val mimeType: String,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap()
)

fun interface GeckoTestInterceptor {
    fun intercept(
        role: GeckoRequestRole,
        method: String,
        url: String,
        headers: Map<String, String>,
        isMainFrame: Boolean
    ): GeckoTestResponse?
}

object GeckoBridgeEngine {
    const val REBUILD_ABORTED_STATUS: Int = -2
    const val REBUILD_ABORTED_BODY: String = "__REBUILD_ABORTED__"
    const val BRIDGE_BOOTSTRAP_URL: String = "https://linux.do/__lindo_bridge__"

    private const val UPLOAD_CHUNK_BYTES = 196_608

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val rebuildMutex = Mutex()

    @Volatile
    var testInterceptor: GeckoTestInterceptor? = null

    private val generationCounter = AtomicLong(0L)
    val bridgeGeneration: Long
        get() = generationCounter.get()

    private val _mainFrameHttpEvents = MutableSharedFlow<GeckoMainFrameHttpEvent>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val mainFrameHttpEvents: SharedFlow<GeckoMainFrameHttpEvent> = _mainFrameHttpEvents.asSharedFlow()

    private val mainFrameHttpListeners = CopyOnWriteArrayList<(GeckoMainFrameHttpEvent) -> Unit>()

    // Background WebExtension port (cookies, proxy, webRequest)
    @Volatile
    private var bgPort: WebExtension.Port? = null

    @Volatile
    private var bgReadyDeferred: CompletableDeferred<Boolean> = CompletableDeferred()

    @Volatile
    private var proxyAppliedDeferred: CompletableDeferred<Boolean> = CompletableDeferred()

    private val pendingBgCommands = ConcurrentHashMap<String, CompletableDeferred<JSONObject?>>()

    // Latest ECH / Test proxy config persisted across background port reconnects
    @Volatile
    private var desiredProxyEnabled: Boolean = false

    @Volatile
    private var desiredProxyPort: Int = 0

    @Volatile
    private var desiredTestProxyPort: Int = 0

    // Headless hidden API bridge session (top-level https://linux.do/__lindo_bridge__ for CHIPS Partitioned cookies!)
    @Volatile
    private var apiSession: GeckoSession? = null

    @Volatile
    private var apiPort: WebExtension.Port? = null

    @Volatile
    private var apiReadyDeferred: CompletableDeferred<Boolean> = CompletableDeferred()

    @Volatile
    private var lastRebuildAtMs: Long = 0L

    @Volatile
    private var activeForeground: Boolean = true

    private data class PendingHttpSlot(
        val deferred: CompletableDeferred<GeckoHttpResponse>,
        val isBackground: Boolean,
        val isRead: Boolean,
        val createdAtWallMs: Long,
        val onCsrfUpdated: (String) -> Unit
    )

    private val pendingHttp = ConcurrentHashMap<String, PendingHttpSlot>()
    private val pendingBinary = ConcurrentHashMap<String, CompletableDeferred<GeckoBinaryResponse?>>()
    private val activeCsrfListeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun initialize(
        context: Context,
        isDark: Boolean = false,
        isDebuggable: Boolean = false
    ) {
        GeckoRuntimeHost.ensureRuntime(context, isDark = isDark, isDebuggable = isDebuggable)
        GeckoRuntimeHost.extensionOrNull()?.let { onBuiltInExtensionReady(it) }
    }

    internal fun onBuiltInExtensionReady(ext: WebExtension) {
        GeckoRuntimeHost.runOnMain {
            runCatching {
                ext.setMessageDelegate(
                    object : WebExtension.MessageDelegate {
                        override fun onConnect(port: WebExtension.Port) {
                            attachBackgroundPort(port)
                        }
                    },
                    GeckoRuntimeHost.BG_NATIVE_APP
                )
            }
        }
        engineScope.launch {
            awaitProxySyncedIfNeeded(timeoutMs = 1_500L)
            rebuildMutex.withLock {
                if (apiSession == null) {
                    withContext(Dispatchers.Main.immediate) {
                        if (apiSession == null) {
                            openHeadlessBridgeSessionLocked(ext)
                        }
                    }
                }
            }
        }
    }

    private suspend fun awaitProxySyncedIfNeeded(timeoutMs: Long = 1_500L) {
        val needsProxy = (desiredProxyEnabled && desiredProxyPort > 0) || desiredTestProxyPort > 0
        if (!needsProxy) return
        withTimeoutOrNull(timeoutMs) {
            bgReadyDeferred.await()
            proxyAppliedDeferred.await()
        }
    }

    private fun attachBackgroundPort(port: WebExtension.Port) {
        val prev = bgPort
        bgPort = port
        if (prev != null && prev !== port) {
            runCatching { prev.setDelegate(null) }
        }
        port.setDelegate(object : WebExtension.PortDelegate {
            override fun onPortMessage(message: Any, p: WebExtension.Port) {
                val obj = message as? JSONObject ?: return
                when (obj.optString("type")) {
                    "bg_ready" -> {
                        if (!bgReadyDeferred.isCompleted) bgReadyDeferred.complete(true)
                        pushCurrentProxyConfigAsync()
                    }
                    "cmd_reply" -> {
                        val id = obj.optString("id")
                        pendingBgCommands.remove(id)?.complete(obj)
                    }
                    "main_frame_http" -> {
                        val url = obj.optString("url")
                        val status = obj.optInt("statusCode", 0)
                        val cfMit = obj.optString("cfMitigated", "")
                        val cfRay = obj.optString("cfRay", "")
                        val event = GeckoMainFrameHttpEvent(
                            url = url,
                            statusCode = status,
                            cfMitigated = cfMit,
                            cfRay = cfRay,
                            isChallenge = cfMit.contains("challenge", ignoreCase = true)
                        )
                        _mainFrameHttpEvents.tryEmit(event)
                        for (listener in mainFrameHttpListeners) {
                            runCatching { listener(event) }
                        }
                    }
                }
            }

            override fun onDisconnect(p: WebExtension.Port) {
                if (bgPort === p) {
                    bgPort = null
                    bgReadyDeferred = CompletableDeferred()
                    proxyAppliedDeferred = CompletableDeferred()
                    pendingBgCommands.values.forEach { it.complete(null) }
                    pendingBgCommands.clear()
                }
            }
        })
        if (!bgReadyDeferred.isCompleted) {
            bgReadyDeferred.complete(true)
        }
        pushCurrentProxyConfigAsync()
    }

    private fun pushCurrentProxyConfigAsync() {
        val enabled = desiredProxyEnabled && desiredProxyPort > 0
        val port = if (enabled) desiredProxyPort else 0
        val testPort = desiredTestProxyPort
        engineScope.launch {
            sendBackgroundCommand(
                JSONObject().apply {
                    put("cmd", "proxy_update")
                    put("enabled", enabled)
                    put("port", port)
                },
                timeoutMs = 2_000L
            )
            if (testPort > 0) {
                sendBackgroundCommand(
                    JSONObject().apply {
                        put("cmd", "test_proxy_update")
                        put("port", testPort)
                    },
                    timeoutMs = 2_000L
                )
            }
            if (!proxyAppliedDeferred.isCompleted) {
                proxyAppliedDeferred.complete(true)
            }
        }
    }

    private fun openHeadlessBridgeSessionLocked(ext: WebExtension) {
        val rt = GeckoRuntimeHost.runtimeOrNull() ?: return
        val old = apiSession
        if (old != null) {
            runCatching { old.webExtensionController.setMessageDelegate(ext, null, GeckoRuntimeHost.API_NATIVE_APP) }
            runCatching { old.close() }
        }
        apiPort = null
        apiReadyDeferred = CompletableDeferred()

        val settings = GeckoSessionSettings.Builder()
            .useTrackingProtection(false)
            .build()
        val session = GeckoSession(settings)
        apiSession = session
        val gen = generationCounter.incrementAndGet()

        session.webExtensionController.setMessageDelegate(
            ext,
            object : WebExtension.MessageDelegate {
                override fun onConnect(port: WebExtension.Port) {
                    if (apiSession !== session) {
                        runCatching { port.disconnect() }
                        return
                    }
                    attachApiBridgePort(session, port)
                }
            },
            GeckoRuntimeHost.API_NATIVE_APP
        )

        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCrash(s: GeckoSession) {
                if (apiSession !== s) return
                LinDoDiagnosticLogger.error(
                    DiagnosticCategory.SYSTEM,
                    "GeckoBridge",
                    "Headless API bridge GeckoSession crashed (gen=$gen, pendingHttp=${pendingHttp.size})"
                )
                handleBridgeProcessLost("content_crash")
            }

            override fun onKill(s: GeckoSession) {
                if (apiSession !== s) return
                LinDoDiagnosticLogger.warn(
                    DiagnosticCategory.SYSTEM,
                    "GeckoBridge",
                    "Headless API bridge GeckoSession killed (gen=$gen, pendingHttp=${pendingHttp.size})"
                )
                handleBridgeProcessLost("content_kill")
            }
        }

        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLoadError(
                s: GeckoSession,
                uri: String?,
                error: WebRequestError
            ): GeckoResult<String>? {
                if (apiSession !== s) return null
                LinDoDiagnosticLogger.warn(
                    DiagnosticCategory.NETWORK,
                    "GeckoBridge",
                    "Headless bridge bootstrap load error (gen=$gen, category=${error.category}, code=${error.code})"
                )
                if (!apiReadyDeferred.isCompleted) {
                    apiReadyDeferred.complete(false)
                }
                return null
            }
        }

        session.open(rt)
        session.setActive(activeForeground)
        session.setPriorityHint(GeckoSession.PRIORITY_HIGH)
        session.loadUri(BRIDGE_BOOTSTRAP_URL)
        LinDoDiagnosticLogger.info(
            DiagnosticCategory.SYSTEM,
            "GeckoBridge",
            "Headless API GeckoSession opened (gen=$gen)"
        )
    }

    private fun attachApiBridgePort(session: GeckoSession, port: WebExtension.Port) {
        val prev = apiPort
        apiPort = port
        if (prev != null && prev !== port) {
            runCatching { prev.setDelegate(null) }
        }
        port.setDelegate(object : WebExtension.PortDelegate {
            override fun onPortMessage(message: Any, p: WebExtension.Port) {
                val obj = message as? JSONObject ?: return
                when (obj.optString("type")) {
                    "bridge_ready" -> {
                        val origin = obj.optString("origin")
                        if (origin == "https://linux.do") {
                            if (!apiReadyDeferred.isCompleted) {
                                apiReadyDeferred.complete(true)
                            }
                        }
                    }
                    "csrf_updated" -> {
                        val token = obj.optString("token", "")
                        for (cb in activeCsrfListeners) {
                            runCatching { cb(token) }
                        }
                    }
                    "http_result" -> {
                        val reqId = obj.optString("reqId")
                        val slot = pendingHttp.remove(reqId) ?: return
                        val resp = GeckoHttpResponse(
                            status = obj.optInt("status", 0),
                            body = obj.optString("body", ""),
                            cfMitigated = obj.optString("cfMitigated", ""),
                            retryAfter = obj.optString("retryAfter", ""),
                            loggedOutHeader = obj.optString("loggedOutHeader", ""),
                            cfRay = obj.optString("cfRay", ""),
                            server = obj.optString("server", ""),
                            csrfSource = obj.optString("csrfSource", ""),
                            responseSource = obj.optString("responseSource", "local"),
                            targetDispatched = obj.optBoolean("targetDispatched", false)
                        )
                        slot.deferred.complete(resp)
                    }
                    "binary_result" -> {
                        val reqId = obj.optString("reqId")
                        val deferred = pendingBinary.remove(reqId) ?: return
                        val status = obj.optInt("status", 0)
                        val ct = obj.optString("contentType", "")
                        val b64 = obj.optString("base64Body", "")
                        if (status <= 0) {
                            deferred.complete(null)
                            return
                        }
                        if (status !in 200..299) {
                            deferred.complete(GeckoBinaryResponse(status, ct, ByteArray(0)))
                            return
                        }
                        if (b64.isEmpty()) {
                            deferred.complete(null)
                            return
                        }
                        engineScope.launch(Dispatchers.Default) {
                            val decoded = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                            if (decoded == null || decoded.isEmpty()) {
                                deferred.complete(null)
                            } else {
                                deferred.complete(GeckoBinaryResponse(status, ct, decoded))
                            }
                        }
                    }
                }
            }

            override fun onDisconnect(p: WebExtension.Port) {
                if (apiPort === p) {
                    apiPort = null
                    apiReadyDeferred = CompletableDeferred()
                    failInFlightOnPortDisconnect()
                }
            }
        })
        if (apiSession === session && !apiReadyDeferred.isCompleted) {
            apiReadyDeferred.complete(true)
        }
    }

    private fun failInFlightOnPortDisconnect() {
        val httpIds = pendingHttp.keys.toList()
        for (id in httpIds) {
            pendingHttp.remove(id)?.deferred?.complete(
                GeckoHttpResponse(status = 0, body = "[BRIDGE_DIAG:port_disconnected]")
            )
        }
        val binIds = pendingBinary.keys.toList()
        for (id in binIds) {
            pendingBinary.remove(id)?.complete(null)
        }
    }

    private fun handleBridgeProcessLost(reason: String) {
        apiPort = null
        apiReadyDeferred = CompletableDeferred()
        failInFlightForRebuild()
        engineScope.launch {
            delay(250L)
            if (activeForeground && apiPort == null) {
                rebuildBridgeSession(reason = reason, force = true)
            }
        }
    }

    private fun failInFlightForRebuild() {
        val httpIds = pendingHttp.keys.toList()
        for (id in httpIds) {
            pendingHttp.remove(id)?.deferred?.complete(
                GeckoHttpResponse(status = REBUILD_ABORTED_STATUS, body = REBUILD_ABORTED_BODY)
            )
        }
        val binIds = pendingBinary.keys.toList()
        for (id in binIds) {
            pendingBinary.remove(id)?.complete(null)
        }
    }

    internal suspend fun sendBackgroundCommand(
        payload: JSONObject,
        timeoutMs: Long = 5_000L
    ): JSONObject? {
        if (bgPort == null) {
            GeckoRuntimeHost.awaitExtension(timeoutMs)
            withTimeoutOrNull(timeoutMs) { bgReadyDeferred.await() }
        }
        val port = bgPort ?: return null
        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<JSONObject?>()
        pendingBgCommands[id] = deferred
        payload.put("id", id)
        return try {
            val posted = withContext(Dispatchers.Main.immediate) {
                if (bgPort !== port) return@withContext false
                runCatching {
                    port.postMessage(payload)
                    true
                }.getOrDefault(false)
            }
            if (!posted) return null
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pendingBgCommands.remove(id)
        }
    }

    fun isReadyNow(): Boolean = testInterceptor != null || (apiSession != null && apiPort != null)

    suspend fun awaitReady(timeoutMs: Long = 10_000L): Boolean {
        if (testInterceptor != null) return true
        if (apiSession != null && apiPort != null) return true
        val ext = GeckoRuntimeHost.awaitExtension(timeoutMs) ?: return false
        if (apiSession == null) {
            awaitProxySyncedIfNeeded(timeoutMs = minOf(1_500L, timeoutMs))
            rebuildMutex.withLock {
                if (apiSession == null) {
                    withContext(Dispatchers.Main.immediate) {
                        if (apiSession == null) {
                            openHeadlessBridgeSessionLocked(ext)
                        }
                    }
                }
            }
        } else if (apiPort == null && apiReadyDeferred.isCompleted) {
            return rebuildBridgeSession(reason = "await_ready_recover", force = false)
        }
        val ready = withTimeoutOrNull(timeoutMs) { apiReadyDeferred.await() } == true && apiPort != null
        if (!ready && apiSession != null && apiPort == null && apiReadyDeferred.isCompleted) {
            return rebuildBridgeSession(reason = "await_ready_retry", force = false)
        }
        return ready
    }

    suspend fun ensureHealthy(forceReload: Boolean = false): Boolean {
        if (testInterceptor != null) return true
        if (!forceReload && apiSession != null && apiPort != null) {
            return true
        }
        return rebuildBridgeSession(
            reason = if (forceReload) "force_reload" else "unhealthy_bridge",
            force = forceReload
        )
    }

    suspend fun rebuildBridgeSession(reason: String, force: Boolean = false): Boolean {
        if (testInterceptor != null) return true
        awaitProxySyncedIfNeeded(timeoutMs = 1_500L)
        return rebuildMutex.withLock {
            val now = System.currentTimeMillis()
            if (!force && apiSession != null && apiPort != null && now - lastRebuildAtMs < 2_500L) {
                return@withLock true
            }
            if (!force && apiSession != null && apiPort == null && now - lastRebuildAtMs < 1_500L) {
                return@withLock false
            }
            val ext = GeckoRuntimeHost.awaitExtension(8_000L) ?: return@withLock false
            lastRebuildAtMs = now
            LinDoDiagnosticLogger.warn(
                DiagnosticCategory.NETWORK,
                "GeckoBridge",
                "Rebuilding headless API GeckoSession (reason=$reason, gen=$bridgeGeneration, pendingHttp=${pendingHttp.size})"
            )
            withContext(Dispatchers.Main.immediate) {
                failInFlightForRebuild()
                openHeadlessBridgeSessionLocked(ext)
            }
            withTimeoutOrNull(8_000L) { apiReadyDeferred.await() } == true && apiPort != null
        }
    }

    fun setActive(active: Boolean) {
        activeForeground = active
        val s = apiSession ?: return
        GeckoRuntimeHost.runOnMain {
            runCatching { s.setActive(active) }
        }
    }

    fun clearCachedCsrf() {
        val port = apiPort ?: return
        GeckoRuntimeHost.runOnMain {
            runCatching {
                port.postMessage(JSONObject().put("cmd", "clear_csrf"))
            }
        }
    }

    fun pendingHttpCount(): Int = pendingHttp.size

    fun abortPendingHttpRequests(
        tag: String,
        extraInfo: String = "",
        predicate: (isBackground: Boolean, isRead: Boolean, ageMs: Long) -> Boolean
    ): Int {
        val now = System.currentTimeMillis()
        var aborted = 0
        val port = apiPort
        for ((reqId, slot) in pendingHttp.entries.toList()) {
            val ageMs = (now - slot.createdAtWallMs).coerceAtLeast(0L)
            if (!predicate(slot.isBackground, slot.isRead, ageMs)) continue
            val removed = pendingHttp.remove(reqId) ?: continue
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
            if (removed.deferred.complete(GeckoHttpResponse(status = 0, body = diag))) {
                aborted++
            }
            if (port != null) {
                GeckoRuntimeHost.runOnMain {
                    runCatching {
                        port.postMessage(JSONObject().put("cmd", "cancel_request").put("reqId", reqId))
                    }
                }
            }
        }
        return aborted
    }

    fun abortPendingBinaryRequests(): Int {
        var count = 0
        val port = apiPort
        for (reqId in pendingBinary.keys.toList()) {
            val deferred = pendingBinary.remove(reqId) ?: continue
            if (deferred.complete(null)) count++
            if (port != null) {
                GeckoRuntimeHost.runOnMain {
                    runCatching {
                        port.postMessage(JSONObject().put("cmd", "cancel_request").put("reqId", reqId))
                    }
                }
            }
        }
        return count
    }

    fun registerMainFrameHttpListener(listener: (GeckoMainFrameHttpEvent) -> Unit): () -> Unit {
        mainFrameHttpListeners.add(listener)
        return { mainFrameHttpListeners.remove(listener) }
    }

    fun updateEchProxyRoute(
        enabled: Boolean,
        port: Int,
        onApplied: (() -> Unit)? = null
    ) {
        val effectiveEnabled = enabled && port > 0
        val effectivePort = if (effectiveEnabled) port else 0
        desiredProxyEnabled = effectiveEnabled
        desiredProxyPort = effectivePort
        if (bgPort == null && GeckoRuntimeHost.runtimeOrNull() == null) {
            onApplied?.invoke()
            return
        }
        engineScope.launch {
            sendBackgroundCommand(
                JSONObject().apply {
                    put("cmd", "proxy_update")
                    put("enabled", effectiveEnabled)
                    put("port", effectivePort)
                },
                timeoutMs = 2_500L
            )
            if (!proxyAppliedDeferred.isCompleted) {
                proxyAppliedDeferred.complete(true)
            }
            onApplied?.invoke()
            if (effectiveEnabled && apiSession != null && apiPort == null) {
                rebuildBridgeSession(reason = "ech_proxy_enabled", force = true)
            }
        }
    }

    fun setTestProxyPort(port: Int?) {
        desiredTestProxyPort = (port ?: 0).coerceAtLeast(0)
        engineScope.launch {
            sendBackgroundCommand(
                JSONObject().apply {
                    put("cmd", "test_proxy_update")
                    put("port", desiredTestProxyPort)
                },
                timeoutMs = 2_500L
            )
            if (!proxyAppliedDeferred.isCompleted) {
                proxyAppliedDeferred.complete(true)
            }
            if (desiredTestProxyPort > 0 && apiSession != null && apiPort == null) {
                rebuildBridgeSession(reason = "test_proxy_enabled", force = true)
            }
        }
    }

    suspend fun executeHttp(
        url: String,
        method: String,
        formBodyEncoded: String,
        headers: Map<String, String>,
        preferredReferer: String,
        csrfOwnerTag: String,
        initialCachedCsrf: String,
        csrfFallbackErrorMsg: String,
        timeouts: AndroidBridgeTimeoutBudget,
        isBackground: Boolean,
        isRead: Boolean,
        onCsrfUpdated: (String) -> Unit
    ): GeckoHttpResponse {
        testInterceptor?.intercept(GeckoRequestRole.API_BRIDGE, method.uppercase(), url, headers, false)?.let { mock ->
            return GeckoHttpResponse(
                status = mock.status,
                body = String(mock.body, Charsets.UTF_8),
                cfMitigated = mock.headers.entries.firstOrNull { it.key.equals("cf-mitigated", true) }?.value.orEmpty(),
                retryAfter = mock.headers.entries.firstOrNull { it.key.equals("retry-after", true) }?.value.orEmpty(),
                loggedOutHeader = mock.headers.entries.firstOrNull { it.key.equals("discourse-logged-out", true) }?.value.orEmpty(),
                cfRay = mock.headers.entries.firstOrNull { it.key.equals("cf-ray", true) }?.value.orEmpty(),
                server = mock.headers.entries.firstOrNull { it.key.equals("server", true) }?.value.orEmpty(),
                csrfSource = if (initialCachedCsrf.isNotBlank()) "cached" else "none",
                responseSource = "target",
                targetDispatched = true
            )
        }

        if (!awaitReady(8_000L)) {
            return GeckoHttpResponse(status = 0, body = "[BRIDGE_DIAG:gecko_not_ready]")
        }
        val port = apiPort ?: return GeckoHttpResponse(status = 0, body = "[BRIDGE_DIAG:gecko_port_null]")

        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<GeckoHttpResponse>()
        pendingHttp[reqId] = PendingHttpSlot(
            deferred = deferred,
            isBackground = isBackground,
            isRead = isRead,
            createdAtWallMs = System.currentTimeMillis(),
            onCsrfUpdated = onCsrfUpdated
        )
        activeCsrfListeners.add(onCsrfUpdated)

        val payload = JSONObject().apply {
            put("cmd", "http_request")
            put("reqId", reqId)
            put("url", url)
            put("method", method.uppercase())
            put("headers", JSONObject(headers))
            put("formBody", formBodyEncoded)
            put("referer", preferredReferer)
            put("csrfOwner", csrfOwnerTag)
            put("kotlinCsrf", initialCachedCsrf)
            put("csrfInCooldown", false)
            put("csrfFallbackErr", csrfFallbackErrorMsg)
            put("csrfHeaderTimeoutMs", timeouts.csrfHeaderTimeoutMs)
            put("csrfBodyTimeoutMs", timeouts.csrfBodyTimeoutMs)
            put("csrfMaxAttempts", timeouts.csrfMaxAttempts)
            put("headerTimeoutMs", timeouts.headerTimeoutMs)
            put("bodyTimeoutMs", timeouts.bodyTimeoutMs)
            put("jsHardCapMs", timeouts.jsHardCapMs)
        }

        var completedFromJs = false
        return try {
            val posted = withContext(Dispatchers.Main.immediate) {
                if (apiPort !== port) return@withContext false
                runCatching {
                    port.postMessage(payload)
                    true
                }.getOrDefault(false)
            }
            if (!posted) {
                return GeckoHttpResponse(status = 0, body = "[BRIDGE_DIAG:gecko_post_failed]")
            }
            val result = withTimeoutOrNull(timeouts.kotlinTimeoutMs) { deferred.await() }
            if (result != null) {
                completedFromJs = true
                result
            } else {
                GeckoHttpResponse(
                    status = 0,
                    body = "[BRIDGE_DIAG:kotlin_timeout] timeout=${timeouts.kotlinTimeoutMs}ms"
                )
            }
        } finally {
            pendingHttp.remove(reqId)
            activeCsrfListeners.remove(onCsrfUpdated)
            if (!completedFromJs) {
                GeckoRuntimeHost.runOnMain {
                    runCatching {
                        if (apiPort === port) {
                            port.postMessage(JSONObject().put("cmd", "cancel_request").put("reqId", reqId))
                        }
                    }
                }
            }
        }
    }

    suspend fun fetchBinary(
        url: String,
        forceCache: Boolean,
        skipRetry: Boolean,
        maxBytes: Int = 15 * 1024 * 1024,
        timeoutMs: Long = 12_500L
    ): GeckoBinaryResponse? {
        testInterceptor?.intercept(GeckoRequestRole.API_BRIDGE, "GET", url, emptyMap(), false)?.let { mock ->
            return GeckoBinaryResponse(mock.status, mock.mimeType, mock.body)
        }
        if (!awaitReady(8_000L)) return null
        val port = apiPort ?: return null

        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<GeckoBinaryResponse?>()
        pendingBinary[reqId] = deferred
        val payload = JSONObject().apply {
            put("cmd", "binary_fetch")
            put("reqId", reqId)
            put("url", url)
            put("forceCache", forceCache)
            put("skipRetry", skipRetry)
            put("maxBytes", maxBytes)
        }
        var done = false
        return try {
            val posted = withContext(Dispatchers.Main.immediate) {
                if (apiPort !== port) return@withContext false
                runCatching {
                    port.postMessage(payload)
                    true
                }.getOrDefault(false)
            }
            if (!posted) return null
            val out = withTimeoutOrNull(timeoutMs) { deferred.await() }
            if (out != null) done = true
            out
        } finally {
            pendingBinary.remove(reqId)
            if (!done) {
                GeckoRuntimeHost.runOnMain {
                    runCatching {
                        if (apiPort === port) {
                            port.postMessage(JSONObject().put("cmd", "cancel_request").put("reqId", reqId))
                        }
                    }
                }
            }
        }
    }

    suspend fun uploadMultipart(
        fileName: String,
        mimeType: String,
        rawBytes: ByteArray,
        hasBrowserSessionCookie: Boolean,
        csrfOwnerTag: String,
        initialCachedCsrf: String,
        onCsrfUpdated: (String) -> Unit,
        timeoutMs: Long = 92_000L
    ): GeckoHttpResponse {
        testInterceptor?.intercept(
            GeckoRequestRole.API_BRIDGE,
            "POST",
            "https://linux.do/uploads.json",
            emptyMap(),
            false
        )?.let { mock ->
            return GeckoHttpResponse(
                status = mock.status,
                body = String(mock.body, Charsets.UTF_8),
                cfMitigated = mock.headers.entries.firstOrNull { it.key.equals("cf-mitigated", true) }?.value.orEmpty(),
                retryAfter = mock.headers.entries.firstOrNull { it.key.equals("retry-after", true) }?.value.orEmpty(),
                responseSource = "target",
                targetDispatched = true
            )
        }

        if (!awaitReady(8_000L)) {
            return GeckoHttpResponse(status = 0, body = "[BRIDGE_DIAG:gecko_not_ready]")
        }
        val port = apiPort ?: return GeckoHttpResponse(status = 0, body = "[BRIDGE_DIAG:gecko_port_null]")

        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<GeckoHttpResponse>()
        pendingHttp[reqId] = PendingHttpSlot(
            deferred = deferred,
            isBackground = false,
            isRead = false,
            createdAtWallMs = System.currentTimeMillis(),
            onCsrfUpdated = onCsrfUpdated
        )
        activeCsrfListeners.add(onCsrfUpdated)

        var done = false
        return try {
            val encodedChunks = withContext(Dispatchers.Default) {
                val list = ArrayList<String>((rawBytes.size / UPLOAD_CHUNK_BYTES) + 1)
                var offset = 0
                while (offset < rawBytes.size) {
                    val len = (rawBytes.size - offset).coerceAtMost(UPLOAD_CHUNK_BYTES)
                    list += Base64.encodeToString(rawBytes, offset, len, Base64.NO_WRAP)
                    offset += len
                }
                list
            }

            val posted = withContext(Dispatchers.Main.immediate) {
                if (apiPort !== port) return@withContext false
                runCatching {
                    port.postMessage(
                        JSONObject().apply {
                            put("cmd", "upload_start")
                            put("reqId", reqId)
                            put("fileName", fileName)
                            put("mimeType", mimeType)
                            put("hasBrowserSessionCookie", hasBrowserSessionCookie)
                            put("csrfOwner", csrfOwnerTag)
                            put("kotlinCsrf", initialCachedCsrf)
                        }
                    )
                    for (chunk in encodedChunks) {
                        port.postMessage(
                            JSONObject().apply {
                                put("cmd", "upload_chunk")
                                put("reqId", reqId)
                                put("base64Chunk", chunk)
                            }
                        )
                    }
                    port.postMessage(
                        JSONObject().apply {
                            put("cmd", "upload_commit")
                            put("reqId", reqId)
                        }
                    )
                    true
                }.getOrDefault(false)
            }
            if (!posted) {
                return GeckoHttpResponse(status = 0, body = "[BRIDGE_DIAG:gecko_upload_post_failed]")
            }
            val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
            if (result != null) {
                done = true
                result
            } else {
                GeckoHttpResponse(status = 0, body = "[BRIDGE_DIAG:kotlin_upload_timeout]")
            }
        } finally {
            pendingHttp.remove(reqId)
            activeCsrfListeners.remove(onCsrfUpdated)
            if (!done) {
                GeckoRuntimeHost.runOnMain {
                    runCatching {
                        if (apiPort === port) {
                            port.postMessage(JSONObject().put("cmd", "cancel_request").put("reqId", reqId))
                        }
                    }
                }
            }
        }
    }

    fun shutdownBridgeSession() {
        failInFlightForRebuild()
        val s = apiSession
        apiSession = null
        apiPort = null
        apiReadyDeferred = CompletableDeferred()
        val ext = GeckoRuntimeHost.extensionOrNull()
        GeckoRuntimeHost.runOnMain {
            if (s != null) {
                if (ext != null) {
                    runCatching { s.webExtensionController.setMessageDelegate(ext, null, GeckoRuntimeHost.API_NATIVE_APP) }
                }
                runCatching { s.close() }
            }
        }
    }
}
