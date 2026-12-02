package com.skammessenger.ratchet

import org.json.JSONObject

/** A server permission snapshot is neither an identity certificate nor local contact admission. */
internal data class DmContactPermission(
    val peer:String, val ownerLifecycle:String, val peerLifecycle:String,
    val revision:Long, val allowed:Boolean, val requestId:String?, val outcome:String,
)
/** Persist this exact choice BEFORE sending it. A conflict must never silently rebase a grant. */
internal data class DmContactPermissionChoice(
    val peer:String, val ownerLifecycle:String, val peerLifecycle:String,
    val expectedRevision:Long, val allowed:Boolean, val requestId:String,
)
internal interface DmContactPermissionTransport {
    fun contactPermission(peer:String):DmContactPermission
    fun setContactPermission(choice:DmContactPermissionChoice):DmContactPermission
}
internal object DmContactPermissionWire {
    private const val MAX=9007199254740991L
    private val KEY=Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private fun invalid():Nothing=throw DmV2TransportFailure("invalid contact permission")
    private fun peer(owner:String,peer:String){if(!KEY.matches(owner)||!KEY.matches(peer)||owner==peer)invalid()}
    fun readRequest(owner:String,peer:String):JSONObject {
        peer(owner,peer)
        return JSONObject().put("t","get_contact_permission_v2").put("protocol",2).put("peer",peer)
    }
    fun choiceRequest(owner:String,choice:DmContactPermissionChoice):JSONObject {
        peer(owner,choice.peer)
        if(!ID.matches(choice.ownerLifecycle)||!ID.matches(choice.peerLifecycle)||!ID.matches(choice.requestId)||
            choice.expectedRevision !in 0 until MAX)invalid()
        return JSONObject().put("t","set_contact_permission_v2").put("protocol",2).put("peer",choice.peer)
            .put("ownerLifecycle",choice.ownerLifecycle).put("peerLifecycle",choice.peerLifecycle)
            .put("expectedRevision",choice.expectedRevision).put("allowed",choice.allowed).put("requestId",choice.requestId)
    }
    fun reply(owner:String,peer:String,reply:JSONObject,choice:DmContactPermissionChoice?=null):DmContactPermission {
        peer(owner,peer)
        if(choice!=null){choiceRequest(owner,choice);if(choice.peer!=peer)invalid()}
        val fields=setOf("t","peer","ownerLifecycle","peerLifecycle","revision","allowed","requestId","outcome")
        val present=reply.keys().asSequence().toSet()
        if(!present.containsAll(fields)||present.any{it !in fields&&it!="id"})invalid()
        fun text(field:String):String=reply.opt(field) as? String ?: invalid()
        if(text("t")!="contact_permission_v2"||text("peer")!=peer)invalid()
        val ownerLifecycle=text("ownerLifecycle");val peerLifecycle=text("peerLifecycle")
        if(!ID.matches(ownerLifecycle)||!ID.matches(peerLifecycle))invalid()
        val raw=reply.opt("revision")
        if(raw !is Int&&raw !is Long)invalid()
        val revision=(raw as Number).toLong();if(revision !in 0..MAX)invalid()
        val allowed=reply.opt("allowed") as? Boolean ?: invalid()
        val requestId=when(val value=reply.opt("requestId")){
            JSONObject.NULL->null
            is String->value.also{if(!ID.matches(it))invalid()}
            else->invalid()
        }
        if(revision==0L&&(allowed||requestId!=null))invalid()
        val outcome=text("outcome")
        if(choice==null){if(outcome!="state")invalid()}
        else if(outcome=="applied"||outcome=="replayed"){
            if(revision!=choice.expectedRevision+1||allowed!=choice.allowed||requestId!=choice.requestId||
                ownerLifecycle!=choice.ownerLifecycle||peerLifecycle!=choice.peerLifecycle)invalid()
        }else if(outcome=="conflict"){
            // A different lifecycle can start at zero. Within the same lifecycle
            // a revision below our observed base is rollback, never a usable CAS.
            if(ownerLifecycle==choice.ownerLifecycle&&peerLifecycle==choice.peerLifecycle&&revision<choice.expectedRevision)invalid()
        }else invalid()
        return DmContactPermission(peer,ownerLifecycle,peerLifecycle,revision,allowed,requestId,outcome)
    }
}