import type { CustomEmojiItem } from "./types";

const packs = [
  { label: "飞书", aliases: ["飞书", "feishu", "lark"] },
  { label: "B站", aliases: ["b站", "哔哩哔哩", "小电视", "bilibili", "bili"] },
  { label: "贴吧", aliases: ["贴吧", "tieba"] },
];

export function siteEmojiGroup(name: string, group: string): string {
  const label = group.trim();
  const key = label.toLowerCase();
  const prefix = name.toLowerCase().split("_", 1)[0];
  const pack = packs.find(p => p.aliases.includes(key)) ?? packs.find(p => p.aliases.includes(prefix));
  return pack?.label ?? (label || "社区自定义");
}

export function sortedEmojiGroups(items: CustomEmojiItem[]): string[] {
  const groups = new Set(items.map(item => item.group));
  const first = packs.map(pack => pack.label).filter(label => groups.delete(label));
  return [...first, ...groups];
}

export function emojiMatchesQuery(item: CustomEmojiItem, query: string): boolean {
  return item.name.toLowerCase().includes(query) || item.group.toLowerCase().includes(query) ||
    packs.some(pack => pack.label === item.group && pack.aliases.some(alias => alias.includes(query)));
}
