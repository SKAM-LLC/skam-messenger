package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test

class KillTokenPaddingTest {
    private fun row(server:String, journal:ByteArray):ByteArray = VaultFormat.pack {
        // Upper bound of the real binding accepted by the row decoder, not a short fixture alias.
        bytes(ByteArray(1024));text(server);text("A".repeat(43))
        int(14);text("kill-token-rotation");text("");long(0);long(0);long(0);bytes(journal);bytes(byteArrayOf())
    }
    @Test fun actualRotationPayloadsStayInOneContainerIncludingLongestScope() {
        for (server in listOf("https://a", "https://" + "a".repeat(248))) {
            val scope=HistoryAccount(server,"A".repeat(43))
            val remote=KillTokenServerState(scope,"A".repeat(22),0,null,null)
            var next=0
            val random:(Int)->ByteArray={ n -> ByteArray(n){ (++next).toByte() } }
            fun receipt(raw:ByteArray):KillTokenServerState {
                val text=raw.toString(Charsets.UTF_8)
                fun field(name:String)=Regex("\"$name\":\"([^\"]+)\"").find(text)!!.groupValues[1]
                return KillTokenServerState(scope,remote.incarnation,1,field("hash"),field("requestId"))
            }
            val lengths=mutableListOf<Int>()
            fun check(state:KillTokenRotation) {
                val journal=state.encode();val raw=row(server,journal)
                try {
                    lengths.add(raw.size)
                    assertEquals(4096,VaultFormat.recordBoxBytes(14,raw.size))
                    KillTokenRotation.decode(journal,scope).use { restored ->
                        assertEquals(state.progress().phase,restored.progress().phase)
                    }
                } finally { journal.fill(0);raw.fill(0) }
            }
            KillTokenRotation.fresh(remote).use { state ->
                val first=state.prepare(remote,random).registrationBytes()!!;check(state)
                val current=receipt(first);state.observe(current);check(state)
                state.prepare(current,random);check(state)
                state.observe(current.copy(hash="f".repeat(64)));check(state)
            }
            assertTrue("Payloads must exercise different phases",lengths.toSet().size>=3)
        }
    }
    @Test fun oversizeJournalFailsInsteadOfLeakingALargerBucket() {
        assertEquals(4096,VaultFormat.recordBoxBytes(14,4052))
        for (n in listOf(-1,0,4053,Int.MAX_VALUE)) {
            try { VaultFormat.recordBoxBytes(14,n);fail("accepted $n") }
            catch(e:VaultException) { assertEquals(VaultError.INVALID,e.code) }
        }
        // Ordinary history retains its existing size classes.
        assertEquals(512,VaultFormat.recordBoxBytes(1,468))
        assertEquals(1024,VaultFormat.recordBoxBytes(1,469))
    }
}
