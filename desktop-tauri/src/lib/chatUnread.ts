import { useEffect, useState } from "react";
import { fetchChatChannels, SiteError } from "./api";
import { discourseMessageBus } from "./messageBus";

interface ChatSnapshot {
  unread: boolean;
  cursors: Map<string, number>;
}

export function parseDirectChatSnapshot(data: any, userId: number): ChatSnapshot | null {
  const channels = data?.direct_message_channels;
  const tracking = data?.tracking?.channel_tracking;
  if (!Array.isArray(channels) || !tracking || typeof tracking !== "object" || Array.isArray(tracking)) return null;
  const cursor = (n: unknown) => typeof n === "number" && Number.isSafeInteger(n) && n >= 0 ? n : -1;
  const ids = data.meta?.message_bus_last_ids;
  const cursors = new Map<string, number>([
    ["/chat/new-channel", cursor(ids?.new_channel)],
    [`/chat/user-tracking-state/${userId}`, cursor(ids?.user_tracking_state)],
    [`/chat/bulk-user-tracking-state/${userId}`, cursor(ids?.bulk_user_tracking_state)],
    [`/chat/user-channel-mute/${userId}`, cursor(ids?.user_channel_mute)],
  ]);
  let unread = false;
  for (const channel of channels) {
    if (!Number.isSafeInteger(channel?.id) || channel.id <= 0) return null;
    if (channel.current_user_membership?.muted) continue;
    const state = tracking[channel.id];
    if (!Number.isSafeInteger(state?.unread_count) || state.unread_count < 0) return null;
    unread ||= state.unread_count > 0 || state.watched_threads_unread_count > 0;
    cursors.set(`/chat/${channel.id}/new-messages`, cursor(channel.meta?.message_bus_last_ids?.new_messages));
  }
  return { unread, cursors };
}

// Read receipts and new-message events invalidate the same server snapshot. Keeping
// one scheduled read also coalesces bursts from several channels or devices.
export function useDirectChatUnread(userId: number | undefined, username: string | undefined, paused: boolean): boolean {
  const owner = userId && username ? `${userId}:${username}` : "";
  const [snapshot, setSnapshot] = useState({ owner: "", unread: false });
  useEffect(() => {
    if (!owner || !userId || paused) {
      if (!owner) setSnapshot({ owner: "", unread: false });
      return;
    }
    let disposed = false;
    let reading = false;
    let confirmedUnread = false;
    let dirty = false;
    let nextAllowed = 0;
    let timer: ReturnType<typeof setTimeout>;
    const subscriptions = new Map<string, () => void>();
    function schedule(delay = 300) {
      clearTimeout(timer);
      if (disposed || document.hidden) return;
      if (reading) { dirty = true; return; }
      timer = setTimeout(read, Math.max(delay, nextAllowed - Date.now()));
    }
    async function read() {
      if (disposed || document.hidden) return;
      reading = true;
      dirty = false;
      let cooldown = 60_000;
      try {
        const next = parseDirectChatSnapshot(await fetchChatChannels(owner), userId!);
        if (!next || disposed) return;
        cooldown = 8_000;
        for (const [channel, unsub] of subscriptions) {
          if (!next.cursors.has(channel)) { unsub(); subscriptions.delete(channel); }
        }
        for (const [channel, cursor] of next.cursors) {
          if (!subscriptions.has(channel)) {
            const incoming = channel.endsWith("/new-messages");
            subscriptions.set(channel, discourseMessageBus.subscribe(channel, () => {
              if (!incoming || !confirmedUnread || reading) schedule();
            }, cursor));
          }
        }
        confirmedUnread = next.unread;
        setSnapshot({ owner, unread: next.unread });
      } catch (error) {
        if (error instanceof SiteError) cooldown = Math.max(cooldown, error.retryAfterMs || 0);
      } finally {
        reading = false;
        nextAllowed = Date.now() + cooldown;
        schedule(dirty ? 300 : 180_000);
      }
    }
    const resume = () => schedule();
    document.addEventListener("visibilitychange", resume);
    window.addEventListener("focus", resume);
    schedule(1500);
    return () => {
      disposed = true;
      clearTimeout(timer);
      document.removeEventListener("visibilitychange", resume);
      window.removeEventListener("focus", resume);
      subscriptions.forEach(unsub => unsub());
    };
  }, [owner, userId, paused]);
  return Boolean(owner && snapshot.owner === owner && snapshot.unread);
}
