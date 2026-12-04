package do_.linux.lindo

import do_.linux.lindo.core.copy.LinDoNetworkCopy
import do_.linux.lindo.core.copy.isChallenge429Error
import do_.linux.lindo.core.copy.isSiteVerificationError
import do_.linux.lindo.core.copy.isVerificationRecoverableError
import do_.linux.lindo.core.copy.shouldOfferChallenge429ManualVerifyAction
import do_.linux.lindo.core.network.ApiFailureKind
import do_.linux.lindo.core.network.ApiReadException
import do_.linux.lindo.core.network.CF_MITIGATED_CHALLENGE_PREFIX
import do_.linux.lindo.core.network.CfClearanceAuthority
import do_.linux.lindo.core.network.CookieSentinel
import do_.linux.lindo.core.network.DesktopNetworkPolicy
import do_.linux.lindo.core.network.ForegroundChallenge429Action
import do_.linux.lindo.core.network.LinuxDoRepository
import do_.linux.lindo.core.network.NetworkPolicyEngine
import do_.linux.lindo.core.network.NetworkRecoveryPolicy
import do_.linux.lindo.core.network.UserApiKeyAuthManager
import do_.linux.lindo.core.network.checkedApiBody
import do_.linux.lindo.core.network.readApiObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Challenge429RecoveryRegressionTest {

    private val cfChallengeHtml =
        "${CF_MITIGATED_CHALLENGE_PREFIX}<!DOCTYPE html><html><head><title>Just a moment...</title></head><body><script>window._cf_chl_opt={};</script></body></html>"

    private val discourseJson429WithWait =
        """{"errors":["您执行此操作的次数过多，请等待 30 秒后再试。"],"error_type":"rate_limit","extras":{"wait_seconds":30}}"""

    private val discourseJson429NoWait =
        """{"errors":["您执行此操作的次数过多，请稍后再试。"],"error_type":"rate_limit"}"""

    @BeforeTest
    fun setUp() {
        DesktopNetworkPolicy.enabled = false
        NetworkRecoveryPolicy.androidEnabled = true
        NetworkRecoveryPolicy.androidVerifying = false
        UserApiKeyAuthManager.requireBrowserTransportOnly = true
        UserApiKeyAuthManager.platformHandlesChallengeAndRateLimit = true
        UserApiKeyAuthManager.webViewHttpExecutor = null
        NetworkRecoveryPolicy.reads.clear()
        NetworkPolicyEngine.resetForTesting()
        CfClearanceAuthority.reset()
        CookieSentinel.clearAll()
        LinuxDoRepository.clearTransientRateLimit()
        LinuxDoRepository.clearChallengeCooldown()
    }

    @AfterTest
    fun tearDown() {
        NetworkRecoveryPolicy.androidVerifying = false
        NetworkRecoveryPolicy.androidEnabled = false
        UserApiKeyAuthManager.requireBrowserTransportOnly = false
        UserApiKeyAuthManager.platformHandlesChallengeAndRateLimit = false
        UserApiKeyAuthManager.webViewHttpExecutor = null
        NetworkRecoveryPolicy.reads.clear()
        NetworkPolicyEngine.resetForTesting()
        CfClearanceAuthority.reset()
        CookieSentinel.clearAll()
        LinuxDoRepository.clearTransientRateLimit()
        LinuxDoRepository.clearChallengeCooldown()
    }

    @Test
    fun firstTransientHtmlChallenge429StaysSilentAndProtectsHealthyIncumbent() {
        CfClearanceAuthority.confirmHealthy("cf_healthy_incumbent", nowMs = 10_000L)
        assertTrue(CfClearanceAuthority.hasHealthyIncumbent())
        assertFalse(NetworkPolicyEngine.verifyAttentionNeeded)

        val first = NetworkPolicyEngine.handleForegroundChallenge429(
            status = 429,
            rawBody = cfChallengeHtml,
            retryAfterHeader = null,
            hasHealthyIncumbent = CfClearanceAuthority.hasHealthyIncumbent(),
            nowMs = 20_000L
        )
        assertTrue(first is ForegroundChallenge429Action.ShortCooldown)
        assertEquals(2_500L, first.cooldownMs)
        assertFalse(
            NetworkPolicyEngine.verifyAttentionNeeded,
            "1st transient challenge-429 with healthy incumbent must stay silent"
        )
        assertTrue(
            CfClearanceAuthority.hasHealthyIncumbent(),
            "1st transient challenge-429 must NOT discard healthy incumbent cf_clearance"
        )
        assertFalse(CfClearanceAuthority.isChallenged("cf_healthy_incumbent"))
        assertFalse(
            NetworkPolicyEngine.verifyCoordinator.isActive(),
            "429 must NEVER auto-open verification modal"
        )

        // Healthy 2xx resets streak so a later single burst stays silent again.
        NetworkPolicyEngine.cf429Classifier.noteHealthy2xx()
        val afterHealthy = NetworkPolicyEngine.handleForegroundChallenge429(
            status = 429,
            rawBody = cfChallengeHtml,
            retryAfterHeader = "",
            hasHealthyIncumbent = CfClearanceAuthority.hasHealthyIncumbent(),
            nowMs = 25_000L
        )
        assertTrue(afterHealthy is ForegroundChallenge429Action.ShortCooldown)
        assertFalse(NetworkPolicyEngine.verifyAttentionNeeded)
    }

    @Test
    fun secondConsecutiveHtmlChallenge429Within12sEscalatesToPassiveVerifyAttentionOnly() {
        CfClearanceAuthority.confirmHealthy("cf_incumbent_v1", nowMs = 10_000L)

        // Hit 1: short cooldown, silent
        val hit1 = NetworkPolicyEngine.handleForegroundChallenge429(
            status = 429,
            rawBody = cfChallengeHtml,
            retryAfterHeader = null,
            hasHealthyIncumbent = CfClearanceAuthority.hasHealthyIncumbent(),
            nowMs = 50_000L
        )
        assertTrue(hit1 is ForegroundChallenge429Action.ShortCooldown)
        assertFalse(NetworkPolicyEngine.verifyAttentionNeeded)

        // Hit 2 within 12s: escalates to passive attention ONLY (never auto-opens modal, never poisons incumbent)
        val hit2 = NetworkPolicyEngine.handleForegroundChallenge429(
            status = 429,
            rawBody = cfChallengeHtml,
            retryAfterHeader = null,
            hasHealthyIncumbent = CfClearanceAuthority.hasHealthyIncumbent(),
            nowMs = 54_000L
        )
        assertEquals(ForegroundChallenge429Action.EscalatePassiveAttention, hit2)
        assertTrue(
            NetworkPolicyEngine.verifyAttentionNeeded,
            "2nd consecutive HTML challenge-429 within 12s must light passive verifyAttentionNeeded"
        )
        assertFalse(
            NetworkPolicyEngine.verifyCoordinator.isActive(),
            "429 escalation must NEVER auto-start blocking verification modal"
        )
        assertFalse(
            CfClearanceAuthority.isChallenged("cf_incumbent_v1"),
            "429 passive escalation must preserve anti-loop invariant without blacklisting incumbent"
        )

        // Verification completion resets classifier + passive attention + local challenge cooldown cleanly
        LinuxDoRepository.noteForegroundChallenge429ShortCooldown(2_500L)
        assertTrue(LinuxDoRepository.isRateLimitedNow())
        NetworkPolicyEngine.clearVerifyAttentionAndSnooze()
        NetworkPolicyEngine.cf429Classifier.reset()
        LinuxDoRepository.clearLocalChallengeRateLimitCooldown()

        assertFalse(NetworkPolicyEngine.verifyAttentionNeeded)
        assertEquals(0, NetworkPolicyEngine.cf429Classifier.currentConsecutiveHits())
        assertFalse(LinuxDoRepository.isRateLimitedNow())

        // Without any healthy incumbent, 1st HTML challenge-429 immediately raises passive attention
        CfClearanceAuthority.reset()
        val noIncumbentHit = NetworkPolicyEngine.handleForegroundChallenge429(
            status = 429,
            rawBody = cfChallengeHtml,
            retryAfterHeader = null,
            hasHealthyIncumbent = CfClearanceAuthority.hasHealthyIncumbent(),
            nowMs = 60_000L
        )
        assertEquals(ForegroundChallenge429Action.EscalatePassiveAttention, noIncumbentHit)
        assertTrue(NetworkPolicyEngine.verifyAttentionNeeded)
        assertFalse(NetworkPolicyEngine.verifyCoordinator.isActive())
    }

    @Test
    fun discourseJson429AndRetryAfter429StayPureRateLimitAndNeverRaiseVerifyAttention() {
        CfClearanceAuthority.reset() // Even without incumbent, genuine 429 must never raise verify attention

        // 1. Discourse JSON 429 with Retry-After header & wait_seconds
        repeat(3) { idx ->
            val action = NetworkPolicyEngine.handleForegroundChallenge429(
                status = 429,
                rawBody = discourseJson429WithWait,
                retryAfterHeader = "30",
                hasHealthyIncumbent = false,
                nowMs = 100_000L + idx * 1_000L
            )
            assertEquals(ForegroundChallenge429Action.Ignore, action)
        }
        assertFalse(NetworkPolicyEngine.verifyAttentionNeeded)
        assertEquals(0, NetworkPolicyEngine.cf429Classifier.currentConsecutiveHits())

        // 2. Discourse JSON 429 without Retry-After header
        val jsonNoHeaderAction = NetworkPolicyEngine.handleForegroundChallenge429(
            status = 429,
            rawBody = discourseJson429NoWait,
            retryAfterHeader = null,
            hasHealthyIncumbent = false,
            nowMs = 105_000L
        )
        assertEquals(ForegroundChallenge429Action.Ignore, jsonNoHeaderAction)
        assertFalse(NetworkPolicyEngine.verifyAttentionNeeded)

        // 3. Challenge-429 WITH explicit Retry-After > 0 stays pure rate-limit
        val challengeWithRetryAfter = NetworkPolicyEngine.handleForegroundChallenge429(
            status = 429,
            rawBody = cfChallengeHtml,
            retryAfterHeader = "45",
            hasHealthyIncumbent = false,
            nowMs = 106_000L
        )
        assertEquals(ForegroundChallenge429Action.Ignore, challengeWithRetryAfter)
        assertFalse(NetworkPolicyEngine.verifyAttentionNeeded)

        // 4. ApiReadException marks isChallenge429 = false for Discourse JSON 429 and Retry-After 429
        val jsonErr = assertFailsWith<ApiReadException> {
            readApiObject(429 to discourseJson429WithWait, retryAfterHeader = "30")
        }
        assertEquals(ApiFailureKind.RateLimited, jsonErr.kind)
        assertFalse(jsonErr.isChallenge429)

        val retryAfterChallengeErr = assertFailsWith<ApiReadException> {
            checkedApiBody(429 to cfChallengeHtml, retryAfterHeader = "30")
        }
        assertEquals(ApiFailureKind.RateLimited, retryAfterChallengeErr.kind)
        assertFalse(retryAfterChallengeErr.isChallenge429)
    }

    @Test
    fun challenge429ApiExceptionAndUiRecoveryHelpersExposeDualVerifyAndPostVerifyReload() = runBlocking {
        // 1. checkedApiBody / readApiObject tags no-Retry-After HTML challenge-429 cleanly while preserving RateLimited kind
        val ex = assertFailsWith<ApiReadException> {
            readApiObject(429 to cfChallengeHtml)
        }
        assertEquals(ApiFailureKind.RateLimited, ex.kind)
        assertTrue(ex.isChallenge429)
        assertEquals(LinDoNetworkCopy.SITE_CHECK_RATE_LIMITED.text, ex.message)
        assertFalse(
            ex.message.isSiteVerificationError(),
            "isSiteVerificationError must stay false on 429 to preserve existing anti-loop invariants"
        )
        assertTrue(ex.message.isChallenge429Error())
        assertTrue(ex.message.isVerificationRecoverableError(ex.isChallenge429))

        // 2. fetchTopicDetail populates loadErrorIsChallenge429 = true and SITE_CHECK_RATE_LIMITED copy on 429 challenge
        UserApiKeyAuthManager.webViewHttpExecutor = { url, _, _, _ ->
            if (url.contains("/t/3303051.json")) 429 to cfChallengeHtml else 200 to "{}"
        }
        val blockedDetail = LinuxDoRepository.fetchTopicDetail(3303051)
        assertEquals(LinDoNetworkCopy.SITE_CHECK_RATE_LIMITED.text, blockedDetail.loadError)
        assertTrue(blockedDetail.loadErrorIsChallenge429)
        assertTrue(blockedDetail.loadError.isVerificationRecoverableError(blockedDetail.loadErrorIsChallenge429))

        // 3. UI recovery helper exposes manual "去验证" escape hatch on challenge-429 (without active countdown)
        assertTrue(
            shouldOfferChallenge429ManualVerifyAction(
                message = ex.message,
                isChallenge429 = ex.isChallenge429,
                verifyAttentionNeeded = false,
                hasActiveRateLimitCountdown = false
            )
        )
        // Rate-limited error while verifyAttentionNeeded = true and no countdown -> offers manual verify
        assertTrue(
            shouldOfferChallenge429ManualVerifyAction(
                message = LinDoNetworkCopy.RATE_LIMITED_RETRY.text,
                isChallenge429 = false,
                verifyAttentionNeeded = true,
                hasActiveRateLimitCountdown = false
            )
        )
        // Genuine Discourse JSON 429 with active server countdown -> NEVER offers verify
        assertFalse(
            shouldOfferChallenge429ManualVerifyAction(
                message = LinDoNetworkCopy.RATE_LIMITED_RETRY.text,
                isChallenge429 = false,
                verifyAttentionNeeded = true,
                hasActiveRateLimitCountdown = true
            )
        )
        assertFalse(
            shouldOfferChallenge429ManualVerifyAction(
                message = ex.message,
                isChallenge429 = true,
                verifyAttentionNeeded = true,
                hasActiveRateLimitCountdown = true
            )
        )
        // Plain Discourse rate-limit with no verifyAttentionNeeded -> retry only
        assertFalse(
            shouldOfferChallenge429ManualVerifyAction(
                message = LinDoNetworkCopy.RATE_LIMITED_RETRY.text,
                isChallenge429 = false,
                verifyAttentionNeeded = false,
                hasActiveRateLimitCountdown = false
            )
        )
        // Unrelated network error even when verifyAttentionNeeded = true -> retry only
        assertFalse(
            shouldOfferChallenge429ManualVerifyAction(
                message = LinDoNetworkCopy.CONNECTION_FAILED.text,
                isChallenge429 = false,
                verifyAttentionNeeded = true,
                hasActiveRateLimitCountdown = false
            )
        )
    }

    @Test
    fun concurrentPostRepliesFetchesAreStrictlySerializedMaxOneInFlightAndCancelCleanly() = runBlocking {
        val currentInFlight = AtomicInteger(0)
        val maxObservedInFlight = AtomicInteger(0)
        val dispatchedUrls = CopyOnWriteArrayList<String>()
        val sawBackgroundHeader = CopyOnWriteArrayList<Boolean>()

        UserApiKeyAuthManager.webViewHttpExecutor = { url, _, _, headers ->
            val active = currentInFlight.incrementAndGet()
            maxObservedInFlight.accumulateAndGet(active, ::maxOf)
            dispatchedUrls.add(url)
            sawBackgroundHeader.add(headers["Discourse-Background"] == "true")
            try {
                delay(40L)
                200 to """[{"id":1001,"post_number":2,"username":"alice","cooked":"<p>reply</p>"}]"""
            } finally {
                currentInFlight.decrementAndGet()
            }
        }

        // 1. Firing 4 concurrent auto-expanded /posts/<id>/replies.json requests must never exceed 1 in-flight
        val postIds = listOf(25672540, 25672552, 25672565, 25672595)
        val results = postIds.map { pid ->
            async { LinuxDoRepository.fetchPostReplies(postId = pid, topicId = 3303051, background = true) }
        }.awaitAll()

        assertEquals(4, results.size)
        assertTrue(results.all { it.size == 1 })
        assertEquals(1, maxObservedInFlight.get(), "Auto-expanded /posts/<id>/replies.json must serialize to max 1 in-flight")
        assertEquals(4, dispatchedUrls.size)
        assertTrue(sawBackgroundHeader.all { it }, "Auto-expanded inline replies must use Discourse-Background: true lane")

        // 2. Cancelling stale queued requests (e.g. switching topics) aborts them before touching transport
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val cancelTestDispatched = CopyOnWriteArrayList<String>()
        UserApiKeyAuthManager.webViewHttpExecutor = { url, _, _, _ ->
            cancelTestDispatched.add(url)
            if (url.contains("/posts/7001/replies.json")) {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
            200 to "[]"
        }

        val leader = launch { LinuxDoRepository.fetchPostReplies(postId = 7001, topicId = 10, background = true) }
        firstEntered.await()
        val queuedA = launch { LinuxDoRepository.fetchPostReplies(postId = 7002, topicId = 10, background = true) }
        val queuedB = launch { LinuxDoRepository.fetchPostReplies(postId = 7003, topicId = 10, background = true) }
        delay(25L)
        queuedA.cancel(CancellationException("topic switched"))
        queuedB.cancel(CancellationException("topic switched"))
        queuedA.join()
        queuedB.join()
        releaseFirst.complete(Unit)
        leader.join()

        assertEquals(
            listOf("https://linux.do/posts/7001/replies.json"),
            cancelTestDispatched.toList(),
            "Cancelled queued /posts/<id>/replies.json fetches must never dispatch over network"
        )
    }
}
