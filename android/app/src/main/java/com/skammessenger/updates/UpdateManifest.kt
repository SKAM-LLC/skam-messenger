package com.skammessenger.updates

import com.skammessenger.SodiumRuntime
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal data class VerifiedUpdate(val versionCode:Long,val versionName:String,val sha256:String,val size:Long,
    val url:String,val minSdk:Int,val publishedAt:String,val json:ByteArray,val signature:ByteArray)
internal object UpdateManifest {
    fun verifyAndParse(raw:ByteArray,signature:ByteArray,publicKey:ByteArray,installed:Long,sdk:Int,highestSeen:Long=installed):VerifiedUpdate {
        verify(raw.size in 1..UpdateRules.MANIFEST_LIMIT && signature.size==64 && publicKey.size==32)
        val tagged=UpdateRules.DOMAIN+raw
        verify(SodiumRuntime.instance.cryptoSignVerifyDetached(signature,tagged,tagged.size,publicKey))
        // No parsing of attacker-controlled fields until the exact downloaded bytes authenticate.
        try {
            val text=Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString()
            val parser=org.json.JSONTokener(text)
            val o=parser.nextValue() as? JSONObject ?: throw UpdateFailure(UpdateProblem.VERIFY)
            verify(parser.nextClean()=='\u0000')
            verify(o.keys().asSequence().toSet()==setOf("v","versionCode","versionName","sha256","size","url","minSdk","publishedAt"))
            fun integer(key:String):Long { val n=o.get(key);verify(n is Int || n is Long);return (n as Number).toLong() }
            fun string(key:String):String {val s=o.get(key);verify(s is String);return s as String}
            verify(integer("v")==1L)
            val version=integer("versionCode");verify(version in 1..2100000000 && version>=highestSeen)
            if(version<=installed)throw UpdateFailure(UpdateProblem.CURRENT)
            val name=string("versionName");verify(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,47}")))
            val hash=string("sha256");verify(hash.matches(Regex("[0-9a-f]{64}")))
            val size=integer("size");verify(size in 1..UpdateRules.APK_LIMIT)
            val min=integer("minSdk");verify(min in 24..sdk.toLong())
            val published=string("publishedAt");verify(published.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")))
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'",Locale.ROOT).apply {isLenient=false;timeZone=TimeZone.getTimeZone("UTC")}.parse(published) ?: throw UpdateFailure(UpdateProblem.VERIFY)
            return VerifiedUpdate(version,name,hash,size,UpdateRules.apkUrl(string("url")),min.toInt(),published,raw.copyOf(),signature.copyOf())
        } catch(e:UpdateFailure) {throw e} catch(_:Exception) {throw UpdateFailure(UpdateProblem.VERIFY)}
    }
}
