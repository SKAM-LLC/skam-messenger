package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class GroupKeyMigrationCodecTest {
    private fun frame():ByteArray {
        val files=listOf(File("../../scripts/fixtures/local-group-key-page-v1.bin"),File("scripts/fixtures/local-group-key-page-v1.bin"))
        return files.first { it.isFile }.readBytes()
    }
    private fun reject(raw:ByteArray) {
        try { GroupKeyMigrationCodec.decode(raw).forEach { it.wipe() };fail("malformed source page accepted") }
        catch(e:VaultException) { assertEquals(VaultError.CORRUPT,e.code) }
        finally { raw.fill(0) }
    }
    @Test fun sameGoldenBytesAsJavascriptAndOwnedKeys() {
        val raw=frame();val rows=GroupKeyMigrationCodec.decode(raw)
        try {
            assertEquals(7L,rows[0].group);assertEquals(1,rows[0].version)
            assertEquals(9_007_199_254_740_991L,rows[1].group);assertEquals(Int.MAX_VALUE,rows[1].version)
            assertArrayEquals(raw,GroupKeyMigrationCodec.encode(rows));raw.fill(0);assertEquals(9.toByte(),rows[1].key[0])
        } finally { rows.forEach { it.wipe() };raw.fill(0) }
        assertTrue(rows.all { it.key.all { b->b==0.toByte() } })
    }
    @Test fun truncationTrailingWrongSourceOversizeAndDuplicateRefuse() {
        val raw=frame()
        try {
            for(n in 0 until raw.size)reject(raw.copyOf(n));reject(raw+byteArrayOf(0))
            reject(VaultFormat.pack { int(1);int(1);int(1) });reject(VaultFormat.pack { int(1);int(2);int(0) })
            reject(VaultFormat.pack { int(1);int(2);int(257) });reject(ByteArray(MigrationCodec.MAX_CHUNK+1))
            reject(VaultFormat.pack { int(1);int(2);int(2);repeat(2) { long(7);int(1);bytes(ByteArray(32)) } })
            for(g in listOf(0L,-1L,9_007_199_254_740_992L))reject(VaultFormat.pack { int(1);int(2);int(1);long(g);int(1);bytes(ByteArray(32)) })
            for(v in listOf(0,-1))reject(VaultFormat.pack { int(1);int(2);int(1);long(7);int(v);bytes(ByteArray(32)) })
            for(n in listOf(0,31,33))reject(VaultFormat.pack { int(1);int(2);int(1);long(7);int(1);bytes(ByteArray(n)) })
        } finally { raw.fill(0) }
    }
}
