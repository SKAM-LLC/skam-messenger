package com.skammessenger.updates

import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.security.MessageDigest

internal enum class UpdateProblem { VERIFY, NETWORK, SPACE, CANCELLED, CURRENT, PERMISSION, INSTALL }
internal class UpdateFailure(val problem:UpdateProblem):Exception(problem.name)
internal fun verify(condition:Boolean) { if(!condition)throw UpdateFailure(UpdateProblem.VERIFY) }
internal object UpdateRules {
    const val BASE="https://www.skammessenger.com/downloads/"
    const val MANIFEST_LIMIT=8192
    const val APK_LIMIT=209715200L
    val DOMAIN="SKAM-update-manifest-v1:".toByteArray(Charsets.UTF_8)
    fun apkUrl(value:String):String {
        val uri=try { URI(value) } catch(_:Exception) { throw UpdateFailure(UpdateProblem.VERIFY) }
        verify(uri.scheme=="https" && uri.rawAuthority=="www.skammessenger.com" && uri.port == -1 &&
            uri.rawUserInfo==null && uri.rawQuery==null && uri.rawFragment==null &&
            uri.rawPath.matches(Regex("/downloads/[A-Za-z0-9_./-]+\\.apk")) &&
            !uri.rawPath.contains("//") && uri.rawPath.split('/').none { it==".." || it=="." })
        return value
    }
    fun bounded(input:InputStream,maximum:Int):ByteArray {
        val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(4096)
        while(true) { val n=input.read(buffer);if(n<0)break;verify(out.size().toLong()+n<=maximum);out.write(buffer,0,n) }
        return out.toByteArray()
    }
    fun copyApk(input:InputStream,output:OutputStream,size:Long,hash:String,progress:(Long)->Unit,cancelled:()->Boolean={false}) {
        verify(size in 1..APK_LIMIT && hash.matches(Regex("[0-9a-f]{64}")))
        val digest=MessageDigest.getInstance("SHA-256");val buffer=ByteArray(65536);var count=0L
        while(true) {
            if(cancelled())throw UpdateFailure(UpdateProblem.CANCELLED)
            val n=input.read(buffer);if(n<0)break
            verify(n.toLong()<=size-count);output.write(buffer,0,n);digest.update(buffer,0,n);count+=n;progress(count)
        }
        verify(count==size && MessageDigest.isEqual(digest.digest(),hash.chunked(2).map { it.toInt(16).toByte() }.toByteArray()))
    }
}
