import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const ROOT = path.resolve(path.dirname(new URL(import.meta.url).pathname), "..");
const EXT_DIR = path.join(ROOT, "composeApp/src/androidMain/assets/lindo_gecko_bridge");

const manifest = JSON.parse(fs.readFileSync(path.join(EXT_DIR, "manifest.json"), "utf8"));
const background = require(path.join(EXT_DIR, "background.js"));
const contentBridge = require(path.join(EXT_DIR, "content-bridge.js"));
const pageObserver = require(path.join(EXT_DIR, "content-page-observer.js"));

function makeFakeHeaders(map) {
  const lower = new Map();
  for (const [k, v] of Object.entries(map || {})) {
    lower.set(k.toLowerCase(), String(v));
  }
  return {
    get(name) {
      return lower.get(String(name).toLowerCase()) ?? null;
    }
  };
}

function makeFakeResponse({ status = 200, body = "", headers = {}, type = "basic", arrayBufferBytes = null }) {
  const ok = status >= 200 && status < 300;
  return {
    status,
    ok,
    type,
    headers: makeFakeHeaders(headers),
    async text() {
      return body;
    },
    async json() {
      return JSON.parse(body || "{}");
    },
    async arrayBuffer() {
      if (arrayBufferBytes) {
        return arrayBufferBytes.buffer.slice(
          arrayBufferBytes.byteOffset,
          arrayBufferBytes.byteOffset + arrayBufferBytes.byteLength
        );
      }
      const enc = new TextEncoder().encode(body);
      return enc.buffer;
    }
  };
}

function makeMockCookieApi(initialCookies = []) {
  const store = initialCookies.map((c) => Object.assign({}, c));
  const getAllQueries = [];
  const removeCalls = [];
  const setCalls = [];

  return {
    store,
    getAllQueries,
    removeCalls,
    setCalls,
    cookies: {
      async getAll(filter) {
        getAllQueries.push(Object.assign({}, filter));
        return store.filter((c) => {
          if (filter.name && c.name !== filter.name) return false;
          if (filter.domain) {
            const cHost = String(c.domain || "").replace(/^\.+/, "").toLowerCase();
            const qHost = String(filter.domain || "").replace(/^\.+/, "").toLowerCase();
            if (cHost !== qHost && !qHost.endsWith("." + cHost) && !cHost.endsWith("." + qHost)) {
              return false;
            }
          }
          return true;
        });
      },
      async remove(details) {
        removeCalls.push(Object.assign({}, details));
        const idx = store.findIndex((c) => {
          if (c.name !== details.name) return false;
          const cTop = c.partitionKey && c.partitionKey.topLevelSite ? c.partitionKey.topLevelSite : null;
          const dTop = details.partitionKey && details.partitionKey.topLevelSite ? details.partitionKey.topLevelSite : null;
          if (cTop !== dTop) return false;
          return true;
        });
        if (idx >= 0) {
          store.splice(idx, 1);
          return details;
        }
        return null;
      },
      async set(details) {
        setCalls.push(Object.assign({}, details));
        store.push({
          name: details.name,
          value: details.value,
          domain: details.domain || "linux.do",
          hostOnly: !details.domain,
          path: details.path || "/",
          secure: details.secure !== false,
          httpOnly: Boolean(details.httpOnly),
          sameSite: details.sameSite || "unspecified",
          storeId: details.storeId || "firefox-default",
          firstPartyDomain: details.firstPartyDomain || "",
          partitionKey: details.partitionKey || undefined
        });
        return details;
      }
    }
  };
}

// =========================================================================
// 1. manifest.json contract
// =========================================================================

