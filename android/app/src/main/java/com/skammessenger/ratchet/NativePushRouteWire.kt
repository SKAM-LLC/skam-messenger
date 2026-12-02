package com.skammessenger.ratchet

import org.json.JSONObject

/** Native-only transport values; never serialize the token/key to the JavaScript bridge or logs.
 * The caller must persist the exact choice in its admitted slot BEFORE calling registerPushRoute.
 */
internal data class NativePushRouteChoice(val device:String,val epoch:Long,val expectedRevision:Long,
    val requestId:String,val token:String,val route:String,val pushKey:String) {
    override fun toString()="NativePushRouteChoice(redacted)"
}
internal data class NativePushRouteState(val device:String,val epoch:Long,val revision:Long,
    val route:String?,val requestId:String?,val outcome:String?)
internal interface NativePushRouteTransport {
    fun pushRoute(device:String,epoch:Long):NativePushRouteState
    fun registerPushRoute(choice:NativePushRouteChoice):NativePushRouteState
    /** Removes this device's own route; the empty state after it. */
    fun deletePushRoute(device:String,epoch:Long):NativePushRouteState = throw DmV2TransportFailure("native push route removal unsupported")
}
internal object NativePushRouteWire {
    private const val MAX=9007199254740991L
    private val KEY=Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val TOKEN=Regex("[\\x21-\\x7e]{1,4096}")
    private fun invalid():Nothing=throw DmV2TransportFailure("invalid native push route")
    private fun device(owner:String,device:String,epoch:Long) {
        if(!KEY.matches(owner)||!ID.matches(device)||epoch !in 1..1000000000L)invalid()
    }
    fun readRequest(owner:String,device:String,epoch:Long):JSONObject {
        device(owner,device,epoch)
        return JSONObject().put("t","get_native_push_v2").put("device",device).put("epoch",epoch)
    }
    fun deleteRequest(owner:String,device:String,epoch:Long):JSONObject {
        device(owner,device,epoch)
        return JSONObject().put("t","delete_native_push_v2").put("device",device).put("epoch",epoch)
    }
    fun validateToken(token:String) { if(!TOKEN.matches(token))invalid() }
    fun choiceRequest(owner:String,c:NativePushRouteChoice):JSONObject {
        device(owner,c.device,c.epoch)
        if(c.expectedRevision !in 0 until MAX||!ID.matches(c.requestId)||!KEY.matches(c.route)||
            !KEY.matches(c.pushKey))invalid()
        validateToken(c.token)
        return JSONObject().put("t","set_native_push_v2").put("device",c.device).put("epoch",c.epoch)
            .put("expectedRevision",c.expectedRevision).put("requestId",c.requestId).put("token",c.token)
            .put("route",c.route).put("pushKey",c.pushKey)
    }
    fun reply(owner:String,device:String,epoch:Long,o:JSONObject,c:NativePushRouteChoice?=null):NativePushRouteState {
        device(owner,device,epoch)
        if(c!=null){choiceRequest(owner,c);if(c.device!=device||c.epoch!=epoch)invalid()}
        val fields=setOf("t","protocol","device","epoch","revision","route","requestId")+(if(c!=null)setOf("outcome")else emptySet())
        val present=o.keys().asSequence().toSet()
        if(!present.containsAll(fields)||present.any { it !in fields&&it!="id" })invalid()
        fun number(field:String,min:Long,max:Long):Long {
            val raw=o.opt(field);if(raw !is Int&&raw !is Long)invalid()
            return (raw as Number).toLong().also { if(it !in min..max)invalid() }
        }
        fun nullable(field:String,pattern:Regex):String?=when(val raw=o.opt(field)) {
            JSONObject.NULL->null
            is String->raw.also { if(!pattern.matches(it))invalid() }
            else->invalid()
        }
        if(o.opt("t")!="native_push_v2"||number("protocol",2,2)!=2L||o.opt("device")!=device||number("epoch",1,1000000000)!=epoch)invalid()
        val rev=number("revision",0,MAX);val route=nullable("route",KEY);val requestId=nullable("requestId",ID)
        if(rev==0L) { if(route!=null||requestId!=null)invalid() }
        else if(route==null||requestId==null)invalid()
        val outcome=if(c==null)null else o.opt("outcome") as? String ?: invalid()
        if(c!=null)when(outcome) {
            "applied","receipt"->if(rev!=c.expectedRevision+1||route!=c.route||requestId!=c.requestId)invalid()
            "conflict"->if(rev<c.expectedRevision)invalid()
            else->invalid()
        }
        return NativePushRouteState(device,epoch,rev,route,requestId,outcome)
    }
}
