// Keywords stay on this device. Search results live only in the current session.
export function readRecentSearches(owner: string): string[] {
  try {
    const data: unknown = JSON.parse(localStorage.getItem("lindo.searchHistory." + owner) || "[]");
    return Array.isArray(data) ? data.filter((v): v is string => typeof v === "string" && !!v.trim()).slice(0, 20) : [];
  } catch {
    return [];
  }
}

export function saveRecentSearches(owner: string, entries: string[]) {
  try {
    const key = "lindo.searchHistory." + owner;
    if (entries.length) localStorage.setItem(key, JSON.stringify(entries));
    else localStorage.removeItem(key);
  } catch { /* The current session can still use its in-memory history. */ }
}

export function withRecentSearch(entries: string[], raw: string) {
  const term = raw.trim();
  if (!term || entries[0] === term) return entries;
  return [term, ...entries.filter(old => old.toLowerCase() !== term.toLowerCase())].slice(0, 20);
}
