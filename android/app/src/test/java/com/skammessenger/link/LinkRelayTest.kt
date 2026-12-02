package com.skammessenger.link

import org.junit.Assert.*
import org.junit.Test

/** Offline stage 3а and version 2 (2026-11-27, with the security review's fixes):
 * the carried packet - its envelope sealed for the receiving device, the box for the server beside it - its route tag and the
 * carrier's store with its limits. */
class LinkRelayTest {
    private val key=ByteArray(32) { it.toByte() }
    private val sig="s".repeat(86)
    private var now=1_800_000_000_000L
    private fun packet(text:String="{\"v\":2}",hops:Int=2,ttl:Long=LinkRelay.TTL_MS/2,gate:ByteArray?=null):LinkRelay.Packet {
        val tag=LinkRelay.tag(key);val at=now+ttl
        return LinkRelay.Packet(tag,hops,at,LinkRelay.seal(key,tag,at,sig,text)!!,gate)
    }
    private fun opened(p:LinkRelay.Packet)=LinkRelay.open(key,p.tag,p.expiresAt,p.body)

    @Test fun theEnvelopeIsSealedForTheDeviceAndOpensOnlyThere() {
        val text="{\"from\":{\"account\":\"A\"},\"to\":{\"account\":\"B\"},\"text\":\"привет\"}"
        val p=packet(text)
        assertFalse("no account in sight",String(p.body,Charsets.ISO_8859_1).contains("account"))
        assertEquals(sig to text,opened(p))
        assertNull("another pair",LinkRelay.open(ByteArray(32),p.tag,p.expiresAt,p.body))
        assertNull("the expiry is bound",LinkRelay.open(key,p.tag,p.expiresAt+1,p.body))
        assertNull("the tag is bound",LinkRelay.open(key,LinkRelay.tag(key),p.expiresAt,p.body))
        val altered=p.body.copyOf().also { it[it.size-1]=(it[it.size-1].toInt() xor 1).toByte() }
        assertNull("altered",LinkRelay.open(key,p.tag,p.expiresAt,altered))
        assertFalse("a fresh nonce each time",LinkRelay.seal(key,p.tag,p.expiresAt,sig,text)!!.contentEquals(LinkRelay.seal(key,p.tag,p.expiresAt,sig,text)!!))
        assertNull(LinkRelay.seal(key,p.tag,p.expiresAt,sig,"x".repeat(LinkRelay.MAX_BYTES+1)))
        assertNull(LinkRelay.seal(key,p.tag,p.expiresAt,"",text))
        assertNull(LinkRelay.seal(key,p.tag,p.expiresAt,"a b",text))
        assertEquals("x".repeat(LinkRelay.MAX_BYTES),LinkRelay.open(key,p.tag,p.expiresAt,LinkRelay.seal(key,p.tag,p.expiresAt,sig,"x".repeat(LinkRelay.MAX_BYTES))!!)!!.second)
    }

    @Test fun sizesShowOnlyWholeBlocks() {
        val short=packet("a");val longer=packet("a".repeat(300))
        assertEquals("a and 300 letters look the same",short.body.size,longer.body.size)
        assertEquals(0,(short.body.size-12-16)%LinkRelay.PAD)
        assertTrue(packet("b".repeat(LinkRelay.PAD)).body.size>short.body.size)
        val g1=LinkRelay.gatePlain(sig,"{\"e\":1}",now);val g2=LinkRelay.gatePlain(sig,"{\"e\":\"${"x".repeat(200)}\"}",now)
        assertEquals(g1.size,g2.size);assertEquals(0,g1.size%LinkRelay.PAD)
    }

    @Test fun theServersBoxHoldsTheEnvelopeItsSignatureAndTheHour() {
        val o=org.json.JSONObject(String(LinkRelay.gatePlain(sig,"{\"e\":1}",now+1234),Charsets.UTF_8).trimEnd())
        assertEquals(setOf("v","sig","envelope","at"),o.keys().asSequence().toSet())
        assertEquals(1,o.getInt("v"));assertEquals(sig,o.getString("sig"));assertEquals("{\"e\":1}",o.getString("envelope"))
        assertEquals("the hour only",LinkRelay.hour(now)*3_600_000L,o.getLong("at"))
    }

