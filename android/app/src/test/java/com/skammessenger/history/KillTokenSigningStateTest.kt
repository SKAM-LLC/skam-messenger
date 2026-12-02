package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class KillTokenSigningStateTest {
    private val scope=HistoryAccount("https://fixture.invalid","A".repeat(43))
    private val remote=KillTokenServerState(scope,"A".repeat(22),0,null,null)
    private fun state()=KillTokenRotation.fresh(remote).also { it.prepare(remote) { n -> ByteArray(n){(it+1).toByte()} } }
    private fun reject(error:VaultError,run:()->Unit) {
        try { run();fail("accepted invalid state") } catch(e:VaultException) { assertEquals(error,e.code) }
    }
    private fun accepted(bytes:ByteArray):KillTokenServerState {
        val s=bytes.toString(Charsets.UTF_8)
        fun field(n:String)=Regex("\"$n\":\"([^\"]+)\"").find(s)!!.groupValues[1]
        return KillTokenServerState(scope,remote.incarnation,1,field("hash"),field("requestId"))
    }
    @Test fun noSignatureWithoutDurablePublicationAndNoDifferentSignatureForSameRequest() {
        state().use { s ->
            reject(VaultError.STALE) { s.rememberSignature(ByteArray(32),ByteArray(64)) }
            s.bindPublication(ByteArray(32){1})
            reject(VaultError.STALE) { s.rememberSignature(ByteArray(32),ByteArray(64)) }
            reject(VaultError.INVALID) { s.rememberSignature(ByteArray(32){1},ByteArray(63)) }
            s.rememberSignature(ByteArray(32){1},ByteArray(64){2})
            reject(VaultError.CONFLICT) { s.rememberSignature(ByteArray(32){1},ByteArray(64){3}) }
            assertArrayEquals(ByteArray(64){2},s.signature(ByteArray(32){1}))
        }
    }
    @Test fun versionTwoRoundTripAndResealingRetainExactRequestAndSignature() {
        state().use { s ->
            val marker=ByteArray(32){1};val sig=ByteArray(64){2}
            s.bindPublication(marker);s.rememberSignature(marker,sig)
            marker.fill(7);sig.fill(9)
            val raw=s.encode()
            try { KillTokenRotation.decode(raw,scope).use { reopened ->
                val signed=reopened.signedRegistration(ByteArray(32){1})
                assertArrayEquals(ByteArray(64){2},signed.signatureBytes())
                assertFalse(signed.serverRegistrationAllowed)
                signed.signatureBytes().fill(0);signed.registrationBytes().fill(0)
                assertArrayEquals(s.progress().registrationBytes(),signed.registrationBytes())
                reopened.bindPublication(ByteArray(32){4})
                assertArrayEquals(ByteArray(64){2},reopened.signature(ByteArray(32){4}))
                reject(VaultError.STALE) { reopened.signedRegistration(ByteArray(32){1}) }
            } } finally { raw.fill(0) }
        }
    }
    @Test fun legacyJournalLoadsWithoutInventingAnAuthorization() {
        state().use { s ->
            val current=s.encode();val legacy=current.copyOf(current.size-8)
            ByteBuffer.wrap(legacy).putInt(1)
            try { KillTokenRotation.decode(legacy,scope).use { old ->
                assertArrayEquals(s.progress().registrationBytes(),old.progress().registrationBytes())
                reject(VaultError.STALE) { old.signedRegistration(ByteArray(32)) }
                old.bindPublication(ByteArray(32));assertNull(old.signature(ByteArray(32)))
            } } finally { current.fill(0);legacy.fill(0) }
        }
    }
    @Test fun receiptAndDisplacementEraseSignatureAuthorization() {
        for(conflict in listOf(false,true))state().use { s ->
            s.bindPublication(ByteArray(32));s.rememberSignature(ByteArray(32),ByteArray(64){8})
            val registered=accepted(s.progress().registrationBytes()!!)
            s.observe(if(conflict)registered.copy(hash="f".repeat(64)) else registered)
            reject(VaultError.UNAVAILABLE) { s.signingRequest() }
            reject(VaultError.STALE) { s.signedRegistration(ByteArray(32)) }
            val raw=s.encode();try { KillTokenRotation.decode(raw,scope).use { restored ->
                assertEquals(if(conflict)KillTokenPhase.DISPLACED else KillTokenPhase.CURRENT,restored.progress().phase)
            } } finally { raw.fill(0) }
        }
    }
    @Test fun signedJournalRejectsEveryTruncationAndOutOfBoundsLengths() {
        state().use { s ->
            s.bindPublication(ByteArray(32));s.rememberSignature(ByteArray(32),ByteArray(64))
            val raw=s.encode()
            try {
                for(n in 0 until raw.size) { try { KillTokenRotation.decode(raw.copyOf(n),scope).close();fail("truncation $n") } catch(_:VaultException) {} }
                reject(VaultError.CORRUPT) { KillTokenRotation.decode(raw+byteArrayOf(0),scope) }
                val invalid=raw.copyOf();ByteBuffer.wrap(invalid,invalid.size-36,4).putInt(31)
                reject(VaultError.CORRUPT) { KillTokenRotation.decode(invalid,scope) }
                invalid.fill(0)
            } finally { raw.fill(0) }
        }
    }
    @Test fun maximalNativeOriginStillFitsFixedJournalBucket() {
        val wide=scope.copy(server="https://"+"a".repeat(248));val empty=remote.copy(scope=wide)
        KillTokenRotation.fresh(empty).use { s ->
            s.prepare(empty){n->ByteArray(n){42}};s.bindPublication(ByteArray(32));s.rememberSignature(ByteArray(32),ByteArray(64))
            val raw=s.encode();try {
                assertTrue(raw.size<=2048);assertEquals(4096,VaultFormat.recordBoxBytes(14,raw.size+512))
                KillTokenRotation.decode(raw,wide).close()
            } finally { raw.fill(0) }
        }
    }
}
