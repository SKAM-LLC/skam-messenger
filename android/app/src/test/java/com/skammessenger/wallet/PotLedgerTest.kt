package com.skammessenger.wallet

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The page's pots.js / pot-protocol.js journal rules as PotLedger (signatures faked: [good] accepts what it signed). */
class PotLedgerTest {
    private val a="A".repeat(43);private val b="B".repeat(43);private val c="C".repeat(43)
    private val group=7L;private val pot="P".repeat(22)
    private val sig="s".repeat(86);private val bad="b".repeat(86)
    private val ledger=PotLedger { _,s,_ -> s==sig }
    private fun config(v:Int=2)=JSONObject().put("v",v).put("network",PotPolicy.NETWORK).put("potId",pot).put("groupId",group).put("name","Касса")
        .put("creator",a).put("members",JSONArray(listOf(a,b,c))).put("threshold",2)
    private val hash=PotLedger.configHash(config())
    private fun event(type:String,actor:String,extra:JSONObject.()->Unit={})=JSONObject().put("v",1).put("network",PotPolicy.NETWORK).put("potId",pot)
        .put("groupId",group).put("configHash",hash).put("actor",actor).put("type",type).put("createdAt",1000L).apply(extra)
    private fun text(e:JSONObject,s:String=sig)=PotLedger.MARK+JSONObject().put("payload",e.toString()).put("sig",s).toString()
    private val tx="f".repeat(64)
    private fun create(v:Int=2)=event("pot_create",a) { put("config",config(v)) }
    private fun proposal(at:Long=1000L)=event("pot_proposal",a) { put("txID",tx).put("rawTx","00ff").put("purpose","аренда").put("amount","5000000").put("createdAt",at) }

    @Test fun notAPotMessage() { assertNull(PotLedger.parse("hello",a,group));assertFalse(ledger.ingest("hello",a,group)) }
    @Test fun checksTheEnvelope() {
        for(t in listOf(text(create()).replace(a,b),text(event("pot_join",a).put("groupId",8L)),text(event("pot_join",a).put("type","pot_other")),
                text(event("pot_sign",a)) /* no txID */, PotLedger.MARK+"{}"))
            try { PotLedger.parse(t,a,group);fail(t.take(60)) } catch(_:IllegalArgumentException) { }
    }
    @Test fun signatureAndVersion() {
        try { ledger.ingest(text(create(),bad),a,group);fail() } catch(_:IllegalArgumentException) { }
        val v1=PotLedger { _,_,_ -> true }
        val e1=event("pot_create",a) { put("configHash",PotLedger.configHash(config(1))).put("config",config(1)) }
        assertFalse(v1.ingest(text(e1),a,group)) // a V2 group keeps v:2 pots only
        try { ledger.ingest(text(event("pot_create",a) { put("config",config()).put("configHash","0".repeat(64)) }),a,group);fail() } catch(_:IllegalArgumentException) { }
    }
    @Test fun keepsOnceAndCollects() {
        assertTrue(ledger.ingest(text(create()),a,group))
        assertFalse(ledger.ingest(text(create()),a,group))
        assertTrue(ledger.ingest(text(event("pot_join",b)),b,group))
        assertTrue(ledger.ingest(text(proposal()),a,group))
        val pots=ledger.pots();assertEquals(1,pots.size);assertEquals(hash,pots[0].hash);assertEquals(3,pots[0].events.size)
    }
    @Test fun finalizableAtTheThreshold() {
        ledger.ingest(text(create()),a,group);ledger.ingest(text(proposal(at=10_000L)),a,group)
        assertTrue(ledger.finalizable(b,20_000L,emptySet()).isEmpty()) // one signer of two
        ledger.ingest(text(event("pot_sign",b) { put("txID",tx) }),b,group)
        assertEquals(1,ledger.finalizable(b,20_000L,emptySet()).size)
        assertTrue(ledger.finalizable(b,20_000L,setOf("$hash:$tx")).isEmpty()) // tried before
        assertTrue(ledger.finalizable("D".repeat(43),20_000L,emptySet()).isEmpty()) // not a member
        assertTrue(ledger.finalizable(b,10_000L+6*60*60*1000L+1,emptySet()).isEmpty()) // older than 6 hours
    }
    @Test fun bundleKeepsSetupAndTheProposal() {
        ledger.ingest(text(create()),a,group);ledger.ingest(text(event("pot_join",b)),b,group);ledger.ingest(text(proposal()),a,group)
        ledger.ingest(text(event("pot_sign",b) { put("txID",tx) }),b,group)
        val types=ledger.bundle(ledger.pots()[0],tx).map { it.event.getString("type") }
        assertEquals(listOf("pot_create","pot_join","pot_proposal","pot_sign"),types)
    }
    @Test fun strictJsonOnly() {
        assertTrue(PotLedger.strictJson("{\"a\":[1,-2.5e3,true,null,\"x\\u00e9\"]}"))
        for(bad in listOf("{a:1}","{'a':1}","{\"a\":1,}","{\"a\":01}","{\"a\":1} x","{\"a\";1}","/*c*/{}"))assertFalse(bad,PotLedger.strictJson(bad))
        val loose=PotLedger.MARK+"{payload:"+JSONObject.quote(create().toString())+",sig:\""+sig+"\"}"
        try { PotLedger.parse(loose,a,group);fail() } catch(_:IllegalArgumentException) { }
    }
    @Test fun configTypesAreExact() {
        try { PotLedger.configHash(config().put("v","2"));fail() } catch(_:IllegalArgumentException) { }
        try { PotLedger.configHash(config().put("threshold","2"));fail() } catch(_:IllegalArgumentException) { }
        try { PotLedger.configHash(config().put("name",123));fail() } catch(_:IllegalArgumentException) { }
    }
    @Test fun oneFinalizationPerProposal() {
        ledger.ingest(text(create()),a,group);ledger.ingest(text(proposal(at=10_000L)),a,group)
        ledger.ingest(text(proposal(at=10_001L)),a,group);ledger.ingest(text(event("pot_sign",b) { put("txID",tx) }),b,group)
        assertEquals(1,ledger.finalizable(b,20_000L,emptySet()).size)
        assertEquals(ledger.bundle(ledger.pots()[0],null).size,ledger.bundle(ledger.pots()[0],"").size)
    }
    @Test fun messageIdIsStable() {
        assertEquals(PotLedger.messageId("x"),PotLedger.messageId("x"));assertEquals(22,PotLedger.messageId("x").length)
        assertFalse(PotLedger.messageId("x")==PotLedger.messageId("y"))
    }
}
