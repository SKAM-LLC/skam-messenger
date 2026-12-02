package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Test

/** NativePotsScreen.amount against public/js/pot-protocol.js potAmount (6 decimals, trailing zeros dropped). */
class PotAmountTest {
    @Test fun wholeAndPartsAsThePage() {
        assertEquals("0",NativePotsScreen.amount("0"));assertEquals("1",NativePotsScreen.amount("1000000"))
        assertEquals("1.5",NativePotsScreen.amount("1500000"));assertEquals("0.000001",NativePotsScreen.amount("1"))
        assertEquals("123456789.12",NativePotsScreen.amount("123456789120000"))
    }
    @Test fun anythingElseIsADash() {
        assertEquals("—",NativePotsScreen.amount(null));assertEquals("—",NativePotsScreen.amount("-1"));assertEquals("—",NativePotsScreen.amount("1.5"))
    }
}
