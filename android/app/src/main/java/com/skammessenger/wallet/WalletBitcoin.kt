package com.skammessenger.wallet

import com.google.protobuf.ByteString
import java.math.BigInteger
import org.json.JSONObject
import org.json.JSONArray
import wallet.core.jni.*
import wallet.core.jni.proto.Bitcoin
import wallet.core.java.AnySigner
import java.security.MessageDigest

internal interface WalletBitcoinRpc {fun get(path:String):String;fun broadcast(raw:String):String}
internal class WalletBitcoinNode:WalletBitcoinRpc {
    private val providers=listOf("https://blockstream.info/api/","https://mempool.space/api/")
    private val base:String by lazy {
        providers.firstOrNull{url->
            try{WalletHttp.read(url+"block-height/0").trim()==WalletBitcoinClient.GENESIS}catch(_:Exception){false}
        }?:error("Узлы Bitcoin недоступны. Повторите позже")
    }
    override fun get(path:String):String {
        require(path.matches(Regex("(?:block-height/0|v1/fees/recommended|address/[a-zA-Z0-9]{20,90}(?:/utxo)?|tx/[0-9a-f]{64}(?:/outspend/[0-9]{1,5}|/status)?)")))
        // The chosen provider's rate limit (429), its failure (5xx) or a dropped connection (emulators 2026-11-19: the wallet's
        // address scan, opened again within a minute, showed «Нет связи»): this read from the other fixed provider.
        // Three tries at most, the providers in turn, a short pause between (both may stumble at once: one 429, the other a
        // dropped connection).
        val other=providers.first{it!=base}
        // The reads take turns between the two fixed
        // providers (a scan's dozens of address reads put half the load on each - one took them all and met its rate limit);
        // one that just failed rests a minute while the other carries on.
        val now=android.os.SystemClock.elapsedRealtime()
        val baseRests=(resting[base]?:0L)>now;val otherRests=(resting[other]?:0L)>now
        val first=when{baseRests&&!otherRests->other;otherRests&&!baseRests->base;(turn.getAndIncrement() and 1)==0->base;else->other}
        val second=if(first==base)other else base
        var last:Exception?=null
        for((i,at) in listOf(first,second,first).withIndex()){
            if(i>0)WalletReadBudget.pause(300L*i)
            try{return read(at,path)}catch(e:Exception){
                if(e is WalletHttpStatus||e is java.io.IOException)resting[at]=android.os.SystemClock.elapsedRealtime()+60_000
                // A single read's own timeout passes too while the display's deadline still leaves time (never a cancel).
                val timeLeft=e is java.io.InterruptedIOException && !Thread.currentThread().isInterrupted &&
                    runCatching{WalletReadBudget.remaining()>1_500}.getOrDefault(false)
                val passing=(e is WalletHttpStatus && (e.code==429 || e.code>=500)) ||
                    (e is java.io.IOException && (e !is java.io.InterruptedIOException || timeLeft))
                if(!passing)throw e
                last=e
            }
        }
        throw last!!
    }
    private fun read(at:String,path:String):String {
        if(path=="v1/fees/recommended"&&at.contains("blockstream.info")){
            val fees=JSONObject(WalletHttp.read(at+"fee-estimates"))
            val rate=java.math.BigDecimal(fees.get("3").toString()).setScale(0,java.math.RoundingMode.CEILING).longValueExact()
            require(rate in 1..10_000)
            return JSONObject().put("halfHourFee",rate).toString()
        }
        return WalletHttp.read(at+path)
    }
    override fun broadcast(raw:String)=WalletHttp.postBitcoin(raw,base)
    private val turn=java.util.concurrent.atomic.AtomicInteger()
    companion object {
        /** Until when a provider rests after a failed read (both nodes share it: the limit is the phone's, not the node's). */
        private val resting=java.util.concurrent.ConcurrentHashMap<String,Long>()
        /** The display's node, kept between scans. */
        val display:WalletBitcoinNode by lazy{WalletBitcoinNode()}
    }
}
internal object WalletBitcoinKeys {
    /** [account]: the phrase's SKAM wallet (WalletRecovery.account); only signing names it - an address from the account's
     * own zpub takes the path's last two parts. */
    fun path(branch:Int,index:Int,account:Int=0):String{require(branch in 0..1&&index in 0..199&&account in 0..WalletRecovery.MAX_ACCOUNT);return "m/84'/0'/$account'/$branch/$index"}
    fun address(publicAccount:String,branch:Int,index:Int):String {
        System.loadLibrary("TrustWalletCore")
        val key=HDWallet.getPublicKeyFromExtended(publicAccount,CoinType.BITCOIN,path(branch,index))?:error("Не удалось получить адрес Bitcoin")
        return AnyAddress(key,CoinType.BITCOIN,"bc").description()
    }
    fun recipient(value:String):String {
        System.loadLibrary("TrustWalletCore");val address=value.trim()
        require(address.length in 26..90&&CoinType.BITCOIN.validate(address)){"Неверный адрес основной сети Bitcoin"}
        require(address.startsWith("1")||address.startsWith("3")||address.startsWith("bc1")){"Нужен адрес основной сети Bitcoin"}
        return address
    }
    fun script(address:String)=BitcoinScript.lockScriptForAddress(recipient(address),CoinType.BITCOIN).data()
}
internal data class WalletBitcoinCoin(val txid:String,val index:Int,val value:Long,val branch:Int,val addressIndex:Int,val address:String) {
    init{require(txid.matches(Regex("[0-9a-f]{64}"))&&index in 0..99999&&value in 1..2_100_000_000_000_000L);WalletBitcoinKeys.path(branch,addressIndex)}
    fun proto()=Bitcoin.UnspentTransaction.newBuilder().setOutPoint(Bitcoin.OutPoint.newBuilder().setHash(ByteString.copyFrom(txid.hexBytes().reversedArray())).setIndex(index).setSequence(-3))
        .setAmount(value).setScript(ByteString.copyFrom(WalletBitcoinKeys.script(address))).setVariant(Bitcoin.TransactionVariant.P2WPKH).build()
}
internal data class WalletBitcoinDiscovery(val balance:BigInteger,val coins:List<WalletBitcoinCoin>,val receive:String,val change:String,val changeIndex:Int)
internal data class WalletBitcoinDraft(val publicAccount:String,val to:String,val amount:Long,val change:String,val changeIndex:Int,val coins:List<WalletBitcoinCoin>,val rate:Long,val plan:Bitcoin.TransactionPlan,val at:Long) {
    val fee:Long get()=plan.fee
    fun current(now:Long){WalletFeePolicy.bitcoin(amount,fee);check(now>=at&&now-at<=120_000){"Расчёт Bitcoin устарел. Проверьте перевод ещё раз"}}
    fun input()=Bitcoin.SigningInput.newBuilder().setCoinType(CoinType.BITCOIN.value()).setHashType(BitcoinScript.hashTypeForCoin(CoinType.BITCOIN))
        .setAmount(amount).setByteFee(rate).setToAddress(to).setChangeAddress(change).setFixedDustThreshold(546).addAllUtxo(coins.map{it.proto()})
}
internal class WalletBitcoinClient(private val rpc:WalletBitcoinRpc=WalletBitcoinNode(),private val readParallelism:Int=1) {
    init{require(readParallelism in 1..4)}
    companion object {const val GENESIS="000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f"}
    fun checkNetwork(){check(rpc.get("block-height/0").trim()==GENESIS){"Узел подключён к другой сети Bitcoin"}}
    private fun integer(value:Any):Long=WalletAmount.toLongExact(WalletAmount.parse(value.toString(),0)).also{require(it in 0..2_100_000_000_000_000L)}
    /** Account 0, BIP84, both external/change branches, standard gap of 20.
     * Fail explicitly at scan cap rather than report a partial zero balance. */
    fun discover(publicAccount:String):WalletBitcoinDiscovery {
        val deadline=minOf(android.os.SystemClock.elapsedRealtime()+45_000,WalletReadBudget.deadline()?:Long.MAX_VALUE)
        checkNetwork();var total=BigInteger.ZERO;val coins=mutableListOf<WalletBitcoinCoin>();val next=IntArray(2)
        val pool=java.util.concurrent.Executors.newFixedThreadPool(readParallelism)
        val budget=WalletReadBudget.deadline()
        try{for(branch in 0..1){
            var gap=0;var index=0;var scheduled=0;var lastUsed=-1
            val pending=java.util.ArrayDeque<Pair<String,java.util.concurrent.Future<String>>>()
            try{while(gap<20&&index<200){
                check(android.os.SystemClock.elapsedRealtime()<deadline){"Поиск адресов Bitcoin занял слишком долго. Повторите позже"}
                // Maintain a bounded sliding window, but never request past the possible gap.
                // Consume strictly in derivation order even if network replies are reordered.
                repeat(minOf(readParallelism-pending.size,20-gap-pending.size,200-scheduled)){
                    val address=WalletBitcoinKeys.address(publicAccount,branch,scheduled++)
                    pending.addLast(address to pool.submit<String>{WalletReadBudget.withDeadline(budget){rpc.get("address/"+address)}})
                }
                val (address,future)=pending.removeFirst()
                val remaining=deadline-android.os.SystemClock.elapsedRealtime()
                check(remaining>0){"Поиск адресов Bitcoin занял слишком долго. Повторите позже"}
                val data=JSONObject(future.get(remaining,java.util.concurrent.TimeUnit.MILLISECONDS));check(data.getString("address")==address)
                val chain=data.getJSONObject("chain_stats");val mempool=data.getJSONObject("mempool_stats")
                val used=integer(chain.get("tx_count"))+integer(mempool.get("tx_count"))>0
                if(used){gap=0;lastUsed=index}else gap++
                val net=integer(chain.get("funded_txo_sum"))-integer(chain.get("spent_txo_sum"))+integer(mempool.get("funded_txo_sum"))-integer(mempool.get("spent_txo_sum"))
                require(net>=0);total+=BigInteger.valueOf(net)
                if(net>0){
                    val list=JSONArray(rpc.get("address/$address/utxo"));require(list.length()<=100)
                    for(i in 0 until list.length()){
                        val u=list.getJSONObject(i)
                        // Pending incoming funds are displayed, but spending waits for confirmation.
                        if(u.getJSONObject("status").getBoolean("confirmed"))coins.add(WalletBitcoinCoin(u.getString("txid"),u.getInt("vout"),integer(u.get("value")),branch,index,address))
                    }
                }
                index++
            }}finally{pending.forEach{it.second.cancel(true)}}
            check(gap>=20){"У Bitcoin больше адресов, чем текущий предел поиска. Баланс не показан частично"}
            next[branch]=lastUsed+1
        }}finally{pool.shutdownNow()}
        require(coins.size<=100&&coins.map{it.txid+":"+it.index}.distinct().size==coins.size)
        return WalletBitcoinDiscovery(total,coins,WalletBitcoinKeys.address(publicAccount,0,next[0]),WalletBitcoinKeys.address(publicAccount,1,next[1]),next[1])
    }
    fun prepare(publicAccount:String,to:String,amount:BigInteger,now:Long):WalletBitcoinDraft {
        WalletBitcoinKeys.recipient(to);require(amount in BigInteger.valueOf(546)..BigInteger.valueOf(2_100_000_000_000_000L)){"Минимум 0.00000546 BTC"}
        val discovery=discover(publicAccount)
        check(discovery.coins.isNotEmpty()){"Нет подтверждённых BTC для отправки"}
        val fees=JSONObject(rpc.get("v1/fees/recommended"));val rate=integer(fees.get("halfHourFee"));require(rate in 1..10_000){"Тариф Bitcoin вне допустимого диапазона"}
        return plan(publicAccount,to,WalletAmount.toLongExact(amount),discovery,rate,now).also{verifyPreviousOutputs(it)}
    }
    fun plan(publicAccount:String,to:String,amount:Long,discovery:WalletBitcoinDiscovery,rate:Long,now:Long):WalletBitcoinDraft {
        require(amount>=546&&rate in 1..10_000&&discovery.coins.size in 1..100)
        check(WalletBitcoinKeys.address(publicAccount,1,discovery.changeIndex)==discovery.change)
        val draft=WalletBitcoinDraft(publicAccount,WalletBitcoinKeys.recipient(to),amount,discovery.change,discovery.changeIndex,discovery.coins,rate,Bitcoin.TransactionPlan.getDefaultInstance(),now)
        val plan=AnySigner.plan(draft.input().build(),CoinType.BITCOIN,Bitcoin.TransactionPlan.parser())
        check(plan.errorValue==0&&plan.amount==amount){"Не хватает подтверждённых BTC на сумму и комиссию"}
        WalletFeePolicy.bitcoin(amount,plan.fee)
        check(plan.change>=0){"Некорректная сдача Bitcoin"}
        val selected=plan.utxosList.map{u->discovery.coins.single{it.txid==u.outPoint.hash.toByteArray().reversedArray().hex()&&it.index==u.outPoint.index}}
        check(selected.sumOf{it.value}==Math.addExact(amount,Math.addExact(plan.fee,plan.change)))
        return draft.copy(coins=selected,plan=plan)
    }
    fun reprice(draft:WalletBitcoinDraft,rate:Long,now:Long):WalletBitcoinDraft {
        draft.current(now)
        // Reuse reviewed coins and change address. Never rescan or sign from the speed control.
        val discovery=WalletBitcoinDiscovery(BigInteger.valueOf(draft.coins.sumOf{it.value}),draft.coins,"",draft.change,draft.changeIndex)
        return plan(draft.publicAccount,draft.to,draft.amount,discovery,rate,draft.at)
    }
    private fun verifyPreviousOutputs(draft:WalletBitcoinDraft){
        for(coin in draft.coins){
            check(WalletBitcoinKeys.address(draft.publicAccount,coin.branch,coin.addressIndex)==coin.address)
            val tx=JSONObject(rpc.get("tx/"+coin.txid));check(tx.getString("txid")==coin.txid)
            val outputs=tx.getJSONArray("vout");require(coin.index<outputs.length())
            val output=outputs.getJSONObject(coin.index)
            check(integer(output.get("value"))==coin.value&&output.getString("scriptpubkey").equals(WalletBitcoinKeys.script(coin.address).hex(),true)){"Данные входа Bitcoin не совпали"}
            check(!JSONObject(rpc.get("tx/${coin.txid}/outspend/${coin.index}")).getBoolean("spent")){"Один из входов уже потрачен"}
        }
    }
    fun recheck(draft:WalletBitcoinDraft,now:Long){draft.current(now);checkNetwork();verifyPreviousOutputs(draft)}
    fun broadcast(signed:WalletSignedBitcoin){signed.validate();checkNetwork();check(rpc.broadcast(signed.raw).trim()==signed.hash){"Узел вернул другой хэш Bitcoin. Проверьте сохранённую операцию"}}
    fun status(hash:String):String {require(hash.matches(Regex("[0-9a-f]{64}")));checkNetwork();return if(JSONObject(rpc.get("tx/$hash/status")).getBoolean("confirmed"))"confirmed" else "submitted"}
}
internal data class WalletSignedBitcoin(val raw:String,val hash:String) {
    fun validate(){require(raw.length in 20..200_000&&hash.matches(Regex("[0-9a-f]{64}")));check(WalletBitcoinWire.txid(raw.hexBytes())==hash){"Операция Bitcoin повреждена"}}
}
internal object WalletBitcoinSigner {
    fun sign(recovery:WalletRecovery,draft:WalletBitcoinDraft,now:Long):WalletSignedBitcoin {
        draft.current(now)
        return WalletNativeCore.withWallet(recovery){wallet->
            check(wallet.getExtendedPublicKey(Purpose.BIP84,CoinType.BITCOIN,HDVersion.ZPUB)==draft.publicAccount){"Кошелёк изменился"}
            check(WalletBitcoinKeys.address(draft.publicAccount,1,draft.changeIndex)==draft.change)
            // Every key derived so far is wiped even when a later one fails to derive; the
            // input's key fields wrap these arrays and the serialized input is wiped after signing (signWiped).
            val keys=mutableListOf<ByteArray>()
            try{
                for((branch,index) in draft.coins.map{it.branch to it.addressIndex}.distinct())keys+=wallet.getKey(CoinType.BITCOIN,WalletBitcoinKeys.path(branch,index,wallet.account)).data()
                val input=draft.input().setPlan(draft.plan).addAllPrivateKey(keys.map{WalletNativeCore.keyField(it)}).build()
                val signed=WalletNativeCore.signWiped(input,CoinType.BITCOIN,Bitcoin.SigningOutput.parser())
                check(signed.errorValue==0&&!signed.encoded.isEmpty){"Не удалось подписать Bitcoin"}
                val outputs=signed.transaction.outputsList
                val recipient=WalletBitcoinKeys.script(draft.to);val change=WalletBitcoinKeys.script(draft.change)
                check(outputs.size==if(draft.plan.change>0)2 else 1)
                check(outputs[0].value==draft.amount&&outputs[0].script.toByteArray().contentEquals(recipient)){"Сумма или получатель Bitcoin изменились"}
                if(outputs.size==2)check(outputs[1].value==draft.plan.change&&outputs[1].script.toByteArray().contentEquals(change)){"Адрес сдачи изменился"}
                check(draft.coins.sumOf{it.value}-outputs.sumOf{it.value}==draft.fee)
                WalletSignedBitcoin(signed.encoded.toByteArray().hex(),signed.transactionId).also{it.validate()}
            }finally{keys.forEach{it.fill(0)}}
        }
    }
}
/** Bounded wire parser solely for txid integrity (witness excluded, BIP141).
 * Signing/coin selection remain in Wallet Core. */
