package do_.linux.lindo.core.network

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

internal data class DirectChatSnapshot(val unread: Boolean, val cursors: Map<String, Long>)

internal fun parseDirectChatSnapshot(root: JsonObject, userId: Int): DirectChatSnapshot? {
    val channels = root["direct_message_channels"] as? JsonArray ?: return null
    val tracking = (root["tracking"] as? JsonObject)?.get("channel_tracking") as? JsonObject ?: return null
    fun ids(obj: JsonObject?) = (obj?.get("meta") as? JsonObject)?.get("message_bus_last_ids") as? JsonObject
    fun cursor(obj: JsonObject?, name: String) =
        (obj?.get(name) as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 } ?: -1L
    val global = ids(root)
    val cursors = mutableMapOf(
        "/chat/new-channel" to cursor(global, "new_channel"),
        "/chat/user-tracking-state/$userId" to cursor(global, "user_tracking_state"),
        "/chat/bulk-user-tracking-state/$userId" to cursor(global, "bulk_user_tracking_state"),
        "/chat/user-channel-mute/$userId" to cursor(global, "user_channel_mute")
    )
    var unread = false
    for (item in channels) {
        val channel = item as? JsonObject ?: return null
        val id = (channel["id"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: return null
        val membership = channel["current_user_membership"] as? JsonObject
        if ((membership?.get("muted") as? JsonPrimitive)?.booleanOrNull == true) continue
        val state = tracking[id.toString()] as? JsonObject ?: return null
        val count = (state["unread_count"] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 } ?: return null
        val watched = (state["watched_threads_unread_count"] as? JsonPrimitive)?.intOrNull ?: 0
        if (count > 0 || watched > 0) unread = true
        cursors["/chat/$id/new-messages"] = cursor(ids(channel), "new_messages")
    }
    return DirectChatSnapshot(unread, cursors)
}

internal fun directChatUnreadUpdates(
    fetch: suspend () -> DirectChatSnapshot?,
    bus: DiscourseMessageBusClient = discourseMessageBus
) = flow {
    val changes = Channel<Unit>(Channel.CONFLATED)
    val alreadyUnread = AtomicBoolean(false)
    val subscriptions = mutableMapOf<String, () -> Unit>()
    try {
        delay(1500)
        while (true) {
            alreadyUnread.set(false)
            val snapshot = try {
                fetch()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (snapshot != null) {
                (subscriptions.keys - snapshot.cursors.keys).forEach { subscriptions.remove(it)?.invoke() }
                snapshot.cursors.forEach { (channel, cursor) ->
                    subscriptions.getOrPut(channel) {
                        val incoming = channel.endsWith("/new-messages")
                        bus.subscribe(channel, cursor) { _, _ ->
                            if (!incoming || !alreadyUnread.get()) changes.trySend(Unit)
                        }
                    }
                }
                alreadyUnread.set(snapshot.unread)
                emit(snapshot.unread)
            }
            // In-flight events stay conflated until the next permitted read.
            delay(if (snapshot == null) 60_000L else 8_000L)
            withTimeoutOrNull(180_000L) { changes.receive() }
        }
    } finally {
        subscriptions.values.forEach { it() }
        changes.close()
    }
}