test("manifest.json declares MV2 GeckoView built-in WebExtension contract", () => {
  assert.equal(manifest.manifest_version, 2);
  assert.equal(manifest.browser_specific_settings?.gecko?.id, "lindo-gecko-bridge@linux.do");
  assert.equal(manifest.background?.persistent, true);
  assert.deepEqual(manifest.background?.scripts, ["background.js"]);

  const perms = new Set(manifest.permissions || []);
  for (const required of [
    "cookies",
    "proxy",
    "webRequest",
    "webRequestBlocking",
    "nativeMessaging",
    "nativeMessagingFromContent",
    "geckoViewAddons",
    "<all_urls>"
  ]) {
    assert.ok(perms.has(required), `Missing required permission: ${required}`);
  }

  assert.equal(manifest.content_scripts?.length, 2);
  const bridgeCs = manifest.content_scripts.find((c) => c.js.includes("content-bridge.js"));
  const observerCs = manifest.content_scripts.find((c) => c.js.includes("content-page-observer.js"));
  assert.ok(bridgeCs, "content-bridge.js must be registered");
  assert.deepEqual(bridgeCs.matches, ["https://linux.do/__lindo_bridge__*"]);
  assert.equal(bridgeCs.all_frames, false);

  assert.ok(observerCs, "content-page-observer.js must be registered");
  assert.deepEqual(observerCs.matches, ["https://linux.do/*"]);
  assert.deepEqual(observerCs.exclude_matches, ["https://linux.do/__lindo_bridge__*"]);
  assert.equal(observerCs.all_frames, false);
});

// =========================================================================
// 2. background.js: proxy routing (Zero-MITM + NO proxyDNS on HTTP!)
// =========================================================================

test("background.js proxy resolver routes ECH hosts to 127.0.0.1 without proxyDNS and keeps loopback direct", async () => {
  const api = makeMockCookieApi();
  await background.handleCommand(api, { id: "1", cmd: "proxy_update", enabled: false, port: 0 });
  await background.handleCommand(api, { id: "2", cmd: "test_proxy_update", port: 0 });

  assert.deepEqual(background.resolveProxyForUrl("https://linux.do/latest.json"), { type: "direct" });

  const reply = await background.handleCommand(api, {
    id: "3",
    cmd: "proxy_update",
    enabled: true,
    port: 41234
  });
  assert.equal(reply.ok, true);
  assert.equal(reply.port, 41234);

  const linuxDoProxy = background.resolveProxyForUrl("https://linux.do/latest.json");
  assert.deepEqual(linuxDoProxy, { type: "http", host: "127.0.0.1", port: 41234 });
  assert.equal("proxyDNS" in linuxDoProxy, false, "HTTP proxy MUST NOT set proxyDNS (Gecko throws ExtensionError)");

  assert.deepEqual(background.resolveProxyForUrl("https://cdn.ldstatic.com/a.webp"), {
    type: "http",
    host: "127.0.0.1",
    port: 41234
  });
  assert.deepEqual(background.resolveProxyForUrl("https://challenges.cloudflare.com/turnstile/v0/api.js"), {
    type: "http",
    host: "127.0.0.1",
    port: 41234
  });
  assert.deepEqual(background.resolveProxyForUrl("https://mozilla.cloudflare-dns.com/dns-query"), {
    type: "http",
    host: "127.0.0.1",
    port: 41234
  });
  assert.deepEqual(background.resolveProxyForUrl("https://github.com/api"), { type: "direct" });
  assert.deepEqual(background.resolveProxyForUrl("http://127.0.0.1:41234/"), { type: "direct" });
  assert.deepEqual(background.resolveProxyForUrl("http://localhost:8080/"), { type: "direct" });

  // Test proxy port overrides all non-loopback traffic without proxyDNS
  await background.handleCommand(api, { id: "4", cmd: "test_proxy_update", port: 49999 });
  const testProxy = background.resolveProxyForUrl("https://example.com/");
  assert.deepEqual(testProxy, { type: "http", host: "127.0.0.1", port: 49999 });
  assert.equal("proxyDNS" in testProxy, false);

  await background.handleCommand(api, { id: "5", cmd: "test_proxy_update", port: 0 });
  await background.handleCommand(api, { id: "6", cmd: "proxy_update", enabled: false, port: 0 });
});

// =========================================================================
// 3. background.js: cookies (CHIPS partitionKey + clearance isolation)
// =========================================================================

