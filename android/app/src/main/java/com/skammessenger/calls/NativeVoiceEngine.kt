package com.skammessenger.calls

import com.skammessenger.host.*

import com.skammessenger.host.JSArray
import com.skammessenger.host.JSObject
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.CallRtcPlugin

/** The voice channel's mesh (CallRtcPlugin voice*) as NativeVoiceChannel uses it, answered through [LocalCall]. */
internal class NativeVoiceEngine(private val rtc:CallRtcPlugin):VoiceMedia {
    private fun run(method:String,data:JSObject,done:(Result<JSObject>)->Unit) {
        val call=LocalCall(method,data,done)
        try {
            when(method) {
                "voiceJoin" -> rtc.voiceJoin(call)
                "voiceOffer" -> rtc.voiceOffer(call)
                "voiceAccept" -> rtc.voiceAccept(call)
                "voiceAnswer" -> rtc.voiceAnswer(call)
                "voiceIce" -> rtc.voiceIce(call)
                "voiceClose" -> rtc.voiceClose(call)
                "voiceLeave" -> rtc.voiceLeave(call)
                "voiceMute" -> rtc.voiceMute(call)
                "startCallForeground" -> rtc.startCallForeground(call)
                "stopCallForeground" -> rtc.stopCallForeground(call)
                else -> call.reject("unknown $method")
            }
        } catch(error:RuntimeException) { call.reject(error.message ?: "rtc-failed") }
    }
    override fun listen(events:VoiceMediaEvents?) {
        rtc.nativeVoiceEvents=events?.let { ev -> object:CallRtcPlugin.NativeVoiceEvents {
            override fun ice(peer:String?,sdpMid:String?,sdpMLineIndex:Int,candidate:String?) { if(peer!=null && candidate!=null)ev.ice(peer,sdpMid,sdpMLineIndex,candidate) }
            override fun state(peer:String?,state:String?) { if(peer!=null && state!=null)ev.state(peer,state) }
        } }
    }
    override fun join(ice:JSONArray,done:(Result<Unit>)->Unit)=run("voiceJoin",JSObject().put("iceServers",JSArray(ice.toString()))) { done(it.map { }) }
    override fun offer(peer:String,done:(Result<String>)->Unit)=run("voiceOffer",JSObject().put("peer",peer)) { r -> done(r.map { it.getString("sdp") ?: throw CallEngineError("no sdp",null) }) }
    override fun accept(peer:String,sdp:String,done:(Result<String>)->Unit)=run("voiceAccept",JSObject().put("peer",peer).put("sdp",sdp)) { r ->
        done(r.map { it.getString("sdp") ?: throw CallEngineError("no sdp",null) }) }
    override fun answer(peer:String,sdp:String)=run("voiceAnswer",JSObject().put("peer",peer).put("sdp",sdp)) {}
    override fun ice(peer:String,path:IcePath)=run("voiceIce",JSObject().put("peer",peer).put("sdpMid",path.sdpMid ?: JSONObject.NULL)
        .put("sdpMLineIndex",path.sdpMLineIndex).put("candidate",path.candidate)) {}
    override fun close(peer:String)=run("voiceClose",JSObject().put("peer",peer)) {}
    override fun leave()=run("voiceLeave",JSObject()) {}
    override fun mute(muted:Boolean)=run("voiceMute",JSObject().put("muted",muted)) {}
    override fun foreground(on:Boolean,name:String)=if(on)run("startCallForeground",JSObject().put("peerName",name)) {} else run("stopCallForeground",JSObject()) {}
}