internal object WalletBitcoinWire {
    fun txid(bytes:ByteArray):String {
        require(bytes.size in 10..100_000);var p=0
        fun skip(n:Int){require(n>=0&&n<=bytes.size-p);p+=n}
        fun count():Int {
            require(p<bytes.size);val first=bytes[p++].toInt()and 255
            if(first<253)return first
            val size=when(first){253->2;254->4;else->8};require(size<=bytes.size-p)
            var value=0L;for(i in 0 until size){val b=bytes[p++].toLong()and 255;require(i<4||b==0L);if(i<4)value=value or (b shl (i*8))}
            require(value in (if(size==2)253L else if(size==4)65536L else 4294967296L)..100_000L);return value.toInt()
        }
        skip(4);val segwit=bytes[p]==0.toByte();if(segwit){skip(2);require(bytes[5]==1.toByte())}
        val start=p;val inputs=count();require(inputs in 1..100)
        repeat(inputs){skip(36);skip(count());skip(4)}
        val outputs=count();require(outputs in 1..100)
        repeat(outputs){skip(8);skip(count())}
        val end=p
        if(segwit)repeat(inputs){val stack=count();require(stack<=100);repeat(stack){skip(count())}}
        val lock=p;skip(4);require(p==bytes.size)
        val stripped=if(segwit)bytes.copyOfRange(0,4)+bytes.copyOfRange(start,end)+bytes.copyOfRange(lock,p)else bytes
        val sha=MessageDigest.getInstance("SHA-256");return sha.digest(sha.digest(stripped)).reversedArray().hex()
    }
}
