(() => {
  if (location.origin !== "https://linux.do" || document.readyState === "loading") return {};
  if (document.querySelector("#challenge-running,#challenge-stage,#challenge-form") ||
      /Just a moment|请稍候/i.test(document.title)) return { challenge: true };
  const preload = document.getElementById("data-preloaded");
  if (!preload && !document.querySelector("[data-discourse-setup]")) return {};
  let user = null;
  if (preload) {
    try {
      const data = JSON.parse(preload.getAttribute("data-preloaded") || preload.textContent || "{}");
      user = typeof data.currentUser === "string" ? JSON.parse(data.currentUser) : data.currentUser;
    } catch (_) {}
  }
  return { forum: true, current_user: user ?? null };
})()
