package com.skammessenger.spaces

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.skammessenger.spaces.VoiceSignal.Kind

class VoiceSignalTest {
    private val s="Q".repeat(20);private val ann="A".repeat(43);private val eve="E".repeat(43)
    private fun sig(kind:Kind,body:String="",sentAt:Long=1_000_000)=VoiceSignal(kind,104,s,sentAt,body)

    @Test fun wellFormed() {
        sig(Kind.JOIN).validate();sig(Kind.LEAVE).validate();sig(Kind.OFFER,"v=0\r\no=- 1 1 IN IP4 0.0.0.0").validate()
        sig(Kind.ICE,"candidate:1 1 udp 1 1.2.3.4 5 typ host").validate();sig(Kind.ICE).validate()
    }
    @Test fun malformedRefused() {
        for(bad in listOf(sig(Kind.JOIN,"x"),sig(Kind.OFFER,"hello"),sig(Kind.ICE,"x"),sig(Kind.OFFER,"v=0"+"a".repeat(VoiceSignal.MAX_BODY)),
                sig(Kind.JOIN).copy(group=0),sig(Kind.JOIN).copy(session="short"),sig(Kind.JOIN,sentAt=0),sig(Kind.OFFER,"v=0\u0000")))
            assertThrows(VoiceSignal.Invalid::class.java) { bad.validate() }
    }
    @Test fun onlyTheChannelsSessionAndMembers() {
        val members=listOf(ann);val now=1_000_000L
        assertTrue(sig(Kind.JOIN).accepted(ann,104,s,members,now))
        assertFalse(sig(Kind.JOIN).accepted(eve,104,s,members,now))                  // not in the channel's audience
        assertFalse(sig(Kind.JOIN).accepted(ann,105,s,members,now))                  // another channel
        assertFalse(sig(Kind.JOIN).accepted(ann,104,"R".repeat(20),members,now))      // an old session
        assertFalse(sig(Kind.JOIN).accepted(ann,104,s,members,now+VoiceSignal.MAX_AGE_MS+1)) // a stale join
        assertFalse(sig(Kind.JOIN).accepted(ann,104,s,members,now-VoiceSignal.MAX_AGE_MS-1)) // from the future
        assertTrue(sig(Kind.ICE).accepted(ann,104,s,members,now+10*VoiceSignal.MAX_AGE_MS)) // the age is only for joins
    }
}
