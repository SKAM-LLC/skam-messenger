package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Base64

/** Pure JVM shape tests only; no signature verification, native seal, storage or delivery claims. */
class DmDeliveryStopCodecTest {
    private val safe=9007199254740991L
    private val window=604800000L
    private fun id(n:Int)=Base64.getUrlEncoder().withoutPadding().encodeToString(ByteBuffer.allocate(16).putInt(n).array())
    private val local get()=DmDeliveryStop(id(1),1,id(2),0,"a".repeat(64),id(3),"b".repeat(64),
        "A".repeat(43),id(4),1,1,0,window,DmDeliveryStopReason.LOCAL_WINDOW_ENDED)
    private val revoked get()=local.copy(reason=DmDeliveryStopReason.RECIPIENT_REVOKED,stoppedAt=0,
        listText=" \r\n{\"devices\":[]}\t\n",listSig="_".repeat(85)+"w")
    private fun wire(v:DmDeliveryStop=local,version:Int=1,reason:Int=v.reason.code,
        pair:Int=if(v.listText!=null || v.listSig!=null)1 else 0)=VaultFormat.pack {
        int(version);text(v.sourceDevice);long(v.sourceEpoch);text(v.logicalId);int(v.index)
        text(v.manifestDigest);text(v.envelopeId);text(v.envelopeDigest);text(v.account);text(v.device)
        long(v.epoch);long(v.msgId);long(v.admittedAt);long(v.stoppedAt);int(reason);int(pair)
        if(pair==1) { text(v.listText ?: "");text(v.listSig ?: "") }
    }
    private fun reject(code:VaultError,block:()->Unit) {
        try { block();fail("invalid stop shape accepted") } catch(e:VaultException) { assertEquals(code,e.code) }
    }
    private fun bad(v:DmDeliveryStop) {
        reject(VaultError.INVALID) { DmDeliveryStopCodec.validate(v) }
        reject(VaultError.INVALID) { DmDeliveryStopCodec.encode(v) }
        reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(wire(v)) }
    }
    private fun roundTrip(v:DmDeliveryStop):ByteArray {
        DmDeliveryStopCodec.validate(v);val raw=DmDeliveryStopCodec.encode(v)
        assertArrayEquals(wire(v),raw);assertEquals(v,DmDeliveryStopCodec.decode(raw))
        assertArrayEquals(raw,DmDeliveryStopCodec.encode(DmDeliveryStopCodec.decode(raw)));return raw
    }
    private fun fields(raw:ByteArray):List<Pair<Int,Int>> {
        val scan=ByteBuffer.wrap(raw);val fields=ArrayList<Pair<Int,Int>>()
        fun text(max:Int) { fields.add(scan.position() to max);val n=scan.int;scan.position(scan.position()+n) }
        assertEquals(1,scan.int);text(22);scan.long;text(22);scan.int
        text(64);text(22);text(64);text(43);text(22)
        repeat(4) { scan.long };scan.int
        if(scan.int==1) { text(8192);text(86) }
        assertFalse(scan.hasRemaining());return fields
    }
    private fun replaceText(raw:ByteArray,offset:Int,payload:ByteArray):ByteArray {
        val n=ByteBuffer.wrap(raw,offset,4).int
        return raw.copyOfRange(0,offset)+VaultFormat.pack { bytes(payload) }+raw.copyOfRange(offset+4+n,raw.size)
    }

    @Test fun bothReasonsRetainEveryScopeFieldAtSafeBoundariesWithExactV1Order() {
        assertEquals(10240,DmDeliveryStopCodec.MAX_BYTES)
        assertEquals(1,DmDeliveryStopReason.LOCAL_WINDOW_ENDED.code)
        assertEquals(2,DmDeliveryStopReason.RECIPIENT_REVOKED.code)
        assertEquals(343,roundTrip(local).size)
        roundTrip(local.copy(sourceEpoch=1000000000,epoch=1000000000,index=62,msgId=safe,
            admittedAt=safe-window,stoppedAt=safe))
        val future=revoked.copy(sourceDevice=id(10),sourceEpoch=999999999,logicalId=id(11),index=62,
            manifestDigest="0123456789abcdef".repeat(4),envelopeId=id(12),envelopeDigest="f".repeat(64),
            account="_".repeat(42)+"8",device=id(13),epoch=1000000000,msgId=safe,admittedAt=safe,stoppedAt=0)
        roundTrip(future) // Revocation chronology/generation/scope authority is deliberately external.
        val d=VaultFormat.Decoder(wire(future))
        assertEquals(1,d.int());assertEquals(future.sourceDevice,d.text(22));assertEquals(future.sourceEpoch,d.long())
        assertEquals(future.logicalId,d.text(22));assertEquals(62,d.int());assertEquals(future.manifestDigest,d.text(64))
        assertEquals(future.envelopeId,d.text(22));assertEquals(future.envelopeDigest,d.text(64))
        assertEquals(future.account,d.text(43));assertEquals(future.device,d.text(22));assertEquals(future.epoch,d.long())
        assertEquals(safe,d.long());assertEquals(safe,d.long());assertEquals(0L,d.long())
        assertEquals(2,d.int());assertEquals(1,d.int());assertEquals(future.listText,d.text(8192))
        assertEquals(future.listSig,d.text(86));d.end()
    }

    @Test fun localWindowIsExactlySevenDaysAndRejectsReversalWithoutOverflow() {
        roundTrip(local.copy(admittedAt=1234,stoppedAt=1234+window))
        roundTrip(local.copy(stoppedAt=safe))
        bad(local.copy(stoppedAt=window-1));bad(local.copy(admittedAt=1,stoppedAt=0))
        bad(local.copy(admittedAt=safe,stoppedAt=safe))
        bad(local.copy(admittedAt=safe-window+1,stoppedAt=safe))
        roundTrip(local.copy(admittedAt=safe-window,stoppedAt=safe))
    }

    @Test fun epochIndexMsgAndTimesMapModelInvalidToWireCorrupt() {
        for(n in listOf(Long.MIN_VALUE,-1L,0L,1000000001L,safe,Long.MAX_VALUE)) {
            bad(local.copy(sourceEpoch=n));bad(local.copy(epoch=n))
        }
        for(n in listOf(Int.MIN_VALUE,-1,63,Int.MAX_VALUE))bad(local.copy(index=n))
        for(n in listOf(Long.MIN_VALUE,-1L,0L,safe+1,Long.MAX_VALUE))bad(local.copy(msgId=n))
        for(n in listOf(Long.MIN_VALUE,-1L,safe+1,Long.MAX_VALUE)) {
            bad(revoked.copy(admittedAt=n));bad(revoked.copy(stoppedAt=n))
        }
    }

    @Test fun canonicalIdsAccountsDigestsAnd64ByteSignatureSuffixesAreStrict() {
        for(suffix in "AQgw") {
            val canonical="_".repeat(21)+suffix
            roundTrip(local.copy(sourceDevice=canonical,logicalId=canonical,envelopeId=canonical,device=canonical))
            roundTrip(revoked.copy(listSig="-".repeat(85)+suffix))
        }
        for(suffix in "AEIMQUYcgkosw048")roundTrip(local.copy(account="_".repeat(42)+suffix))
        val ids=listOf("","A".repeat(21),"A".repeat(23),"A".repeat(21)+"B",id(1)+"=",
            "+"+id(1).drop(1),"/"+id(1).drop(1)," "+id(1).drop(1),"\uFEFF"+id(1).drop(1),"A".repeat(21)+"\n")
        for(s in ids) {
            bad(local.copy(sourceDevice=s));bad(local.copy(logicalId=s))
            bad(local.copy(envelopeId=s));bad(local.copy(device=s))
        }
        for(s in listOf("","A".repeat(42),"A".repeat(44),"A".repeat(42)+"B",
            "+"+"A".repeat(42),"é"+"A".repeat(42),"\uFEFF"+"A".repeat(42)))bad(local.copy(account=s))
        for(s in listOf("","a".repeat(63),"a".repeat(65),"A".repeat(64),"g".repeat(64),"a".repeat(63)+"\n")) {
            bad(local.copy(manifestDigest=s));bad(local.copy(envelopeDigest=s))
        }
        for(s in listOf("","A".repeat(85),"A".repeat(87),"A".repeat(85)+"B","A".repeat(85)+"=",
            "+"+"A".repeat(85),"/"+"A".repeat(85),"\uFEFF"+"A".repeat(85),"A".repeat(85)+"\n"))
            bad(revoked.copy(listSig=s))
    }

    @Test fun reasonAndOptionalPairCannotBeMixedOrPartiallyPresent() {
        bad(local.copy(listText="x"));bad(local.copy(listSig=revoked.listSig))
        bad(local.copy(listText="x",listSig=revoked.listSig))
        bad(revoked.copy(listText=null));bad(revoked.copy(listSig=null))
        bad(revoked.copy(listText=null,listSig=null));bad(revoked.copy(listText=""));bad(revoked.copy(listSig=""))
        for(code in listOf(Int.MIN_VALUE,-1,0,3,Int.MAX_VALUE))
            reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(wire(reason=code)) }
        for(pair in listOf(Int.MIN_VALUE,-1,2,Int.MAX_VALUE))
            reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(wire(pair=pair)) }
        reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(wire(local,pair=1)) }
        reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(wire(revoked,pair=0)) }
        val prefix=wire(revoked).copyOf(343)
        reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(prefix+VaultFormat.pack { text("x") }) }
        reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(prefix+VaultFormat.pack { text(revoked.listSig!!) }) }
    }

    @Test fun listByteMaximumIsInclusiveAndCharacterBoundRunsBeforeStrictUtf8Encoding() {
        for(text in listOf("x".repeat(8192),"я".repeat(4096),"\uD83D\uDE00".repeat(2048)))
            assertEquals(8629,roundTrip(revoked.copy(listText=text)).size)
        for(text in listOf("","x".repeat(8193),"я".repeat(4097),"\uD83D\uDE00".repeat(2049)))
            bad(revoked.copy(listText=text))
        for(text in listOf("\uD800","\uDC00","a\uD800b","x".repeat(100000))) {
            reject(VaultError.INVALID) { DmDeliveryStopCodec.validate(revoked.copy(listText=text)) }
            reject(VaultError.INVALID) { DmDeliveryStopCodec.encode(revoked.copy(listText=text)) }
        }
    }

    @Test fun versionsEveryShortTruncationTailsAndOuterSizeBoundsRejectWithoutChangingInput() {
        for(version in listOf(Int.MIN_VALUE,-1,0,2,Int.MAX_VALUE,0x01000000))
            reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(wire(version=version)) }
        for(value in listOf(local,revoked)) {
            val raw=wire(value);val before=raw.copyOf()
            for(size in raw.indices)reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(raw.copyOf(size)) }
            for(tail in listOf(byteArrayOf(0),byteArrayOf(1,2),raw))
                reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(raw+tail) }
            assertEquals(value,DmDeliveryStopCodec.decode(raw));assertArrayEquals(before,raw)
        }
        val maximum=wire(revoked.copy(listText="x".repeat(8192)))
        for(size in listOf(343,347,maximum.size-1))
            reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(maximum.copyOf(size)) }
        reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(maximum.copyOf(DmDeliveryStopCodec.MAX_BYTES)) }
        reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(ByteArray(DmDeliveryStopCodec.MAX_BYTES+1)) }
        reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(byteArrayOf(0xef.toByte(),0xbb.toByte(),0xbf.toByte())+wire()) }
    }

    @Test fun boundedTextPrefixesAndMalformedUtf8NeverAllocateAnUnboundedPayload() {
        val raw=wire(revoked);val before=raw.copyOf()
        for((offset,max) in fields(raw)) {
            for(n in listOf(Int.MIN_VALUE,-1,0,max+1,Int.MAX_VALUE)) {
                val changed=raw.copyOf();ByteBuffer.wrap(changed,offset,4).putInt(n)
                reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(changed) }
            }
        }
        val offsets=fields(raw).let { listOf(it.first().first,it[it.size-2].first,it.last().first) }
        for(offset in offsets)for(payload in listOf(byteArrayOf(0x80.toByte()),
            byteArrayOf(0xc0.toByte(),0x80.toByte()),byteArrayOf(0xed.toByte(),0xa0.toByte(),0x80.toByte()),
            byteArrayOf(0xf4.toByte(),0x90.toByte(),0x80.toByte(),0x80.toByte())))
            reject(VaultError.CORRUPT) { DmDeliveryStopCodec.decode(replaceText(raw,offset,payload)) }
        assertArrayEquals(before,raw)
    }

    @Test fun exactStringsAndFutureMetadataRemainOwnedWithoutParsingOrGrantingAuthority() {
        val value=revoked.copy(admittedAt=safe,stoppedAt=safe,listText="\uFEFF \r\n{\"z\":\"e\u0301\",\"a\":\"é\"}\u0000{}\n")
        val raw=roundTrip(value);val before=raw.copyOf();val decoded=DmDeliveryStopCodec.decode(raw);raw.fill(0)
        assertEquals(value,decoded);assertArrayEquals(before,DmDeliveryStopCodec.encode(decoded))
        assertArrayEquals(value.listText!!.toByteArray(Charsets.UTF_8),decoded.listText!!.toByteArray(Charsets.UTF_8))
        assertEquals(value,decoded.copy());assertEquals(value,DmDeliveryStopCodec.decode(wire(value)))
        roundTrip(value.copy(listText="not JSON",listSig="A".repeat(86)))
        assertFalse(before.contentEquals(DmDeliveryStopCodec.encode(value.copy(index=1))))
    }
}
