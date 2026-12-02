package com.skammessenger.chats

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/** One of the owner's links as the panel shows it: [url] only on the phone that made it (it alone holds the secret). */
internal data class GroupLinkInfo(val id:String,val url:String?,val approval:Boolean,val expiresAt:Long?,val usageLimit:Int?,
                                  val uses:Int,val pending:Int,val live:Boolean,val revoked:Boolean,val created:Long)
/** A request waiting for the owner: [approval] is its link's choice on this phone (null: a link this phone did not make). */
internal data class GroupJoinRequest(val account:String,val linkId:String,val created:Long,val approval:Boolean?,val requestId:String="",
                                      /** Phase 2: the administrator whose signed approval this phone verified. */
                                      val approvedBy:String?=null)
internal class GroupLinkRefusal(val code:String):Exception(code)

/** The Ed25519 of the join key, behind an interface so the lane's logic runs in a JVM test (the app: sodium). */
internal interface GroupLinkSigner {
    fun publicKey(seed:ByteArray):ByteArray
    fun sign(seed:ByteArray,message:ByteArray):ByteArray
    fun verify(publicKey:ByteArray,message:ByteArray,signature:ByteArray):Boolean
}

/** Groups v2 invite links on this phone. The owner's side: a link is made here
 * and its secret kept in this account's vault ([store]) before the server hears of it; a request is answered only after
 * its signature checks against this phone's own copy of the secret - the server cannot file one - and answered with the
 * ordinary signed invitation ([invite]), so membership stays the owner's signed add. A link «без одобрения» is answered
 * here by [autoPass]: the server's word about a link's choice never decides. The asker's side: [join]. Off Main; [request]
 * throws DmV2Refusal (the server's reason) or a transport failure. */
