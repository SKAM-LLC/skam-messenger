package com.skammessenger.chats

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import com.skammessenger.ratchet.DmV2Refusal
import com.skammessenger.ratchet.DmV2TransportFailure

/** The owner's and the asker's sides of invite links with a fake server and a fake signature (the format is GroupLinkFormatTest). */
class GroupLinkLaneTest {
    private val server="https://qa.invalid"
    private val me="O".repeat(42)+"A"
    private val asker="P".repeat(42)+"A"
    /** Fake Ed25519: the public key names the seed; a signature is the message hash under the seed. */
    private val signer=object:GroupLinkSigner {
        val seeds=HashMap<String,ByteArray>()
        private fun mac(seed:ByteArray,m:ByteArray)=javax.crypto.Mac.getInstance("HmacSHA256").apply { init(javax.crypto.spec.SecretKeySpec(seed,"HmacSHA256")) }.doFinal(m)
        override fun publicKey(seed:ByteArray):ByteArray { val pk=java.security.MessageDigest.getInstance("SHA-256").digest(seed);seeds[GroupLinkFormat.b64(pk)]=seed.copyOf();return pk }
        override fun sign(seed:ByteArray,message:ByteArray)=mac(seed,message)+ByteArray(32)
        override fun verify(publicKey:ByteArray,message:ByteArray,signature:ByteArray):Boolean {
            val seed=seeds[GroupLinkFormat.b64(publicKey)] ?: return false
            return signature.size==64 && mac(seed,message).contentEquals(signature.copyOfRange(0,32))
        }
    }
    private var kept=JSONObject()
    private val sent=ArrayList<JSONObject>()
    private val invited=ArrayList<Pair<Long,String>>()
    private var answer:(JSONObject)->JSONObject={ JSONObject() }
    private var adminOf:(JSONObject)->String?={ null }
    private fun lane(account:String=me)=GroupLinkLane(server,account,signer,{ r -> sent.add(r);answer(r) },{ JSONObject(kept.toString()) },{ kept=JSONObject(it.toString()) },
        { g,a -> invited.add(g to a) },{ 1792584000000L },{ _,r -> adminOf(r) },
        { g,a,rid,issued -> JSONObject().put("statement","S:$g:$a:$rid:$issued").put("sig","SIG").put("device","D".repeat(22)).put("epoch",2) })

