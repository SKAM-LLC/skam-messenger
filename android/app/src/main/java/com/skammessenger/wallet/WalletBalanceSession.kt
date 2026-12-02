package com.skammessenger.wallet

import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import java.io.File
import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.Executors
import org.json.JSONObject

/** Display-only snapshot. Never an input to transaction planning/signing. No seed or xpub on disk. */
internal data class WalletBalanceValue(val amount:BigInteger,val at:Long)
internal data class WalletBalanceState(
    val balances:Map<WalletAsset,WalletBalanceValue> = emptyMap(),
    val quotes:Map<String,WalletPortfolio.Quote> = emptyMap(),
    val pending:Set<WalletAsset> = emptySet(),
    val failed:Set<WalletAsset> = emptySet(),
    val loadingPrices:Boolean=false,
    val priceFailed:Boolean=false,
    val refreshed:Set<WalletAsset> = emptySet()
){
    val loading get()=pending.isNotEmpty()||loadingPrices
    val total:BigDecimal? get()=totalFor(WalletAsset.main)
    fun totalFor(assets:Collection<WalletAsset>):BigDecimal?=if(assets.isNotEmpty()&&assets.all{balances.containsKey(it)&&quotes.containsKey(it.priceId)})
        assets.fold(BigDecimal.ZERO){sum,asset->sum+BigDecimal(balances.getValue(asset).amount,asset.decimals)*quotes.getValue(asset.priceId).eur} else null
    val oldest:Long? get()=balances.values.minOfOrNull{it.at}
}
/** The gate root is the common wallet-v1 directory, even when the display file lives
 * under address-balances/<id> or external-balances-v1/<id>. No inferred child gate. */
/** [persist] false: a v2 account's visit (handoff 2026-10-08) — nothing is read from or written to the phone's global wallet
 * files, no source gate is taken; the balances live only in this session. */
internal class WalletBalanceDisk(directory:File,private val identity:String,private val sourceGateRoot:File,private val persist:Boolean=true){
    private val monitor=Any()
    private val file=AtomicFile(File(directory,"balance-display-v1.json"))
    internal fun <T> withSourceGate(job:()->T):T=if(persist)NativeWalletSourceGate.access(sourceGateRoot,job) else job()
    private fun <T> access(job:()->T):T=withSourceGate{synchronized(monitor){job()}}
    fun load(now:Long=System.currentTimeMillis()):WalletBalanceState=if(!persist)WalletBalanceState() else try{access{
        val bytes=file.openRead().use{stream->val bytes=ByteArray(16385);var count=0;while(count<bytes.size){val n=stream.read(bytes,count,bytes.size-count);if(n<0)break;count+=n};require(count<=16384);bytes.copyOf(count)}
        val json=JSONObject(String(bytes,Charsets.UTF_8));require(json.getInt("v")==1&&json.getString("account")==identity)
        val values=json.getJSONObject("balances");val quotes=json.getJSONObject("quotes")
        val balances=WalletAsset.main.filter{values.has(it.name)}.associateWith{asset->
            val row=values.getJSONObject(asset.name);val raw=row.getString("value");require(raw.matches(Regex("0|[1-9][0-9]{0,77}")))
            val amount=BigInteger(raw);require(amount<=WalletAmount.UINT256_MAX)
            val at=row.getLong("at");require(at in 1..now+60_000);WalletBalanceValue(amount,at)
        }
        val prices=WalletAsset.main.map{it.priceId}.distinct().filter{quotes.has(it)}.associateWith{id->
            val row=quotes.getJSONObject(id);val raw=row.getString("eur");require(raw.length<=80)
            val price=BigDecimal(raw);require(price.signum()>0&&price<BigDecimal("1000000000")&&price.scale() in -12..30)
            val at=row.getLong("at");require(at in 1..(now/1000+60));WalletPortfolio.Quote(price,at)
        }
        WalletBalanceState(balances,prices)
    }}catch(_:Exception){WalletBalanceState()}
    fun save(state:WalletBalanceState){if(persist)access{
        val balances=JSONObject();state.balances.forEach{(asset,value)->balances.put(asset.name,JSONObject().put("value",value.amount.toString()).put("at",value.at))}
        val quotes=JSONObject();state.quotes.forEach{(id,value)->quotes.put(id,JSONObject().put("eur",value.eur.toPlainString()).put("at",value.at))}
        val bytes=JSONObject().put("v",1).put("account",identity).put("balances",balances).put("quotes",quotes).toString().toByteArray(Charsets.UTF_8)
        require(bytes.size<=16384);file.baseFile.parentFile!!.mkdirs()
        val output=file.startWrite();try{output.write(bytes);file.finishWrite(output)}catch(e:Exception){file.failWrite(output);throw e}
    }}
}
internal interface WalletBalanceSource {
    fun balance(asset:WalletAsset,force:Boolean):BigInteger
    fun quotes(force:Boolean):Map<String,WalletPortfolio.Quote>
}
/** One in-flight refresh, independent of navigation; quote request starts immediately.
 * Screen observers detach on navigation/lock. Failed reads keep dated old values, never invented zeros. */
