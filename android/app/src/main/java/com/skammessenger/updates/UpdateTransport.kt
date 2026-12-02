package com.skammessenger.updates

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class UpdateTransport(private val client:OkHttpClient=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(15,TimeUnit.SECONDS).readTimeout(20,TimeUnit.SECONDS).callTimeout(5,TimeUnit.MINUTES).build()) {
    @Volatile private var active:okhttp3.Call?=null
    fun cancel(){active?.cancel()}
    private fun response(url:String)=client.newCall(Request.Builder().url(url).header("Cache-Control","no-cache").header("Accept-Encoding","identity").build()).also {active=it}.execute().also {
        if(it.code!=200) { val reason=if(it.code in 300..399)UpdateProblem.VERIFY else UpdateProblem.NETWORK;it.close();throw UpdateFailure(reason) }
        if(it.header("Content-Encoding")?.let { value->value!="identity" }==true) {it.close();throw UpdateFailure(UpdateProblem.VERIFY)}
    }
    fun manifest():Pair<ByteArray,ByteArray> {
        val raw=response(UpdateRules.BASE+"latest.json").use { response->response.body?.byteStream()?.use { UpdateRules.bounded(it,UpdateRules.MANIFEST_LIMIT) } ?: throw UpdateFailure(UpdateProblem.VERIFY) }
        val sig=response(UpdateRules.BASE+"latest.json.sig").use { response->response.body?.byteStream()?.use { UpdateRules.bounded(it,64) } ?: throw UpdateFailure(UpdateProblem.VERIFY) }
        return raw to sig
    }
    fun download(update:VerifiedUpdate,file:File,cancelled:AtomicBoolean,progress:(Long)->Unit) {
        verify(UpdateRules.apkUrl(update.url)==update.url)
        try { response(update.url).use { response->
            val body=response.body ?: throw UpdateFailure(UpdateProblem.VERIFY)
            verify(body.contentLength()==-1L || body.contentLength()==update.size)
            FileOutputStream(file).use { out->body.byteStream().use { input->
                UpdateRules.copyApk(input,out,update.size,update.sha256,progress) { cancelled.get() }
                out.fd.sync()
            } }
        } } catch(e:Exception){file.delete();throw e} finally {active=null}
    }
}
