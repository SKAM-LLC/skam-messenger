package com.skammessenger.wallet

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal interface WalletRpc {
    fun call(method: String, params: JSONArray): Any
}
/** Bounded native networking. No key/phrase/account ID is ever passed here. */
internal class WalletEvmRpc(private val network:WalletEvmNetwork) : WalletRpc {
    companion object { private val client = OkHttpClient.Builder().callTimeout(20,TimeUnit.SECONDS)
        .connectTimeout(10,TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build() }
    private val ids = AtomicLong()
    override fun call(method: String, params: JSONArray): Any {
        check(!com.skammessenger.BuildConfig.QA_NO_AUTH||method!="eth_sendRawTransaction"||network==WalletEvmNetwork.SEPOLIA){"Открытая тестовая сборка не отправляет средства в Ethereum mainnet"}
        require(method in setOf("eth_chainId","eth_getBalance","eth_getTransactionCount","eth_estimateGas","eth_getBlockByNumber","eth_maxPriorityFeePerGas","eth_sendRawTransaction","eth_getTransactionReceipt","eth_getTransactionByHash","eth_call"))
        val id = ids.incrementAndGet()
        val body = JSONObject().put("jsonrpc","2.0").put("id",id).put("method",method).put("params",params).toString()
        val request = Request.Builder().url(network.rpc).post(body.toRequestBody("application/json".toMediaType())).build()
        return WalletReadBudget.limit(client.newCall(request)).execute().use { response ->
            check(response.isSuccessful) { "Узел сети недоступен (${response.code})" }
            val source = response.body ?: error("Пустой ответ узла")
            require(source.contentLength() <= 1_048_576) { "Ответ узла слишком большой" }
            val bytes = source.byteStream().use { stream ->
                val output = ByteArrayOutputStream(); val block = ByteArray(8192)
                while (true) { val n=stream.read(block);if(n<0)break;check(output.size()+n<=1_048_576){"Ответ узла слишком большой"};output.write(block,0,n) }
                output.toByteArray()
            }
            val json = JSONObject(String(bytes,Charsets.UTF_8))
            check(json.optString("jsonrpc")=="2.0" && json.opt("id")?.toString()==id.toString()) { "Некорректный ответ узла" }
            check(!json.has("error")) { "Узел отклонил запрос. Проверьте сеть и доступную сумму" }
            check(json.has("result")) { "Нет результата от узла" }
            json.get("result")
        }
    }
}
internal class WalletEvmClient(private val rpc: WalletRpc,private val network:WalletEvmNetwork) {
    private fun number(method: String, vararg args: Any): BigInteger = WalletEthereum.parseQuantity(rpc.call(method,JSONArray(args.toList())) as? String ?: error("Неверный ответ узла"))
    fun checkNetwork() { check(number("eth_chainId") == network.chainId) { "Узел подключён к другой сети" } }
    fun balance(address: String): BigInteger { checkNetwork();return number("eth_getBalance",WalletEthereum.address(address),"pending") }
    fun tokenBalance(asset:WalletEvmAsset,address:String):BigInteger {
        require(asset.network==network && asset.isToken);checkNetwork()
        val contract=WalletEthereum.address(asset.contract!!)
        fun call(data:String)=WalletEvmAsset.abiNumber(rpc.call("eth_call",JSONArray().put(JSONObject().put("to",contract).put("data",data)).put("pending")) as? String ?: error("Некорректный ответ контракта"))
        check(call("0x313ce567")==BigInteger.valueOf(asset.decimals.toLong())){"Точность токена изменилась. Перевод остановлен"}
        return call("0x70a08231"+WalletEthereum.address(address).drop(2).lowercase().padStart(64,'0'))
    }
    fun assetBalance(asset:WalletEvmAsset,address:String):BigInteger {
        require(asset.network==network)
        return if(asset.isToken)tokenBalance(asset,address) else balance(address)
    }
    fun prepare(from: String, to: String, amount: BigInteger, nowElapsed: Long,asset:WalletEvmAsset=WalletEvmAsset.native(network),requireFunds:Boolean=true): WalletEvmDraft {
        require(asset.network==network)

        val sender=WalletEthereum.address(from);val recipient=WalletEthereum.address(to)
        require(amount.signum()>0 && amount<=WalletAmount.UINT256_MAX)
        checkNetwork()
        val nonce=number("eth_getTransactionCount",sender,"pending")
        val tx=JSONObject().put("from",sender).put("to",asset.contract?:recipient).put("value",WalletEthereum.quantity(if(asset.isToken)BigInteger.ZERO else amount))
        if(asset.isToken){
            check(tokenBalance(asset,sender)>=amount){"Не хватает "+asset.symbol}
            tx.put("data",asset.transferData(recipient,amount))
        }
        val estimated=number("eth_estimateGas",tx)
        val gas=estimated.multiply(BigInteger.valueOf(120)).add(BigInteger.valueOf(99)).divide(BigInteger.valueOf(100))
        val block=rpc.call("eth_getBlockByNumber",JSONArray().put("pending").put(false)) as? JSONObject ?: error("Нет данных о комиссии")
        val base=WalletEthereum.parseQuantity(block.getString("baseFeePerGas"))
        val tip=number("eth_maxPriorityFeePerGas")
        val maxFee=base.multiply(BigInteger.valueOf(2)).add(tip)
        val available=number("eth_getBalance",sender,"pending")
        val draft=WalletEvmDraft(sender,recipient,amount,nonce,gas,maxFee,tip,nowElapsed,asset,available)
        check(!requireFunds || available>=draft.requiredNative) { "Не хватает ETH на сумму и максимальную комиссию" }
        return draft
    }
    fun recheck(draft: WalletEvmDraft, nowElapsed: Long) {
        require(draft.asset.network==network);draft.requireCurrent(nowElapsed);checkNetwork()
        if(draft.asset.isToken)check(tokenBalance(draft.asset,draft.from)>=draft.amount){"Баланс токена изменился"}
        check(number("eth_getTransactionCount",draft.from,"pending")==draft.nonce) { "Есть новая операция. Проверьте перевод ещё раз" }
        val block=rpc.call("eth_getBlockByNumber",JSONArray().put("pending").put(false)) as? JSONObject ?: error("Нет данных о комиссии")
        val base=WalletEthereum.parseQuantity(block.getString("baseFeePerGas"))
        check(base.add(draft.priorityFeePerGas)<=draft.maxFeePerGas){"Комиссия сети выросла. Рассчитайте перевод заново"}
        check(number("eth_getBalance",draft.from,"pending")>=draft.requiredNative) { "Баланс изменился. Проверьте перевод ещё раз" }
    }
    fun status(hash: String): String {
        require(hash.matches(Regex("0x[0-9a-f]{64}")))
        checkNetwork()
        val receipt=rpc.call("eth_getTransactionReceipt",JSONArray().put(hash))
        if(receipt==JSONObject.NULL)return "unknown"
        require(receipt is JSONObject && receipt.getString("transactionHash").equals(hash,true)) { "Некорректный ответ о переводе" }
        val status=WalletEthereum.parseQuantity(receipt.getString("status"))
        require(status==BigInteger.ZERO || status==BigInteger.ONE)
        require(WalletEthereum.parseQuantity(receipt.getString("blockNumber")).signum()>0)
        return if(status==BigInteger.ONE)"confirmed" else "reverted"
    }
    /** Point 57: [status], plus "dropped" when there is no receipt and the sender's CONFIRMED nonce
     * ("latest") is already past [nonce]: that nonce was used by another transaction, so this one can never be mined. The
     * receipt is read again after the nonce, so a transaction mined in between is never called dropped. */
    fun statusOf(hash: String, from: String, nonce: BigInteger): String {
        val first = status(hash)
        if (first != "unknown") return first
        if (number("eth_getTransactionCount", from, "latest") <= nonce) return "unknown"
        val again = status(hash)
        return if (again != "unknown") again else "dropped"
    }
    companion object { fun forNetwork(network:WalletEvmNetwork)=WalletEvmClient(WalletEvmRpc(network),network) }
    /** The caller must persist the signed hash BEFORE making this request. */
    fun broadcast(signed: WalletSignedEvm): String {
        signed.requireValid()
        checkNetwork()
        val result=rpc.call("eth_sendRawTransaction",JSONArray().put(signed.raw)) as? String ?: error("Узел не вернул хэш операции")
        check(result.equals(signed.hash,ignoreCase=true)) { "Узел вернул другой хэш. Проверьте статус сохранённой операции" }
        return signed.hash
    }
}
