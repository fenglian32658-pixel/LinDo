package do_.linux.lindo

import android.view.ViewGroup
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollToNodeAction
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
import do_.linux.lindo.core.network.PostSubmission
import do_.linux.lindo.core.network.SavedAccounts
import do_.linux.lindo.core.network.UserApiKeyAuthManager
import do_.linux.lindo.ech.EchGatewayManager
import do_.linux.lindo.gecko.GeckoBridgeEngine
import do_.linux.lindo.gecko.GeckoCookieEntry
import do_.linux.lindo.gecko.GeckoCookieSnapshot
import do_.linux.lindo.gecko.GeckoCookieStore
import do_.linux.lindo.gecko.GeckoRequestRole
import do_.linux.lindo.gecko.GeckoRuntimeHost
import do_.linux.lindo.gecko.GeckoTestInterceptor
import do_.linux.lindo.gecko.GeckoTestResponse
import do_.linux.lindo.ui.PlatformSessionRecovery
import do_.linux.lindo.ui.VerificationDialogResult
import do_.linux.lindo.ui.VerificationModalTestTags
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mozilla.geckoview.GeckoView
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class CloudflareShieldSimulationInstrumentedTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var scenario: ActivityScenario<MainActivity>? = null

    internal data class InterceptedHit(
        val role: GeckoRequestRole,
        val method: String,
        val path: String,
        val url: String,
        val isMainFrame: Boolean
    )

    private val hits = CopyOnWriteArrayList<InterceptedHit>()

    @Before
    fun setUp() {
        hits.clear()
        EchGatewayManager.testForceSystemDefault = true
        GeckoBridgeEngine.testInterceptor = null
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
        GeckoBridgeEngine.testInterceptor = null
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
        val nativeUa = GeckoRuntimeHost.defaultUserAgent()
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

    private fun seedGeckoStoreCookies(initialCf: String? = null) = runBlocking {
        GeckoRuntimeHost.awaitExtension(10_000L)
        GeckoCookieStore.clearSessionCookies("test_setup")
        GeckoCookieStore.purgeStaleClearanceOnly()
        GeckoCookieStore.setSessionCookie(name = "_t", value = "sim_session_t_token", maxAgeSeconds = 5_184_000L)
        GeckoCookieStore.setSessionCookie(name = "_forum_session", value = "sim_forum_sess")
        if (!initialCf.isNullOrBlank()) {
            val arr = JSONArray().put(
                JSONObject().apply {
                    put("domain", ".linux.do")
                    put("name", "cf_clearance")
                    put("value", initialCf)
                    put("hostOnly", false)
                    put("httpOnly", true)
                }
            )
            GeckoCookieStore.importDebugCookieEntries(arr)
        }
    }

    private fun jsonResp(
        status: Int,
        body: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): GeckoTestResponse = GeckoTestResponse(
        status = status,
        mimeType = "application/json",
        body = body.toByteArray(Charsets.UTF_8),
        headers = LinkedHashMap<String, String>().apply {
            put("Cache-Control", "no-store")
            putAll(extraHeaders)
        }
    )

    private fun htmlResp(
        status: Int,
        html: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): GeckoTestResponse = GeckoTestResponse(
        status = status,
        mimeType = "text/html",
        body = html.toByteArray(Charsets.UTF_8),
        headers = LinkedHashMap<String, String>().apply {
            put("Cache-Control", "no-store")
            putAll(extraHeaders)
        }
    )

    private fun empty204(): GeckoTestResponse = GeckoTestResponse(
        status = 204,
        mimeType = "text/plain",
        body = ByteArray(0),
        headers = mapOf("Cache-Control" to "no-store")
    )

    private fun challengeResp(status: Int): GeckoTestResponse = htmlResp(
        status = status,
        html = """<!doctype html><html><head><title>Just a moment...</title></head><body><div id="challenge-stage" class="cf-turnstile"></div></body></html>""",
        extraHeaders = mapOf("cf-mitigated" to "challenge")
    )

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
                MainActivity.isBridgeReadyForTest()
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

    private fun parsePath(url: String): String =
        runCatching { URI(url).rawPath.orEmpty() }.getOrDefault("")

    private fun parseHost(url: String): String =
        runCatching { URI(url).host.orEmpty() }.getOrDefault("")

    @Test
    fun connectOpensGeckoModalAndClosesBackToEachEntry() {
        GeckoBridgeEngine.testInterceptor = GeckoTestInterceptor { _, _, _, _, _ ->
            jsonResp(200, "{}")
        }
        seedLoggedInPrefsAndCookies()
        launchAndWaitReady()
        val entries = listOf("发现" to "Connect 中心", "我的" to "Connect 保级与成长")
        for ((index, entry) in entries.withIndex()) {
            val (tab, label) = entry
            composeRule.onAllNodesWithText(tab).onLast().performTouchInput { click() }
            composeRule.onAllNodes(hasScrollToNodeAction()).onLast().performScrollToNode(hasText(label))
            composeRule.onNodeWithText(label).performClick()
            composeRule.waitUntil(15_000) {
                var shown = false
                scenario!!.onActivity { activity ->
                    shown = (activity.window.decorView as ViewGroup).descendants
                        .filterIsInstance<GeckoView>().any { it.isShown } &&
                        MainActivity.activeModalUrl.startsWith("https://connect.linux.do")
                }
                shown
            }
            if (index == 0) composeRule.onNodeWithTag(VerificationModalTestTags.CLOSE_BUTTON).performClick()
            else scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag(VerificationModalTestTags.CLOSE_BUTTON).fetchSemanticsNodes().isEmpty() &&
                    composeRule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test
    fun replyTraceReportsCookieChangeAcrossGeckoSessionReplacement() {
        val trace = ReplySessionTrace()
        fun snapshotOf(forumSession: String): GeckoCookieSnapshot {
            val entry = GeckoCookieEntry(
                name = "_forum_session",
                value = forumSession,
                domain = "linux.do",
                hostOnly = true,
                path = "/",
                secure = true,
                httpOnly = true,
                sameSite = "lax",
                expirationDate = null,
                storeId = "firefox-default",
                firstPartyDomain = "",
                partitionTopLevelSite = null
            )
            return GeckoCookieSnapshot(
                rawHeader = "_forum_session=$forumSession",
                entries = listOf(entry),
                infoSpecs = listOf(entry.toCookieInfoSpec())
            )
        }
        val firstSnap = snapshotOf("fixture_one")
        val secondSnap = snapshotOf("fixture_two")
        trace.windowCompleted(71L, sessionId = 1001, snapshot = firstSnap)
        val beforeQueue = trace.prepareReply(sessionId = 1001, bridgeGeneration = 1L)!!
        trace.beforeDispatch(
            sessionId = 1002,
            sampled = beforeQueue,
            cookies = trace.readCookies(firstSnap),
            fallbackSnapshot = secondSnap,
            request = "fixture",
            generation = 2L
        )
        val event = LinDoDiagnosticLogger.snapshotEntries().first {
            it.tag == "ReplySession" && "Before reply (window=71, request=fixture," in it.summary
        }.summary
        assertTrue(event, "profile=gecko_default," in event && "_forum_sessionState=changed" in event)
        assertFalse(event.contains("fixture_one") || event.contains("fixture_two"))
    }

    @Test
    fun replyAfterRuntimeCookieExpiryUsesSiteResultAndHonorsItsWait() {
        seedLoggedInPrefsAndCookies()
        val posts = AtomicInteger()
        GeckoBridgeEngine.testInterceptor = GeckoTestInterceptor { _, method, url, _, _ ->
            val host = parseHost(url)
            val path = parsePath(url)
            when {
                host != "linux.do" -> empty204()
                path == "/posts.json" && method == "POST" -> when (posts.incrementAndGet()) {
                    1 -> jsonResp(200, """{"id":701,"post_number":3,"cooked":"<p>accepted</p>"}""")
                    2 -> jsonResp(200, """{"id":702,"post_number":4,"cooked":"<p>accepted</p>"}""")
                    else -> htmlResp(
                        429,
                        "<html>wait</html>",
                        mapOf("cf-mitigated" to "challenge", "Retry-After" to "60")
                    )
                }
                path == "/session/csrf.json" -> jsonResp(200, """{"csrf":"local-test-csrf"}""")
                path == "/session/current.json" -> jsonResp(200, """{"current_user":{"id":42,"username":"jedilus"}}""")
                else -> jsonResp(200, """{}""")
            }
        }
        launchAndWaitReady()
        seedGeckoStoreCookies()
        val coord = NetworkPolicyEngine.verifyCoordinator
        val round = coord.recordManualVerifyCompleted()
        coord.recordIneffectiveClearance(round)

        runBlocking {
            assertTrue(GeckoCookieStore.setSessionCookie(name = "_rt", value = "fixture_runtime"))
        }
        executeViaBridgeSync("https://linux.do/site.json")
        runBlocking {
            assertTrue(GeckoCookieStore.readSnapshot().hasValidCookie("_rt"))
        }
        fun replyId(text: String): Int {
            val result = runBlocking { LinuxDoRepository.createPost(1003, text) }
            return (result as PostSubmission.Published).value.id
        }
        assertEquals(701, replyId("第一条回复"))
        runBlocking {
            GeckoCookieStore.clearSessionCookies("test_expire_rt", listOf("_rt"))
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
        assertTrue(
            LinDoDiagnosticLogger.snapshotEntries().any {
                it.tag == "PostSubmit" &&
                    "targetDispatched=true, source=target, status=429, retryAfter=60" in it.summary
            }
        )
        assertTrue(LinuxDoRepository.serverRateLimitUntilMs.value - System.currentTimeMillis() in 55_000L..60_000L)
    }

    @Test
    fun s5_backgroundTimings403Storm_neverTriggersVerifyOrModal() {
        seedLoggedInPrefsAndCookies(initialCf = "sim_cf_s5_healthy")
        GeckoBridgeEngine.testInterceptor = GeckoTestInterceptor { role, method, url, _, isMainFrame ->
            val host = parseHost(url)
            val path = parsePath(url)
            hits.add(InterceptedHit(role, method.uppercase(), path, url, isMainFrame))
            if (!host.equals("linux.do", ignoreCase = true)) return@GeckoTestInterceptor empty204()
            when {
                path == "/session/csrf.json" -> jsonResp(200, """{"csrf":"sim_csrf_s5"}""")
                path == "/site.json" -> jsonResp(200, """{"categories":[]}""")
                path == "/session/current.json" -> jsonResp(200, """{"current_user":{"id":42,"username":"jedilus","name":"jedilus","trust_level":3}}""")
                path == "/notifications.json" -> jsonResp(200, """{"notifications":[]}""")
                path == "/latest.json" -> jsonResp(200, """{"topic_list":{"topics":[]}}""")
                path.startsWith("/message-bus/") -> jsonResp(404, "Not Found.")
                path.contains("/topics/timings") -> challengeResp(403)
                else -> jsonResp(200, "{}")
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
    fun addingFromBrowserKeepsCurrentAccountUntilAuthorizationAndRestoresItOnCancel() {
        seedLoggedInPrefsAndCookies()
        val opened = AtomicBoolean()
        GeckoBridgeEngine.testInterceptor = GeckoTestInterceptor { _, _, url, _, _ ->
            if (parseHost(url) != "linux.do") empty204() else jsonResp(200, "{}")
        }
        launchAndWaitReady()
        seedGeckoStoreCookies()
        scenario!!.onActivity { UserApiKeyAuthManager.openAuthTabLauncher = { opened.set(true) } }
        composeRule.onNodeWithText("我的").performTouchInput { click() }
        composeRule.onAllNodes(hasScrollToNodeAction()).onLast().performScrollToNode(hasText("账号管理"))
        composeRule.onNodeWithText("账号管理").performClick()
        composeRule.onNodeWithText("添加账号").performClick()
        composeRule.onNodeWithText("浏览器授权").performClick()
        composeRule.waitUntil(10_000) { opened.get() }
        assertEquals("jedilus", UserApiKeyAuthManager.currentUser?.username)
        assertFalse(SavedAccounts.adding)
        scenario!!.onActivity { UserApiKeyAuthManager.acceptExternalOtpLogin("second") }
        composeRule.waitUntil(15_000) {
            composeRule.onAllNodesWithTag(VerificationModalTestTags.CLOSE_BUTTON).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(SavedAccounts.adding)
        composeRule.onNodeWithTag(VerificationModalTestTags.CLOSE_BUTTON).performClick()
        composeRule.waitUntil(15_000) { !SavedAccounts.adding && UserApiKeyAuthManager.currentUser?.username == "jedilus" }
        val cookies = runBlocking { GeckoCookieStore.readSnapshot("https://linux.do/").rawHeader }
        assertTrue("_t=sim_session_t_token" in cookies)
    }

    @Test
    fun cancellingBrowserConfirmationLeavesLoginUsableInTheForeground() {
        GeckoBridgeEngine.testInterceptor = GeckoTestInterceptor { _, _, url, _, _ ->
            if (parseHost(url) == "linux.do") jsonResp(200, "{}") else empty204()
        }
        launchAndWaitReady()
        scenario!!.onActivity { UserApiKeyAuthManager.logout() }
        scenario!!.onActivity { UserApiKeyAuthManager.acceptExternalOtpLogin("cancel-fixture") }
        composeRule.waitUntil(15_000) {
            composeRule.onAllNodesWithTag(VerificationModalTestTags.CLOSE_BUTTON).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(VerificationModalTestTags.CLOSE_BUTTON).performTouchInput { click() }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(VerificationModalTestTags.CLOSE_BUTTON).fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithTag("auth_completion_loading").fetchSemanticsNodes().isEmpty()
        }
        assertFalse(UserApiKeyAuthManager.isAuthorized())
        composeRule.onNodeWithText("使用 Linuxdo 登录").performTouchInput { click() }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(VerificationModalTestTags.CLOSE_BUTTON).fetchSemanticsNodes().isNotEmpty() &&
                MainActivity.activeModalUrl.contains("/login")
        }
    }

    @Test
    fun directVerificationMountsGeckoViewAndPausesAppRequests() {
        seedLoggedInPrefsAndCookies()
        val apiReads = AtomicInteger()
        val result = AtomicReference<VerificationDialogResult?>()
        GeckoBridgeEngine.testInterceptor = GeckoTestInterceptor { _, _, url, _, _ ->
            when {
                parseHost(url) != "linux.do" -> empty204()
                parsePath(url) == "/fixture-read" -> {
                    apiReads.incrementAndGet()
                    jsonResp(200, "{}")
                }
                else -> jsonResp(200, "{}")
            }
        }
        launchAndWaitReady()
        scenario!!.onActivity { PlatformSessionRecovery.openEmbeddedVerifyModal!!.invoke(result::set) }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(VerificationModalTestTags.CARD).fetchSemanticsNodes().isNotEmpty() &&
                NetworkRecoveryPolicy.androidVerifying
        }
        composeRule.onNodeWithTag(VerificationModalTestTags.TOP_BAR).assertExists()
        composeRule.onNodeWithTag(VerificationModalTestTags.REFRESH_BUTTON).assertExists()
        composeRule.onNodeWithTag(VerificationModalTestTags.CLOSE_BUTTON).assertExists()
        scenario!!.onActivity { activity ->
            val root = activity.window.decorView as ViewGroup
            val view = root.descendants.filterIsInstance<GeckoView>().single { it.isShown }
            val origin = IntArray(2)
            view.getLocationOnScreen(origin)
            assertTrue("Verification card must have non-zero GeckoView height", view.height > 0)
            assertTrue("Page bottom must be visible", origin[1] + view.height <= root.height)
        }
        for (headers in listOf(emptyMap(), mapOf("Discourse-Background" to "true"))) {
            assertEquals(0, executeViaBridgeSync("https://linux.do/fixture-read", headers = headers)?.first)
        }
        assertEquals(0, apiReads.get())
        composeRule.onNodeWithTag(VerificationModalTestTags.CLOSE_BUTTON).performClick()
        composeRule.waitUntil(10_000) { result.get() == VerificationDialogResult.Dismissed && !NetworkRecoveryPolicy.androidVerifying }
        assertEquals(200, executeViaBridgeSync("https://linux.do/fixture-read")?.first)
        assertEquals(1, apiReads.get())
    }

    @Test
    fun foregroundTopicOpensOnlyForAConfirmedChallengeAndRespectsDismissal() {
        seedLoggedInPrefsAndCookies()
        val url = "https://linux.do/t/712345.json"
        val challenged = AtomicBoolean()
        GeckoBridgeEngine.testInterceptor = GeckoTestInterceptor { _, _, reqUrl, _, _ ->
            when {
                parseHost(reqUrl) != "linux.do" -> empty204()
                parsePath(reqUrl) == "/t/712345.json" && challenged.get() ->
                    htmlResp(403, "Verification required", mapOf("cf-mitigated" to "challenge"))
                parsePath(reqUrl) == "/t/712345.json" -> jsonResp(403, """{"errors":["Access denied"]}""")
                parsePath(reqUrl) == "/t/712346.json" ->
                    htmlResp(429, "Rate limited", mapOf("cf-mitigated" to "challenge"))
                else -> jsonResp(200, "{}")
            }
        }
        launchAndWaitReady()
        val modalBefore = MainActivity.currentModalSessionNonceForTest()
        assertEquals(403, executeViaBridgeSync(url)?.first)
        assertEquals(429, executeViaBridgeSync("https://linux.do/t/712346.json")?.first)
        assertEquals(modalBefore, MainActivity.currentModalSessionNonceForTest())
        challenged.set(true)
        assertEquals(403, executeViaBridgeSync(url)?.first)
        composeRule.waitUntil(10_000) {
            MainActivity.currentModalSessionNonceForTest() > modalBefore && NetworkRecoveryPolicy.androidVerifying
        }
        composeRule.onNodeWithTag(VerificationModalTestTags.CLOSE_BUTTON).performClick()
        composeRule.waitUntil(10_000) { !NetworkRecoveryPolicy.androidVerifying && !NetworkPolicyEngine.verifyCoordinator.isActive() }
        assertTrue(NetworkPolicyEngine.isProactiveVerifySnoozed())
        val modalAfterClose = MainActivity.currentModalSessionNonceForTest()
        assertEquals(403, executeViaBridgeSync(url)?.first)
        assertEquals(modalAfterClose, MainActivity.currentModalSessionNonceForTest())
        assertTrue(NetworkPolicyEngine.verifyAttentionNeeded)
    }

    @Test
    fun verificationHygienePurgesDuplicateChallengedClearanceInGeckoCookieStore() {
        seedLoggedInPrefsAndCookies()
        GeckoBridgeEngine.testInterceptor = GeckoTestInterceptor { _, _, _, _, _ -> jsonResp(200, "{}") }
        launchAndWaitReady()
        runBlocking {
            seedGeckoStoreCookies(initialCf = "stale_dup_cf_1")
            val dupArr = JSONArray().put(
                JSONObject().apply {
                    put("domain", "linux.do")
                    put("name", "cf_clearance")
                    put("value", "stale_dup_cf_2")
                    put("hostOnly", true)
                    put("httpOnly", true)
                }
            )
            GeckoCookieStore.importDebugCookieEntries(dupArr)
            CfClearanceAuthority.noteChallenged("stale_dup_cf_1")

            val report = GeckoCookieStore.sanitizeStaleClearanceBeforeVerify(forcePurge = false)
            assertTrue(report.shouldPurgeStale)
            val after = GeckoCookieStore.readSnapshot("https://linux.do/")
            assertTrue("_t=sim_session_t_token" in after.rawHeader)
            assertFalse("stale_dup_cf_1" in after.rawHeader)
            assertFalse("stale_dup_cf_2" in after.rawHeader)
        }
    }
}
