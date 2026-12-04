(function () {
  "use strict";

  const BRIDGE_BOOTSTRAP_PREFIX = "https://linux.do/__lindo_bridge__";
  const BRIDGE_HTML =
    '<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="referrer" content="origin"><link rel="icon" href="data:,"><title>Lindo</title></head><body></body></html>';

  const DEFAULT_ECH_HOSTS = [
    "linux.do",
    "ldstatic.com",
    "idcflare.com",
    "challenges.cloudflare.com",
    "mozilla.cloudflare-dns.com",
    "cloudflare-dns.com",
    "doh.sb",
    "dns.adguard-dns.com"
  ];

  const proxyState = {
    enabled: false,
    port: 0,
    hosts: DEFAULT_ECH_HOSTS.slice(),
    testProxyPort: 0
  };

  function normalizeHost(raw) {
    return String(raw || "").trim().replace(/\.+$/, "").toLowerCase();
  }

  function hostMatchesList(host, list) {
    const clean = normalizeHost(host);
    if (!clean) return false;
    for (let i = 0; i < list.length; i++) {
      const rule = normalizeHost(list[i]);
      if (!rule) continue;
      if (clean === rule || clean.endsWith("." + rule)) {
        return true;
      }
    }
    return false;
  }

  function resolveProxyForUrl(rawUrl) {
    let parsed;
    try {
      parsed = new URL(rawUrl);
    } catch (_) {
      return { type: "direct" };
    }
    const host = normalizeHost(parsed.hostname);
    if (!host || host === "localhost" || host === "127.0.0.1" || host === "::1") {
      return { type: "direct" };
    }
    if (proxyState.testProxyPort > 0) {
      // Never set proxyDNS on HTTP proxies (Gecko ProxyChannelFilter throws ExtensionError).
      return { type: "http", host: "127.0.0.1", port: proxyState.testProxyPort };
    }
    if (proxyState.enabled && proxyState.port > 0 && hostMatchesList(host, proxyState.hosts)) {
      // Never set proxyDNS on HTTP proxies (Gecko ProxyChannelFilter throws ExtensionError).
      return { type: "http", host: "127.0.0.1", port: proxyState.port };
    }
    return { type: "direct" };
  }

  function normalizeSameSite(raw) {
    const s = String(raw || "").trim().toLowerCase();
    if (s === "none" || s === "no_restriction") return "no_restriction";
    if (s === "strict") return "strict";
    if (s === "lax") return "lax";
    return "unspecified";
  }

  function cookieRemovalUrl(cookie) {
    const scheme = cookie.secure ? "https" : "http";
    const host = String(cookie.domain || "linux.do").replace(/^\.+/, "") || "linux.do";
    const path = cookie.path && cookie.path.startsWith("/") ? cookie.path : "/";
    return `${scheme}://${host}${path}`;
  }

  function serializeCookie(cookie) {
    return {
      name: String(cookie.name || ""),
      value: String(cookie.value || ""),
      domain: String(cookie.domain || ""),
      hostOnly: Boolean(cookie.hostOnly),
      path: String(cookie.path || "/"),
      secure: Boolean(cookie.secure),
      httpOnly: Boolean(cookie.httpOnly),
      sameSite: String(cookie.sameSite || "unspecified"),
      expirationDate: typeof cookie.expirationDate === "number" ? cookie.expirationDate : null,
      storeId: String(cookie.storeId || "firefox-default"),
      firstPartyDomain: String(cookie.firstPartyDomain || ""),
      partitionTopLevelSite:
        cookie.partitionKey && typeof cookie.partitionKey.topLevelSite === "string"
          ? cookie.partitionKey.topLevelSite
          : null
    };
  }

  function buildRemoveDetails(cookie) {
    const details = {
      url: cookieRemovalUrl(cookie),
      name: cookie.name
    };
    if (cookie.storeId) details.storeId = cookie.storeId;
    if (typeof cookie.firstPartyDomain === "string") details.firstPartyDomain = cookie.firstPartyDomain;
    if (cookie.partitionKey && cookie.partitionKey.topLevelSite) {
      const pk = { topLevelSite: cookie.partitionKey.topLevelSite };
      if (typeof cookie.partitionKey.hasCrossSiteAncestor === "boolean") {
        pk.hasCrossSiteAncestor = cookie.partitionKey.hasCrossSiteAncestor;
      }
      details.partitionKey = pk;
    }
    return details;
  }

  async function queryAllCookies(api, filter) {
    // Always pass partitionKey: {} so Gecko returns BOTH unpartitioned AND CHIPS Partitioned cookies.
    const query = Object.assign({ partitionKey: {} }, filter || {});
    try {
      return await api.cookies.getAll(query);
    } catch (_) {
      // Fallback without partitionKey only if an older runtime rejects it.
      const fallback = Object.assign({}, filter || {});
      delete fallback.partitionKey;
      return await api.cookies.getAll(fallback);
    }
  }

  async function removeCookieSafe(api, cookie) {
    const details = buildRemoveDetails(cookie);
    try {
      const removed = await api.cookies.remove(details);
      if (removed) return true;
    } catch (_) {}
    if (details.partitionKey) {
      try {
        const retryPk = {
          url: details.url,
          name: details.name,
          partitionKey: { topLevelSite: details.partitionKey.topLevelSite }
        };
        if (details.storeId) retryPk.storeId = details.storeId;
        const removedPk = await api.cookies.remove(retryPk);
        if (removedPk) return true;
      } catch (_) {}
    }
    try {
      const retry = { url: details.url, name: details.name };
      if (details.storeId) retry.storeId = details.storeId;
      const removedBare = await api.cookies.remove(retry);
      return Boolean(removedBare);
    } catch (_) {
      return false;
    }
  }

  async function setCookieSafe(api, spec) {
    const details = {
      url: String(spec.url || "https://linux.do/"),
      name: String(spec.name || ""),
      value: String(spec.value || ""),
      path: String(spec.path || "/"),
      secure: spec.secure !== false,
      httpOnly: Boolean(spec.httpOnly),
      sameSite: normalizeSameSite(spec.sameSite)
    };
    if (!details.name) return false;
    if (spec.domain && typeof spec.domain === "string" && spec.domain.trim()) {
      details.domain = spec.domain.trim();
    }
    if (typeof spec.expirationDate === "number" && isFinite(spec.expirationDate)) {
      details.expirationDate = spec.expirationDate;
    }
    if (spec.storeId && typeof spec.storeId === "string") {
      details.storeId = spec.storeId;
    }
    if (spec.firstPartyDomain && typeof spec.firstPartyDomain === "string") {
      details.firstPartyDomain = spec.firstPartyDomain;
    }
    if (spec.partitionTopLevelSite && typeof spec.partitionTopLevelSite === "string") {
      details.partitionKey = { topLevelSite: spec.partitionTopLevelSite };
    }
    const res = await api.cookies.set(details);
    return Boolean(res);
  }

  async function handleCommand(api, msg) {
    const id = msg.id || "";
    const cmd = msg.cmd || "";
    try {
      if (cmd === "ping") {
        return { id, ok: true, pong: true };
      }

      if (cmd === "proxy_update") {
        proxyState.enabled = Boolean(msg.enabled);
        proxyState.port = Number(msg.port) || 0;
        if (Array.isArray(msg.hosts) && msg.hosts.length > 0) {
          proxyState.hosts = msg.hosts.map(normalizeHost).filter(Boolean);
        } else {
          proxyState.hosts = DEFAULT_ECH_HOSTS.slice();
        }
        return {
          id,
          ok: true,
          enabled: proxyState.enabled,
          port: proxyState.port
        };
      }

      if (cmd === "test_proxy_update") {
        proxyState.testProxyPort = Number(msg.port) || 0;
        return { id, ok: true, testProxyPort: proxyState.testProxyPort };
      }

      if (cmd === "cookies_get_all") {
        const domain = String(msg.domain || "linux.do");
        const list = await queryAllCookies(api, { domain });
        return {
          id,
          ok: true,
          cookies: list.map(serializeCookie)
        };
      }

      if (cmd === "cookies_set") {
        const ok = await setCookieSafe(api, msg);
        return { id, ok };
      }

      if (cmd === "cookies_remove_names") {
        const domains = Array.isArray(msg.domains) && msg.domains.length > 0 ? msg.domains : ["linux.do"];
        const targetNames = new Set(Array.isArray(msg.names) ? msg.names : []);
        const preserve = new Set(Array.isArray(msg.preserveNames) ? msg.preserveNames : []);
        let removedCount = 0;
        for (const domain of domains) {
          const list = await queryAllCookies(api, { domain });
          for (const c of list) {
            if (preserve.has(c.name)) continue;
            if (targetNames.size > 0 && !targetNames.has(c.name)) continue;
            if (await removeCookieSafe(api, c)) removedCount++;
          }
        }
        return { id, ok: true, removedCount };
      }

      if (cmd === "cookies_purge_clearance") {
        const domain = String(msg.domain || "linux.do");
        const onlyValues = Array.isArray(msg.onlyValues) && msg.onlyValues.length > 0
          ? new Set(msg.onlyValues.map(String))
          : null;
        const list = await queryAllCookies(api, { domain, name: "cf_clearance" });
        let removedCount = 0;
        for (const c of list) {
          if (c.name !== "cf_clearance") continue;
          if (onlyValues && !onlyValues.has(String(c.value || ""))) continue;
          if (await removeCookieSafe(api, c)) removedCount++;
        }
        return { id, ok: true, removedCount };
      }

      if (cmd === "cookies_replace_account") {
        const hosts = Array.isArray(msg.hosts) && msg.hosts.length > 0
          ? msg.hosts
          : ["linux.do", "connect.linux.do", "credit.linux.do", "cdk.linux.do", "hub.linux.do", "lottery.linux.do"];
        const preserve = new Set(
          Array.isArray(msg.preserveNames) && msg.preserveNames.length > 0
            ? msg.preserveNames
            : ["cf_clearance", "__cf_bm", "_cfuvid"]
        );
        let removedCount = 0;
        for (const host of hosts) {
          const list = await queryAllCookies(api, { domain: host });
          for (const c of list) {
            if (preserve.has(c.name)) continue;
            if (await removeCookieSafe(api, c)) removedCount++;
          }
        }
        const newCookies = Array.isArray(msg.newCookies) ? msg.newCookies : [];
        let setCount = 0;
        for (const spec of newCookies) {
          if (spec && spec.name && !preserve.has(spec.name)) {
            if (await setCookieSafe(api, spec)) setCount++;
          }
        }
        return { id, ok: true, removedCount, setCount };
      }

      return { id, ok: false, error: "unknown_cmd:" + cmd };
    } catch (err) {
      return {
        id,
        ok: false,
        error: (err && err.message) ? String(err.message) : String(err || "error")
      };
    }
  }

  function extractHeader(headers, targetLower) {
    if (!Array.isArray(headers)) return "";
    for (let i = 0; i < headers.length; i++) {
      const h = headers[i];
      if (h && typeof h.name === "string" && h.name.toLowerCase() === targetLower) {
        return String(h.value || "");
      }
    }
    return "";
  }

  function rewriteBridgeHeaders(responseHeaders) {
    const kept = [];
    const strip = new Set([
      "content-type",
      "cache-control",
      "content-security-policy",
      "content-security-policy-report-only",
      "content-disposition",
      "refresh",
      "location",
      "pragma",
      "expires"
    ]);
    if (Array.isArray(responseHeaders)) {
      for (let i = 0; i < responseHeaders.length; i++) {
        const h = responseHeaders[i];
        if (!h || typeof h.name !== "string") continue;
        if (!strip.has(h.name.toLowerCase())) {
          kept.push(h);
        }
      }
    }
    kept.push({ name: "Content-Type", value: "text/html; charset=utf-8" });
    kept.push({ name: "Cache-Control", value: "private, max-age=31536000" });
    return kept;
  }

  function startRuntime(api) {
    let nativePort = null;
    let reconnectTimer = null;

    function postToNative(payload) {
      if (!nativePort) return;
      try {
        nativePort.postMessage(payload);
      } catch (_) {}
    }

    function connectNative() {
      if (reconnectTimer) {
        clearTimeout(reconnectTimer);
        reconnectTimer = null;
      }
      try {
        nativePort = api.runtime.connectNative("lindo_gecko_bg");
      } catch (_) {
        nativePort = null;
        reconnectTimer = setTimeout(connectNative, 500);
        return;
      }

      nativePort.onMessage.addListener(async (msg) => {
        if (!msg || typeof msg !== "object") return;
        const reply = await handleCommand(api, msg);
        postToNative(Object.assign({ type: "cmd_reply" }, reply));
      });

      nativePort.onDisconnect.addListener(() => {
        nativePort = null;
        reconnectTimer = setTimeout(connectNative, 500);
      });

      postToNative({ type: "bg_ready" });
    }

    if (api.proxy && api.proxy.onRequest) {
      api.proxy.onRequest.addListener(
        (details) => resolveProxyForUrl(details && details.url ? details.url : ""),
        { urls: ["<all_urls>"] }
      );
    }

    if (api.webRequest && api.webRequest.onBeforeRequest) {
      api.webRequest.onBeforeRequest.addListener(
        (details) => {
          if (!details || !details.url || !details.url.startsWith(BRIDGE_BOOTSTRAP_PREFIX)) {
            return {};
          }
          try {
            if (typeof api.webRequest.filterResponseData === "function") {
              const filter = api.webRequest.filterResponseData(details.requestId);
              const encoder = new TextEncoder();
              const encoded = encoder.encode(BRIDGE_HTML);
              filter.ondata = () => {
                // Discard upstream HTML/challenge bytes so hidden bridge never executes site scripts.
              };
              filter.onstop = () => {
                try {
                  filter.write(encoded);
                } catch (_) {}
                try {
                  filter.close();
                } catch (_) {}
              };
              filter.onerror = () => {
                try {
                  filter.disconnect();
                } catch (_) {}
              };
            }
          } catch (_) {}
          return {};
        },
        { urls: ["https://linux.do/__lindo_bridge__*"], types: ["main_frame"] },
        ["blocking"]
      );
    }

    if (api.webRequest && api.webRequest.onHeadersReceived) {
      api.webRequest.onHeadersReceived.addListener(
        (details) => {
          if (!details || !details.url) return {};
          if (details.url.startsWith(BRIDGE_BOOTSTRAP_PREFIX)) {
            return { responseHeaders: rewriteBridgeHeaders(details.responseHeaders) };
          }
          const cfMitigated = extractHeader(details.responseHeaders, "cf-mitigated");
          const cfRay = extractHeader(details.responseHeaders, "cf-ray");
          postToNative({
            type: "main_frame_http",
            url: details.url,
            statusCode: Number(details.statusCode) || 0,
            cfMitigated: cfMitigated,
            cfRay: cfRay
          });
          return {};
        },
        { urls: ["https://linux.do/*"], types: ["main_frame"] },
        ["blocking", "responseHeaders"]
      );
    }

    connectNative();
  }

  if (typeof browser !== "undefined" && browser.runtime && browser.runtime.connectNative) {
    startRuntime(browser);
  }

  if (typeof module !== "undefined" && module.exports) {
    module.exports = {
      BRIDGE_BOOTSTRAP_PREFIX,
      BRIDGE_HTML,
      DEFAULT_ECH_HOSTS,
      proxyState,
      hostMatchesList,
      resolveProxyForUrl,
      normalizeSameSite,
      cookieRemovalUrl,
      serializeCookie,
      buildRemoveDetails,
      rewriteBridgeHeaders,
      handleCommand,
      startRuntime
    };
  }
})();
