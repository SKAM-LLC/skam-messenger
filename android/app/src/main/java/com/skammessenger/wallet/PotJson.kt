package com.skammessenger.wallet
import org.json.JSONObject
import org.json.JSONArray

internal object PotJson {
    fun number(o:JSONObject,key:String):Long {val s=o.get(key).toString();require(s.matches(Regex("0|[1-9][0-9]{0,18}")));return s.toLong()}
    private fun small(o:JSONObject,key:String)=if(o.has(key))number(o,key).also{require(it<=Int.MAX_VALUE)}.toInt() else 0
    /** v:1 a pot of a v1 group, v:2 of a v2 group (2026-10-08): the version is part of the hash ([PotConfig.hash]). */
    fun config(o:JSONObject):PotConfig {
        val version=number(o,"v");require((version==1L||version==2L)&&o.getString("network")==PotPolicy.NETWORK)
        val a=o.getJSONArray("members");require(a.length() in 3..5)
        return PotConfig(o.getString("potId"),number(o,"groupId"),o.getString("name"),o.getString("creator"),(0 until a.length()).map{a.getString(it)},number(o,"threshold").also{require(it in 2..4)}.toInt(),version.toInt())
    }
    fun config(c:PotConfig)=JSONObject().put("v",c.version).put("network",PotPolicy.NETWORK).put("potId",c.id).put("groupId",c.groupId).put("name",c.name).put("creator",c.creator).put("members",JSONArray(c.members)).put("threshold",c.threshold)
    fun event(c:PotConfig,actor:String,type:String)=JSONObject().put("v",1).put("network",PotPolicy.NETWORK).put("potId",c.id).put("groupId",c.groupId).put("configHash",c.hash).put("actor",actor).put("type",type).put("createdAt",System.currentTimeMillis())
    fun permission(p:PotPermission)=JSONObject().put("type",when(p.type){0->"Owner";1->"Witness";2->"Active";else->error("Invalid permission type")}).put("id",p.id).put("permission_name",if(p.id==0)"owner" else "pot").put("threshold",p.threshold).put("keys",JSONArray(p.keys.map{JSONObject().put("address",it.first).put("weight",it.second)})).apply{if(p.operations.isNotEmpty())put("operations",p.operations)}
    fun permission(o:JSONObject):PotPermission {
        val keys=o.getJSONArray("keys");require(keys.length() in 1..5)
        return PotPermission(if(o.has("type"))when(o.get("type")){"Owner"->0;"Witness"->1;"Active"->2;else->small(o,"type")}else 0,small(o,"id"),number(o,"threshold").also{require(it<=5)}.toInt(),(0 until keys.length()).map{val k=keys.getJSONObject(it);k.getString("address").lowercase() to number(k,"weight")},o.optString("operations","").lowercase(),small(o,"parent_id"))
    }
    fun rawJson(raw:ByteArray,type:Int,value:JSONObject,permission:Int):JSONObject=with(PotWire){
        val f=parse(raw,setOf(1,4,8,11,14,18));val name=when(type){31->"TriggerSmartContract";46->"AccountPermissionUpdateContract";else->error("Unsupported pot operation")}
        JSONObject().put("ref_block_bytes",PotPolicy.hex(f.bytes(1))).put("ref_block_hash",PotPolicy.hex(f.bytes(4))).put("expiration",f.number(8)).put("timestamp",f.number(14))
            .put("contract",JSONArray().put(JSONObject().put("type",name).put("Permission_id",permission).put("parameter",JSONObject().put("type_url","type.googleapis.com/protocol.$name").put("value",value)))).apply{if(f.number(18)>0)put("fee_limit",f.number(18))}
    }
    fun signedTransfer(raw:ByteArray,signatures:List<String>,permission:Int=2):JSONObject {
        val tx=PotTransaction.parse(raw,permission);val data="a9059cbb"+tx.to.drop(2).padStart(64,'0')+tx.amount.toString(16).padStart(64,'0')
        val value=JSONObject().put("owner_address",tx.from).put("contract_address",tx.token).put("data",data)
        return signed(raw,rawJson(raw,31,value,permission),signatures)
    }
    fun signed(raw:ByteArray,json:JSONObject,signatures:List<String>)=JSONObject().put("visible",false).put("txID",PotPolicy.hex(PotPolicy.hash(raw))).put("raw_data_hex",PotPolicy.hex(raw)).put("raw_data",json).put("signature",JSONArray(signatures))
}
