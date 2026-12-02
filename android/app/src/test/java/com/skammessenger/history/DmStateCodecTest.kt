package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.ratchet.*

class DmStateCodecTest {
    private fun reject(block:()->Unit) { try { block();fail("accepted invalid state") } catch(_:VaultException) {} }
    @Test fun recordsBindTypeAndEveryFieldAndRefuseAllTruncationsOrTrailingBytes() {
        val key=DmStateKey(DmStateFamily.SESSION,listOf("generation","peer","phone","session"))
        val raw=DmStateCodec.record(key,byteArrayOf(1,2,3))
        assertArrayEquals(byteArrayOf(1,2,3),DmStateCodec.payload(raw,key))
        for(n in raw.indices)reject { DmStateCodec.payload(raw.copyOf(n),key) }
        reject { DmStateCodec.payload(raw+byteArrayOf(0),key) }
        reject { DmStateCodec.payload(raw,DmStateKey(DmStateFamily.OUTBOX,key.fields)) }
        for(i in key.fields.indices)reject { DmStateCodec.payload(raw,DmStateKey(key.family,key.fields.mapIndexed { j,v -> if(i==j)"other" else v })) }
        reject { DmStateCodec.record(key,byteArrayOf()) }
    }
    @Test fun sessionPayloadsAndRetryPacketsRoundTripWithoutLosingOriginalBytes() {
        val stored=StoredSession("session-id",byteArrayOf(7,8,9),13)
        val bytes=DmStateCodec.session(stored);val parsed=DmStateCodec.session(bytes)
        assertEquals(stored.sessionId,parsed.sessionId);assertEquals(stored.lastUsed,parsed.lastUsed);assertArrayEquals(stored.pickle,parsed.pickle)
        val out=OutboxRecord("peer","phone","session-id",0,byteArrayOf(0,-1,5),42)
        val packet=DmStateCodec.outbox(out);val decoded=DmStateCodec.outbox(packet)
        assertEquals(out.peer,decoded.peer);assertEquals(out.device,decoded.device);assertEquals(out.type,decoded.type);assertArrayEquals(out.ciphertext,decoded.ciphertext)
        reject { DmStateCodec.session(bytes+byteArrayOf(0)) };reject { DmStateCodec.outbox(packet+byteArrayOf(0)) }
        reject { DmStateCodec.outbox(OutboxRecord("peer","phone","s",2,byteArrayOf(1),1)) }
        reject { DmStateCodec.session(StoredSession("s",byteArrayOf(),1)) }
    }
    /** Links without the internet (stage 1 step 3): a chat envelope kept from the direct link has no server msgId (0) until its
     * server copy comes; nothing else may be kept without one. */
    @Test fun onlyAChatEnvelopeFromTheLinkIsKeptWithoutAServerMsgId() {
        // The envelope parser loads libsodium's Java binding, built for Java 21: skipped on an older test JVM.
        org.junit.Assume.assumeTrue(try { Class.forName("com.goterl.lazysodium.LazySodiumAndroid");true } catch(_:Throwable) { false })
        val env=DeviceIdentityBuilder.envelope("https://127.0.0.1:18152","A".repeat(42)+"E","d".repeat(21)+"A",3,
            "B".repeat(42)+"Q","e".repeat(21)+"g","f".repeat(21)+"w",1,"Y2lwaGVy")
        val sig="s".repeat(86)
        val linked=DmStateCodec.accepted(DmStateCodec.accepted(AcceptedDmPacket(env.copyOf(),sig,0L,7,100,canonicalText=true)))
        assertEquals(0L,linked.msgId);assertTrue(linked.canonicalText);assertArrayEquals(env,linked.envelope)
        assertEquals(42L,DmStateCodec.accepted(DmStateCodec.accepted(linked.copy(msgId=42L))).msgId)
        reject { DmStateCodec.accepted(AcceptedDmPacket(env.copyOf(),sig,0L,7,100,canonicalText=false)) }
        reject { DmStateCodec.accepted(AcceptedDmPacket(env.copyOf(),sig,-1L,7,100,canonicalText=true)) }
    }
    @Test fun callerCannotChangeKeyFieldsAfterTheyWereBound() {
        val fields=mutableListOf("generation","peer","phone","s");val key=DmStateKey(DmStateFamily.SESSION,fields)
        fields[1]="other";assertEquals("peer",key.fields[1])
        val raw=DmStateCodec.record(key,byteArrayOf(1))
        assertEquals(key.fields,DmStateCodec.collectionFields(raw,key.family,listOf("generation","peer","phone")))
        reject { DmStateCodec.collectionFields(raw,key.family,listOf("generation","other","phone")) }
        reject { DmStateKey(DmStateFamily.SESSION,listOf("x".repeat(257))) }
        reject { DmStateKey(DmStateFamily.SESSION,List(6){"x"}) }
    }
    @Test fun pendingKeyBatchAndLocalReceiptHaveStrictBounds() {
        val key=PrekeyBatchItem("A".repeat(11),"A".repeat(43),"A".repeat(86))
        val batch=PrekeyBatchRecord(1,2,listOf(key),key,3)
        val raw=DmStateCodec.batch(batch);val decoded=DmStateCodec.batch(raw)
        assertEquals(batch.epoch,decoded.epoch);assertEquals(key.sig,decoded.oneTime.single().sig);assertEquals(key.id,decoded.fallback!!.id)
        reject { DmStateCodec.batch(raw+byteArrayOf(0)) }
        reject { DmStateCodec.batch(PrekeyBatchRecord(1,2,List(51){key},null,3)) }
        reject { DmStateCodec.batch(PrekeyBatchRecord(1,2,listOf(key,key),null,3)) }
        val receipt=DurableReceipt("f".repeat(64),"stored",3)
        assertEquals(receipt.digestHex,DmStateCodec.receipt(DmStateCodec.receipt(receipt)).digestHex)
        reject { DmStateCodec.receipt(DurableReceipt("f".repeat(64),"verified",3)) }
    }
    @Test fun largePicklesDoNotEnlargeMessageOrMetadataLimits() {
        val large=ByteArray(1700000){7}
        val account=DmStateKey(DmStateFamily.ACCOUNT)
        val raw=DmStateCodec.record(account,large)
        assertArrayEquals(large,DmStateCodec.payload(raw,account))
        val session=StoredSession("s",large,1)
        assertArrayEquals(large,DmStateCodec.session(DmStateCodec.session(session)).pickle)
        assertEquals(2097152,VaultFormat.recordBoxBytes(11,raw.size+1024))
        assertEquals(2097152,VaultFormat.recordBoxBytes(12,raw.size+1024))
        for(kind in listOf(1,2,8,10,13,14)) reject { VaultFormat.recordBoxBytes(kind,raw.size) }
        reject { DmStateCodec.record(DmStateKey(DmStateFamily.OUTBOX),large) }
        reject { DmStateCodec.record(DmStateKey(DmStateFamily.ENROLLMENT),large) }
        reject { DmStateCodec.session(StoredSession("s",ByteArray(VaultFormat.MAX_DM_PICKLE+1),1)) }
        assertEquals(VaultFormat.MAX_DM_RECORD,VaultFormat.recordBoxBytes(11,VaultFormat.MAX_DM_RECORD-44))
        reject { VaultFormat.recordBoxBytes(11,VaultFormat.MAX_DM_RECORD-43) }
    }

}
