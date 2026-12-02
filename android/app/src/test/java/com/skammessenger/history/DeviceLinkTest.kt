package com.skammessenger.history

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The QR transfer's two sides against an in-memory mailbox (server/device-link.js: a slot is written once). The key
 * agreement is a stand-in (symmetric, not secret - the phone's is sodium's X25519); the seal is real AES-GCM. */
class DeviceLinkTest {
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
    private class Box:DeviceLink.Mailbox {
        val slots=HashMap<String,String>()
        var tamper:((String,String)->String)?=null
        /** Slots whose next write is stored but its reply lost (the network gave out on the way back). */
        val loseReply=HashSet<String>()
        override fun get(sid:String,slot:String)=slots["$sid/$slot"]?.let { v -> tamper?.invoke(slot,v) ?: v }
        override fun put(sid:String,slot:String,data:String):Boolean {
            require(DeviceLink.validData(data))
            val stored=slots.putIfAbsent("$sid/$slot",data)==null
            if(loseReply.remove(slot))throw java.io.IOException("reply lost")
            return stored
        }
    }
    private val c=FakeCrypto()
    private var clock=1_000_000L
    private val seed=ByteArray(32) { (it*7+3).toByte() }
    private fun pair(box:Box):Pair<DeviceLink.NewPhone,DeviceLink.OldPhone> {
        val fresh=DeviceLink.NewPhone(c,box) { clock }
        val offer=DeviceLink.parse(fresh.qr)!!
        return fresh to DeviceLink.OldPhone(c,box,offer,seed.copyOf(),"  Мария Тестова  ",{ clock })
    }

    @Test fun theRightCodeMovesTheSeed() {
        val box=Box();val (fresh,old)=pair(box)
        assertEquals(DeviceLink.Stage.WAITING,fresh.poll())
        val code=old.start()!!
        assertTrue(Regex("^[0-9]{6}$").matches(code))
        assertEquals(DeviceLink.Stage.CODE,fresh.poll())
        assertTrue(fresh.submit(code))
        assertEquals(DeviceLink.Stage.DONE,old.poll())
        // The answer and the seal are both there: one poll reads them.
        assertEquals(DeviceLink.Stage.DONE,fresh.poll())
        assertArrayEquals(seed,fresh.takeSeed())
        assertEquals("the account's name comes with it","Мария Тестова",fresh.name)
        assertNull("the seed is handed over once",fresh.takeSeed())
        assertFalse("the server holds no seed in the clear",box.slots.values.any { it.contains(DeviceLink.b64(seed)) })
    }
    /** A 12-word account moves as its 16 bytes of entropy under a seal of its own
     * label; the new phone knows it got the words, and a v1-only opener (an older phone) cannot open that seal at all. */
    @Test fun aTwelveWordAccountMovesAsItsPhrase() {
        val box=Box();val fresh=DeviceLink.NewPhone(c,box) { clock }
        val entropy=ByteArray(16) { (it*11+5).toByte() }
        val old=DeviceLink.OldPhone(c,box,DeviceLink.parse(fresh.qr)!!,entropy.copyOf(),"Phrase",{ clock })
        assertEquals(DeviceLink.Stage.WAITING,fresh.poll())
        val code=old.start()!!
        assertEquals(DeviceLink.Stage.CODE,fresh.poll())
        assertTrue(fresh.submit(code))
        assertEquals(DeviceLink.Stage.DONE,old.poll())
        assertEquals(DeviceLink.Stage.DONE,fresh.poll())
        assertArrayEquals(entropy,fresh.takeSeed())
        assertEquals("Phrase",fresh.name)
        assertFalse("the server holds no words in the clear",box.slots.values.any { it.contains(DeviceLink.b64(entropy)) })
        // The seal of 12 words under v1's label alone opens nothing.
        val k=DeviceLink.Keys(ByteArray(32),ByteArray(32))
        val sealed=DeviceLink.sealSeed(c,k,"s1",entropy.copyOf(),"x")
        val v1=c.open(k.seal,sealed.copyOfRange(0,12),sealed.copyOfRange(12,sealed.size),"skam-link:1 seal:s1".toByteArray())
        assertNull(v1)
        assertTrue(DeviceLink.openSeed(c,k,"s1",sealed)!!.twelve)
        assertFalse(DeviceLink.openSeed(c,k,"s1",DeviceLink.sealSeed(c,k,"s1",seed.copyOf(),"x"))!!.twelve)
    }

