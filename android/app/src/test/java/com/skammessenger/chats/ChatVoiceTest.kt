package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatVoiceTest {
    @Test fun alwaysFortyBarsInRange() {
        for(levels in listOf(emptyList(),listOf(5),List(7) { it*100 },List(3000) { (it*37)%32767 })) {
            val bars=ChatVoice.waveform(levels)
            assertEquals(40,bars.size);assertTrue(bars.all { it in 0..255 })
        }
    }
    @Test fun theLoudestIsFullAndSilenceIsZero() {
        val bars=ChatVoice.waveform(List(40) { if(it==10)32767 else 0 })
        assertEquals(255,bars[10]);assertEquals(0,bars[0])
    }
    @Test fun aQuarterOfThePeakIsHalfHigh() = assertEquals(127,ChatVoice.waveform(List(40) { if(it==0)8000 else 2000 })[5])
    @Test fun aSilentRecordingStaysLow() = assertTrue(ChatVoice.waveform(List(40) { 1 }).all { it<10 })
}
