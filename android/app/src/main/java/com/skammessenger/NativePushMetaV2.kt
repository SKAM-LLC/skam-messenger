package com.skammessenger

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class NativePushRouteScope(
    val server:String,val account:String,val device:String,val epoch:Long,val route:String,val revision:Long
)
internal data class NativePushHintV2(val scope:NativePushRouteScope,val from:String,val group:Long?,val expiresAt:Long)

/** Strict flat ASCII canonical format; recipient routing hints are NOT signed message authority.
 * No Android/Keystore/JS state needed: the opened slot route store supplies the expected scope/key.
 */
internal object NativePushMetaV2 {
    private const val KEY="[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]"
    private const val ID="[A-Za-z0-9_-]{21}[AQgw]"
    private const val ORIGIN="https://[a-z0-9][a-z0-9.-]{0,252}(?::[1-9][0-9]{1,4})?"
    private const val MAX=9007199254740991L
    private const val TTL=86400000L
    private val canonical=Regex("""\{"v":2,"server":"($ORIGIN)","account":"($KEY)","device":"($ID)","epoch":([1-9][0-9]{0,9}),"route":"($KEY)","revision":([1-9][0-9]{0,15}),"from":"($KEY)","group":(null|[1-9][0-9]{0,15}),"expiresAt":([1-9][0-9]{0,15})\}""")
    private val aad="SKAM-push-meta-v2".toByteArray(Charsets.UTF_8)
    /** A message hint's AAD and a call's: a hint opens only as what it was sealed for (server/push.js). */
    val MESSAGE_AAD:ByteArray get()=aad.copyOf()
    val CALL_AAD:ByteArray get()="SKAM-push-call-v2".toByteArray(Charsets.UTF_8)
    fun parse(bytes:ByteArray):NativePushHintV2 {
        require(bytes.size in 2..1024)
        val text=Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        val match=canonical.matchEntire(text) ?: throw IllegalArgumentException("Invalid push hint")
        // Every capture corresponds to exactly one flat wire field.
        val values=match.groupValues
        val epoch=values[4].toLong().also { require(it in 1..1000000000L) }
        val revision=values[6].toLong().also { require(it in 1..MAX) }
        val group=values[8].takeUnless { it=="null" }?.toLong()?.also { require(it in 1..MAX) }
        val expires=values[9].toLong().also { require(it in 1..MAX) }
        return NativePushHintV2(NativePushRouteScope(values[1],values[2],values[3],epoch,values[5],revision),values[7],group,expires)
    }
    fun open(key:ByteArray,box:String,expected:NativePushRouteScope,now:Long,aad:ByteArray=this.aad):NativePushHintV2?=try {
        require(key.size==32 && now in 0..MAX)
        require(box.length in 40..1403 && Regex("[A-Za-z0-9_-]+").matches(box))
        when(box.length%4){1->error("Invalid box");2->require(box.last() in "AQgw");3->require(box.last() in "AEIMQUYcgkosw048")}
        val raw=PushPrivacy.base64url(box) ?: error("Invalid box")
        require(raw.size in 30..1052)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,raw,0,12));cipher.updateAAD(aad)
        val bytes=cipher.doFinal(raw,12,raw.size-12)
        try { parse(bytes).takeIf { it.scope==expected && it.expiresAt>now && it.expiresAt<=now+TTL+300000 } }
        finally { bytes.fill(0) }
    } catch(_:Exception) { null }
}