    @Test fun aWrongCodeLeavesTriesAndTheRightOneStillWorks() {
        val box=Box();val (fresh,old)=pair(box)
        val code=old.start()!!;fresh.poll()
        val wrong=((code.toInt()+1)%1_000_000).toString().padStart(6,'0')
        assertTrue(fresh.submit(wrong))
        assertEquals(DeviceLink.Stage.WAITING,old.poll())
        assertEquals(DeviceLink.Stage.CODE,fresh.poll());assertEquals(2,fresh.left)
        assertNull("no seal after a wrong code",box.slots.keys.firstOrNull { it.endsWith("/seal") })
        assertTrue(fresh.submit(code))
        assertEquals(DeviceLink.Stage.DONE,old.poll())
        fresh.poll();assertEquals(DeviceLink.Stage.DONE,fresh.poll())
        assertArrayEquals(seed,fresh.takeSeed())
    }
    @Test fun threeWrongCodesEndIt() {
        val box=Box();val (fresh,old)=pair(box)
        val code=old.start()!!;fresh.poll()
        val wrong=((code.toInt()+1)%1_000_000).toString().padStart(6,'0')
        repeat(3) { i ->
            assertTrue(fresh.submit(wrong));old.poll()
            assertEquals(if(i<2)DeviceLink.Stage.CODE else DeviceLink.Stage.WRONG_LAST,fresh.poll())
        }
        assertEquals(DeviceLink.Stage.WRONG_LAST,old.stage)
        assertFalse(fresh.submit(code))
        assertNull(box.slots.keys.firstOrNull { it.endsWith("/seal") })
    }
    @Test fun notSixDigitsIsNotATry() {
        val box=Box();val (fresh,old)=pair(box)
        old.start();fresh.poll()
        assertFalse(fresh.submit("12345"));assertFalse(fresh.submit("12a456"));assertFalse(fresh.submit(""))
        assertEquals(DeviceLink.Stage.CODE,fresh.stage);assertEquals(3,fresh.left)
    }
    @Test fun aChangedSealIsRefused() {
        val box=Box();val (fresh,old)=pair(box)
        val code=old.start()!!;fresh.poll();fresh.submit(code);old.poll()
        box.tamper={ slot,v -> if(slot=="seal")DeviceLink.b64(DeviceLink.unb64(v)!!.also { it[it.size-1]=(it[it.size-1].toInt() xor 1).toByte() }) else v }
        assertEquals(DeviceLink.Stage.FAILED,fresh.poll())
        assertNull(fresh.takeSeed())
    }
    @Test fun aHelloWrittenFirstBySomeoneElseStopsTheOldPhone() {
        val box=Box();val (fresh,old)=pair(box)
        // The server (or anyone with the session id) answers first with its own key.
        val (otherPub,_)=c.keypair()
        assertTrue(box.put(fresh.sid,"hello",DeviceLink.b64(otherPub)))
        assertNull("the old phone never goes on in a session it did not open",old.start())
        assertEquals(DeviceLink.Stage.FAILED,old.stage)
        // It says so: the new phone stops too, never asking a code for the stranger's session.
        assertEquals(DeviceLink.Stage.CANCELLED,fresh.poll())
        assertFalse(fresh.submit("123456"))
        assertNull(box.slots.keys.firstOrNull { it.endsWith("/seal") })
    }
    @Test fun aForgedAnswerFails() {
        val box=Box();val (fresh,old)=pair(box)
        old.start();fresh.poll();fresh.submit("000000")
        box.put(fresh.sid,"answer1",DeviceLink.b64(ByteArray(32)))
        assertEquals(DeviceLink.Stage.FAILED,fresh.poll())
    }
    @Test fun fiveMinutesEndIt() {
        val box=Box();val (fresh,old)=pair(box)
        old.start();fresh.poll()
        clock+=DeviceLink.TTL_MS+1
        assertEquals(DeviceLink.Stage.EXPIRED,fresh.poll())
        assertEquals(DeviceLink.Stage.EXPIRED,old.poll())
    }
    @Test fun aCodeSentInTimeIsStillAnswered() {
        // The old phone scans a minute before the new phone's five minutes end; the code goes two seconds before the end.
        val box=Box();val fresh=DeviceLink.NewPhone(c,box) { clock }
        clock+=DeviceLink.TTL_MS-60_000
        val old=DeviceLink.OldPhone(c,box,DeviceLink.parse(fresh.qr)!!,seed.copyOf(),"Мария",{ clock })
        val code=old.start()!!
        assertEquals(DeviceLink.Stage.CODE,fresh.poll())
        clock+=58_000
        assertTrue(fresh.submit(code))
        clock+=4_000 // past the new phone's five minutes, the answer not read yet
        assertEquals(DeviceLink.Stage.CHECKING,fresh.poll())
        assertEquals(DeviceLink.Stage.DONE,old.poll())
        assertEquals("the account still comes",DeviceLink.Stage.DONE,fresh.poll())
        assertArrayEquals(seed,fresh.takeSeed())
        // A code typed after the five minutes is never sent, and a check never waits past the grace.
        val box2=Box();val (fresh2,old2)=pair(box2)
        old2.start();fresh2.poll();clock+=DeviceLink.TTL_MS+1
        assertFalse(fresh2.submit("123456"))
        val box3=Box();val (fresh3,old3)=pair(box3)
        old3.start();fresh3.poll();fresh3.submit("000000");clock+=DeviceLink.TTL_MS+DeviceLink.GRACE_MS+1
        assertEquals(DeviceLink.Stage.EXPIRED,fresh3.poll())
    }
    @Test fun theRecentTextsComeWithTheAccount() {
        val box=Box();val fresh=DeviceLink.NewPhone(c,box) { clock }
        var asked=0
        val old=DeviceLink.OldPhone(c,box,DeviceLink.parse(fresh.qr)!!,seed.copyOf(),"Мария",{ clock }) { asked++;"{\"id\":\"abc\",\"key\":\"k\"}" }
        val code=old.start()!!
        fresh.poll();assertTrue(fresh.submit(code))
        assertEquals(DeviceLink.Stage.DONE,old.poll());assertEquals(1,asked)
        assertEquals(DeviceLink.Stage.DONE,fresh.poll())
        assertEquals("{\"id\":\"abc\",\"key\":\"k\"}",fresh.takeHistory())
        assertNull("once",fresh.takeHistory())
        assertFalse("the server holds no reference in the clear",box.slots.values.any { it.contains("abc") })
        // A failed upload: the account still comes, without history.
        val box2=Box();val fresh2=DeviceLink.NewPhone(c,box2) { clock }
        val old2=DeviceLink.OldPhone(c,box2,DeviceLink.parse(fresh2.qr)!!,seed.copyOf(),"Мария",{ clock }) { throw IllegalStateException("no network") }
        val code2=old2.start()!!
        fresh2.poll();fresh2.submit(code2)
        assertEquals(DeviceLink.Stage.DONE,old2.poll());assertEquals(DeviceLink.Stage.DONE,fresh2.poll())
        assertArrayEquals(seed,fresh2.takeSeed());assertNull(fresh2.takeHistory())
    }
    @Test fun aCancelOnEitherPhoneEndsTheOther() {
        val box=Box();val (fresh,old)=pair(box)
        old.start();fresh.poll()
        fresh.cancel()
        assertEquals(DeviceLink.Stage.CANCELLED,old.poll())
        val box2=Box();val (fresh2,old2)=pair(box2)
        old2.start();old2.cancel()
        assertEquals(DeviceLink.Stage.CANCELLED,fresh2.poll())
    }
    @Test fun onlyThisAppsQrIsRead() {
        val box=Box();val (fresh,_)=pair(box)
        assertNotNull(DeviceLink.parse(" "+fresh.qr+"\n"))
        assertNull(DeviceLink.parse("https://app.skammessenger.com/u/#ABC"))
        assertNull(DeviceLink.parse("skam-link:2:"+fresh.qr.substringAfter("skam-link:1:")))
        assertNull(DeviceLink.parse(fresh.qr+":x"))
        assertNull(DeviceLink.parse("skam-link:1:short:"+"A".repeat(43)))
        assertNull(DeviceLink.parse("skam-link:1:"+"A".repeat(22)+":"+"A".repeat(42)))
    }
    @Test fun codesAreSixDigits() {
        repeat(500) { assertTrue(Regex("^[0-9]{6}$").matches(DeviceLink.code(c))) }
    }
    @Test fun codesAreLatinDigitsInEveryLanguage() {
        val before=java.util.Locale.getDefault()
        try {
            for(tag in listOf("ar-EG","fa-IR","bn-BD","mr-IN")) {
                java.util.Locale.setDefault(java.util.Locale.forLanguageTag(tag))
                repeat(50) { assertTrue(tag,Regex("^[0-9]{6}$").matches(DeviceLink.code(c))) }
            }
        } finally { java.util.Locale.setDefault(before) }
    }
    @Test fun lostRepliesAreRetriedNotFailed() {
        val box=Box();val (fresh,old)=pair(box)
        val code=old.start()!!;fresh.poll()
        // The proof is stored but its reply lost: the same try is sent again, not counted twice.
        box.loseReply.add("proof1")
        try { fresh.submit(code);org.junit.Assert.fail("the lost reply surfaces") } catch(_:java.io.IOException) { }
        assertEquals(DeviceLink.Stage.CODE,fresh.stage)
        assertTrue(fresh.submit(code))
        // The answer and then the seal are stored with their replies lost: the old phone goes on on its next turns.
        box.loseReply.add("answer1")
        try { old.poll();org.junit.Assert.fail() } catch(_:java.io.IOException) { }
        box.loseReply.add("seal")
        try { old.poll();org.junit.Assert.fail() } catch(_:java.io.IOException) { }
        assertEquals(DeviceLink.Stage.DONE,old.poll())
        assertEquals(DeviceLink.Stage.DONE,fresh.poll())
        assertArrayEquals(seed,fresh.takeSeed())
    }
    @Test fun aFailureTellsTheOtherPhone() {
        val box=Box();val (fresh,old)=pair(box)
        old.start();fresh.poll();fresh.submit("000000")
        box.put(fresh.sid,"answer1",DeviceLink.b64(ByteArray(32)))
        assertEquals(DeviceLink.Stage.FAILED,fresh.poll())
        assertEquals("the old phone stops at once, not after 5 minutes",DeviceLink.Stage.CANCELLED,old.poll())
    }
}