internal class GroupLinkLane(private val server:String,private val me:String,private val signer:GroupLinkSigner,
                             private val request:(JSONObject)->JSONObject,
                             private val store:()->JSONObject,private val save:(JSONObject)->Unit,
                             private val invite:(group:Long,account:String)->Unit,
                             private val now:()->Long={ System.currentTimeMillis() },
                             /** Phase 2, the owner: the administrator of a verified approval (its device evidence and this
                              * phone's pinned roster - the app's DeviceIdentity), else null. */
                             private val approvedBy:(group:Long,request:JSONObject)->String?={ _,_ -> null },
                             /** Phase 2, an administrator: (statement, sig, device, epoch) of this device's approval. */
                             private val signApproval:(group:Long,account:String,requestId:String,issued:String)->JSONObject={ _,_,_,_ -> throw GroupLinkRefusal("Not an administrator") }) {
    companion object {
        const val MAX_LOCAL=60
        /** A request older than this is never answered here (the server keeps one 7 days; a replay of an old one is refused). */
        const val REQUEST_MS=7*86400_000L
        private const val SKEW_MS=5*60_000L
        private const val MAX_ANSWERED=300
        private val random=SecureRandom()
        fun randomId(bytes:Int):String=GroupLinkFormat.b64(ByteArray(bytes).also { random.nextBytes(it) })
    }
    private fun local(group:Long):JSONArray=store().optJSONArray(group.toString()) ?: JSONArray()
    private fun mine(group:Long):Map<String,JSONObject> {
        val a=local(group);val out=HashMap<String,JSONObject>()
        for(i in 0 until a.length()) a.optJSONObject(i)?.let { o -> if(GroupLinkFormat.decode(o.optString("t"))!=null)out[o.optString("id")]=o }
        return out
    }
    private fun refusal(e:Throwable):Nothing = throw if(e is com.skammessenger.ratchet.DmV2Refusal)GroupLinkRefusal(e.message ?: "") else e

    /** A new link of [group]: kept here first (a lost reply makes the same link again), then published. → its URL. */
    @Synchronized fun create(group:Long,approval:Boolean,expiresAt:Long?,usageLimit:Int?):String {
        val token=randomId(32);val id=GroupLinkFormat.linkId(token)
        val all=store();val list=all.optJSONArray(group.toString()) ?: JSONArray()
        if(list.length()>=MAX_LOCAL)throw GroupLinkRefusal("Too many links")
        list.put(JSONObject().put("id",id).put("t",token).put("a",approval).put("c",now()).put("e",expiresAt ?: JSONObject.NULL))
        all.put(group.toString(),list);save(all)
        val seed=GroupLinkFormat.seed(token)
        try {
            val pk=signer.publicKey(seed)
            request(JSONObject().put("t","create_group_link_v2").put("group",group).put("linkId",id).put("joinKey",GroupLinkFormat.b64(pk))
                .put("expiresAt",expiresAt ?: JSONObject.NULL).put("usageLimit",usageLimit ?: JSONObject.NULL))
        } catch(e:Throwable) {
            // Refused for good: the kept secret goes too (a transport failure keeps it - the same link may be published again).
            if(e is com.skammessenger.ratchet.DmV2Refusal)forget(group,id)
            refusal(e)
        } finally { seed.fill(0) }
        return GroupLinkFormat.url(server,token)
    }
    private fun forget(group:Long,id:String) {
        val all=store();val list=all.optJSONArray(group.toString()) ?: return;val kept=JSONArray()
        for(i in 0 until list.length()) list.optJSONObject(i)?.let { if(it.optString("id")!=id)kept.put(it) }
        if(kept.length()==0)all.remove(group.toString()) else all.put(group.toString(),kept)
        save(all)
    }
    fun links(group:Long):List<GroupLinkInfo> {
        val reply=try { request(JSONObject().put("t","list_group_links_v2").put("group",group)) } catch(e:Throwable) { refusal(e) }
        val a=reply.optJSONArray("links") ?: JSONArray();val out=ArrayList<GroupLinkInfo>()
        // A link revoked, expired or gone from the server: its secret goes from this phone (security review 2026-10-21) - an old
        // request on it is then never answered again, and the phone's limit of kept links is not used up by dead ones.
        val dead=HashSet<String>(mine(group).keys)
        for(i in 0 until a.length()) a.optJSONObject(i)?.let { l -> if(!l.optBoolean("revoked") && (l.isNull("expiresAt") || l.optLong("expiresAt")>now()))dead.remove(l.optString("linkId")) }
        if(dead.isNotEmpty() && reply.has("links"))dead.forEach { forget(group,it) }
        val known=mine(group)
        for(i in 0 until a.length()) a.optJSONObject(i)?.let { l ->
            val id=l.optString("linkId");val k=known[id]
            out.add(GroupLinkInfo(id,k?.let { GroupLinkFormat.url(server,it.optString("t")) },k?.optBoolean("a") ?: true,
                l.optLong("expiresAt").takeIf { !l.isNull("expiresAt") },l.optInt("usageLimit").takeIf { !l.isNull("usageLimit") },
                l.optInt("uses"),l.optInt("pending"),l.optBoolean("live"),l.optBoolean("revoked"),l.optLong("created")))
        }
        return out
    }
    fun revoke(group:Long,id:String) {
        try { request(JSONObject().put("t","revoke_group_link_v2").put("group",group).put("linkId",id)) } catch(e:Throwable) { refusal(e) }
        forget(group,id)
    }
    /** The waiting requests whose proof this phone's copy of the link verifies (others cannot be told from forgeries). */
    fun requests(group:Long):List<GroupJoinRequest> {
        val reply=try { request(JSONObject().put("t","list_join_requests_v2").put("group",group)) } catch(e:Throwable) { refusal(e) }
        val known=mine(group);val a=reply.optJSONArray("requests") ?: JSONArray();val out=ArrayList<GroupJoinRequest>()
        for(i in 0 until a.length()) a.optJSONObject(i)?.let { r ->
            val link=known[r.optString("linkId")] ?: return@let
            // This phone's own checks, whatever the server says (security review 2026-10-21): the link's own expiry, the request's
            // time, and a request answered here once is never answered again.
            if(!link.isNull("e") && link.optLong("e")<=now())return@let
            val issued=runCatching { java.time.Instant.parse(r.optString("issued")).toEpochMilli() }.getOrNull() ?: return@let
            if(issued<now()-REQUEST_MS || issued>now()+SKEW_MS)return@let
            if(link.optJSONObject("r")?.has(r.optString("requestId"))==true)return@let
            if(!verified(link.optString("t"),r))return@let
            // An administrator's approval counts only when this phone verified it; otherwise the request waits as any other.
            val by=if(r.optString("status")=="approved")runCatching { approvedBy(group,r) }.getOrNull() else null
            out.add(GroupJoinRequest(r.optString("account"),r.optString("linkId"),r.optLong("created"),link.optBoolean("a"),r.optString("requestId"),by))
        }
        return out
    }
    private fun verified(token:String,r:JSONObject):Boolean {
        val seed=GroupLinkFormat.seed(token)
        return try {
            val bytes=GroupLinkFormat.requestBytes(server,r.optString("linkId"),r.optString("account"),r.optString("requestId"),r.optString("issued"))
            val sig=runCatching { java.util.Base64.getUrlDecoder().decode(r.optString("sig")) }.getOrNull() ?: return false
            sig.size==64 && signer.verify(signer.publicKey(seed),bytes,sig)
        } catch(_:IllegalArgumentException) { false } finally { seed.fill(0) }
    }
    /** The request [requestId] of [linkId] answered here: kept with the link (the newest few hundred, a week). */
    @Synchronized private fun answered(group:Long,linkId:String,requestId:String) {
        if(requestId.isEmpty())return
        val all=store();val list=all.optJSONArray(group.toString()) ?: return
        for(i in 0 until list.length()) list.optJSONObject(i)?.takeIf { it.optString("id")==linkId }?.let { o ->
            val r=o.optJSONObject("r") ?: JSONObject();r.put(requestId,now())
            val keep=r.keys().asSequence().map { it to r.optLong(it) }.filter { it.second>now()-REQUEST_MS-SKEW_MS }.sortedByDescending { it.second }.take(MAX_ANSWERED)
            o.put("r",JSONObject().also { n -> keep.forEach { (k,v) -> n.put(k,v) } })
        }
        save(all)
    }
    /** The owner answers: an approval sends the invitation first (the asker's phone accepts it), then takes the link's use. */
    fun decide(group:Long,account:String,approve:Boolean) {
        val r=requests(group).firstOrNull { it.account==account }
        if(approve && r==null)throw GroupLinkRefusal("Request not found")
        answer(group,account,approve,r)
    }
    private fun answer(group:Long,account:String,approve:Boolean,r:GroupJoinRequest?) {
        if(r!=null)answered(group,r.linkId,r.requestId)
        if(approve)invite(group,account)
        try { request(JSONObject().put("t","decide_join_request_v2").put("group",group).put("account",account).put("approve",approve)) }
        catch(e:Throwable) { if(!(approve && e is com.skammessenger.ratchet.DmV2Refusal))refusal(e) } // invited already: the add follows anyway
    }
    /** The requests of links «без одобрения» answered at once (each group this phone made such a link of). → how many. */
    fun autoPass():Int {
        var done=0
        for(key in store().keys()) {
            val group=key.toLongOrNull() ?: continue
            // Every group with a link made here: a link without approval, or an administrator's approval, is answered.
            // The server's list first: a link it revoked or let expire loses its secret here and answers nothing more.
            if(runCatching { links(group) }.isFailure)continue
            val waiting=runCatching { requests(group) }.getOrNull() ?: continue
            for(r in waiting) if((r.approval==false || r.approvedBy!=null) && runCatching { answer(group,r.account,true,r) }.isSuccess)done++
        }
        return done
    }
    /** An administrator: the requests waiting (it holds no secret to verify them; the owner's phone verifies before inviting). */
    fun waiting(group:Long):List<GroupJoinRequest> {
        val reply=try { request(JSONObject().put("t","list_join_requests_v2").put("group",group)) } catch(e:Throwable) { refusal(e) }
        val a=reply.optJSONArray("requests") ?: JSONArray()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.optString("status","pending")=="pending" }
            .map { GroupJoinRequest(it.optString("account"),it.optString("linkId"),it.optLong("created"),null,it.optString("requestId")) }
    }
    /** An administrator approves (its device signs; the owner's phone invites) or declines. */
    fun adminDecide(group:Long,r:GroupJoinRequest,approve:Boolean) {
        try {
            if(!approve) { request(JSONObject().put("t","decide_join_request_v2").put("group",group).put("account",r.account).put("approve",false));return }
            val signed=signApproval(group,r.account,r.requestId,GroupLinkFormat.iso(now()))
            request(JSONObject().put("t","approve_join_request_v2").put("group",group).put("account",r.account).put("device",signed.getString("device"))
                .put("epoch",signed.getLong("epoch")).put("statement",signed.getString("statement")).put("sig",signed.getString("sig")))
        } catch(e:Throwable) { refusal(e) }
    }
    /** The asker: a request by the link [token]. → (group, "pending" | "member"). */
    fun join(token:String):Pair<Long,String> {
        val id=GroupLinkFormat.linkId(token);val requestId=randomId(16);val issued=GroupLinkFormat.iso(now())
        val seed=GroupLinkFormat.seed(token)
        val sig=try { signer.sign(seed,GroupLinkFormat.requestBytes(server,id,me,requestId,issued)) } finally { seed.fill(0) }
        val reply=try { request(JSONObject().put("t","join_group_link_v2").put("linkId",id).put("requestId",requestId).put("issued",issued).put("sig",GroupLinkFormat.b64(sig))) }
            catch(e:Throwable) { refusal(e) }
        val group=reply.optLong("group");if(group<=0)throw GroupLinkRefusal("Link unavailable")
        return group to reply.optString("status")
    }
}
