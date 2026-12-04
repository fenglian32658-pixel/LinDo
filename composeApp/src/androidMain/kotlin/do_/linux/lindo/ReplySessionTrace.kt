package do_.linux.lindo

import do_.linux.lindo.core.diagnostics.DiagnosticCategory
import do_.linux.lindo.core.diagnostics.LinDoDiagnosticLogger
import do_.linux.lindo.core.network.UserApiKeyAuthManager
import do_.linux.lindo.gecko.GeckoCookieSnapshot
import org.mozilla.geckoview.GeckoSession

internal typealias ReplyCookieDigests = Map<String, List<String>>

/** Read-only observations at the reply URL, scoped to this Activity's most recent verification window. */
internal class ReplySessionTrace {
    private val names = listOf("_t", "_forum_session", "_rt", "cf_clearance")
    private val profileName = "gecko_default"

    private data class Snapshot(
        val profile: String,
        val sessionId: Int,
        val accountGeneration: Long,
        val cookies: ReplyCookieDigests?
    )

    private data class Verified(val window: Long, val snapshot: Snapshot)

    @Volatile
    private var verified: Verified? = null

    internal class SessionContext(
        val sessionId: Int,
        val bridgeGeneration: Long,
        val profile: String,
        val accountGeneration: Long,
        val window: Long?
    )

    fun prepareReply(sessionId: Int, bridgeGeneration: Long): SessionContext? {
        val current = verified ?: return null
        return SessionContext(
            sessionId = sessionId,
            bridgeGeneration = bridgeGeneration,
            profile = profileName,
            accountGeneration = UserApiKeyAuthManager.sessionGeneration,
            window = current.window
        )
    }

    fun readCookies(snapshot: GeckoCookieSnapshot?): ReplyCookieDigests? =
        snapshot?.digestMap(names)

    fun windowCompleted(window: Long, session: GeckoSession?, snapshot: GeckoCookieSnapshot?) {
        windowCompleted(window, System.identityHashCode(session), snapshot)
    }

    fun windowCompleted(window: Long, sessionId: Int, snapshot: GeckoCookieSnapshot?) {
        val s = Snapshot(
            profile = profileName,
            sessionId = sessionId,
            accountGeneration = UserApiKeyAuthManager.sessionGeneration,
            cookies = readCookies(snapshot)
        )
        verified = Verified(window, s)
        LinDoDiagnosticLogger.info(
            DiagnosticCategory.AUTH,
            "ReplySession",
            "Window completed (window=$window, session=${s.sessionId}, profile=${s.profile}, accountGen=${s.accountGeneration}, cookiesRead=${s.cookies != null})"
        )
    }

    fun beforeDispatch(
        sessionId: Int,
        sampled: SessionContext?,
        cookies: ReplyCookieDigests?,
        fallbackSnapshot: GeckoCookieSnapshot?,
        request: String,
        generation: Long
    ) {
        val baseline = verified
        if (baseline == null) {
            LinDoDiagnosticLogger.info(
                DiagnosticCategory.AUTH,
                "ReplySession",
                "Before reply (window=none_in_activity, request=$request, session=$sessionId, bridgeGen=$generation, profile=$profileName)"
            )
            return
        }
        val current = if (sampled != null &&
            sampled.sessionId == sessionId &&
            sampled.bridgeGeneration == generation &&
            sampled.window == baseline.window &&
            sampled.accountGeneration == UserApiKeyAuthManager.sessionGeneration
        ) {
            Snapshot(sampled.profile, sessionId, sampled.accountGeneration, cookies)
        } else {
            // A rebuild or another completion happened while queued. Attribute the observation to the final session.
            Snapshot(
                profile = profileName,
                sessionId = sessionId,
                accountGeneration = UserApiKeyAuthManager.sessionGeneration,
                cookies = readCookies(fallbackSnapshot)
            )
        }
        val previous = baseline.snapshot
        val changes = names.joinToString(", ") { name ->
            val before = previous.cookies?.get(name)
            val after = current.cookies?.get(name)
            val state = when {
                previous.cookies == null || current.cookies == null -> "unknown"
                before == null && after == null -> "absent"
                before == null -> "appeared"
                after == null -> "missing"
                before != after -> "changed"
                else -> "same"
            }
            "${name}State=$state"
        }
        LinDoDiagnosticLogger.info(
            DiagnosticCategory.AUTH,
            "ReplySession",
            "Before reply (window=${baseline.window}, request=$request, session=${current.sessionId}, bridgeGen=$generation, profile=${current.profile}, accountGen=${current.accountGeneration}, $changes)"
        )
    }
}
