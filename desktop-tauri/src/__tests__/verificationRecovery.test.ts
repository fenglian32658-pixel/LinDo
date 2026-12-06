import React, { act } from "react";
import { createRoot } from "react-dom/client";
import { expect, it, vi } from "vitest";
import { App } from "../App";
import { clearTopicDetailCache, publishReply, publishTopic, siteRequest } from "../lib/api";
import { initialVerificationStatus, verificationStatus } from "../lib/verificationStatus";

const { listeners, invoke } = vi.hoisted(() => ({
  listeners: new Map<string, (event: { payload: unknown }) => void>(),
  invoke: vi.fn(),
}));

vi.mock("@tauri-apps/api/core", () => ({ invoke }));
vi.mock("@tauri-apps/api/event", () => ({
  emit: vi.fn().mockResolvedValue(undefined),
  listen: async (name: string, callback: (event: { payload: unknown }) => void) => {
    listeners.set(name, callback);
    return () => listeners.delete(name);
  },
}));
vi.mock("@tauri-apps/api/window", () => ({ getCurrentWindow: () => ({}) }));
vi.mock("@tauri-apps/api/webview", () => ({
  getCurrentWebview: () => ({ onDragDropEvent: async () => () => {} }),
}));
vi.mock("@tauri-apps/plugin-opener", () => ({ openUrl: vi.fn() }));

it.each(["sidebar", "corner-pill", "automatic", "reconnect-sidebar"])(
  "%s passive verification dismisses the shield while staying in Settings without a proactive Settings row",
  async entry => {
    vi.stubGlobal("IS_REACT_ACT_ENVIRONMENT", true);
    const originalInnerWidth = window.innerWidth;
    if (entry === "corner-pill") {
      Object.defineProperty(window, "innerWidth", { value: 720, configurable: true, writable: true });
    } else {
      Object.defineProperty(window, "innerWidth", { value: 1280, configurable: true, writable: true });
    }
    let finish!: (ready: boolean) => void;
    const pending = new Promise<boolean>(resolve => { finish = resolve; });
    invoke.mockReset().mockImplementation(async (cmd: string) => {
      if (cmd === "bootstrap_state") return { platform: "macos", isAuthorized: false, state: { expiredUsername: "tester" } };
      if (cmd === "site_verify") return pending;
      if (cmd === "site_request") return { status: 200, body: "{}" };
      return {};
    });
    vi.stubGlobal("IntersectionObserver", class { observe() {} unobserve() {} disconnect() {} });
    const node = document.body.appendChild(document.createElement("div"));
    const root = createRoot(node);
    const button = (label: string) => [...node.querySelectorAll("button")].find(el => el.textContent?.includes(label));
    const shield = () => node.querySelector<HTMLButtonElement>('[data-testid="siderail-shield-verify"]');
    const reconnect = () => node.querySelector<HTMLButtonElement>('[data-testid="siderail-reconnect"]');
    const delayed = entry === "reconnect-sidebar";
    const automatic = entry === "automatic" || delayed;
    async function event(name: string, payload: unknown) {
      const listener = listeners.get("lindo://" + name);
      expect(listener).toBeDefined();
      await act(async () => listener!({ payload }));
    }
    try {
      await act(async () => root.render(React.createElement(App)));
      expect(button("我的")).toBeDefined();
      await act(async () => button("我的")!.click());
      // Settings must never render proactive manual "站点安全验证" row in idle state
      expect(button("站点安全验证")).toBeUndefined();

      await event("cf-attention-needed", true);
      // Settings still omits proactive manual row even when attention is needed; passive entrypoints take over
      expect(button("站点安全验证")).toBeUndefined();
      expect(shield()).toBeTruthy();
      if (entry === "corner-pill") {
        expect(button("连接需安全确认 · 去验证")).toBeDefined();
      }
      if (!automatic) {
        const trigger = entry === "sidebar" ? shield() : button("连接需安全确认 · 去验证");
        expect(trigger).toBeTruthy();
        await act(async () => trigger!.click());
        expect(invoke).toHaveBeenCalledWith("site_verify", expect.objectContaining({ manual: true, forceRefresh: false }));
      }
      if (automatic) {
        await event("verify-pill", { round: 7, stage: "checking", visible: true });
        await event("verify-pill", { round: 7, stage: "panel", visible: false });
      }
      await event("verify-pill", { round: 7, stage: "recovering", visible: false });
      await event("cf-attention-needed", true);
      expect(shield()).toBeNull();
      expect(button("站点安全验证")).toBeUndefined();
      expect(invoke.mock.calls.filter(([cmd]) => cmd === "site_verify")).toHaveLength(automatic ? 0 : 1);
      if (delayed) {
        await event("verify-pill", { round: 7, stage: "unavailable", visible: false });
        await event("cf-attention-needed", true);
        expect(shield()).toBeNull();
        expect(button("站点安全验证")).toBeUndefined();
        expect(reconnect()?.getAttribute("aria-label")).toBe("重试论坛连接");
        expect(invoke.mock.calls.filter(([cmd]) => cmd === "site_verify")).toHaveLength(0);
        await act(async () => { reconnect()!.click(); reconnect()!.click(); });
        expect(invoke.mock.calls.filter(([cmd]) => cmd === "site_verify")).toHaveLength(1);
        expect(invoke).toHaveBeenCalledWith("site_verify", expect.objectContaining({ manual: true, forceRefresh: false }));
        await event("verify-pill", { round: 7, stage: "recovering", visible: false });
      }
      await event("verify-pill", { round: 7, stage: "done", visible: false });
      await event("verified", undefined);
      await act(async () => finish(true));
      expect(shield()).toBeNull();
      expect(reconnect()).toBeNull();
      expect(button("站点安全验证")).toBeUndefined();
      if (entry !== "automatic") {
        expect(node.textContent).toContain("站点验证已完成");
      }
    } finally {
      Object.defineProperty(window, "innerWidth", { value: originalInnerWidth, configurable: true, writable: true });
      await act(async () => { finish(false); root.unmount(); });
      node.remove();
      vi.unstubAllGlobals();
    }
  },
);

