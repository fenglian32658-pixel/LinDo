package do_.linux.lindo.gecko

import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import do_.linux.lindo.core.diagnostics.DiagnosticCategory
import do_.linux.lindo.core.diagnostics.LinDoDiagnosticLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoPreferenceController
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebExtension
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

object GeckoRuntimeHost {
    const val BUILTIN_EXTENSION_ID: String = "lindo-gecko-bridge@linux.do"
    const val BUILTIN_EXTENSION_URI: String = "resource://android/assets/lindo_gecko_bridge/"
    const val BG_NATIVE_APP: String = "lindo_gecko_bg"
    const val API_NATIVE_APP: String = "lindo_gecko_api"
    const val PAGE_NATIVE_APP: String = "lindo_gecko_page"
    const val DEFAULT_TRR_URI: String = "https://mozilla.cloudflare-dns.com/dns-query"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Any()

    @Volatile
    private var runtime: GeckoRuntime? = null

    @Volatile
    private var builtInExtension: WebExtension? = null

    @Volatile
    private var extensionDeferred: CompletableDeferred<WebExtension?> = CompletableDeferred()

    @Volatile
    private var desiredTrrEnabled: Boolean = false

    @Volatile
    private var desiredTrrUri: String = DEFAULT_TRR_URI

    @Volatile
    private var desiredTrrOnly: Boolean = false

    private val extensionInstallStarted = AtomicBoolean(false)

    internal fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    fun runtimeOrNull(): GeckoRuntime? = runtime

    fun extensionOrNull(): WebExtension? = builtInExtension

    fun defaultUserAgent(): String = runCatching {
        GeckoSession.getDefaultUserAgent()
    }.getOrDefault("Mozilla/5.0 (Android 14; Mobile; rv:153.0) Gecko/153.0 Firefox/153.0")

