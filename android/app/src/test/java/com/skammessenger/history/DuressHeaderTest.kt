package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class DuressHeaderTest {
    private val binding=byteArrayOf(1,2,3)
    private fun header()=DuressHeader.create(1,ByteArray(32){1},ByteArray(64){2},ByteArray(32){3},ByteArray(700){4})
    private fun reject(block:()->Unit) { try { block();fail("Invalid header accepted") } catch(_:VaultException) {} }
    @Test fun roundTripKeepsOwnedCopiesAndCloseWipesEverySecret() {
        val secret=ByteArray(32){3};val capsule=ByteArray(700){4}
        val h=DuressHeader.create(1,ByteArray(32){1},ByteArray(64){2},secret,capsule)
        secret.fill(9);capsule.fill(9)
        val raw=h.encode(binding)
        try { DuressHeader.decode(raw,binding).use { parsed ->
            assertEquals(1,parsed.decoyIndex);assertArrayEquals(ByteArray(32){3},parsed.poolSecret)
            assertArrayEquals(ByteArray(700){4},parsed.encryptedDecoyCapsule);assertArrayEquals(raw,parsed.encode(binding))
            val refs=listOf(parsed.decoyGeneration,parsed.descriptor,parsed.poolSecret,parsed.encryptedDecoyCapsule)
            parsed.close();refs.forEach { assertTrue(it.all { b->b==0.toByte() }) }
            reject { parsed.encode(binding) }
        } } finally { raw.fill(0);h.close() }
    }
    @Test fun allTruncationsWrongBindingUnknownKindAndVersionAreRejected() {
        header().use { h -> val raw=h.encode(binding)
            try {
                for(n in 0 until raw.size)reject { DuressHeader.decode(raw.copyOf(n),binding).close() }
                reject { DuressHeader.decode(raw+byteArrayOf(0),binding).close() }
                reject { DuressHeader.decode(raw,byteArrayOf(1,2,4)).close() }
                for(offset in listOf(4+binding.size,8+binding.size,12+binding.size)) {
                    val bad=raw.copyOf();ByteBuffer.wrap(bad,offset,4).putInt(Int.MAX_VALUE)
                    try { reject { DuressHeader.decode(bad,binding).close() } } finally { bad.fill(0) }
                }
            } finally { raw.fill(0) }
        }
    }
    @Test fun version1WithRawDecoyKeysIsRejectedWithoutFallback() {
        val v1=VaultFormat.pack {
            bytes(binding);int(DuressHeader.KIND);int(1);int(1);bytes(ByteArray(32){1})
            bytes(ByteArray(64){2});bytes(ByteArray(32){3});bytes(ByteArray(700){4})
        }
        try { reject { DuressHeader.decode(v1,binding).close() } } finally { v1.fill(0) }
        header().use { h -> val raw=h.encode(binding)
            try {
                assertEquals(2,ByteBuffer.wrap(raw,8+binding.size,4).int)
                ByteBuffer.wrap(raw,8+binding.size,4).putInt(1)
                reject { DuressHeader.decode(raw,binding).close() }
            } finally { raw.fill(0) }
        }
    }
    @Test fun maximalPayloadStillFitsUnchanged4096ByteHeader() {
        DuressHeader.create(3,ByteArray(32),ByteArray(64),ByteArray(32),ByteArray(1536)).use { h ->
            val raw=h.encode(ByteArray(1024))
            try {
                assertTrue(raw.size<=DuressHeader.MAX_BYTES)
                // salt 16 + XChaCha nonce/tag 40 + padding length 4 + Keystore nonce/tag 28
                assertTrue(raw.size+16+40+4+28<=VaultFormat.HEADER_BYTES)
                DuressHeader.decode(raw,ByteArray(1024)).close()
            } finally { raw.fill(0) }
        }
    }
    @Test fun fieldBoundsAndOversizedInputFailClosed() {
        val capsule=ByteArray(DuressHeader.MIN_CAPSULE)
        for(index in listOf(-1,4))reject { DuressHeader.create(index,ByteArray(32),ByteArray(64),ByteArray(32),capsule) }
        for(n in listOf(0,31,33))reject { DuressHeader.create(0,ByteArray(32),ByteArray(64),ByteArray(n),capsule) }
        // A Keystore capsule needs IV 12 + tag 16 + a non-empty body.
        for(n in listOf(0,1,28,1537))reject { DuressHeader.create(0,ByteArray(32),ByteArray(64),ByteArray(32),ByteArray(n)) }
        DuressHeader.create(0,ByteArray(32),ByteArray(64),ByteArray(32),capsule).use { h -> val raw=h.encode(binding)
            try { DuressHeader.decode(raw,binding).close() } finally { raw.fill(0) }
        }
        val short=VaultFormat.pack {
            bytes(binding);int(DuressHeader.KIND);int(DuressHeader.VERSION);int(1);bytes(ByteArray(32))
            bytes(ByteArray(64));bytes(ByteArray(32));bytes(ByteArray(28))
        }
        try { reject { DuressHeader.decode(short,binding).close() } } finally { short.fill(0) }
        reject { DuressHeader.decode(ByteArray(DuressHeader.MAX_BYTES+1),binding) }
        header().use { h -> reject { h.encode(ByteArray(1025)) } }
    }
}
