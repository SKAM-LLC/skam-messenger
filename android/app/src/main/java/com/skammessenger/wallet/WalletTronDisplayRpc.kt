package com.skammessenger.wallet

import org.json.JSONObject
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap

/** Short-lived, validated metadata only. Balance calls always reach the node.
 * This wrapper is used ONLY by the portfolio; signing uses a fresh WalletTronNode. */
internal class WalletTronDisplayRpc(private val node:WalletTronRpc=WalletTronNode(),
    private val now:()->Long={android.os.SystemClock.elapsedRealtime()}):WalletTronRpc {
    private val cache=ConcurrentHashMap<String,Pair<Long,String>>()
    private val locks=ConcurrentHashMap<String,Any>()
    override fun call(method:String,body:JSONObject):JSONObject {
        val key=when {
            method=="getblockbynum"&&body.optInt("num",-1)==0->"genesis"
            method=="triggerconstantcontract"&&body.optString("contract_address")==WalletPortfolio.TRON_USDT&&
                body.optString("function_selector")=="decimals()"&&body.optString("parameter")==""&&body.optBoolean("visible")->"decimals"
            else->return node.call(method,body)
        }
        return synchronized(locks.getOrPut(key){Any()}){
            WalletReadBudget.check()
            val old=cache[key]
            // The chain's first block and USDT's decimals never change - kept 10 min.
            if(old!=null&&now()-old.first in 0..600_000)JSONObject(old.second)
            else node.call(method,body).also{result->
                if(key=="genesis")check(result.getString("blockID")==WalletTronClient.GENESIS){"Узел подключён к другой сети Tron"}
                else {
                    check(result.getJSONObject("result").optBoolean("result",false))
                    check(WalletEvmAsset.abiNumber("0x"+result.getJSONArray("constant_result").getString(0))==BigInteger.valueOf(6)){"Точность USDT не совпала"}
                }
                cache[key]=now() to result.toString()
            }
        }
    }
}
