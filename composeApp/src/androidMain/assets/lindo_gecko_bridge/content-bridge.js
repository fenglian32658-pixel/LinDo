(function () {
  "use strict";

  function createBridgeRuntime(env) {
    const loc = env.location;
    const fetchFn = env.fetch;
    const setTimer = env.setTimeout;
    const clearTimer = env.clearTimeout;
    const nowFn = env.now;
    const AbortCtrl = env.AbortController;
    const BlobCtor = env.Blob;
    const FormDataCtor = env.FormData;
    const atobFn = env.atob;
    const btoaFn = env.btoa;
    const postMessage = env.postMessage;

    const activeControllers = new Map();
    const uploadBuffers = new Map();

    let cachedCsrf = null;
    let csrfCookieOwner = "";
    let csrfInFlightPromise = null;
    let csrfCooldownUntil = 0;

    function clearCsrfState() {
      cachedCsrf = null;
      csrfInFlightPromise = null;
      csrfCooldownUntil = 0;
    }

    function cancelRequest(reqId) {
      const fn = activeControllers.get(reqId);
      if (fn) {
        activeControllers.delete(reqId);
        try {
          fn();
        } catch (_) {}
      }
      uploadBuffers.delete(reqId);
    }

    function decodeBase64ToBytes(b64) {
      const binStr = atobFn(b64);
      const len = binStr.length;
      const bytes = new Uint8Array(len);
      for (let i = 0; i < len; i++) {
        bytes[i] = binStr.charCodeAt(i);
      }
      return bytes;
    }

    function encodeBytesToBase64(bytes) {
      const chunkSize = 0x6000;
      const parts = [];
      for (let i = 0; i < bytes.length; i += chunkSize) {
        parts.push(String.fromCharCode.apply(null, bytes.subarray(i, i + chunkSize)));
      }
      return btoaFn(parts.join(""));
    }

    async function handleHttpRequest(cfg) {
      const reqId = String(cfg.reqId || "");
      const method = String(cfg.method || "GET").toUpperCase();
      const isRead = method === "GET" || method === "HEAD";
      const jsStartMs = nowFn();
      let bridgePhase = "init";
      let targetDispatched = false;
      let cancelledByKotlin = false;
      let reported = false;
      let currentAttemptCtrl = null;
      let timedOutByJs = false;
      let hardCapFired = false;

      function reportHttp(
        status,
        body,
        cfMitigated,
        retryAfter,
        loggedOutHeader,
        cfRay,
        serverHdr,
        csrfSource,
        responseSource
      ) {
        if (cancelledByKotlin || reported) return;
        reported = true;
        postMessage({
          type: "http_result",
          reqId,
          status: Number(status) || 0,
          body: body || "",
          cfMitigated: cfMitigated || "",
          retryAfter: retryAfter || "",
          loggedOutHeader: loggedOutHeader || "",
          cfRay: cfRay || "",
          server: serverHdr || "",
          csrfSource: csrfSource || "",
          responseSource: responseSource || "local",
          targetDispatched: Boolean(targetDispatched)
        });
      }

      if (!loc || loc.origin !== "https://linux.do" || loc.protocol !== "https:") {
        const badHref = loc && loc.href ? String(loc.href).slice(0, 80) : "no_location";
        reportHttp(
          0,
          "[BRIDGE_DIAG:origin_lost] phase=origin_check jsMs=0 err=OriginMismatch:" + badHref,
          "",
          "",
          "",
          "",
          "",
          "",
          "local"
        );
        return;
      }

      activeControllers.set(reqId, () => {
        cancelledByKotlin = true;
        if (currentAttemptCtrl) {
          try {
            currentAttemptCtrl.abort();
          } catch (_) {}
        }
      });

      const jsHardCapMs = Number(cfg.jsHardCapMs) || 22500;
      const hardCapTimer = setTimer(() => {
        if (reported || cancelledByKotlin) return;
        hardCapFired = true;
        timedOutByJs = true;
        if (currentAttemptCtrl) {
          try {
            currentAttemptCtrl.abort();
          } catch (_) {}
        }
        const capTag = bridgePhase.indexOf("csrf") === 0 ? "csrf_timeout" : "js_timeout";
        reportHttp(
          0,
          "[BRIDGE_DIAG:" +
            capTag +
            "] phase=" +
            bridgePhase +
            " jsMs=" +
            (nowFn() - jsStartMs) +
            " err=HardCapTimeout:" +
            jsHardCapMs +
            "ms",
          "",
          "",
          "",
          "",
          "",
          "",
          "local"
        );
      }, jsHardCapMs);

      function remainingHardCapMs() {
        return Math.max(250, jsHardCapMs - (nowFn() - jsStartMs));
      }

      async function fetchTextWithTimeout(inputUrl, baseOpts, headerTimeoutMs, bodyTimeoutMs, phaseTag) {
        if (cancelledByKotlin || hardCapFired) throw new Error("Cancelled");
        bridgePhase = phaseTag || "http_fetch";
        timedOutByJs = false;
        const attemptCtrl = new AbortCtrl();
        currentAttemptCtrl = attemptCtrl;
        const effHeaderMs = Math.min(Number(headerTimeoutMs) || 10000, remainingHardCapMs());
        let stageTimer = setTimer(() => {
          timedOutByJs = true;
          try {
            attemptCtrl.abort();
          } catch (_) {}
        }, effHeaderMs);
        try {
          if (phaseTag === "http_fetch" || phaseTag === "csrf_retry_fetch") {
            targetDispatched = true;
          }
          const r = await fetchFn(inputUrl, Object.assign({}, baseOpts, { signal: attemptCtrl.signal }));
          clearTimer(stageTimer);
          bridgePhase = (phaseTag || "http_fetch") + "_body";
          const effBodyMs = Math.min(Number(bodyTimeoutMs) || Number(headerTimeoutMs) || 10000, remainingHardCapMs());
          stageTimer = setTimer(() => {
            timedOutByJs = true;
            try {
              attemptCtrl.abort();
            } catch (_) {}
          }, effBodyMs);
          const bodyText = await r.text();
          return { resp: r, text: bodyText };
        } finally {
          clearTimer(stageTimer);
          if (currentAttemptCtrl === attemptCtrl) {
            currentAttemptCtrl = null;
          }
        }
      }

      try {
        const targetUrl = String(cfg.url || "");
        const hdrs = Object.assign({}, cfg.headers || {});
        if (!hdrs["Accept"] && !hdrs["accept"]) {
          hdrs["Accept"] = "application/json, text/javascript, */*; q=0.01";
        }
        if (!hdrs["X-Requested-With"] && !hdrs["x-requested-with"]) {
          hdrs["X-Requested-With"] = "XMLHttpRequest";
        }

        const currentOwner = String(cfg.csrfOwner || "");
        const hadPriorOwner = typeof csrfCookieOwner === "string" && csrfCookieOwner.length > 0;
        const ownerChanged = hadPriorOwner && csrfCookieOwner !== currentOwner;
        if (csrfCookieOwner !== currentOwner) {
          if (ownerChanged) {
            cachedCsrf = null;
            csrfInFlightPromise = null;
          }
          csrfCookieOwner = currentOwner;
        }
        const kotlinCsrf = String(cfg.kotlinCsrf || "");
        if (!kotlinCsrf) {
          if (ownerChanged) {
            cachedCsrf = null;
          }
        } else if (!ownerChanged) {
          cachedCsrf = kotlinCsrf;
        }

        const isOtpExchange = targetUrl.indexOf("/session/otp/") !== -1;
        const isBgReq = Boolean(hdrs["Discourse-Background"] || hdrs["discourse-background"]);
        const isApiKeyRevoke =
          targetUrl.indexOf("/user-api-key/revoke") !== -1 &&
          Boolean(hdrs["User-Api-Key"] || hdrs["user-api-key"]);

        let csrfLastStatus = 0;
        let csrfLastBody = "";
        let csrfLastMitigated = "";
        let csrfLastRetryAfter = "";
        let csrfLastCfRay = "";
        let csrfLastServer = "";
        let csrfLastErr = "";
        let csrfTimedOut = false;
        let csrfSource = cachedCsrf && String(cachedCsrf).length > 0 ? "cached" : "none";

        async function refreshCsrfToken(force) {
          if (!force && cachedCsrf) {
            return cachedCsrf;
          }
          if (
            !force &&
            ((cfg.csrfInCooldown && !isOtpExchange) ||
              (isBgReq && csrfCooldownUntil && nowFn() < csrfCooldownUntil && !isOtpExchange))
          ) {
            csrfLastErr = "CsrfCooldownActive";
            return null;
          }
          if (csrfInFlightPromise) {
            try {
              const shared = await csrfInFlightPromise;
              if (shared) return shared;
            } catch (_) {}
          }
          const maxAttempts = Math.max(1, Number(cfg.csrfMaxAttempts) || 1);
          csrfInFlightPromise = (async () => {
            for (let attempt = 0; attempt < maxAttempts; attempt++) {
              if (cancelledByKotlin || hardCapFired || remainingHardCapMs() < 600) break;
              try {
                const csrfOpts = {
                  headers: {
                    Accept: "application/json, text/javascript, */*; q=0.01",
                    "X-Requested-With": "XMLHttpRequest"
                  },
                  credentials: "include",
                  cache: "no-store",
                  referrer: "https://linux.do/",
                  referrerPolicy: "strict-origin-when-cross-origin"
                };
                const csrfOut = await fetchTextWithTimeout(
                  "https://linux.do/session/csrf.json",
                  csrfOpts,
                  cfg.csrfHeaderTimeoutMs || 3500,
                  cfg.csrfBodyTimeoutMs || 2500,
                  "csrf_fetch"
                );
                const csrfResp = csrfOut.resp;
                csrfLastStatus = csrfResp.status || 0;
                csrfLastMitigated = (csrfResp.headers && csrfResp.headers.get("cf-mitigated")) || "";
                csrfLastRetryAfter = (csrfResp.headers && csrfResp.headers.get("Retry-After")) || "";
                csrfLastCfRay = (csrfResp.headers && csrfResp.headers.get("cf-ray")) || "";
                csrfLastServer = (csrfResp.headers && csrfResp.headers.get("server")) || "";
                if (csrfResp.ok && !csrfLastMitigated) {
                  const csrfData = JSON.parse(csrfOut.text || "{}");
                  if (csrfData && csrfData.csrf) {
                    cachedCsrf = csrfData.csrf;
                    csrfCooldownUntil = 0;
                    postMessage({ type: "csrf_updated", token: csrfData.csrf });
                    return csrfData.csrf;
                  }
                } else {
                  csrfLastBody = csrfOut.text || "";
                  const isCfChallengeResp =
                    (csrfLastMitigated && csrfLastMitigated.toLowerCase().indexOf("challenge") !== -1) ||
                    /<title>\s*(Just a moment|请稍候|Attention Required|Security Check)/i.test(csrfLastBody);
                  if (
                    !isCfChallengeResp &&
                    (csrfResp.status === 429 || csrfResp.status === 403 || csrfResp.status === 503)
                  ) {
                    csrfCooldownUntil = nowFn() + 30000;
                  }
                  if (
                    csrfLastMitigated ||
                    isCfChallengeResp ||
                    csrfResp.status === 429 ||
                    csrfResp.status === 401 ||
                    csrfResp.status === 403 ||
                    csrfResp.status === 503
                  ) {
                    break;
                  }
                }
              } catch (csrfErr) {
                csrfTimedOut = timedOutByJs;
                csrfLastErr =
                  ((csrfErr && csrfErr.name) ? csrfErr.name : "Error") +
                  ": " +
                  ((csrfErr && csrfErr.message) ? csrfErr.message : String(csrfErr || ""));
              }
              if (attempt + 1 < maxAttempts && !cancelledByKotlin && !hardCapFired) {
                await new Promise((r) => setTimer(r, 200));
              }
            }
            return null;
          })();
          try {
            return await csrfInFlightPromise;
          } finally {
            csrfInFlightPromise = null;
          }
        }

        const isMessageBusPoll =
          targetUrl.indexOf("/message-bus/") !== -1 && targetUrl.indexOf("/poll") !== -1;
        if (!isRead && !isApiKeyRevoke) {
          const preToken = isOtpExchange ? null : cachedCsrf;
          const token = preToken || (isMessageBusPoll ? null : await refreshCsrfToken(isOtpExchange));
          csrfSource = preToken ? "cached" : token ? "fetched" : "none";
          if (!token && !isMessageBusPoll) {
            if (csrfLastStatus > 0) {
              const body =
                csrfLastBody || JSON.stringify({ errors: [cfg.csrfFallbackErr || "CSRF token unavailable"] });
              reportHttp(
                csrfLastStatus,
                body,
                csrfLastMitigated,
                csrfLastRetryAfter,
                "",
                csrfLastCfRay,
                csrfLastServer,
                csrfSource,
                "csrf"
              );
            } else {
              const csrfTag =
                csrfLastErr === "CsrfCooldownActive"
                  ? "csrf_cooldown"
                  : csrfTimedOut
                  ? "csrf_timeout"
                  : csrfLastErr
                  ? "csrf_net_err"
                  : "csrf_failed";
              reportHttp(
                0,
                "[BRIDGE_DIAG:" +
                  csrfTag +
                  "] phase=csrf_fetch jsMs=" +
                  (nowFn() - jsStartMs) +
                  (csrfLastErr ? " err=" + csrfLastErr : ""),
                csrfLastMitigated,
                csrfLastRetryAfter,
                "",
                csrfLastCfRay,
                csrfLastServer,
                csrfSource,
                "local"
              );
            }
            return;
          }
          if (token) {
            hdrs["X-CSRF-Token"] = token;
          }
        }

        const bodyStr = String(cfg.formBody || "");
        const hasBody = !isRead && (bodyStr.length > 0 || method === "POST");
        if (hasBody) {
          hdrs["Content-Type"] = "application/x-www-form-urlencoded; charset=UTF-8";
        }
        const targetReferer = String(cfg.referer || "https://linux.do/");
        const baseOpts = {
          method,
          headers: Object.assign({}, hdrs),
          credentials: "include",
          cache: isRead ? "no-store" : "default",
          referrer: targetReferer,
          referrerPolicy: "strict-origin-when-cross-origin"
        };
        if (hasBody) {
          baseOpts.body = bodyStr;
        }
        if (isOtpExchange) {
          baseOpts.redirect = "manual";
        }

        const out = await fetchTextWithTimeout(
          targetUrl,
          baseOpts,
          cfg.headerTimeoutMs,
          cfg.bodyTimeoutMs,
          "http_fetch"
        );
        const resp = out.resp;
        const text = out.text;
        const cfMitigated = (resp && resp.headers && resp.headers.get("cf-mitigated")) || "";
        const cfRay = (resp && resp.headers && resp.headers.get("cf-ray")) || "";
        const serverHdr = (resp && resp.headers && resp.headers.get("server")) || "";
        if (
          !isRead &&
          !isOtpExchange &&
          !cfMitigated &&
          (resp.status === 403 || resp.status === 422) &&
          /csrf|invalid authenticity token|bad csrf/i.test(text) &&
          remainingHardCapMs() >= 2500
        ) {
          cachedCsrf = null;
          postMessage({ type: "csrf_updated", token: "" });
        }
        const loggedOutHeader = (resp && resp.headers && resp.headers.get("discourse-logged-out")) || "";
        if (isOtpExchange && resp && resp.type === "opaqueredirect") {
          reportHttp(302, "", "", "", "", cfRay, serverHdr, csrfSource, "target");
          return;
        }
        reportHttp(
          resp.status,
          text,
          cfMitigated,
          resp && resp.headers ? resp.headers.get("Retry-After") : "",
          loggedOutHeader,
          cfRay,
          serverHdr,
          csrfSource,
          "target"
        );
      } catch (err) {
        const errName = err && err.name ? String(err.name) : "Error";
        const errMsg = err && err.message ? String(err.message) : String(err || "");
        const diagTag = cancelledByKotlin
          ? "kotlin_cancelled"
          : timedOutByJs || hardCapFired
          ? bridgePhase.indexOf("csrf") === 0
            ? "csrf_timeout"
            : "js_timeout"
          : bridgePhase.indexOf("csrf") === 0
          ? "csrf_net_err"
          : "js_fetch_err";
        reportHttp(
          0,
          "[BRIDGE_DIAG:" +
            diagTag +
            "] phase=" +
            bridgePhase +
            " jsMs=" +
            (nowFn() - jsStartMs) +
            " err=" +
            errName +
            ": " +
            errMsg,
          "",
          "",
          "",
          "",
          "",
          "",
          "local"
        );
      } finally {
        clearTimer(hardCapTimer);
        activeControllers.delete(reqId);
      }
    }

    async function handleBinaryFetch(cfg) {
      const reqId = String(cfg.reqId || "");
      const targetUrl = String(cfg.url || "");
      const forceCache = Boolean(cfg.forceCache);
      const skipRetry = Boolean(cfg.skipRetry);
      const maxBytes = Number(cfg.maxBytes) || 15 * 1024 * 1024;
      let cancelled = false;
      let activeCtrl = null;

      activeControllers.set(reqId, () => {
        cancelled = true;
        if (activeCtrl) {
          try {
            activeCtrl.abort();
          } catch (_) {}
        }
      });

      function reportBin(status, contentType, base64Body) {
        if (cancelled) return;
        postMessage({
          type: "binary_result",
          reqId,
          status: Number(status) || 0,
          contentType: contentType || "",
          base64Body: base64Body || ""
        });
      }

      try {
        let isSameOrigin = true;
        try {
          isSameOrigin = new URL(targetUrl, loc.origin).origin === loc.origin;
        } catch (_) {}
        const maxAttempts = skipRetry ? 1 : 2;
        const cacheMode = forceCache ? "force-cache" : "default";
        let resp = null;
        let ct = "image/png";
        let buf = null;

        for (let attempt = 0; attempt < maxAttempts; attempt++) {
          if (cancelled) return;
          const attemptCtrl = new AbortCtrl();
          activeCtrl = attemptCtrl;
          const attemptTimer = setTimer(() => {
            try {
              attemptCtrl.abort();
            } catch (_) {}
          }, 8500);
          try {
            const binOpts = {
              method: "GET",
              credentials: isSameOrigin ? "same-origin" : "omit",
              cache: cacheMode,
              referrerPolicy: "strict-origin-when-cross-origin",
              signal: attemptCtrl.signal
            };
            if (isSameOrigin && loc.origin === "https://linux.do") {
              binOpts.referrer = "https://linux.do/";
            }
            resp = await fetchFn(targetUrl, binOpts);
            if (!resp) continue;
            if (!resp.ok) {
              if (resp.status !== 502 && resp.status !== 503 && resp.status !== 504) {
                reportBin(resp.status, "", "");
                return;
              }
              continue;
            }
            ct = ((resp.headers && resp.headers.get("Content-Type")) || "image/png").toLowerCase();
            if (ct.indexOf("text/html") !== -1) {
              const htmlFailStatus = resp.status >= 400 ? resp.status : 415;
              reportBin(htmlFailStatus, ct, "");
              return;
            }
            const clHeader = parseInt((resp.headers && resp.headers.get("Content-Length")) || "0", 10);
            if (!isNaN(clHeader) && clHeader > maxBytes) {
              reportBin(-2, ct, "");
              return;
            }
            buf = await resp.arrayBuffer();
            break;
          } catch (e) {
            buf = null;
            if (cancelled || attempt + 1 >= maxAttempts) throw e;
          } finally {
            clearTimer(attemptTimer);
            if (activeCtrl === attemptCtrl) activeCtrl = null;
          }
          await new Promise((r) => setTimer(r, 200));
        }

        if (!resp || !resp.ok || !buf) {
          reportBin(resp ? resp.status : 0, "", "");
          return;
        }
        if (buf.byteLength > maxBytes) {
          reportBin(-2, ct, "");
          return;
        }
        const b64 = encodeBytesToBase64(new Uint8Array(buf));
        reportBin(resp.status, ct, b64);
      } catch (_) {
        reportBin(0, "", "");
      } finally {
        activeControllers.delete(reqId);
      }
    }

    function handleUploadStart(msg) {
      const reqId = String(msg.reqId || "");
      if (!reqId) return;
      uploadBuffers.set(reqId, {
        fileName: String(msg.fileName || "upload.bin"),
        mimeType: String(msg.mimeType || "application/octet-stream"),
        hasBrowserSessionCookie: Boolean(msg.hasBrowserSessionCookie),
        csrfOwner: String(msg.csrfOwner || ""),
        kotlinCsrf: String(msg.kotlinCsrf || ""),
        chunks: []
      });
    }

    function handleUploadChunk(msg) {
      const reqId = String(msg.reqId || "");
      const state = uploadBuffers.get(reqId);
      if (!state || typeof msg.base64Chunk !== "string") return;
      state.chunks.push(decodeBase64ToBytes(msg.base64Chunk));
    }

    async function handleUploadCommit(msg) {
      const reqId = String(msg.reqId || "");
      const state = uploadBuffers.get(reqId);
      uploadBuffers.delete(reqId);
      let cancelledByKotlin = false;
      const controller = new AbortCtrl();

      function reportUpload(status, body, cfMitigated, retryAfter, responseSource, targetDispatched) {
        if (cancelledByKotlin) return;
        postMessage({
          type: "http_result",
          reqId,
          status: Number(status) || 0,
          body: body || "",
          cfMitigated: cfMitigated || "",
          retryAfter: retryAfter || "",
          loggedOutHeader: "",
          cfRay: "",
          server: "",
          csrfSource: "",
          responseSource: responseSource || "target",
          targetDispatched: Boolean(targetDispatched)
        });
      }

      if (!state) {
        reportUpload(0, "[BRIDGE_DIAG:upload_missing_state]", "", "", "local", false);
        return;
      }

      activeControllers.set(reqId, () => {
        cancelledByKotlin = true;
        try {
          controller.abort();
        } catch (_) {}
      });

      const timer = setTimer(() => {
        try {
          controller.abort();
        } catch (_) {}
      }, 90000);

      try {
        let ownerChanged = false;
        if (csrfCookieOwner !== state.csrfOwner) {
          ownerChanged = Boolean(csrfCookieOwner);
          cachedCsrf = null;
          csrfInFlightPromise = null;
          csrfCookieOwner = state.csrfOwner;
        }
        if (!state.kotlinCsrf) {
          if (ownerChanged) cachedCsrf = null;
        } else if (!ownerChanged) {
          cachedCsrf = state.kotlinCsrf;
        }

        let csrf = cachedCsrf;
        if (!csrf) {
          const csrfResp = await fetchFn("https://linux.do/session/csrf.json", {
            headers: {
              Accept: "application/json, text/javascript, */*; q=0.01",
              "X-Requested-With": "XMLHttpRequest"
            },
            credentials: "include",
            cache: "no-store",
            referrer: "https://linux.do/",
            referrerPolicy: "strict-origin-when-cross-origin",
            signal: controller.signal
          });
          const csrfMit = (csrfResp.headers && csrfResp.headers.get("cf-mitigated")) || "";
          const csrfRetry = (csrfResp.headers && csrfResp.headers.get("Retry-After")) || "";
          if (csrfResp.ok && !csrfMit) {
            const data = await csrfResp.json();
            if (data && data.csrf) {
              csrf = data.csrf;
              cachedCsrf = csrf;
              postMessage({ type: "csrf_updated", token: csrf });
            }
          } else {
            const errBody = await csrfResp.text();
            reportUpload(csrfResp.status || 0, errBody, csrfMit, csrfRetry, "csrf", false);
            return;
          }
        }
        if (!csrf) {
          reportUpload(0, "[BRIDGE_DIAG:csrf_failed]", "", "", "local", false);
          return;
        }

        const hdrs = {
          Accept: "application/json, text/javascript, */*; q=0.01",
          "X-Requested-With": "XMLHttpRequest",
          "Discourse-Present": "true",
          "X-CSRF-Token": csrf
        };
        if (state.hasBrowserSessionCookie) {
          hdrs["Discourse-Logged-In"] = "true";
        }
        const blob = new BlobCtor(state.chunks, { type: state.mimeType });
        const fd = new FormDataCtor();
        fd.append("type", "composer");
        fd.append("synchronous", "true");
        fd.append("files[]", blob, state.fileName);

        const resp = await fetchFn("https://linux.do/uploads.json", {
          method: "POST",
          headers: hdrs,
          body: fd,
          credentials: "include",
          referrer: "https://linux.do/",
          referrerPolicy: "strict-origin-when-cross-origin",
          signal: controller.signal
        });
        const text = await resp.text();
        const cfMitigated = (resp.headers && resp.headers.get("cf-mitigated")) || "";
        if (
          !cfMitigated &&
          (resp.status === 403 || resp.status === 422) &&
          /csrf|invalid authenticity token|bad csrf/i.test(text)
        ) {
          cachedCsrf = null;
          postMessage({ type: "csrf_updated", token: "" });
        }
        reportUpload(
          resp.status,
          text,
          cfMitigated,
          resp.headers ? resp.headers.get("Retry-After") : "",
          "target",
          true
        );
      } catch (err) {
        const msgText = err && err.message ? String(err.message) : String(err || "");
        reportUpload(0, "[BRIDGE_DIAG:upload_err] " + msgText, "", "", "local", false);
      } finally {
        clearTimer(timer);
        activeControllers.delete(reqId);
      }
    }

    function dispatchMessage(msg) {
      if (!msg || typeof msg !== "object") return;
      switch (msg.cmd) {
        case "ping":
          postMessage({
            type: "pong",
            id: msg.id || "",
            origin: loc ? loc.origin : "",
            href: loc ? loc.href : ""
          });
          break;
        case "clear_csrf":
          clearCsrfState();
          break;
        case "cancel_request":
          cancelRequest(String(msg.reqId || ""));
          break;
        case "http_request":
          handleHttpRequest(msg);
          break;
        case "binary_fetch":
          handleBinaryFetch(msg);
          break;
        case "upload_start":
          handleUploadStart(msg);
          break;
        case "upload_chunk":
          handleUploadChunk(msg);
          break;
        case "upload_commit":
          handleUploadCommit(msg);
          break;
        default:
          break;
      }
    }

    return {
      dispatchMessage,
      clearCsrfState,
      cancelRequest,
      getCsrfForTest: () => cachedCsrf
    };
  }

  function startContentBridge() {
    let port = null;
    let reconnectTimer = null;

    const runtime = createBridgeRuntime({
      location: window.location,
      fetch: window.fetch.bind(window),
      setTimeout: window.setTimeout.bind(window),
      clearTimeout: window.clearTimeout.bind(window),
      now: () => Date.now(),
      AbortController: window.AbortController,
      Blob: window.Blob,
      FormData: window.FormData,
      atob: window.atob.bind(window),
      btoa: window.btoa.bind(window),
      postMessage: (payload) => {
        if (!port) return;
        try {
          port.postMessage(payload);
        } catch (_) {}
      }
    });

    function connect() {
      if (reconnectTimer) {
        window.clearTimeout(reconnectTimer);
        reconnectTimer = null;
      }
      try {
        port = browser.runtime.connectNative("lindo_gecko_api");
      } catch (_) {
        port = null;
        reconnectTimer = window.setTimeout(connect, 400);
        return;
      }

      port.onMessage.addListener((msg) => runtime.dispatchMessage(msg));
      port.onDisconnect.addListener(() => {
        port = null;
        reconnectTimer = window.setTimeout(connect, 400);
      });

      try {
        port.postMessage({
          type: "bridge_ready",
          origin: window.location.origin,
          href: window.location.href
        });
      } catch (_) {}
    }

    connect();
  }

  if (
    typeof window !== "undefined" &&
    typeof browser !== "undefined" &&
    browser.runtime &&
    browser.runtime.connectNative
  ) {
    startContentBridge();
  }

  if (typeof module !== "undefined" && module.exports) {
    module.exports = { createBridgeRuntime };
  }
})();
