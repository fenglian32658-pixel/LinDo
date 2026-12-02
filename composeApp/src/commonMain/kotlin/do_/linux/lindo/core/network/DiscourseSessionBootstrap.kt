package do_.linux.lindo.core.network

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class SessionBootstrapOutcome(
    val ok: Boolean,
    val cfBlocked: Boolean = false,
    val status: Int? = null,
    val phase: String? = null,
    val pluginUrl: String? = null,
    val endpoint: String? = null,
    val csrf: String? = null,
    val scannedCount: Int? = null,
    val discoverMs: Long? = null,
    val collectMs: Long? = null,
    val postMs: Long? = null,
    val error: String? = null
)

/**
 * Same-origin session-cookie (`_rt`) bootstrap scheduler and script builder.
 *
 * Why this exists:
 * `linux.do` runs a custom non-official Discourse FingerprintJS initializer on full web page loads
 * that POSTs `{ visitor_id, version, data }` to a dynamically-rotated plugin endpoint and sets the
 * `HttpOnly` `_rt` session cookie. Since `apiWebView` uses an instant in-memory bridge HTML document
 * (instead of booting 15MB of Ember on cold start) and `/challenge` returns a bare 404, running this
 * lightweight same-origin bootstrap mints and refreshes `_rt` natively in Chromium `CookieManager`
 * so write endpoints (`POST /posts.json`, `DELETE /drafts/...`) are not re-challenged after `/challenge`.
 */
object DiscourseSessionBootstrap {
    const val SUCCESS_TTL_MS: Long = 6L * 3600_000L
    const val FORCE_RECOVER_MIN_AGE_MS: Long = 5L * 60_000L
    const val MIN_ATTEMPT_SPACING_MS: Long = 3_000L
    const val BASE_FAILURE_COOLDOWN_MS: Long = 45_000L
    const val MAX_FAILURE_COOLDOWN_MS: Long = 15L * 60_000L

    @Volatile
    var lastAttemptAtMs: Long = 0L
        private set

    @Volatile
    var lastSuccessAtMs: Long = 0L
        private set

    @Volatile
    var lastSuccessToken: String = ""
        private set

    @Volatile
    var failureStreak: Int = 0
        private set

    @Volatile
    var forceFreshPlugin: Boolean = false
        private set

    @Volatile
    var lastMatchedPluginUrl: String? = null
        private set

    @Synchronized
    fun restoreCachedPluginUrl(url: String?) {
        val clean = url?.trim().orEmpty()
        if (clean.startsWith("https://") && clean.contains("/assets/") && clean.contains("/plugins/")) {
            lastMatchedPluginUrl = clean
        }
    }

    @Synchronized
    fun effectiveFailureCooldownMs(): Long {
        if (failureStreak <= 0) return 0L
        val shift = (failureStreak - 1).coerceIn(0, 5)
        val scaled = BASE_FAILURE_COOLDOWN_MS shl shift
        return scaled.coerceAtMost(MAX_FAILURE_COOLDOWN_MS)
    }