test("background.js cookies_get_all passes partitionKey:{} and serializes CHIPS Partitioned cf_clearance", async () => {
  const api = makeMockCookieApi([
    {
      name: "_t",
      value: "auth-token-123",
      domain: "linux.do",
      hostOnly: true,
      path: "/",
      secure: true,
      httpOnly: true,
      sameSite: "lax",
      storeId: "firefox-default"
    },
    {
      name: "cf_clearance",
      value: "chips-cf-val",
      domain: ".linux.do",
      hostOnly: false,
      path: "/",
      secure: true,
      httpOnly: true,
      sameSite: "no_restriction",
      storeId: "firefox-default",
      partitionKey: { topLevelSite: "https://linux.do" }
    }
  ]);

  const res = await background.handleCommand(api, { id: "c1", cmd: "cookies_get_all", domain: "linux.do" });
  assert.equal(res.ok, true);
  assert.equal(res.cookies.length, 2);
  assert.deepEqual(api.getAllQueries[0].partitionKey, {});
  const cf = res.cookies.find((c) => c.name === "cf_clearance");
  assert.equal(cf.partitionTopLevelSite, "https://linux.do");
  assert.equal(cf.httpOnly, true);
});

test("background.js cookies_purge_clearance deletes ONLY cf_clearance (including CHIPS) and preserves _t/_forum_session/__cf_bm", async () => {
  const api = makeMockCookieApi([
    { name: "_t", value: "tok", domain: "linux.do", path: "/", secure: true, httpOnly: true },
    { name: "_forum_session", value: "sess", domain: "linux.do", path: "/", secure: true, httpOnly: true },
    { name: "__cf_bm", value: "bm", domain: ".linux.do", path: "/", secure: true, httpOnly: true },
    { name: "_cfuvid", value: "uv", domain: ".linux.do", path: "/", secure: true, httpOnly: true },
    {
      name: "cf_clearance",
      value: "stale-val",
      domain: ".linux.do",
      path: "/",
      secure: true,
      httpOnly: true,
      partitionKey: { topLevelSite: "https://linux.do" }
    }
  ]);

  const res = await background.handleCommand(api, {
    id: "p1",
    cmd: "cookies_purge_clearance",
    domain: "linux.do",
    onlyValues: ["stale-val"]
  });
  assert.equal(res.ok, true);
  assert.equal(res.removedCount, 1);
  assert.deepEqual(api.removeCalls[0].partitionKey, { topLevelSite: "https://linux.do" });

  const remainingNames = api.store.map((c) => c.name).sort();
  assert.deepEqual(remainingNames, ["__cf_bm", "_cfuvid", "_forum_session", "_t"]);
});

test("background.js cookies_replace_account preserves Cloudflare trust cookies and replaces session cookies", async () => {
  const api = makeMockCookieApi([
    { name: "_t", value: "old-t", domain: "linux.do", path: "/", secure: true, httpOnly: true },
    { name: "_forum_session", value: "old-s", domain: "linux.do", path: "/", secure: true, httpOnly: true },
    { name: "cf_clearance", value: "keep-cf", domain: ".linux.do", path: "/", secure: true, httpOnly: true },
    { name: "__cf_bm", value: "keep-bm", domain: ".linux.do", path: "/", secure: true, httpOnly: true }
  ]);

  const res = await background.handleCommand(api, {
    id: "r1",
    cmd: "cookies_replace_account",
    hosts: ["linux.do"],
    preserveNames: ["cf_clearance", "__cf_bm", "_cfuvid"],
    newCookies: [
      { url: "https://linux.do/", name: "_t", value: "new-t", httpOnly: true, secure: true, sameSite: "lax" },
      { url: "https://linux.do/", name: "cf_clearance", value: "must-be-ignored", httpOnly: true, secure: true }
    ]
  });
  assert.equal(res.ok, true);
  assert.equal(res.removedCount, 2);
  assert.equal(res.setCount, 1);
  assert.equal(api.store.find((c) => c.name === "_t")?.value, "new-t");
  assert.equal(api.store.find((c) => c.name === "cf_clearance")?.value, "keep-cf");
  assert.equal(api.store.find((c) => c.name === "__cf_bm")?.value, "keep-bm");
});