    fun ensureRuntime(
        context: Context,
        isDark: Boolean = false,
        isDebuggable: Boolean = false
    ): GeckoRuntime {
        runtime?.let { existing ->
            ensureBuiltInExtensionInstalled(existing)
            return existing
        }
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "GeckoRuntimeHost.ensureRuntime must be called on the Android main thread"
        }
        synchronized(lock) {
            runtime?.let { existing ->
                ensureBuiltInExtensionInstalled(existing)
                return existing
            }
            val contentBlocking = ContentBlocking.Settings.Builder()
                .antiTracking(ContentBlocking.AntiTracking.NONE)
                .enhancedTrackingProtectionLevel(ContentBlocking.EtpLevel.NONE)
                .cookieBehavior(ContentBlocking.CookieBehavior.ACCEPT_ALL)
                .cookiePurging(false)
                .queryParameterStrippingEnabled(false)
                .build()

            val settings = GeckoRuntimeSettings.Builder()
                .enterpriseRootsEnabled(true)
                .preferredColorScheme(
                    if (isDark) GeckoRuntimeSettings.COLOR_SCHEME_DARK
                    else GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
                )
                .consoleOutput(isDebuggable)
                .remoteDebuggingEnabled(isDebuggable)
                .contentBlocking(contentBlocking)
                .build()
                .apply {
                    setFingerprintingProtection(false)
                    setBaselineFingerprintingProtection(false)
                }

            val created = GeckoRuntime.create(context.applicationContext, settings)
            runtime = created
            if (desiredTrrEnabled) {
                applyTrrEchLocked(created, enabled = true, trrUri = desiredTrrUri, trrOnly = desiredTrrOnly)
            }
            LinDoDiagnosticLogger.info(
                DiagnosticCategory.SYSTEM,
                "GeckoRuntime",
                "GeckoRuntime created (dark=$isDark, debuggable=$isDebuggable, ua=${defaultUserAgent().take(96)})"
            )
            ensureBuiltInExtensionInstalled(created)
            return created
        }
    }

    private fun ensureBuiltInExtensionInstalled(rt: GeckoRuntime) {
        if (builtInExtension != null) return
        if (!extensionInstallStarted.compareAndSet(false, true)) return
        runOnMain {
            rt.webExtensionController
                .ensureBuiltIn(BUILTIN_EXTENSION_URI, BUILTIN_EXTENSION_ID)
                .accept(
                    { ext ->
                        builtInExtension = ext
                        if (ext != null) {
                            LinDoDiagnosticLogger.info(
                                DiagnosticCategory.SYSTEM,
                                "GeckoRuntime",
                                "Built-in WebExtension ready (id=${ext.id})"
                            )
                            GeckoBridgeEngine.onBuiltInExtensionReady(ext)
                        } else {
                            extensionInstallStarted.set(false)
                        }
                        if (!extensionDeferred.isCompleted) {
                            extensionDeferred.complete(ext)
                        }
                    },
                    { err ->
                        extensionInstallStarted.set(false)
                        LinDoDiagnosticLogger.error(
                            DiagnosticCategory.SYSTEM,
                            "GeckoRuntime",
                            "Failed to install built-in WebExtension: ${err?.message ?: err?.javaClass?.simpleName}"
                        )
                        if (!extensionDeferred.isCompleted) {
                            extensionDeferred.complete(null)
                        }
                        extensionDeferred = CompletableDeferred()
                    }
                )
        }
    }

    suspend fun awaitExtension(timeoutMs: Long = 10_000L): WebExtension? {
        builtInExtension?.let { return it }
        runtime?.let { ensureBuiltInExtensionInstalled(it) }
        return withTimeoutOrNull(timeoutMs) {
            extensionDeferred.await()
        } ?: builtInExtension
    }

    fun updatePreferredColorScheme(isDark: Boolean) {
        val rt = runtime ?: return
        runOnMain {
            runCatching {
                rt.settings.setPreferredColorScheme(
                    if (isDark) GeckoRuntimeSettings.COLOR_SCHEME_DARK
                    else GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
                )
            }
        }
    }

    fun onConfigurationChanged(newConfig: Configuration) {
        val rt = runtime ?: return
        runOnMain {
            runCatching { rt.configurationChanged(newConfig) }
        }
    }

    @Suppress("OPT_IN_USAGE")
    fun configureTrrEch(
        enabled: Boolean,
        trrUri: String = DEFAULT_TRR_URI,
        trrOnly: Boolean = false
    ) {
        desiredTrrEnabled = enabled
        desiredTrrUri = trrUri.ifBlank { DEFAULT_TRR_URI }
        desiredTrrOnly = trrOnly
        val rt = runtime ?: return
        runOnMain {
            applyTrrEchLocked(rt, enabled = enabled, trrUri = desiredTrrUri, trrOnly = trrOnly)
        }
    }

    @Suppress("OPT_IN_USAGE")
    private fun applyTrrEchLocked(
        rt: GeckoRuntime,
        enabled: Boolean,
        trrUri: String,
        trrOnly: Boolean
    ) {
        runCatching {
            if (enabled) {
                val resolvedUri = trrUri.ifBlank { DEFAULT_TRR_URI }
                val mode = if (trrOnly) {
                    GeckoRuntimeSettings.TRR_MODE_ONLY
                } else {
                    GeckoRuntimeSettings.TRR_MODE_FIRST
                }
                rt.settings.setTrustedRecursiveResolverUri(resolvedUri)
                rt.settings.setTrustedRecursiveResolverMode(mode)
                val prefs = mutableListOf<GeckoPreferenceController.SetGeckoPreference<*>>(
                    GeckoPreferenceController.SetGeckoPreference.setBoolPref(
                        "network.dns.echconfig.enabled",
                        true,
                        GeckoPreferenceController.PREF_BRANCH_USER
                    ),
                    GeckoPreferenceController.SetGeckoPreference.setBoolPref(
                        "network.dns.http3_echconfig.enabled",
                        true,
                        GeckoPreferenceController.PREF_BRANCH_USER
                    ),
                    GeckoPreferenceController.SetGeckoPreference.setBoolPref(
                        "network.dns.use_https_rr_as_altsvc",
                        true,
                        GeckoPreferenceController.PREF_BRANCH_USER
                    ),
                    GeckoPreferenceController.SetGeckoPreference.setStringPref(
                        "network.trr.confirmationNS",
                        "skip",
                        GeckoPreferenceController.PREF_BRANCH_USER
                    )
                )
                if (resolvedUri == DEFAULT_TRR_URI) {
                    prefs.add(
                        GeckoPreferenceController.SetGeckoPreference.setStringPref(
                            "network.trr.bootstrapAddr",
                            "104.16.248.249",
                            GeckoPreferenceController.PREF_BRANCH_USER
                        )
                    )
                }
                GeckoPreferenceController.setGeckoPrefs(prefs)
            } else {
                rt.settings.setTrustedRecursiveResolverMode(GeckoRuntimeSettings.TRR_MODE_OFF)
            }
        }.onFailure { err ->
            LinDoDiagnosticLogger.warn(
                DiagnosticCategory.NETWORK,
                "GeckoEch",
                "configureTrrEch(enabled=$enabled, trrOnly=$trrOnly) failed: ${err.message ?: err::class.java.simpleName}"
            )
        }
    }

    fun clearNetworkCache() {
        val rt = runtime ?: return
        runOnMain {
            runCatching {
                rt.storageController.clearData(StorageController.ClearFlags.NETWORK_CACHE)
            }
        }
    }

    fun attachPageObserver(
        session: GeckoSession,
        onPortReady: (() -> Unit)? = null
    ): GeckoPagePortHandle {
        val handle = GeckoPagePortHandle(session, onPortReady)
        val ext = builtInExtension
        if (ext != null) {
            runOnMain { handle.bindExtension(ext) }
        } else {
            hostScope.launch {
                val loaded = awaitExtension()
                if (loaded != null && !handle.isDetached()) {
                    handle.bindExtension(loaded)
                }
            }
        }
        return handle
    }
}