it.each([
  { outcome: "confirmed", closed: true, status: 200, expectReads: 2 },
  { outcome: "cancelled", closed: false, status: 200, expectReads: 1 },
  { outcome: "still challenged", closed: true, status: 403, expectReads: 2 },
  { outcome: "server rate limit", closed: true, status: 429, expectReads: 2 },
  { outcome: "also receives a native ready event", closed: true, status: 200, expectReads: 2 },
])("restores the blocked Mac home feed after the site window is $outcome", async scenario => {
  vi.stubGlobal("IS_REACT_ACT_ENVIRONMENT", true);
  vi.stubGlobal("IntersectionObserver", class { observe() {} unobserve() {} disconnect() {} });
  clearTopicDetailCache();
  let reads = 0;
  let finish!: (value: boolean) => void;
  const confirmation = new Promise<boolean>(resolve => { finish = resolve; });
  invoke.mockReset().mockImplementation(async (cmd: string, args) => {
    if (cmd === "bootstrap_state") return { platform: "macos", isAuthorized: true, state: { currentUser: { id: 1, username: "reader" } } };
    if (cmd === "site_verify") return confirmation;
    if (cmd === "site_request" && new URL(args.url).pathname === "/latest.json") {
      const status = ++reads === 1 ? 403 : scenario.status;
      return { status, isChallenge: status === 403, body: status === 200
        ? JSON.stringify({topic_list:{topics:[{id:77, title:"关窗后可读的话题", posts_count:1}]}})
        : status === 429 ? '{"errors":["请稍后重试"]}' : "" };
    }
    if (cmd === "site_request") return { status: 200, body: "{}" };
    return {};
  });
  const node = document.body.appendChild(document.createElement("div"));
  const root = createRoot(node);
  try {
    await act(async () => root.render(React.createElement(App)));
    const verify = [...node.querySelectorAll("button")].find(el => el.textContent === "去验证");
    expect(verify).toBeDefined();
    await act(async () => verify!.click());
    if (scenario.outcome.startsWith("also")) {
      await act(async () => listeners.get("lindo://verified")!({payload:{refreshBlocked:true}}));
    }
    await act(async () => finish(scenario.closed));
    expect(reads).toBe(scenario.expectReads);
    expect(invoke.mock.calls.filter(([cmd]) => cmd === "site_verify")).toHaveLength(1);
    if (scenario.closed && scenario.status === 200) {
      expect(node.textContent).toContain("关窗后可读的话题");
      expect(node.textContent).not.toContain("需要完成站点验证");
    } else if (scenario.status === 429) {
      expect(node.textContent).toContain("请稍后重试");
    } else {
      expect(node.textContent).toContain("需要完成站点验证");
    }
  } finally {
    await act(async () => root.unmount());
    node.remove();
    clearTopicDetailCache();
    vi.unstubAllGlobals();
  }
});

it("ignores old attention while reconnecting and accepts a new verification round", () => {
  const recovering = verificationStatus(initialVerificationStatus, {
    type: "progress", event: { round: 7, stage: "recovering", visible: false },
  });
  const offline = verificationStatus(recovering, {
    type: "progress", event: { round: 7, stage: "unavailable", visible: false },
  });
  expect(offline.attentionNeeded).toBe(false);
  expect(verificationStatus(offline, {
    type: "progress", event: { round: 6, stage: "panel", visible: true },
  })).toEqual(offline);
  expect(verificationStatus(offline, { type: "attention", needed: true })).toEqual(offline);
  const next = verificationStatus(offline, {
    type: "progress", event: { round: 8, stage: "checking", visible: true },
  });
  expect(verificationStatus(next, { type: "attention", needed: true }).attentionNeeded).toBe(true);
});

it("reports unavailable reads as waiting for connection and never opens verification on their behalf", async () => {
  invoke.mockReset().mockRejectedValue("论坛连接尚未恢复");
  await expect(siteRequest("https://linux.do/latest.json")).rejects.toMatchObject({
    message: "论坛连接尚未恢复", retryReadAfterVerification: true, isVerification: false,
  });
  expect(invoke.mock.calls.map(([cmd]) => cmd)).toEqual(["site_request"]);
});

