package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test

/** Links without the internet: the account's records for the direct link - pair key halves, attachments waiting for the server,
 * and what the server last said each contact takes - round trip, are bounded, and stay apart from another anchor. */
class NativeLinkRecordsTest {
    private class Records(anchorId:String?="a".repeat(64)) {
        val rows=LinkedHashMap<String,ByteArray>()
        private fun name(k:DmStateKey)=k.family.tag.toString()+"/"+k.fields.joinToString("/")
        val records:DmStateRecords=java.lang.reflect.Proxy.newProxyInstance(DmStateRecords::class.java.classLoader,arrayOf(DmStateRecords::class.java)) { _,method,args ->
            when(method.name) {
                "get"->{val k=args[0] as DmStateKey;rows[name(k)]?.let { DmStateCodec.payload(it,k) }}
                "put"->{val k=args[0] as DmStateKey;rows[name(k)]=DmStateCodec.record(k,(args[1] as ByteArray).copyOf());Unit}
                "delete"->{rows.remove(name(args[0] as DmStateKey));Unit}
                else->throw UnsupportedOperationException(method.name)
            }
        } as DmStateRecords
        fun anchor(id:String) { records.put(DmStateKey(DmStateFamily.ANCHOR),DmStateCodec.anchor(OlmAnchor(id,ByteArray(32){1},ByteArray(32){2}))) }
        init { if(anchorId!=null)anchor(anchorId) }
        fun count(family:DmStateFamily)=rows.keys.count { it.startsWith(family.tag.toString()+"/") }
    }
    private fun reject(block:()->Unit) { try { block();fail("accepted") } catch(_:VaultException) {} }
    private val peer="P".repeat(42)+"E"
    private fun media(n:Int)=n.toString().padStart(43,'m')

    @Test fun pairHalvesRoundTripPerDevice() {
        val r=Records();val pairs=NativeLinkPairs(r.records)
        assertTrue(pairs.get(peer).isEmpty())
        val device="d".repeat(21)+"A"
        pairs.put(peer,listOf(LinkHalves(device,ByteArray(32){5},null,0L)))
        val one=pairs.get(peer).single();assertEquals(device,one.device);assertArrayEquals(ByteArray(32){5},one.mine);assertNull(one.theirs);assertEquals(0L,one.toldAt)
        pairs.put(peer,listOf(LinkHalves(device,ByteArray(32){5},ByteArray(32){6},7L)))
        val two=pairs.get(peer).single();assertArrayEquals(ByteArray(32){6},two.theirs);assertEquals(7L,two.toldAt)
        reject { pairs.put(peer,listOf(LinkHalves(device,ByteArray(31),null,0L))) }
        reject { pairs.put(peer,listOf(LinkHalves(device,ByteArray(32),null,0L),LinkHalves(device,ByteArray(32),null,0L))) }
        reject { pairs.get("not an account") }
        // «Только интернет»: the halves go; a direct way chosen again starts a new pair.
        pairs.forget(peer);assertTrue(pairs.get(peer).isEmpty());assertEquals(0,r.count(DmStateFamily.LINK_PAIR))
        pairs.forget(peer)
    }

    @Test fun uploadsKeepOrderAreBoundedAndEmptyRemovesTheRecord() {
        val r=Records();val uploads=NativeLinkUploads(r.records)
        assertTrue(uploads.get().isEmpty())
        uploads.put(listOf(media(1) to "photo",media(2) to "voice"))
        assertEquals(listOf(media(1) to "photo",media(2) to "voice"),uploads.get())
        assertEquals(1,r.count(DmStateFamily.LINK_UPLOADS))
        uploads.put(emptyList());assertTrue(uploads.get().isEmpty());assertEquals(0,r.count(DmStateFamily.LINK_UPLOADS))
        reject { uploads.put(listOf(media(1) to "avatar")) }
        reject { uploads.put(listOf("short" to "photo")) }
        reject { uploads.put(listOf(media(1) to "photo",media(1) to "file")) }
        reject { uploads.put((0..NativeLinkUploads.MAX).map { media(it) to "file" }) }
        uploads.put((1..NativeLinkUploads.MAX).map { media(it) to "file" });assertEquals(NativeLinkUploads.MAX,uploads.get().size)
    }

