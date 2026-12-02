package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.history.NativeHistoryStore.ChatMark

/** Pure JVM tests of a group chat's marks on this device (vault family 48): ranges, forward-only marks, corrupt rows. */
class DmGroupChatMarksCodecTest {
    private val safe = 9007199254740991L
    private fun reject(code: VaultError, block: () -> Unit) {
        try { block(); fail("invalid group chat marks accepted") } catch (e: VaultException) { assertEquals(code, e.code) }
    }
    private fun wire(seen: Long, cleared: Long, muted: Long, capture: Long, version: Int = 1, tail: Boolean = false): ByteArray =
        VaultFormat.pack { int(version); long(seen); long(cleared); long(muted); long(capture); if (tail) int(0) }

    @Test fun roundTripsZerosAndBoundariesByteExactly() {
        for (v in listOf(DmGroupChatMarks(), DmGroupChatMarks(safe, safe, -1, 2), DmGroupChatMarks(1, 2, safe, 1))) {
            val raw = DmGroupChatMarksCodec.encode(v)
            assertArrayEquals(wire(v.seen, v.cleared, v.muted, v.capture), raw)
            assertEquals(v, DmGroupChatMarksCodec.decode(raw))
        }
    }

    @Test fun seenAndClearedOnlyMoveForwardTheMuteAndScreenshotsAreSet() {
        val start = DmGroupChatMarks(seen = 10, cleared = 5, muted = 0, capture = 0)
        assertEquals(start.copy(seen = 11), DmGroupChatMarksCodec.with(start, ChatMark.SEEN, 11))
        assertNull(DmGroupChatMarksCodec.with(start, ChatMark.SEEN, 10)); assertNull(DmGroupChatMarksCodec.with(start, ChatMark.SEEN, 3))
        assertEquals(start.copy(cleared = 20), DmGroupChatMarksCodec.with(start, ChatMark.CLEARED, 20))
        assertNull(DmGroupChatMarksCodec.with(start, ChatMark.CLEARED, 5))
        assertEquals(start.copy(muted = -1), DmGroupChatMarksCodec.with(start, ChatMark.MUTED, -1))
        assertEquals(start, DmGroupChatMarksCodec.with(start.copy(muted = 99), ChatMark.MUTED, 0))
        assertNull(DmGroupChatMarksCodec.with(start, ChatMark.MUTED, 0))
        assertEquals(start.copy(capture = 2), DmGroupChatMarksCodec.with(start, ChatMark.CAPTURE, 2))
    }

    @Test fun valuesOutsideAMarksRangeAreInvalidAndCorruptWhenStored() {
        for ((mark, at) in listOf(ChatMark.SEEN to -1L, ChatMark.CLEARED to safe + 1, ChatMark.MUTED to -2L, ChatMark.CAPTURE to 3L, ChatMark.CAPTURE to -1L))
            reject(VaultError.INVALID) { DmGroupChatMarksCodec.with(DmGroupChatMarks(), mark, at) }
        reject(VaultError.INVALID) { DmGroupChatMarksCodec.encode(DmGroupChatMarks(capture = 3)) }
        reject(VaultError.CORRUPT) { DmGroupChatMarksCodec.decode(wire(0, 0, -2, 0)) }
        reject(VaultError.CORRUPT) { DmGroupChatMarksCodec.decode(wire(0, 0, 0, 0, version = 2)) }
        reject(VaultError.CORRUPT) { DmGroupChatMarksCodec.decode(wire(0, 0, 0, 0, tail = true)) }
        reject(VaultError.CORRUPT) { DmGroupChatMarksCodec.decode(wire(0, 0, 0, 0).copyOf(12)) }
    }
}
