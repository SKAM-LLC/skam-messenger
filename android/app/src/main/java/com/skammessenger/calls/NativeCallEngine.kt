package com.skammessenger.calls

import com.skammessenger.host.*

import com.skammessenger.host.JSArray
import com.skammessenger.host.JSObject
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.CallRtcPlugin

/** The one-to-one call's media engine (CallRtcPlugin, native WebRTC) as the native call logic uses it - the same methods
 * calls.js calls, answered through [LocalCall]. Each answer comes on the engine's thread (SKAM-RTC). */
internal class NativeCallEngine(private val rtc:CallRtcPlugin):CallMedia {
    data class Sdp(val sdp:String,val type:String,val iceApplied:Int=-1,val relayApplied:Boolean?=null)

    private fun run(method:String,data:JSObject,done:(Result<JSObject>)->Unit) {
        val call=LocalCall(method,data,done)
        try {
            when(method) {
                "startAsCaller" -> rtc.startAsCaller(call)
                "startAsCallee" -> rtc.startAsCallee(call)
                "setRemoteDescription" -> rtc.setRemoteDescription(call)
                "createAnswer" -> rtc.createAnswer(call)
                "restartOffer" -> rtc.restartOffer(call)
                "refreshIce" -> rtc.refreshIce(call)
                "addIceCandidate" -> rtc.addIceCandidate(call)
                "setMuted" -> rtc.setMuted(call)
                "setSpeaker" -> rtc.setSpeaker(call)
                "audioStats" -> rtc.audioStats(call)
                "hangup" -> rtc.hangup(call)
                "startCallForeground" -> rtc.startCallForeground(call)
                "stopCallForeground" -> rtc.stopCallForeground(call)
                "startRingtone" -> rtc.startRingtone(call)
                "stopRingtone" -> rtc.stopRingtone(call)
                "bindIncomingCall" -> rtc.bindIncomingCall(call)
                "dismissIncomingCall" -> rtc.dismissIncomingCall(call)
                "consumePendingCallAccept" -> rtc.consumePendingCallAccept(call)
                "consumePendingCallDecline" -> rtc.consumePendingCallDecline(call)
                else -> call.reject("unknown $method")
            }
        } catch(error:RuntimeException) { call.reject(error.message ?: "rtc-failed") }
    }
    private fun sdpOf(r:Result<JSObject>):Result<Sdp> = r.map { o ->
        Sdp(o.getString("sdp") ?: throw CallEngineError("no sdp",null),o.getString("type") ?: "offer",o.optInt("iceApplied",-1),
            if(o.has("relayApplied"))o.optBoolean("relayApplied") else null) }
    private fun servers(ice:JSONArray,relay:Boolean)=JSObject().put("iceServers",JSArray(ice.toString())).put("relay",relay)

    override fun micAllowed()=rtc.micAllowed()
    override fun listen(events:CallMediaEvents?) {
        rtc.nativeEvents=events?.let { ev -> object:CallRtcPlugin.NativeEvents {
            override fun iceCandidate(sdpMid:String?,sdpMLineIndex:Int,candidate:String?)=ev.iceCandidate(sdpMid,sdpMLineIndex,candidate)
            override fun connectionState(state:String?)=ev.connectionState(state)
            override fun acceptRequested()=ev.acceptRequested()
            override fun declineRequested()=ev.declineRequested()
        } }
    }
    override fun startAsCaller(ice:JSONArray,relay:Boolean,done:(Result<Sdp>)->Unit)=run("startAsCaller",servers(ice,relay)) { done(sdpOf(it)) }
    override fun startAsCallee(ice:JSONArray,relay:Boolean,done:(Result<JSONObject>)->Unit)=run("startAsCallee",servers(ice,relay),done)
    override fun setRemote(sdp:String,type:String,done:(Result<JSONObject>)->Unit)=run("setRemoteDescription",JSObject().put("sdp",sdp).put("type",type),done)
    override fun createAnswer(done:(Result<Sdp>)->Unit)=run("createAnswer",JSObject()) { done(sdpOf(it)) }
    override fun restartOffer(done:(Result<Sdp>)->Unit)=run("restartOffer",JSObject()) { done(sdpOf(it)) }
    override fun refreshIce(ice:JSONArray,relay:Boolean,done:()->Unit)=run("refreshIce",servers(ice,relay)) { done() }
    override fun addIce(path:IcePath,done:(Result<JSONObject>)->Unit)=run("addIceCandidate",
        JSObject().put("sdpMid",path.sdpMid ?: JSONObject.NULL).put("sdpMLineIndex",path.sdpMLineIndex).put("candidate",path.candidate),done)
    override fun setMuted(muted:Boolean)=run("setMuted",JSObject().put("muted",muted)) {}
    override fun setSpeaker(on:Boolean,done:(Boolean)->Unit)=run("setSpeaker",JSObject().put("on",on)) { r -> done(r.getOrNull()?.optBoolean("applied")==true) }
    fun audioStats(done:(Result<JSObject>)->Unit)=run("audioStats",JSObject(),done)
    override fun hangup()=run("hangup",JSObject()) {}
    override fun foreground(on:Boolean,peerName:String)=if(on)run("startCallForeground",JSObject().put("peerName",peerName)) {} else run("stopCallForeground",JSObject()) {}
    /** The system notice of an incoming call follows this call (its ring time) / is taken away. */
    override fun bindIncoming(ref:String,expiresAt:Long,remainingMs:Long)=run("bindIncomingCall",JSObject().put("ref",ref).put("expiresAt",expiresAt).put("remainingMs",remainingMs)) {}
    override fun dismissIncoming(ref:String)=run("dismissIncomingCall",JSObject().put("ref",ref)) {}
    /** The saved press of the notice's «Принять» ([accept]) or «Отклонить», once: [done] (ref, expiresAt, remainingMs) only when one was saved. */
    override fun consumeNoticePress(accept:Boolean,done:(String,Long,Long?)->Unit)=run(if(accept)"consumePendingCallAccept" else "consumePendingCallDecline",JSObject()) { r ->
        val o=r.getOrNull() ?: return@run;val ref=o.getString("ref") ?: return@run
        done(ref,o.optLong("expiresAt",0L),if(o.has("remainingMs"))o.optLong("remainingMs") else null) }
    fun ringtone(on:Boolean)=run(if(on)"startRingtone" else "stopRingtone",JSObject()) {}
}
