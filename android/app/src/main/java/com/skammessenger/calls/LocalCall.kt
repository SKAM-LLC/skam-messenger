package com.skammessenger.calls

import com.skammessenger.host.*

import com.skammessenger.host.JSObject
import com.skammessenger.host.ModuleCall

/** A plugin method called from native code (the native call logic driving CallRtcPlugin): its answer comes to [done] once,
 * never to the page. Only for plugins that take any ModuleCall (CallRtc); the admitted plugins (Crypto, Net) refuse it. */
internal class LocalCall(method:String,data:JSObject,done:(Result<JSObject>)->Unit)
    :ModuleCall("Native","-1",method,data,answerTo(done)) {
    private companion object {
        fun answerTo(done:(Result<JSObject>)->Unit)=object:ModuleCall.Answer {
            override fun resolved(data:JSObject?) { runCatching { done(Result.success(data ?: JSObject())) } }
            override fun rejected(message:String?,code:String?,error:Exception?,data:JSObject?) {
                runCatching { done(Result.failure(CallEngineError(message?.ifEmpty { null } ?: "rtc-failed",code))) } }
        }
    }
}

internal class CallEngineError(message:String,val code:String?):Exception(message)
