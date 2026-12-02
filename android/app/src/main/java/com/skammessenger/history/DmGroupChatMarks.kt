package com.skammessenger.history

/**
 * This device's marks of one v2 group chat (2026-10-07), the group twin of the direct chat marks (NativeHistoryStore.ChatMark):
 * [seen] up to which message time this device has shown the chat (the chat list counts unread messages after it), [cleared]
 * before which time the chat was cleared here (older messages stay hidden), both only forward; [muted] until when (0 not
 * muted, -1 for good) and the screenshot choice [capture] (0 as in the app, 1 allowed, 2 refused), set freely. Kept in the
 * vault (family 48), never in device storage; nothing is sent.
 */
internal data class DmGroupChatMarks(val seen: Long = 0, val cleared: Long = 0, val muted: Long = 0, val capture: Long = 0)

/** Version 1: int version, long seen, long cleared, long muted, long capture. */
internal object DmGroupChatMarksCodec {
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    /** The values each mark takes, as the direct chat marks. */
    fun range(mark: NativeHistoryStore.ChatMark): LongRange = when (mark) {
        NativeHistoryStore.ChatMark.MUTED -> -1L..SAFE
        NativeHistoryStore.ChatMark.CAPTURE -> 0L..2L
        NativeHistoryStore.ChatMark.LINK -> 0L..3L
        NativeHistoryStore.ChatMark.GONE -> 0L..1L
        else -> 0L..SAFE
    }
    fun validate(value: DmGroupChatMarks) {
        demand(value.seen in range(NativeHistoryStore.ChatMark.SEEN) && value.cleared in range(NativeHistoryStore.ChatMark.CLEARED) &&
            value.muted in range(NativeHistoryStore.ChatMark.MUTED) && value.capture in range(NativeHistoryStore.ChatMark.CAPTURE), VaultError.INVALID)
    }
    fun encode(value: DmGroupChatMarks): ByteArray {
        validate(value)
        return VaultFormat.pack { int(VERSION); long(value.seen); long(value.cleared); long(value.muted); long(value.capture) }
    }
    fun decode(raw: ByteArray): DmGroupChatMarks {
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val value = DmGroupChatMarks(d.long(), d.long(), d.long(), d.long())
        d.end()
        try { validate(value) } catch (e: VaultException) { throw VaultException(VaultError.CORRUPT) }
        return value
    }
    /** [current] with one mark set to [at]: seen and cleared only move forward (null when nothing changes), the rest freely. */
    fun with(current: DmGroupChatMarks, mark: NativeHistoryStore.ChatMark, at: Long): DmGroupChatMarks? {
        demand(at in range(mark), VaultError.INVALID)
        return when (mark) {
            NativeHistoryStore.ChatMark.SEEN -> if (at > current.seen) current.copy(seen = at) else null
            NativeHistoryStore.ChatMark.CLEARED -> if (at > current.cleared) current.copy(cleared = at) else null
            NativeHistoryStore.ChatMark.MUTED -> if (at != current.muted) current.copy(muted = at) else null
            NativeHistoryStore.ChatMark.CAPTURE -> if (at != current.capture) current.copy(capture = at) else null
            // A group has no link choice (stage 1 is direct chats only).
            NativeHistoryStore.ChatMark.LINK -> throw VaultException(VaultError.INVALID)
            // A group is closed, not deleted (its own state).
            NativeHistoryStore.ChatMark.GONE -> throw VaultException(VaultError.INVALID)
            // A group has no calls (they are direct chats' only).
            NativeHistoryStore.ChatMark.CALLS -> throw VaultException(VaultError.INVALID)
        }
    }
}