internal class WalletBalanceSession(private val disk:WalletBalanceDisk,private val source:WalletBalanceSource,private val refreshTimeoutMs:Long=WalletReadBudget.DISPLAY_MS,private val assets:List<WalletAsset> = WalletAsset.main){
    companion object{
        private val pool=Executors.newFixedThreadPool(6)
        /** A v2 account's visit: its own wallet's balances in memory only, never shared with or cached for another session. */
        fun forVisit(a:WalletNativeCore.PublicAccounts):WalletBalanceSession{
            val disk=WalletBalanceDisk(File("visit"),"visit",File("visit"),persist=false)
            val source=object:WalletBalanceSource{
                override fun balance(asset:WalletAsset,force:Boolean)=WalletPortfolio.balance(asset,a,force)
                override fun quotes(force:Boolean)=WalletPortfolio.quotes(force)
            }
            return WalletBalanceSession(disk,source)
        }
    }
    private val main=Handler(Looper.getMainLooper())
    init { require(assets.isNotEmpty()&&assets.distinct()==assets&&assets.all{it in WalletAsset.main}) }
    private var state=disk.load().let{it.copy(balances=it.balances.filterKeys{asset->asset in assets})}
    private var listener:((WalletBalanceState)->Unit)?=null
    private var lastAttempt=0L
    @Synchronized fun snapshot()=state
    @Synchronized fun observe(callback:(WalletBalanceState)->Unit):()->Unit{
        listener=callback;callback(state)
        return {synchronized(this){if(listener===callback)listener=null}}
    }
    private fun publish(){
        val value=state;val callback=listener
        if(callback!=null)main.post{synchronized(this){if(listener===callback)callback(value)}}
    }
    @Synchronized fun refresh(force:Boolean=false){
        val now=android.os.SystemClock.elapsedRealtime()
        if(state.loading||(!force&&lastAttempt!=0L&&now-lastAttempt in 0..30_000))return
        lastAttempt=now
        val deadline=now+refreshTimeoutMs
        state=state.copy(pending=assets.toSet(),failed=emptySet(),loadingPrices=true,priceFailed=false,refreshed=emptySet());publish()
        pool.execute{
            val result=runCatching{WalletReadBudget.withDeadline(deadline){source.quotes(force)}}
            complete{state=state.copy(quotes=result.getOrNull()?:state.quotes,loadingPrices=false,priceFailed=result.isFailure)}
        }
        for(asset in assets)pool.execute{
            val result=runCatching{WalletReadBudget.withDeadline(deadline){source.balance(asset,force)}}
            // Why a network shows «Нет связи» (emulators 2026-11-19: Bitcoin did, its providers answering the PC): the kind and
            // its words only, never an address.
            result.exceptionOrNull()?.let{e->runCatching{android.util.Log.w("SKAM","wallet: ${asset.name} balance failed: "+
                e.javaClass.simpleName+" "+(e.message?.take(120)?.replace(Regex("(bc1|tb1|0x|T)[A-Za-z0-9]{20,}"),"…") ?: ""))}}
            complete{
                state=state.copy(balances=result.getOrNull()?.let{state.balances+(asset to WalletBalanceValue(it,System.currentTimeMillis()))}?:state.balances,
                    refreshed=if(result.isSuccess)state.refreshed+asset else state.refreshed,
                    pending=state.pending-asset,failed=if(result.isFailure)state.failed+asset else state.failed)
            }
        }
    }
    /** Network calls finish before entering this gate. Capture and save share one
     * lease, so another completion cannot persist a newer state before this write.
     * No session monitor is held while entering the gate or doing disk I/O. */
    private fun complete(update:()->Unit){
        var entered=false
        try{disk.withSourceGate{
            entered=true
            val snapshot=synchronized(this){update();state}
            try{disk.save(snapshot)}catch(_:Exception){}
            synchronized(this){publish()}
        }}catch(e:Exception){
            if(entered)throw e
            // Display results still settle on gate refusal; there is no ungated I/O.
            synchronized(this){update();publish()}
        }
    }
}