test("background.js rewriteBridgeHeaders sets HTML + long cache and strips Location/CSP", () => {
  const out = background.rewriteBridgeHeaders([
    { name: "Location", value: "https://linux.do/login" },
    { name: "Content-Security-Policy", value: "default-src 'none'" },
    { name: "Content-Type", value: "text/plain" },
    { name: "Set-Cookie", value: "_forum_session=abc; Path=/" }
  ]);
  const names = out.map((h) => h.name.toLowerCase());
  assert.equal(names.includes("location"), false);
  assert.equal(names.includes("content-security-policy"), false);
  assert.equal(names.includes("set-cookie"), true);
  assert.equal(out.find((h) => h.name === "Content-Type")?.value, "text/html; charset=utf-8");
  assert.equal(out.find((h) => h.name === "Cache-Control")?.value, "private, max-age=31536000");
});

// =========================================================================
// 4. content-bridge.js: origin guard, CSRF, OTP manual redirect, cancel, binary, upload
// =========================================================================

test("content-bridge.js fails fast with origin_lost when not on https://linux.do", async () => {
  const posted = [];
  const bridge = contentBridge.createBridgeRuntime({
    location: { origin: "about:blank", protocol: "about:", href: "about:blank" },
    fetch: async () => {
      throw new Error("should not fetch");
    },
    setTimeout,
    clearTimeout,
    now: () => Date.now(),
    AbortController,
    Blob,
    FormData,
    atob,
    btoa,
    postMessage: (m) => posted.push(m)
  });

  bridge.dispatchMessage({
    cmd: "http_request",
    reqId: "req-origin",
    url: "https://linux.do/latest.json",
    method: "GET"
  });
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(posted.length, 1);
  assert.equal(posted[0].status, 0);
  assert.match(posted[0].body, /\[BRIDGE_DIAG:origin_lost\]/);
});

test("content-bridge.js fetches CSRF once for writes, clears cached CSRF on 403 CSRF error without blind resend", async () => {
  const posted = [];
  const calls = [];
  const bridge = contentBridge.createBridgeRuntime({
    location: { origin: "https://linux.do", protocol: "https:", href: "https://linux.do/__lindo_bridge__" },
    fetch: async (url, opts) => {
      calls.push({ url, opts });
      if (url.includes("/session/csrf.json")) {
        return makeFakeResponse({ status: 200, body: JSON.stringify({ csrf: "tok-fresh-1" }) });
      }
      return makeFakeResponse({
        status: 403,
        body: JSON.stringify({ errors: ["Invalid authenticity token"] }),
        headers: { "cf-ray": "ray-403", server: "cloudflare" }
      });
    },
    setTimeout,
    clearTimeout,
    now: () => Date.now(),
    AbortController,
    Blob,
    FormData,
    atob,
    btoa,
    postMessage: (m) => posted.push(m)
  });

  bridge.dispatchMessage({
    cmd: "http_request",
    reqId: "req-post-1",
    url: "https://linux.do/posts.json",
    method: "POST",
    formBody: "raw=hello",
    csrfOwner: "userA",
    jsHardCapMs: 10000,
    headerTimeoutMs: 5000,
    bodyTimeoutMs: 5000
  });
  await new Promise((r) => setTimeout(r, 30));

  assert.equal(calls.length, 2, "Must fetch CSRF once and POST once (no blind duplicate resend)");
  assert.equal(calls[1].opts.headers["X-CSRF-Token"], "tok-fresh-1");
  assert.equal(calls[1].opts.credentials, "include");

  const csrfMsgs = posted.filter((m) => m.type === "csrf_updated");
  assert.deepEqual(csrfMsgs.map((m) => m.token), ["tok-fresh-1", ""]);

  const httpMsg = posted.find((m) => m.type === "http_result");
  assert.equal(httpMsg.status, 403);
  assert.equal(httpMsg.targetDispatched, true);
  assert.equal(httpMsg.cfRay, "ray-403");
  assert.equal(httpMsg.csrfSource, "fetched");
});

