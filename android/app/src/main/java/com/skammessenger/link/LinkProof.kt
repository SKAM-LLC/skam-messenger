package com.skammessenger.link

import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Links without the internet: how two phones nearby know each other as contacts without
 * telling anyone else who they are. Each device pair holds a pair key made of both devices' halves (LinkKeyWire, kept in
 * NativeLinkPairs). Over a fresh Nearby connection each side sends a random nonce (HELLO), then one tag per pair key it holds
 * (PROOF): HMAC-SHA256 of the key over the two nonces in order, the side's role and the connection's own UKEY2 token (so a tag
 * cannot be carried to another connection). A side finds the other among its own keys by the tag the other could only make
 * with their common key; a stranger's tags match nothing, and a stranger learns nothing from them.
 */
internal object LinkProof {
    const val NONCE=16
    const val TAG=16
    /** An answer over the link: the half sealed (32 bytes) and its tag. */
    const val ANSWER=32+TAG
    private val ANSWER_KEY="SKAM-link-answer-v1".toByteArray(Charsets.UTF_8)
    /** A side of a pair made in person: its account (43), device (22) and half (32), sealed (AES-GCM, 16-byte tag). */
    const val PAIRED=43+22+32+16
    private val PAIR_KEY="SKAM-link-qr-v1".toByteArray(Charsets.UTF_8)
    private val ACCOUNT=Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val DEVICE=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    class Paired(val account:String,val device:String,val half:ByteArray)
    private val PAIR="SKAM-link-pair-v1".toByteArray(Charsets.UTF_8)
    private val PROOF="SKAM-link-proof-v1".toByteArray(Charsets.UTF_8)

    /** The pair key of two halves, the same on both phones (the halves in byte order). */
    fun pairKey(a:ByteArray,b:ByteArray):ByteArray {
        require(a.size==32 && b.size==32)
        val (lo,hi)=if(compare(a,b)<=0)a to b else b to a
        val d=java.security.MessageDigest.getInstance("SHA-256")
        d.update(PAIR);d.update(lo);d.update(hi)
        return d.digest()
    }
    /** The two nonces in byte order and the connection's token: what both sides prove over. Role 1 is the smaller nonce's side. */
    fun transcript(mine:ByteArray,theirs:ByteArray,token:ByteArray):ByteArray {
        val (lo,hi)=if(compare(mine,theirs)<=0)mine to theirs else theirs to mine
        return lo+hi+token
    }
    fun role(mine:ByteArray,theirs:ByteArray)=if(compare(mine,theirs)<0)1 else 2
    fun tag(key:ByteArray,role:Int,transcript:ByteArray):ByteArray {
        val mac=Mac.getInstance("HmacSHA256");mac.init(SecretKeySpec(key,"HmacSHA256"))
        mac.update(PROOF);mac.update(role.toByte());mac.update(transcript)
        return mac.doFinal().copyOf(TAG)
    }
    /**
     * This device's half [mine] handed to the contact device whose
     * half [theirs] came through the server, over the link instead of the server. Sealed under a key from [theirs] and this
     * connection's transcript - only that device holds it - with a tag in this side's [role] that the device checks; nothing in
     * it names anyone, and it opens on no other connection.
     */
    fun answer(mine:ByteArray,theirs:ByteArray,role:Int,transcript:ByteArray):ByteArray {
        require(mine.size==32 && theirs.size==32)
        val (seal,check)=answerKeys(theirs,transcript)
        try {
            val sealed=ByteArray(32) { (mine[it].toInt() xor seal[it].toInt()).toByte() }
            return sealed+answerTag(check,role,sealed)
        } finally { seal.fill(0);check.fill(0) }
    }
    /** The half inside [entry] when it was sealed for this device's own half [own] by the other side in [role]; null otherwise. */
    fun openAnswer(entry:ByteArray,own:ByteArray,role:Int,transcript:ByteArray):ByteArray? {
        if(entry.size!=ANSWER || own.size!=32)return null
        val (seal,check)=answerKeys(own,transcript)
        try {
            val sealed=entry.copyOf(32)
            if(!java.security.MessageDigest.isEqual(answerTag(check,role,sealed),entry.copyOfRange(32,ANSWER)))return null
            return ByteArray(32) { (sealed[it].toInt() xor seal[it].toInt()).toByte() }
        } finally { seal.fill(0);check.fill(0) }
    }
    /**
     * Who this side is and its fresh half, for the phone that showed or scanned the code
     * with [secret] - sealed under a key from that secret and this connection's transcript, this side's [role] in the nonce and
     * the data. Without the code it reads as noise and opens on no other connection.
     */
    fun sealPair(secret:ByteArray,role:Int,transcript:ByteArray,account:String,device:String,half:ByteArray):ByteArray {
        require(secret.size==32 && half.size==32 && ACCOUNT.matches(account) && DEVICE.matches(device))
        val plain=account.toByteArray(Charsets.US_ASCII)+device.toByteArray(Charsets.US_ASCII)+half
        try { return pairCipher(Cipher.ENCRYPT_MODE,secret,role,transcript).doFinal(plain) } finally { plain.fill(0) }
    }
    /** The other side of a pair made in person, sealed by it in [role] under [secret]; null for anything else. */
    fun openPair(secret:ByteArray,role:Int,transcript:ByteArray,sealed:ByteArray):Paired? {
        if(sealed.size!=PAIRED || secret.size!=32)return null
        val plain=try { pairCipher(Cipher.DECRYPT_MODE,secret,role,transcript).doFinal(sealed) } catch(_:java.security.GeneralSecurityException) { return null }
        try {
            if(plain.size!=PAIRED-16)return null
            val account=String(plain,0,43,Charsets.US_ASCII);val device=String(plain,43,22,Charsets.US_ASCII)
            if(!ACCOUNT.matches(account) || !DEVICE.matches(device))return null
            return Paired(account,device,plain.copyOfRange(65,97))
        } finally { plain.fill(0) }
    }
    private fun pairCipher(mode:Int,secret:ByteArray,role:Int,transcript:ByteArray):Cipher {
        val key=hmac(secret,PAIR_KEY+transcript)
        try {
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(mode,SecretKeySpec(key,"AES"),GCMParameterSpec(128,ByteArray(12).also { it[0]=role.toByte() }))
            cipher.updateAAD(PAIR_KEY+byteArrayOf(role.toByte()))
            return cipher
        } finally { key.fill(0) }
    }
    private fun answerKeys(half:ByteArray,transcript:ByteArray):Pair<ByteArray,ByteArray> {
        val key=hmac(half,ANSWER_KEY+transcript)
        try { return hmac(key,"seal".toByteArray(Charsets.UTF_8)) to hmac(key,"check".toByteArray(Charsets.UTF_8)) } finally { key.fill(0) }
    }
    private fun answerTag(check:ByteArray,role:Int,sealed:ByteArray)=hmac(check,byteArrayOf(role.toByte())+sealed).copyOf(TAG)
    private fun hmac(key:ByteArray,data:ByteArray):ByteArray {
        val mac=Mac.getInstance("HmacSHA256");mac.init(SecretKeySpec(key,"HmacSHA256"));return mac.doFinal(data)
    }
    private fun compare(a:ByteArray,b:ByteArray):Int {
        for(i in 0 until minOf(a.size,b.size)) { val c=(a[i].toInt() and 0xff)-(b[i].toInt() and 0xff);if(c!=0)return c }
        return a.size-b.size
    }
}