    @Test fun aPacketRoundTripsAndOddOnesAreRefused() {
        for(gate in listOf(null,ByteArray(120) { 7 })) {
            val p=packet("{\"text\":\"привет\"}",gate=gate)
            val back=LinkRelay.decode(LinkRelay.encode(p)!!)!!
            assertArrayEquals(p.tag,back.tag);assertEquals(p.hops,back.hops);assertEquals(p.expiresAt,back.expiresAt)
            assertArrayEquals(p.body,back.body);assertEquals(gate==null,back.gate==null);gate?.let { assertArrayEquals(it,back.gate) }
            assertEquals(p.id,back.id);assertEquals("{\"text\":\"привет\"}",opened(back)!!.second)
            assertEquals(p.wireSize,LinkRelay.encode(p)!!.size)
        }
        assertNull(LinkRelay.encode(packet(hops=LinkRelay.MAX_HOPS+1)))
        assertNull("a box too small",LinkRelay.encode(packet(gate=ByteArray(10))))
        assertNull("a box too big",LinkRelay.encode(packet(gate=ByteArray(LinkRelay.GATE_MAX+1))))
        val big=packet("x".repeat(LinkRelay.MAX_BYTES),gate=ByteArray(LinkRelay.GATE_MAX-LinkRelay.BODY_MAX+1))
        assertNull("over one frame together",LinkRelay.encode(big))
        assertNotNull("the body alone fits",LinkRelay.encode(big.withoutGate()))
        assertTrue("every packet fits one frame",LinkRelay.encode(big.withoutGate())!!.size+1<=32*1024)
        val raw=LinkRelay.encode(packet(gate=ByteArray(60)))!!
        assertNull(LinkRelay.decode(raw.copyOf(20)))
        assertNull("cut short",LinkRelay.decode(raw.copyOf(raw.size-1)))
        assertNull("trailing bytes",LinkRelay.decode(raw+byteArrayOf(0)))
        assertNull("version 1",LinkRelay.decode(byteArrayOf(1)+raw.copyOfRange(1,raw.size)))
        assertNull("over one frame",LinkRelay.decode(ByteArray(LinkRelay.FRAME_MAX+1).also { it[0]=raw[0] }))
        val p=packet(gate=ByteArray(60))
        assertNull(p.withoutGate().gate);assertEquals("the same message",p.id,p.withoutGate().id);assertEquals(p.id,p.next().id)
    }

    @Test fun theTagIsNewEachTimeAndOnlyItsPairKnowsIt() {
        val a=LinkRelay.tag(key);val b=LinkRelay.tag(key)
        assertEquals(LinkRelay.TAG,a.size)
        assertFalse("two packets of one pair look unrelated",a.contentEquals(b))
        assertTrue(LinkRelay.matches(key,a));assertTrue(LinkRelay.matches(key.copyOf(),b))
        assertFalse(LinkRelay.matches(ByteArray(32),a))
        assertFalse(LinkRelay.matches(key,a.copyOf().also { it[15]=(it[15].toInt() xor 1).toByte() }))
        assertFalse(LinkRelay.matches(key,a.copyOf(8)))
    }

    @Test fun theStoreCarriesOnceToEachOtherContactAndKeepsItsLimits() {
        val store=LinkRelay.Store { now }
        val p=packet()
        assertTrue(store.accept(p,"A/1"))
        assertFalse("met before",store.accept(p,"B/1"))
        assertFalse("met before, another hop count",store.accept(p.next(),"B/1"))
        assertTrue("not back to where it came from",store.due("A/1").isEmpty())
        assertEquals(1,store.due("C/1").size)
        assertTrue("sent once",store.due("C/1").isEmpty())
        assertFalse("no hops left",store.accept(packet("{\"n\":1}",hops=-1),"A/1"))
        assertFalse("out of time",store.accept(packet("{\"n\":2}",ttl=-1),"A/1"))
        assertTrue("a clock a few minutes ahead",store.accept(packet("{\"n\":4}",ttl=LinkRelay.TTL_MS+5*60_000L),"A/1"))
        assertFalse("dated too far ahead",store.accept(packet("{\"n\":3}",ttl=LinkRelay.TTL_MS*2),"A/1"))
        // One contact's hourly share.
        var taken=2
        for(i in 0 until LinkRelay.PER_NEIGHBOUR_HOUR+5) if(store.accept(packet("{\"i\":$i}"),"A/1"))taken++
        assertEquals(LinkRelay.PER_NEIGHBOUR_HOUR,taken)
        now+=3_600_000L
        assertTrue("a new hour",store.accept(packet("{\"later\":1}"),"A/1"))
        // Expired ones go.
        now+=2*LinkRelay.TTL_MS
        assertTrue(store.due("D/1").isEmpty());assertEquals(0,store.count())
    }

