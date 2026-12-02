package com.skammessenger.ratchet

import org.junit.Assert.*
import org.junit.Test

class DmProtocolPolicyTest {
    private val peer = "A".repeat(43)
    private val tx = object : DmProtocolTx {
        var value = 1
        override fun peerProtocolFloor(peer: String) = value
        override fun rememberV2(peer: String) { value = 2 }
    }
    private fun refusal(code: String, block: () -> Unit) {
        try { block(); fail("accepted downgrade") } catch(e: DmProtocolException) { assertEquals(code, e.code) }
    }
    @Test fun freshPeerSelectsOnlySuccessfullyDiscoveredSupport() {
        assertEquals(1, DmProtocolPolicy.choose(tx,peer,DmPeerSupport.LEGACY))
        assertEquals(2, DmProtocolPolicy.choose(tx,peer,DmPeerSupport.V2))
        assertEquals(1,tx.value) // discovery alone cannot claim a successful v2 message
        refusal("identity_unavailable") { DmProtocolPolicy.choose(tx,peer,DmPeerSupport.UNKNOWN) }
    }
    @Test fun pinnedPeerNeverFallsBackOnUnavailableOrLegacyDiscovery() {
        tx.rememberV2(peer)
        assertEquals(2,DmProtocolPolicy.choose(tx,peer,DmPeerSupport.V2))
        refusal("v2_required") { DmProtocolPolicy.choose(tx,peer,DmPeerSupport.LEGACY) }
        refusal("identity_unavailable") { DmProtocolPolicy.choose(tx,peer,DmPeerSupport.UNKNOWN) }
        refusal("v2_required") { DmProtocolPolicy.requireLiveV1(tx,peer) }
        assertEquals(2,tx.value)
    }
    @Test fun invalidOrBrokenStorageIsNeverTreatedAsLegacy() {
        for(p in listOf("", "A".repeat(42),"A".repeat(42)+"B")) {
            try { DmProtocolPolicy.choose(tx,p,DmPeerSupport.LEGACY);fail("invalid identity") } catch(_: IllegalArgumentException) {}
        }
        tx.value=0
        try { DmProtocolPolicy.choose(tx,peer,DmPeerSupport.LEGACY);fail("invalid floor") } catch(_: IllegalStateException) {}
        val failed=object:DmProtocolTx {
            override fun peerProtocolFloor(peer:String):Int=throw IllegalStateException("storage unavailable")
            override fun rememberV2(peer:String) {}
        }
        try { DmProtocolPolicy.choose(failed,peer,DmPeerSupport.LEGACY);fail("storage failure ignored") }
        catch(e:IllegalStateException) { assertEquals("storage unavailable",e.message) }
    }
}