it.each(["topic", "reply"])("returns the %s submission to the author after verification without posting twice", async type => {
  const text = "回复内容保留在编辑器里";
  const submit = () => type === "topic"
    ? publishTopic({ title: "讨论", raw: text, categoryId: 4, tags: [] })
    : publishReply({ topicId: 482293, raw: text, replyToPostNumber: 2 });
  invoke.mockReset().mockRejectedValueOnce("论坛连接已恢复，请确认后重新提交");
  await expect(submit()).rejects.toThrow("请确认后重新提交");
  expect(invoke.mock.calls).toHaveLength(1);
  expect(invoke).toHaveBeenCalledWith("site_request", expect.objectContaining({
    method: "POST", form: expect.objectContaining({ raw: text }),
  }));
  invoke.mockResolvedValueOnce({ status: 200, body: '{"action":"enqueued"}' });
  await expect(submit()).resolves.toMatchObject({ pendingReview: true });
  expect(invoke.mock.calls).toHaveLength(2);
});

it("narrow window returns from a message topic back to Messages without resetting its sub-tab", async () => {
  vi.stubGlobal("IS_REACT_ACT_ENVIRONMENT", true);
  vi.stubGlobal("IntersectionObserver", class { observe() {} unobserve() {} disconnect() {} });
  const originalInnerWidth = window.innerWidth;
  Object.defineProperty(window, "innerWidth", { value: 720, configurable: true, writable: true });
  clearTopicDetailCache();

  invoke.mockReset().mockImplementation(async (cmd: string, args) => {
    if (cmd === "bootstrap_state") {
      return { platform: "macos", isAuthorized: true, state: { currentUser: { id: 1, username: "reader" } } };
    }
    if (cmd === "site_request") {
      const path = new URL(args.url).pathname;
      if (path === "/latest.json") {
        return { status: 200, body: JSON.stringify({ topic_list: { topics: [{ id: 10, title: "首页热门帖子", posts_count: 1 }] } }) };
      }
      if (path === "/notifications.json") {
        return {
          status: 200,
          body: JSON.stringify({
            notifications: [
              {
                id: 501,
                notification_type: 2,
                read: false,
                topic_id: 909,
                post_number: 2,
                fancy_title: "消息来源验证帖",
                data: { display_username: "bob", topic_title: "消息来源验证帖" },
              },
            ],
          }),
        };
      }
      if (path.startsWith("/topics/private-messages/")) {
        return {
          status: 200,
          body: JSON.stringify({
            users: [{ id: 2, username: "bob", name: "Bob", avatar_template: "" }],
            topic_list: {
              topics: [
                {
                  id: 991,
                  title: "私信来源对话",
                  slug: "pm-origin",
                  posts_count: 2,
                  archetype: "private_message",
                  posters: [{ user_id: 2 }],
                },
              ],
            },
          }),
        };
      }
      if (path.startsWith("/t/991")) {
        return {
          status: 200,
          body: JSON.stringify({
            id: 991,
            title: "私信来源对话",
            slug: "pm-origin",
            archetype: "private_message",
            posts_count: 1,
            post_stream: {
              stream: [1001],
              posts: [{ id: 1001, post_number: 1, username: "bob", cooked: "<p>私信正文内容</p>", created_at: "2026-12-05T10:00:00Z" }],
            },
          }),
        };
      }
      return { status: 200, body: "{}" };
    }
    return {};
  });

  const node = document.body.appendChild(document.createElement("div"));
  const root = createRoot(node);
  const buttonContaining = (label: string) =>
    [...node.querySelectorAll("button")].find((el) => el.textContent?.includes(label));

  try {
    await act(async () => root.render(React.createElement(App)));
    const messagesTab = buttonContaining("消息");
    expect(messagesTab).toBeDefined();
    await act(async () => messagesTab!.click());

    // Switch to 私信 sub-tab inside MessagesView
    const pmSubTab = buttonContaining("私信");
    expect(pmSubTab).toBeDefined();
    await act(async () => pmSubTab!.click());
    expect(node.textContent).toContain("私信来源对话");

    // Open the PM topic in narrow overlay reader
    const pmRow = buttonContaining("私信来源对话");
    expect(pmRow).toBeDefined();
    await act(async () => pmRow!.click());
    expect(node.textContent).toContain("私信正文内容");

    // Click Back in TopicReaderPane -> must return directly to Messages > 私信 (not HOME)
    const backBtn = node.querySelector<HTMLButtonElement>('button[aria-label="返回列表"]');
    expect(backBtn).toBeTruthy();
    await act(async () => backBtn!.click());
    expect(node.textContent).toContain("私信来源对话");
    expect(node.textContent).not.toContain("首页热门帖子");
  } finally {
    Object.defineProperty(window, "innerWidth", { value: originalInnerWidth, configurable: true, writable: true });
    await act(async () => root.unmount());
    node.remove();
    clearTopicDetailCache();
    vi.unstubAllGlobals();
  }
});