    @Synchronized
    fun shouldRun(
        nowMs: Long = System.currentTimeMillis(),
        isAuthorized: Boolean,
        currentToken: String?,
        hasRtCookie: Boolean,
        force: Boolean = false
    ): Boolean {
        val cleanToken = currentToken?.trim().orEmpty()
        if (!isAuthorized || cleanToken.isEmpty() || cleanToken == "demo_session_token") {
            return false
        }
        val tokenChanged = lastSuccessToken.isNotEmpty() && lastSuccessToken != cleanToken
        if (tokenChanged) {
            lastSuccessAtMs = 0L
            failureStreak = 0
        }

        if (force) {
            if (!hasRtCookie || tokenChanged || failureStreak > 0 || lastSuccessAtMs <= 0L) {
                return true
            }
            return (nowMs - lastSuccessAtMs) >= FORCE_RECOVER_MIN_AGE_MS
        }

        if (lastAttemptAtMs > 0L && (nowMs - lastAttemptAtMs) < MIN_ATTEMPT_SPACING_MS) {
            return false
        }

        if (failureStreak > 0 && lastAttemptAtMs > 0L) {
            val cooldownMs = effectiveFailureCooldownMs()
            if ((nowMs - lastAttemptAtMs) < cooldownMs) {
                return false
            }
        }

        if (!hasRtCookie) {
            return true
        }
        // When `_rt` is already present in Chromium CookieManager for the same `_t` session (e.g. cold boot
        // or `Rebuild apiWebView` after background resume), seed the baseline timestamp instead of firing
        // redundant passive `cold_start` scrapes that hit 403 and build exponential failure backoff.
        if (lastSuccessAtMs <= 0L) {
            lastSuccessAtMs = nowMs
            lastSuccessToken = cleanToken
            return false
        }
        return (nowMs - lastSuccessAtMs) >= SUCCESS_TTL_MS
    }

    @Synchronized
    fun markAttemptStarted(nowMs: Long = System.currentTimeMillis()) {
        lastAttemptAtMs = nowMs
    }

    @Synchronized
    fun recordOutcome(
        outcome: SessionBootstrapOutcome,
        currentToken: String?,
        nowMs: Long = System.currentTimeMillis()
    ) {
        lastAttemptAtMs = nowMs
        if (outcome.ok) {
            failureStreak = 0
            forceFreshPlugin = false
            lastSuccessAtMs = nowMs
            lastSuccessToken = currentToken?.trim().orEmpty()
            if (!outcome.pluginUrl.isNullOrBlank()) {
                lastMatchedPluginUrl = outcome.pluginUrl
            }
        } else {
            failureStreak = (failureStreak + 1).coerceAtMost(10)
            if (outcome.status == 404 || outcome.phase == "discover") {
                forceFreshPlugin = true
                lastMatchedPluginUrl = null
            }
        }
    }

    @Synchronized
    fun reset(clearPluginCache: Boolean = false) {
        lastAttemptAtMs = 0L
        lastSuccessAtMs = 0L
        lastSuccessToken = ""
        failureStreak = 0
        forceFreshPlugin = false
        if (clearPluginCache) {
            lastMatchedPluginUrl = null
        }
    }

    fun buildBootstrapScript(
        reqId: String,
        lastPluginUrl: String? = lastMatchedPluginUrl,
        freshPlugin: Boolean = forceFreshPlugin,
        hardTimeoutMs: Long = 10_000L
    ): String {
        val cfgJson = buildJsonObject {
            put("reqId", reqId)
            put("baseUrl", "https://linux.do")
            put("lastPluginUrl", JsonPrimitive(lastPluginUrl?.takeIf { !freshPlugin && it.isNotBlank() }.orEmpty()))
            put("freshPlugin", freshPlugin)
            put("hardTimeoutMs", hardTimeoutMs.coerceIn(2_000L, 20_000L))
        }.toString()
        return DISCOURSE_SESSION_BOOTSTRAP_JS_TEMPLATE.replace("__LINDO_SESSION_BOOT_CFG__", cfgJson)
    }
}

