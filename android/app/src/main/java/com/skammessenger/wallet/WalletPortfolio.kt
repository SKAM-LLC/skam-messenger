package com.skammessenger.wallet

import java.math.BigDecimal
import java.math.BigInteger
import java.text.NumberFormat
import java.util.Locale
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal enum class WalletAsset(val title:String,val symbol:String,val network:String,val decimals:Int,val logo:String,val priceId:String,val evm:WalletEvmAsset?=null) {
    BTC("Bitcoin","BTC","Bitcoin",8,"bitcoin","bitcoin"),
    ETH("Ethereum","ETH","Ethereum",18,"ethereum","ethereum",WalletEvmAsset.ETH),
    USDT_TRON("USDT TRC-20","USDT","Tron · TRC-20",6,"usdt","tether"),
    USDT_ETH("USDT ERC-20","USDT","Ethereum · ERC-20",6,"usdt","tether",WalletEvmAsset.USDT_ERC20),
    USDC_ETH("USDC ERC-20","USDC","Ethereum · ERC-20",6,"usdc","usd-coin",WalletEvmAsset.USDC_ERC20),
    TRX("Tron","TRX","Tron · для комиссии",6,"tron","tron"),
    TEST_ETH("Ethereum Sepolia · тест","tETH","Тестовая сеть Sepolia",18,"ethereum","",WalletEvmAsset.SEPOLIA_ETH),
    // Free coins of the Tron Nile testnet, to try transfers and shared pots in the Play
    // build; the same Tron address, their own node (WalletTronNet.NILE), never the real outbox.
    TEST_TRX("Tron Nile · тест","tTRX","Тестовая сеть Tron Nile",6,"tron",""),
    TEST_USDT_TRON("USDT Nile · тест","tUSDT","Тестовая сеть Tron Nile",6,"usdt","");
    fun address(a:WalletNativeCore.PublicAccounts)=when(this){BTC->a.bitcoin;USDT_TRON,TRX,TEST_TRX,TEST_USDT_TRON->a.tron;else->a.ethereum}
    /** A coin of the Tron Nile testnet (TEST_TRX, TEST_USDT_TRON). */
    val nile get()=this==TEST_TRX||this==TEST_USDT_TRON
    fun amount(value:BigInteger)=WalletAmount.format(value,decimals)+" "+symbol
    companion object {val main=listOf(BTC,ETH,USDT_TRON,USDT_ETH,USDC_ETH,TRX)}
}

/** A provider's answer other than success, with its HTTP [code] (429: its rate limit). Still the IllegalStateException
 * the callers knew, with the same words. */
