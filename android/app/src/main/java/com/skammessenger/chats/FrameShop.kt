package com.skammessenger.chats

import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import org.json.JSONObject
import com.skammessenger.R
import java.io.Closeable
import java.util.concurrent.CancellationException

/** A premium frame for
 * real money, as the server's frame shop sells it (server/frame-shop.js). No ads: 2026-12-01, frames are only bought.
 * - Google Play (the Google Play build only): the offer's consumable product, bought with the account's tag and the item;
 *  the server checks the purchase with Google and consumes it, and the app consumes it too once the server has kept the
 *  item (so Google Play's cache on the phone forgets it and the next frame of that rarity can be bought). A purchase not
 *  delivered yet (the app closed in between, a payment that waited) goes to the server whenever SKAM comes back
 *  (deliverPending) and when the frames open.
 * [request] runs a server request (off the main thread, [Long]: seconds to wait); [appSwitch] tells the page that SKAM goes
 * behind Google's own screen for a while (no lock on the way back). Main thread, except the requests. */
internal class FrameShop(private val activity:ComponentActivity,private val request:(JSONObject,Long)->JSONObject,
                         private val appSwitch:()->Unit,private val paid:()->Unit={}):Closeable {
    companion object {
        /** The offer [item] is sold by (server/frame-shop.js offerOf), or null. */
        fun offerOf(item:String):String?=when {
            item.startsWith("tint:") -> if(item.removePrefix("tint:") in FrameCatalog.PREMIUM_TINTS)"tint" else null
            item.endsWith(":still") -> FrameCatalog.PREMIUM[item.removeSuffix(":still")]?.let { "$it:still" }
            else -> FrameCatalog.PREMIUM[item]
        }
        /** Purchases paid but not delivered yet, sent to the server; [onItems] hears every item held then. Google Play is
         * connected only for this and let go. */
        fun deliverPending(activity:ComponentActivity,request:(JSONObject,Long)->JSONObject,onItems:(List<String>)->Unit) {
            val shop=FrameShop(activity,request,{})
            shop.onItems=onItems
            shop.connect(failed=shop::close) { shop.undelivered { shop.close() } }
        }
    }
    private val main=Handler(Looper.getMainLooper())
    private var closed=false
    private var offers:JSONObject?=null
    private val details=HashMap<String,ProductDetails>()
    private var billing:BillingClient?=null
    private var paying:((Result<List<String>?>)->Unit)?=null
    /** New prices or offers: the sheet draws again. */
    var onChange:(()->Unit)?=null
    /** Items bought outside a tap (a purchase delivered late): every item the account holds now. */
    var onItems:((List<String>)->Unit)?=null

    private fun work(task:()->Unit)=Thread({ runCatching(task) },"skam-frame-shop").apply { isDaemon=true }.start()
    private fun ui(task:()->Unit)=main.post { if(!closed)task() }
    private fun failure(text:Int)=Result.failure<Nothing>(IllegalStateException(activity.getString(text)))

    /** Reads the offers; in the Google Play build connects Google Play for the prices and the purchases not delivered yet. */
    fun load() = work {
        val r=runCatching { request(JSONObject().put("t","frame_offers"),15) }.getOrNull() ?: return@work
        ui { offers=r;onChange?.invoke();if(r.optBoolean("billing") && com.skammessenger.Store.play(activity))connect { prices();undelivered {} } }
    }
    private fun productOf(item:String)=offerOf(item)?.let { offers?.optJSONObject("offers")?.optJSONObject(it)?.optString("product") }?.takeIf { it.isNotEmpty() }
    /** [item]'s price in Google Play, or null when it cannot be bought here. */
    fun price(item:String):String?=productOf(item)?.let { details[it] }?.oneTimePurchaseOfferDetails?.formattedPrice

    /** Google Play, then [ready]; [failed] when it cannot be reached. */
    private fun connect(failed:()->Unit={},ready:()->Unit) {
        if(billing!=null)return ready()
        val client=BillingClient.newBuilder(activity).setListener { result,purchases -> ui { purchased(result,purchases) } }
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()).build()
        billing=client
        client.startConnection(object:BillingClientStateListener {
            override fun onBillingSetupFinished(result:BillingResult) { ui {
                if(result.responseCode==BillingClient.BillingResponseCode.OK)ready()
                else if(billing===client) { billing=null;client.endConnection();failed() } } }
            override fun onBillingServiceDisconnected() { ui { if(billing===client) { billing=null;client.endConnection() } } }
        })
    }
    private fun prices() {
        val client=billing ?: return
        val all=offers?.optJSONObject("offers") ?: return
        val products=all.keys().asSequence().mapNotNull { all.optJSONObject(it)?.optString("product")?.takeIf(String::isNotEmpty) }.distinct().toList()
        if(products.isEmpty())return
        val params=QueryProductDetailsParams.newBuilder().setProductList(products.map {
            QueryProductDetailsParams.Product.newBuilder().setProductId(it).setProductType(BillingClient.ProductType.INAPP).build() }).build()
        client.queryProductDetailsAsync(params) { result,found -> ui {
            if(result.responseCode!=BillingClient.BillingResponseCode.OK)return@ui
            for(d in found.productDetailsList)details[d.productId]=d
            onChange?.invoke()
        } }
    }
    /** Purchases paid but not opened yet, delivered; [after] when all were answered. */
    private fun undelivered(after:()->Unit) {
        val client=billing ?: return after()
        client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build()) { result,list -> ui {
            val paid=if(result.responseCode==BillingClient.BillingResponseCode.OK)list.filter { it.purchaseState==Purchase.PurchaseState.PURCHASED } else emptyList()
            if(paid.isEmpty())return@ui after()
            var left=paid.size
            for(p in paid)deliver(p,null) { if(--left==0)after() }
        } }
    }
    /** The server checks [p] with Google Play and opens its item; [done] hears every item held now, or null while the payment
     * waits (a delivery without [done] tells onItems); [finished] after everything, the app's own consumption too. */
    private fun deliver(p:Purchase,done:((Result<List<String>?>)->Unit)?,finished:()->Unit={}) {
        val item=p.accountIdentifiers?.obfuscatedProfileId
        if(item==null || offerOf(item)==null) { done?.invoke(failure(R.string.frames_failed));finished();return }
        work {
            val r=runCatching { request(JSONObject().put("t","frame_play_purchase").put("item",item).put("token",p.purchaseToken),30) }
            ui {
                r.fold({ reply ->
                    val items=reply.optJSONArray("items")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter(String::isNotEmpty) }
                    if(reply.optBoolean("pending") || items==null) { done?.invoke(Result.success(null));finished() }
                    else {
                        if(done!=null)done(Result.success(items)) else onItems?.invoke(items)
                        // A purchase the server kept is thanked for («S.K.A.M — system»).
                        runCatching { paid() }
                        // The server keeps the item: Google Play's cache on the phone forgets the purchase.
                        val client=billing
                        if(client==null)finished()
                        else client.consumeAsync(ConsumeParams.newBuilder().setPurchaseToken(p.purchaseToken).build()) { _,_ -> main.post(finished) }
                    }
                },{ done?.invoke(Result.failure(it));finished() })
            }
        }
    }
    /** Google Play's sheet for [item]; [done] hears every item held now, null while the payment waits, or a failure
     * (CancellationException: the person closed the sheet). */
    fun buy(item:String,done:(Result<List<String>?>)->Unit) {
        val client=billing;val product=productOf(item)?.let { details[it] };val tag=offers?.optString("account").orEmpty()
        if(client==null || product==null || tag.isEmpty() || paying!=null)return done(failure(R.string.frames_buy_later))
        val params=BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(product).build()))
            .setObfuscatedAccountId(tag).setObfuscatedProfileId(item).build()
        paying=done;appSwitch()
        val r=client.launchBillingFlow(activity,params)
        if(r.responseCode!=BillingClient.BillingResponseCode.OK) { paying=null;done(failure(R.string.frames_failed)) }
    }
    private fun purchased(result:BillingResult,purchases:List<Purchase>?) {
        val done=paying;paying=null
        when(result.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                var told=false
                for(p in purchases.orEmpty()) when(p.purchaseState) {
                    Purchase.PurchaseState.PURCHASED -> { deliver(p,if(told)null else done);told=true }
                    Purchase.PurchaseState.PENDING -> if(!told) { done?.invoke(Result.success(null));told=true }
                }
                if(!told)done?.invoke(Result.success(null))
            }
            BillingClient.BillingResponseCode.USER_CANCELED -> done?.invoke(Result.failure(CancellationException()))
            // A purchase paid but not consumed yet: delivered now.
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> { undelivered {};done?.invoke(Result.failure(CancellationException())) }
            else -> done?.invoke(failure(R.string.frames_failed))
        }
    }
    override fun close() { closed=true;paying=null;billing?.endConnection();billing=null }
}
