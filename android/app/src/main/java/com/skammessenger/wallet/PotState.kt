package com.skammessenger.wallet
import org.json.JSONObject
import org.json.JSONArray

/** Input has already passed account-signature verification in WalletPlugin. Rebuild order-independently. */
internal class PotState(payloads:List<String>) {
    val config:PotConfig
    val joins=linkedMapOf<String,JSONObject>()
    val proposals=linkedMapOf<String,JSONObject>()
    val deposits=linkedMapOf<String,JSONObject>()
    val signatures=linkedMapOf<String,MutableMap<String,String>>()
    val declined=mutableSetOf<String>()
    val rejected=linkedMapOf<String,MutableSet<String>>()
    val activated:JSONObject?
    val address:String?
    init {
        require(payloads.size in 1..256&&payloads.sumOf{it.toByteArray(Charsets.UTF_8).size}<=180_000)
        val events=payloads.distinct().map{PotPolicy.boundedJson(it);JSONObject(it)}
        val creates=events.filter{it.getString("type")=="pot_create"};require(creates.isNotEmpty()){"The original pot invitation is required"}
        val create=creates.first();config=PotJson.config(create.getJSONObject("config"));require(creates.all{PotJson.config(it.getJSONObject("config"))==config&&it.getString("actor")==config.creator});require(create.getString("actor")==config.creator)
        events.forEach{e->require(PotJson.number(e,"v")==1L&&e.getString("network")==PotPolicy.NETWORK&&e.getString("potId")==config.id&&PotJson.number(e,"groupId")==config.groupId&&e.getString("configHash")==config.hash&&e.getString("actor") in config.members)}
        for(e in events.filter{it.getString("type")=="pot_join"}){
            val actor=e.getString("actor");val addr=WalletTronAddress.canonical(e.getString("address"))
            require(PotNativeKeys.signer(PotNativeKeys.proof(config,actor,addr),e.getString("proof"))==addr){"No proof of ownership for the participant key"}
            val prior=joins[actor];require(prior==null||prior.getString("address")==addr){"Conflicting participant keys"};joins[actor]=e
        }
        require(joins.values.map{it.getString("address")}.distinct().size==joins.size){"Participants must have different keys"}
        address=joins[config.creator]?.optString("bootstrap")?.takeIf{it.isNotBlank()}?.let(WalletTronAddress::canonical)
        require(address==null||joins.values.none{it.getString("address")==address})
        val activations=events.filter{it.getString("type")=="pot_activated"}
        require(activations.all{it.getString("actor")==config.creator&&it.getString("address")==address})
        activated=activations.maxByOrNull{PotJson.number(it,"createdAt")} // A reviewed replacement may renew an expired activation; permissions remain fixed by config.
        events.filter{it.getString("type")=="pot_decline"}.forEach{declined+=it.getString("actor")}
        for(e in events.filter{it.getString("type")=="pot_proposal"}){
            require(joins.size==config.members.size&&activated!=null)
            val id=e.getString("txID");val raw=e.getString("rawTx").hexBytes();val tx=PotTransaction.parse(raw)
            require(PotPolicy.hex(PotPolicy.hash(raw))==id&&tx.from==WalletTronAddress.hex(address!!)&&tx.token==WalletTronAddress.hex(PotPolicy.TOKEN)&&tx.to==WalletTronAddress.hex(e.getString("to"))&&tx.amount.toString()==e.getString("amount"))
            require(e.getString("purpose").codePointCount(0,e.getString("purpose").length)<=80)
            val actor=e.getString("actor");val signature=e.getString("signature")
            require(PotNativeKeys.signer(id.hexBytes(),signature)==joins.getValue(actor).getString("address"))
            val old=proposals[id];require(old==null||old.getString("rawTx")==e.getString("rawTx"))
            proposals[id]=e;signatures.getOrPut(id){linkedMapOf()}[actor]=signature
        }
        for(e in events.filter{it.getString("type")=="pot_deposit"}){
            require(activated!=null&&e.getString("address")==address&&e.getString("actor") in joins)
            WalletTronAddress.canonical(e.getString("from"));require(e.getString("txID").matches(Regex("[0-9a-f]{64}")))
            require(e.getString("amount").matches(Regex("[1-9][0-9]{0,77}")))
            val old=deposits[e.getString("txID")];require(old==null||(old.getString("from")==e.getString("from")&&old.getString("amount")==e.getString("amount")))
            deposits[e.getString("txID")]=e
        }
        for(e in events.filter{it.getString("type")=="pot_sign"}){
            val id=e.getString("txID");val proposal=proposals[id]?:continue;val actor=e.getString("actor");val sig=e.getString("signature")
            require(PotNativeKeys.signer(id.hexBytes(),sig)==joins.getValue(actor).getString("address"))
            signatures.getOrPut(id){linkedMapOf()}[actor]=sig
        }
        events.filter{it.getString("type")=="pot_reject"}.forEach{rejected.getOrPut(it.getString("txID")){mutableSetOf()}+=it.getString("actor")}
    }
    fun signerAddresses()=joins.values.map{it.getString("address")}.toSet()
    fun ready(){require(joins.size==config.members.size&&address!=null&&(activated!=null||declined.isEmpty())) {"Wait for every selected participant"}}
    fun json()=JSONObject().put("config",PotJson.config(config)).put("configHash",config.hash).put("address",address?:JSONObject.NULL)
        .put("deposits",JSONArray(deposits.values.toList())).put("joins",JSONObject(joins as Map<*,*>)).put("declined",JSONArray(declined.toList())).put("activation",activated?:JSONObject.NULL)
        .put("proposals",JSONArray(proposals.map{(id,e)->JSONObject(e.toString()).put("expiration",PotTransaction.parse(e.getString("rawTx").hexBytes()).expiration).put("signers",JSONArray(signatures[id]?.keys?.toList()?:emptyList<String>())).put("declinedBy",JSONArray(rejected[id]?.toList()?:emptyList<String>()))}))
}

