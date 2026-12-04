package do_.linux.lindo.gecko

import android.util.Base64
import do_.linux.lindo.core.diagnostics.DiagnosticCategory
import do_.linux.lindo.core.diagnostics.LinDoDiagnosticLogger
import do_.linux.lindo.core.network.AndroidVerificationEnginePolicy
import do_.linux.lindo.core.network.CfClearanceAuthority
import do_.linux.lindo.core.network.CookieSentinel
import do_.linux.lindo.core.network.UserApiKeyAuthManager
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class GeckoCookieEntry(
    val name: String,
    val value: String,
    val domain: String,
    val hostOnly: Boolean,
    val path: String,
    val secure: Boolean,
    val httpOnly: Boolean,
    val sameSite: String,
    val expirationDate: Double?,
    val storeId: String,
    val firstPartyDomain: String,
    val partitionTopLevelSite: String?
) {
    fun toCookieInfoSpec(): String = buildString {
        append(name)
        append('=')
        append(value)
        if (!hostOnly && domain.isNotBlank()) {
            append("; Domain=")
            append(domain)
        }
        append("; Path=")
        append(path.ifBlank { "/" })
        if (secure) append("; Secure")
        if (httpOnly) append("; HttpOnly")
        val normalizedSameSite = when (sameSite.lowercase(Locale.ROOT)) {
            "no_restriction", "none" -> "None"
            "lax" -> "Lax"
            "strict" -> "Strict"
            else -> ""
        }
        if (normalizedSameSite.isNotEmpty()) {
            append("; SameSite=")
            append(normalizedSameSite)
        }
        if (!partitionTopLevelSite.isNullOrBlank()) {
            append("; Partitioned")
        }
        if (expirationDate != null && expirationDate > 0.0) {
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
            append("; Expires=")
            append(fmt.format(Date((expirationDate * 1000.0).toLong())))
        }
    }
}

