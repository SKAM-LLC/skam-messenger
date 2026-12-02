package com.skammessenger

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The byte-built identity JSON is exactly what JSONObject/JSON.stringify wrote before, and it reads back. */
class NativeIdentityJsonTest {
    private val pk=ByteArray(32) { (it*7+1).toByte() }
    private val sk=ByteArray(64) { (255-it*3).toByte() }
    private fun b64(b:ByteArray)=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    @Test fun theSameBytesAsTheOldJson() {
        val old="{\"pubkey\":\"${b64(pk)}\",\"privkey\":\"${b64(sk)}\"}"
        assertEquals(old,String(NativeIdentityJson.bytes(pk,sk),Charsets.US_ASCII))
    }
    @Test fun readsBackBothKeys() {
        val (p,k)=NativeIdentityJson.keys(NativeIdentityJson.bytes(pk,sk))!!
        assertArrayEquals(pk,p);assertArrayEquals(sk,k)
    }
    @Test fun base64MatchesTheJdkForEveryLength() {
        for(n in 0..70) { val d=ByteArray(n) { (it*31+n).toByte() };assertEquals(b64(d),String(NativeIdentityJson.b64(d),Charsets.US_ASCII)) }
    }
    @Test fun anotherShapeIsLeftToTheOldReader() {
        assertNull(NativeIdentityJson.keys("{\"privkey\":\"${b64(sk)}\",\"pubkey\":\"${b64(pk)}\"}".toByteArray()))
        assertNull(NativeIdentityJson.keys("{ \"pubkey\":\"${b64(pk)}\",\"privkey\":\"${b64(sk)}\"}".toByteArray()))
        assertNull(NativeIdentityJson.keys("{\"pubkey\":\"${b64(pk)}=\",\"privkey\":\"${b64(sk)}\"}".toByteArray()))
        assertNull(NativeIdentityJson.keys(ByteArray(0)))
    }
}
