(function () {
  "use strict";

  // Read-only isolated-world observer for visible linux.do verification and login sessions.
  // Never mutates the page DOM or exposes symbols into the page's main JS world.

  function inspectForumDocument(doc, loc, verificationPage, measureWidget, allowEarlyForum) {
    if (!loc || loc.origin !== "https://linux.do") return {};
    const interstitial =
      Boolean(doc.querySelector("#challenge-running, #challenge-stage, #challenge-form")) ||
      /^(Just a moment|请稍候|Attention Required!?|Security Check)(?:\.{3}|…|\s*\|\s*Cloudflare)?$/i.test(
        (doc.title || "").trim()
      );
    if (!interstitial && !allowEarlyForum && doc.readyState === "loading") return {};
    const el = doc.getElementById("data-preloaded");
    const forum = Boolean(el || doc.querySelector("[data-discourse-setup]"));
    const widgetSelector = '.cf-turnstile, iframe[src^="https://challenges.cloudflare.com/"]';
    if (interstitial || (verificationPage && !forum && doc.querySelector(widgetSelector))) {
      if (!measureWidget) return { challenge: true };
      const widgetVisible = Array.from(doc.querySelectorAll(widgetSelector)).some((node) => {
        const rect = node.getBoundingClientRect();
        const css = getComputedStyle(node);
        return (
          rect.width > 0 &&
          rect.height > 0 &&
          css.visibility === "visible" &&
          css.opacity !== "0" &&
          rect.right > 0 &&
          rect.bottom > 0 &&
          rect.left < window.innerWidth &&
          rect.top < window.innerHeight
        );
      });
      return { challenge: true, widgetVisible };
    }
    if (allowEarlyForum && !forum && doc.readyState === "loading") return {};
    if (measureWidget || (verificationPage && allowEarlyForum)) return { forum };

    const csrfMeta = doc.querySelector('meta[name="csrf-token"]');
    const csrf = (csrfMeta && csrfMeta.content) || "";
    let user = null;
    let guest = false;
    if (el) {
      try {
        const rawText = (el.textContent || "").trim() || el.getAttribute("data-preloaded");
        const data = JSON.parse(rawText);
        const value = typeof data.currentUser === "string" ? JSON.parse(data.currentUser) : data.currentUser;
        if (
          value &&
          Number(value.id) > 0 &&
          typeof value.username === "string" &&
          value.username.trim() &&
          value.username !== "linuxdo_user"
        ) {
          user = value;
        }
        guest =
          value == null &&
          Object.keys(data).length > 0 &&
          Boolean(
            data.site ||
              data.siteSettings ||
              doc.querySelector('html.anon, meta[name="discourse_current_homepage"]') ||
              csrf
          );
      } catch (_) {
        /* An incomplete preload is inconclusive. */
      }
    }
    return { forum, csrf, current_user: user, guest };
  }

  function isValidUser(u) {
    return (
      Boolean(u) &&
      Number(u.id) > 0 &&
      typeof u.username === "string" &&
      Boolean(u.username.trim()) &&
      u.username !== "linuxdo_user"
    );
  }

  function readPageDiscourseUser(win) {
    try {
      const pageWin = (win && win.wrappedJSObject) || win;
      const discourse = pageWin && pageWin.Discourse;
      if (!discourse) return null;
      const container = discourse.__container__;
      let user = container && typeof container.lookup === "function" ? container.lookup("service:current-user") : null;
      if (!user && discourse.User && typeof discourse.User.current === "function") {
        user = discourse.User.current();
      }
      if (!isValidUser(user)) return null;
      return {
        id: Number(user.id),
        username: String(user.username),
        name: user.name ? String(user.name) : String(user.username),
        avatar_template: user.avatar_template ? String(user.avatar_template) : "",
        animated_avatar: user.animated_avatar ? String(user.animated_avatar) : null,
        title: user.title ? String(user.title) : "",
        trust_level: Number(user.trust_level || 1),
        can_use_templates: typeof user.can_use_templates === "boolean" ? user.can_use_templates : null,
        admin: Boolean(user.admin),
        moderator: Boolean(user.moderator)
      };
    } catch (_) {
      return null;
    }
  }

  function createPageObserver(env) {
    const doc = env.document;
    const loc = env.location;
    const win = env.window;
    const fetchFn = env.fetch;
    const setTimer = env.setTimeout;
    const clearTimer = env.clearTimeout;
    const nowFn = env.now;
    const AbortCtrl = env.AbortController;

    let loginProbe = null;

    function probeVerify() {
      const page = inspectForumDocument(doc, loc, true, false, true);
      const isChallenge = Boolean(page.challenge);
      const isForum = Boolean(page.forum);
      return {
        state: isChallenge ? "challenge" : isForum ? "forum" : "waiting",
        forum: isForum,
        challenge: isChallenge,
        widgetVisible: Boolean(page.widgetVisible)
      };
    }

    function probeLogin(owner) {
      if (!loc || loc.origin !== "https://linux.do") {
        return { state: "idle" };
      }
      const path = loc.pathname || "";
      if (/^\/(login|user-api-key|session\/otp|session\/sso|auth)(\/|$)/.test(path)) {
        return { state: "login" };
      }
      const page = inspectForumDocument(doc, loc, false, false, false);
      if (page.challenge) {
        return { state: "challenge", challenge: true };
      }
      if (doc.readyState === "loading") {
        return { state: "idle" };
      }
      const csrf = page.csrf || "";
      if (isValidUser(page.current_user)) {
        return { state: "ready", forum: Boolean(page.forum), user: page.current_user, csrf };
      }
      if (doc.querySelector('form#login-form, .login-modal form, input[autocomplete="one-time-code"]')) {
        return { state: "login" };
      }
      const emberUser = readPageDiscourseUser(win);
      if (emberUser) {
        return { state: "ready", forum: Boolean(page.forum), user: emberUser, csrf };
      }

      const ownerKey = String(owner || "");
      if (!loginProbe || loginProbe.owner !== ownerKey) {
        loginProbe = { owner: ownerKey, state: "idle", attempts: 0, nextAt: 0, inFlight: false };
      }
      if (isValidUser(loginProbe.user)) {
        return { state: "ready", forum: Boolean(page.forum), user: loginProbe.user, csrf };
      }
      if (
        loginProbe.state === "denied" ||
        loginProbe.state === "guest" ||
        loginProbe.state === "lookupChallenge" ||
        loginProbe.state === "error"
      ) {
        return {
          state: loginProbe.state,
          retryAfter: loginProbe.retryAfter || "",
          rateLimitAttempt: loginProbe.rateLimitAttempt || 0
        };
      }
      if (
        doc.querySelector(".page-not-found, .page-error") ||
        (!csrf && !doc.querySelector("#data-preloaded, [data-discourse-setup]"))
      ) {
        return { state: "idle" };
      }

      if (!loginProbe.inFlight && nowFn() >= loginProbe.nextAt && loginProbe.attempts < 2) {
        const activeProbe = loginProbe;
        activeProbe.inFlight = true;
        activeProbe.state = "waiting";
        activeProbe.attempts++;
        const controller = new AbortCtrl();
        const timeout = setTimer(() => {
          try {
            controller.abort();
          } catch (_) {}
        }, 10000);
        fetchFn("/session/current.json", {
          credentials: "include",
          cache: "no-store",
          signal: controller.signal,
          headers: {
            Accept: "application/json",
            "X-Requested-With": "XMLHttpRequest"
          }
        })
          .then(async (response) => {
            if (response.headers && response.headers.get("cf-mitigated") === "challenge") {
              activeProbe.state = "lookupChallenge";
              return;
            }
            if (response.status === 403) {
              activeProbe.state = "denied";
              return;
            }
            if (response.status === 429) {
              const retry = (response.headers && response.headers.get("Retry-After")) || "";
              let wait =
                retry.trim() && isFinite(Number(retry)) ? Number(retry) * 1000 : Date.parse(retry) - nowFn();
              if (!isFinite(wait) || wait <= 0) wait = 2000;
              activeProbe.retryAfter = retry;
              activeProbe.rateLimitAttempt = activeProbe.attempts;
              activeProbe.nextAt = nowFn() + wait;
              activeProbe.state = activeProbe.attempts < 2 && wait <= 10000 ? "waiting" : "error";
              return;
            }
            if (response.status === 401 || response.status === 404) {
              activeProbe.state = "guest";
              return;
            }
            if (!response.ok) throw new Error("session HTTP failure");
            const data = await response.json();
            if (isValidUser(data && data.current_user)) {
              activeProbe.user = data.current_user;
              activeProbe.state = "ready";
            } else {
              activeProbe.state = "guest";
            }
          })
          .catch(() => {
            activeProbe.nextAt = nowFn() + 2000;
            activeProbe.state = activeProbe.attempts < 2 ? "waiting" : "error";
          })
          .finally(() => {
            clearTimer(timeout);
            activeProbe.inFlight = false;
          });
      }

      return {
        state: loginProbe.state,
        retryAfter: loginProbe.retryAfter || "",
        rateLimitAttempt: loginProbe.rateLimitAttempt || 0
      };
    }

    return { probeVerify, probeLogin };
  }

  function startObserver(customEnv) {
    const win = (customEnv && customEnv.window) || window;
    const runtimeApi = (customEnv && customEnv.runtime) || (typeof browser !== "undefined" ? browser.runtime : null);
    const observer = createPageObserver({
      document: (customEnv && customEnv.document) || win.document,
      location: (customEnv && customEnv.location) || win.location,
      window: win,
      fetch: (customEnv && customEnv.fetch) || win.fetch.bind(win),
      setTimeout: (customEnv && customEnv.setTimeout) || win.setTimeout.bind(win),
      clearTimeout: (customEnv && customEnv.clearTimeout) || win.clearTimeout.bind(win),
      now: (customEnv && customEnv.now) || (() => Date.now()),
      AbortController: (customEnv && customEnv.AbortController) || win.AbortController
    });
    const setTimer = (customEnv && customEnv.setTimeout) || win.setTimeout.bind(win);
    const clearTimer = (customEnv && customEnv.clearTimeout) || win.clearTimeout.bind(win);
    const maxRetries = (customEnv && typeof customEnv.maxRetries === "number") ? customEnv.maxRetries : 5;
    const retryDelayMs = (customEnv && typeof customEnv.retryDelayMs === "number") ? customEnv.retryDelayMs : 300;

    if (!runtimeApi || typeof runtimeApi.connectNative !== "function") return null;

    let port = null;
    let retries = 0;
    let retryTimer = null;
    let unloading = false;

    function stopRetries() {
      unloading = true;
      if (retryTimer) {
        clearTimer(retryTimer);
        retryTimer = null;
      }
    }

    if (typeof win.addEventListener === "function") {
      win.addEventListener("pagehide", stopRetries);
      win.addEventListener("unload", stopRetries);
    }

    function scheduleReconnect() {
      if (unloading || retries >= maxRetries || retryTimer) return;
      retries++;
      retryTimer = setTimer(() => {
        retryTimer = null;
        connectNative();
      }, retryDelayMs);
    }

    function connectNative() {
      if (unloading) return;
      if (retryTimer) {
        clearTimer(retryTimer);
        retryTimer = null;
      }
      try {
        port = runtimeApi.connectNative("lindo_gecko_page");
      } catch (_) {
        port = null;
        scheduleReconnect();
        return;
      }
      if (!port) {
        scheduleReconnect();
        return;
      }

      const currentPort = port;
      currentPort.onMessage.addListener((msg) => {
        if (!msg || typeof msg !== "object") return;
        retries = 0;
        const id = String(msg.id || "");
        let result;
        if (msg.cmd === "probe_verify") {
          result = observer.probeVerify();
        } else if (msg.cmd === "probe_login") {
          result = observer.probeLogin(msg.owner);
        } else {
          return;
        }
        try {
          currentPort.postMessage({ type: "probe_result", id, result });
        } catch (_) {}
      });

      if (currentPort.onDisconnect && typeof currentPort.onDisconnect.addListener === "function") {
        currentPort.onDisconnect.addListener(() => {
          if (port === currentPort) {
            port = null;
          }
          if (!unloading) {
            scheduleReconnect();
          }
        });
      }

      try {
        const href = (customEnv && customEnv.location && customEnv.location.href) || (win.location && win.location.href) || "";
        currentPort.postMessage({ type: "page_observer_ready", href });
      } catch (_) {}
    }

    connectNative();
    return { stopRetries };
  }

  if (
    typeof window !== "undefined" &&
    typeof browser !== "undefined" &&
    browser.runtime &&
    browser.runtime.connectNative
  ) {
    startObserver();
  }

  if (typeof module !== "undefined" && module.exports) {
    module.exports = { inspectForumDocument, createPageObserver, startObserver };
  }
})();
