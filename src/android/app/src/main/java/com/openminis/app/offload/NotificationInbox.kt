package com.openminis.app.offload

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * [T-android-notification-summary] In-process inbox of notifications the
 * listener has seen since this process started.
 *
 * Deliberately memory-only: notification bodies can contain verification
 * codes and private messages, so nothing here is ever written to disk. A
 * process restart (or the user revoking notification access) leaves it empty.
 */
object NotificationInbox {

    data class Entry(
        val packageName: String,
        val appName: String,
        val title: String,
        val text: String,
        val postedAt: Long,
    )

    /** The tool exposes at most 20; the cache keeps a little more history. */
    const val MAX_ENTRIES = 50

    /**
     * [T-conditional-trigger] Emitted right after [add] stores a new entry --
     * i.e. the same point `MinisNotificationListenerService.recordToInbox()`
     * already calls into. [ScheduledConditionTriggers] subscribes to this
     * for `NotificationKeyword` / `NotificationSemantic` leaves (PLAN sec.4).
     * `extraBufferCapacity=8` + DROP_OLDEST: a burst of notifications must
     * never suspend (or block) the notification listener's own callback
     * thread -- losing the odd duplicate event under a true flood is an
     * acceptable trade against stalling notification delivery.
     */
    private val _events = MutableSharedFlow<Entry>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<Entry> = _events

    private val entries = ArrayDeque<Entry>()

    @Synchronized
    fun add(entry: Entry) {
        if (entry.title.isBlank() && entry.text.isBlank()) return
        // A notification that updates in place would otherwise fill the box
        // with copies of the same message.
        entries.removeAll {
            it.packageName == entry.packageName &&
                it.title == entry.title &&
                it.text == entry.text
        }
        entries.addFirst(entry)
        while (entries.size > MAX_ENTRIES) entries.removeLast()
        // [T-conditional-trigger] tryEmit is non-suspending and safe to call
        // from inside this @Synchronized block (no coroutine involved on
        // either side of a SharedFlow emit with buffer capacity > 0).
        _events.tryEmit(entry)
    }

    @Synchronized
    fun recent(limit: Int = 5): List<Entry> =
        entries.take(limit.coerceIn(1, MAX_ENTRIES))

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() = entries.clear()
}