    @Test fun theStoreDropsTheOldestWhenFull() {
        val store=LinkRelay.Store { now }
        for(i in 0 until LinkRelay.STORE_COUNT+10) assertTrue(store.accept(packet("{\"i\":$i}"),null))
        assertEquals(LinkRelay.STORE_COUNT,store.count())
        assertEquals("{\"i\":10}",opened(store.due("X/1").first())!!.second)
        store.clear()
        assertEquals(0,store.count())
    }

    @Test fun theGatewayHandsEachBoxOnceAndKeepsTheEnvelopeWhenTheBoxIsRefused() {
        val store=LinkRelay.Store { now }
        val boxed=packet("{\"b\":1}",gate=ByteArray(80) { 1 });val plain=packet("{\"b\":2}");val refused=packet("{\"b\":3}",gate=ByteArray(80) { 2 })
        assertTrue(store.accept(boxed,"A/1"));assertTrue(store.accept(plain,"A/1"));assertTrue(store.accept(refused,"A/1"))
        assertEquals("only packets with a box",listOf(boxed.id,refused.id),store.forGateway().map { it.id })
        assertTrue("handed once at a time",store.forGateway().isEmpty())
        store.gatewayLater(boxed.id)
        assertEquals("not now: offered again",listOf(boxed.id),store.forGateway().map { it.id })
        store.delivered(boxed.id)
        assertFalse("taken by the server: no longer carried",store.keeps(boxed.id))
        store.dropGate(refused.id)
        assertTrue("the box refused: the envelope is still carried",store.keeps(refused.id))
        assertTrue(store.forGateway().isEmpty())
        val due=store.due("C/1")
        assertEquals(listOf(plain.id,refused.id),due.map { it.id })
        assertNull("carried on without its box",due.last().gate)
        assertFalse("still met before",store.accept(boxed,"B/1"))
    }

    @Test fun aBlindPacketLooksLikeASealedOneAndNoDeviceTakesIt() {
        for(text in listOf("{\"e\":1}","x".repeat(700),"x".repeat(LinkRelay.MAX_BYTES))) {
            val (tag,body)=LinkRelay.blind(sig,text)!!
            assertEquals(LinkRelay.TAG,tag.size)
            assertEquals("the same length as a sealed one",LinkRelay.seal(key,LinkRelay.tag(key),now,sig,text)!!.size,body.size)
            assertFalse(LinkRelay.matches(key,tag))
            val p=LinkRelay.Packet(tag,2,now+LinkRelay.TTL_MS/2,body,ByteArray(600) { 3 })
            assertNotNull("travels as any packet",LinkRelay.decode(LinkRelay.encode(p)!!))
            assertNull("opens for nobody",LinkRelay.open(key,tag,p.expiresAt,body))
        }
        assertFalse(LinkRelay.blind(sig,"{\"e\":1}")!!.second.contentEquals(LinkRelay.blind(sig,"{\"e\":1}")!!.second))
        assertNull(LinkRelay.blind(sig,"x".repeat(LinkRelay.MAX_BYTES+1)))
        assertNull(LinkRelay.blind("",""))
        assertNull(LinkRelay.blind("a b","{}"))
    }

    @Test fun aContactWhoseBoxesAreRefusedStopsCostingTheHandOver() {
        val store=LinkRelay.Store { now }
        repeat(LinkRelay.REFUSED_HOUR) { i ->
            val p=packet("{\"junk\":$i}",gate=ByteArray(80));assertTrue(store.accept(p,"J/1"))
            assertEquals(listOf(p.id),store.forGateway().map { it.id });store.dropGate(p.id) }
        val more=packet("{\"junk\":\"more\"}",gate=ByteArray(80));val other=packet("{\"fine\":1}",gate=ByteArray(80))
        assertTrue(store.accept(more,"J/1"));assertTrue(store.accept(other,"K/1"))
        assertEquals("only the other contact's box",listOf(other.id),store.forGateway().map { it.id })
        assertTrue("still carried",store.keeps(more.id))
        now+=3_600_000L
        assertEquals("a new hour",listOf(more.id),store.forGateway().map { it.id })
    }
}
