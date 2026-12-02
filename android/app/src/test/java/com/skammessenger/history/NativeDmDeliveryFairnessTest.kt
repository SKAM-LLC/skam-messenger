package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Base64

/** Scheduling regression only; fake booleans are not cryptographic storage proofs. */
class NativeDmDeliveryFairnessTest {
    private fun id(n:Int)=Base64.getUrlEncoder().withoutPadding().encodeToString(ByteBuffer.allocate(16).putInt(n).array())
    @Test fun persistentUnknownGetsAnotherTurnWhileNewAdmittedWorkKeepsArriving() {
        var now=0L
        val old=DmDeliveryEntry(1,id(1))
        val pending=arrayListOf(old)
        var oldReads=0;var laterReads=0
        val port=object:NativeDmDeliveryPort {
            override fun pending()=pending.toList()
            override fun targets(logicalId:String)=listOf(0)
            override fun recover(logicalId:String,index:Int):Boolean {
                if(logicalId==old.logicalId) { oldReads++;return false }
                laterReads++;pending.removeAll { it.logicalId==logicalId };return true
            }
        }
        NativeDmDeliveryPass(port) { now }.use { pass ->
            assertEquals(1,pass.pollOnce().recoverAttempts)
            repeat(128) { offset ->
                val n=offset+2;pending.add(DmDeliveryEntry(n.toLong(),id(n)));now+=2000
                assertEquals(1,pass.pollOnce().recoverAttempts)
                assertTrue(pending.size<=130)
            }
        }
        assertTrue("continuous later completions starved the unresolved original",oldReads>1)
        assertTrue(laterReads>0)
        assertTrue(pending.any { it==old })
    }
}