test("content-bridge.js OTP exchange uses redirect:manual and maps opaqueredirect to status 302", async () => {
  const posted = [];
  let otpOpts = null;
  const bridge = contentBridge.createBridgeRuntime({
    location: { origin: "https://linux.do", protocol: "https:", href: "https://linux.do/__lindo_bridge__" },
    fetch: async (url, opts) => {
      if (url.includes("/session/csrf.json")) {
        return makeFakeResponse({ status: 200, body: JSON.stringify({ csrf: "otp-csrf" }) });
      }
      otpOpts = opts;
      return makeFakeResponse({ status: 0, type: "opaqueredirect", headers: { "cf-ray": "ray-otp" } });
    },
    setTimeout,
    clearTimeout,
    now: () => Date.now(),
    AbortController,
    Blob,
    FormData,
    atob,
    btoa,
    postMessage: (m) => posted.push(m)
  });

  bridge.dispatchMessage({
    cmd: "http_request",
    reqId: "req-otp",
    url: "https://linux.do/session/otp/abc123",
    method: "POST",
    csrfOwner: "anon"
  });
  await new Promise((r) => setTimeout(r, 30));

  assert.equal(otpOpts?.redirect, "manual");
  const res = posted.find((m) => m.type === "http_result");
  assert.equal(res?.status, 302);
  assert.equal(res?.cfRay, "ray-otp");
});

test("content-bridge.js binary_fetch encodes bytes to base64 and rejects text/html with 415", async () => {
  const posted = [];
  const sampleBytes = new Uint8Array([137, 80, 78, 71, 13, 10, 26, 10]);
  const bridge = contentBridge.createBridgeRuntime({
    location: { origin: "https://linux.do", protocol: "https:", href: "https://linux.do/__lindo_bridge__" },
    fetch: async (url) => {
      if (url.includes("good.png")) {
        return makeFakeResponse({
          status: 200,
          headers: { "Content-Type": "image/png" },
          arrayBufferBytes: sampleBytes
        });
      }
      return makeFakeResponse({
        status: 200,
        body: "<html>challenge</html>",
        headers: { "Content-Type": "text/html; charset=utf-8" }
      });
    },
    setTimeout,
    clearTimeout,
    now: () => Date.now(),
    AbortController,
    Blob,
    FormData,
    atob,
    btoa,
    postMessage: (m) => posted.push(m)
  });

  bridge.dispatchMessage({
    cmd: "binary_fetch",
    reqId: "bin-ok",
    url: "https://linux.do/uploads/good.png",
    skipRetry: true
  });
  bridge.dispatchMessage({
    cmd: "binary_fetch",
    reqId: "bin-html",
    url: "https://linux.do/uploads/challenge.png",
    skipRetry: true
  });
  await new Promise((r) => setTimeout(r, 30));

  const okRes = posted.find((m) => m.reqId === "bin-ok");
  assert.equal(okRes.status, 200);
  assert.equal(okRes.contentType, "image/png");
  assert.deepEqual(Array.from(Buffer.from(okRes.base64Body, "base64")), Array.from(sampleBytes));

  const htmlRes = posted.find((m) => m.reqId === "bin-html");
  assert.equal(htmlRes.status, 415);
  assert.equal(htmlRes.base64Body, "");
});

