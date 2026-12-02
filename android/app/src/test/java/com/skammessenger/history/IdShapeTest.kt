package com.skammessenger.history

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

/** IdShape answers exactly as the regexes it replaced. */
class IdShapeTest {
    private val alphabet="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-+/=.: TZé١\u0000"
    private fun near(rnd:Random,length:Int,from:String):String {
        val b=StringBuilder()
        repeat(length) { b.append(from[rnd.nextInt(from.length)]) }
        // Mostly valid strings with one character changed now and then, so both answers are seen often.
        if(rnd.nextInt(3)==0 && b.isNotEmpty())b.setCharAt(rnd.nextInt(b.length),alphabet[rnd.nextInt(alphabet.length)])
        return b.toString()
    }
    private fun same(shape:(CharSequence)->Boolean,regex:Regex,lengths:IntRange,from:String) {
        val rnd=Random(20261124)
        repeat(20_000) {
            val s=near(rnd,rnd.nextInt(lengths.first,lengths.last+1),from)
            assertEquals("'$s' against ${regex.pattern}",regex.matches(s),shape(s))
        }
    }
    private val b64="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-"

    @Test fun theFixedShapesAnswerAsTheirRegexes() {
        same(IdShape.ID_16::matches,Regex("[A-Za-z0-9_-]{21}[AQgw]"),20..24,b64)
        same(IdShape.KEY_32::matches,Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]"),41..45,b64)
        same(IdShape.CHARS_43::matches,Regex("[A-Za-z0-9_-]{43}"),41..45,b64)
        same(IdShape.SIG_86::matches,Regex("[A-Za-z0-9_-]{86}"),84..88,b64)
        same(IdShape.HEX_32::matches,Regex("[0-9a-f]{64}"),62..66,"0123456789abcdef")
        same(IdShape.b64(11)::matches,Regex("[A-Za-z0-9_-]{11}"),9..13,b64)
        same(IdShape.b64(1,100)::matches,Regex("[A-Za-z0-9_-]{1,100}"),0..102,b64)
        same(IdShape.b64(1,Int.MAX_VALUE)::matches,Regex("[A-Za-z0-9_-]+"),0..300,b64)
        // ASCII digits only on both sides here: the JVM's \d is ASCII, as IdShape.ISO is.
        same(IdShape.ISO::matches,Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z"),19..21,"0123456789-T:Z")
        same(IdShape.ISO::matches,Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z"),20..20,"2026-11-24T00:00:00Z")
    }
    @Test fun aRealTimeAndKeyPass() {
        assertEquals(true,IdShape.ISO.matches("2026-11-24T01:02:03Z"))
        assertEquals(false,IdShape.ISO.matches("2026-11-24T01:02:03.5Z"))
        assertEquals(false,IdShape.ISO.matches("٢026-11-24T01:02:03Z"))
        assertEquals(true,IdShape.KEY_32.matches("EjC8SG_0_Gjn7yCOqca-9MrUNKM8A4AUTSJthTCgksI"))
        assertEquals(false,IdShape.KEY_32.matches("EjC8SG_0_Gjn7yCOqca-9MrUNKM8A4AUTSJthTCgksJ"))
    }
    @Test fun theReceiptTimeCutsTheFractionAsTheRegexDid() {
        val rnd=Random(7)
        repeat(5_000) {
            val ms=rnd.nextLong(0L,4_102_444_800_000L).let { if(rnd.nextInt(4)==0)it-it%1000 else it }
            val expected=java.time.Instant.ofEpochMilli(ms).toString().replace(Regex("\\.\\d+Z$"),"Z")
            assertEquals(expected,com.skammessenger.ratchet.DeviceIdentityBuilder.time(ms))
        }
    }
}
