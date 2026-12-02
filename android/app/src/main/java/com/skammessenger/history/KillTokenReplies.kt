package com.skammessenger.history

import org.json.JSONObject

/** A conflict is NOT a full observation: fetch authenticated state before changing the journal. */
internal sealed class KillTokenRegistrationReply {
    data class Confirmed(val state:KillTokenServerState):KillTokenRegistrationReply()
    data class Conflict(val incarnation:String,val revision:Long):KillTokenRegistrationReply()
}

/**
 * Parse exact UTF-8 replies only after transport has checked account, origin and socket epoch.
 * No storage mutation, logging, bridge or network here. Errors cannot become journal observations.
 * The server emits compact JSON.stringify objects with scalar fields; accept exactly that subset.
 */
internal object KillTokenReplies {
    private const val MAX_BYTES=2048
    private val stateKeys=setOf("t","id","incarnation","registered","revision","requestId","hash")
    private val receiptKeys=setOf("t","id","revision","requestId","incarnation")
    private val conflictKeys=setOf("t","id","revision","incarnation")

    fun state(bytes:ByteArray,requestId:Int,authenticatedScope:HistoryAccount):KillTokenServerState {
        val o=reply(bytes,requestId)
        demand(string(o,"t")=="kill_token_state",VaultError.INVALID);shape(o,stateKeys)
        val revision=integer(o,"revision",0,1_000_000_000L)
        val registered=o.get("registered")
        demand(registered is Boolean && registered==(revision!=0L),VaultError.INVALID)
        return KillTokenServerState(authenticatedScope,string(o,"incarnation"),revision,
            nullableString(o,"hash"),nullableString(o,"requestId"))
    }

    fun registration(bytes:ByteArray,requestId:Int,authenticatedScope:HistoryAccount,
        pending:SignedKillTokenRegistration):KillTokenRegistrationReply {
        demand(authenticatedScope==pending.scope,VaultError.WRONG_SCOPE)
        val o=reply(bytes,requestId)
        return when(string(o,"t")) {
            "kill_token_registered" -> {
                shape(o,receiptKeys)
                val expected=pending.confirmedState()
                demand(string(o,"incarnation")==expected.incarnation &&
                    integer(o,"revision",1,1_000_000_000L)==expected.revision &&
                    string(o,"requestId")==expected.requestId,VaultError.STALE)
                KillTokenRegistrationReply.Confirmed(expected)
            }
            "kill_token_conflict" -> {
                shape(o,conflictKeys)
                val incarnation=string(o,"incarnation")
                KillTokenWire.validateScope(authenticatedScope.server,authenticatedScope.account,incarnation)
                KillTokenRegistrationReply.Conflict(incarnation,integer(o,"revision",0,1_000_000_000L))
            }
            else -> throw VaultException(VaultError.INVALID)
        }
    }

    private fun reply(bytes:ByteArray,requestId:Int):JSONObject {
        demand(requestId>0 && bytes.size in 2..MAX_BYTES,VaultError.INVALID)
        val text=bytes.toString(Charsets.UTF_8)
        // Round-trip rejects invalid UTF-8; leading BOM is not part of JSON.stringify output.
        demand(text.firstOrNull()=='{' && text.lastOrNull()=='}' && text.toByteArray(Charsets.UTF_8).contentEquals(bytes),VaultError.INVALID)
        // Bound parsing depth BEFORE org.json. Replies have no arrays or nested objects.
        var quoted=false;var escaped=false
        for(i in text.indices) {
            val c=text[i]
            if(quoted) {
                if(escaped)escaped=false else if(c=='\\')escaped=true else if(c=='"')quoted=false
            } else if(c=='"')quoted=true else {
                demand(c!='[' && c!=']' && (c!='{' || i==0) && (c!='}' || i==text.lastIndex),VaultError.INVALID)
            }
        }
        demand(!quoted && !escaped,VaultError.INVALID)
        val o=try { JSONObject(text) } catch(_:Exception) { throw VaultException(VaultError.INVALID) }
        // Detect duplicate keys, lenient org.json syntax, trailing data and noncanonical numbers.
        demand(o.toString().toByteArray(Charsets.UTF_8).contentEquals(bytes),VaultError.INVALID)
        demand(integer(o,"id",1,Int.MAX_VALUE.toLong())==requestId.toLong(),VaultError.STALE)
        if(string(o,"t")=="error") {
            val fields=o.keys().asSequence().toSet()
            demand(fields==setOf("t","id","error") || fields==setOf("t","id","error","code"),VaultError.INVALID)
            demand(string(o,"error").length in 1..512,VaultError.INVALID)
            if(o.has("code"))demand(string(o,"code").length in 1..64,VaultError.INVALID)
            // Keep both token candidates; human-readable server text is never a state transition.
            throw VaultException(VaultError.UNAVAILABLE)
        }
        return o
    }
    private fun shape(o:JSONObject,fields:Set<String>)=demand(o.keys().asSequence().toSet()==fields,VaultError.INVALID)
    private fun string(o:JSONObject,key:String):String {
        val value=o.opt(key);demand(value is String,VaultError.INVALID);return value as String
    }
    private fun nullableString(o:JSONObject,key:String):String? {
        demand(o.has(key),VaultError.INVALID)
        if(o.opt(key)===JSONObject.NULL)return null
        return string(o,key)
    }
    private fun integer(o:JSONObject,key:String,min:Long,max:Long):Long {
        val value=o.opt(key);demand(value is Int || value is Long,VaultError.INVALID)
        val n=(value as Number).toLong();demand(n in min..max,VaultError.INVALID);return n
    }
}