test("content-bridge.js chunked upload assembles FormData and posts to /uploads.json", async () => {
  const posted = [];
  let uploadCall = null;
  const bridge = contentBridge.createBridgeRuntime({
    location: { origin: "https://linux.do", protocol: "https:", href: "https://linux.do/__lindo_bridge__" },
    fetch: async (url, opts) => {
      if (url.includes("/session/csrf.json")) {
        return makeFakeResponse({ status: 200, body: JSON.stringify({ csrf: "up-csrf" }) });
      }
      uploadCall = { url, opts };
      return makeFakeResponse({ status: 200, body: JSON.stringify({ url: "/uploads/short-url/xyz.png" }) });
    },
    setTimeout,
    clearTimeout,
    now: () => Date.now(),
    AbortController,
    Blob,
    FormData,
    atob,
    btoa,
    postMessage: (m) => posted.push(m)
  });

  bridge.dispatchMessage({
    cmd: "upload_start",
    reqId: "up-1",
    fileName: "test.txt",
    mimeType: "text/plain",
    hasBrowserSessionCookie: true,
    csrfOwner: "u1"
  });
  bridge.dispatchMessage({
    cmd: "upload_chunk",
    reqId: "up-1",
    base64Chunk: Buffer.from("hello ").toString("base64")
  });
  bridge.dispatchMessage({
    cmd: "upload_chunk",
    reqId: "up-1",
    base64Chunk: Buffer.from("gecko").toString("base64")
  });
  bridge.dispatchMessage({ cmd: "upload_commit", reqId: "up-1" });
  await new Promise((r) => setTimeout(r, 30));

  assert.equal(uploadCall?.url, "https://linux.do/uploads.json");
  assert.equal(uploadCall?.opts?.headers["X-CSRF-Token"], "up-csrf");
  assert.equal(uploadCall?.opts?.headers["Discourse-Logged-In"], "true");
  const uploadedFile = uploadCall?.opts?.body?.get("files[]");
  assert.equal(await uploadedFile.text(), "hello gecko");

  const res = posted.find((m) => m.type === "http_result" && m.reqId === "up-1");
  assert.equal(res?.status, 200);
  assert.equal(res?.targetDispatched, true);
});

// =========================================================================
// 5. content-page-observer.js: verification & login probes (isolated world)
// =========================================================================

test("content-page-observer.js classifies Cloudflare challenge vs forum ready vs login ready", () => {
  const challengeDoc = {
    title: "Just a moment...",
    readyState: "interactive",
    querySelector: (sel) => (sel.includes("#challenge-running") ? {} : null),
    querySelectorAll: () => [],
    getElementById: () => null
  };
  const challengeObs = pageObserver.createPageObserver({
    document: challengeDoc,
    location: { origin: "https://linux.do", pathname: "/" },
    window: {},
    fetch: async () => {
      throw new Error("no fetch");
    },
    setTimeout,
    clearTimeout,
    now: () => Date.now(),
    AbortController
  });
  const verifyChallenge = challengeObs.probeVerify();
  assert.equal(verifyChallenge.state, "challenge");
  assert.equal(verifyChallenge.challenge, true);
  assert.equal(verifyChallenge.forum, false);

  const preloadedEl = {
    textContent: JSON.stringify({
      currentUser: JSON.stringify({ id: 42, username: "alice", name: "Alice" })
    }),
    getAttribute: () => null
  };
  const forumDoc = {
    title: "LINUX DO",
    readyState: "complete",
    querySelector: (sel) => {
      if (sel === 'meta[name="csrf-token"]') return { content: "meta-csrf-42" };
      if (sel.includes("[data-discourse-setup]")) return {};
      return null;
    },
    querySelectorAll: () => [],
    getElementById: (id) => (id === "data-preloaded" ? preloadedEl : null)
  };
  const forumObs = pageObserver.createPageObserver({
    document: forumDoc,
    location: { origin: "https://linux.do", pathname: "/" },
    window: {},
    fetch: async () => {
      throw new Error("no fetch");
    },
    setTimeout,
    clearTimeout,
    now: () => Date.now(),
    AbortController
  });
  const verifyForum = forumObs.probeVerify();
  assert.equal(verifyForum.state, "forum");
  assert.equal(verifyForum.forum, true);

  const loginReady = forumObs.probeLogin("owner1");
  assert.equal(loginReady.state, "ready");
  assert.equal(loginReady.user.username, "alice");
  assert.equal(loginReady.csrf, "meta-csrf-42");

  // Login route always reports login state
  const loginRouteObs = pageObserver.createPageObserver({
    document: forumDoc,
    location: { origin: "https://linux.do", pathname: "/login" },
    window: {},
    fetch: async () => {
      throw new Error("no fetch");
    },
    setTimeout,
    clearTimeout,
    now: () => Date.now(),
    AbortController
  });
  assert.equal(loginRouteObs.probeLogin("owner1").state, "login");
});

