package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.ratchet.DeviceIdentityBuilder
import com.skammessenger.ratchet.GroupV2Wire
import com.skammessenger.ratchet.SenderDevice

/** A group envelope kept over the direct link has its acknowledgement
 * with msgId 0 - PENDING only, never settled before the server's row gives it an id. */
class DmGroupAckCodecTest {
    private val from=SenderDevice("B".repeat(42)+"E","f".repeat(21)+"A",2)
    private val envelopeId="e".repeat(21)+"A"
    private val digest="ab".repeat(32)
    private fun ack(msgId:Long,status:DmAckStatus):DmGroupAck {
        val text=GroupV2Wire.ack("https://127.0.0.1:18152","A".repeat(42)+"E","d".repeat(21)+"A",3,7,from.account,from.device,from.epoch,
            envelopeId,"l".repeat(21)+"A",1,4,digest,"stored",DeviceIdentityBuilder.time(1_700_000_000_000))
        return DmGroupAck(7,from,envelopeId,msgId,digest,String(text,Charsets.UTF_8),status)
    }

    @Test fun aLinkedAckIsPendingWithNoRowYet() {
        val linked=ack(0,DmAckStatus.PENDING)
        assertEquals(linked,DmGroupAckCodec.decode(DmGroupAckCodec.encode(linked)))
        // Settled without the server's row: refused.
        for(s in listOf(DmAckStatus.CONFIRMED,DmAckStatus.GONE))
            try { DmGroupAckCodec.encode(ack(0,s));fail("accepted") } catch(e:VaultException) { assertEquals(VaultError.INVALID,e.code) }
        // The row's id taken, then settled as before.
        val row=ack(41,DmAckStatus.PENDING);assertEquals(row,DmGroupAckCodec.decode(DmGroupAckCodec.encode(row)))
        val done=ack(41,DmAckStatus.CONFIRMED);assertEquals(done,DmGroupAckCodec.decode(DmGroupAckCodec.encode(done)))
        try { DmGroupAckCodec.encode(ack(-1,DmAckStatus.PENDING));fail("accepted") } catch(e:VaultException) { assertEquals(VaultError.INVALID,e.code) }
    }
}
