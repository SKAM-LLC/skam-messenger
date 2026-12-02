package com.skammessenger.wallet

import org.json.JSONObject

/** One signed pot event as a group message carries it (pot-protocol.js parsePotEnvelope), with its parsed content. */
internal class PotEnvelope(val payload:String,val sig:String,val event:JSONObject)

/** A pot as its group's events make it (pot-protocol.js collectPot): its config, the config's hash and its events. */
internal class LedgerPot(val config:JSONObject,val hash:String,val events:List<PotEnvelope>)

/**
 * The shared pots of a V2 account's groups as their history carries them - the page's pots.js journal (ingestPotMessage,
 * collectPot, nativeBundle, finalizeReady) natively, for when the page no longer reads the groups for pots. Only the native
 * wallet approves or signs; this ledger only checks and collects the signed facts. [verify] checks an account's Ed25519
 * signature (DeviceIdentity.verifyExact: the message, the signature and the key in base64url). Not thread-safe; nothing kept.
 */
internal class PotLedger(private val verify:(message:ByteArray,sig:String,key:String)->Boolean) {
    companion object {
        const val MARK="SKAM-POT:"
        const val DOMAIN="SKAM-pot-event-v1:"
        private val TYPES=setOf("pot_create","pot_join","pot_decline","pot_activated","pot_proposal","pot_sign","pot_reject","pot_executed","pot_deposit")
        private val WITH_TX=setOf("pot_proposal","pot_sign","pot_reject","pot_executed","pot_deposit","pot_activated")
        private val KEY=Regex("^[A-Za-z0-9_-]{43}$");private val POT_ID=Regex("^[A-Za-z0-9_-]{22}$");private val HEX64=Regex("^[0-9a-f]{64}$")
        const val MAX_EVENTS=20_000
        const val MAX_BYTES=8*1024*1024
        private const val PROPOSAL_LIFE_MS=6*60*60*1000L
        private fun need(ok:Boolean) { if(!ok)throw IllegalArgumentException("Invalid shared-pot event") }
        private fun bytes(s:String)=s.toByteArray(Charsets.UTF_8).size
        private fun safeLong(v:Any?)=(v as? Number)?.takeIf { it is Int || it is Long }?.toLong()?.takeIf { it in 1..9_007_199_254_740_991L }
        /** Whether [text] is JSON as the page's JSON.parse reads it (review 2026-10-21: org.json also takes unquoted or
         * single-quoted strings, comments and other separators, which the page refuses - both must see the same pots). */
        fun strictJson(text:String):Boolean {
            var i=0
            fun ws() { while(i<text.length && text[i] in " \t\n\r")i++ }
            fun lit(w:String):Boolean { if(!text.startsWith(w,i))return false;i+=w.length;return true }
            fun str():Boolean {
                if(i>=text.length || text[i]!='"')return false;i++
                while(i<text.length) { val ch=text[i]
                    when {
                        ch=='"' -> { i++;return true }
                        ch=='\\' -> { i++;if(i>=text.length)return false
                            when(text[i]) { '"','\\','/','b','f','n','r','t' -> i++
                                'u' -> { if(i+5>text.length || !text.substring(i+1,i+5).all { it.isDigit() || it.lowercaseChar() in 'a'..'f' })return false;i+=5 }
                                else -> return false } }
                        ch<' ' -> return false
                        else -> i++ } }
                return false
            }
            fun num():Boolean {
                val m=Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?").find(text,i)?.takeIf { it.range.first==i } ?: return false
                i=m.range.last+1;return true
            }
            fun value(depth:Int):Boolean {
                if(depth>64)return false
                ws();if(i>=text.length)return false
                return when(text[i]) {
                    '{' -> { i++;ws();if(i<text.length && text[i]=='}') { i++;true } else { while(true) { ws();if(!str())return false;ws()
                        if(i>=text.length || text[i]!=':')return false;i++;if(!value(depth+1))return false;ws()
                        if(i<text.length && text[i]==',') { i++;continue };if(i<text.length && text[i]=='}') { i++;break };return false };true } }
                    '[' -> { i++;ws();if(i<text.length && text[i]==']') { i++;true } else { while(true) { if(!value(depth+1))return false;ws()
                        if(i<text.length && text[i]==',') { i++;continue };if(i<text.length && text[i]==']') { i++;break };return false };true } }
                    '"' -> str()
                    't' -> lit("true");'f' -> lit("false");'n' -> lit("null")
                    else -> num()
                }
            }
            if(!value(0))return false;ws();return i==text.length
        }
        /** A pot config (pot-protocol.js validateConfig) and its hash; throws when it is not one. The page's types exactly: a
         * number is a number and a text a text (review 2026-10-21: org.json would take "2" for 2). */
        fun configHash(c:JSONObject):String {
            need(c.opt("v").let { it is Int && (it==1 || it==2) } && c.opt("network")==PotPolicy.NETWORK && c.opt("potId") is String)
            need(safeLong(c.opt("groupId"))!=null && c.opt("name") is String && c.opt("creator") is String && c.opt("threshold") is Int)
            val members=c.opt("members") as? org.json.JSONArray;need(members!=null && (0 until members!!.length()).all { members.opt(it) is String })
            return try { PotJson.config(c).also { need(it.version==c.optInt("v")) }.hash } catch(e:IllegalArgumentException) { throw e } catch(_:Exception) { need(false);"" }
        }
        /** [text] as a pot event of [sender] in [group], checked as the page does (never its signature: [PotLedger.ingest]). */
        fun parse(text:String,sender:String,group:Long):PotEnvelope? {
            if(!text.startsWith(MARK))return null
            need(text.length<=15_000)
            need(strictJson(text.removePrefix(MARK)))
            val envelope=runCatching { JSONObject(text.removePrefix(MARK)) }.getOrNull() ?: throw IllegalArgumentException("Invalid shared-pot event")
            val payload=envelope.opt("payload") as? String;val sig=envelope.opt("sig") as? String
            need(payload!=null && bytes(payload)<=12_000 && sig!=null && Regex("^[A-Za-z0-9_-]{86}$").matches(sig))
            need(strictJson(payload!!))
            val e=runCatching { JSONObject(payload) }.getOrNull() ?: throw IllegalArgumentException("Invalid shared-pot event")
            need(e.opt("v")==1 && e.optString("network")==PotPolicy.NETWORK && e.optString("type") in TYPES && KEY.matches(e.optString("actor")))
            need(e.optString("actor")==sender && safeLong(e.opt("groupId"))==group && group>0 && POT_ID.matches(e.optString("potId")) && HEX64.matches(e.optString("configHash")))
            need(safeLong(e.opt("createdAt"))!=null)
            val type=e.getString("type")
            if(type=="pot_create") {
                val c=e.optJSONObject("config");need(c!=null)
                configHash(c!!)
                need(c.optString("creator")==sender && safeLong(c.opt("groupId"))==group && c.optString("potId")==e.getString("potId"))
            }
            if(type in WITH_TX)need(HEX64.matches(e.optString("txID")))
            if(type=="pot_proposal") {
                val raw=e.opt("rawTx") as? String;need(raw!=null && Regex("^[0-9a-f]{2,16384}$").matches(raw) && raw.length%2==0)
                val purpose=e.opt("purpose") as? String;need(purpose!=null && purpose.codePointCount(0,purpose.length)<=80)
                need(Regex("^[1-9][0-9]{0,77}$").matches(e.optString("amount")))
            }
            return PotEnvelope(payload!!,sig!!,e)
        }
        /** The group message an event goes as: always the same id for the same event (pots.js eventMessageId). */
        fun messageId(payload:String):String {
            val d=java.security.MessageDigest.getInstance("SHA-256").digest(("SKAM-pot-message-v2:$payload").toByteArray(Charsets.UTF_8)).copyOf(16)
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(d)
        }
    }
    private val entries=LinkedHashMap<String,PotEnvelope>()
    private var total=0
    val size get()=entries.size

