package com.skammessenger.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import com.skammessenger.history.DeviceLink
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** StreamLink's start and frames between two ends of a pipe. The key agreement is a
 * stand-in (symmetric, not secret - the phone's is sodium's X25519); the seal is real AES-GCM. */
class StreamLinkTest {
    private class FakeCrypto:DeviceLink.Crypto {
        private val rnd=SecureRandom()
        override fun random(n:Int)=ByteArray(n).also { rnd.nextBytes(it) }
        private fun pub(secret:ByteArray)=MessageDigest.getInstance("SHA-256").digest(secret)
        override fun keypair():Pair<ByteArray,ByteArray> { val s=random(32);return pub(s) to s }
        override fun shared(secret:ByteArray,public:ByteArray):ByteArray? {
            val mine=pub(secret);val (a,b)=if(java.util.Arrays.compareUnsigned(mine,public)<0)mine to public else public to mine
            return MessageDigest.getInstance("SHA-256").digest(a+b)
        }
        override val nonceBytes=12
        override fun seal(key:ByteArray,nonce:ByteArray,plain:ByteArray,aad:ByteArray):ByteArray =
            Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,nonce));updateAAD(aad);doFinal(plain) }
        override fun open(key:ByteArray,nonce:ByteArray,packed:ByteArray,aad:ByteArray):ByteArray? = runCatching {
            Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,nonce));updateAAD(aad);doFinal(packed) } }.getOrNull()
    }
    private val crypto=FakeCrypto()

    /** Two ends joined by pipes; [tamper] may change what goes from a to b. */
    private fun pair(tamper:((OutputStream)->OutputStream)?=null):Pair<StreamLink,StreamLink> {
        val aIn=PipedInputStream(1 shl 16);val bOut=PipedOutputStream(aIn)
        val bIn=PipedInputStream(1 shl 16);val aOut=PipedOutputStream(bIn)
        val a=CompletableFuture.supplyAsync { StreamLink.open(aIn,tamper?.invoke(aOut) ?: aOut,crypto) }
        val b=CompletableFuture.supplyAsync { StreamLink.open(bIn,bOut,crypto) }
        return a.get(5,TimeUnit.SECONDS) to b.get(5,TimeUnit.SECONDS)
    }

    @Test fun bothEndsGetTheSameTokenAndFramesGoBothWays() {
        val (a,b)=pair()
        assertArrayEquals(a.token,b.token)
        a.send("hello".toByteArray());a.send(ByteArray(StreamLink.FRAME_MAX) { it.toByte() })
        assertArrayEquals("hello".toByteArray(),b.receive())
        assertArrayEquals(ByteArray(StreamLink.FRAME_MAX) { it.toByte() },b.receive())
        b.send(byteArrayOf(7))
        assertArrayEquals(byteArrayOf(7),a.receive())
    }

    @Test fun anotherConnectionHasAnotherToken() {
        val (a,_)=pair();val (c,_)=pair()
        assertFalse("a relay's two halves never share a token",a.token.contentEquals(c.token))
    }

    @Test fun aChangedFrameEndsTheConnection() {
        // Flips a bit of the first sealed frame's last byte (after the 36-byte start and the 4-byte length).
        var written=0
        val (a,b)=pair { out -> object:OutputStream() {
            override fun write(x:Int) { out.write(if(written++==36+4+5+15)x xor 1 else x) }
            override fun write(buf:ByteArray,off:Int,len:Int) { for(i in off until off+len)write(buf[i].toInt()) }
            override fun flush()=out.flush() } }
        a.send("hello".toByteArray())
        try { b.receive();fail("a changed frame opened") } catch(_:IOException) { }
    }

    @Test fun aPeerThatIsNoSkamLinkIsRefused() {
        val aIn=PipedInputStream(1 shl 16);val other=PipedOutputStream(aIn)
        val sink=object:OutputStream() { override fun write(b:Int) {} }
        other.write(ByteArray(36) { 1 });other.flush()
        try { StreamLink.open(aIn,sink,crypto);fail("opened") } catch(e:IOException) { assertTrue(e.message!!.contains("not a SKAM link")) }
    }

    @Test fun anOversizedFrameIsRefusedBeforeItIsRead() {
        val (a,b)=pair()
        try { a.send(ByteArray(StreamLink.FRAME_MAX+1));fail("sent") } catch(_:IllegalArgumentException) { }
        a.send(byteArrayOf(1));assertArrayEquals(byteArrayOf(1),b.receive())
    }
}
