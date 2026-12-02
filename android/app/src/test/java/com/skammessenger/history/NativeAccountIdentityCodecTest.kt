package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test

/** Every malformed frame must fail before native key construction; no JNI required here. */
class NativeAccountIdentityCodecTest {
    private fun reject(raw:ByteArray) {
        try { NativeAccountIdentityCodec.decode(raw).close();fail("malformed custody accepted") }
        catch(e:VaultException) { assertEquals(VaultError.CORRUPT,e.code) }
        finally { raw.fill(0) }
    }
    private fun frame()=VaultFormat.pack { int(1);int(4);bytes(ByteArray(32));bytes(ByteArray(64)) }
    @Test fun everyTruncationAndTrailingDataRefuseBeforeJni() {
        val validShape=frame()
        try { for(n in 0 until validShape.size)reject(validShape.copyOf(n));reject(validShape+byteArrayOf(0)) }
        finally { validShape.fill(0) }
    }
    @Test fun unsupportedTypeAndOversizedOrShortKeysRefuseBeforeJni() {
        reject(VaultFormat.pack { int(2);int(4) });reject(VaultFormat.pack { int(1);int(3) })
        reject(VaultFormat.pack { int(1);int(4);int(Int.MAX_VALUE) })
        reject(VaultFormat.pack { int(1);int(4);bytes(ByteArray(32));int(Int.MAX_VALUE) })
        for(pkSize in listOf(0,31,33))reject(VaultFormat.pack { int(1);int(4);bytes(ByteArray(pkSize));bytes(ByteArray(64)) })
        for(skSize in listOf(0,63,65))reject(VaultFormat.pack { int(1);int(4);bytes(ByteArray(32));bytes(ByteArray(skSize)) })
    }
}