test("background.js buildRemoveDetails preserves hasCrossSiteAncestor and retries when remove() returns null", async () => {
  const details = background.buildRemoveDetails({
    name: "cf_clearance",
    domain: ".linux.do",
    path: "/",
    secure: true,
    storeId: "firefox-default",
    firstPartyDomain: "",
    partitionKey: { topLevelSite: "https://linux.do", hasCrossSiteAncestor: false }
  });
  assert.deepEqual(details.partitionKey, {
    topLevelSite: "https://linux.do",
    hasCrossSiteAncestor: false
  });

  // Simulate Gecko returning null when first remove() includes firstPartyDomain, succeeding on retry.
  const calls = [];
  const api = {
    cookies: {
      async getAll() {
        return [
          {
            name: "cf_clearance",
            value: "stale-chips",
            domain: ".linux.do",
            path: "/",
            secure: true,
            storeId: "firefox-default",
            firstPartyDomain: "",
            partitionKey: { topLevelSite: "https://linux.do", hasCrossSiteAncestor: false }
          }
        ];
      },
      async remove(d) {
        calls.push(Object.assign({}, d));
        if ("firstPartyDomain" in d) return null;
        return d;
      }
    }
  };
  const res = await background.handleCommand(api, {
    id: "chips-rm",
    cmd: "cookies_purge_clearance",
    domain: "linux.do"
  });
  assert.equal(res.ok, true);
  assert.equal(res.removedCount, 1);
  assert.equal(calls.length, 2, "Must fall back and retry when first cookies.remove() returns null");
  assert.equal(calls[0].partitionKey.hasCrossSiteAncestor, false);
  assert.deepEqual(calls[1].partitionKey, { topLevelSite: "https://linux.do" });

  // When all remove() attempts return null, removedCount MUST be 0 (never falsely true).
  const nullApi = {
    cookies: {
      async getAll() {
        return [{ name: "cf_clearance", value: "ghost", domain: ".linux.do", path: "/", secure: true }];
      },
      async remove() {
        return null;
      }
    }
  };
  const nullRes = await background.handleCommand(nullApi, {
    id: "chips-null",
    cmd: "cookies_purge_clearance",
    domain: "linux.do"
  });
  assert.equal(nullRes.removedCount, 0);
});

test("content-page-observer.js retries connectNative on cold-start failure/disconnect and stops on pagehide", async () => {
  let connectAttempts = 0;
  const posted = [];
  const listeners = new Map();
  let disconnectCb = null;

  const mockWin = {
    location: { origin: "https://linux.do", pathname: "/", href: "https://linux.do/" },
    addEventListener(ev, fn) {
      listeners.set(ev, fn);
    }
  };
  const mockDoc = {
    title: "LINUX DO",
    readyState: "complete",
    querySelector: (sel) => (sel.includes("[data-discourse-setup]") ? {} : null),
    querySelectorAll: () => [],
    getElementById: () => null
  };

  pageObserver.startObserver({
    window: mockWin,
    document: mockDoc,
    location: mockWin.location,
    fetch: async () => {
      throw new Error("no fetch");
    },
    setTimeout,
    clearTimeout,
    now: () => Date.now(),
    AbortController,
    maxRetries: 5,
    retryDelayMs: 10,
    runtime: {
      connectNative(app) {
        assert.equal(app, "lindo_gecko_page");
        connectAttempts++;
        if (connectAttempts === 1) {
          throw new Error("delegate not ready yet");
        }
        return {
          onMessage: { addListener() {} },
          onDisconnect: {
            addListener(fn) {
              disconnectCb = fn;
            }
          },
          postMessage(msg) {
            posted.push(msg);
          }
        };
      }
    }
  });

  await new Promise((r) => setTimeout(r, 30));
  assert.equal(connectAttempts, 2, "Must retry once after initial connectNative throw");
  assert.equal(posted.length, 1);
  assert.equal(posted[0].type, "page_observer_ready");

  // Simulate disconnect while page is live -> should reconnect
  disconnectCb();
  await new Promise((r) => setTimeout(r, 30));
  assert.equal(connectAttempts, 3, "Must reconnect after disconnect on live document");

  // Simulate pagehide -> disconnect MUST NOT trigger more reconnects
  listeners.get("pagehide")();
  disconnectCb();
  await new Promise((r) => setTimeout(r, 30));
  assert.equal(connectAttempts, 3, "Must not reconnect after pagehide");
});
