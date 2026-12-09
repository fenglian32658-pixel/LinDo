// Injected by the test harness before React starts. The installed build supplies all UI code.
(() => {
  if (location.protocol !== "http:") return;
  const reply = "是 0元的，还是 29u 的那个吗？";
  const topic = { id: 711, title: "Ubuntu 中文回复", posts_count: 2 };
  const posts = [
    { id: 701, post_number: 1, username: "alice", cooked: "<p>中文与数字混排</p>", reply_count: 1 },
    { id: 702, post_number: 2, username: "bob", cooked: "<p>" + reply + "</p>", reply_to_post_number: 1 },
  ];
  const searchPages = [];
  let callbackId = 0;
  let themeSaves = 0;
  const preferences = { appearance: "dark", autoOpenFirstTopic: false, enableAnimations: true };

  function response(url) {
    if (url.pathname === "/latest.json") return { topic_list: { topics: [topic] } };
    if (url.pathname.endsWith("/replies.json")) return [posts[1]];
    if (url.pathname.startsWith("/t/711")) return { ...topic, post_stream: { stream: [701, 702], posts } };
    if (url.pathname === "/search.json") {
      const page = Number(url.searchParams.get("page"));
      searchPages.push(page);
      const topics = Array.from({ length: 16 }, (_, i) => {
        const id = 800 + (page - 1) * 16 + i;
        return { id, title: "搜索命中 " + id };
      });
      return { topics, posts: topics.map(t => ({ id: t.id, topic_id: t.id, post_number: 1, username: "reader" })),
        grouped_search_result: { more_full_page_results: page === 1 } };
    }
    const hit = url.pathname.match(/^\/t\/(8\d\d)(?:[/.]|$)/);
    if (hit) {
      const id = Number(hit[1]);
      return { id, title: "搜索命中 " + id, posts_count: 1, post_stream: { stream: [id],
        posts: [{ id, post_number: 1, username: "reader", cooked: "<p>正文 " + id + "</p>" }] } };
    }
    return {};
  }

  window.__TAURI_EVENT_PLUGIN_INTERNALS__ = { unregisterListener() {} };
  window.__TAURI_INTERNALS__ = {
    metadata: { currentWindow: { label: "main" }, currentWebview: { label: "main" } },
    transformCallback: () => ++callbackId, unregisterCallback() {}, convertFileSrc: path => path,
    async invoke(cmd, args) {
      if (cmd === "bootstrap_state") return { platform: "linux", isAuthorized: true,
        state: { currentUser: { userId: 42, username: "reader" }, preferences } };
      if (cmd === "save_preferences") {
        if (preferences.appearance !== args.preferences.appearance) themeSaves++;
        Object.assign(preferences, args.preferences);
      }
      if (cmd === "site_request") return { status: 200, body: JSON.stringify(response(new URL(args.url))) };
      return {};
    },
  };

  const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
  async function until(description, find) {
    for (let attempt = 0; attempt < 100; attempt++) {
      const found = find();
      if (found) return found;
      await pause(50);
    }
    throw new Error("Timed out waiting for " + description);
  }
  function check(value, message) { if (!value) throw new Error(message); }
  function button(label, root = document) {
    return [...root.querySelectorAll("button")].find(el => el.textContent.trim() === label && el.getClientRects().length);
  }
  function childReply() {
    return [...document.querySelectorAll(".lindo-cooked-reply")].find(el => el.innerText.includes(reply));
  }
  async function checkThemeAndFonts() {
    (await until("home topic", () => document.querySelector('[data-topic-id="711"]'))).click();
    (await until("expand reply", () => button("1 条回复"))).click();
    await document.fonts.ready;
    await until("painted Chinese reply", () => {
      const child = childReply();
      if (!child || !child.getBoundingClientRect().width) return false;
      // React may replace the preview with the fetched reply. Measure the connected node in the same frame.
      const family = getComputedStyle(child).fontFamily;
      check(family.includes("Noto Sans CJK SC"), "unexpected nested reply font: " + family);
      const text = child.querySelector("p").firstChild;
      const range = document.createRange();
      for (const glyph of ["是", "0", "元", "9", "u"]) {
        const index = text.textContent.indexOf(glyph);
        range.setStart(text, index);
        range.setEnd(text, index + 1);
        const rect = range.getBoundingClientRect();
        check(rect.width > 0 && rect.height > 0, "empty glyph bounds: " + glyph);
      }
      const sample = document.createElement("span");
      sample.textContent = "是0元的 32是自己充的吧 29u";
      sample.style.cssText = "position:absolute;white-space:nowrap;visibility:hidden";
      child.append(sample);
      const spaced = sample.getBoundingClientRect().width;
      sample.style.setProperty("text-autospace", "no-autospace");
      check(spaced > sample.getBoundingClientRect().width, "Chinese and Latin autospace did not affect the rendered reply");
      sample.remove();
      return true;
    });

    for (let i = 1; i <= 12; i++) {
      const dark = i % 2 === 0;
      const label = dark ? "切换为深色外观" : "切换为浅色外观";
      (await until(label, () => document.querySelector('aside button[title="' + label + '"]'))).click();
      await until("theme change " + i, () => themeSaves === i && document.documentElement.classList.contains("dark") === dark);
    }
    await until("reader interactive after switching", () => !document.documentElement.classList.contains("lindo-theme-switching") && childReply());
  }

  async function checkCustomization() {
    button("我的", document.querySelector("aside")).click();
    (await until("custom settings", () => button("佬友定制"))).click();
    const edit = await until("navigation order", () => document.querySelector('button[aria-label="导航顺序"]'));
    check(edit.textContent.includes("首页 · 发现 · 发布"), "missing navigation preview");
    edit.click();
    const publish = await until("publish sort row", () => document.querySelector('[data-nav-item="PUBLISH"] button'));
    publish.focus();
    publish.dispatchEvent(new KeyboardEvent("keydown", { key: "ArrowUp", bubbles: true, cancelable: true }));
    await until("saved navigation order", () => preferences.navOrder?.[1] === "PUBLISH");
    edit.click();
    await until("updated navigation preview", () => edit.textContent.includes("首页 · 发布 · 发现"));
  }

  async function checkSearch() {
    const openSearch = () => button("搜索", document.querySelector("aside")).click();
    openSearch();
    const dialog = await until("search dialog", () => document.querySelector('[role="dialog"][aria-label="全站搜索"]'));
    const term = dialog.querySelector("input");
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value").set.call(term, "Claude");
    term.dispatchEvent(new Event("input", {bubbles:true}));
    await new Promise(resolve => setTimeout(resolve, 450));
    check(searchPages.length === 0, "typing sent an unsubmitted search");
    button("搜索", dialog).click();
    (await until("load page 2", () => button("加载更多搜索结果", dialog))).click();
    const hit = await until("second page result", () => [...dialog.querySelectorAll("button")].find(el => el.textContent.includes("搜索命中 824")));
    hit.scrollIntoView({ block: "center" });
    const list = dialog.querySelector(".lindo-scroll");
    const offset = list.scrollTop;
    check(offset > 0, "test never scrolled beyond first results");
    const marker = '[title="已浏览"]';
    check(!dialog.querySelector(marker), "fresh search contains a read marker");
    hit.click();
    await until("opened matching post", () => document.body.innerText.includes("正文 824"));
    openSearch();
    await until("restored search dialog", () => dialog.getClientRects().length);
    check(dialog.querySelector("input").value === "Claude", "search term lost");
    check(Math.abs(list.scrollTop - offset) <= 1, "search scroll lost after reading");
    check(hit.querySelector(marker) && dialog.querySelectorAll(marker).length === 1, "expected only the opened result to be marked");
    check(searchPages.join(",") === "1,2", "unexpected page reads: " + searchPages);
    dialog.querySelector('[aria-label="清空搜索词"]').click();
    (await until("delete one history term", () => dialog.querySelector('[aria-label="删除搜索记录：Claude"]'))).click();
    await until("record removed", () => !dialog.querySelector('[aria-label="搜索记录"]'));
  }

  window.addEventListener("load", async () => {
    const report = result => window.webkit.messageHandlers.testResult.postMessage(JSON.stringify(result));
    try {
      await until("Linux bootstrap", () => document.documentElement.dataset.platform === "linux");
      await checkThemeAndFonts();
      await checkCustomization();
      await checkSearch();
      report({ ok: true, themeSaves, searchPages });
    } catch (error) {
      report({ ok: false, error: String(error), stack: error.stack });
    }
  });
})();