    @Test fun permitsRoundTripAndAnotherAnchorSeesNone() {
        val r=Records();val permits=NativeLinkPermits(r.records)
        assertNull(permits.get(peer))
        permits.put(peer,1 or 2,100L);assertEquals(3,permits.get(peer))
        permits.put(peer,0,200L);assertEquals(0,permits.get(peer))
        reject { permits.put(peer,8,0L) }
        reject { permits.put(peer,1,-1L) }
        // A new anchor (the account's history began anew) isolates what was kept under the old one.
        r.anchor("b".repeat(64));assertNull(permits.get(peer));assertTrue(NativeLinkUploads(r.records).get().isEmpty())
    }

    @Test fun modesKeepWhenChosenAndReadTheFirstFormat() {
        val r=Records();val modes=NativeLinkModes(r.records)
        assertEquals(0L,modes.get(peer));assertEquals(0L,modes.since(peer))
        modes.put(peer,2L,1234L);assertEquals(2L,modes.get(peer));assertEquals(1234L,modes.since(peer))
        modes.put(peer,0L,99L);assertEquals(0L,modes.get(peer));assertEquals(0,r.count(DmStateFamily.LINK_MODE))
        reject { modes.put(peer,5L,0L) };reject { modes.put(peer,2L,-1L) }
        // A record of the first format (no time) still reads.
        val k=DmStateKey(DmStateFamily.LINK_MODE,listOf("a".repeat(64),peer))
        r.records.put(k,VaultFormat.pack { int(1);long(3L) });assertEquals(3L,modes.get(peer));assertEquals(0L,modes.since(peer))
    }

    @Test fun theChosenListIsMadeOnceAndFollowsEveryWay() {
        val r=Records();val modes=NativeLinkModes(r.records);val other="Q".repeat(42)+"E"
        // Not made yet: nothing is kept for it, a way's change writes only the way.
        modes.put(peer,3L,1L);assertNull(modes.chosen());assertEquals(1,r.count(DmStateFamily.LINK_MODE))
        modes.makeChosen(listOf(peer));assertEquals(listOf(peer),modes.chosen())
        modes.put(other,2L,2L);assertEquals(listOf(peer,other),modes.chosen())
        modes.put(other,4L,3L);assertEquals(listOf(peer,other),modes.chosen())
        modes.put(peer,0L,4L);assertEquals(listOf(other),modes.chosen())
        modes.put(other,0L,5L);assertEquals(emptyList<String>(),modes.chosen())
        reject { modes.makeChosen(listOf(peer,peer)) };reject { modes.makeChosen(listOf("short")) }
        // Another anchor has no list of its own.
        r.anchor("b".repeat(64));assertNull(modes.chosen())
    }

    @Test fun anInvitationIsShownWithoutAWayOrForTheOtherMedium() {
        assertTrue(linkWaysDiffer(0L,2L));assertTrue(linkWaysDiffer(0L,4L))
        assertTrue(linkWaysDiffer(2L,3L));assertTrue(linkWaysDiffer(3L,2L))
        assertFalse(linkWaysDiffer(2L,2L));assertFalse(linkWaysDiffer(2L,4L));assertFalse(linkWaysDiffer(4L,2L));assertFalse(linkWaysDiffer(4L,4L))
    }

    @Test fun nothingIsKeptWithoutAnAnchor() {
        val r=Records(anchorId=null)
        assertNull(NativeLinkPermits(r.records).get(peer))
        reject { NativeLinkPermits(r.records).put(peer,1,0L) }
        reject { NativeLinkUploads(r.records).put(listOf(media(1) to "photo")) }
        assertTrue(NativeLinkPairs(r.records).get(peer).isEmpty())
    }
}
