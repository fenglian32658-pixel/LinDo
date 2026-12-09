import type { MainTab } from "./types";

export type NavItem = MainTab | "PUBLISH" | "SEARCH";
export const navLabels: Record<NavItem, string> = {
  HOME: "首页", DISCOVER: "发现", PUBLISH: "发布", MESSAGES: "消息", SEARCH: "搜索", PROFILE: "我的",
};
export const defaultNavOrder = Object.keys(navLabels) as NavItem[];

export function navigationOrder(saved?: readonly string[]): NavItem[] {
  const known = (saved ?? []).filter((id): id is NavItem => defaultNavOrder.includes(id as NavItem));
  return [...new Set([...known, ...defaultNavOrder])];
}

export function moveNavItem(order: NavItem[], from: number, to: number): NavItem[] {
  const next = [...order];
  next.splice(to, 0, next.splice(from, 1)[0]);
  return next;
}