/** A tiny public validator shared by the Java bridge. No signing or account key access. */
object PotBridgePolicy {
    @JvmStatic fun actor(payload:String):String {
        PotPolicy.boundedJson(payload)
        val e=JSONObject(payload);require(PotJson.number(e,"v")==1L&&e.getString("network")==PotPolicy.NETWORK)
        require(e.getString("type") in setOf("pot_create","pot_join","pot_decline","pot_activated","pot_proposal","pot_sign","pot_reject","pot_executed","pot_deposit"))
        require(e.getString("configHash").matches(Regex("[0-9a-f]{64}"))&&e.getString("potId").matches(Regex("[A-Za-z0-9_-]{22}")))
        require(PotJson.number(e,"groupId")>0&&PotJson.number(e,"createdAt")>0);val actor=e.getString("actor");PotPolicy.member(actor);return actor
    }
    @JvmStatic fun chainStatus(payloads:JSONArray):JSONObject=chainStatus(payloads,PotNile())
    internal fun chainStatus(payloads:JSONArray,nile:PotChainReader):JSONObject {
        val state=PotState((0 until payloads.length()).map{payloads.getString(it)})
        // Confirming participation does not create a blockchain account or its permissions.
        // Return local progress without contacting Nile until an activation exists.
        if(state.activated==null){
            val phase=when {
                state.declined.isNotEmpty()->"declined"
                state.joins.size==state.config.members.size&&state.address!=null->"ready_to_activate"
                else->"awaiting_members"
            }
            return JSONObject().put("phase",phase).put("protected",false).put("confirmed",state.joins.size)
                .put("memberCount",state.config.members.size).put("transactions",JSONObject())
        }
        state.ready()
        val address=state.address!!;nile.network()
        // A submitted transaction is not yet part of the solidified account state.
        // Never compare old permissions with the new configuration while it is pending.
        val activationId=state.activated!!.getString("txID")
        val activationStatus=nile.status(activationId)
        require(activationStatus in setOf("pending","failed","confirmed")){"Unexpected activation status"}
        if(activationStatus!="confirmed")return JSONObject()
            .put("phase",if(activationStatus=="pending")"activation_pending" else "activation_failed")
            .put("protected",false).put("activationStatus",activationStatus)
            .put("transactions",JSONObject().put(activationId,activationStatus))
        nile.permissions(address,state.signerAddresses(),state.config.threshold,true)
        val statuses=JSONObject();state.proposals.keys.toList().takeLast(20).forEach{statuses.put(it,nile.status(it))};state.deposits.values.toList().takeLast(20).forEach{statuses.put(it.getString("txID"),nile.depositStatus(it))}
        return JSONObject().put("phase","active").put("activationStatus","confirmed").put("transactions",statuses).put("protected",true).put("checkedAt",System.currentTimeMillis()).put("address",address)
            .put("balance",nile.balance(address).toString()).put("trx",nile.trx(address).toString())
    }
    /** Broadcast an approved proposal; [keep] writes the signed transaction to the account slot's pot journal before it. */
    internal fun finalize(keep:(String,JSONObject)->Unit,owner:String,payloads:JSONArray,id:String):JSONObject {
        val state=PotState((0 until payloads.length()).map{payloads.getString(it)});state.ready();require(owner in state.config.members)
        val proposal=state.proposals[id]?:error("Proposal missing");val signatures=state.signatures.getValue(id)
        require(signatures.size>=state.config.threshold){"More signatures required"}
        require(PotTransaction.parse(proposal.getString("rawTx").hexBytes()).expiration>System.currentTimeMillis()+30_000){"Proposal expired"}
        val nile=PotNile();val status=nile.status(id)
        if(status!="pending")return JSONObject().put("txID",id).put("status",status)
        nile.validateProposal(state.config,state.address!!,state.signerAddresses(),proposal)
        val signed=PotJson.signedTransfer(proposal.getString("rawTx").hexBytes(),signatures.values.toList())
        keep(id,JSONObject().put("transaction",signed).put("config",PotJson.config(state.config)))
        nile.broadcast(signed);return JSONObject().put("txID",id).put("status","pending")
    }
    @JvmStatic fun snapshot(payloads:JSONArray):JSONObject {
        val state=PotState((0 until payloads.length()).map{payloads.getString(it)});return state.json()
    }
}