internal class WalletHttpStatus(val code:Int):IllegalStateException("Сервис сети недоступен ($code). Повторите позже")
/** Fixed HTTPS providers; bounded responses; no wallet secrets in network data. */
internal object WalletHttp {
    private val client=OkHttpClient.Builder().callTimeout(15,TimeUnit.SECONDS).connectTimeout(8,TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    /** Plain reads (GET) are tried again on a fresh connection when a
     * kept-alive one turns out closed by the provider; posts (a broadcast, a node call) never are. */
    private val reads=client.newBuilder().retryOnConnectionFailure(true).build()
    fun postBitcoin(raw:String,base:String):String {
        check(!com.skammessenger.BuildConfig.QA_NO_AUTH){"Открытая тестовая сборка не отправляет реальные BTC"}
        require(base in setOf("https://blockstream.info/api/","https://mempool.space/api/"))
        require(raw.matches(Regex("[0-9a-f]{20,200000}"))&&raw.length%2==0)
        return client.newCall(Request.Builder().url(base+"tx").post(raw.toRequestBody("text/plain".toMediaType())).build()).execute().use{
            check(it.isSuccessful){"Узел Bitcoin не подтвердил приём. Проверьте статус сохранённой операции"}
            val source=it.body?:error("Пустой ответ");require(source.contentLength()<=128)
            val bytes=source.byteStream().use{stream->val out=ByteArray(129);var n=0;while(n<out.size){val k=stream.read(out,n,out.size-n);if(k<0)break;n+=k};require(n<=128);out.copyOf(n)}
            String(bytes,Charsets.US_ASCII)
        }
    }
    private val tronGate=Any()
    private var nextTron=0L
    private fun paceTron(){synchronized(tronGate){
        val wait=nextTron-android.os.SystemClock.elapsedRealtime()
        WalletReadBudget.pause(wait)
        nextTron=android.os.SystemClock.elapsedRealtime()+1100
    }}
    fun read(url:String,payload:JSONObject?=null):String {
        val request=Request.Builder().url(url)
        check(!com.skammessenger.BuildConfig.QA_NO_AUTH||request.build().url.host!="api.trongrid.io"||!request.build().url.encodedPath.endsWith("/broadcasttransaction")){"Для переводов из открытой тестовой сборки используйте Nile"}
        require(request.build().url.scheme=="https" && request.build().url.host in setOf("mempool.space","blockstream.info","api.trongrid.io","nile.trongrid.io","api.coingecko.com"))
        if(request.build().url.host in setOf("api.trongrid.io","nile.trongrid.io"))paceTron()
        if(payload!=null)request.post(payload.toString().toRequestBody("application/json".toMediaType()))
        return WalletReadBudget.limit((if(payload==null)reads else client).newCall(request.build())).execute().use { response->
            if(!response.isSuccessful)throw WalletHttpStatus(response.code)
            val source=response.body?:error("Пустой ответ сети")
            check(source.contentLength()<=1_048_576)
            source.byteStream().use {stream->
                val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192)
                while(true){val n=stream.read(buffer);if(n<0)break;check(out.size()+n<=1_048_576);out.write(buffer,0,n)}
                String(out.toByteArray(),Charsets.UTF_8)
            }
        }
    }
}
internal object WalletPortfolio {
    // Tether's official supported-protocols registry. No arbitrary token metadata.
    const val TRON_USDT="TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t"
    private fun unsigned(value:String):BigInteger {require(value.matches(Regex("0|[1-9][0-9]{0,77}")));return BigInteger(value).also{require(it<=WalletAmount.UINT256_MAX)}}
    private val balanceCache=java.util.concurrent.ConcurrentHashMap<String,Pair<Long,BigInteger>>()
    private val balanceLocks=java.util.concurrent.ConcurrentHashMap<String,Any>()
    fun balance(asset:WalletAsset,a:WalletNativeCore.PublicAccounts,force:Boolean=false):BigInteger {
        val key=asset.name+":"+asset.address(a)
        return synchronized(balanceLocks.getOrPut(key){Any()}){
            val cached=balanceCache[key]
            if(!force&&cached!=null&&android.os.SystemClock.elapsedRealtime()-cached.first in 0..30_000)cached.second
            else WalletReadBudget.within(WalletReadBudget.DISPLAY_MS){fetchBalance(asset,a,force)}.also{balanceCache[key]=android.os.SystemClock.elapsedRealtime() to it}
        }
    }
    private val tronDisplayRpc=WalletTronDisplayRpc()
    private fun fetchBalance(asset:WalletAsset,a:WalletNativeCore.PublicAccounts,force:Boolean):BigInteger {
        asset.evm?.let{return WalletEvmClient.forNetwork(it.network).assetBalance(it,a.ethereum)}
        if(asset==WalletAsset.BTC)return bitcoin(a.bitcoinPublic,force).balance
        System.loadLibrary("TrustWalletCore")
        require(wallet.core.jni.CoinType.TRON.validate(a.tron))
        if(asset.nile){
            val node=WalletTronNode(WalletTronNet.NILE);val nile=WalletTronClient(node,WalletTronNet.NILE);nile.checkNetwork()
            if(asset==WalletAsset.TEST_USDT_TRON)return nile.tokenBalance(a.tron)
            val json=node.call("getaccount",JSONObject().put("address",a.tron).put("visible",true))
            check(!json.has("Error")&&!json.has("error"))
            if(json.length()==0)return BigInteger.ZERO
            check(json.getString("address")==a.tron)
            return unsigned(json.opt("balance")?.toString()?:"0")
        }
        val tron=WalletTronClient(tronDisplayRpc);tron.checkNetwork()
        if(asset==WalletAsset.TRX){
            val json=tronDisplayRpc.call("getaccount",JSONObject().put("address",a.tron).put("visible",true))
            check(!json.has("Error")&&!json.has("error"))
            // A never-activated account is returned as an empty object.
            if(json.length()==0)return BigInteger.ZERO
            check(json.getString("address")==a.tron)
            return unsigned(json.opt("balance")?.toString()?:"0")
        }
        return tron.tokenBalance(a.tron)
    }

    private var bitcoinCache:Triple<String,Long,WalletBitcoinDiscovery>?=null
    private val bitcoinLock=Any()
    fun bitcoin(publicAccount:String,force:Boolean=false):WalletBitcoinDiscovery = synchronized(bitcoinLock){
        // A forced read too takes a scan made in the last 20 s: each scan is dozens of address reads, and a wallet opened
        // again at once hit the providers' rate limit (429).
        bitcoinCache?.let{if(it.first==publicAccount&&android.os.SystemClock.elapsedRealtime()-it.second in 0..(if(force)20_000L else 60_000L))return@synchronized it.third}
        WalletReadBudget.within(WalletReadBudget.DISPLAY_MS){WalletBitcoinClient(WalletBitcoinNode.display,readParallelism=4).discover(publicAccount)}.also{bitcoinCache=Triple(publicAccount,android.os.SystemClock.elapsedRealtime(),it)}
    }
    data class Quote(val eur:BigDecimal,val at:Long)
    private var quoteCache:Pair<Long,Map<String,Quote>>?=null
    private val quoteLock=Any()
    fun quotes(force:Boolean=false):Map<String,Quote> = synchronized(quoteLock){
        quoteCache?.let{if(!force&&android.os.SystemClock.elapsedRealtime()-it.first in 0..60_000)return@synchronized it.second}
        val json=JSONObject(WalletReadBudget.within(WalletReadBudget.DISPLAY_MS){WalletHttp.read("https://api.coingecko.com/api/v3/simple/price?ids=bitcoin,ethereum,tether,usd-coin,tron&vs_currencies=eur&include_last_updated_at=true")})
        val now=System.currentTimeMillis()/1000
        WalletAsset.main.map{it.priceId}.distinct().associateWith {key->
            val row=json.getJSONObject(key);val raw=row.get("eur").toString();require(raw.length<=80)
            val price=BigDecimal(raw);require(price.scale() in -12..30);val at=row.getLong("last_updated_at")
            require(price.signum()>0&&price<BigDecimal("1000000000")&&at<=now+60&&now-at<=3600){"Котировки устарели"};Quote(price,at)
        }.also{quoteCache=android.os.SystemClock.elapsedRealtime() to it}
    }
    fun euro(value:BigDecimal)=NumberFormat.getCurrencyInstance(Locale.forLanguageTag("ru-RU")).apply{currency=java.util.Currency.getInstance("EUR")}.format(value)
}