class GeckoPagePortHandle internal constructor(
    private val session: GeckoSession,
    private val onPortReady: (() -> Unit)? = null
) {
    private data class PendingProbe(
        val port: WebExtension.Port,
        val deferred: CompletableDeferred<GeckoPageProbeResult?>
    )

    @Volatile
    private var detached: Boolean = false

    @Volatile
    private var boundExtension: WebExtension? = null

    @Volatile
    private var activePort: WebExtension.Port? = null

    @Volatile
    private var portConnectedDeferred: CompletableDeferred<WebExtension.Port?> = CompletableDeferred()

    private val pendingProbes = ConcurrentHashMap<String, PendingProbe>()

    internal fun isDetached(): Boolean = detached

    private fun failProbesForPort(targetPort: WebExtension.Port?) {
        if (targetPort == null) return
        val iter = pendingProbes.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.port === targetPort) {
                if (pendingProbes.remove(entry.key, entry.value)) {
                    entry.value.deferred.complete(null)
                }
            }
        }
    }

    /**
     * Clears any stale page-observer port from an unloading document so a new top-level navigation
     * (e.g., Cloudflare Turnstile -> forum redirect) cannot accidentally probe the old document.
     */
    fun resetForNavigation() {
        if (detached) return
        val prev = activePort
        activePort = null
        portConnectedDeferred = CompletableDeferred()
        failProbesForPort(prev)
        if (prev != null) {
            GeckoRuntimeHost.runOnMain {
                runCatching { prev.setDelegate(null) }
            }
        }
    }

    internal fun bindExtension(ext: WebExtension) {
        if (detached || boundExtension === ext) return
        boundExtension = ext
        runCatching {
            session.webExtensionController.setMessageDelegate(
                ext,
                object : WebExtension.MessageDelegate {
                    override fun onConnect(port: WebExtension.Port) {
                        if (detached) {
                            runCatching { port.disconnect() }
                            return
                        }
                        val prev = activePort
                        activePort = port
                        if (prev != null && prev !== port) {
                            runCatching { prev.setDelegate(null) }
                            failProbesForPort(prev)
                        }
                        port.setDelegate(object : WebExtension.PortDelegate {
                            override fun onPortMessage(message: Any, p: WebExtension.Port) {
                                if (detached || activePort !== p) return
                                val obj = message as? JSONObject ?: return
                                when (obj.optString("type")) {
                                    "probe_result" -> {
                                        val id = obj.optString("id")
                                        val resObj = obj.optJSONObject("result")
                                        pendingProbes.remove(id)?.deferred?.complete(parseProbeResult(resObj))
                                    }
                                    "page_observer_ready" -> {
                                        onPortReady?.invoke()
                                    }
                                }
                            }

                            override fun onDisconnect(p: WebExtension.Port) {
                                failProbesForPort(p)
                                if (activePort === p) {
                                    activePort = null
                                    portConnectedDeferred = CompletableDeferred()
                                }
                            }
                        })
                        val currentDeferred = portConnectedDeferred
                        if (!currentDeferred.isCompleted) {
                            currentDeferred.complete(port)
                        } else {
                            portConnectedDeferred = CompletableDeferred(port)
                        }
                        onPortReady?.invoke()
                    }
                },
                GeckoRuntimeHost.PAGE_NATIVE_APP
            )
        }
    }

    suspend fun probeVerify(timeoutMs: Long = 1_500L): GeckoPageProbeResult? =
        sendProbe(cmd = "probe_verify", owner = null, timeoutMs = timeoutMs)

    suspend fun probeLogin(owner: String, timeoutMs: Long = 1_500L): GeckoPageProbeResult? =
        sendProbe(cmd = "probe_login", owner = owner, timeoutMs = timeoutMs)

    private suspend fun sendProbe(
        cmd: String,
        owner: String?,
        timeoutMs: Long
    ): GeckoPageProbeResult? {
        if (detached) return null
        val port = activePort ?: withTimeoutOrNull((timeoutMs / 2L).coerceAtLeast(300L)) {
            portConnectedDeferred.await()
        } ?: return null

        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<GeckoPageProbeResult?>()
        pendingProbes[id] = PendingProbe(port = port, deferred = deferred)
        val payload = JSONObject().apply {
            put("id", id)
            put("cmd", cmd)
            if (owner != null) put("owner", owner)
        }
        return try {
            val posted = withContext(Dispatchers.Main.immediate) {
                if (detached || activePort !== port) return@withContext false
                runCatching {
                    port.postMessage(payload)
                    true
                }.getOrDefault(false)
            }
            if (!posted) return null
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pendingProbes.remove(id)
        }
    }

    fun detach() {
        if (detached) return
        detached = true
        pendingProbes.values.forEach { it.deferred.complete(null) }
        pendingProbes.clear()
        val port = activePort
        activePort = null
        val ext = boundExtension
        boundExtension = null
        GeckoRuntimeHost.runOnMain {
            if (port != null) {
                runCatching { port.setDelegate(null) }
                runCatching { port.disconnect() }
            }
            if (ext != null) {
                runCatching {
                    session.webExtensionController.setMessageDelegate(ext, null, GeckoRuntimeHost.PAGE_NATIVE_APP)
                }
            }
        }
    }

    companion object {
        internal fun parseProbeResult(obj: JSONObject?): GeckoPageProbeResult? {
            if (obj == null) return null
            return GeckoPageProbeResult(
                state = obj.optString("state", "idle"),
                forum = obj.optBoolean("forum", false),
                challenge = obj.optBoolean("challenge", false),
                widgetVisible = obj.optBoolean("widgetVisible", false),
                csrf = obj.optString("csrf", ""),
                guest = obj.optBoolean("guest", false),
                userJson = obj.optJSONObject("user"),
                retryAfter = obj.optString("retryAfter", ""),
                hasRateLimitAttempt = obj.optInt("rateLimitAttempt", 0) > 0
            )
        }
    }
}
