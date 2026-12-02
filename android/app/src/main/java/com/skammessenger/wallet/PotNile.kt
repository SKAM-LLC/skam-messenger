package com.skammessenger.wallet
import org.json.JSONObject
import org.json.JSONArray
import java.math.BigInteger

internal data class PotHead(val height:Long,val id:String,val time:Long)
internal data class PotDraft(val raw:ByteArray,val reference:Long,val reserve:Long,val recipient:String,val amount:BigInteger)
internal interface PotChainReader {
    fun network()
    fun status(hash:String):String
    fun permissions(address:String,signers:Set<String>,threshold:Int,solid:Boolean=false)
    fun balance(address:String):BigInteger
    fun trx(address:String):BigInteger
    fun depositStatus(e:JSONObject):String
}
internal class PotNile:PotChainReader {
    private var networkChecked=0L
    private var tokenChecked=0L
    private var parameterCache:Pair<Long,Map<String,Long>>?=null
    private fun call(method:String,body:JSONObject=JSONObject(),solid:Boolean=false):JSONObject {
        require(method in setOf("getblockbynum","getnowblock","getaccount","getcontract","getchainparameters","triggerconstantcontract","broadcasttransaction","gettransactioninfobyid","gettransactionbyid"))
        return JSONObject(WalletHttp.read(PotPolicy.RPC+if(solid)"/walletsolidity/"+method else "/wallet/"+method,body)).also{check(!it.has("Error")&&!it.has("error")){"Nile RPC rejected the request"}}
    }
    override fun network(){if(System.currentTimeMillis()-networkChecked in 0..30_000)return;check(call("getblockbynum",JSONObject().put("num",0)).getString("blockID")==PotPolicy.GENESIS){"Wrong Tron network: Nile is required"};networkChecked=System.currentTimeMillis()}
    fun token(){if(System.currentTimeMillis()-tokenChecked in 0..30_000)return;val c=call("getcontract",JSONObject().put("value",PotPolicy.TOKEN).put("visible",true));check(c.getString("contract_address")==PotPolicy.TOKEN&&c.getString("code_hash")==PotPolicy.TOKEN_CODE){"Nile test-token code differs"};tokenChecked=System.currentTimeMillis()}
    fun head():PotHead {val b=call("getnowblock");val h=b.getJSONObject("block_header").getJSONObject("raw_data");return PotHead(h.getLong("number"),b.getString("blockID"),h.getLong("timestamp")).also{check(kotlin.math.abs(System.currentTimeMillis()-it.time)<120_000){"Nile node is stale or device time is incorrect"}}}
    private fun params():Map<String,Long>{parameterCache?.let{if(System.currentTimeMillis()-it.first in 0..30_000)return it.second};val a=call("getchainparameters").getJSONArray("chainParameter");require(a.length()<=500);return (0 until a.length()).associate{val p=a.getJSONObject(it);p.getString("key") to p.optLong("value",0)}.also{parameterCache=System.currentTimeMillis() to it}}
    fun account(address:String,solid:Boolean=false):JSONObject {WalletTronAddress.canonical(address);return call("getaccount",JSONObject().put("address",WalletTronAddress.hex(address)),solid).also{if(it.length()>0)check(it.getString("address").equals(WalletTronAddress.hex(address),true)){"Wrong account returned"}}}
    override fun permissions(address:String,signers:Set<String>,threshold:Int,solid:Boolean){
        val a=account(address,solid);val acts=a.getJSONArray("active_permission");require(acts.length()==1)
        PotPermissions.validate(signers.map(WalletTronAddress::hex).toSet(),threshold,PotJson.permission(a.getJSONObject("owner_permission")),listOf(PotJson.permission(acts.getJSONObject(0))),a.has("witness_permission"))
    }
    override fun trx(address:String)=account(address).optString("balance","0").let{BigInteger(it)}
    private fun constant(from:String,selector:String,parameter:String):JSONObject {
        val x=call("triggerconstantcontract",JSONObject().put("owner_address",WalletTronAddress.hex(from)).put("contract_address",WalletTronAddress.hex(PotPolicy.TOKEN)).put("function_selector",selector).put("parameter",parameter).put("visible",false))
        check(x.getJSONObject("result").optBoolean("result",false)){"Nile token call failed"};return x
    }
    override fun balance(address:String):BigInteger {token();check(BigInteger(constant(address,"decimals()","").getJSONArray("constant_result").getString(0),16)==BigInteger.valueOf(6));return BigInteger(constant(address,"balanceOf(address)",WalletTronAddress.word(address)).getJSONArray("constant_result").getString(0),16)}
    /** The launch's network cost (the permission update and its bytes) whether or not [address] exists yet. */
    fun launchReserve(c:PotConfig,address:String,signers:List<String>):Long{
        network();val keys=signers.map(WalletTronAddress::hex).sorted();val from=WalletTronAddress.hex(address)
        val h=head();val raw=PotTransaction.raw(PotTransaction.contract(46,"AccountPermissionUpdateContract",PotTransaction.permissionUpdate(from,keys,c.threshold),0),h.height,h.id,h.time,0,300_000)
        val p=params();val networkFee=p["getUpdateAccountPermissionFee"]?:error("Missing permission-update fee")
        return Math.addExact(networkFee,Math.multiplyExact((raw.size+256).toLong(),p["getTransactionFee"]?:error("Missing bandwidth price"))).also{require(it in 1..1_000_000_000L)}
    }
    fun activation(c:PotConfig,address:String,signers:List<String>):Triple<ByteArray,JSONObject,Long>{
        network();val existing=account(address);check(existing.length()>0){"First fund the launch address with test TRX from the Nile faucet"}
        existing.optJSONObject("owner_permission")?.let{val owner=PotJson.permission(it);check(owner.type==0&&owner.id==0&&owner.parent==0&&owner.threshold==1&&owner.keys==listOf(WalletTronAddress.hex(address) to 1L)){"Permissions are already changed. Verify the pot instead of activating again"}}
        val keys=signers.map(WalletTronAddress::hex).sorted();val from=WalletTronAddress.hex(address)
        val body=PotTransaction.permissionUpdate(from,keys,c.threshold);val h=head()
        val raw=PotTransaction.raw(PotTransaction.contract(46,"AccountPermissionUpdateContract",body,0),h.height,h.id,h.time,0,300_000)
        val p=params();val networkFee=p["getUpdateAccountPermissionFee"]?:error("Missing permission-update fee")
        val reserve=Math.addExact(networkFee,Math.multiplyExact((raw.size+256).toLong(),p["getTransactionFee"]?:error("Missing bandwidth price")))
        require(reserve in 1..1_000_000_000L)
        check(trx(address)>=BigInteger.valueOf(reserve)){"Fund the launch address: up to "+WalletAmount.format(BigInteger.valueOf(reserve),6)+" test TRX is required"}
        val owner=PotPermission(0,0,c.threshold,keys.map{it to 1L});val active=owner.copy(type=2,id=2,operations=PotPolicy.OPERATIONS)
        val value=JSONObject().put("owner_address",from).put("owner",PotJson.permission(owner)).put("actives",JSONArray().put(PotJson.permission(active)))
        return Triple(raw,PotJson.rawJson(raw,46,value,0),reserve)
    }
    fun prepare(c:PotConfig,address:String,signers:Set<String>,to:String,amount:BigInteger):PotDraft {
        network();permissions(address,signers,c.threshold);check(balance(address)>=amount){"Not enough Nile test USDT"}
        val result=constant(address,"transfer(address,uint256)",WalletTronAddress.word(to)+amount.toString(16).padStart(64,'0'))
        check(BigInteger(result.getJSONArray("constant_result").getString(0),16)==BigInteger.ONE){"Test-token transfer simulation failed"}
        val units=result.getLong("energy_used");require(units in 1..5_000_000);val p=params()
        val energyPrice=p["getEnergyFee"]?:error("Missing energy fee");require(energyPrice in 1..10000)
        val fee=Math.multiplyExact(units+units/5+1,energyPrice);require(fee in 1..PotPolicy.MAX_FEE)
        val h=head();val raw=PotTransaction.raw(PotTransaction.contract(31,"TriggerSmartContract",PotTransaction.transferBody(WalletTronAddress.hex(address),WalletTronAddress.hex(to),WalletTronAddress.hex(PotPolicy.TOKEN),amount),2),h.height,h.id,h.time,fee)
        val bytePrice=p["getTransactionFee"]?:error("Missing bandwidth price");require(bytePrice in 1..100000)
        val multisig=p["getMultiSignFee"]?:error("Missing multisignature fee");require(multisig in 0..100_000_000)
        val reserve=Math.addExact(Math.addExact(fee,Math.multiplyExact((raw.size+c.members.size*67+128).toLong(),bytePrice)),multisig)
        check(trx(address)>=BigInteger.valueOf(reserve)){"Fund the pot with test TRX for network fees"}
        return PotDraft(raw,h.height,reserve,to,amount)
    }
    fun validateProposal(c:PotConfig,address:String,signers:Set<String>,proposal:JSONObject):PotTransfer {
        network();permissions(address,signers,c.threshold);token()
        val raw=proposal.getString("rawTx").hexBytes();val h=head()
        val tx=PotTransaction.validate(raw,proposal.getString("txID"),WalletTronAddress.hex(address),WalletTronAddress.hex(proposal.getString("to")),BigInteger(proposal.getString("amount")),WalletTronAddress.hex(PotPolicy.TOKEN),h.time)
        val reference=PotJson.number(proposal,"reference");require(reference<=h.height&&h.height-reference<65536)
        val block=call("getblockbynum",JSONObject().put("num",reference));val id=block.getString("blockID")
        require(tx.referenceBytes==reference.toString(16).padStart(16,'0').takeLast(4)&&tx.referenceHash==id.substring(16,32)) {"Transaction references a different chain"}
        check(balance(address)>=tx.amount){"The pot balance changed"}
        val reserve=feeReserve(raw,c.members.size,tx.feeLimit)
        require(reserve<=PotJson.number(proposal,"reserve")){"Fee increased; prepare a new proposal"}
        check(trx(address)>=BigInteger.valueOf(reserve)){"Not enough test TRX for network fees"}
        val simulated=constant(address,"transfer(address,uint256)",WalletTronAddress.word(proposal.getString("to"))+tx.amount.toString(16).padStart(64,'0'))
        check(BigInteger(simulated.getJSONArray("constant_result").getString(0),16)==BigInteger.ONE){"Transfer simulation failed"}
        val price=params()["getEnergyFee"]?:error("Missing energy fee")
        val units=PotJson.number(simulated,"energy_used");require(units in 1..5_000_000&&price in 1..10_000)
        check(Math.multiplyExact(units,price)<=tx.feeLimit){"Energy requirement increased; prepare a new proposal"}
        return tx
    }
    fun feeReserve(raw:ByteArray,count:Int,fee:Long):Long {
        val p=params();val price=p["getTransactionFee"]?:error("Missing bandwidth price");require(price in 1..100000)
        val multi=p["getMultiSignFee"]?:error("Missing multisignature fee");require(multi in 0..100_000_000)
        return Math.addExact(Math.addExact(fee,Math.multiplyExact((raw.size+count*67+128).toLong(),price)),multi)
    }
    private fun personalOwner(address:String){
        val a=account(address);require(a.length()>0){"Fund your personal address with Nile test TRX first"}
        val owner=a.optJSONObject("owner_permission")?:return
        val p=PotJson.permission(owner)
        require(p.type==0&&p.id==0&&p.threshold==1&&p.parent==0&&p.keys==listOf(WalletTronAddress.hex(address) to 1L)){"Personal account has non-standard ownership"}
    }
    fun prepareDeposit(c:PotConfig,pot:String,signers:Set<String>,from:String,amount:BigInteger):PotDraft {
        network();permissions(pot,signers,c.threshold,true);personalOwner(from);check(balance(from)>=amount){"Not enough personal Nile test USDT"}
        val simulated=constant(from,"transfer(address,uint256)",WalletTronAddress.word(pot)+amount.toString(16).padStart(64,'0'))
        check(BigInteger(simulated.getJSONArray("constant_result").getString(0),16)==BigInteger.ONE)
        val units=PotJson.number(simulated,"energy_used");val price=params()["getEnergyFee"]?:error("Missing energy fee");require(units in 1..5_000_000&&price in 1..10_000)
        val fee=Math.multiplyExact(units+units/5+1,price);require(fee in 1..PotPolicy.MAX_FEE)
        val h=head();val raw=PotTransaction.raw(PotTransaction.contract(31,"TriggerSmartContract",PotTransaction.transferBody(WalletTronAddress.hex(from),WalletTronAddress.hex(pot),WalletTronAddress.hex(PotPolicy.TOKEN),amount),0),h.height,h.id,h.time,fee)
        val reserve=feeReserve(raw,1,fee) // Conservative reserve; no fictitious fee waiver.
        check(trx(from)>=BigInteger.valueOf(reserve)){"Not enough personal Nile test TRX for fees"}
        return PotDraft(raw,h.height,reserve,pot,amount)
    }
    fun validateDeposit(c:PotConfig,pot:String,signers:Set<String>,from:String,draft:PotDraft){
        network();permissions(pot,signers,c.threshold,true);personalOwner(from)
        PotTransaction.validate(draft.raw,PotPolicy.hex(PotPolicy.hash(draft.raw)),WalletTronAddress.hex(from),WalletTronAddress.hex(pot),draft.amount,WalletTronAddress.hex(PotPolicy.TOKEN),head().time,0)
        require(balance(from)>=draft.amount&&trx(from)>=BigInteger.valueOf(draft.reserve)){"Personal Nile balances changed"}
        require(feeReserve(draft.raw,1,PotTransaction.parse(draft.raw,0).feeLimit)<=draft.reserve){"Fee increased; review again"}
    }
    fun broadcast(signed:JSONObject):String {
        network();val id=signed.getString("txID");val raw=signed.getString("raw_data_hex").hexBytes();require(PotPolicy.hex(PotPolicy.hash(raw))==id)
        val r=call("broadcasttransaction",signed)
        if(r.optString("code")=="DUP_TRANSACTION_ERROR")return id
        check(r.optBoolean("result",false)&&r.optString("txid")==id){"Broadcast not confirmed. Check the saved transaction; do not repeat as a new payment"};return id
    }
    override fun depositStatus(e:JSONObject):String {
        val id=e.getString("txID");val status=status(id);if(status!="confirmed")return status
        val transaction=call("gettransactionbyid",JSONObject().put("value",id),true)
        val raw=transaction.getString("raw_data_hex").hexBytes();require(PotPolicy.hex(PotPolicy.hash(raw))==id)
        val tx=PotTransaction.parse(raw,0)
        require(tx.from==WalletTronAddress.hex(e.getString("from"))&&tx.to==WalletTronAddress.hex(e.getString("address"))&&tx.amount.toString()==e.getString("amount")&&tx.token==WalletTronAddress.hex(PotPolicy.TOKEN)){"Deposit differs from the group announcement"}
        return status
    }
    override fun status(hash:String):String {
        require(hash.matches(Regex("[0-9a-f]{64}")));network()
        val tx=call("gettransactioninfobyid",JSONObject().put("value",hash),true)
        if(tx.length()==0)return "pending"
        check(tx.getString("id")==hash&&tx.getLong("blockNumber")>0)
        val result=tx.optJSONObject("receipt")?.optString("result","")?:""
        return if(tx.optString("result")=="FAILED"||result.isNotEmpty()&&result!="SUCCESS")"failed" else "confirmed"
    }
}
