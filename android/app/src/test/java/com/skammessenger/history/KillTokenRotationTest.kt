package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test

class KillTokenRotationTest {
    private val scope=HistoryAccount("https://fixture.invalid","A".repeat(43))
    private val life="A".repeat(22)
    private val empty=KillTokenServerState(scope,life,0,null,null)
    private fun rng(): (Int)->ByteArray { var counter=0;return { n -> ByteArray(n){ (++counter).toByte() } } }
    private fun accepted(bytes:ByteArray):KillTokenServerState {
        val s=bytes.toString(Charsets.UTF_8)
        fun field(name:String)=Regex("\"$name\":\"([^\"]+)\"").find(s)!!.groupValues[1]
        val rev=Regex("\"next\":([0-9]+)").find(s)!!.groupValues[1].toLong()
        return KillTokenServerState(scope,field("incarnation"),rev,field("hash"),field("requestId"))
    }
    private fun reject(code:VaultError,block:()->Unit) {
        try { block();fail("accepted invalid transition") } catch(e:VaultException) { assertEquals(code,e.code) }
    }
    @Test fun lostResponseAndRestartNeverGenerateThirdToken() {
        val random=rng()
        val raw:ByteArray;val request:ByteArray
        KillTokenRotation.fresh(empty).use { s -> request=s.prepare(empty,random).registrationBytes()!!;raw=s.encode() }
        KillTokenRotation.decode(raw,scope).use { s ->
            val noRandom:(Int)->ByteArray={error("new token generated during retry")}
            assertArrayEquals(request,s.prepare(empty,noRandom).registrationBytes())
            assertArrayEquals(request,s.prepare(accepted(request),noRandom).registrationBytes())
            assertEquals(KillTokenPhase.CURRENT,s.observe(accepted(request)).phase)
            val next=s.prepare(accepted(request),random).registrationBytes()!!
            assertEquals(2L,accepted(next).revision)
            assertArrayEquals(next,s.prepare(accepted(request),noRandom).registrationBytes())
            assertArrayEquals(next,s.prepare(accepted(next),noRandom).registrationBytes())
        }
        raw.fill(0)
    }
    @Test fun foreignInstallationConflictStaysDisplacedAfterReopen() {
        val raw:ByteArray;val first:ByteArray
        KillTokenRotation.fresh(empty).use { s ->
            first=s.prepare(empty,rng()).registrationBytes()!!
            val other=accepted(first).copy(hash="f".repeat(64))
            assertEquals(KillTokenPhase.DISPLACED,s.observe(other).phase)
            raw=s.encode()
        }
        KillTokenRotation.decode(raw,scope).use { s ->
            assertEquals(KillTokenPhase.DISPLACED,s.observe(accepted(first)).phase)
            val progress=s.prepare(empty){error("must require explicit recovery")}
            assertNull(progress.registrationBytes());assertFalse(progress.deletionReady);assertFalse(progress.serverRegistrationAllowed)
        }
        raw.fill(0)
    }
    @Test fun lifecycleRollbackAndAccountServerMismatchFailClosed() {
        KillTokenRotation.fresh(empty).use { s ->
            val first=s.prepare(empty,rng()).registrationBytes()!!;s.observe(accepted(first))
            reject(VaultError.WRONG_SCOPE) { s.observe(empty.copy(scope=HistoryAccount("https://other.invalid",scope.account))) }
            assertEquals(KillTokenPhase.CURRENT,s.progress().phase)
            assertEquals(KillTokenPhase.DISPLACED,s.observe(empty).phase)
        }
        KillTokenRotation.fresh(empty).use { s ->
            s.prepare(empty,rng())
            assertEquals(KillTokenPhase.DISPLACED,s.prepare(empty.copy(incarnation="B".repeat(21)+"A"),rng()).phase)
        }
        reject(VaultError.CONFLICT) { KillTokenRotation.fresh(empty.copy(revision=1,hash="a".repeat(64),requestId=life)) }
    }
    @Test fun stagedBytesAreDefensiveCopiesAndAllTruncationsRejected() {
        val raw:ByteArray;val original:ByteArray
        KillTokenRotation.fresh(empty).use { s ->
            val p=s.prepare(empty,rng());original=p.registrationBytes()!!
            p.registrationBytes()!!.fill(0);assertArrayEquals(original,p.registrationBytes())
            raw=s.encode()
        }
        for(n in 0 until raw.size) { try { KillTokenRotation.decode(raw.copyOf(n),scope).close();fail("truncation $n accepted") } catch(_:VaultException){} }
        reject(VaultError.CORRUPT) { KillTokenRotation.decode(raw+byteArrayOf(1),scope) }
        reject(VaultError.WRONG_SCOPE) { KillTokenRotation.decode(raw,HistoryAccount("https://other.invalid",scope.account)) }
        val corrupted=raw.copyOf();corrupted[corrupted.lastIndex]=(corrupted.last().toInt() xor 1).toByte()
        try { KillTokenRotation.decode(corrupted,scope).close();fail("changed frozen bytes accepted") } catch(_:VaultException){}
        KillTokenRotation.decode(raw,scope).use { assertArrayEquals(original,it.progress().registrationBytes()) }
        raw.fill(0)
    }
    @Test fun closeWipesGeneratedTokenAndRejectsUse() {
        val allocated=mutableListOf<ByteArray>()
        val state=KillTokenRotation.fresh(empty)
        state.prepare(empty) { n -> ByteArray(n){42}.also{allocated.add(it)} }
        state.close()
        assertTrue(allocated.all { it.all { b -> b==0.toByte() } })
        reject(VaultError.STALE) { state.progress() }
        reject(VaultError.STALE) { state.encode() }
    }
    @Test fun rejectedRandomCollisionDoesNotReplaceCurrentToken() {
        val state=KillTokenRotation.fresh(empty)
        state.use {
            val random:(Int)->ByteArray={n->ByteArray(n){42}}
            val accepted=accepted(it.prepare(empty,random).registrationBytes()!!);it.observe(accepted)
            reject(VaultError.CONFLICT) { it.prepare(accepted,random) }
            assertEquals(KillTokenPhase.CURRENT,it.progress().phase)
        }
    }
}
