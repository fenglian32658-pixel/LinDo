import { afterEach, expect, it, vi } from "vitest";
import { applyPaletteToDocument, performSmoothThemeSwitch } from "../lib/palette";

const root = document.documentElement;
const originalPlatform = root.dataset.platform;
const originalTransition = Object.getOwnPropertyDescriptor(document, "startViewTransition");

afterEach(() => {
  if (originalPlatform === undefined) delete root.dataset.platform;
  else root.dataset.platform = originalPlatform;
  if (originalTransition) Object.defineProperty(document, "startViewTransition", originalTransition);
  else Reflect.deleteProperty(document, "startViewTransition");
  root.removeAttribute("style");
  root.classList.remove("lindo-theme-switching", "dark");
});

it.each(["linux", undefined])("switches themes without a native snapshot on %s", (platform) => {
  if (platform) root.dataset.platform = platform;
  else delete root.dataset.platform;
  const snapshot = vi.fn();
  Object.defineProperty(document, "startViewTransition", { configurable: true, value: snapshot });
  for (const dark of [true, false, true]) {
    performSmoothThemeSwitch(() => applyPaletteToDocument(dark, "OFFICIAL_GOLD", 1), true);
    expect(root.classList.contains("dark")).toBe(dark);
    expect(root.style.colorScheme).toBe(dark ? "dark" : "light");
  }
  expect(snapshot).not.toHaveBeenCalled();
});

it.each(["macos", "windows"])("retains the optional transition on %s", (platform) => {
  root.dataset.platform = platform;
  const snapshot = vi.fn((commit: () => void) => {
    commit();
    return { finished: Promise.resolve() };
  });
  Object.defineProperty(document, "startViewTransition", { configurable: true, value: snapshot });
  const commit = vi.fn();
  performSmoothThemeSwitch(commit, true);
  performSmoothThemeSwitch(commit, false);
  expect(snapshot).toHaveBeenCalledTimes(1);
  expect(commit).toHaveBeenCalledTimes(2);
});
