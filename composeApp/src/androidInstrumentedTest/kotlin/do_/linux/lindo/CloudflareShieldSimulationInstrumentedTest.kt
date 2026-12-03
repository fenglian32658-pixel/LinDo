package do_.linux.lindo

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebView
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import androidx.compose.ui.test.click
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
import androidx.compose.ui.test.performTouchInput
import androidx.core.view.descendants
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import do_.linux.lindo.core.diagnostics.LinDoDiagnosticLogger
import do_.linux.lindo.core.network.ApiFailureKind
import do_.linux.lindo.core.network.ApiReadException
import do_.linux.lindo.core.network.CfClearanceAuthority
import do_.linux.lindo.core.network.CookieSentinel
import do_.linux.lindo.core.network.LinuxDoRepository
import do_.linux.lindo.core.network.NetworkPolicyEngine
import do_.linux.lindo.core.network.NetworkRecoveryPolicy
import do_.linux.lindo.core.network.QrLoginManager
import do_.linux.lindo.core.network.SavedAccounts
import do_.linux.lindo.core.network.PostSubmission
import do_.linux.lindo.core.network.UserApiKeyAuthManager
import do_.linux.lindo.ech.EchGatewayManager
import do_.linux.lindo.ui.PlatformSessionRecovery
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
        val prefs = KeystorePreferences(context)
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

    @Test
    fun connectOpensNativelyAndReturnsRenderedValuesAfterWebSync() {
        val passiveReads = java.util.concurrent.atomic.AtomicInteger()
        val visibleReads = java.util.concurrent.atomic.AtomicInteger()
        fun dashboard(value: Int) = """
            <a href="/oauth/account">账户</a><div class="tl3-ring">
            <div class="tl3-ring-circle"><span class="tl3-ring-current">$value</span>
            <span class="tl3-ring-target">/ 50</span></div><span class="tl3-ring-label">访问天数</span></div>
        """.trimIndent()
        val shell = """<div class="tl3-ring"><div class="tl3-ring-circle"></div></div>"""
        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            when {
                req.url.host == "connect.linux.do" && req.isForMainFrame -> when (role) {
                    MainActivity.WebViewHostRole.CONNECT_PROBE -> if (passiveReads.incrementAndGet() == 1) {
                        htmlResp(200, "OK", dashboard(37) +
                            """<script>document.querySelector('.tl3-ring-current').textContent='999'</script>""")
                    } else htmlResp(403, "Forbidden", "<p>请登录</p>")
                    MainActivity.WebViewHostRole.INTERACTIVE_MODAL -> {
                        visibleReads.incrementAndGet()
                        htmlResp(200, "OK", shell)
                    }
                    else -> empty204()
                }
                req.isForMainFrame -> bridgeBootstrap200Resp()
                else -> jsonResp(200, "OK", "{}")
            }
        }
        seedLoggedInPrefsAndCookies()
        launchAndWaitReady()
        do_.linux.lindo.core.connect.ConnectReportCache.clearAll(persistEmpty = true)
        fun waitForText(text: String) = composeRule.waitUntil(15_000) {
            composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("发现").performTouchInput { click() }
        composeRule.onAllNodes(hasScrollToNodeAction()).onLast().performScrollToNode(hasText("Connect 中心"))
        composeRule.onNodeWithText("Connect 中心").performClick()
        waitForText("37")
        assertEquals(0, visibleReads.get())

        composeRule.onNodeWithTag("connect_open_web_btn").performClick()
        waitForText("关闭")
        composeRule.onNodeWithText("关闭").performClick()
        waitForText("显示上次同步的 Connect 报告")
        waitForText("37")
        for ((index, value) in listOf(41, 44).withIndex()) {
            composeRule.onNodeWithTag("connect_open_web_btn").performClick()
            composeRule.waitUntil(10_000) { visibleReads.get() == index + 2 }
            val rendered = CountDownLatch(1)
            val document = org.json.JSONObject.quote(dashboard(value))
            composeRule.waitUntil(10_000) {
                var found = false
                scenario!!.onActivity { activity ->
                    val view = (activity.window.decorView as android.view.ViewGroup).descendants
                        .filterIsInstance<WebView>().firstOrNull { it.url?.startsWith("https://connect.linux.do/") == true }
                    if (view != null) {
                        view.evaluateJavascript("document.body ? (document.body.innerHTML = $document, true) : false") { ok ->
                            if (ok == "true") {
                                if (index == 0) activity.onBackPressedDispatcher.onBackPressed()
                                rendered.countDown()
                            }
                        }
                        found = true
                    }
                }
                found && rendered.await(200, TimeUnit.MILLISECONDS)
            }
            waitForText(value.toString())
            assertEquals(value, do_.linux.lindo.core.connect.ConnectReportCache.get("jedilus")?.daysVisited)
        }
        scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        composeRule.onNodeWithText("Connect 中心").performClick()
        waitForText("显示上次同步的 Connect 报告")
        waitForText("44")
        assertEquals(3, visibleReads.get())

        scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        do_.linux.lindo.core.connect.ConnectReportCache.clearAll(persistEmpty = true)
        composeRule.onNodeWithText("Connect 中心").performClick()
        waitForText("尚未取得 Connect 报告。若需登录或授权，请点右上角「网页同步」。")
        assertEquals(3, passiveReads.get())
        assertEquals(3, visibleReads.get())
    }

    @Test
    fun replyTraceReportsTheProfileOfTheDispatchedViewAfterReplacement() {
        org.junit.Assume.assumeTrue(MainActivity.isMultiProfileSupported())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val name = "lindo_test_reply_trace"
        val url = "https://linux.do/posts.json"
        val trace = ReplySessionTrace()
        instrumentation.runOnMainSync {
            val modal = android.webkit.WebView(instrumentation.targetContext)
            val replacement = android.webkit.WebView(instrumentation.targetContext)
            try {
                androidx.webkit.WebViewCompat.setProfile(replacement, name)
                val first = androidx.webkit.WebViewCompat.getProfile(modal).cookieManager
                val second = androidx.webkit.WebViewCompat.getProfile(replacement).cookieManager
                first.setCookie(url, "_forum_session=fixture_one; Path=/posts.json; Secure; HttpOnly")
                second.setCookie(url, "_forum_session=fixture_two; Path=/posts.json; Secure; HttpOnly")
                first.flush()
                second.flush()
                trace.windowCompleted(71L, modal)
                val beforeQueue = trace.prepareReply(modal)!!
                trace.beforeDispatch(replacement, beforeQueue, trace.readCookies(beforeQueue), "fixture", 2L)
                val event = LinDoDiagnosticLogger.snapshotEntries().first {
                    it.tag == "ReplySession" && "Before reply (window=71, request=fixture," in it.summary
                }.summary
                assertTrue(event, "profile=$name," in event && "_forum_sessionState=changed" in event)
                assertFalse(event.contains("fixture_one") || event.contains("fixture_two"))
            } finally {
                // Chromium keeps a used profile alive until process exit. Reuse its fixture name and clear the test cookie.
                for (view in listOf(modal, replacement)) {
                    val manager = androidx.webkit.WebViewCompat.getProfile(view).cookieManager
                    manager.setCookie(url, "_forum_session=; Path=/posts.json; Max-Age=0; Secure; HttpOnly")
                    manager.flush()
                }
                modal.destroy()
                replacement.destroy()
            }
        }
    }

    @Test
    fun replyAfterRuntimeCookieExpiryUsesSiteResultAndHonorsItsWait() {
        seedLoggedInPrefsAndCookies()
        val posts = java.util.concurrent.atomic.AtomicInteger()
        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { _, req ->
            when {
                req.url.host != "linux.do" -> empty204()
                req.url.path == "/posts.json" && req.method == "POST" -> when (posts.incrementAndGet()) {
                    1 -> jsonResp(200, "OK", """{"id":701,"post_number":3,"cooked":"<p>accepted</p>"}""")
                    2 -> jsonResp(200, "OK", """{"id":702,"post_number":4,"cooked":"<p>accepted</p>"}""")
                    else -> htmlResp(429, "Too Many Requests", "<html>wait</html>",
                        mapOf("cf-mitigated" to "challenge", "Retry-After" to "60"))
                }
                req.url.path == "/session/csrf.json" -> jsonResp(200, "OK", """{"csrf":"local-test-csrf"}""")
                req.url.path == "/session/current.json" -> jsonResp(200, "OK", """{"current_user":{"id":42,"username":"jedilus"}}""")
                req.isForMainFrame -> bridgeBootstrap200Resp()
                else -> jsonResp(200, "OK", """{}""")
            }
        }
        launchAndWaitReady()
        val coord = NetworkPolicyEngine.verifyCoordinator
        val round = coord.recordManualVerifyCompleted()
        coord.recordIneffectiveClearance(round)
        val cm = MainActivity.currentWebViewCookieManager()
        fun setTestCookie(spec: String) {
            val done = CountDownLatch(1)
            mainHandler.post { cm.setCookie("https://linux.do", spec) { done.countDown() } }
            assertTrue(done.await(5, TimeUnit.SECONDS))
        }
        setTestCookie("_rt=fixture_runtime; Path=/; Secure; HttpOnly")
        // Host-only and domain-scoped login cookies coexist until the normal preparation step.
        setTestCookie("_t=sim_session_t_token; Path=/; Secure; HttpOnly")
        assertTrue(cm.getCookie("https://linux.do").split(';').count { it.trim().startsWith("_t=") } >= 2)
        executeViaBridgeSync("https://linux.do/site.json")
        assertTrue(cm.getCookie("https://linux.do").contains("_rt=fixture_runtime"))
        fun replyId(text: String): Int {
            val result = kotlinx.coroutines.runBlocking { LinuxDoRepository.createPost(1003, text) }
            return (result as PostSubmission.Published).value.id
        }
        assertEquals(701, replyId("第一条回复"))
        setTestCookie("_rt=fixture_runtime; Max-Age=1; Path=/; Secure; HttpOnly")
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            !cm.getCookie("https://linux.do").contains("_rt=fixture_runtime")
        }
        assertEquals(702, replyId("第二条回复"))
        assertEquals(2, posts.get())
        val logs = LinDoDiagnosticLogger.snapshotEntries()
        val observations = logs.filter { it.tag == "RuntimeCookie" }.map { it.summary }
        assertTrue(observations.joinToString("\n"), observations.any { "present=false" in it && "previousPresent=true" in it })
        assertTrue(logs.any { it.tag == "PostSubmit" && "targetDispatched=true, source=target, status=200" in it.summary })
        val error = runCatching { replyId("已被站点限流的回复") }.exceptionOrNull() as ApiReadException
        assertEquals(ApiFailureKind.RateLimited, error.kind)
        assertEquals("站点安全检查返回 HTTP 429，请稍后再试", error.message)
        assertEquals(3, posts.get())
        assertTrue(LinDoDiagnosticLogger.snapshotEntries().any { it.tag == "PostSubmit" &&
            "targetDispatched=true, source=target, status=429, retryAfter=60" in it.summary })
        assertTrue(LinuxDoRepository.serverRateLimitUntilMs.value - System.currentTimeMillis() in 55_000L..60_000L)
    }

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


    @Test
    fun browserOtpWaitsForUserInOneVisibleWindow() = confirmVisibleOtp(qr = false)

    @Test
    fun qrLoginRevokesOnlyItsKeyAfterVisibleConfirmation() = confirmVisibleOtp(qr = true)

    private fun confirmVisibleOtp(qr: Boolean) {
        val revocations = CopyOnWriteArrayList<String?>()
        val documentLoads = java.util.concurrent.atomic.AtomicInteger()
        val backgroundOtp = java.util.concurrent.atomic.AtomicInteger()
        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            when {
                req.url.host != "linux.do" -> empty204()
                req.url.path == "/session/otp/fixture" -> {
                    if (role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL && req.isForMainFrame) documentLoads.incrementAndGet()
                    else backgroundOtp.incrementAndGet()
                    htmlResp(200, "OK", """<button id="accept" onclick="location.href='/confirmed'">确认</button>""")
                }
                role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL && req.url.path == "/confirmed" ->
                    htmlResp(200, "OK", """<script>document.cookie="_t=fixture_login; Path=/; Secure"</script><script id="data-preloaded" type="application/json">{"currentUser":{"id":81,"username":"window_user"}}</script>""")
                req.url.path == "/user-api-key/revoke.json" && req.method == "POST" -> {
                    revocations.add(req.requestHeaders.entries.find { it.key.equals("User-Api-Key", true) }?.value)
                    jsonResp(200, "OK", "{}")
                }
                req.url.path == "/session/csrf.json" -> jsonResp(200, "OK", """{"csrf":"fixture"}""")
                req.isForMainFrame -> bridgeBootstrap200Resp()
                else -> jsonResp(200, "OK", "{}")
            }
        }
        launchAndWaitReady()
        scenario!!.onActivity { UserApiKeyAuthManager.logout() }
        scenario!!.onActivity {
            if (qr) QrLoginManager.acceptScannedQrPayload(QrLoginManager.encodePayload("fixture-key", "fixture", "window_user")).getOrThrow()
            else UserApiKeyAuthManager.acceptExternalOtpLogin("fixture")
        }
        composeRule.waitUntil(15_000) { documentLoads.get() == 1 }
        if (qr) scenario!!.onActivity {
            QrLoginManager.acceptScannedQrPayload(QrLoginManager.encodePayload("fixture-key", "fixture", "window_user")).getOrThrow()
        }
        composeRule.waitUntil(15_000) {
            var found = false
            scenario!!.onActivity { activity ->
                val view = (activity.window.decorView as android.view.ViewGroup).descendants
                    .filterIsInstance<android.webkit.WebView>().firstOrNull { it.url?.endsWith("/session/otp/fixture") == true }
                if (view != null) {
                    view.evaluateJavascript("document.getElementById('accept')?.click()", null)
                    found = true
                }
            }
            found
        }
        composeRule.waitUntil(15_000) { UserApiKeyAuthManager.currentUser?.username == "window_user" }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag("auth_completion_loading").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("home_top_glass_bar").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("发现").performTouchInput { click() }
        composeRule.onNodeWithTag("discover_hot_topics_section").assertExists()
        if (qr) composeRule.waitUntil(10_000) { revocations.isNotEmpty() }
        assertEquals(if (qr) listOf("fixture-key") else emptyList<String>(), revocations.toList())
        assertEquals(1, documentLoads.get())
        assertEquals(0, backgroundOtp.get())
    }

    @Test
    fun addingFromBrowserKeepsCurrentAccountUntilAuthorizationAndRestoresItOnCancel() {
        seedLoggedInPrefsAndCookies()
        val opened = AtomicBoolean()
        val confirmation = AtomicBoolean()
        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            when {
                req.url.host != "linux.do" -> empty204()
                role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL && req.isForMainFrame -> {
                    if (req.url.path == "/session/otp/second") confirmation.set(true)
                    htmlResp(200, "OK", "<p>等待确认</p>")
                }
                req.isForMainFrame -> bridgeBootstrap200Resp()
                else -> jsonResp(200, "OK", "{}")
            }
        }
        launchAndWaitReady()
        scenario!!.onActivity { UserApiKeyAuthManager.openAuthTabLauncher = { opened.set(true) } }
        composeRule.onNodeWithText("我的").performTouchInput { click() }
        composeRule.onAllNodes(hasScrollToNodeAction()).onLast().performScrollToNode(hasText("账号管理"))
        composeRule.onNodeWithText("账号管理").performClick()
        composeRule.onNodeWithText("添加账号").performClick()
        composeRule.onNodeWithText("浏览器授权").performClick()
        composeRule.waitUntil(10_000) { opened.get() }
        assertEquals("jedilus", UserApiKeyAuthManager.currentUser?.username)
        assertFalse(SavedAccounts.adding)
        assertFalse(confirmation.get())
        scenario!!.onActivity { UserApiKeyAuthManager.acceptExternalOtpLogin("second") }
        composeRule.waitUntil(15_000) { confirmation.get() }
        assertTrue(SavedAccounts.adding)
        composeRule.onNodeWithText("关闭").performClick()
        composeRule.waitUntil(15_000) { !SavedAccounts.adding && UserApiKeyAuthManager.currentUser?.username == "jedilus" }
        scenario!!.onActivity {
            val cookies = MainActivity.currentWebViewCookieManager().getCookie("https://linux.do").orEmpty()
            assertTrue("_t=sim_session_t_token" in cookies)
        }
    }

    @Test
    fun cancellingBrowserConfirmationLeavesLoginUsableInTheForeground() {
        val confirmationLoaded = AtomicBoolean()
        val loginLoaded = AtomicBoolean()
        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            if (req.url.host == "linux.do" && req.isForMainFrame) {
                if (role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL) {
                    when (req.url.path) {
                        "/session/otp/cancel-fixture" -> confirmationLoaded.set(true)
                        "/login" -> loginLoaded.set(true)
                    }
                }
                htmlResp(200, "OK", "<p>等待用户登录</p>")
            } else empty204()
        }
        launchAndWaitReady()
        scenario!!.onActivity { UserApiKeyAuthManager.logout() }
        scenario!!.onActivity { UserApiKeyAuthManager.acceptExternalOtpLogin("cancel-fixture") }
        composeRule.waitUntil(15_000) { confirmationLoaded.get() }
        composeRule.onNodeWithText("关闭").performTouchInput { click() }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("关闭").fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("auth_completion_loading").fetchSemanticsNodes().isEmpty()
        }
        assertFalse(UserApiKeyAuthManager.isAuthorized())
        composeRule.onNodeWithText("使用 Linuxdo 登录").performTouchInput { click() }
        composeRule.waitUntil(5_000) { loginLoaded.get() }
    }

    @Test
    fun rejectedReplyWaitsForExplicitResendAfterVisibleSiteVerification() {
        seedLoggedInPrefsAndCookies()
        val posts = java.util.concurrent.atomic.AtomicInteger()
        val modalRequests = java.util.concurrent.atomic.AtomicInteger()
        val nonce = java.util.UUID.randomUUID().toString()
        val fixture = """<!doctype html><title>Just a moment</title><button id="finish" onclick="document.cookie='lindo_handoff=$nonce; Path=/; Secure';location.href='/confirmed'">完成</button>"""
        MainActivity.webViewTestInterceptor = MainActivity.WebViewTestInterceptor { role, req ->
            when {
                req.url.host != "linux.do" -> empty204()
                role == MainActivity.WebViewHostRole.INTERACTIVE_MODAL && req.isForMainFrame ->
                    if (req.url.path == "/confirmed") htmlResp(200, "OK", "<html><body data-discourse-setup></body></html>")
                    else { modalRequests.incrementAndGet(); htmlResp(200, "OK", fixture) }
                req.url.path == "/posts.json" && req.method == "POST" -> {
                    posts.incrementAndGet()
                    val proof = req.requestHeaders.entries.firstOrNull { it.key.equals("X-Fixture-Handoff", ignoreCase = true) }?.value
                    if (proof == nonce) jsonResp(200, "OK", """{"id":720,"post_number":3}""")
                    else htmlResp(403, "Forbidden", "Verification required", mapOf("cf-mitigated" to "challenge"))
                }
                req.url.path == "/session/csrf.json" -> jsonResp(200, "OK", """{"csrf":"fixture"}""")
                req.isForMainFrame -> bridgeBootstrap200Resp()
                else -> jsonResp(200, "OK", "{}")
            }
        }
        launchAndWaitReady()
        fun send(raw: String): Pair<Int, String>? {
            // The bridge creates its document locally, before the test's HTTP interceptor.
            // Observe the cookie inside the actual sender when fetch dispatches this POST.
            val installed = CountDownLatch(1)
            scenario!!.onActivity { activity ->
                val sender = (activity.window.decorView as android.view.ViewGroup).descendants
                    .filterIsInstance<WebView>().single { it.url == "https://linux.do/__lindo_bridge__" }
                sender.evaluateJavascript("""
                    (() => {
                        if (window.__lindoFixtureObserving) return true;
                        const send = window.fetch.bind(window);
                        window.fetch = (url, options) => {
                            if (new URL(url, location.href).pathname === '/posts.json') {
                                const receipt = document.cookie.split('; ').find(c => c.startsWith('lindo_handoff='));
                                const headers = new Headers(options.headers);
                                headers.set('X-Fixture-Handoff', receipt ? receipt.split('=')[1] : 'absent');
                                options = {...options, headers};
                            }
                            return send(url, options);
                        };
                        return window.__lindoFixtureObserving = true;
                    })()
                """.trimIndent()) { if (it == "true") installed.countDown() }
            }
            assertTrue("Sender instrumentation must be active", installed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            return executeViaBridgeSync("https://linux.do/posts.json", "POST", mapOf("topic_id" to "18", "raw" to raw))
        }
        assertEquals(403, send("保留这份草稿")?.first)
        assertEquals(1, posts.get())
        assertEquals(0, modalRequests.get())
        mainHandler.post { PlatformSessionRecovery.onExpandVerifyPill?.invoke() }
        composeRule.waitUntil(15_000) { modalRequests.get() == 1 }
        android.os.SystemClock.sleep(700)
        composeRule.waitUntil(15_000) {
            var clicked = false
            scenario!!.onActivity { activity ->
                val view = (activity.window.decorView as android.view.ViewGroup).descendants
                    .filterIsInstance<android.webkit.WebView>().firstOrNull { it.url == "https://linux.do/t/18" }
                if (view != null) {
                    view.evaluateJavascript("document.getElementById('finish')?.click()", null)
                    clicked = true
                }
            }
            clicked
        }
        composeRule.waitUntil(15_000) { LinDoDiagnosticLogger.snapshotEntries().any { it.tag == "ReplySession" && "Window completed" in it.summary } }
        assertEquals(1, posts.get())
        assertEquals(200, send("保留这份草稿")?.first)
        assertEquals(2, posts.get())
        assertEquals(200, send("验证之后的下一条回复")?.first)
        assertEquals(3, posts.get())
        assertEquals(1, modalRequests.get())
        val trace = LinDoDiagnosticLogger.snapshotEntries().filter { it.tag == "ReplySession" }
        val window = trace.first { "Window completed" in it.summary }.summary
        val profile = Regex("profile=([^,)]+)").find(window)!!.value
        val id = Regex("window=([0-9]+)").find(window)!!.value
        val sends = trace.filter { "Before reply ($id," in it.summary }
        assertEquals(2, sends.size)
        assertTrue(sends.all { entry -> profile in entry.summary && "_tState=same" in entry.summary })
    }
}
