package com.skammessenger.wallet

import java.math.BigInteger
import org.json.JSONObject

/** Only the pinned mainnet USDT contract has the legacy false-on-success exception.
 * A matching Transfer event and successful VM execution are both required. */
internal object WalletTronSimulation {
    private const val USDT="a614f803b6fd780986a42c78ec9c7f77e6ded13c"
    private const val TRANSFER="ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"
    fun requireUsdtTransfer(response:JSONObject,senderHex:String,recipientHex:String,amount:BigInteger,token:String=USDT){
        require(senderHex.matches(Regex("41[0-9a-fA-F]{40}"))&&recipientHex.matches(Regex("41[0-9a-fA-F]{40}")))
        require(amount.signum()>0&&amount<=WalletAmount.UINT256_MAX)
        val failure="Не удалось подтвердить симуляцию USDT. Перевод не отправлен."
        val rejected="Контракт отклонил проверку USDT. Перевод не отправлен."
        val status=response.getJSONObject("result")
        check(status.opt("result")==true&&status.optString("message","").isEmpty()){rejected}
        check(!status.has("code")||status.optString("code")=="SUCCESS"){rejected}
        val ret=response.getJSONObject("transaction").getJSONArray("ret")
        check(ret.length()==1){failure}
        val execution=ret.getJSONObject(0)
        // Protobuf omits the default SUCESS enum in successful simulations ({}).
        check(execution.optString("ret","") in setOf("","SUCESS","SUCCESS")){rejected}
        check(!execution.has("contractRet")||execution.optString("contractRet")=="SUCCESS"){rejected}
        val values=response.getJSONArray("constant_result")
        check(values.length()==1){failure}
        val value=WalletEvmAsset.abiNumber("0x"+values.getString(0))
        check(value==BigInteger.ZERO||value==BigInteger.ONE){failure}
        val logs=response.getJSONArray("logs")
        check(logs.length() in 1..64){failure}
        var transfers=0
        for(i in 0 until logs.length()){
            val log=logs.getJSONObject(i)
            if(log.optString("address").lowercase()!=token.lowercase())continue
            val topics=log.getJSONArray("topics")
            if(topics.optString(0).lowercase()!=TRANSFER)continue
            check(topics.length()==3){failure}
            check(topics.getString(1).lowercase()==senderHex.drop(2).lowercase().padStart(64,'0')){failure}
            check(topics.getString(2).lowercase()==recipientHex.drop(2).lowercase().padStart(64,'0')){failure}
            check(WalletEvmAsset.abiNumber("0x"+log.getString("data"))==amount){failure}
            transfers++
        }
        check(transfers==1){failure}
    }
}