private val DISCOURSE_SESSION_BOOTSTRAP_JS_TEMPLATE: String = """
(async function() {
    const cfg = __LINDO_SESSION_BOOT_CFG__;
    const reqId = cfg.reqId;
    const appBaseUrl = cfg.baseUrl || 'https://linux.do';
    let finished = false;

    function done(payload) {
        if (finished) return;
        finished = true;
        try {
            if (window.LinDoJsBridge && window.LinDoJsBridge.onSessionBootstrapResult) {
                window.LinDoJsBridge.onSessionBootstrapResult(reqId, JSON.stringify(payload || {}));
            }
        } catch (_) {}
    }

    const guardTimer = setTimeout(function() {
        done({ ok: false, phase: 'timeout', error: 'js_guard_timeout' });
    }, cfg.hardTimeoutMs || 10000);

    function isCfChallengeResponse(response, text) {
        const status = response ? response.status : 0;
        if (status !== 403 && status !== 429 && status !== 503) return false;
        const cfMitigated = (response.headers && response.headers.get('cf-mitigated') || '').trim().toLowerCase();
        if (cfMitigated.indexOf('challenge') >= 0) return true;
        const contentType = (response.headers && response.headers.get('content-type') || '').toLowerCase();
        if (contentType && contentType.indexOf('text/html') < 0) return false;
        const body = String(text || '');
        if (body.indexOf('cf_chl_opt') >= 0) return true;
        if (body.indexOf('challenge-platform') >= 0 && body.indexOf('cloudflare') >= 0) return true;
        if (body.indexOf('Just a moment') >= 0 && (body.indexOf('cloudflare') >= 0 || body.indexOf('cf-challenge') >= 0)) return true;
        return false;
    }

    function createHttpError(message, response, text) {
        const err = new Error(message);
        err.status = response ? response.status : null;
        err.cfMitigated = (response && response.headers && response.headers.get('cf-mitigated')) || '';
        err.cfBlocked = isCfChallengeResponse(response, text);
        return err;
    }

    async function readCsrfToken(forceRefresh) {
        if (!forceRefresh && typeof window.__lindoCsrf === 'string' && window.__lindoCsrf.length > 0) {
            return window.__lindoCsrf;
        }
        try {
            const response = await fetch('/session/csrf.json', {
                method: 'GET',
                credentials: 'include',
                cache: 'no-store',
                referrer: 'https://linux.do/',
                referrerPolicy: 'strict-origin-when-cross-origin',
                headers: {
                    'Accept': 'application/json',
                    'X-Requested-With': 'XMLHttpRequest'
                }
            });
            const text = await response.text();
            if (!response.ok) {
                if (isCfChallengeResponse(response, text)) {
                    throw createHttpError('csrf fetch -> ' + response.status, response, text);
                }
                return null;
            }
            const json = JSON.parse(text || '{}');
            const token = json && json.csrf ? String(json.csrf) : null;
            if (token) {
                window.__lindoCsrf = token;
                window.__lindoCsrfCooldownUntil = 0;
                if (window.LinDoJsBridge && window.LinDoJsBridge.onCsrfTokenUpdated) {
                    window.LinDoJsBridge.onCsrfTokenUpdated(token);
                }
            }
            return token;
        } catch (e) {
            if (e && e.cfBlocked) throw e;
            return null;
        }
    }

    async function postForm(url, data) {
        const params = new URLSearchParams();
        Object.keys(data || {}).forEach(function(key) {
            params.append(key, data[key] == null ? '' : String(data[key]));
        });
        let csrf = await readCsrfToken(false);
        for (let attempt = 0; attempt < 2; attempt++) {
            const headers = {
                'Accept': 'application/json, text/javascript, */*; q=0.01',
                'Content-Type': 'application/x-www-form-urlencoded; charset=UTF-8',
                'X-Requested-With': 'XMLHttpRequest'
            };
            if (csrf) headers['X-CSRF-Token'] = csrf;
            const response = await fetch(url, {
                method: 'POST',
                credentials: 'include',
                cache: 'no-store',
                referrer: 'https://linux.do/',
                referrerPolicy: 'strict-origin-when-cross-origin',
                headers: headers,
                body: params.toString()
            });
            const text = await response.text();
            if (response.ok && !isCfChallengeResponse(response, text)) {
                return { url: url, status: response.status, ok: true, csrf: csrf || '' };
            }
            if (attempt === 0 && !isCfChallengeResponse(response, text) && (response.status === 403 || response.status === 422) && /csrf|authenticity/i.test(text)) {
                window.__lindoCsrf = null;
                csrf = await readCsrfToken(true);
                if (csrf) continue;
            }
            throw createHttpError('POST ' + url + ' -> ' + response.status + ': ' + text.slice(0, 120), response, text);
        }
        throw new Error('POST ' + url + ' exhausted');
    }

    function normalizeAssetUrl(raw) {
        if (!raw) return null;
        const cleaned = String(raw).replace(/&amp;/g, '&');
        try {
            return new URL(cleaned, appBaseUrl + '/').toString();
        } catch (_) {
            return null;
        }
    }

    function isPluginChunkUrl(url) {
        return url.indexOf('_chunk.') >= 0 || url.indexOf('_chunk-') >= 0;
    }

    function extractCandidatesFromHtml(html) {
        const nonOfficialMain = [];
        const otherMain = [];
        const fallback = [];
        const seen = new Set();

        function push(bucket, raw) {
            const url = normalizeAssetUrl(raw);
            if (!url || seen.has(url)) return;
            seen.add(url);
            bucket.push(url);
        }

        const tagRe = /<(?:script|link)\b[^>]*>/gi;
        const urlAttrRe = /\b(?:src|href)\s*=\s*(?:"([^"]+)"|'([^']+)'|([^\s>]+))/i;
        const nonOfficialRe = /\bdata-official\s*=\s*(?:"false"|'false'|false\b)/i;
        let tagMatch;
        while ((tagMatch = tagRe.exec(html)) !== null) {
            const tag = tagMatch[0];
            if (tag.indexOf('/plugins/') < 0) continue;
            const attrMatch = urlAttrRe.exec(tag);
            if (!attrMatch) continue;
            const raw = attrMatch[1] || attrMatch[2] || attrMatch[3] || '';
            if (raw.indexOf('/assets/') < 0 || raw.indexOf('.js') < 0) continue;
            const chunk = isPluginChunkUrl(raw);
            if (!chunk && nonOfficialRe.test(tag)) {
                push(nonOfficialMain, raw);
            } else if (!chunk) {
                push(otherMain, raw);
            } else {
                push(fallback, raw);
            }
        }

        const assetPattern = /(https?:\/\/[^"'\s<>]+\/assets\/[^"'\s<>]*plugins\/[^"'\s<>]+?\.js(?:\?[^"'\s<>]*)?|\/assets\/[^"'\s<>]*plugins\/[^"'\s<>]+?\.js(?:\?[^"'\s<>]*)?)/g;
        let match;
        while ((match = assetPattern.exec(html)) !== null) {
            const raw = match[1];
            push(isPluginChunkUrl(raw) ? fallback : otherMain, raw);
        }
        return nonOfficialMain.concat(otherMain, fallback);
    }

    async function discoverPluginUrls() {
        const response = await fetch('/?__lindo_session_bootstrap=' + Date.now(), {
            method: 'GET',
            credentials: 'include',
            cache: 'no-store',
            referrer: 'https://linux.do/',
            referrerPolicy: 'strict-origin-when-cross-origin',
            headers: { 'Accept': 'text/html,*/*' }
        });
        const html = await response.text();
        if (!response.ok || isCfChallengeResponse(response, html)) {
            throw createHttpError('home fetch -> ' + response.status, response, html);
        }
        const metaMatch = html.match(/<meta\b[^>]*name=["']csrf-token["'][^>]*content=["']([^"']+)["']/i) ||
            html.match(/<meta\b[^>]*content=["']([^"']+)["'][^>]*name=["']csrf-token["']/i);
        if (metaMatch && metaMatch[1]) {
            window.__lindoCsrf = metaMatch[1];
            if (window.LinDoJsBridge && window.LinDoJsBridge.onCsrfTokenUpdated) {
                window.LinDoJsBridge.onCsrfTokenUpdated(metaMatch[1]);
            }
        }
        return extractCandidatesFromHtml(html);
    }

    function isFingerprintPluginSource(source) {
        return (
            source.indexOf('initializers/fingerprint') >= 0 &&
            source.indexOf('visitor_id') >= 0 &&
            (source.indexOf('Fingerprint') >= 0 || source.indexOf('visitorId') >= 0)
        );
    }

    function pluginCacheMode(url, freshPlugin) {
        if (!freshPlugin) return 'force-cache';
        return /\.digested\.js(?:[?#]|$)/.test(url) ? 'force-cache' : 'no-cache';
    }

    async function fetchPluginTextWithSameOriginFallback(url, options) {
        try {
            const response = await fetch(url, options);
            if (response && response.ok) {
                return await response.text();
            }
        } catch (_) {}
        try {
            const parsed = new URL(url, appBaseUrl + '/');
            if (parsed.origin !== appBaseUrl && parsed.pathname.indexOf('/assets/') === 0) {
                const sameOriginUrl = appBaseUrl + parsed.pathname + (parsed.search || '');
                const fallbackResp = await fetch(sameOriginUrl, options);
                if (fallbackResp && fallbackResp.ok) {
                    return await fallbackResp.text();
                }
            }
        } catch (_) {}
        return null;
    }

    async function probePluginUrl(url, freshPlugin, signal) {
        try {
            const options = {
                method: 'GET',
                credentials: 'omit',
                referrer: 'https://linux.do/',
                referrerPolicy: 'strict-origin-when-cross-origin',
                cache: pluginCacheMode(url, freshPlugin)
            };
            if (signal) options.signal = signal;
            const source = await fetchPluginTextWithSameOriginFallback(url, options);
            if (source && isFingerprintPluginSource(source)) {
                return { url: url, source: source };
            }
        } catch (_) {}
        return null;
    }

    async function findFingerprintPlugin() {
        const discoverStart = Date.now();
        const freshPlugin = cfg.freshPlugin === true;
        const lastPluginUrl = (typeof cfg.lastPluginUrl === 'string' && cfg.lastPluginUrl.length > 0)
            ? cfg.lastPluginUrl
            : null;
        let scannedCount = 0;

        // Fast path: when the digested plugin bundle URL is already known, load it directly from
        // Chromium HTTP cache without scraping `GET /` HTML (avoiding HTML WAF challenges & request bursts).
        if (!freshPlugin && lastPluginUrl) {
            scannedCount++;
            const cachedHit = await probePluginUrl(lastPluginUrl, false, null);
            if (cachedHit) {
                cachedHit.scannedCount = scannedCount;
                cachedHit.discoverMs = Date.now() - discoverStart;
                return cachedHit;
            }
        }

        const candidates = await discoverPluginUrls();
        const remaining = (!freshPlugin && lastPluginUrl)
            ? candidates.filter(function(u) { return u !== lastPluginUrl; })
            : candidates;

        const concurrency = Math.min(3, remaining.length);
        if (concurrency <= 0) return null;
        const abortController = typeof AbortController === 'function' ? new AbortController() : null;
        const signal = abortController ? abortController.signal : null;
        let nextIndex = 0;
        let found = null;

        async function worker() {
            while (!found && !finished) {
                const idx = nextIndex++;
                if (idx >= remaining.length) return;
                const url = remaining[idx];
                const hit = await probePluginUrl(url, freshPlugin, signal);
                scannedCount++;
                if (hit && !found) {
                    found = hit;
                    if (abortController) {
                        try { abortController.abort(); } catch (_) {}
                    }
                    return;
                }
            }
        }

        const workers = [];
        for (let i = 0; i < concurrency; i++) {
            workers.push(worker());
        }
        await Promise.all(workers);
        if (found) {
            found.scannedCount = scannedCount;
            found.discoverMs = Date.now() - discoverStart;
        }
        return found;
    }

    function extractFingerprintRunner(source) {
        const endpointMatch = source.match(/[A-Za-z_$][\w$]*\(\s*["']([^"']+)["']\s*,\s*\{\s*type\s*:\s*["']POST["']\s*,\s*data\s*:\s*\{\s*visitor_id\s*:/);
        if (!endpointMatch) {
            throw new Error('fingerprint endpoint not found');
        }
        const esModuleRe = /Object\.defineProperty\(\s*([A-Za-z_$][\w$]*)\s*,\s*["']__esModule["']\s*,\s*\{\s*value\s*:\s*(?:!0|true)\s*\}\s*\)\s*,\s*\1\s*\}/g;
        let endMatch;
        let fingerprint = null;
        while ((endMatch = esModuleRe.exec(source)) !== null) {
            const param = endMatch[1];
            const endIdx = endMatch.index + endMatch[0].length;
            const tail = source.slice(endIdx, endIdx + 16);
            if (!/^\s*\)?\s*\(\s*\{\s*\}\s*\)/.test(tail)) continue;
            const prefix = source.slice(0, endMatch.index);
            const escapedParam = param.replace(/\$/g, '\\$');
            const startRe = new RegExp('function\\s*\\(\\s*' + escapedParam + '\\s*\\)\\s*\\{', 'g');
            const starts = [];
            let sm;
            while ((sm = startRe.exec(prefix)) !== null) {
                starts.push(sm.index);
            }
            for (let i = starts.length - 1; i >= 0; i--) {
                const candidate = source.slice(starts[i], endIdx);
                if (candidate.indexOf('visitorId') < 0 || candidate.indexOf('components') < 0) {
                    continue;
                }
                try {
                    const factory = (0, eval)('(' + candidate + ')');
                    if (typeof factory !== 'function') continue;
                    const exportsObj = {};
                    const ret = factory(exportsObj);
                    const instance = (ret && typeof ret.load === 'function') ? ret : exportsObj;
                    if (instance && typeof instance.load === 'function') {
                        fingerprint = instance;
                        break;
                    }
                } catch (_) {}
            }
            if (fingerprint) break;
        }
        if (!fingerprint) {
            throw new Error('fingerprint engine not found');
        }
        return {
            endpoint: endpointMatch[1],
            fingerprint: fingerprint
        };
    }

    try {
        if (!window.location || window.location.origin !== appBaseUrl) {
            return done({ ok: false, phase: 'origin', error: 'unexpected origin' });
        }
        const plugin = await findFingerprintPlugin();
        if (!plugin) {
            return done({ ok: false, phase: 'discover', error: 'fingerprint plugin not found' });
        }
        const collectStart = Date.now();
        const runner = extractFingerprintRunner(plugin.source);
        const agent = await runner.fingerprint.load();
        const fpResult = await agent.get();
        const collectMs = Date.now() - collectStart;
        const data = {};
        Object.keys(fpResult.components || {}).forEach(function(key) {
            data[key] = fpResult.components[key] && fpResult.components[key].value;
        });
        const postStart = Date.now();
        const post = await postForm(runner.endpoint, {
            visitor_id: fpResult.visitorId,
            version: fpResult.version,
            data: JSON.stringify(data)
        });
        return done({
            ok: post && post.ok === true,
            phase: 'post',
            plugin: plugin.url,
            status: post && post.status,
            endpoint: runner.endpoint,
            csrf: post && post.csrf,
            scannedCount: plugin.scannedCount,
            discoverMs: plugin.discoverMs,
            collectMs: collectMs,
            postMs: Date.now() - postStart
        });
    } catch (e) {
        const msg = String(e && e.message ? e.message : e);
        let st = (e && typeof e.status === 'number') ? e.status : null;
        if (st === null) {
            const m = msg.match(/->\s*(\d{3})/);
            st = m ? parseInt(m[1], 10) : null;
        }
        return done({
            ok: false,
            phase: 'exception',
            error: msg.slice(0, 160),
            status: st,
            cfBlocked: Boolean(e && e.cfBlocked === true)
        });
    } finally {
        clearTimeout(guardTimer);
    }
})();
""".trimIndent()