    @Test fun aLinkIsKeptBeforeItIsPublished() {
        var keptWhenAsked=0
        answer={ keptWhenAsked=kept.optJSONArray("7")?.length() ?: 0;JSONObject().put("t","group_link_created_v2") }
        val url=lane().create(7,false,null,10)
        assertEquals(1,keptWhenAsked)
        val token=GroupLinkFormat.token(url,server)!!
        assertEquals(GroupLinkFormat.linkId(token),sent[0].getString("linkId"))
        assertEquals(10,sent[0].getInt("usageLimit"))
        assertTrue("the secret never goes to the server",!sent[0].toString().contains(token))
    }
    @Test fun aRefusalForgetsTheLinkATransportFailureKeepsIt() {
        answer={ throw DmV2Refusal("Not the owner") }
        try { lane().create(7,true,null,null);fail() } catch(e:GroupLinkRefusal) { assertEquals("Not the owner",e.code) }
        assertEquals(null,kept.optJSONArray("7"))
        answer={ throw DmV2TransportFailure("нет соединения") }
        try { lane().create(7,true,null,null);fail() } catch(_:DmV2TransportFailure) {}
        assertEquals(1,kept.getJSONArray("7").length())
    }
    private fun signedRequest(token:String,account:String,forge:Boolean=false,issued:String="2026-10-21T12:00:00Z",rid:String="R".repeat(21)+"A"):JSONObject {
        val id=GroupLinkFormat.linkId(token)
        val seed=if(forge)ByteArray(32) { 9 } else GroupLinkFormat.seed(token)
        val sig=signer.sign(seed,GroupLinkFormat.requestBytes(server,id,account,rid,issued))
        return JSONObject().put("account",account).put("linkId",id).put("requestId",rid).put("issued",issued).put("sig",GroupLinkFormat.b64(sig)).put("created",1L)
    }
    @Test fun onlyRequestsThisPhonesSecretVerifiesAreAnsweredAndAutoLinksAnswerThemselves() {
        answer={ JSONObject() }
        val auto=GroupLinkFormat.token(lane().create(7,false,null,null),server)!!
        val manual=GroupLinkFormat.token(lane().create(7,true,null,null),server)!!
        val forged=signedRequest(auto,"F".repeat(42)+"A",forge=true)
        val good=signedRequest(auto,asker);val waits=signedRequest(manual,"Q".repeat(42)+"A")
        answer={ r -> if(r.getString("t")=="list_join_requests_v2")JSONObject().put("requests",JSONArray().put(forged).put(good).put(waits)) else JSONObject() }
        val shown=lane().requests(7)
        assertEquals(listOf(asker,"Q".repeat(42)+"A"),shown.map { it.account })
        assertEquals(listOf(false,true),shown.map { it.approval })
        sent.clear()
        assertEquals(1,lane().autoPass())
        assertEquals(listOf(7L to asker),invited)
        val decided=sent.filter { it.getString("t")=="decide_join_request_v2" }
        assertEquals(1,decided.size);assertEquals(asker,decided[0].getString("account"));assertTrue(decided[0].getBoolean("approve"))
    }
    @Test fun aRequestAnsweredOnceOrTooOldIsNeverAnsweredAgain() {
        answer={ JSONObject() }
        val auto=GroupLinkFormat.token(lane().create(7,false,null,null),server)!!
        val old=signedRequest(auto,"Q".repeat(42)+"A",issued="2026-10-10T12:00:00Z")
        val fresh=signedRequest(auto,asker)
        answer={ r -> if(r.getString("t")=="list_join_requests_v2")JSONObject().put("requests",JSONArray().put(old).put(fresh))
            else if(r.getString("t")=="list_group_links_v2")JSONObject().put("links",JSONArray().put(JSONObject().put("linkId",GroupLinkFormat.linkId(auto)).put("expiresAt",JSONObject.NULL)))
            else JSONObject() }
        assertEquals(listOf(asker),lane().requests(7).map { it.account })
        assertEquals(1,lane().autoPass())
        assertEquals(0,lane().autoPass())
        assertEquals(listOf(7L to asker),invited)
    }
    @Test fun aRevokedOrDeadLinkLosesItsSecret() {
        answer={ JSONObject() }
        val a=GroupLinkFormat.token(lane().create(7,false,null,null),server)!!
        val b=GroupLinkFormat.token(lane().create(7,true,null,null),server)!!
        lane().revoke(7,GroupLinkFormat.linkId(a))
        assertEquals(1,kept.getJSONArray("7").length())
        answer={ JSONObject().put("links",JSONArray().put(JSONObject().put("linkId",GroupLinkFormat.linkId(b)).put("revoked",true))) }
        lane().links(7)
        assertEquals(null,kept.optJSONArray("7"))
    }
    @Test fun anAdministratorsApprovalCountsOnlyWhenThisPhoneVerifiedIt() {
        answer={ JSONObject() }
        val manual=GroupLinkFormat.token(lane().create(7,true,null,null),server)!!
        val byAdmin=signedRequest(manual,asker).put("status","approved").put("approval",JSONObject().put("statement","x"))
        val forged=signedRequest(manual,"Q".repeat(42)+"A",rid="S".repeat(21)+"A").put("status","approved").put("approval",JSONObject().put("statement","y"))
        answer={ r -> if(r.getString("t")=="list_join_requests_v2")JSONObject().put("requests",JSONArray().put(byAdmin).put(forged)) else JSONObject() }
        adminOf={ r -> if(r.getJSONObject("approval").getString("statement")=="x")"A".repeat(43) else null }
        assertEquals(listOf("A".repeat(43),null),lane().requests(7).map { it.approvedBy })
        assertEquals(1,lane().autoPass())
        assertEquals(listOf(7L to asker),invited)
    }
    @Test fun anAdministratorSignsItsApprovalAndDeclinesWithout() {
        answer={ JSONObject() }
        val r=GroupJoinRequest(asker,"L".repeat(22),1,null,"R".repeat(21)+"A")
        lane("Z".repeat(42)+"A").adminDecide(7,r,true)
        val sentApproval=sent.last()
        assertEquals("approve_join_request_v2",sentApproval.getString("t"))
        assertEquals("S:7:$asker:${"R".repeat(21)}A:2026-10-21T12:00:00Z",sentApproval.getString("statement"))
        assertEquals(2,sentApproval.getInt("epoch"))
        lane("Z".repeat(42)+"A").adminDecide(7,r,false)
        assertEquals("decide_join_request_v2",sent.last().getString("t"));assertEquals(false,sent.last().getBoolean("approve"))
        assertTrue(invited.isEmpty())
    }
    @Test fun aDeclineInvitesNobody() {
        answer={ JSONObject() }
        lane().decide(7,asker,false)
        assertTrue(invited.isEmpty())
        assertEquals(false,sent.last().getBoolean("approve"))
    }
    @Test fun anApprovalOfAnUnverifiedRequestIsRefused() {
        answer={ r -> if(r.getString("t")=="list_join_requests_v2")JSONObject().put("requests",JSONArray()) else JSONObject() }
        try { lane().decide(7,asker,true);fail() } catch(e:GroupLinkRefusal) { assertEquals("Request not found",e.code) }
        assertTrue(invited.isEmpty())
    }
    @Test fun theAskerSignsForItself() {
        val token="A".repeat(43)
        answer={ JSONObject().put("t","group_link_joined_v2").put("group",9).put("status","pending") }
        assertEquals(9L to "pending",lane(asker).join(token))
        val r=sent.single()
        assertEquals(GroupLinkFormat.linkId(token),r.getString("linkId"))
        assertEquals("2026-10-21T12:00:00Z",r.getString("issued"))
        val sig=java.util.Base64.getUrlDecoder().decode(r.getString("sig"))
        val pk=signer.publicKey(GroupLinkFormat.seed(token))
        assertTrue(signer.verify(pk,GroupLinkFormat.requestBytes(server,r.getString("linkId"),asker,r.getString("requestId"),r.getString("issued")),sig))
    }
}