    /** A pot event of [sender] in V2 group [group] kept (a v:2 pot only): false when it is not a pot event or already kept.
     * Throws for an invalid one, a bad signature, a v1 pot or a full journal - nothing is kept then. */
    fun ingest(text:String,sender:String,group:Long):Boolean {
        val e=parse(text,sender,group) ?: return false
        if(!verify((DOMAIN+e.payload).toByteArray(Charsets.UTF_8),e.sig,sender))throw IllegalArgumentException("Pot account signature is invalid")
        if(e.event.getString("type")=="pot_create") {
            val c=e.event.getJSONObject("config")
            if(c.opt("v")!=2)return false // a v2 group takes v:2 pots only
            if(configHash(c)!=e.event.getString("configHash"))throw IllegalArgumentException("Pot configuration mismatch")
        }
        if(entries.containsKey(e.payload))return false
        if(entries.size>=MAX_EVENTS)throw IllegalStateException("Pot journal is full")
        if(total+bytes(e.payload)>MAX_BYTES)throw IllegalStateException("Pot journal storage limit")
        entries[e.payload]=e;total+=bytes(e.payload)
        return true
    }
    /** The pots kept (pot-protocol.js collectPot per group and config hash). */
    fun pots():List<LedgerPot> {
        val byPot=LinkedHashMap<String,MutableList<PotEnvelope>>()
        for(e in entries.values)byPot.getOrPut(e.event.getLong("groupId").toString()+":"+e.event.getString("configHash")) { ArrayList() }.add(e)
        return byPot.values.mapNotNull { collect(it) }
    }
    private fun collect(list:List<PotEnvelope>):LedgerPot? {
        val first=list.firstOrNull { it.event.getString("type")=="pot_create" } ?: return null
        val c=first.event.getJSONObject("config");val hash=first.event.getString("configHash")
        val members=c.getJSONArray("members").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
        val events=list.filter { e -> e.event.getString("configHash")==hash && e.event.getString("potId")==c.getString("potId") &&
            e.event.getLong("groupId")==c.getLong("groupId") && e.event.getString("actor") in members }
            .filter { it.event.getString("type")!="pot_create" || it===first }
        return LedgerPot(c,hash,events)
    }
    /** What the wallet gets for [txID] (or the last 20 proposals and deposits): the setup and those proposals (nativeBundle). */
    fun bundle(pot:LedgerPot,txID:String?):List<PotEnvelope> {
        val ids=pot.events.filter { it.event.getString("type") in setOf("pot_proposal","pot_deposit") }.map { it.event.getString("txID") }.distinct()
        // An empty txID is none, as the page's falsy check (review 2026-10-21).
        val selected=txID?.takeIf { it.isNotEmpty() }?.let { setOf(it) } ?: ids.takeLast(20).toSet()
        val out=pot.events.filter { e -> val t=e.event.getString("type")
            t in setOf("pot_create","pot_join","pot_decline","pot_activated") || e.event.optString("txID") in selected }
        need(out.size<=256 && out.sumOf { bytes(it.payload) }<=180_000)
        return out
    }
    /** The proposals [me] may finalize now (finalizeReady): a pot it is in, a proposal under 6 hours old whose distinct
     * signers reach the threshold, not tried before ([tried] keys "<hash>:<txID>"). */
    fun finalizable(me:String,now:Long,tried:Set<String>):List<Pair<LedgerPot,String>> {
        val out=ArrayList<Pair<LedgerPot,String>>();val seen=HashSet<String>()
        for(pot in pots()) {
            val members=pot.config.getJSONArray("members").let { a -> (0 until a.length()).map { a.getString(it) } }
            if(me !in members)continue
            val threshold=pot.config.getInt("threshold")
            for(p in pot.events.map { it.event }.filter { it.getString("type")=="pot_proposal" }) {
                if(now-p.getLong("createdAt")>PROPOSAL_LIFE_MS)continue
                val tx=p.getString("txID");if("${pot.hash}:$tx" in tried)continue
                val signers=pot.events.map { it.event }.filter { it.optString("txID")==tx && it.getString("type") in setOf("pot_proposal","pot_sign") }.map { it.getString("actor") }.toSet()
                // The same proposal re-posted is one finalization, not two (review 2026-10-21).
                if(signers.size>=threshold && seen.add("${pot.hash}:$tx"))out.add(pot to tx)
            }
        }
        return out
    }
}
