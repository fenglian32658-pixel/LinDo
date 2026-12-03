package do_.linux.lindo

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import do_.linux.lindo.core.diagnostics.LinDoDiagnosticLogger
import do_.linux.lindo.core.network.CfClearanceAuthority
import do_.linux.lindo.core.network.CookieSentinel
import do_.linux.lindo.core.network.LinuxDoRepository
import do_.linux.lindo.core.network.NetworkPolicyEngine
import do_.linux.lindo.core.network.NetworkRecoveryPolicy
import do_.linux.lindo.core.network.UserApiKeyAuthManager
import do_.linux.lindo.ech.EchGatewayManager
import do_.linux.lindo.ui.PlatformSessionRecovery
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class CloudflareShieldSimulationInstrumentedTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var scenario: ActivityScenario<MainActivity>? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    internal data class InterceptedHit(
        val role: MainActivity.WebViewHostRole,
        val method: String,
        val path: String,
        val url: String,
        val cfClearance: String?,
        val isMainFrame: Boolean
    )

    private val hits = CopyOnWriteArrayList<InterceptedHit>()

    @Before
    fun setUp() {
        hits.clear()
        EchGatewayManager.testForceSystemDefault = true
        MainActivity.webViewTestInterceptor = null
        LinDoDiagnosticLogger.clearAllLogs()
        NetworkPolicyEngine.resetForTesting()
        CfClearanceAuthority.reset()
        CookieSentinel.clearAll()
        LinuxDoRepository.clearTransientRateLimit()
        LinuxDoRepository.clearChallengeCooldown()
        NetworkRecoveryPolicy.androidVerifying = false
        PlatformSessionRecovery.verifying = false
        PlatformSessionRecovery.verifyPillVisible = false
        PlatformSessionRecovery.forumConnection.reset()
    }

    @After
    fun tearDown() {
        MainActivity.webViewTestInterceptor = null
        EchGatewayManager.testForceSystemDefault = false
        scenario?.close()
        scenario = null
        NetworkPolicyEngine.resetForTesting()
        CfClearanceAuthority.reset()
        LinuxDoRepository.clearTransientRateLimit()
        LinuxDoRepository.clearChallengeCooldown()
    }

    private fun seedLoggedInPrefsAndCookies(initialCf: String? = null) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        KeystorePreferences(context).edit()
            .remove("pre_verify_temp_cf_value")
            .remove("pre_verify_temp_cf_spec")
            .remove("pre_verify_temp_cf_saved_at_ms")
            .commit()
        val prefs = context.getSharedPreferences("lindo_auth_prefs", Context.MODE_PRIVATE)
        val nativeUa = WebSettings.getDefaultUserAgent(context)
        prefs.edit()
            .clear()
            .putString("user_agent", nativeUa)
            .putString("username", "jedilus")
            .putString("display_name", "jedilus")
            .putInt("user_id", 42)
            .putInt("trust_level", 3)
            .putString("raw_cookies", "_t=sim_session_t_token; _forum_session=sim_forum_sess")
            .putBoolean("ui_enable_animations", false)
            .commit()

        val latch = CountDownLatch(1)
        mainHandler.post {
            runCatching {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.removeAllCookies {
                    cm.setCookie("https://linux.do", "_t=sim_session_t_token; Domain=.linux.do; Path=/; Secure; HttpOnly")
                    cm.setCookie("https://linux.do", "_forum_session=sim_forum_sess; Domain=.linux.do; Path=/; Secure; HttpOnly")
                    if (!initialCf.isNullOrBlank()) {
                        cm.setCookie("https://linux.do", "cf_clearance=$initialCf; Domain=.linux.do; Path=/; Secure")
                    }
                    cm.flush()
                    latch.countDown()
                }
            }.onFailure { latch.countDown() }
        }
        latch.await(5, TimeUnit.SECONDS)
        if (!initialCf.isNullOrBlank()) {
            CookieSentinel.syncFromAuthoritativeBrowserCookieString(
                "_t=sim_session_t_token; _forum_session=sim_forum_sess; cf_clearance=$initialCf",
                verified = true
            )
        } else {
            CookieSentinel.syncFromAuthoritativeBrowserCookieString(
                "_t=sim_session_t_token; _forum_session=sim_forum_sess",
                verified = false
            )
        }
    }

    private fun readLiveCfClearance(): String? {
        val raw = runCatching { CookieManager.getInstance().getCookie("https://linux.do").orEmpty() }.getOrDefault("")
        return raw.split(';')
            .map { it.trim() }
            .lastOrNull { it.startsWith("cf_clearance=") }
            ?.substringAfter('=')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun mintCfClearanceDelayed(newValue: String, delayMs: Long = 220L) {
        mainHandler.postDelayed({
            runCatching {
                val cm = CookieManager.getInstance()
                cm.setCookie("https://linux.do", "cf_clearance=$newValue; Domain=.linux.do; Path=/; Secure")
                cm.flush()
            }
        }, delayMs)
    }

    private fun jsonResp(status: Int, reason: String, body: String, extraHeaders: Map<String, String> = emptyMap()): WebResourceResponse {
        val headers = LinkedHashMap<String, String>().apply {
            put("Access-Control-Allow-Origin", "https://linux.do")
            put("Cache-Control", "no-store")
            putAll(extraHeaders)
        }
        return WebResourceResponse("application/json", "utf-8", status, reason, headers, ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)))
    }

    private fun htmlResp(status: Int, reason: String, html: String, extraHeaders: Map<String, String> = emptyMap()): WebResourceResponse {
        val headers = LinkedHashMap<String, String>().apply {
            put("Cache-Control", "no-store")
            putAll(extraHeaders)
        }
        return WebResourceResponse("text/html", "utf-8", status, reason, headers, ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)))
    }

    private fun empty204(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", 204, "No Content", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))

    private fun bridgeBootstrap200Resp(): WebResourceResponse = htmlResp(
        status = 200,
        reason = "OK",
        html = """<!doctype html><html><head><meta name="csrf-token" content="sim_csrf_token_ok"><title>LINUX DO</title></head><body class="discourse-root"><div id="main-outlet">ready</div></body></html>"""
    )

    private fun origin404Resp(): WebResourceResponse = htmlResp(
        status = 404,
        reason = "Not Found",
        html = """<!doctype html><html><head><meta name="csrf-token" content="sim_csrf_404"><title>页面不存在 - LINUX DO</title></head><body><div class="page-not-found">抱歉，该页面不存在</div></body></html>"""
    )

    private fun challengeResp(status: Int, interactive: Boolean = true, autoSubmitAfterMs: Long? = null): WebResourceResponse {
        val widgetMarkup = if (interactive) {
            """<div id="challenge-stage"><div class="cf-turnstile"></div><iframe src="https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/g/turnstile/v1"></iframe></div>
               <script>setTimeout(function(){ window.postMessage('interactiveBegin', '*'); }, 60);</script>"""
        } else {
            """<div id="challenge-running">Checking your browser...</div>"""
        }
        val autoNavScript = if (autoSubmitAfterMs != null) {
            """<script>setTimeout(function(){ window.location.replace('https://linux.do/challenge'); }, $autoSubmitAfterMs);</script>"""
        } else {
            ""
        }
        val html = """<!doctype html><html dir="ltr"><head><title>Just a moment...</title></head>
            <body>$widgetMarkup<script>window._cf_chl_opt={cType:'managed'};</script>$autoNavScript</body></html>""".trimIndent()
        return htmlResp(
            status = status,
            reason = if (status == 429) "Too Many Requests" else "Forbidden",
            html = html,
            extraHeaders = mapOf("cf-mitigated" to "challenge")
        )
    }

    private fun countVerifyCompletions(): Int =
        LinDoDiagnosticLogger.snapshotEntries().count { entry ->
            (entry.tag == "SiteVerify" || entry.tag == "SilentVerify") &&
                entry.summary.contains("Cloudflare verification completed") &&
                !entry.summary.contains("outcome=skipped:")
        }

    private fun launchAndWaitReady() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        composeRule.waitUntil(timeoutMillis = 15_000L) {
            UserApiKeyAuthManager.webViewHttpExecutor != null &&
                MainActivity.isApiWebViewReadyForTest()
        }
        val settleStart = System.currentTimeMillis()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            System.currentTimeMillis() - settleStart >= 800L
        }
    }

    private fun executeViaBridgeSync(
        url: String,
        method: String = "GET",
        formParams: Map<String, String>? = null,
        headers: Map<String, String> = mapOf("Accept" to "application/json", "X-Requested-With" to "XMLHttpRequest"),
        timeoutMs: Long = 35_000L
    ): Pair<Int, String>? {
        val exec = UserApiKeyAuthManager.webViewHttpExecutor ?: error("webViewHttpExecutor is null")
        val resRef = AtomicReference<Pair<Int, String>?>(null)
        val done = AtomicBoolean(false)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                resRef.set(exec(url, method, formParams, headers))
            } finally {
                done.set(true)
            }
        }
        composeRule.waitUntil(timeoutMillis = timeoutMs) { done.get() }
        return resRef.get()
    }

    /**
     * S1（`/challenge` 无盾 404，但业务接口持续 429 challenge）：
     * 1) 第 1 次撞盾自动清掉旧 `cf_clearance`、打开 `/challenge` 完成 1 次验证并重放 1 次；
     * 2) 重放仍命中 429 challenge -> `VerifyCoordinator` 进入 60s `INEFFECTIVE_COOLDOWN_MS`；
     * 3) 后续连续请求不再触发任何验证（`completions == 1`、`modalSessionsOpened == 0`），不伪造本地 429 文案，且无关接口正常放行！
     */
    @Test
    fun s1_unchallengedVerifyPageWithPersistent429Challenge_enters60sCooldownWithoutLooping() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_stale_v1114")
        val inject429Fault = AtomicBoolean(false)

        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            val host = req.url?.host.orEmpty()
            val path = req.url?.path.orEmpty()
            val method = req.method.orEmpty().uppercase()
            val liveCf = readLiveCfClearance()
            hits.add(InterceptedHit(role, method, path, req.url.toString(), liveCf, req.isForMainFrame))
            if (!host.equals("linux.do", ignoreCase = true)) return@WebViewTestInterceptor empty204()
            when {
                path == "/about" -> bridgeBootstrap200Resp()
                path.startsWith("/challenge") -> origin404Resp()
                path == "/session/csrf.json" -> jsonResp(200, "OK", """{"csrf":"sim_csrf_bridge"}""")
                path == "/site.json" -> jsonResp(200, "OK", """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, "OK", """{"notifications":[]}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found", "Not Found.")
                path == "/emojis.json" -> jsonResp(200, "OK", """{"default":[]}""")
                !inject429Fault.get() && path == "/latest.json" -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
                inject429Fault.get() && role == MainActivity.WebViewHostRole.API_BRIDGE && path.startsWith("/t/") ->
                    challengeResp(429)
                else -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
            }
        }

        launchAndWaitReady()
        LinDoDiagnosticLogger.clearAllLogs()
        hits.clear()
        inject429Fault.set(true)

        val modalSessionStart = MainActivity.currentModalSessionNonceForTest()
        repeat(5) { idx ->
            val res = executeViaBridgeSync("https://linux.do/t/3262685.json?track_visit=true")
            val body = res?.second.orEmpty()
            Log.i("ShieldSimS1", "round=${idx + 1} status=${res?.first} cool=${NetworkPolicyEngine.verifyCoordinator.isInCooldown()} body=${body.take(80)}")
            assertFalse("Must never return fabricated local backoff text", body.contains("站点暂时限制访问"))
            assertFalse("Must never return fabricated local rate-limit text", body.contains("请求较频繁"))
        }

        // Unrelated endpoint must pass straight through with real 200 OK during 60s cooldown!
        val emojiRes = executeViaBridgeSync("https://linux.do/emojis.json")
        assertEquals(200, emojiRes?.first)

        val modalSessionsOpened = MainActivity.currentModalSessionNonceForTest() - modalSessionStart
        val completions = countVerifyCompletions()
        val logs = LinDoDiagnosticLogger.snapshotEntries()
            .filter { it.tag in setOf("SiteVerify", "SilentVerify") }
            .joinToString("\n") { "[${it.tag}] ${it.summary}" }
        Log.i("ShieldSimS1", "SUMMARY: completions=$completions modalSessionsOpened=$modalSessionsOpened\n$logs")
        assertEquals("Expected exactly 1 verification completion before 60s cooldown, got $completions\n$logs", 1, completions)
        assertEquals("Expected 0 modal popups on unchallenged /challenge 404", 0, modalSessionsOpened)
        assertTrue("Expected 60s ineffective clearance cooldown active", NetworkPolicyEngine.verifyCoordinator.hasUnresolvedIneffectiveClearance())
    }

    /**
     * S2（防假通过核心规则：加载 `/challenge` 前必须先删掉失效 `cf_clearance`）：
     * - 模拟 Cloudflare：若 `/challenge` 请求仍携带旧 `sim_cf_s2_stale`，直接放行 404 且不发新票据（复现 10:56:03 假通过）；
     *   只有当旧 `cf_clearance` 已被预先清空（`liveCf == null`）时，`/challenge` 才弹托管挑战并签发新票据 `sim_cf_s2_solved`！
     * 断言：预清成功触发签发 `sim_cf_s2_solved`，原请求单次重放恢复 200 OK。
     */
    @Test
    fun s2_prePurgesStaleClearanceBeforeChallenge_rotatesAndRecoversSingleRetry() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_s2_stale")
        val targetSolvedMinted = AtomicBoolean(false)

        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            val host = req.url?.host.orEmpty()
            val path = req.url?.path.orEmpty()
            val method = req.method.orEmpty().uppercase()
            val liveCf = readLiveCfClearance()
            hits.add(InterceptedHit(role, method, path, req.url.toString(), liveCf, req.isForMainFrame))
            if (!host.equals("linux.do", ignoreCase = true)) return@WebViewTestInterceptor empty204()
            when {
                path == "/about" -> bridgeBootstrap200Resp()
                path == "/session/csrf.json" -> jsonResp(200, "OK", """{"csrf":"sim_csrf_s2"}""")
                path == "/site.json" -> jsonResp(200, "OK", """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, "OK", """{"notifications":[]}""")
                path == "/latest.json" -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found", "Not Found.")
                path.startsWith("/challenge") && (role == MainActivity.WebViewHostRole.SILENT_VERIFY || role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL) -> {
                    if (liveCf == "sim_cf_s2_stale" || liveCf == "sim_cf_s2_solved") {
                        // 若未预清旧票据返回无新票据 404；签发新票据后跳转回 /challenge 返回源站 404 完成闭环！
                        origin404Resp()
                    } else {
                        if (targetSolvedMinted.compareAndSet(false, true)) {
                            mintCfClearanceDelayed("sim_cf_s2_solved", delayMs = 180L)
                        }
                        challengeResp(403, interactive = false, autoSubmitAfterMs = 280L)
                    }
                }
                path == "/t/3262685.json" && liveCf == "sim_cf_s2_solved" ->
                    jsonResp(200, "OK", """{"id":3262685,"post_stream":{"posts":[{"id":1,"cooked":"<p>ok</p>"}]}}""")
                path == "/t/3262685.json" && role == MainActivity.WebViewHostRole.API_BRIDGE ->
                    challengeResp(403)
                else -> jsonResp(200, "OK", "{}")
            }
        }

        launchAndWaitReady()
        hits.clear()

        val res = executeViaBridgeSync("https://linux.do/t/3262685.json?track_visit=true")
        assertEquals("Expected recovered 200 JSON on /t/3262685.json", 200, res?.first)
        assertTrue("Expected post_stream in recovered body", res?.second?.contains("post_stream") == true)

        val challengeHit = hits.firstOrNull {
            (it.role == MainActivity.WebViewHostRole.SILENT_VERIFY || it.role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL) &&
                it.path.startsWith("/challenge")
        }
        assertTrue("Expected verification WebView to hit /challenge", challengeHit != null)
        assertNull("Stale cf_clearance MUST be deleted before /challenge loads", challengeHit?.cfClearance)
        assertEquals("sim_cf_s2_solved", readLiveCfClearance())
        assertFalse(NetworkPolicyEngine.verifyCoordinator.isInCooldown())
    }

    /**
     * S3（交互式 `/challenge` 弹窗：取消时恢复备份票据，签发新票据后自动收起完成）：
     */
    @Test
    fun s3_interactiveChallengeModal_restoresBackupOnCancelAndCompletesOnRotation() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_s3_backup")
        val mintOnOpen = AtomicBoolean(false)

        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            val host = req.url?.host.orEmpty()
            val path = req.url?.path.orEmpty()
            val method = req.method.orEmpty().uppercase()
            val liveCf = readLiveCfClearance()
            hits.add(InterceptedHit(role, method, path, req.url.toString(), liveCf, req.isForMainFrame))
            if (!host.equals("linux.do", ignoreCase = true)) return@WebViewTestInterceptor empty204()
            when {
                path == "/about" -> bridgeBootstrap200Resp()
                path == "/session/csrf.json" -> jsonResp(200, "OK", """{"csrf":"sim_csrf_s3"}""")
                path == "/site.json" -> jsonResp(200, "OK", """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, "OK", """{"notifications":[]}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found", "Not Found.")
                path.startsWith("/challenge") && role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL -> {
                    if (liveCf == "sim_cf_s3_solved") {
                        origin404Resp()
                    } else if (mintOnOpen.get()) {
                        mintCfClearanceDelayed("sim_cf_s3_solved", delayMs = 180L)
                        challengeResp(403, interactive = true, autoSubmitAfterMs = 280L)
                    } else {
                        challengeResp(403, interactive = true)
                    }
                }
                else -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
            }
        }

        launchAndWaitReady()

        // 1. 打开手动验证后直接点关闭（未过盾）-> 必须恢复备份的 sim_cf_s3_backup
        val beforeCancel = MainActivity.currentModalSessionNonceForTest()
        PlatformSessionRecovery.onExpandVerifyPill?.let { expand -> mainHandler.post { expand() } }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            MainActivity.currentModalSessionNonceForTest() > beforeCancel && NetworkRecoveryPolicy.androidVerifying
        }
        composeRule.onNodeWithTag("verify_modal_close_button").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            !NetworkRecoveryPolicy.androidVerifying && readLiveCfClearance() == "sim_cf_s3_backup"
        }
        assertEquals("sim_cf_s3_backup", readLiveCfClearance())

        // 2. 再次打开并模拟过盾签发新票据 -> 自动完成关窗并晋升新票据
        mintOnOpen.set(true)
        val beforePass = MainActivity.currentModalSessionNonceForTest()
        PlatformSessionRecovery.onExpandVerifyPill?.let { expand -> mainHandler.post { expand() } }
        try {
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                MainActivity.currentModalSessionNonceForTest() > beforePass &&
                    !NetworkRecoveryPolicy.androidVerifying &&
                    !NetworkPolicyEngine.verifyCoordinator.isActive()
            }
        } catch (t: Throwable) {
            val modalHits = hits.filter { it.role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL || it.role == MainActivity.WebViewHostRole.SILENT_VERIFY }
            val diag = LinDoDiagnosticLogger.snapshotEntries().takeLast(15).joinToString(" | ") { "[${it.tag}] ${it.summary}" }
            throw AssertionError(
                "S3 timeout: nonce=${MainActivity.currentModalSessionNonceForTest()} (before=$beforePass) " +
                    "androidVerifying=${NetworkRecoveryPolicy.androidVerifying} coordActive=${NetworkPolicyEngine.verifyCoordinator.isActive()} " +
                    "liveCf=${readLiveCfClearance()} modalHits=$modalHits diag=$diag",
                t
            )
        }
        assertEquals("sim_cf_s3_solved", readLiveCfClearance())
    }

    /**
     * S4（60s 冷却期间自动验证静默跳过并如实提示「验证未生效，请稍后重试」，同时浮出被动「需安全确认」轻胶囊且设置页不再保留主动验证入口，点击胶囊永远可穿透冷却打开验证！）：
     */
    @Test
    fun s4_during60sCooldown_autoBlockedWithHonestMessage_passiveRecoveryPillAlwaysAllowed() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_s4")
        val modalMint = AtomicBoolean(false)

        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            val host = req.url?.host.orEmpty()
            val path = req.url?.path.orEmpty()
            val method = req.method.orEmpty().uppercase()
            val liveCf = readLiveCfClearance()
            hits.add(InterceptedHit(role, method, path, req.url.toString(), liveCf, req.isForMainFrame))
            if (!host.equals("linux.do", ignoreCase = true)) return@WebViewTestInterceptor empty204()
            when {
                path == "/about" -> bridgeBootstrap200Resp()
                path == "/session/csrf.json" -> jsonResp(200, "OK", """{"csrf":"sim_csrf_s4"}""")
                path == "/site.json" -> jsonResp(200, "OK", """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, "OK", """{"notifications":[]}""")
                path == "/latest.json" -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found", "Not Found.")
                path.contains("/boosts.json") -> challengeResp(429)
                path.startsWith("/challenge") && role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL -> {
                    if (liveCf == "sim_cf_s4_manual_fresh") {
                        origin404Resp()
                    } else {
                        if (modalMint.compareAndSet(false, true)) {
                            mintCfClearanceDelayed("sim_cf_s4_manual_fresh", delayMs = 180L)
                        }
                        challengeResp(403, interactive = true, autoSubmitAfterMs = 280L)
                    }
                }
                else -> jsonResp(200, "OK", "{}")
            }
        }

        launchAndWaitReady()

        // 进入 60s ineffective clearance 冷却
        val round = NetworkPolicyEngine.verifyCoordinator.recordManualVerifyCompleted()
        NetworkPolicyEngine.verifyCoordinator.recordIneffectiveClearance(round)
        assertTrue(NetworkPolicyEngine.verifyCoordinator.hasUnresolvedIneffectiveClearance())

        // 1. 冷却期内前台起飞撞 429 挑战 -> 不自动弹窗，返回诚实文案「验证未生效，请稍后重试」，并浮出被动「需安全确认」轻胶囊
        val modalBeforeAuto = MainActivity.currentModalSessionNonceForTest()
        val boostRef = AtomicReference<String?>(null)
        val boostDone = AtomicBoolean(false)
        CoroutineScope(Dispatchers.IO).launch {
            val r = LinuxDoRepository.createPostBoost(postId = 25401807, raw = "飞宇宙去了这要")
            boostRef.set(r.errorMessage)
            boostDone.set(true)
        }
        composeRule.waitUntil(timeoutMillis = 10_000L) { boostDone.get() }
        assertEquals("验证未生效，请稍后重试", boostRef.get())
        assertEquals("Auto verify must stay suppressed during 60s cooldown", modalBeforeAuto, MainActivity.currentModalSessionNonceForTest())
        assertTrue("Passive attention flag must surface when blocked by cooldown", NetworkPolicyEngine.verifyAttentionNeeded)

        // 2. 设置页不再渲染主动「站点安全验证」入口；用户点击被动「需安全确认」胶囊 -> 必须清掉冷却并正常开窗签发新票据！
        val modalBeforeManual = MainActivity.currentModalSessionNonceForTest()
        composeRule.onNodeWithText("我的").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodes(hasScrollToNodeAction()).onLast().performScrollToNode(hasText("清理本地缓存"))
        assertTrue(
            "Proactive settings_site_verify_row must not exist in Settings",
            composeRule.onAllNodesWithTag("settings_site_verify_row").fetchSemanticsNodes().isEmpty()
        )
        composeRule.onNodeWithText("需安全确认").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            MainActivity.currentModalSessionNonceForTest() > modalBeforeManual &&
                !NetworkRecoveryPolicy.androidVerifying &&
                readLiveCfClearance() == "sim_cf_s4_manual_fresh"
        }
        assertEquals("sim_cf_s4_manual_fresh", readLiveCfClearance())
    }

    /**
     * S5（后台 timings 常驻 403 不触发验证、不弹窗、不毁健康票据）：
     */
    @Test
    fun s5_backgroundTimings403Storm_neverTriggersVerifyOrModal() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_s5_healthy")
        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            val host = req.url?.host.orEmpty()
            val path = req.url?.path.orEmpty()
            val method = req.method.orEmpty().uppercase()
            val liveCf = readLiveCfClearance()
            hits.add(InterceptedHit(role, method, path, req.url.toString(), liveCf, req.isForMainFrame))
            if (!host.equals("linux.do", ignoreCase = true)) return@WebViewTestInterceptor empty204()
            when {
                path == "/about" -> bridgeBootstrap200Resp()
                path == "/session/csrf.json" -> jsonResp(200, "OK", """{"csrf":"sim_csrf_s5"}""")
                path == "/site.json" -> jsonResp(200, "OK", """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, "OK", """{"notifications":[]}""")
                path == "/latest.json" -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found", "Not Found.")
                path.contains("/topics/timings") -> challengeResp(403)
                else -> jsonResp(200, "OK", "{}")
            }
        }

        launchAndWaitReady()
        LinDoDiagnosticLogger.clearAllLogs()
        CfClearanceAuthority.selectWinner(listOf("sim_cf_s5_healthy"), verified = true)

        val modalBefore = MainActivity.currentModalSessionNonceForTest()
        repeat(5) {
            executeViaBridgeSync(
                url = "https://linux.do/topics/timings",
                method = "POST",
                formParams = mapOf("topic_id" to "1", "topic_time" to "1000"),
                headers = mapOf("Discourse-Background" to "true")
            )
        }
        val fgRes = executeViaBridgeSync("https://linux.do/latest.json?no_definitions=true")
        assertEquals(200, fgRes?.first)
        assertEquals(0, countVerifyCompletions())
        assertFalse(NetworkPolicyEngine.verifyCoordinator.isInCooldown())
        assertEquals("Background timings 403 must never open verify modal", modalBefore, MainActivity.currentModalSessionNonceForTest())
        assertTrue("Healthy cf_clearance must remain intact", CfClearanceAuthority.hasHealthyIncumbent())
    }

    /**
     * S6（精确复现 23:12:52.915 VPN 验盾失败根因）：
     * - Turnstile 挑战页在 `t = 80ms` 先产生中间态 Cookie `sim_cf_s6_intermediate`（此时页面仍停留在 `Just a moment...`）；
     * - 在 `t = 480ms` 才真正提交重定向回 `/challenge`（`origin404=true`）并签发最终有效票据 `sim_cf_s6_final`；
     * - 业务接口拒绝 `sim_cf_s6_intermediate`（返回 429 challenge），仅接受 `sim_cf_s6_final`（返回 200 OK）；
     * 断言：
     * 1) 绝不在中间态 Cookie 出现时提前 `stopLoading()` 关窗；
     * 2) 严格等到 `/challenge` 主框架抵达源站 404（`origin404=true`）拿到 `sim_cf_s6_final` 后才完成，单次重放直接 200 OK，0 冷却！
     */
    @Test
    fun s6_intermediateCookieDuringTurnstile_waitsForOrigin404AndNeverAbortsFinalClearance() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_s6_stale")
        val challengeStarted = AtomicBoolean(false)

        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            val host = req.url?.host.orEmpty()
            val path = req.url?.path.orEmpty()
            val method = req.method.orEmpty().uppercase()
            val liveCf = readLiveCfClearance()
            hits.add(InterceptedHit(role, method, path, req.url.toString(), liveCf, req.isForMainFrame))
            if (!host.equals("linux.do", ignoreCase = true)) return@WebViewTestInterceptor empty204()
            when {
                path == "/session/csrf.json" -> jsonResp(200, "OK", """{"csrf":"sim_csrf_s6"}""")
                path == "/site.json" -> jsonResp(200, "OK", """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, "OK", """{"notifications":[]}""")
                path == "/latest.json" -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found", "Not Found.")
                path.startsWith("/challenge") && (role == MainActivity.WebViewHostRole.SILENT_VERIFY || role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL) -> {
                    if (liveCf == "sim_cf_s6_final") {
                        origin404Resp()
                    } else {
                        if (challengeStarted.compareAndSet(false, true)) {
                            // 60ms 产生中间态未提交票据（覆盖静默探测与交棒弹窗双阶段），600ms 产生最终提交票据，680ms 表单重定向落地源站 404
                            mintCfClearanceDelayed("sim_cf_s6_intermediate", delayMs = 60L)
                            mintCfClearanceDelayed("sim_cf_s6_final", delayMs = 600L)
                        }
                        challengeResp(403, interactive = true, autoSubmitAfterMs = 680L)
                    }
                }
                path.contains("/custom-reactions/") && liveCf == "sim_cf_s6_final" ->
                    jsonResp(200, "OK", """{"id":25420863,"reaction_users_count":1}""")
                path.contains("/custom-reactions/") ->
                    challengeResp(429)
                else -> jsonResp(200, "OK", "{}")
            }
        }

        launchAndWaitReady()
        LinDoDiagnosticLogger.clearAllLogs()
        hits.clear()

        // 同时验证 apiWebView 内存同源初始化从未请求过 /about
        val res = executeViaBridgeSync(
            url = "https://linux.do/discourse-reactions/posts/25420863/custom-reactions/heart/toggle.json",
            method = "PUT"
        )
        assertEquals("Expected 200 OK after waiting for final /challenge 404, got ${res?.first}: ${res?.second?.take(80)}", 200, res?.first)
        assertEquals("sim_cf_s6_final", readLiveCfClearance())
        assertFalse("Must NOT enter 60s ineffective cooldown when final clearance succeeded", NetworkPolicyEngine.verifyCoordinator.isInCooldown())
        assertTrue("apiWebView must initialize in-memory without hitting /about", hits.none { it.path == "/about" })
        val modalCompleteLog = LinDoDiagnosticLogger.snapshotEntries().lastOrNull {
            it.tag == "SiteVerify" && it.summary.contains("Cloudflare verification completed")
        }?.summary.orEmpty()
        assertTrue("Expected origin404=true in SiteVerify log, got: $modalCompleteLog", modalCompleteLog.contains("origin404=true"))
    }

    /**
     * 场景 S7（v1.1.18 核心真机复现回归：真实 Cloudflare Managed Challenge 非交互自动过盾）：
     * 真实 Cloudflare Managed Challenge 即使在非交互自动放行阶段，也会立即渲染 `#challenge-stage`、`.cf-turnstile` 与
     * `iframe[src*="challenges.cloudflare.com"]`，但**不会**发送 `interactiveBegin` postMessage，并在 ~650ms 算力校验后自动跳转回 `/challenge` 源站 404。
     *
     * 断言：
     * 1) 静默验证绝不因 `#challenge-stage` / `iframe` DOM 存在而在 0ms 误判 `interactive_required` 弹窗；
     * 2) 全程 0 模态弹窗（`INTERACTIVE_MODAL` 命中数为 0），在 `SILENT_VERIFY` 中静默完成旋转并自动重放原请求 200 OK！
     */
    @Test
    fun s7_nonInteractiveTurnstileDomWithIframe_autoPassesSilentlyWithoutOpeningModal() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_s7_stale")
        val challengeStarted = AtomicBoolean(false)

        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            val host = req.url?.host.orEmpty()
            val path = req.url?.path.orEmpty()
            val method = req.method.orEmpty().uppercase()
            val liveCf = readLiveCfClearance()
            hits.add(InterceptedHit(role, method, path, req.url.toString(), liveCf, req.isForMainFrame))
            if (!host.equals("linux.do", ignoreCase = true)) return@WebViewTestInterceptor empty204()
            when {
                path == "/session/csrf.json" -> jsonResp(200, "OK", """{"csrf":"sim_csrf_s7"}""")
                path == "/site.json" -> jsonResp(200, "OK", """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, "OK", """{"notifications":[]}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found", "Not Found.")
                path.startsWith("/challenge") && (role == MainActivity.WebViewHostRole.SILENT_VERIFY || role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL) -> {
                    if (liveCf == "sim_cf_s7_fresh") {
                        origin404Resp()
                    } else {
                        if (challengeStarted.compareAndSet(false, true)) {
                            mintCfClearanceDelayed("sim_cf_s7_fresh", delayMs = 450L)
                        }
                        val nonInteractiveManagedHtml = """
                            <!doctype html><html dir="ltr"><head><title>Just a moment...</title></head>
                            <body>
                              <div id="challenge-stage">
                                <div class="cf-turnstile"></div>
                                <iframe src="https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/g/turnstile/v1" style="width:300px;height:65px;"></iframe>
                              </div>
                              <script>
                                window._cf_chl_opt={cType:'managed'};
                                setTimeout(function(){ window.location.replace('https://linux.do/challenge'); }, 650);
                              </script>
                            </body></html>
                        """.trimIndent()
                        htmlResp(403, "Forbidden", nonInteractiveManagedHtml, mapOf("cf-mitigated" to "challenge"))
                    }
                }
                path == "/t/999888.json" && liveCf == "sim_cf_s7_fresh" ->
                    jsonResp(200, "OK", """{"id":999888,"title":"Silent Pass Topic","post_stream":{"posts":[]}}""")
                path == "/t/999888.json" ->
                    challengeResp(403, interactive = false)
                else -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
            }
        }

        launchAndWaitReady()
        LinDoDiagnosticLogger.clearAllLogs()
        hits.clear()

        val res = executeViaBridgeSync(url = "https://linux.do/t/999888.json", method = "GET")
        assertEquals("Expected silent auto-pass + 200 OK replay, got ${res?.first}", 200, res?.first)
        assertEquals("sim_cf_s7_fresh", readLiveCfClearance())
        assertTrue(
            "Non-interactive Managed Challenge with Turnstile DOM must NEVER escalate to INTERACTIVE_MODAL",
            hits.none { it.role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL }
        )
        val silentLog = LinDoDiagnosticLogger.snapshotEntries().lastOrNull {
            it.tag == "SilentVerify" && it.summary.contains("Cloudflare verification completed")
        }?.summary.orEmpty()
        assertTrue("Expected outcome=passed:rotated in SilentVerify log, got: $silentLog", silentLog.contains("outcome=passed:rotated"))
    }

    /**
     * 场景 S8（v1.1.19 真机主动刷盾死循环复现回归）：
     * 当用户通过被动恢复入口（「需安全确认」轻胶囊）打开验证时，`/challenge` 命中的 Cloudflare 强制 WAF 规则即使在已成功签发新有效票据
     * `sim_cf_s8_manual_fresh` 后，重定向回 `GET /challenge` 仍继续返回 403 挑战页（不返回 404），但普通站点接口
     * `/session/csrf.json` 已认可该新票据并返回 200 OK。
     *
     * 断言：
     * 1) `AndroidWebLoginModal` 剥离 `#lindo-verify` 请求干净 `/challenge`；
     * 2) 挑战提交重定向后通过同源 `/session/csrf.json` XHR 确认新票据有效并立即自动收起完成，绝不无限重刷验证框！
     */
    @Test
    fun s8_passiveVerifyWhenChallengeEndpointReChallenges_completesSingleShotWithoutLoop() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_s8_incumbent")
        val modalMint = AtomicBoolean(false)

        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            val host = req.url?.host.orEmpty()
            val path = req.url?.path.orEmpty()
            val method = req.method.orEmpty().uppercase()
            val liveCf = readLiveCfClearance()
            hits.add(InterceptedHit(role, method, path, req.url.toString(), liveCf, req.isForMainFrame))
            if (!host.equals("linux.do", ignoreCase = true)) return@WebViewTestInterceptor empty204()
            when {
                path == "/session/csrf.json" -> {
                    if (liveCf == "sim_cf_s8_manual_fresh") {
                        jsonResp(200, "OK", """{"csrf":"sim_csrf_s8_confirmed"}""")
                    } else {
                        challengeResp(403)
                    }
                }
                path == "/site.json" -> jsonResp(200, "OK", """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, "OK", """{"notifications":[]}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found", "Not Found.")
                path.startsWith("/challenge") && role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL -> {
                    if (modalMint.compareAndSet(false, true)) {
                        mintCfClearanceDelayed("sim_cf_s8_manual_fresh", delayMs = 180L)
                    }
                    // 即使已签发 sim_cf_s8_manual_fresh，/challenge 始终继续返回 403 挑战页（模拟强制挑战规则死循环）
                    challengeResp(403, interactive = true, autoSubmitAfterMs = 280L)
                }
                else -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
            }
        }

        launchAndWaitReady()
        LinDoDiagnosticLogger.clearAllLogs()
        hits.clear()

        val modalBeforeManual = MainActivity.currentModalSessionNonceForTest()
        NetworkPolicyEngine.updateVerifyAttentionNeeded(true)
        composeRule.runOnUiThread {
            do_.linux.lindo.ui.PlatformSessionRecovery.verifyPillVisible = true
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("需安全确认").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("需安全确认").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            MainActivity.currentModalSessionNonceForTest() > modalBeforeManual &&
                !NetworkRecoveryPolicy.androidVerifying &&
                readLiveCfClearance() == "sim_cf_s8_manual_fresh"
        }
        assertEquals("sim_cf_s8_manual_fresh", readLiveCfClearance())
        assertTrue(
            "WebView must strip #lindo-verify fragment on network load",
            hits.filter { it.role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL && it.path.startsWith("/challenge") }
                .all { !it.url.contains("#lindo-verify") }
        )
        assertTrue(
            "Expected rotated cf_clearance XHR confirmation log",
            LinDoDiagnosticLogger.snapshotEntries().any {
                it.tag == "SiteVerify" && it.summary.contains("confirmed via /session/csrf.json XHR")
            }
        )
    }

    /**
     * 场景 S9（精确复现 v1.1.21 10:17:05 `POST /posts.json -> 403` 根因回归）：
     * - `POST /posts.json` 同时要求有效 `cf_clearance` 与 Discourse 指纹插件签发的 `_rt` HttpOnly Cookie；
     * - `/challenge` 通过后返回裸 404（`origin404=true`），本身不会运行 Discourse Ember/指纹插件；
     * - 验证通过后 `ensureDiscourseSessionBootstrap` 在同源 `apiWebView` 内执行轻量指纹插件上报，铸造 `_rt=sim_rt_s9_ok`；
     * - 随后单次重放 `POST /posts.json` 同时携带 `sim_cf_s9_fresh` + `sim_rt_s9_ok` 直接返回 `200 OK`，绝不触发二次 403 与 60s 冷却！
     */
    @Test
    fun s9_postWriteAfterOrigin404Verify_bootstrapsRtCookieAndSucceedsOnSingleReplay() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_s9_stale")
        val challengeStarted = AtomicBoolean(false)
        val mockFingerprintPluginJs = """
            // initializers/fingerprint
            (function() {
              var fpMod = (function(e){e.load=function(){return Promise.resolve({get:function(){return Promise.resolve({visitorId:'v_sim_9',version:'4.2.0',components:{platform:{value:'Android'}}});}});};Object.defineProperty(e,"__esModule",{value:!0}),e})({});
              function L(u, o) { return fetch(u, o); }
              L("/fingerprint/sim_report",{type:"POST",data:{visitor_id:"v_sim_9",version:"4.2.0",data:"{}"}});
            })();
        """.trimIndent()
        val mockHomeHtml = """
            <!doctype html><html><head><meta name="csrf-token" content="sim_csrf_s9_home">
            <script defer src="/assets/plugins/discourse-fingerprint-sim.digested.js" data-official="false"></script>
            </head><body><div id="d-splash"></div></body></html>
        """.trimIndent()

        fun readLiveRt(): String? = runCatching {
            val raw = CookieManager.getInstance().getCookie("https://linux.do").orEmpty()
            raw.split(';').map { it.trim() }.firstOrNull { it.startsWith("_rt=") }?.substringAfter('=')
        }.getOrNull()

        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            val host = req.url?.host.orEmpty()
            val path = req.url?.path.orEmpty()
            val method = req.method.orEmpty().uppercase()
            val liveCf = readLiveCfClearance()
            val liveRt = readLiveRt()
            hits.add(InterceptedHit(role, method, path, req.url.toString(), liveCf, req.isForMainFrame))
            if (!host.equals("linux.do", ignoreCase = true)) return@WebViewTestInterceptor empty204()
            when {
                path == "/" && req.url?.query?.contains("__lindo_session_bootstrap") == true -> {
                    if (liveCf == "sim_cf_s9_fresh") htmlResp(200, "OK", mockHomeHtml)
                    else challengeResp(403)
                }
                path == "/assets/plugins/discourse-fingerprint-sim.digested.js" ->
                    android.webkit.WebResourceResponse(
                        "application/javascript",
                        "utf-8",
                        200,
                        "OK",
                        mapOf("Cache-Control" to "public, max-age=31536000"),
                        java.io.ByteArrayInputStream(mockFingerprintPluginJs.toByteArray(Charsets.UTF_8))
                    )
                path == "/fingerprint/sim_report" && method == "POST" && liveCf == "sim_cf_s9_fresh" -> {
                    CookieManager.getInstance().setCookie("https://linux.do", "_rt=sim_rt_s9_ok; Path=/; Secure; HttpOnly; SameSite=Lax")
                    CookieManager.getInstance().flush()
                    jsonResp(200, "OK", """{"success":"OK"}""")
                }
                path == "/session/csrf.json" -> jsonResp(200, "OK", """{"csrf":"sim_csrf_s9"}""")
                path == "/site.json" -> jsonResp(200, "OK", """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, "OK", """{"notifications":[]}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found", "Not Found.")
                path.startsWith("/challenge") && (role == MainActivity.WebViewHostRole.SILENT_VERIFY || role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL) -> {
                    if (liveCf == "sim_cf_s9_fresh") {
                        origin404Resp()
                    } else {
                        if (challengeStarted.compareAndSet(false, true)) {
                            mintCfClearanceDelayed("sim_cf_s9_fresh", delayMs = 200L)
                        }
                        challengeResp(403, interactive = true, autoSubmitAfterMs = 320L)
                    }
                }
                path == "/posts.json" && method == "POST" -> {
                    if (liveCf == "sim_cf_s9_fresh" && liveRt == "sim_rt_s9_ok") {
                        jsonResp(200, "OK", """{"id":88001,"post_number":2,"cooked":"<p>reply ok</p>"}""")
                    } else {
                        challengeResp(403)
                    }
                }
                else -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
            }
        }

        launchAndWaitReady()
        LinDoDiagnosticLogger.clearAllLogs()
        hits.clear()

        val res = executeViaBridgeSync(
            url = "https://linux.do/posts.json",
            method = "POST",
            formParams = mapOf("topic_id" to "3278828", "raw" to "测试过盾后带 _rt 回复一次成功"),
            headers = mapOf("Referer" to "https://linux.do/t/3278828")
        )
        assertEquals("Expected POST /posts.json 200 OK after /challenge + _rt bootstrap, got ${res?.first}: ${res?.second?.take(100)}", 200, res?.first)
        assertEquals("sim_cf_s9_fresh", readLiveCfClearance())
        assertEquals("sim_rt_s9_ok", readLiveRt())
        assertFalse("Must NOT enter 60s ineffective cooldown", NetworkPolicyEngine.verifyCoordinator.isInCooldown())
    }

    /**
     * 场景 S10（同窗二次 `/challenge` 盾牌遮罩保持回归：慢速 VPN 780ms 响应 + `<30ms` DOM 事件 + 900ms `/session/csrf.json` XHR）：
     * - 首轮 Turnstile 提交跳回 `GET /challenge` 后，模拟蜂窝 VPN 耗时 780ms 才到达 `onPageCommitVisible`，
     *   且新页面在 `15ms` 内即发出 `interactiveBegin` / 挂载 `#challenge-stage`，同时 `/session/csrf.json` XHR 耗时 900ms 才返回 200 OK；
     * - 断言：「安全确认已完成，正在恢复…」遮罩一旦盖上，在 XHR 确认完成关窗前绝不提前掀开（零二次露盾、单次闭环）！
     */
    @Test
    fun s10_sameModalSecondaryChallengeWithSlowVpnAndSlowXhr_holdsRecoveryMaskUntilConfirmed() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_s10_stale")
        val modalNavCount = java.util.concurrent.atomic.AtomicInteger(0)
        val postSubmitRedirectStarted = AtomicBoolean(false)

        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            val host = req.url?.host.orEmpty()
            val path = req.url?.path.orEmpty()
            val method = req.method.orEmpty().uppercase()
            val liveCf = readLiveCfClearance()
            hits.add(InterceptedHit(role, method, path, req.url.toString(), liveCf, req.isForMainFrame))
            if (!host.equals("linux.do", ignoreCase = true)) return@WebViewTestInterceptor empty204()
            when {
                path == "/session/csrf.json" && role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL -> {
                    if (liveCf == "sim_cf_s10_rotated") {
                        Thread.sleep(900L)
                        jsonResp(200, "OK", """{"csrf":"sim_csrf_s10_ok"}""")
                    } else {
                        challengeResp(403)
                    }
                }
                path == "/session/csrf.json" -> jsonResp(200, "OK", """{"csrf":"sim_csrf_s10_bridge"}""")
                path == "/site.json" -> jsonResp(200, "OK", """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, "OK", """{"notifications":[]}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found", "Not Found.")
                path.startsWith("/challenge") && role == MainActivity.WebViewHostRole.SILENT_VERIFY -> {
                    // 静默阶段立即触发 interactiveBegin 原位升舱交棒给弹窗
                    challengeResp(403, interactive = true)
                }
                path.startsWith("/challenge") && role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL && req.isForMainFrame -> {
                    val navIdx = modalNavCount.incrementAndGet()
                    postSubmitRedirectStarted.set(true)
                    // 模拟蜂窝 VPN 下 Turnstile 提交重定向回 GET /challenge 耗时 780ms 才返回挑战 HTML，并附带轮换后的新 cf_clearance
                    mintCfClearanceDelayed("sim_cf_s10_rotated", delayMs = 120L)
                    Thread.sleep(780L)
                    val fastSecondaryChallengeHtml = """
                        <!doctype html><html dir="ltr"><head><title>Just a moment...</title></head>
                        <body>
                          <div id="challenge-stage"><div class="cf-turnstile"></div>
                            <iframe src="https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/g/turnstile/v1"></iframe>
                          </div>
                          <script>
                            window._cf_chl_opt={cType:'managed'};
                            setTimeout(function(){ window.postMessage('interactiveBegin', '*'); }, 15);
                          </script>
                        </body></html>
                    """.trimIndent()
                    Log.i("ShieldSimS10", "INTERACTIVE_MODAL /challenge navIdx=$navIdx")
                    htmlResp(403, "Forbidden", fastSecondaryChallengeHtml, mapOf("cf-mitigated" to "challenge"))
                }
                path.contains("/custom-reactions/") && liveCf == "sim_cf_s10_rotated" ->
                    jsonResp(200, "OK", """{"id":25500001,"reaction_users_count":1}""")
                path.contains("/custom-reactions/") ->
                    challengeResp(403)
                else -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
            }
        }

        launchAndWaitReady()
        LinDoDiagnosticLogger.clearAllLogs()
        hits.clear()

        // 驱动交棒弹窗内的首轮 Turnstile 自动提交重定向
        val reqDone = AtomicBoolean(false)
        val reqRes = AtomicReference<Pair<Int, String>?>(null)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                reqRes.set(
                    UserApiKeyAuthManager.webViewHttpExecutor!!.invoke(
                        "https://linux.do/discourse-reactions/posts/25500001/custom-reactions/heart/toggle.json",
                        "PUT",
                        null,
                        mapOf("Accept" to "application/json", "X-Requested-With" to "XMLHttpRequest")
                    )
                )
            } finally {
                reqDone.set(true)
            }
        }

        // 等待交棒弹窗打开，然后在弹窗内模拟用户点击完第 1 个盾触发单次跳转回 /challenge
        MainActivity.postChallengeMaskDropCountForTest = 0
        composeRule.waitUntil(timeoutMillis = 8_000L) { NetworkRecoveryPolicy.androidVerifying }

        // 等待请求闭环或验证期间持续采样「安全确认已完成，正在恢复…」遮罩状态
        var sawConfirmMask = false
        val deadline = System.currentTimeMillis() + 20_000L
        var triggeredDialogNav = false
        while (!reqDone.get() && System.currentTimeMillis() < deadline) {
            if (NetworkRecoveryPolicy.androidVerifying && !triggeredDialogNav) {
                // 查找进程内所有 Window 的顶层可见验证 WebView 触发单次首轮提交重定向
                mainHandler.post {
                    if (triggeredDialogNav) return@post
                    runCatching {
                        val wmgClass = Class.forName("android.view.WindowManagerGlobal")
                        val wmg = wmgClass.getMethod("getInstance").invoke(null)
                        @Suppress("UNCHECKED_CAST")
                        val views = wmgClass.getMethod("getViewRootNames").let { _ ->
                            val f = wmgClass.getDeclaredField("mViews").apply { isAccessible = true }
                            f.get(wmg) as? List<android.view.View>
                        }.orEmpty()
                        fun findDialogWv(v: android.view.View): android.webkit.WebView? {
                            if (v is android.webkit.WebView && v.url?.contains("/challenge") == true && v.alpha > 0.5f) return v
                            if (v is android.view.ViewGroup) {
                                for (i in 0 until v.childCount) {
                                    findDialogWv(v.getChildAt(i))?.let { return it }
                                }
                            }
                            return null
                        }
                        for (root in views) {
                            val wv = findDialogWv(root)
                            if (wv != null && !postSubmitRedirectStarted.get()) {
                                triggeredDialogNav = true
                                wv.evaluateJavascript("window.location.replace('https://linux.do/challenge');", null)
                                break
                            }
                        }
                    }
                }
            }
            if (postSubmitRedirectStarted.get() && NetworkRecoveryPolicy.androidVerifying) {
                val maskVisibleNow = runCatching {
                    composeRule.onAllNodes(
                        hasTestTag("verify_modal_recovery_mask").or(hasText("安全确认已完成，正在恢复", substring = true)),
                        useUnmergedTree = true
                    ).fetchSemanticsNodes().isNotEmpty()
                }.getOrDefault(false)
                if (maskVisibleNow) {
                    sawConfirmMask = true
                }
            }
            Thread.sleep(60L)
        }

        assertTrue("Expected request to complete within budget", reqDone.get())
        assertEquals("Expected PUT reaction 200 OK after XHR confirmation", 200, reqRes.get()?.first)
        assertEquals("sim_cf_s10_rotated", readLiveCfClearance())
        assertTrue("Expected post-Turnstile redirect to occur in modal", postSubmitRedirectStarted.get())
        assertTrue("Expected recovery confirmation mask to be displayed during post-submit redirect", sawConfirmMask)
        assertEquals(
            "Confirmation mask MUST NOT drop even for a single frame (<50ms / 240ms / 800ms / 1200ms) while /session/csrf.json XHR is confirming rotated cf_clearance",
            0,
            MainActivity.postChallengeMaskDropCountForTest
        )
        assertEquals("Modal should only navigate back to /challenge once (zero double-shield loop)", 1, modalNavCount.get())
    }

    /**
     * 场景 S11（裸 `/challenge` 404 零票防假通过 + 自动回退 `https://linux.do/` 闭环回归）：
     * - 旧票据已被 403 证伪后打开验证，`/challenge` 返回不含 `cf_clearance` 且不含 `<meta name="csrf-token">` 的裸 404，
     *   同时同源 `/session/csrf.json` XHR 仍返回 403 挑战；
     * - 断言：绝不盲目零票判 Passed，而是自动单次回退至 `https://linux.do/` 触发真实 Turnstile 签发 `sim_cf_s11_main_fresh` 后完成！
     */
    @Test
    fun s11_bareOrigin404WithoutClearanceWhenCsrfChallenged_fallsBackToMainSiteAndRotates() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_s11_stale")
        val challengePhaseArmed = AtomicBoolean(false)
        val mainSiteChallengeServed = AtomicBoolean(false)

        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            val host = req.url?.host.orEmpty()
            val path = req.url?.path.orEmpty()
            val method = req.method.orEmpty().uppercase()
            val liveCf = readLiveCfClearance()
            hits.add(InterceptedHit(role, method, path, req.url.toString(), liveCf, req.isForMainFrame))
            if (!host.equals("linux.do", ignoreCase = true)) return@WebViewTestInterceptor empty204()
            when {
                path == "/session/csrf.json" -> {
                    if (!challengePhaseArmed.get() || liveCf == "sim_cf_s11_main_fresh") {
                        jsonResp(200, "OK", """{"csrf":"sim_csrf_s11_ok"}""")
                    } else {
                        challengeResp(403)
                    }
                }
                path == "/site.json" -> jsonResp(200, "OK", """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, "OK", """{"notifications":[]}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found", "Not Found.")
                path.startsWith("/challenge") && role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL -> {
                    // 无 meta csrf 且未签发新票据的裸 404
                    htmlResp(404, "Not Found", """<!doctype html><html><head><title>404 Not Found</title></head><body><div class="page-not-found">Not Found</div></body></html>""")
                }
                (path == "/" || path.isEmpty()) && role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL && req.isForMainFrame -> {
                    if (liveCf == "sim_cf_s11_main_fresh") {
                        htmlResp(
                            200,
                            "OK",
                            """<!doctype html><html><head><meta name="csrf-token" content="sim_csrf_s11_home"><title>LINUX DO</title></head><body><div id="d-splash"></div><header class="d-header"></header></body></html>"""
                        )
                    } else {
                        if (mainSiteChallengeServed.compareAndSet(false, true)) {
                            mintCfClearanceDelayed("sim_cf_s11_main_fresh", delayMs = 180L)
                        }
                        val autoMainRedirectHtml = """
                            <!doctype html><html dir="ltr"><head><title>Just a moment...</title></head>
                            <body><div id="challenge-stage"><div class="cf-turnstile"></div></div>
                            <script>
                              window._cf_chl_opt={cType:'managed'};
                              setTimeout(function(){ window.postMessage('interactiveBegin', '*'); }, 30);
                              setTimeout(function(){ window.location.replace('https://linux.do/'); }, 300);
                            </script></body></html>
                        """.trimIndent()
                        htmlResp(403, "Forbidden", autoMainRedirectHtml, mapOf("cf-mitigated" to "challenge"))
                    }
                }
                else -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
            }
        }

        launchAndWaitReady()
        challengePhaseArmed.set(true)
        CfClearanceAuthority.noteChallenged("sim_cf_s11_stale")
        hits.clear()

        val beforeModal = MainActivity.currentModalSessionNonceForTest()
        PlatformSessionRecovery.onExpandVerifyPill?.let { expand -> mainHandler.post { expand() } }
        composeRule.waitUntil(timeoutMillis = 12_000L) {
            MainActivity.currentModalSessionNonceForTest() > beforeModal &&
                !NetworkRecoveryPolicy.androidVerifying &&
                readLiveCfClearance() == "sim_cf_s11_main_fresh"
        }
        assertTrue("Expected fallback to https://linux.do/ main site when bare /challenge 404 had challenged CSRF", mainSiteChallengeServed.get())
        assertEquals("sim_cf_s11_main_fresh", readLiveCfClearance())
    }

    /**
     * 场景 S12（回帖 A 过盾 + 铸造 `_rt` -> 数秒内点「去验证」免删健康新票 -> 紧接着回帖 B 遇突发 `429 [cf-mitigated: challenge]` 退让成功全链路回归）：
     * 1) 回复帖子 A 撞 403 盾 -> 升舱单次过盾拿到 `sim_cf_s12_fresh` + 铸造 `sim_rt_s12_ok` -> 重放 `POST /posts.json` 200 OK；
     * 2) 2s 内点击「去验证」 -> 正常开窗（零静默死锁）且保留刚旋转的 `sim_cf_s12_fresh`，经 `/session/csrf.json` 200 OK 实测确认后瞬间完成（零二次刷盾）；
     * 3) 随后立即回复帖子 B，首个请求遭遇突发 `429 [cf-mitigated: challenge]` -> `Cf429AdaptiveClassifier` 短退避重试成功 200 OK，绝不清空健康 `sim_cf_s12_fresh`、绝不重弹验证窗！
     */
    @Test
    fun s12_replyTopicAThenImmediateGoVerifyAndTopicBBurst429_preservesClearanceZeroSecondVerify() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_s12_stale")
        val challengePhaseArmed = AtomicBoolean(false)
        val topicBPhaseArmed = AtomicBoolean(false)
        val topicAChallengeStarted = AtomicBoolean(false)
        val topicBFirst429Injected = AtomicBoolean(false)
        val topicBRefererSeen = AtomicReference<String>("")
        val extraTurnstileRenderedAfterRotation = AtomicBoolean(false)
        val mockFingerprintPluginJs = """
            // initializers/fingerprint
            (function() {
              var fpMod = (function(e){e.load=function(){return Promise.resolve({get:function(){return Promise.resolve({visitorId:'v_sim_12',version:'4.2.0',components:{platform:{value:'Android'}}});}});};Object.defineProperty(e,"__esModule",{value:!0}),e})({});
              function L(u, o) { return fetch(u, o); }
              L("/fingerprint/sim_report",{type:"POST",data:{visitor_id:"v_sim_12",version:"4.2.0",data:"{}"}});
            })();
        """.trimIndent()
        val mockHomeHtml = """
            <!doctype html><html><head><meta name="csrf-token" content="sim_csrf_s12_home">
            <script defer src="/assets/plugins/discourse-fingerprint-sim12.digested.js" data-official="false"></script>
            </head><body><div id="d-splash"></div></body></html>
        """.trimIndent()

        fun readLiveRt(): String? = runCatching {
            val raw = CookieManager.getInstance().getCookie("https://linux.do").orEmpty()
            raw.split(';').map { it.trim() }.firstOrNull { it.startsWith("_rt=") }?.substringAfter('=')
        }.getOrNull()

        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            val host = req.url?.host.orEmpty()
            val path = req.url?.path.orEmpty()
            val method = req.method.orEmpty().uppercase()
            val liveCf = readLiveCfClearance()
            val liveRt = readLiveRt()
            hits.add(InterceptedHit(role, method, path, req.url.toString(), liveCf, req.isForMainFrame))
            if (!host.equals("linux.do", ignoreCase = true)) return@WebViewTestInterceptor empty204()
            when {
                path == "/" && req.url?.query?.contains("__lindo_session_bootstrap") == true -> {
                    if (liveCf == "sim_cf_s12_fresh") htmlResp(200, "OK", mockHomeHtml)
                    else challengeResp(403)
                }
                path == "/assets/plugins/discourse-fingerprint-sim12.digested.js" ->
                    WebResourceResponse(
                        "application/javascript",
                        "utf-8",
                        200,
                        "OK",
                        mapOf("Cache-Control" to "public, max-age=31536000"),
                        ByteArrayInputStream(mockFingerprintPluginJs.toByteArray(Charsets.UTF_8))
                    )
                path == "/fingerprint/sim_report" && method == "POST" && liveCf == "sim_cf_s12_fresh" -> {
                    CookieManager.getInstance().setCookie("https://linux.do", "_rt=sim_rt_s12_ok; Path=/; Secure; HttpOnly; SameSite=Lax")
                    CookieManager.getInstance().flush()
                    jsonResp(200, "OK", """{"success":"OK"}""")
                }
                path == "/session/csrf.json" -> {
                    if (!challengePhaseArmed.get() || liveCf == "sim_cf_s12_fresh") {
                        jsonResp(200, "OK", """{"csrf":"sim_csrf_s12_ok"}""")
                    } else {
                        challengeResp(403)
                    }
                }
                path == "/site.json" -> jsonResp(200, "OK", """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, "OK", """{"notifications":[]}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found", "Not Found.")
                path.startsWith("/challenge") && (role == MainActivity.WebViewHostRole.SILENT_VERIFY || role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL) -> {
                    if (liveCf == "sim_cf_s12_fresh") {
                        // 携带刚旋转的有效新票据访问 /challenge 时直接返回裸 404（不弹二盾）
                        htmlResp(404, "Not Found", """<!doctype html><html><head><title>404 Not Found</title></head><body><div class="page-not-found">Not Found</div></body></html>""")
                    } else {
                        if (topicAChallengeStarted.get()) {
                            extraTurnstileRenderedAfterRotation.set(true)
                        }
                        if (topicAChallengeStarted.compareAndSet(false, true)) {
                            mintCfClearanceDelayed("sim_cf_s12_fresh", delayMs = 180L)
                        }
                        challengeResp(403, interactive = true, autoSubmitAfterMs = 300L)
                    }
                }
                path == "/posts.json" && method == "POST" -> {
                    if (liveCf == "sim_cf_s12_fresh" && liveRt == "sim_rt_s12_ok") {
                        val ref = req.requestHeaders?.entries?.firstOrNull { it.key.equals("Referer", true) }?.value.orEmpty()
                        if (topicBPhaseArmed.get()) {
                            topicBRefererSeen.set(ref)
                        }
                        if (topicBPhaseArmed.get() && topicBFirst429Injected.compareAndSet(false, true)) {
                            challengeResp(429)
                        } else {
                            jsonResp(200, "OK", """{"id":99002,"post_number":3,"cooked":"<p>ok</p>"}""")
                        }
                    } else {
                        challengeResp(403)
                    }
                }
                else -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
            }
        }

        launchAndWaitReady()
        challengePhaseArmed.set(true)
        LinDoDiagnosticLogger.clearAllLogs()
        hits.clear()

        // Step 1: 回复帖子 A -> 单次过盾 + 铸造 _rt + 重放 200 OK
        val resA = executeViaBridgeSync(
            url = "https://linux.do/posts.json",
            method = "POST",
            formParams = mapOf("topic_id" to "1001", "raw" to "回复第一个帖子"),
            headers = mapOf("Referer" to "https://linux.do/t/1001")
        )
        assertEquals(200, resA?.first)
        assertEquals("sim_cf_s12_fresh", readLiveCfClearance())
        assertEquals("sim_rt_s12_ok", readLiveRt())

        // Step 2: 2s 内点击「去验证」 -> 正常开窗但不预删刚签发的 sim_cf_s12_fresh，经 /session/csrf.json 200 OK 瞬间完成且零二次弹盾
        extraTurnstileRenderedAfterRotation.set(false)
        val beforeGoVerify = MainActivity.currentModalSessionNonceForTest()
        PlatformSessionRecovery.onExpandVerifyPill?.let { expand -> mainHandler.post { expand() } }
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            MainActivity.currentModalSessionNonceForTest() > beforeGoVerify &&
                !NetworkRecoveryPolicy.androidVerifying &&
                !NetworkPolicyEngine.verifyCoordinator.isActive()
        }
        assertFalse("Freshly rotated cf_clearance must NOT be deleted on immediate 去验证 causing a 2nd Turnstile", extraTurnstileRenderedAfterRotation.get())
        assertEquals("sim_cf_s12_fresh", readLiveCfClearance())
        assertTrue(CfClearanceAuthority.hasHealthyIncumbent())

        // Step 3: 紧接着去回复帖子 B，首包遇突发 429 [cf-mitigated: challenge] -> Cf429AdaptiveClassifier 短退避重试 200 OK，零弹窗、零清票据！
        topicBPhaseArmed.set(true)
        val modalBeforeTopicB = MainActivity.currentModalSessionNonceForTest()
        val resB = executeViaBridgeSync(
            url = "https://linux.do/posts.json",
            method = "POST",
            formParams = mapOf("topic_id" to "1002", "raw" to "紧接着回复第二个帖子"),
            headers = mapOf("Referer" to "https://linux.do/t/1002")
        )
        assertEquals("Expected Topic B reply 200 OK after burst 429 short backoff, got ${resB?.first}", 200, resB?.first)
        assertTrue("Expected burst 429 to have been injected once on Topic B", topicBFirst429Injected.get())
        assertEquals("https://linux.do/t/1002", topicBRefererSeen.get())
        assertEquals("Burst 429 with healthy cf_clearance must open 0 modals", modalBeforeTopicB, MainActivity.currentModalSessionNonceForTest())
        assertEquals("sim_cf_s12_fresh", readLiveCfClearance())
        assertTrue("Healthy cf_clearance must remain intact after burst 429 recovery", CfClearanceAuthority.hasHealthyIncumbent())
    }

    /**
     * 场景 S13（v1.1.24 根因 A/B/C/D 真机级端到端门禁）：
     * 1) 冷启动零 `cold_start` `SessionBootstrap`（绝不在冷启动与首屏并发抓取 `/` HTML + 插件 JS 打爆 429）；
     * 2) Turnstile 签发新票 `sim_cf_s13_rotated` 并重定向二次 `/challenge` 期间，同源 `/session/csrf.json` 返回
     *    `HTTP 429 [cf-mitigated: challenge]`（初探 + 1.5s 退避重试均返回 429） -> 绝不将新票拉黑为 403 死票、
     *    绝不掀开遮罩无限刷第 2/3 个盾，单次采纳新票完成收尾；
     * 3) `https://connect.linux.do/` 遇交互挑战时直接在内置弹窗打开 `https://connect.linux.do/`（零访问主站 `/challenge`、
     *    绝不预删或拉黑主站 `linux.do` 的健康 `sim_cf_s13_rotated`），提取 100 天数据写入 `ConnectReportCache` 后自动关窗，
     *    且二次调用 `fetchConnectTrustLevelReport` 命中缓存 0 网络请求直接返回！
     */
    @Test
    fun s13_postTurnstile429OnCsrfProbeAdoptsRotatedTicket_zeroColdStartBootstrap_and_connectChallengePreservesMainCf() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_s13_stale")
        do_.linux.lindo.core.connect.ConnectReportCache.clearAll()
        val challengePhaseArmed = AtomicBoolean(false)
        val postSubmitRedirectStarted = AtomicBoolean(false)
        val modalChallengeNavCount = java.util.concurrent.atomic.AtomicInteger(0)
        val modalCsrf429ProbeCount = java.util.concurrent.atomic.AtomicInteger(0)
        val connectModalOpenedUrls = CopyOnWriteArrayList<String>()

        val mockConnectLiveHtml = """
            <!doctype html><html><head><title>LINUX DO Connect</title></head>
            <body>
              <div class="card">
                <h2 class="card-title">信任等级 3 要求</h2>
                <div class="card-subtitle">过去 100 天内</div>
                <span class="badge badge-success">符合信任等级 3</span>
                <div class="tl3-ring">
                  <div class="tl3-ring-circle met" style="--val: 72; --max: 50;"></div>
                  <div class="tl3-ring-label">访问天数</div>
                </div>
                <div class="tl3-bar-item">
                  <div class="tl3-bar-label">浏览话题</div>
                  <div class="tl3-bar-nums">620 / 500</div>
                  <div class="tl3-bar-fill met" style="--val: 620; --max: 500;"></div>
                </div>
              </div>
            </body></html>
        """.trimIndent()

        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            val host = req.url?.host.orEmpty()
            val path = req.url?.path.orEmpty()
            val method = req.method.orEmpty().uppercase()
            val liveCf = readLiveCfClearance()
            hits.add(InterceptedHit(role, method, path, req.url.toString(), liveCf, req.isForMainFrame))

            if (host.equals("connect.linux.do", ignoreCase = true)) {
                return@WebViewTestInterceptor when (role) {
                    MainActivity.WebViewHostRole.CONNECT_PROBE -> {
                        // 模拟 connect.linux.do 子域触发交互式 Turnstile 挑战
                        challengeResp(403, interactive = true)
                    }
                    MainActivity.WebViewHostRole.INTERACTIVE_MODAL -> {
                        if (req.isForMainFrame) {
                            connectModalOpenedUrls.add(req.url.toString())
                        }
                        htmlResp(200, "OK", mockConnectLiveHtml)
                    }
                    else -> htmlResp(200, "OK", mockConnectLiveHtml)
                }
            }

            if (!host.equals("linux.do", ignoreCase = true)) return@WebViewTestInterceptor empty204()
            when {
                path == "/session/csrf.json" && role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL -> {
                    modalCsrf429ProbeCount.incrementAndGet()
                    // 模拟共享 VPN 在 Turnstile 签发新票后仍处于 Cloudflare 429 速率限流窗口（含 cf-mitigated: challenge）
                    challengeResp(429)
                }
                path == "/session/csrf.json" -> jsonResp(200, "OK", """{"csrf":"sim_csrf_s13_bridge"}""")
                path == "/site.json" -> jsonResp(200, "OK", """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, "OK", """{"notifications":[]}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found", "Not Found.")
                path.startsWith("/challenge") && role == MainActivity.WebViewHostRole.SILENT_VERIFY -> {
                    challengeResp(403, interactive = true)
                }
                path.startsWith("/challenge") && role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL && req.isForMainFrame -> {
                    modalChallengeNavCount.incrementAndGet()
                    postSubmitRedirectStarted.set(true)
                    mintCfClearanceDelayed("sim_cf_s13_rotated", delayMs = 80L)
                    val secondaryChallengeHtml = """
                        <!doctype html><html dir="ltr"><head><title>Just a moment...</title></head>
                        <body>
                          <div id="challenge-stage"><div class="cf-turnstile"></div>
                            <iframe src="https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/g/turnstile/v1"></iframe>
                          </div>
                          <script>
                            window._cf_chl_opt={cType:'managed'};
                            setTimeout(function(){ window.postMessage('interactiveBegin', '*'); }, 20);
                          </script>
                        </body></html>
                    """.trimIndent()
                    htmlResp(403, "Forbidden", secondaryChallengeHtml, mapOf("cf-mitigated" to "challenge"))
                }
                path.startsWith("/t/3290013.json") -> {
                    if (!challengePhaseArmed.get() || liveCf == "sim_cf_s13_rotated") {
                        jsonResp(200, "OK", """{"id":3290013,"title":"v1124_ok","post_stream":{"posts":[]}}""")
                    } else {
                        challengeResp(403)
                    }
                }
                else -> jsonResp(200, "OK", """{"topic_list":{"topics":[]}}""")
            }
        }

        // Step 1: 冷启动并校验绝不触发 cold_start SessionBootstrap
        launchAndWaitReady()
        val coldStartBootstrapHits = hits.filter { it.url.contains("__lindo_session_bootstrap") }
        val coldStartBootstrapLogs = LinDoDiagnosticLogger.snapshotEntries().filter {
            it.tag == "SessionBootstrap" && it.summary.contains("reason=cold_start")
        }
        assertTrue("Cold start MUST NOT fire __lindo_session_bootstrap, got $coldStartBootstrapHits", coldStartBootstrapHits.isEmpty())
        assertTrue("Cold start MUST NOT log SessionBootstrap(reason=cold_start), got $coldStartBootstrapLogs", coldStartBootstrapLogs.isEmpty())

        // Step 2: 前台请求撞 403 升舱 -> Turnstile 签发 sim_cf_s13_rotated 并跳回二次 /challenge，期间 /session/csrf.json 持续返回 429 [cf-mitigated: challenge]
        challengePhaseArmed.set(true)
        LinDoDiagnosticLogger.clearAllLogs()
        hits.clear()
        MainActivity.postChallengeMaskDropCountForTest = 0

        val reqDone = AtomicBoolean(false)
        val reqRes = AtomicReference<Pair<Int, String>?>(null)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                reqRes.set(
                    UserApiKeyAuthManager.webViewHttpExecutor!!.invoke(
                        "https://linux.do/t/3290013.json?track_visit=true",
                        "GET",
                        null,
                        mapOf("Accept" to "application/json", "X-Requested-With" to "XMLHttpRequest")
                    )
                )
            } finally {
                reqDone.set(true)
            }
        }

        composeRule.waitUntil(timeoutMillis = 8_000L) { NetworkRecoveryPolicy.androidVerifying }
        val prefs = KeystorePreferences(InstrumentationRegistry.getInstrumentation().targetContext)
        assertEquals(
            "403 pre-purge in silentRevalidateChallenge MUST synchronously persist one-shot pre_verify_temp_cf_value before wiping WebKit",
            "sim_cf_s13_stale",
            prefs.getString("pre_verify_temp_cf_value", null)
        )

        val deadline = System.currentTimeMillis() + 22_000L
        var triggeredDialogNav = false
        var sawConfirmMask = false
        while (!reqDone.get() && System.currentTimeMillis() < deadline) {
            runCatching { composeRule.waitForIdle() }
            if (NetworkRecoveryPolicy.androidVerifying && !triggeredDialogNav) {
                mainHandler.post {
                    if (triggeredDialogNav) return@post
                    runCatching {
                        val wmgClass = Class.forName("android.view.WindowManagerGlobal")
                        val wmg = wmgClass.getMethod("getInstance").invoke(null)
                        @Suppress("UNCHECKED_CAST")
                        val views = wmgClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as? List<android.view.View>
                        fun findDialogWv(v: android.view.View): android.webkit.WebView? {
                            if (v is android.webkit.WebView && v.url?.contains("/challenge") == true && v.alpha > 0.5f) return v
                            if (v is android.view.ViewGroup) {
                                for (i in 0 until v.childCount) {
                                    findDialogWv(v.getChildAt(i))?.let { return it }
                                }
                            }
                            return null
                        }
                        for (root in views.orEmpty()) {
                            val wv = findDialogWv(root)
                            if (wv != null && !postSubmitRedirectStarted.get()) {
                                triggeredDialogNav = true
                                wv.evaluateJavascript("window.location.replace('https://linux.do/challenge');", null)
                                break
                            }
                        }
                    }
                }
            }
            if (postSubmitRedirectStarted.get() && NetworkRecoveryPolicy.androidVerifying) {
                val maskVisibleNow = runCatching {
                    composeRule.onAllNodes(
                        hasTestTag("verify_modal_recovery_mask").or(hasText("安全确认已完成，正在恢复", substring = true)),
                        useUnmergedTree = true
                    ).fetchSemanticsNodes().isNotEmpty()
                }.getOrDefault(false)
                if (maskVisibleNow) {
                    sawConfirmMask = true
                }
            }
            Thread.sleep(60L)
        }

        val s13Diag = buildString {
            append("triggeredDialogNav=").append(triggeredDialogNav)
            append(" postSubmitRedirect=").append(postSubmitRedirectStarted.get())
            append(" modalNavCount=").append(modalChallengeNavCount.get())
            append(" csrf429Probes=").append(modalCsrf429ProbeCount.get())
            append(" liveCf=").append(readLiveCfClearance())
            append(" androidVerifying=").append(NetworkRecoveryPolicy.androidVerifying)
            append(" forumStage=").append(PlatformSessionRecovery.forumConnection.stage)
            append("\nLogs:\n")
            LinDoDiagnosticLogger.snapshotEntries().forEach { e ->
                append("[").append(e.tag).append("] ").append(e.summary).append('\n')
            }
            append("Hits:\n")
            hits.forEach { h ->
                append(h.role).append(' ').append(h.method).append(' ').append(h.path).append(" cf=").append(h.cfClearance).append(" main=").append(h.isMainFrame).append('\n')
            }
        }
        assertTrue("Expected request to complete within budget without infinite shield loop\n$s13Diag", reqDone.get())
        assertEquals("Expected replay GET /t/3290013.json 200 OK with adopted rotated ticket", 200, reqRes.get()?.first)
        assertTrue("Expected initial + 1.5s retry 429 probes on /session/csrf.json (>=2), got ${modalCsrf429ProbeCount.get()}", modalCsrf429ProbeCount.get() >= 2)
        assertEquals("sim_cf_s13_rotated", readLiveCfClearance())
        assertFalse("429 on /session/csrf.json MUST NEVER blacklist freshly rotated ticket", CfClearanceAuthority.isChallenged("sim_cf_s13_rotated"))
        assertTrue("Adopted rotated ticket must be healthy incumbent", CfClearanceAuthority.hasHealthyIncumbent())
        assertTrue("Adopted rotated ticket must record noteVerifyRotated", CfClearanceAuthority.isFreshlyRotatedWithin("sim_cf_s13_rotated"))
        assertEquals(
            "Adopting rotated ticket MUST clear pre_verify_temp_cf_value backup",
            null,
            prefs.getString("pre_verify_temp_cf_value", null)
        )
        assertEquals("Modal must NEVER loop onto a 2nd or 3rd shield", 1, modalChallengeNavCount.get())
        assertTrue("Expected recovery confirmation mask to be displayed during post-submit redirect", sawConfirmMask)
        assertEquals("Post-challenge recovery mask must NEVER drop during 1.5s 429 backoff retry", 0, MainActivity.postChallengeMaskDropCountForTest)

        // Step 3: Connect 子域交互挑战 -> 内置弹窗直接打开 https://connect.linux.do/（绝不访问主站 /challenge、绝不删主站 sim_cf_s13_rotated）
        hits.clear()
        connectModalOpenedUrls.clear()
        val connectDone = AtomicBoolean(false)
        val connectReportRef = AtomicReference<do_.linux.lindo.core.connect.ConnectTrustLevelReport?>(null)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                connectReportRef.set(LinuxDoRepository.fetchConnectTrustLevelReport(allowInteractiveEscalation = true))
            } finally {
                connectDone.set(true)
            }
        }
        composeRule.waitUntil(timeoutMillis = 15_000L) { connectDone.get() }
        val connectReport = connectReportRef.get()
        assertTrue("Expected live Connect 100-day report from embedded connect.linux.do modal", connectReport?.isLiveConnectData == true)
        assertEquals(72, connectReport?.daysVisited)
        assertTrue("Expected embedded modal to open https://connect.linux.do/, got $connectModalOpenedUrls", connectModalOpenedUrls.isNotEmpty() && connectModalOpenedUrls.all { it.startsWith("https://connect.linux.do") })
        assertTrue("Connect escalation MUST NOT hit main-site /challenge", hits.none { it.path.startsWith("/challenge") })
        assertEquals("Connect escalation MUST NOT purge main-site cf_clearance", "sim_cf_s13_rotated", readLiveCfClearance())
        assertFalse("Connect escalation MUST NOT mark main-site cf_clearance challenged", CfClearanceAuthority.isChallenged("sim_cf_s13_rotated"))
        assertTrue(CfClearanceAuthority.hasHealthyIncumbent())
        assertFalse("Closing Connect modal must NOT arm main-site verify dismiss snooze", NetworkPolicyEngine.isProactiveVerifySnoozed())

        // Step 4: ConnectReportCache 已命中时，无感刷新（CONNECT_PROBE 失败返回 null）必须 0 主站 Profile 请求直接返回缓存
        hits.clear()
        val cachedCheckDone = AtomicBoolean(false)
        val cachedCheckRef = AtomicReference<do_.linux.lindo.core.connect.ConnectTrustLevelReport?>(null)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                cachedCheckRef.set(LinuxDoRepository.fetchConnectTrustLevelReport(allowInteractiveEscalation = false))
            } finally {
                cachedCheckDone.set(true)
            }
        }
        composeRule.waitUntil(timeoutMillis = 10_000L) { cachedCheckDone.get() }
        assertEquals(72, cachedCheckRef.get()?.daysVisited)
        assertTrue(
            "ConnectReportCache hit must issue 0 resolveProfileOnce (/u/jedilus) requests, got $hits",
            hits.none { it.path.startsWith("/u/") || it.path == "/session/current.json" }
        )
        do_.linux.lindo.core.connect.ConnectReportCache.clearAll()

        // Step 5: 模拟 403 预删期间 App 被强杀（WebKit 无票但一次性临时备份仍在）-> 冷启动无死锁秒级恢复一次并清空备份标记
        kotlinx.coroutines.runBlocking {
            MainActivity.activeInstance!!.purgeCfCookiesInWebKit(
                MainActivity.currentWebViewCookieManager(),
                saveTempBackup = true
            )
        }
        assertEquals(null, readLiveCfClearance())
        assertEquals("sim_cf_s13_rotated", prefs.getString("pre_verify_temp_cf_value", null))

        scenario?.close()
        scenario = null
        CfClearanceAuthority.reset()
        CookieSentinel.clearAll()
        LinDoDiagnosticLogger.clearAllLogs()

        launchAndWaitReady()
        assertEquals(
            "Cold start after mid-verify kill MUST restore one-shot temp cf_clearance backup into WebKit",
            "sim_cf_s13_rotated",
            readLiveCfClearance()
        )
        assertEquals(
            "One-shot temp cf_clearance backup MUST be consumed and deleted on restore",
            null,
            prefs.getString("pre_verify_temp_cf_value", null)
        )
        assertTrue(
            "Restored one-shot temp cf_clearance backup must seed healthy incumbent for cold start",
            CfClearanceAuthority.hasHealthyIncumbent()
        )
        assertTrue(
            "Expected CfBackupRestore diagnostic log entry on cold-start restore",
            LinDoDiagnosticLogger.snapshotEntries().any { it.tag == "CfBackupRestore" }
        )
    }
}