data class GeckoCookieSnapshot(
    val rawHeader: String,
    val entries: List<GeckoCookieEntry>,
    val infoSpecs: List<String>
) {
    fun valuesOf(name: String): List<String> =
        entries.filter { it.name == name && it.value.isNotEmpty() }.map { it.value }

    fun lastValueOf(name: String): String? = valuesOf(name).lastOrNull()

    fun hasValidCookie(name: String): Boolean {
        val v = lastValueOf(name) ?: return false
        return !(name == "_t" && v == "demo_session_token")
    }

    fun digestMap(names: List<String>): Map<String, List<String>> {
        val target = names.toSet()
        val md = MessageDigest.getInstance("SHA-256")
        return entries
            .filter { it.name in target && it.value.isNotEmpty() }
            .groupBy({ it.name }) { entry ->
                md.reset()
                Base64.encodeToString(md.digest(entry.value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
            }
    }
}

object GeckoCookieStore {
    private val DEFAULT_SWEEP_HOSTS = listOf(
        "linux.do",
        "connect.linux.do",
        "credit.linux.do",
        "cdk.linux.do",
        "hub.linux.do",
        "lottery.linux.do"
    )

    @Volatile
    var cachedSnapshot: GeckoCookieSnapshot = GeckoCookieSnapshot("", emptyList(), emptyList())
        private set

    internal fun parseCookiesArray(arr: JSONArray?): GeckoCookieSnapshot {
        if (arr == null || arr.length() == 0) {
            return GeckoCookieSnapshot("", emptyList(), emptyList())
        }
        val entries = ArrayList<GeckoCookieEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val name = obj.optString("name").trim()
            if (name.isEmpty()) continue
            val expRaw = if (obj.has("expirationDate") && !obj.isNull("expirationDate")) {
                obj.optDouble("expirationDate").takeIf { it.isFinite() }
            } else {
                null
            }
            val partSite = if (obj.has("partitionTopLevelSite") && !obj.isNull("partitionTopLevelSite")) {
                obj.optString("partitionTopLevelSite").takeIf { it.isNotBlank() }
            } else {
                null
            }
            entries += GeckoCookieEntry(
                name = name,
                value = obj.optString("value", ""),
                domain = obj.optString("domain", "linux.do"),
                hostOnly = obj.optBoolean("hostOnly", true),
                path = obj.optString("path", "/"),
                secure = obj.optBoolean("secure", true),
                httpOnly = obj.optBoolean("httpOnly", false),
                sameSite = obj.optString("sameSite", "unspecified"),
                expirationDate = expRaw,
                storeId = obj.optString("storeId", "firefox-default"),
                firstPartyDomain = obj.optString("firstPartyDomain", ""),
                partitionTopLevelSite = partSite
            )
        }
        val rawHeader = entries.filter { it.value.isNotEmpty() }.joinToString("; ") { "${it.name}=${it.value}" }
        val infoSpecs = entries.map { it.toCookieInfoSpec() }
        return GeckoCookieSnapshot(rawHeader = rawHeader, entries = entries, infoSpecs = infoSpecs)
    }

    suspend fun readSnapshot(
        url: String = "https://linux.do/",
        domain: String = "linux.do"
    ): GeckoCookieSnapshot {
        val reply = GeckoBridgeEngine.sendBackgroundCommand(
            JSONObject().apply {
                put("cmd", "cookies_get_all")
                put("url", url)
                put("domain", domain)
            },
            timeoutMs = 5_000L
        )
        if (reply == null || !reply.optBoolean("ok", false)) {
            return cachedSnapshot
        }
        val snap = parseCookiesArray(reply.optJSONArray("cookies"))
        if (domain.equals("linux.do", ignoreCase = true)) {
            cachedSnapshot = snap
        }
        return snap
    }

    suspend fun setSessionCookie(
        url: String = "https://linux.do/",
        name: String,
        value: String,
        maxAgeSeconds: Long? = null,
        httpOnly: Boolean = true,
        secure: Boolean = true,
        sameSite: String = "lax",
        domain: String? = null
    ): Boolean {
        val cleanName = name.trim()
        if (cleanName.isEmpty() || cleanName in CookieSentinel.cfTrustCookieNames) {
            // Guardrail (#198/#199): never manually synthesize or overwrite cf_clearance / __cf_bm / _cfuvid.
            return false
        }
        val payload = JSONObject().apply {
            put("cmd", "cookies_set")
            put("url", url)
            put("name", cleanName)
            put("value", value)
            put("path", "/")
            put("secure", secure)
            put("httpOnly", httpOnly)
            put("sameSite", sameSite)
            if (!domain.isNullOrBlank()) {
                put("domain", domain.trim())
            }
            if (maxAgeSeconds != null && maxAgeSeconds > 0L) {
                put("expirationDate", (System.currentTimeMillis() / 1000.0) + maxAgeSeconds.toDouble())
            }
        }
        val reply = GeckoBridgeEngine.sendBackgroundCommand(payload, timeoutMs = 5_000L)
        return reply?.optBoolean("ok", false) == true
    }

    suspend fun setRawSetCookieHeader(origin: String, rawSetCookie: String): Boolean {
        val segments = rawSetCookie.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        val first = segments.firstOrNull() ?: return false
        val eq = first.indexOf('=')
        if (eq <= 0) return false
        val name = first.substring(0, eq).trim()
        val value = first.substring(eq + 1).trim()
        if (name.isEmpty() || name in CookieSentinel.cfTrustCookieNames) return false

        var path = "/"
        var domain: String? = null
        var secure = true
        var httpOnly = false
        var sameSite = "lax"
        var maxAgeSec: Long? = null
        for (attr in segments.drop(1)) {
            val idx = attr.indexOf('=')
            val k = (if (idx >= 0) attr.substring(0, idx) else attr).trim().lowercase(Locale.ROOT)
            val v = if (idx >= 0) attr.substring(idx + 1).trim() else ""
            when (k) {
                "path" -> if (v.startsWith("/")) path = v
                "domain" -> if (v.isNotBlank()) domain = v
                "secure" -> secure = true
                "httponly" -> httpOnly = true
                "samesite" -> sameSite = v.lowercase(Locale.ROOT)
                "max-age" -> maxAgeSec = v.toLongOrNull()
            }
        }
        if (maxAgeSec != null && maxAgeSec <= 0L) {
            return clearSessionCookies(reason = "raw_set_cookie_expire", names = listOf(name))
        }
        val payload = JSONObject().apply {
            put("cmd", "cookies_set")
            put("url", if (origin.endsWith("/")) origin else "$origin/")
            put("name", name)
            put("value", value)
            put("path", path)
            put("secure", secure)
            put("httpOnly", httpOnly)
            put("sameSite", sameSite)
            if (!domain.isNullOrBlank()) put("domain", domain)
            if (maxAgeSec != null && maxAgeSec > 0L) {
                put("expirationDate", (System.currentTimeMillis() / 1000.0) + maxAgeSec.toDouble())
            }
        }
        val reply = GeckoBridgeEngine.sendBackgroundCommand(payload, timeoutMs = 5_000L)
        return reply?.optBoolean("ok", false) == true
    }

    suspend fun clearSessionCookies(
        reason: String,
        names: List<String> = listOf("_t", "_forum_session", "authentication_data", "_rt")
    ): Boolean {
        LinDoDiagnosticLogger.info(
            DiagnosticCategory.AUTH,
            "CookieSweep",
            "Clearing Gecko session cookies (reason=$reason, sessionGen=${UserApiKeyAuthManager.sessionGeneration})"
        )
        val filteredNames = names.filter { it.isNotBlank() && it !in CookieSentinel.cfTrustCookieNames }
        if (filteredNames.isEmpty()) return true
        val reply = GeckoBridgeEngine.sendBackgroundCommand(
            JSONObject().apply {
                put("cmd", "cookies_remove_names")
                put("domains", JSONArray(listOf("linux.do", "www.linux.do")))
                put("names", JSONArray(filteredNames))
                put("preserveNames", JSONArray(CookieSentinel.cfTrustCookieNames.toList()))
            },
            timeoutMs = 5_000L
        )
        readSnapshot()
        return reply?.optBoolean("ok", false) == true
    }

    suspend fun replaceAccountCookies(rawCookieHeader: String): Boolean {
        LinDoDiagnosticLogger.info(
            DiagnosticCategory.AUTH,
            "CookieSweep",
            "Replacing Gecko account cookies (sessionGen=${UserApiKeyAuthManager.sessionGeneration})"
        )
        val newCookies = JSONArray()
        rawCookieHeader.split(';')
            .map { it.trim() }
            .forEach { seg ->
                val eq = seg.indexOf('=')
                if (eq <= 0) return@forEach
                val name = seg.substring(0, eq).trim()
                val value = seg.substring(eq + 1).trim()
                if (name !in setOf("_t", "_forum_session") || value.isEmpty() || value == "demo_session_token") {
                    return@forEach
                }
                val obj = JSONObject().apply {
                    put("url", "https://linux.do/")
                    put("name", name)
                    put("value", value)
                    put("path", "/")
                    put("secure", true)
                    put("httpOnly", true)
                    put("sameSite", "lax")
                    if (name == "_t") {
                        put("expirationDate", (System.currentTimeMillis() / 1000.0) + 5_184_000.0)
                    }
                }
                newCookies.put(obj)
            }
        val reply = GeckoBridgeEngine.sendBackgroundCommand(
            JSONObject().apply {
                put("cmd", "cookies_replace_account")
                put("hosts", JSONArray(DEFAULT_SWEEP_HOSTS))
                put("preserveNames", JSONArray(CookieSentinel.cfTrustCookieNames.toList()))
                put("newCookies", newCookies)
            },
            timeoutMs = 8_000L
        )
        val after = readSnapshot()
        val expectedT = rawCookieHeader.split(';')
            .map { it.trim() }
            .lastOrNull { it.startsWith("_t=") }
            ?.substringAfter('=')
            ?.trim()
            .orEmpty()
        val actualT = after.lastValueOf("_t").orEmpty()
        return reply?.optBoolean("ok", false) == true && actualT == expectedT
    }

    suspend fun ensureAuthCookies(
        isAuthorized: Boolean,
        stage: String = "session_read"
    ): GeckoCookieSnapshot {
        val current = readSnapshot()
        val tValues = current.valuesOf("_t").filter { it != "demo_session_token" }

        if (!isAuthorized) {
            if (tValues.isNotEmpty()) {
                clearSessionCookies(reason = "signed_out_cookie")
                return readSnapshot()
            }
            return current
        }

        if (tValues.size == 1) {
            return current
        }

        if (tValues.size > 1) {
            LinDoDiagnosticLogger.warn(
                DiagnosticCategory.AUTH,
                "CookieSweep",
                "Collapsed ${tValues.size} duplicate _t variants in Gecko CookieJar (stage=$stage)"
            )
            val winning = CookieSentinel.resolveWinningCookies(targetHost = "linux.do")
            val winnerT = winning["_t"]?.value?.takeIf { it in tValues } ?: tValues.last()
            clearSessionCookies(reason = "duplicate_login_cookie", names = listOf("_t"))
            setSessionCookie(name = "_t", value = winnerT, maxAgeSeconds = 5_184_000L)
            return readSnapshot()
        }

        val winning = CookieSentinel.resolveWinningCookies(targetHost = "linux.do")
        val savedT = winning["_t"]?.value?.takeIf { it.isNotBlank() && it != "demo_session_token" }
            ?: return current
        val setOk = setSessionCookie(name = "_t", value = savedT, maxAgeSeconds = 5_184_000L)
        winning["_forum_session"]?.value?.takeIf { it.isNotBlank() }?.let { fs ->
            setSessionCookie(name = "_forum_session", value = fs, maxAgeSeconds = null)
        }
        val restored = readSnapshot()
        if (!setOk && !restored.hasValidCookie("_t")) {
            LinDoDiagnosticLogger.warn(
                DiagnosticCategory.AUTH,
                "CookieSweep",
                "Gecko session cookie restore did not observe _t (stage=$stage)"
            )
        }
        return restored
    }

    suspend fun noteModalClearanceChallenged(): Int {
        val snap = readSnapshot()
        val values = snap.valuesOf("cf_clearance")
        values.forEach { CfClearanceAuthority.noteChallenged(it) }
        return values.size
    }

    suspend fun purgeStaleClearanceOnly(): Int {
        val reply = GeckoBridgeEngine.sendBackgroundCommand(
            JSONObject().apply {
                put("cmd", "cookies_purge_clearance")
                put("domain", "linux.do")
            },
            timeoutMs = 5_000L
        )
        CookieSentinel.purgeCfCookiesOnly(domain = "linux.do")
        CfClearanceAuthority.clearIncumbent()
        readSnapshot()
        return reply?.optInt("removedCount", 0) ?: 0
    }

    internal suspend fun sanitizeStaleClearanceBeforeVerify(
        forcePurge: Boolean = false
    ): AndroidVerificationEnginePolicy.ClearanceHygieneReport {
        val snap = readSnapshot()
        val report = AndroidVerificationEnginePolicy.inspectClearanceCookieHygiene(
            rawCookieHeader = snap.rawHeader,
            rawCookieInfos = snap.infoSpecs,
            isChallenged = CfClearanceAuthority::isChallenged
        )
        val shouldPurge = report.shouldPurgeStale || (forcePurge && snap.valuesOf("cf_clearance").isNotEmpty())
        LinDoDiagnosticLogger.info(
            DiagnosticCategory.NETWORK,
            "SiteVerify",
            "Pre-verify clearance check (${report.diagnosticSummary}, forcePurge=$forcePurge, purge=$shouldPurge)"
        )
        if (shouldPurge) {
            val removed = purgeStaleClearanceOnly()
            val after = readSnapshot()
            val remainingCf = after.valuesOf("cf_clearance").size
            LinDoDiagnosticLogger.info(
                DiagnosticCategory.NETWORK,
                "SiteVerify",
                "Purged stale/duplicate cf_clearance in Gecko before verify (removed=$removed, remainingCfCount=$remainingCf)"
            )
        }
        return report
    }

    suspend fun importDebugCookieEntries(entriesJson: JSONArray): List<String> {
        val accepted = mutableListOf<String>()
        for (i in 0 until entriesJson.length()) {
            val cookie = entriesJson.optJSONObject(i) ?: continue
            val domainRaw = cookie.optString("domain").removePrefix(".")
            if (!domainRaw.equals("linux.do", ignoreCase = true)) continue
            if (cookie.has("expirationDate") && cookie.optDouble("expirationDate") * 1000.0 < System.currentTimeMillis()) {
                continue
            }
            val name = cookie.optString("name")
            val value = cookie.optString("value")
            if (name.isBlank() || value.isBlank() || name.any { it in "\r\n;=" } || value.any { it in "\r\n;" }) {
                continue
            }
            val hostOnly = cookie.optBoolean("hostOnly", true)
            val payload = JSONObject().apply {
                put("cmd", "cookies_set")
                put("url", "https://linux.do/")
                put("name", name)
                put("value", value)
                put("path", "/")
                put("secure", true)
                put("httpOnly", cookie.optBoolean("httpOnly", false))
                put("sameSite", if (name == "cf_clearance") "no_restriction" else "lax")
                if (!hostOnly) put("domain", ".linux.do")
                if (cookie.has("expirationDate") && cookie.optDouble("expirationDate").isFinite()) {
                    put("expirationDate", cookie.optDouble("expirationDate"))
                }
            }
            val ok = GeckoBridgeEngine.sendBackgroundCommand(payload, timeoutMs = 5_000L)
                ?.optBoolean("ok", false) == true
            if (ok) accepted += "$name=$value"
        }
        readSnapshot()
        return accepted
    }
}
