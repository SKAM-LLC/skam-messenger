package com.skammessenger.wallet

import com.skammessenger.R
import org.json.JSONObject

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.*
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import java.security.SecureRandom
import java.util.concurrent.Executors

/** The pages that show or take a recovery phrase - never in a screenshot or a recording. */
private val SECRET_PAGES=setOf("words","verify","wallet-v2-restore")

/** Native, non-exported surface. The WebView never receives recovery material. */
@RequiresApi(30)
class WalletActivity : AppCompatActivity() {
    override fun attachBaseContext(base: android.content.Context) {
        super.attachBaseContext(WalletUiScale.context(base))
    }

    private val giftAction get()=intent.getStringExtra("giftAction")
    private val giftOwner get()=intent.getStringExtra("giftOwner")?:error(getString(R.string.wa_no_skam_account))
    private val giftPeer get()=intent.getStringExtra("giftPeer")?:error(getString(R.string.wa_no_recipient))
    /** A v2 account's gift: no server ticket; the address is the recipient's own card's. */
    private val giftV2 get()=giftAction=="send"&&intent.getBooleanExtra("giftV2",false)
    /** The opened gift's one-time token: the main process keeps a record only for it (never seen by another process). */
    private val giftV2Token get()=intent.getStringExtra("giftV2Token")?:error(getString(R.string.wa_open_the_gift_from))
    /** A v2 account's visit (core integration handoff 2026-10-08): the lease of its exact slot from SKAM's main process. With it
     * this screen reads no global v1 wallet file: the recovery comes from the slot's custody, once, through [v2]. */
    private val walletLease get()=intent.getStringExtra("walletLease")
    private var v2:WalletV2Session?=null
    /** The account's own SKAM-sealed wallet (PIN/fingerprint confirmations), and the creation
     * visit of an account that has no wallet yet; [createdV2]: this visit created it (the page then opens it). */
    private val v2Sealed get()=intent.getBooleanExtra("walletSealed",false)
    private val v2Create get()=intent.getBooleanExtra("walletCreate",false)
    private var createdV2=false
    /** The new SKAM wallet's USDT TRC-20 address - gifts are taken there at once (WalletGifts.autoProfile). */
    private var createdTron:String?=null
    /** Whether this account's wallet phrase is written down (the page keeps it in the account's vault and
     * passes it at opening), and whether this visit opens on the wallets' page (after the two arrows and the SKAM PIN). */
    private val phraseSavedAtOpen get()=intent.getBooleanExtra("walletPhraseSaved",false)
    private var phraseSavedNow=false
    private fun phraseSaved()=phraseSavedAtOpen||phraseSavedNow
    private var catalogueAtOpen=true
    /** The account's own wallet was put into the wallets' list in this visit (renderV2Catalogue), at most once. */
    private var nativeListed=false
    private var showHiddenWallets=false
    private var restoredV2=false
    private var catalogueData:JSONObject?=null
    /** The wallet of the phrase this visit shows - 0 the account's
     * own («native»), n the further one «skam:<n>» - and its catalogue id; operateV2 signs with that account's keys. */
    private var walletAccount=0
    /** This visit already tried to write the waiting further wallet's row (PendingSkam). */
    private var skamWriteTried=false
    private var walletId="native"
    /** The account's own wallet's public accounts this visit was opened with (its identity for [PendingSkam]). */
    private val ownAccounts by lazy{intent.getStringExtra("walletAccounts")?.let{runCatching{WalletV2Accounts.parse(it)}.getOrNull()}}
    /** A further wallet made by the last visit's one operation (the visit ends with it): its public accounts wait here, in
     * this wallet process, for the next visit of the same account (its own wallet's Ethereum address) to write the row -
     * public data only, three minutes at most. */
    private object PendingSkam {
        @Volatile var value:Triple<String,Int,WalletNativeCore.PublicAccounts>?=null
        @Volatile var at=0L
        /** The waiting wallet of [owner]; one of another account or too old is dropped. Kept until [done] (review 2026-11-26:
         * a refused or skipped write left it lost without a word). */
        fun peek(owner:String?):Pair<Int,WalletNativeCore.PublicAccounts>?=synchronized(this){
            val v=value
            if(v==null||owner==null||v.first!=owner||SystemClock.elapsedRealtime()-at>180_000){value=null;null} else v.second to v.third
        }
        fun done(n:Int)=synchronized(this){if(value?.second==n)value=null}
    }
    private inner class CatalogueFrame(val source:WalletV2Session,val revision:Long,val root:LinearLayout) {
        val lifetime=NativeWalletCatalogueLifetime(resumed)
    }
    private var catalogueFrame:CatalogueFrame?=null
    private var cataloguePending:Pair<CatalogueFrame,Any>?=null
    private var catalogueMenu:PopupWindow?=null
    private var catalogueHomeName:TextView?=null

    /** v2: the slot's own outboxes, kept by SKAM's main process for this visit's token
     * (WalletOutboxesV2), never the phone's global outbox files, which every account's wallet here reads. Worker only. */
    private val v2Boxes by lazy{WalletV2Outboxes(this,intent.getStringExtra("walletOwner")?:giftOwner,intent.getStringExtra("walletOutboxToken")?:error(getString(R.string.wa_open_the_wallet_from)))}
    private fun evmEntries(network:WalletEvmNetwork)=v2Boxes.evmEntries(network)
    private fun evmUpdate(network:WalletEvmNetwork,hash:String,status:String)=v2Boxes.evmUpdate(network,hash,status)
    private fun bitcoinEntries()=v2Boxes.bitcoinEntries()
    private fun bitcoinUpdate(hash:String,status:String)=v2Boxes.bitcoinUpdate(hash,status)
    private fun tronEntries()=v2Boxes.tronEntries()
    private fun tronUpdate(hash:String,status:String)=v2Boxes.tronUpdate(hash,status)
    /** A v2 gift record's time, chosen once: a repeated request names the same record. */
    private val giftCreatedAt by lazy{System.currentTimeMillis()}
    private var giftQuote:WalletGiftQuote?=null
    private var reviewBusy=false
    private fun giftAddress():String=org.json.JSONObject(intent.getStringExtra("giftProfile")!!).getJSONObject("assets").getString(selectedAsset.name)
    private fun giftSettings(){
        val a=accounts?:return closedV2()
        // v2: the choice is the account's current profile itself (kept in its vault by SKAM), never a global preferences file.
        giftSettingsWithSelection(a)
    }
    private fun giftSettingsWithSelection(a:WalletNativeCore.PublicAccounts){
        screen(getString(R.string.wa_receive_gifts),"gift-profile")
        // One line, then each
        // coin as a row with its logo and a switch; the long notes went.
        val current=intent.getStringExtra("giftCurrentProfile")?.let{org.json.JSONObject(it).getJSONObject("assets")}
        val saved=current?.keys()?.asSequence()?.toSet()?:emptySet()
        if(current!=null&&WalletAsset.main.any{current.has(it.name)&&!current.getString(it.name).equals(it.address(a),ignoreCase=it.evm!=null)})
            text(getString(R.string.wa_gifts_are_currently_linked),14f)
        val card=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;background=ui.card(18)}
        body.addView(card,LinearLayout.LayoutParams(-1,-2))
        val choices=LinkedHashMap<WalletAsset,Switch>()
        for(asset in WalletAsset.main){
            if(card.childCount>0)card.addView(View(this).apply{setBackgroundColor(com.skammessenger.chats.NativeChatListView.SEP)},
                LinearLayout.LayoutParams(-1,maxOf(1,dp(1)/2)).apply{leftMargin=dp(66)})
            val sw=Switch(this).apply{isChecked=asset.name in saved;isClickable=false;isFocusable=false
                // The theme's accent, as WalletUi.settingsSwitch (the wallet window's own tint was another colour).
                thumbTintList=android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),intArrayOf(ui.accent,ui.muted))
                trackTintList=android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),intArrayOf(ui.accent,ui.ink))}
            val line=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(14),dp(10),dp(12),dp(10));minimumHeight=dp(62);background=ui.pressable(18,Color.TRANSPARENT);isClickable=true;isFocusable=true
                contentDescription=asset.title;setOnClickListener{if(sw.isEnabled)sw.isChecked=!sw.isChecked}}
            runCatching{assets.open("wallet-ui/${asset.logo}.png").use{android.graphics.BitmapFactory.decodeStream(it)}}.getOrNull()?.let{bitmap->
                line.addView(ImageView(this).apply{importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    setImageDrawable(androidx.core.graphics.drawable.RoundedBitmapDrawableFactory.create(resources,bitmap).apply{isCircular=true})},
                    LinearLayout.LayoutParams(dp(38),dp(38)).apply{marginEnd=dp(14)})}
            line.addView(LinearLayout(this).apply{orientation=LinearLayout.VERTICAL
                addView(ui.text(asset.title,17f).apply{maxLines=1})
                // The network for the tokens (one coin on two networks), the ticker for the others.
                addView(ui.text(if(asset in setOf(WalletAsset.USDT_TRON,WalletAsset.USDT_ETH,WalletAsset.USDC_ETH))asset.network else asset.symbol,13f,secondary=true).apply{maxLines=1})},
                LinearLayout.LayoutParams(0,-2,1f))
            line.addView(sw)
            card.addView(line,LinearLayout.LayoutParams(-1,-2))
            choices[asset]=sw
        }
        button(getString(R.string.wa_save)){
            val addresses=org.json.JSONObject()
            choices.filterValues{it.isChecked}.keys.forEach{addresses.put(it.name,it.address(a))}
            val payload=org.json.JSONObject().put("v",1).put("owner",giftOwner).put("updatedAt",System.currentTimeMillis()).put("assets",addresses)
            setResult(RESULT_OK,android.content.Intent().putExtra("giftProfile",payload.toString()));finish()
        }
    }
    private fun chooseGift(){
        if(accounts==null)return closedV2()
        screen(getString(R.string.wa_send_gift),"gift-choice")
        text(getString(R.string.wa_the_recipient_accepts),24f)
        val assets=org.json.JSONObject(intent.getStringExtra("giftProfile")!!).getJSONObject("assets")
        require(assets.length() in 1..6)
        for(asset in WalletAsset.main)if(assets.has(asset.name))button(asset.title){selectedAsset=asset;giftForm()}
    }
    private fun giftForm(){
        val a=accounts?:return closedV2()
        val asset=selectedAsset
        screen(getString(R.string.wa_gift_of,asset.title),"gift-form")
        text(getString(R.string.wa_skam_recipient),14f)
        intent.getStringExtra("giftPeerName")?.let { text(it,18f) } // v2: the name this account keeps for them (native)
        text(giftPeer,12f).typeface=Typeface.MONOSPACE
        val address=giftAddress()
        text(address,14f).typeface=Typeface.MONOSPACE
        val amount=field(getString(R.string.wa_amount_in_us_dollars)).apply{inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL;hint="20"}
        lateinit var next:WalletUi.LoadingButton
        next=ui.preparationButton(getString(R.string.wa_continue)){
            val usd=amount.text.toString().trim();next.setLoading(true)
            job({
                require(android.os.SystemClock.elapsedRealtime()<intent.getLongExtra("giftDeadline",0)){getString(R.string.wa_request_expired_open_the)}
                val quote=WalletGiftAmount.preview(usd,asset)
                val value=quote.amount
                val draft=when(asset){
                    WalletAsset.BTC->{check(bitcoinEntries().none{it.status in setOf("unknown","submitted")}){getString(R.string.wa_check_the_previous_bitcoin)};WalletBitcoinClient().prepare(a.bitcoinPublic,WalletBitcoinKeys.recipient(address),value,SystemClock.elapsedRealtime())}
                    WalletAsset.TRX,WalletAsset.USDT_TRON->{check(tronEntries().none{it.status in setOf("unknown","submitted")}){getString(R.string.wa_check_the_previous_tron)};WalletTronClient().prepare(a.tron,WalletTronAddress.canonical(address),value,asset==WalletAsset.USDT_TRON,SystemClock.elapsedRealtime(),requireFunds=false)}
                    else->{val evmAsset=asset.evm!!;check(evmEntries(evmAsset.network).none{it.status in setOf("unknown","submitted")}){getString(R.string.wa_check_the_previous_ethereum)};WalletEvmClient.forNetwork(evmAsset.network).prepare(a.ethereum,WalletEthereum.address(address),value,SystemClock.elapsedRealtime(),evmAsset,requireFunds=false)}
                }
                draft to quote
            },{(draft,quote)->next.setLoading(false);giftQuote=quote;when(draft){is WalletBitcoinDraft->reviewBitcoin(draft);is WalletTronDraft->reviewTron(draft);is WalletEvmDraft->review(draft)}},{next.setLoading(false);notice(it.message?:getString(R.string.wa_couldn_t_prepare_the))})
        }
        body.addView(next,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(12)})
    }
    private fun authorizeGift(to:String,amount:java.math.BigInteger){
        if(giftAction!="send")return
        require(android.os.SystemClock.elapsedRealtime()<intent.getLongExtra("giftDeadline",0)){getString(R.string.wa_request_expired_open_the_2)}
        require(to.equals(giftAddress(),ignoreCase=selectedAsset.evm!=null))
        // No server: the record is kept in the account's vault right before sending (sendGiftV2).
    }
    /** v2: this visit's lease and the slot's public addresses; never the global wallet files. */
    private fun openV2(token:String){
        v2=try{WalletV2Session.attach(this,token,worker,v2Sealed,intent.getStringExtra("walletCodeKind"))}catch(_:Exception){null}
        if(v2==null)return closedV2()
        if(v2Create)return if(intent.getBooleanExtra("walletFromPhrase",false))termsThen{createFromPhrase()} else createV2()
        accounts=intent.getStringExtra("walletAccounts")?.let{runCatching{WalletV2Accounts.parse(it)}.getOrNull()}
        if(accounts==null){
            screen(getString(R.string.wa_wallet),"wallet-v2-no-accounts")
            text(getString(R.string.wa_this_account_s_wallet))
            button(getString(R.string.wa_close)){finish()};return
        }
        // A payout screen rebuilt (a fold, a rotation, a restored process) never starts the payout again: SKAM's journal follows
        // what was kept, and the visit's end settles the rest (money review C1).
        if(intent.hasExtra("payoutLines")) { if(payoutRebuilt) { finish();return };return payoutStart() }
        termsThen{home()}
    }
    /** Legal review 2026-12-01: the Wallet Terms are seen and accepted before the wallet is used - also when it is made from
     * the account's 12 words, which never shows «Создать кошелёк» - and again when the app carries a newer version. */
    private fun termsThen(next:()->Unit){
        val current=runCatching{WalletTermsUi.version(this)}.getOrNull()
        worker.execute{
            val accepted=runCatching{WalletPublicPreferences(this).acceptedTerms("wallet")}.getOrNull()
            runOnUiThread{
                if(isFinishing||isDestroyed)return@runOnUiThread
                if(current!=null&&accepted==current)return@runOnUiThread next()
                screen(getString(R.string.wa_wallet),"wallet-v2-terms")
                WalletTermsUi.consent(this,ui,body,"wallet",termsEnglish,getString(R.string.wa_continue)){next()}
            }
        }
    }
    // ---------- «Пространства» payroll ----------
    /** One line of the payout SKAM planned: its journal id, the person, their verified USDT TRC-20 address, the amount. */
    private class PayoutLine(val id:String,val name:String,val address:String,val amount:java.math.BigInteger)
    private var payoutDrafts:List<Pair<PayoutLine,WalletTronDraft>> = emptyList()
    /** The network salaries go on (a QA build: the Nile testnet) and a client of it. */
    private val payoutNet=WalletTronNet.payouts()
    private fun payoutClient()=WalletTronClient.of(payoutNet)
    /** What happened to each line, for SKAM's journal: id -> (state, transaction). */
    private val payoutResults=java.util.concurrent.ConcurrentHashMap<String,Pair<String,String?>>() // Written by the operation worker.
    private fun payoutLines():List<PayoutLine> {
        val a=org.json.JSONArray(intent.getStringExtra("payoutLines") ?: "[]")
        require(a.length() in 1..200) { getString(R.string.wa_payout_is_empty) }
        return List(a.length()) { i -> val o=a.getJSONObject(i)
            PayoutLine(o.getString("id"),o.optString("name"),WalletTronAddress.canonical(o.getString("address")),java.math.BigInteger(o.getString("amount"))) }
            .also { l -> require(l.map { it.id }.toSet().size==l.size && l.map { it.address }.toSet().size==l.size && l.all { it.amount.signum()>0 }) { getString(R.string.wa_payout_is_corrupted) } }
    }
    /** The result for SKAM's journal (WalletPlugin.payoutResult): lines never signed are "unsigned" (they go FAILED there). */
    private fun payoutFinish() {
        val out=org.json.JSONArray()
        for(l in runCatching { payoutLines() }.getOrDefault(emptyList())) {
            val (state,tx)=payoutResults[l.id] ?: ("unsigned" to null)
            out.put(org.json.JSONObject().put("id",l.id).put("state",state).also { o -> if(tx!=null)o.put("tx",tx) })
        }
        setResult(RESULT_OK,android.content.Intent().putExtra("payoutResults",out.toString()))
    }
    private fun payoutStart() {
        val a=accounts ?: return closedV2()
        screen(getString(R.string.wa_salary_payout),"payout-loading");text(getString(R.string.wa_calculating_transfers_and_fees))
        job({
            if(payoutNet==WalletTronNet.MAIN)check(tronEntries().none { it.status in setOf("unknown","submitted") }) { getString(R.string.wa_check_the_unfinished_tron) }
            val lines=payoutLines()
            require(lines.none { it.address==a.tron }) { getString(R.string.wa_one_of_the_recipients) }
            lines.map { l -> l to payoutClient().prepare(a.tron,l.address,l.amount,true,SystemClock.elapsedRealtime(),requireFunds=false) }
        },{ drafts -> payoutDrafts=drafts;payoutReview() },{ e -> screen(getString(R.string.wa_salary_payout),"payout-failed");text(WalletWords.shown(this,e.message) ?: getString(R.string.wa_couldn_t_calculate_the));payoutFinish()
            button(getString(R.string.wa_close)) { finish() } })
    }
    private fun payoutReview() {
        val a=accounts ?: return closedV2()
        reviewBusy=false
        screen(getString(R.string.wa_salary_payout),"review")
        val total=payoutDrafts.fold(java.math.BigInteger.ZERO) { s,(l,_) -> s+l.amount }
        val fees=payoutDrafts.fold(java.math.BigInteger.ZERO) { s,(_,d) -> s+d.fee }
        text("USDT · "+payoutNet.title,18f)
        text(WalletAmount.format(total,6)+" USDT",26f)
        text(getString(R.string.wa_payout_summary,payoutDrafts.size,WalletAmount.format(fees,6)),14f)
        for((l,_) in payoutDrafts) {
            text(l.name.ifEmpty { getString(R.string.wa_employee) }+" · "+WalletAmount.format(l.amount,6)+" USDT",16f)
            text(grouped(l.address),12f).typeface=Typeface.MONOSPACE
        }
        val status=text(getString(R.string.wa_checking_balances),14f)
        lateinit var confirm:Button
        confirm=button(getString(R.string.wa_pay_employees,payoutDrafts.size)){
            if(reviewBusy)return@button
            reviewBusy=true;confirm.isEnabled=false
            job({
                val now=SystemClock.elapsedRealtime()
                // Every transfer again just before the PIN (fees and resources move), then the totals against the balances.
                val fresh=payoutDrafts.map { (l,d) -> runCatching { payoutClient().recheck(d,now);l to d }.getOrElse {
                    l to payoutClient().prepare(a.tron,l.address,l.amount,true,now,requireFunds=false) } }
                // A fee that rose is shown before the PIN, never approved unseen (money review M2).
                check(fresh.zip(payoutDrafts).none { (n,o) -> n.second.fee>o.second.fee }) { "FEE_ROSE" }
                val client=payoutClient()
                check(client.tokenBalance(a.tron)>=fresh.fold(java.math.BigInteger.ZERO) { s,(l,_) -> s+l.amount }) { getString(R.string.wa_not_enough_usdt_for) }
                check(client.trxBalance(a.tron)>=fresh.fold(java.math.BigInteger.ZERO) { s,(_,d) -> s+d.fee }) { getString(R.string.wa_not_enough_trx_to) }
                fresh
            },{ fresh -> payoutDrafts=fresh;payoutOperate() },{ e ->
                if(e.message=="FEE_ROSE") { notice(getString(R.string.wa_the_network_fee_went));payoutStart();return@job }
                reviewBusy=false;confirm.isEnabled=true;notice(e.message ?: getString(R.string.wa_review_the_payout_again)) })
        }
        confirm.isEnabled=false;confirm.alpha=.45f
        job({ val c=payoutClient();c.tokenBalance(a.tron) to c.trxBalance(a.tron) },{ (usdt,trx) ->
            val shortUsdt=total-usdt;val shortTrx=fees-trx
            status.text=when {
                shortUsdt.signum()>0 -> getString(R.string.wa_short_usdt,WalletAmount.format(shortUsdt,6))
                shortTrx.signum()>0 -> getString(R.string.wa_short_trx_fees,WalletAmount.format(shortTrx,6))
                else -> getString(R.string.wa_enough_funds)
            }
            confirm.isEnabled=shortUsdt.signum()<=0 && shortTrx.signum()<=0;confirm.alpha=if(confirm.isEnabled)1f else .45f
        },{ status.text=getString(R.string.wa_balances_check_failed,WalletWords.shown(this,it.message) ?: "") })
        button(getString(R.string.wa_cancel_payout)){ if(!reviewBusy) { payoutFinish();finish() } }
    }
    /** The one operation: every transfer signed, all kept together in the slot's outbox, then each sent. */
    private fun payoutOperate() {
        val session=v2 ?: return closedV2()
        val drafts=payoutDrafts
        session.operate(getString(R.string.wa_confirm_payout),{ recovery,progress ->
            val now=SystemClock.elapsedRealtime()
            val signed=drafts.map { (_,d) -> WalletTronSigner.sign(recovery,d,now) to d }
            // Every transfer is signed: from here each line may exist (a kept batch whose answer was lost too), so it is
            // "unknown" with its transaction - never released for another payment - until the network says.
            for(i in drafts.indices)payoutResults[drafts[i].first.id]="unknown" to signed[i].first.hash
            val token=intent.getStringExtra("payoutToken") ?: error(getString(R.string.wa_the_payout_wasn_t))
            if(payoutNet==WalletTronNet.NILE) {
                // The testnet: SKAM's journal holds each transfer (no outbox), then each is sent to Nile.
                v2Boxes.tronKeepNilePayout(signed,token,drafts.map { it.first.id })
                progress.committed="batch"
                val client=payoutClient()
                for(i in drafts.indices)try { client.broadcast(signed[i].first);payoutResults[drafts[i].first.id]="sent" to signed[i].first.hash } catch(_:Exception) { }
                return@operate "done"
            }
            val kept=v2Boxes.tronAddBatch(signed,token,drafts.map { it.first.id })
            require(kept.size==drafts.size) { getString(R.string.wa_the_saved_payout_didn) }
            for(i in drafts.indices)require(payoutResults[drafts[i].first.id]?.second==kept[i].signed.hash) { getString(R.string.wa_the_saved_payout_didn) }
            progress.committed="batch"
            for(i in drafts.indices) {
                val e=kept[i]
                try { broadcastTron(e);payoutResults[drafts[i].first.id]="sent" to e.signed.hash } catch(_:Exception) { }
            }
            "done"
        }) { result,progress ->
            if(isFinishing||isDestroyed)return@operate
            payoutFinish()
            screen(getString(R.string.wa_salary_payout),"payout-done")
            val sent=payoutResults.values.count { it.first=="sent" };val unknown=payoutResults.values.count { it.first=="unknown" }
            when {
                result.isSuccess || progress.committed!=null -> {
                    text(if(unknown==0)getString(R.string.wa_payout_sent) else getString(R.string.wa_payout_saved),24f)
                    text(getString(R.string.wa_sent_to_the_network,sent,drafts.size),16f)
                    if(unknown>0)text(if(payoutNet==WalletTronNet.NILE)getString(R.string.wa_no_node_response_for,unknown)
                        else getString(R.string.wa_no_node_response_for_2,unknown),14f)
                }
                else -> { text(getString(R.string.wa_payout_failed),24f);text(WalletWords.shown(this,progress.refusal ?: result.exceptionOrNull()?.message) ?: getString(R.string.wa_nothing_was_sent),14f) }
            }
            button(getString(R.string.wa_close)){ finish() }
        }
    }
    private val v2Watch=object:Runnable{override fun run(){
        if(!resumed||isFinishing||isDestroyed)return
        // The phrase screens hold their own copy after the visit's one operation (its lease ended with it).
        // The restore page keeps the typed words on screen; its button then says the visit ended (review 2026-10-18).
        if(v2?.isOpen()!=true){if(page !in setOf("wallet-v2-closed","wallet-v2-sent","words","verify","wallet-v2-create-failed","wallet-v2-restore","payout-done","payout-failed"))closedV2();return}
        handler.postDelayed(this,1000)
    }}
    /** This v2 account has no wallet yet. It creates its own (or restores one by its phrase), sealed
     * by the account: transfers and the phrase then open with the SKAM PIN or fingerprint, never the phone's screen lock. */
    private fun createV2(){
        clearSecret();screen(getString(R.string.wa_wallet),"wallet-v2-create")
        text(getString(R.string.wa_this_account_s_wallet_2),26f)
        WalletTermsUi.consent(this,ui,body,"wallet",termsEnglish,getString(R.string.wa_create_wallet)){
            try{secret=WalletNativeCore.create();restoredV2=false;saveV2()}catch(_:Exception){notice(getString(R.string.wa_couldn_t_create_the))}
        }
        button(getString(R.string.wa_i_already_have_a)){restoreV2()}
    }
    private fun restoreV2(){
        clearSecret();screen(getString(R.string.wa_recovery),"wallet-v2-restore");text(getString(R.string.wa_wallet_phrase),24f)
        val words=field(getString(R.string.wa_12_15_18_21),true);val password=field(getString(R.string.wa_bip39_passphrase_if_you))
        button(getString(R.string.wa_restore)){
            val typed=secretChars(words)
            try{secret=WalletNativeCore.restore(typed,password.text.toString());wipeField(words);wipeField(password);restoredV2=true;saveV2()}
            catch(_:Exception){notice(getString(R.string.wa_check_the_words_their))}
            finally{typed.fill('\u0000')}
        }
    }
    /** This account's wallet from the account's own phrase - its 16 bytes come
     * once from SKAM over this creation visit (the account's code or the phone's screen lock was asked there) - sealed here
     * and stored by the visit's one CREATE, as a wallet made with «Создать кошелёк». */
    private var phrasePending=false
    private fun createFromPhrase(){
        clearSecret();screen(getString(R.string.wa_wallet),"wallet-v2-saving")
        body.addView(com.skammessenger.history.NativeCreatingCover(this,ui,getString(R.string.wa_saving_the_wallet_to)),LinearLayout.LayoutParams(-1,-1))
        // The visit gives anything only to a window on screen (WalletForegroundPolicy.visible): asked once it is resumed.
        if(resumed)fetchPhrase() else phrasePending=true
    }
    private fun fetchPhrase(){
        phrasePending=false
        val session=v2?:return closedV2()
        session.phrase{result->
            val entropy=result.getOrNull()
            if(isFinishing||isDestroyed){entropy?.fill(0);return@phrase}
            if(entropy==null){val e=result.exceptionOrNull()
                android.util.Log.w("SKAM","wallet: the phrase did not come: "+e?.javaClass?.simpleName+" "+(e as? com.skammessenger.history.VaultException)?.code)
                return@phrase closedV2()}
            try{secret=WalletRecovery(entropy,"")}catch(_:Exception){return@phrase closedV2()}finally{entropy.fill(0)}
            restoredV2=false;saveV2()
        }
    }
    /** The new wallet sealed here and stored in the account by the visit's one CREATE; a new one then shows its phrase. */
    private fun saveV2(){
        val recovery=secret?:return
        val session=v2?:return closedV2()
        if(!session.available()){clearSecret();return closedV2()}
        screen(getString(R.string.wa_wallet),"wallet-v2-saving")
        // A wait is the one picture SKAM shows for waits, not a line of text.
        body.addView(com.skammessenger.history.NativeCreatingCover(this,ui,getString(R.string.wa_saving_the_wallet_to)),LinearLayout.LayoutParams(-1,-1))
        job({createdTron=runCatching{WalletNativeCore.accounts(recovery).tron}.getOrNull();WalletSealedCustody.seal(recovery)},{sealed->
            session.create(sealed){result->
                sealed.close()
                if(isFinishing||isDestroyed)return@create
                // No phrase right after the creation - straight into the wallet; a restored one's phrase is known.
                result.fold({createdV2=true;if(restoredV2)phraseSavedNow=true;clearSecret();finishCreated()},{failure->
                    clearSecret();screen(getString(R.string.wa_wallet),"wallet-v2-create-failed")
                    // The answer may have been lost after the save (the visit closed): say what to check, never «nothing happened».
                    text(if((failure as? com.skammessenger.history.VaultException)?.code==com.skammessenger.history.VaultError.CONFLICT)
                        getString(R.string.wa_this_account_already_has)
                        else getString(R.string.wa_couldn_t_confirm_that))
                    button(getString(R.string.wa_close)){finishCreated()}
                })
            }
        },{clearSecret();screen(getString(R.string.wa_wallet),"wallet-v2-create-failed");text(getString(R.string.wa_couldn_t_prepare_the_2));button(getString(R.string.wa_close)){finish()}})
    }
    /** The wallet was created: back to SKAM, which opens it at once. */
    private fun finishCreated(){
        clearSecret();setResult(RESULT_OK,android.content.Intent().putExtra("walletCreated",true).putExtra("walletPhraseSaved",phraseSavedNow)
            .apply{if(createdV2)createdTron?.let{putExtra("walletTron",it)}});finish()
    }
    /** A sealed wallet's settings: its phrase, after the SKAM PIN or fingerprint. */
    private fun settingsV2(){
        screen(getString(R.string.wa_wallet_settings),"wallet-v2-settings")
        // design/integration/05: three groups; every action it had stays (the phrase, the terms).
        val protection=ui.settingsGroup(getString(R.string.wa_security),body)
        ui.settingsRow(protection,if(phraseSaved())getString(R.string.wa_recovery_phrase) else getString(R.string.wa_write_down_phrase),if(phraseSaved())getString(R.string.wa_written_down_show) else getString(R.string.wa_not_written_down)){phraseV2()}
            .apply{if(!phraseSaved())setTextColor(ui.danger)}
        ui.settingsRow(protection,getString(R.string.wa_wallet_access),if(v2Sealed)getString(R.string.wa_skam_pin_or_fingerprint) else getString(R.string.wa_screen_lock_then_skam))
        walletViewSettings()
        walletAboutSettings()
    }
    /** «Вид»: the currency (EUR, the one the prices come in) and «Прятать суммы при входе» (public preferences, worker only). */
    private fun walletViewSettings(){
        val view=ui.settingsGroup(getString(R.string.wa_appearance),body)
        ui.settingsRow(view,getString(R.string.wa_currency),"EUR")
        val toggle=ui.settingsSwitch(view,getString(R.string.wa_hide_amounts_on_opening),false){on->job({WalletPublicPreferences(this).setHideOnEntry(on,accounts?.ethereum)},{},{notice(getString(R.string.wa_couldn_t_save_the_2))})}
        job({WalletPublicPreferences(this).amountsView(accounts?.ethereum)},{v->if(toggle.isChecked!=v.hideOnEntry)toggle.isChecked=v.hideOnEntry},{})
    }
    /** «О кошельке»: its networks and the terms. */
    private fun walletAboutSettings(){
        val about=ui.settingsGroup(getString(R.string.wa_about_the_wallet),body)
        ui.settingsRow(about,getString(R.string.wa_networks),"Bitcoin, Ethereum, Tron")
        ui.settingsRow(about,getString(R.string.wa_terms_of_use)){WalletTermsUi.show(this,ui,"wallet",termsEnglish)}
    }
    private fun phraseV2(){
        val session=v2?:return closedV2()
        session.operate(getString(R.string.wa_show_recovery_phrase),{recovery,_->
            val raw=recovery.encode();try{WalletRecovery.decode(raw)}finally{raw.fill(0)}
        }){result,progress->
            val copy=result.getOrNull()
            if(isFinishing||isDestroyed){copy?.close();return@operate}
            if(copy==null){notice(progress.refusal?:getString(R.string.wa_couldn_t_show_the));return@operate}
            clearSecret();secret=copy;words()
        }
    }
    private fun closedV2(){
        clearSecret() // A recovery made or shown in this visit is not kept past it (review 2026-10-18).
        screen(getString(R.string.wa_wallet_closed),"wallet-v2-closed")
        text(getString(R.string.wa_the_wallet_closed_skam))
        button(getString(R.string.wa_close)){finish()}
    }
    private val unanswered:String get()=getString(R.string.wa_no_response_from_the)
    /** The network part of sending a saved transfer, without a screen (a gift's task and the sending screens share it). */
    private fun broadcastEvm(entry:WalletOutbox.Entry){
        WalletEvmClient.forNetwork(entry.asset.network).broadcast(WalletSignedEvm(entry.raw,entry.hash))
        evmUpdate(entry.asset.network,entry.hash,"submitted")
    }
    private fun broadcastBitcoin(entry:WalletBitcoinOutbox.Entry){
        WalletBitcoinClient().broadcast(entry.signed);bitcoinUpdate(entry.signed.hash,"submitted")
    }
    private fun broadcastTron(entry:WalletTronOutbox.Entry){
        WalletTronClient().broadcast(entry.signed);tronUpdate(entry.signed.hash,"submitted")
    }
    /** v2: the visit's one operation. The phone's confirmation over the slot's wallet key, then [work] while the visit's lease
     * holds: sign, keep the gift's record, keep the signed transfer in the slot's outbox, send it. The lease ends with the
     * operation, so the result screen offers only closing; the status is in the history of the next visit. */
    private fun operateV2(title:String,work:(WalletRecovery,WalletV2Session.Progress)->String,failed:()->Unit){
        val session=v2?:return closedV2()
        val account=walletAccount;val shown=accounts
        session.operate(title,{recovery,progress->
            // The wallet shown signs: a further one of the phrase with its own account's keys, and only when
            // the addresses its list row gave are that account's own (review 2026-11-26: the row comes from the wallet process).
            try{if(account==0)work(recovery,progress) else recovery.forAccount(account).use{
                check(shown!=null&&WalletNativeCore.accounts(it)==shown){getString(R.string.wa_skam_wallet_changed)};work(it,progress)}}
            catch(e:Exception){if(progress.refusal==null)progress.refusal=e.message;throw e} // The recovery's use reports only a code.
        }){result,progress->
            if(isFinishing||isDestroyed)return@operate
            val sent=result.getOrNull();val kept=progress.committed as? String
            when{
                sent!=null->if(!giftSent())sentV2(sent,null)
                kept!=null->{if(giftAction=="send"){notice(unanswered);giftSent()}else sentV2(kept,unanswered)}
                else->{failed();notice(progress.refusal?:getString(R.string.wa_couldn_t_complete_the))}
            }
        }
    }
    /** v2: the record of the gift goes into the account's vault, as a message to the recipient, before the transfer is kept or
     * sent (WalletGiftsV2.keep in SKAM's main process); without it nothing is sent. Worker, inside the visit's operation. */
    private fun keepGiftV2(hash:String,to:String,amount:java.math.BigInteger){
        if(!giftV2)return
        require(android.os.SystemClock.elapsedRealtime()<intent.getLongExtra("giftDeadline",0)){getString(R.string.wa_request_expired_open_the_2)}
        require(to.equals(giftAddress(),ignoreCase=selectedAsset.evm!=null))
        com.skammessenger.GiftAuthorization.keepV2(this,giftOwner,giftPeer,selectedAsset,if(selectedAsset.evm!=null)to.lowercase() else to,amount,hash,giftCreatedAt,giftV2Token)
    }
    private fun sentV2(hash:String,problem:String?){
        screen(getString(R.string.wa_transfer),"wallet-v2-sent")
        text(if(problem==null)getString(R.string.wa_transfer_sent_to_the) else getString(R.string.wa_transaction_saved),24f)
        problem?.let{text(it)}
        text(hash,12f).apply{typeface=Typeface.MONOSPACE;setTextIsSelectable(true)}
        text(getString(R.string.wa_the_wallet_closed_together),14f)
        button(getString(R.string.wa_close)){finish()}
    }
    private fun paymentSummary(amount:java.math.BigInteger,decimals:Int,symbol:String,fee:java.math.BigInteger,feeDecimals:Int,feeSymbol:String,sameAsset:Boolean,feeLabel:String){
        // A gift keeps its USD summary; a transfer gets the review card (design/integration/05) with euros from the fetched prices
        // only. The address and the network stay where the review screens show them (their snapshots are hash-pinned).
        if(giftAction=="send"){WalletPaymentUi(ui,body).summary(WalletPaymentPreview.create(amount,decimals,symbol,fee,feeDecimals,feeSymbol,sameAsset,feeLabel,giftQuote));return}
        val testnet=symbol.startsWith("t")
        WalletPaymentUi(ui,body).review(WalletReview.card(amount,decimals,symbol,fee,feeDecimals,feeSymbol,null,null,
            if(testnet)null else priceOf(symbol),if(testnet)null else priceOf(feeSymbol)),feeLabel)
    }
    /** The fetched euro price of a coin symbol, or null (never made up). */
    private fun priceOf(symbol:String):java.math.BigDecimal?=mapOf("BTC" to "bitcoin","ETH" to "ethereum","USDT" to "tether","USDC" to "usd-coin","TRX" to "tron")[symbol]?.let{prices[it]?.eur}
    private fun giftSent():Boolean{
        if(giftAction!="send")return false
        setResult(RESULT_OK,android.content.Intent());finish()
        return true
    }
    private var selectedAsset=WalletAsset.ETH
    private val balances=mutableMapOf<WalletAsset,java.math.BigInteger>()
    private var prices=emptyMap<String,WalletPortfolio.Quote>()
    private var stopBalanceObserver:(()->Unit)?=null
    private var refreshLayout:androidx.swiperefreshlayout.widget.SwipeRefreshLayout?=null
    private lateinit var body:LinearLayout
    private lateinit var ui:WalletUi
    private val worker=Executors.newFixedThreadPool(3)
    private val handler=Handler(Looper.getMainLooper())
    private var secret:WalletRecovery?=null
    private var accounts:WalletNativeCore.PublicAccounts?=null
    private var page="intro"
    private var generation=0L
    private var resumed=false
    private var dark=true
    private var tone=true
    private val ink get()=ui.ink
    private val accent get()=if(tone)ui.accent else Color.parseColor(if(dark)"#98B7FF" else "#3556A8")
    private var payoutRebuilt=false
    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        com.skammessenger.chats.EcoMode.watch(this) // The wallet's own process reads the eco mode too.
        com.skammessenger.history.NativeCreatingCover.dropWhole() // The wallet's own window is here: the opening's picture under it goes.
        // The phone-wide wallet went 2026-11-28: every visit is an account's own, under its lease.
        val lease=walletLease?:return finish()
        payoutRebuilt=state!=null
        if(Build.VERSION.SDK_INT<30){com.skammessenger.chats.AppNotice.show(this,getString(R.string.wa_the_wallet_requires_android),long=true);finish();return}
        com.skammessenger.ScreenCapturePolicy.apply(this);com.skammessenger.ScreenCapturePolicy.hideFromRecents(this)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        tone=true;dark=true
        ui=WalletUi(this)
        ui.styleSystemBars(window)
        androidx.core.view.WindowInsetsControllerCompat(window,window.decorView).apply{isAppearanceLightStatusBars=!dark;isAppearanceLightNavigationBars=!dark}
        onBackPressedDispatcher.addCallback(this,object:OnBackPressedCallback(true){override fun handleOnBackPressed(){back()}})
        openV2(lease)
    }
    private fun dp(n:Int)=(n*resources.displayMetrics.density).toInt()
    private fun screen(title:String,state:String){
        wipeShownWords()
        catalogueFrame?.lifetime?.close();catalogueFrame=null;catalogueHomeName=null
        catalogueMenu?.dismiss();catalogueMenu=null
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(window.decorView.windowToken,0)
        currentFocus?.clearFocus()
        stopBalanceObserver?.invoke();stopBalanceObserver=null;refreshLayout=null
        generation++;page=state
        val root=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;fitsSystemWindows=true;isSaveEnabled=false
            importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            background=ui.background()}
        val v2Home=accounts!=null&&state=="home"
        root.addView(ui.header(title,if(state=="home")getString(R.string.wa_close_wallet) else getString(R.string.wa_back),{back()},
            // The padlock stays on the wallet's own pages, not on the
            // wallets' list pages, where it sat where the external page has its settings.
            if(v2Home)({settingsV2()}) else null,if(!state.startsWith("wallet-catalog"))({lockWallet()}) else null,
            switch=if(v2Home)({switchWallet()}) else null,warn=if(v2Home&&!phraseSaved())({settingsV2()}) else null))
        body=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(16),dp(6),dp(16),dp(16));isSaveEnabled=false}
        val scroll=ScrollView(this).apply{isFillViewport=true;addView(body)}
        if(state=="home"){
            refreshLayout=androidx.swiperefreshlayout.widget.SwipeRefreshLayout(this).apply{
                setColorSchemeColors(ui.accent);setProgressBackgroundColorSchemeColor(ui.surface)
                addView(scroll);setOnChildScrollUpCallback{_,_->scroll.canScrollVertically(-1)}
            }
            root.addView(refreshLayout,LinearLayout.LayoutParams(-1,0,1f))
        }else root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        WalletInsets.install(this,root);setContentView(root)
        // Every page follows the screenshot choice; the pages of the phrase and the backup are always protected.
        com.skammessenger.ScreenCapturePolicy.apply(this,state in SECRET_PAGES)
    }
    /** A review screen's address in groups of four, for checking by eye (display only). */
    private fun grouped(address:String)=address.chunked(4).joinToString(" ")
    private fun text(value:String,size:Float=if(tone)17f else 16f)=ui.text(value,size).apply{
        text=value;if(!tone)textSize=size;setTextColor(ink);setPadding(0,dp(8),0,dp(8));isSaveEnabled=false
        body.addView(this,LinearLayout.LayoutParams(-1,-2))
    }
    private fun button(value:String,action:()->Unit)=ui.button(value,action).apply{
        body.addView(this,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(12)})
    }
    private fun field(label:String,multiline:Boolean=false):EditText{
        val caption=text(label,14f)
        return EditText(this).apply{
            id=View.generateViewId();caption.labelFor=id
            textSize=17f;typeface=ui.bodyFont;setTextColor(ui.ink);isSaveEnabled=false
            importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or (if(multiline)InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0)
            imeOptions=EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;maxLines=if(multiline)5 else 1
            ui.styleInput(this)
            body.addView(this,LinearLayout.LayoutParams(-1,-2))
        }
    }
    /** The terms in English unless the app speaks Russian (the document has ru and en; review 2026-10-25). */
    private val termsEnglish get()=resources.configuration.locales[0].language!="ru"
    private fun notice(value:String){com.skammessenger.chats.AppNotice.show(this,WalletWords.shown(this,value),long=true)}
    private fun clearSecret(){secret?.close();secret=null;wipeShownWords()}
    /** The phrase screens' secret arrays - shown labels and word indices - wiped when the
     * screen changes or the secret is cleared (the labels are shown from these arrays, never from Strings). */
    private val shownWords=ArrayList<CharArray>();private val shownIndices=ArrayList<IntArray>()
    private fun wipeShownWords(){shownWords.forEach{it.fill('\u0000')};shownWords.clear();shownIndices.forEach{it.fill(0)};shownIndices.clear()}
    private fun shownIndices(recovery:WalletRecovery)=WalletNativeCore.wordIndices(recovery).also{shownIndices+=it}
    private fun wordLabel(position:Int,index:Int):CharArray {
        val number=(position+1).toString()+". ";val word=WalletBip39.word(index)
        return CharArray(number.length+word.length).also{number.toCharArray(it,0);word.toCharArray(it,number.length);shownWords+=it}
    }
    private fun words(){
        val recovery=secret?:return closedV2()
        screen(getString(R.string.wa_wallet_recovery_phrase),"words");val list=shownIndices(recovery);text(getString(R.string.wa_write_down_these_words,list.size),24f)
        text(getString(R.string.wa_order_matters_these_words))
        for(indices in list.indices.chunked(3)){
            val row=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
            for(i in indices)row.addView(TextView(this).apply{val label=wordLabel(i,list[i]);setText(label,0,label.size);textSize=if(tone)17f else 15f;if(tone)typeface=ui.bodyFont;setTextColor(ink);setPadding(dp(3),dp(12),dp(3),dp(12));isSaveEnabled=false},LinearLayout.LayoutParams(0,-2,1f))
            body.addView(row)
        }
        // «Далее» to the check; «Отменить» back to the wallet's settings - never out of the wallet (which
        // came back to the chats and asked the PIN again).
        button(getString(if(!createdV2)R.string.wa_phrase_next else R.string.wa_i_ve_written_it)){verifyWords()}
        button(if(createdV2)getString(R.string.wa_write_down_later) else getString(R.string.wa_phrase_cancel)){clearSecret();if(createdV2)finishCreated() else settingsV2()}
    }
    private fun verifyWords(){
        val recovery=secret?:return closedV2()
        screen(getString(R.string.wa_phrase_check),"verify");val list=shownIndices(recovery)
        val rng=SecureRandom();val indexes=list.indices.toMutableList()
        for(i in indexes.lastIndex downTo 1){val j=rng.nextInt(i+1);val x=indexes[i];indexes[i]=indexes[j];indexes[j]=x}
        val selected=indexes.take(4).sorted()
        // The same check as the messenger's phrase (NativeIdentityBackupScreen.plainCheck) instead of typing:
        // per asked number its word, another word of this phrase and a dictionary word, picked by a tap; compared by index.
        text(getString(R.string.entry2_check_t),24f);text(getString(R.string.entry2_check_s))
        val others=indexes.drop(4).map{list[it]}.distinct()
        val solved=HashSet<Int>()
        val err=ui.text("",15f).apply{setTextColor(ui.danger);isSaveEnabled=false}
        lateinit var confirm:Button
        fun chip(fill:Int)=android.graphics.drawable.GradientDrawable().apply{setColor(fill);cornerRadius=dp(12).toFloat()}
        selected.forEachIndexed{k,pos->
            val right=list[pos]
            val own=others.filter{it!=right}.let{o->o.getOrElse(k){o.firstOrNull()?:right}}
            var other:Int;do{other=rng.nextInt(WalletBip39Words.LIST.size)}while(other in list||other==own)
            val choices=listOf(right,own,other).distinct().shuffled(rng)
            val row=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER_VERTICAL
                background=ui.card(18);setPadding(dp(2),dp(8),dp(8),dp(8))}
            val num=ui.text("${pos+1}",17f,bold=true).apply{gravity=android.view.Gravity.CENTER;setTextColor(ui.muted)}
            row.addView(num,LinearLayout.LayoutParams(dp(42),-2))
            val chips=choices.map{w->ui.text(WalletBip39.word(w),15f,bold=true).apply{
                gravity=android.view.Gravity.CENTER;minHeight=dp(46);isClickable=true;isFocusable=true;maxLines=1;isSaveEnabled=false
                background=chip(ui.surface2);if(Build.VERSION.SDK_INT>=34)setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
                row.addView(this,LinearLayout.LayoutParams(0,-2,1f).apply{leftMargin=dp(7)})} to w}
            for((b,w) in chips)b.setOnClickListener{
                if(pos in solved)return@setOnClickListener
                if(w==right){
                    solved.add(pos);err.text="";num.setTextColor(ui.accent)
                    for((c,cw) in chips)if(cw==right){c.background=chip(ui.accent);c.setTextColor(ui.accentInk)}else c.alpha=.3f
                    confirm.isEnabled=solved.size>=selected.size;confirm.alpha=if(confirm.isEnabled)1f else .45f
                }else{
                    b.background=chip(ui.danger)
                    row.animate().translationX(dp(6).toFloat()).setDuration(60).withEndAction{row.animate().translationX(0f).setDuration(120).start()}.start()
                    err.text=getString(R.string.entry2_check_wrong,pos+1)
                    b.postDelayed({if(pos !in solved)b.background=chip(ui.surface2)},900)
                }
            }
            body.addView(row,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(9)})
        }
        body.addView(err,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(4)})
        confirm=button(getString(R.string.wa_confirm_backup)){
            if(solved.size<selected.size)return@button
            // The phrase is now written down - the page keeps that in the account and reopens the wallet.
            clearSecret();phraseSavedNow=true;notice(getString(R.string.wa_wallet_recovery_phrase_verified));finishCreated()
        }
        confirm.isEnabled=false;confirm.alpha=.45f
        button(getString(R.string.wa_view_the_phrase_again)){words()}
    }
    private fun <T> job(task:()->T,success:(T)->Unit,error:(Exception)->Unit={notice(it.message?:getString(R.string.wa_request_error))}){
        val current=generation
        worker.execute{try{val result=task();runOnUiThread{if(current==generation&&resumed&&!isFinishing)success(result) else (result as? AutoCloseable)?.close()}}catch(e:Exception){runOnUiThread{if(current==generation&&resumed&&!isFinishing)error(e)}}}
    }
    private fun home(){
        // A visit opened by the two arrows (after the SKAM PIN) starts on the wallets' page.
        if(catalogueAtOpen){catalogueAtOpen=false;if(intent.getBooleanExtra("walletCatalogue",false)&&accounts!=null)return openV2CatalogueWhenShown()}
        val a=accounts?:return closedV2()
        if(giftAction=="catalog"){setResult(RESULT_OK);finish();return}
        if(giftAction=="profile")return giftSettings()
        if(giftAction=="send")return chooseGift()
        val walletName=catalogueData?.let{catalogueEntries(it).firstOrNull{e->e.id==walletId}?.label}?:getString(R.string.wa_account_wallet)
        // A further SKAM wallet of the phrase shows its own name in the header (the account's own: «Кошелёк»).
        screen(if(walletId!="native")walletName else getString(R.string.wa_wallet),"home")
        newCatalogueFrame() // The page's frame: onResume reads the wallets' names through it.
        // design/integration/05: the eye hides every sum on this screen; its state and «Прятать суммы при входе» are kept in the
        // wallet's public preferences (worker only).
        val dashboard=ui.dashboard({chooseAsset(false)},{chooseAsset(true)},select={selectedAsset=it;assetDetails()},
            eye={hidden->job({WalletPublicPreferences(this).setAmountsHidden(hidden,a.ethereum)},{},{})})
        body.addView(dashboard.root)
        job({WalletPublicPreferences(this).amountsView(a.ethereum)},{view->ui.setHidden(dashboard,view.hideOnEntry||view.hidden)},{})
        val session=WalletBalanceSession.forVisit(a)
        val swipe=refreshLayout!!
        fun render(state:WalletBalanceState){
            balances.clear();balances.putAll(state.balances.mapValues{it.value.amount});prices=state.quotes
            ui.renderBalances(dashboard,state)
            if(!state.loading)swipe.isRefreshing=false
        }
        stopBalanceObserver=session.observe(::render)
        // The Tron Nile test coins, for trying transfers and shared pots without real money; not in the Play
        // build.
        if(com.skammessenger.Store.testnet(this))button(getString(R.string.wa_test_coins_nile)){testCoins()}
        swipe.setOnRefreshListener{session.refresh(true)}
        androidx.core.view.ViewCompat.addAccessibilityAction(swipe,getString(R.string.wa_refresh_balances)){_,_->swipe.isRefreshing=true;session.refresh(true);true}
        session.refresh()
    }
    /** The Tron Nile test coins (TEST_TRX, TEST_USDT_TRON): what they are, where to get them, each one's balance. */
    private fun testCoins(){
        val a=accounts?:return closedV2()
        screen(getString(R.string.wa_test_coins_nile),"test-coins")
        for(asset in listOf(WalletAsset.TEST_TRX,WalletAsset.TEST_USDT_TRON)){
            val row=ui.assetRow(asset.title,asset.network,asset.logo){selectedAsset=asset;assetDetails()}
            row.amount.text=balances[asset]?.let(asset::amount)?:asset.symbol
            body.addView(row.view,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(8)})
            job({WalletPortfolio.balance(asset,a)},{balances[asset]=it;row.amount.text=asset.amount(it)},{})
        }
        text(getString(R.string.wa_test_coins_faucet),13f).setTextIsSelectable(true)
    }
    private fun chooseAsset(sending:Boolean){
        screen(if(sending)getString(R.string.wa_send) else getString(R.string.wa_receive),"choose")
        if(!sending){
            // design/integration/05: one row a coin; a coin of several networks chooses its network on the receive screen.
            text(getString(R.string.wa_choose_a_coin),20f)
            val list=chooserList()
            for(coin in WalletBalancePresentation.coins(WalletBalanceState(balances.mapValues{WalletBalanceValue(it.value,0L)}))){
                val first=coin.assets.first()
                val row=ui.assetRow(coin.title,(listOfNotNull(coin.subtitle)+coin.chips).joinToString(" · "),coin.logo){selectedAsset=first;receiveAsset(first)}
                chooserRow(list,row,coin.amount)
            }
            return
        }
        text(getString(R.string.wa_choose_a_coin_and),20f)
        val list=chooserList()
        for(asset in WalletAsset.main){
            val row=ui.assetRow(asset.title,"",asset.logo){selectedAsset=asset;if(sending)sendSelected()else receiveAsset(asset)}
            chooserRow(list,row,balances[asset]?.let(asset::amount))
        }
    }
    /** The coins to choose as one list in one card, as on the wallet's home (wallet audit 2026-11-03: a card each, a
     * meaningless «—» at the end of each row and «BTC» twice while the balance was unknown). */
    private fun chooserList()=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;background=ui.card(16)}.also{
        body.addView(it,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(8)}) }
    private fun chooserRow(list:LinearLayout,row:WalletUi.AssetRow,amount:String?){
        if(list.childCount>0)list.addView(View(this).apply{setBackgroundColor(ui.line)},LinearLayout.LayoutParams(-1,1).apply{marginStart=dp(52)})
        row.view.background=ui.pressable(16,Color.TRANSPARENT);row.value.visibility=View.GONE
        if(amount!=null)row.amount.text=amount else row.amount.visibility=View.GONE
        list.addView(row.view,LinearLayout.LayoutParams(-1,-2))
    }
    private fun assetDetails(){
        val a=accounts?:return closedV2();val asset=selectedAsset
        screen(asset.title,"asset");text(asset.network,16f)
        val balance=text(balances[asset]?.let(asset::amount)?:getString(R.string.wa_loading),30f)
        job({WalletPortfolio.balance(asset,a)},{balances[asset]=it;balance.text=asset.amount(it)},{balance.text=getString(R.string.wa_balance_unavailable)})
        button(getString(R.string.wh_receive_asset,asset.symbol)){receiveAsset(asset)}
        button(getString(R.string.wh_send_asset,asset.symbol)){sendSelected()}
        asset.evm?.let {evm->button(getString(R.string.wa_outgoing_transactions)){history(evm.network)}}
        if(asset==WalletAsset.BTC)button(getString(R.string.wa_outgoing_transactions)){bitcoinHistory()}
        if(asset in setOf(WalletAsset.USDT_TRON,WalletAsset.TRX))button(getString(R.string.wa_outgoing_transactions)){tronHistory()}
    }
    private fun sendSelected(){
        val evm=selectedAsset.evm
        if(evm!=null)send(evm) else if(selectedAsset==WalletAsset.BTC)sendBitcoin() else sendTron()
    }
    private fun receiveAsset(asset:WalletAsset){
        val a=accounts?:return closedV2()
        if(asset!=WalletAsset.BTC){receive(asset,asset.address(a));return}
        screen(getString(R.string.wa_receive_bitcoin),"receive-loading");text(getString(R.string.wa_checking_the_next_address))
        job({WalletPortfolio.bitcoin(a.bitcoinPublic).receive},{receive(WalletAsset.BTC,it)},{text(getString(R.string.wa_couldn_t_check_addresses));button(getString(R.string.wa_retry)){receiveAsset(asset)}})
    }

    private fun send(asset:WalletEvmAsset=selectedAsset.evm?:WalletEvmAsset.ETH){
        val a=accounts?:return closedV2()
        // v2: the journal is a request to SKAM's main process, made on the worker.
        job({evmEntries(asset.network)},{rows->if(rows.any{it.status in setOf("unknown","submitted")}){notice(getString(R.string.wa_check_the_unfinished_transaction));history(asset.network)}else sendForm(asset,a)},{notice(it.message?:getString(R.string.wa_transaction_log_unavailable))})
    }
    private fun sendForm(asset:WalletEvmAsset,a:WalletNativeCore.PublicAccounts){
        screen(getString(R.string.wh_send_asset,asset.symbol),"send");text(asset.network.label+if(asset.isToken)" · ERC-20" else "",24f)
        val address=field(getString(R.string.wa_recipient_address_0x))
        val amount=field(getString(R.string.wa_amount_in,asset.symbol)).apply{inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL}
        lateinit var next:Button
        next=button(getString(R.string.wa_review_transfer)){
            try{
                val to=WalletEthereum.address(address.text.toString());val value=WalletAmount.parseTransfer(amount.text.toString().trim().replace(',','.'),asset.decimals)
                next.isEnabled=false
                job({WalletEvmClient.forNetwork(asset.network).prepare(a.ethereum,to,value,SystemClock.elapsedRealtime(),asset,requireFunds=false)},{review(it)},{next.isEnabled=true;notice(it.message?:getString(R.string.wa_couldn_t_calculate_the_2))})
            }catch(_:Exception){notice(getString(R.string.wa_check_the_address_and))}
        }
    }
    private fun review(draft:WalletEvmDraft,baseline:WalletEvmDraft=draft){
        reviewBusy=false
        screen(if(giftAction=="send")getString(R.string.wa_gift_preview)else getString(R.string.wa_transfer_review),"review");text(draft.asset.network.label,18f)
        if(draft.asset.isToken)text(draft.asset.label,18f)
        paymentSummary(draft.amount,draft.asset.decimals,draft.asset.symbol,draft.maximumFee,18,"ETH",!draft.asset.isToken,getString(R.string.wa_max_network_fee))
        text(getString(R.string.wa_network_is,draft.asset.network.label),14f)
        text(getString(R.string.wa_recipient),12f);text(grouped(draft.to),15f).typeface=Typeface.MONOSPACE
        WalletPaymentUi(ui,body).evm(draft,baseline){updated->if(!reviewBusy){draft.requireCurrent(SystemClock.elapsedRealtime());review(updated,baseline)}}
        if(WalletFeePolicy.highEthereum(draft.amount,draft.maximumFee,draft.asset.isToken))text(getString(R.string.wa_high_fee_check_the),16f)
        draft.asset.contract?.let{text(getString(R.string.wa_contract_is,it),12f)}
        text(getString(R.string.wa_the_transfer_can_t),14f)
        if(draft.fundingGap.signum()>0)text(getString(R.string.wa_short_eth,WalletAmount.format(draft.fundingGap,18)),14f)
        lateinit var confirm:Button
        confirm=button(getString(R.string.wa_confirm_and_send)){
            if(reviewBusy)return@button
            reviewBusy=true;confirm.isEnabled=false
            job({WalletEvmClient.forNetwork(draft.asset.network).recheck(draft,SystemClock.elapsedRealtime());authorizeGift(draft.to,draft.amount)},{
                operateV2(getString(R.string.wa_confirm_transfer_of,draft.asset.symbol),{recovery,progress->
                    val signed=WalletEvmSigner.sign(recovery,draft,SystemClock.elapsedRealtime())
                    keepGiftV2(signed.hash,draft.to,draft.amount)
                    val entry=v2Boxes.evmAdd(signed,draft);progress.committed=entry.hash
                    broadcastEvm(entry);entry.hash
                }){reviewBusy=false;confirm.isEnabled=true}
            },{reviewBusy=false;confirm.isEnabled=true;notice(it.message?:getString(R.string.wa_review_the_transfer_again))})
        }
        confirm.isEnabled=draft.fundingGap.signum()==0
        confirm.alpha=if(confirm.isEnabled)1f else .45f
        button(getString(R.string.wa_edit_transfer)){if(reviewBusy)return@button;if(giftAction=="send")giftForm() else send(draft.asset)}
    }
    private fun submit(entry:WalletOutbox.Entry){
        screen(getString(R.string.wa_sending_transfer),"sending");text(getString(R.string.wa_transaction_saved),24f)
        text(getString(R.string.wa_sending_on,entry.asset.network.label))
        text(entry.hash,14f).typeface=Typeface.MONOSPACE
        job({broadcastEvm(entry)},{history(entry.asset.network)},{
            notice(getString(R.string.wa_no_response_from_the))
            history(entry.asset.network)
        })
    }
    private fun history(network:WalletEvmNetwork=selectedAsset.evm?.network?:WalletEvmNetwork.ETHEREUM){
        if(giftSent())return
        screen(getString(R.string.wa_outgoing_transactions),"history");text(network.label,24f)
        val loading=text(getString(R.string.wa_loading_transactions));job({evmEntries(network)},{loading.visibility=View.GONE;historyRows(network,it.asReversed())},{loading.text=getString(R.string.wa_couldn_t_read_the_2)})
    }
    private fun historyRows(network:WalletEvmNetwork,entries:List<WalletOutbox.Entry>){
        if(entries.isEmpty())text(getString(R.string.wa_no_transfers_yet))
        for(entry in entries){
            text(entry.asset.amount(java.math.BigInteger(entry.amount)),22f)
            text(getString(R.string.wa_recipient_is,entry.to),14f)
            text(when(entry.status){"confirmed"->getString(R.string.wa_included_in_a_block);"reverted"->getString(R.string.wa_failed_on_execution_fee);"dropped"->getString(R.string.wa_didn_t_reach_the);"submitted"->getString(R.string.wa_sent_to_the_node);else->getString(R.string.wa_status_unknown)})
            text(entry.hash,12f).apply{typeface=Typeface.MONOSPACE;setTextIsSelectable(true)}
            button(getString(R.string.wa_check_status)){
                job({val status=WalletEvmClient.forNetwork(network).statusOf(entry.hash,entry.from,java.math.BigInteger(entry.nonce));if(status!="unknown")evmUpdate(network,entry.hash,status);status},{if(it=="unknown")notice(getString(R.string.wa_the_node_doesn_t));history(network)})
            }
            if(entry.status in setOf("unknown","submitted"))button(getString(R.string.wa_resend_this_transaction)){
                // Re-broadcast exactly the persisted signature. Never re-sign or allocate a nonce here.
                submit(entry)
            }
        }
    }
    private fun sendBitcoin(){
        val a=accounts?:return closedV2()
        job({bitcoinEntries()},{rows->if(rows.any{it.status in setOf("unknown","submitted")}){notice(getString(R.string.wa_check_the_unfinished_bitcoin));bitcoinHistory()}else sendBitcoinForm(a)},{notice(it.message?:getString(R.string.wa_log_unavailable))})
    }
    private fun sendBitcoinForm(a:WalletNativeCore.PublicAccounts){
        screen(getString(R.string.wa_send_btc),"send");text("Bitcoin",24f)
        val address=field(getString(R.string.wa_recipient_address_bc1_1))
        val amount=field(getString(R.string.wa_amount_in_btc)).apply{inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL}
        lateinit var next:Button
        next=button(getString(R.string.wa_review_transfer)){
            try{
                val to=WalletBitcoinKeys.recipient(address.text.toString());val value=WalletAmount.parseTransfer(amount.text.toString().trim().replace(',','.'),8)
                next.isEnabled=false
                job({WalletBitcoinClient().prepare(a.bitcoinPublic,to,value,SystemClock.elapsedRealtime())},{reviewBitcoin(it)},{next.isEnabled=true;notice(it.message?:getString(R.string.wa_couldn_t_calculate_the_2))})
            }catch(_:Exception){notice(getString(R.string.wa_check_the_bitcoin_mainnet))}
        }
    }
    private fun reviewBitcoin(draft:WalletBitcoinDraft,baseline:WalletBitcoinDraft=draft){
        reviewBusy=false
        screen(if(giftAction=="send")getString(R.string.wa_gift_preview)else getString(R.string.wa_transfer_review),"review");text("Bitcoin",18f)
        paymentSummary(java.math.BigInteger.valueOf(draft.amount),8,"BTC",java.math.BigInteger.valueOf(draft.fee),8,"BTC",true,getString(R.string.wa_network_fee))
        text(getString(R.string.wa_network_bitcoin),14f)
        text(getString(R.string.wa_recipient),12f);text(grouped(draft.to),15f).typeface=Typeface.MONOSPACE
        WalletPaymentUi(ui,body).bitcoin(draft,baseline){rate->if(!reviewBusy){
            reviewBusy=true
            job({WalletBitcoinClient().reprice(baseline,rate,SystemClock.elapsedRealtime())},{reviewBitcoin(it,baseline)},{reviewBusy=false;notice(it.message?:getString(R.string.wa_couldn_t_recalculate_the))})
        }}
        if(WalletFeePolicy.highBitcoin(draft.amount,draft.fee))text(getString(R.string.wa_high_fee_over_5),16f)
        text(getString(R.string.wa_change_back,draft.change),14f)
        text(getString(R.string.wa_once_the_network_confirms),14f)
        lateinit var confirm:Button
        confirm=button(getString(R.string.wa_confirm_and_send)){
            if(reviewBusy)return@button
            reviewBusy=true;confirm.isEnabled=false
            job({WalletBitcoinClient().recheck(draft,SystemClock.elapsedRealtime());authorizeGift(draft.to,java.math.BigInteger.valueOf(draft.amount))},{
                operateV2(getString(R.string.wa_confirm_sending_btc),{recovery,progress->
                    val signed=WalletBitcoinSigner.sign(recovery,draft,SystemClock.elapsedRealtime())
                    keepGiftV2(signed.hash,draft.to,java.math.BigInteger.valueOf(draft.amount))
                    val entry=v2Boxes.bitcoinAdd(signed,draft);progress.committed=entry.signed.hash
                    broadcastBitcoin(entry);entry.signed.hash
                }){reviewBusy=false;confirm.isEnabled=true}
            },{reviewBusy=false;confirm.isEnabled=true;notice(it.message?:getString(R.string.wa_check_the_transfer_again))})
        }
        button(getString(R.string.wa_edit_transfer)){if(reviewBusy)return@button;if(giftAction=="send")giftForm() else sendBitcoin()}
    }
    private fun submitBitcoin(entry:WalletBitcoinOutbox.Entry){
        screen(getString(R.string.wa_sending_transfer),"sending");text(getString(R.string.wa_transaction_saved),24f);text(getString(R.string.wa_sending_to_bitcoin));text(entry.signed.hash,12f)
        job({broadcastBitcoin(entry)},{bitcoinHistory()},{notice(getString(R.string.wa_no_response_from_the_2));bitcoinHistory()})
    }
    private fun bitcoinHistory(){
        if(giftSent())return
        screen(getString(R.string.wa_outgoing_transactions),"history");text("Bitcoin",24f)
        val loading=text(getString(R.string.wa_loading_transactions));job({bitcoinEntries()},{loading.visibility=View.GONE;bitcoinRows(it.asReversed())},{loading.text=getString(R.string.wa_log_unavailable_new_transfers)})
    }
    private fun bitcoinRows(rows:List<WalletBitcoinOutbox.Entry>){
        if(rows.isEmpty())text(getString(R.string.wa_no_transfers_yet))
        for(entry in rows){
            text(WalletAmount.format(java.math.BigInteger(entry.amount),8)+" BTC",22f);text(getString(R.string.wa_recipient_is,entry.to),14f)
            text(when(entry.status){"confirmed"->getString(R.string.wa_included_in_a_block);"submitted"->getString(R.string.wa_sent_to_the_node);else->getString(R.string.wa_status_unknown)})
            text(entry.signed.hash,12f).apply{typeface=Typeface.MONOSPACE;setTextIsSelectable(true)}
            button(getString(R.string.wa_check_status)){job({val status=WalletBitcoinClient().status(entry.signed.hash);bitcoinUpdate(entry.signed.hash,status)},{bitcoinHistory()},{notice(getString(R.string.wa_the_node_hasn_t))})}
            if(entry.status in setOf("unknown","submitted"))button(getString(R.string.wa_resend_this_transaction)){submitBitcoin(entry)}
        }
    }
    private fun sendTron(){
        val a=accounts?:return closedV2();val token=selectedAsset==WalletAsset.USDT_TRON||selectedAsset==WalletAsset.TEST_USDT_TRON
        if(selectedAsset.nile)return sendTronForm(a,token,nile=true)
        job({tronEntries()},{rows->if(rows.any{it.status in setOf("unknown","submitted")}){notice(getString(R.string.wa_check_the_unfinished_tron_2));tronHistory()}else sendTronForm(a,token)},{notice(it.message?:getString(R.string.wa_log_unavailable))})
    }
    private fun sendTronForm(a:WalletNativeCore.PublicAccounts,token:Boolean,nile:Boolean=false){
        val coin=(if(nile)"t" else "")+(if(token)"USDT" else "TRX")
        screen(getString(R.string.wh_send_asset,coin),"send")
        text(if(nile)"Tron Nile · "+getString(R.string.wa_test_network) else if(token)"Tron · TRC-20" else "Tron",24f)
        val address=field(getString(R.string.wa_recipient_address_t));val amount=field(getString(R.string.wa_amount_in,coin)).apply{inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL}
        lateinit var next:Button
        next=button(getString(R.string.wa_review_transfer)){
            try{
                val to=WalletTronAddress.canonical(address.text.toString());val value=WalletAmount.parseTransfer(amount.text.toString().trim().replace(',','.'),6)
                next.isEnabled=false
                job({tronClient(nile).prepare(a.tron,to,value,token,SystemClock.elapsedRealtime(),requireFunds=false)},{if(nile)reviewNileTron(it) else reviewTron(it)},{next.isEnabled=true;notice(it.message?:getString(R.string.wa_couldn_t_calculate_the_2))})
            }catch(_:Exception){notice(getString(R.string.wa_check_the_tron_address))}
        }
    }
    /** A Tron client of the main network, or of the Nile testnet for its test coins. */
    private fun tronClient(nile:Boolean)=if(nile)WalletTronClient.of(WalletTronNet.NILE) else WalletTronClient()
    /** The review of a Tron Nile test transfer (TEST_TRX, TEST_USDT_TRON). The same confirmation and signer as
     * reviewTron, then the signed transfer goes straight to Nile - never the real journal, its history or its resends; the real
     * transfers' reviewTron stays as it was. */
    private fun reviewNileTron(draft:WalletTronDraft){
        reviewBusy=false
        require(draft.usdt==WalletTronNet.NILE.usdt)
        screen(getString(R.string.wa_transfer_review),"review")
        text(if(draft.token)"tUSDT · Tron Nile" else "tTRX · Tron Nile",18f)
        paymentSummary(draft.amount,6,if(draft.token)"tUSDT" else "tTRX",draft.fee,6,"tTRX",!draft.token,getString(R.string.wa_fee_estimate_including_resources))
        text(getString(R.string.wa_network_tron_nile),14f)
        text(getString(R.string.wa_recipient),12f);text(grouped(draft.to),15f).typeface=Typeface.MONOSPACE
        text(getString(R.string.wa_energy_limit,WalletAmount.format(java.math.BigInteger.valueOf(draft.energyLimit),6)),14f)
        if(draft.token)text(getString(R.string.wa_contract_is,draft.usdt),12f)
        if(draft.fundingGap.signum()>0)text(getString(R.string.wa_short_trx,WalletAmount.format(draft.fundingGap,6)),14f)
        lateinit var confirm:Button
        confirm=button(getString(R.string.wa_confirm_and_send)){
            if(reviewBusy)return@button
            reviewBusy=true;confirm.isEnabled=false
            job({tronClient(true).recheck(draft,SystemClock.elapsedRealtime())},{
                operateV2(getString(R.string.wa_confirm_tron_transfer),{recovery,progress->
                    val signed=WalletTronSigner.sign(recovery,draft,SystemClock.elapsedRealtime())
                    progress.committed=signed.hash;tronClient(true).broadcast(signed);signed.hash
                }){reviewBusy=false;confirm.isEnabled=true}
            },{reviewBusy=false;confirm.isEnabled=true;notice(it.message?:getString(R.string.wa_check_the_transfer_again))})
        }
        confirm.isEnabled=draft.fundingGap.signum()==0
        confirm.alpha=if(confirm.isEnabled)1f else .45f
        button(getString(R.string.wa_edit_transfer)){if(reviewBusy)return@button;sendTron()}
    }
    private fun reviewTron(draft:WalletTronDraft){
        reviewBusy=false
        screen(if(giftAction=="send")getString(R.string.wa_gift_preview)else getString(R.string.wa_transfer_review),"review");text(if(draft.token)"USDT · Tron TRC-20" else "TRX · Tron",18f)
        paymentSummary(draft.amount,6,if(draft.token)"USDT"else"TRX",draft.fee,6,"TRX",!draft.token,getString(R.string.wa_fee_estimate_including_resources))
        text(if(draft.token)getString(R.string.wa_network_tron_trc_20) else getString(R.string.wa_network_tron),14f)
        text(getString(R.string.wa_recipient),12f);text(grouped(draft.to),15f).typeface=Typeface.MONOSPACE
        text(getString(R.string.wa_energy_limit,WalletAmount.format(java.math.BigInteger.valueOf(draft.energyLimit),6)),14f)
        if(draft.token)text(getString(R.string.wa_contract_is,WalletPortfolio.TRON_USDT),12f)
        if(draft.fundingGap.signum()>0)text(getString(R.string.wa_short_trx,WalletAmount.format(draft.fundingGap,6)),14f)
        lateinit var confirm:Button
        confirm=button(getString(R.string.wa_confirm_and_send)){
            if(reviewBusy)return@button
            reviewBusy=true;confirm.isEnabled=false
            job({WalletTronClient().recheck(draft,SystemClock.elapsedRealtime());authorizeGift(draft.to,draft.amount)},{
                operateV2(getString(R.string.wa_confirm_tron_transfer),{recovery,progress->
                    val signed=WalletTronSigner.sign(recovery,draft,SystemClock.elapsedRealtime())
                    keepGiftV2(signed.hash,draft.to,draft.amount)
                    val entry=v2Boxes.tronAdd(signed,draft);progress.committed=entry.signed.hash
                    broadcastTron(entry);entry.signed.hash
                }){reviewBusy=false;confirm.isEnabled=true}
            },{reviewBusy=false;confirm.isEnabled=true;notice(it.message?:getString(R.string.wa_check_the_transfer_again))})
        }
        confirm.isEnabled=draft.fundingGap.signum()==0
        confirm.alpha=if(confirm.isEnabled)1f else .45f
        button(getString(R.string.wa_edit_transfer)){if(reviewBusy)return@button;if(giftAction=="send")giftForm() else sendTron()}
    }
    private fun submitTron(entry:WalletTronOutbox.Entry){
        screen(getString(R.string.wa_sending_transfer),"sending");text(getString(R.string.wa_transaction_saved),24f);text(getString(R.string.wa_sending_to_tron));text(entry.signed.hash,12f)
        job({broadcastTron(entry)},{tronHistory()},{notice(getString(R.string.wa_no_response_from_the_2));tronHistory()})
    }
    private fun tronHistory(){
        if(giftSent())return
        screen(getString(R.string.wa_outgoing_transactions),"history");text("Tron",24f)
        val loading=text(getString(R.string.wa_loading_transactions));job({tronEntries()},{loading.visibility=View.GONE;tronRows(it.asReversed())},{loading.text=getString(R.string.wa_log_unavailable_new_transfers)})
    }
    private fun tronRows(rows:List<WalletTronOutbox.Entry>){
        if(rows.isEmpty())text(getString(R.string.wa_no_transfers_yet))
        for(entry in rows){
            text(WalletAmount.format(java.math.BigInteger(entry.amount),6)+if(entry.token)" USDT" else " TRX",22f)
            text(getString(R.string.wa_recipient_is,entry.to),14f)
            text(when(entry.status){"confirmed"->getString(R.string.wa_included_in_a_block);"reverted"->getString(R.string.wa_execution_error_a_fee);"submitted"->getString(R.string.wa_sent_to_the_node);"expired"->getString(R.string.wa_transaction_expired_it_never);else->getString(R.string.wa_status_unknown)})
            text(entry.signed.hash,12f).apply{typeface=Typeface.MONOSPACE;setTextIsSelectable(true)}
            button(getString(R.string.wa_check_status)){job({val status=WalletTronClient().status(entry.signed.hash,entry.signed.expiration());if(status!="unknown")tronUpdate(entry.signed.hash,status);status},{if(it=="unknown")notice(getString(R.string.wa_the_node_doesn_t));tronHistory()})}
            if(entry.status in setOf("unknown","submitted"))button(getString(R.string.wa_resend_this_transaction)){submitTron(entry)}
        }
    }
    /** A secret field's characters straight into an array the caller wipes - no String. */
    private fun secretChars(field:EditText):CharArray {
        val e=field.text;val chars=CharArray(e.length);android.text.TextUtils.getChars(e,0,e.length,chars,0);return chars
    }
    /** The field's own buffer overwritten in place before it is cleared (clear() alone leaves the characters in the freed
     * part of the buffer). What the keyboard or EditText keep elsewhere is beyond this. */
    private fun wipeField(field:EditText){
        val e=field.text
        if(e.isNotEmpty())runCatching{e.replace(0,e.length,java.nio.CharBuffer.wrap(CharArray(e.length)))}
        e.clear()
    }
    private fun receive(asset:WalletAsset,address:String){
        screen(getString(R.string.wa_receive),"receive")
        // design/integration/05: a coin of several networks (Tether) switches its network here; each network's own address.
        val networks=WalletBalancePresentation.coins(WalletBalanceState()).firstOrNull{asset in it.assets}?.networks?:emptyList()
        body.addView(ui.receiveCoin(asset,address,networks,{other->selectedAsset=other;receiveAsset(other)},
            {getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(asset.network,address));notice(getString(R.string.wa_address_copied))},
            {startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                .putExtra(android.content.Intent.EXTRA_TEXT,address),getString(R.string.wa_share_address)))}))
    }


    /** Existing catalogue screens kept in this Activity: leaving the Activity would
     * correctly revoke this foreground lease. All metadata stays on its own channel. */
    private fun newCatalogueFrame():CatalogueFrame? {
        val source=v2?:return null
        return CatalogueFrame(source,generation,body).also{catalogueFrame=it}
    }
    private fun catalogueCurrent(frame:CatalogueFrame)=catalogueFrame===frame&&v2===frame.source&&
        generation==frame.revision&&body===frame.root&&frame.root.isAttachedToWindow&&resumed&&
        !isFinishing&&!isDestroyed&&frame.source.available()
    private fun catalogueRequest(frame:CatalogueFrame,request:JSONObject,done:(JSONObject)->Unit) {
        if(!catalogueCurrent(frame)||cataloguePending?.first===frame)return
        val ticket=frame.lifetime.capture();if(!ticket.current())return
        val token=Any();cataloguePending=frame to token
        frame.source.catalogue(request,ticket){result->
            if(cataloguePending?.second===token)cataloguePending=null
            if(!catalogueCurrent(frame)||!ticket.current())return@catalogue
            result.fold({data->catalogueData=data;done(data)},{
                if(!frame.source.isOpen())closedV2()
                else if(it is WalletCatalog.RequestRefusal)notice(if(it.code==com.skammessenger.history.VaultError.FULL)
                    getString(R.string.wa_the_list_already_has)
                    else getString(R.string.wa_the_wallet_list_has))
                else notice(getString(R.string.wa_couldn_t_read_or))
            })
        }
    }
    private fun catalogueEntries(data:JSONObject):List<WalletCatalog.Entry> {
        val rows=data.getJSONArray("entries")
        return (0 until rows.length()).map {i->val r=rows.getJSONObject(i);val a=r.getJSONObject("addresses")
            // The account's own wallet keeps its stored name «Мой кошелёк» in the list's data; shown, it is in the reader's language
            // unless the person renamed it (emulator 2026-11-03: an English screen showed «Мой кошелёк»).
            WalletCatalog.Entry(r.getString("id"),if(r.getString("id")=="native"&&!r.has("customLabel"))getString(R.string.wa_my_wallet) else r.optString("customLabel",r.getString("label")),r.getString("platform"),
                a.keys().asSequence().associate{WalletAsset.valueOf(it) to a.getString(it)},r.optString("topic").takeIf{it.isNotEmpty()},r.optBoolean("manual"))}
    }
    /** The wallets' page of a visit the two arrows opened, once this window is on screen. home() runs from onCreate, before
     * the visit's policy counts a started window, so asking the visit then always said «Кошелёк закрыт» (emulator
     * 2026-11-03: ⇄, the SKAM PIN, then «Wallet closed» every time). The visit's own checks are unchanged: a visit that
     * really ended still says so once the window is up. */
    private fun openV2CatalogueWhenShown() {
        if(lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) && window.decorView.isAttachedToWindow)return openV2Catalogue()
        screen(getString(R.string.wa_my_wallets),"wallet-catalog-loading");text(getString(R.string.wa_loading_wallets))
        // A pause between the resume and the window's attach drops the posted open (review 2026-11-03): Retry stays here.
        lateRetry(button(getString(R.string.wa_retry)){if(resumed && window.decorView.isAttachedToWindow)openV2Catalogue()})
        lifecycle.addObserver(object:androidx.lifecycle.LifecycleEventObserver {
            override fun onStateChanged(owner:androidx.lifecycle.LifecycleOwner,event:androidx.lifecycle.Lifecycle.Event) {
                when(event) {
                    // Posted: the window is attached only after the resume, and the page's request asks for both.
                    androidx.lifecycle.Lifecycle.Event.ON_RESUME -> { lifecycle.removeObserver(this)
                        window.decorView.post { if(!isFinishing && !isDestroyed && resumed)openV2Catalogue() } }
                    androidx.lifecycle.Lifecycle.Event.ON_DESTROY -> lifecycle.removeObserver(this)
                    else -> Unit
                }
            }
        })
    }
    /** «Повторить» under «Загружаем кошельки…» only when the loading lingers (emulators 2026-11-19: it flashed on every
     * opening of «Мои кошельки», which loads in a fraction of a second). */
    private fun lateRetry(b:View){b.visibility=View.GONE
        window.decorView.postDelayed({if(!isFinishing&&!isDestroyed&&b.isAttachedToWindow)b.visibility=View.VISIBLE},3_000)}
    private fun openV2Catalogue() {
        if(v2?.available()!=true)return closedV2()
        screen(getString(R.string.wa_my_wallets),"wallet-catalog-loading");text(getString(R.string.wa_loading_wallets))
        val frame=newCatalogueFrame()?:return
        lateRetry(button(getString(R.string.wa_retry)){if(catalogueCurrent(frame))openV2Catalogue()})
        catalogueRequest(frame,JSONObject().put("op","snapshot"),::renderV2Catalogue)
    }
    /** The two arrows lock the wallet; SKAM asks its PIN or fingerprint and reopens it on the wallets' page. */
    private fun switchWallet(){
        // The two arrows open «My wallets» in place while this visit is alive - the
        // list is the wallets' public metadata, no key - as the wallet selector does. Only a visit already gone (its lease
        // ended) still closes and is reopened with SKAM's PIN.
        if(v2?.available()==true){clearSecret();openV2Catalogue();return}
        WalletOpenGate.lock()
        clearSecret();accounts=null
        setResult(RESULT_OK,android.content.Intent().putExtra("walletSwitch",true));finish()
    }
    /** The wallets' page - the account's wallets as cards (the chosen one checked), the hidden ones folded
     * under «Скрытые кошельки», then adding. */
    private fun renderV2Catalogue(data:JSONObject) {
        screen(getString(R.string.wa_my_wallets),"wallet-catalog");val frame=newCatalogueFrame()?:return
        val entries=catalogueEntries(data);val selected=data.optString("selected").ifEmpty{"native"}
        val hidden=data.optJSONArray("hiddenIds")?.let{h->(0 until h.length()).map{h.getString(it)}.toSet()}?:emptySet()
        // A further SKAM wallet the last visit made: its row is written now, by this visit of the same account.
        // Once a visit: a refusal says so (the list stays as it is) and leaves the wallet for the next visit.
        if(!skamWriteTried)PendingSkam.peek(ownAccounts?.ethereum)?.let{(n,public)->
            skamWriteTried=true
            if(catalogueCurrent(frame)&&cataloguePending?.first!==frame){
                catalogueRequest(frame,JSONObject().put("op","putSkam").put("id","skam:$n").put("name",getString(R.string.wa_skam_wallet_n,n+1))
                    .put("public",NativeWalletPublicSchema.publicJson(public))){PendingSkam.done(n);renderV2Catalogue(it)}
                return}
        }
        // No «Нажмите на кошелёк…» line.
        fun row(e:WalletCatalog.Entry) {
            val caption=when{e.id=="native"->getString(R.string.wa_skam_this_account);e.id.startsWith("skam:")->getString(R.string.wa_skam_same_phrase)
                e.manual->getString(R.string.wa_view_only_of,e.platform);else->e.platform}
            body.addView(ui.walletCard(e.label,caption,selected==e.id,{
                if(catalogueCurrent(frame))catalogueRequest(frame,JSONObject().put("op","select").put("id",e.id)){
                    if(e.id=="native"){walletAccount=0;walletId="native";ownAccounts?.let{accounts=it};home()}
                    else if(e.id.startsWith("skam:"))openSkam(e.id)
                    else catalogueAddresses(e)
                }
            },{more->if(catalogueCurrent(frame))catalogueRowMenu(frame,e,more,e.id in hidden)}),LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(8)})
        }
        val native=entries.firstOrNull{it.id=="native"}
        // The account's own wallet that never was in the list (a new account: only removing it marks it hidden) goes there
        // at once, by the same restoreNative the button asks - not «Вернуть кошелёк SKAM» for a wallet nobody removed
        // (emulator 2026-11-03). Asked once a visit; a refusal leaves the button.
        if(native==null && !data.optBoolean("nativeHidden") && !nativeListed) { nativeListed=true
            catalogueRequest(frame,JSONObject().put("op","restoreNative"),::renderV2Catalogue) }
        if(native!=null)row(native)
        val shown=entries.filter{it.id!="native"&&it.id !in hidden};val folded=entries.filter{it.id!="native"&&it.id in hidden}
        for(e in shown)row(e)
        if(folded.isNotEmpty()){
            button(if(showHiddenWallets)getString(R.string.wa_collapse_hidden_wallets) else getString(R.string.wa_hidden_wallets,folded.size)){
                if(catalogueCurrent(frame)){showHiddenWallets=!showHiddenWallets;renderV2Catalogue(data)}
            }
            if(showHiddenWallets)for(e in folded)row(e)
        }
        if(native==null)body.addView(ui.text(getString(R.string.wa_add),14f,secondary=true).apply{setPadding(dp(4),dp(18),0,dp(2))})
        if(native==null)button(getString(R.string.wa_add_skam_wallet_back)){
            catalogueRequest(frame,JSONObject().put("op","restoreNative"),::renderV2Catalogue)
        }
        // Another SKAM wallet of the same phrase - the first free account 1..19 (one removed comes back as it was).
        if(native!=null)button(getString(R.string.wa_create_skam_wallet)){
            if(!catalogueCurrent(frame)||cataloguePending?.first===frame)return@button
            val used=entries.mapNotNull{e->runCatching{NativeWalletPublicSchema.skamAccount(e.id)}.getOrNull()}.toSet()
            val n=(1..WalletRecovery.MAX_ACCOUNT).firstOrNull{it !in used}?:return@button notice(getString(R.string.wa_the_list_already_has))
            createSkam(n)
        }
        // No «Add address manually» in the list (and no note about it below).
    }
    /** A further SKAM wallet [n]: the phone's confirmation, its addresses from the phrase's account n (checked against its own
     * keys, WalletNativeCore.AccountWallet.selfCheck), then - the visit ends with its one operation - SKAM opens «Мои кошельки»
     * again and that visit writes the row. */
    private fun createSkam(n:Int){
        val session=v2?:return closedV2()
        val owner=ownAccounts?.ethereum?:return closedV2()
        session.operate(getString(R.string.wa_new_skam_wallet),{recovery,_->recovery.forAccount(n).use{WalletNativeCore.accounts(it)}}){result,_->
            if(isFinishing||isDestroyed)return@operate
            val made=result.getOrNull()
            if(made==null){if(session.isOpen())notice(getString(R.string.wa_couldn_t_complete_the)) else closedV2();return@operate}
            synchronized(PendingSkam){PendingSkam.value=Triple(owner,n,made);PendingSkam.at=SystemClock.elapsedRealtime()}
            clearSecret();accounts=null
            setResult(RESULT_OK,android.content.Intent().putExtra("walletSwitch",true));finish()
        }
    }
    /** The further SKAM wallet [id] chosen in the list: its public accounts from the list's row, its account for signing. */
    private fun openSkam(id:String){
        val row=catalogueData?.optJSONArray("entries")?.let{r->(0 until r.length()).map{r.getJSONObject(it)}.firstOrNull{it.optString("id")==id}}
        val parsed=runCatching{NativeWalletPublicSchema.skamAccount(id) to NativeWalletPublicSchema.skamPublic(row!!.getJSONObject("public"))}.getOrNull()
        if(parsed==null){notice(getString(R.string.wa_couldn_t_read_or));return}
        walletAccount=parsed.first;walletId=id;accounts=parsed.second;home()
    }
    private fun catalogueRowMenu(frame:CatalogueFrame,e:WalletCatalog.Entry,anchor:View,hidden:Boolean=false) {
        if(cataloguePending?.first===frame||!anchor.isAttachedToWindow)return
        catalogueMenu?.dismiss()
        val content=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(4),dp(4),dp(4),dp(4))}
        val popup=PopupWindow(content,dp(200).coerceAtMost(resources.displayMetrics.widthPixels-dp(32)),-2,true)
        popup.setBackgroundDrawable(ui.card(16));popup.isOutsideTouchable=true;var used=false
        // A wallet could be hidden (folded under «Скрытые кошельки»). No «Hide» any more;
        // a wallet hidden before keeps «Show» to bring it back.
        val hide:Pair<String,()->Unit>?=if(e.id=="native"||!hidden)null else getString(R.string.wa_show) to {
            catalogueRequest(frame,JSONObject().put("op",if(hidden)"unhide" else "hide").put("id",e.id)){renderV2Catalogue(it);notice(if(hidden)getString(R.string.wa_wallet_is_back_in) else getString(R.string.wa_wallet_hidden))}
        }
        for((label,action)in listOfNotNull(getString(R.string.wa_rename) to {catalogueRename(e)},hide,getString(R.string.wa_remove) to {catalogueRemove(e)})) {
            // Plain menu rows in one card.
            content.addView(TextView(this).apply{
                text=label;textSize=16f;typeface=ui.bodyFont;setTextColor(if(label==getString(R.string.wa_remove))ui.danger else ink)
                gravity=android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL;minHeight=dp(48);setPadding(dp(16),dp(10),dp(16),dp(10))
                background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x22ffffff),null,
                    android.graphics.drawable.GradientDrawable().apply{cornerRadius=dp(12).toFloat();setColor(android.graphics.Color.WHITE)})
                setOnClickListener{
                    if(!used&&catalogueCurrent(frame)&&catalogueMenu===popup&&popup.isShowing&&anchor.isAttachedToWindow) {
                        used=true;popup.dismiss();action()
                    }
                }
            },LinearLayout.LayoutParams(-1,-2))
        }
        popup.setOnDismissListener{if(catalogueMenu===popup)catalogueMenu=null}
        catalogueMenu=popup;popup.showAsDropDown(anchor,0,dp(2),android.view.Gravity.END)
    }
    private fun catalogueField(label:String,value:String)=EditText(this).apply{
        hint=label;contentDescription=label;setText(value);setTextColor(ink);setHintTextColor(ui.muted)
        inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        filters=arrayOf(android.text.InputFilter.LengthFilter(100));ui.styleInput(this)
        body.addView(this,LinearLayout.LayoutParams(-1,-2))
    }
    private fun catalogueRename(e:WalletCatalog.Entry) {
        screen(getString(R.string.wa_edit_wallet),"wallet-catalog-rename")
        val name=catalogueField(getString(R.string.wa_name),e.label).apply{filters=arrayOf(android.text.InputFilter.LengthFilter(WalletName.MAX_LENGTH));setSelection(text.length)}
        val frame=newCatalogueFrame()?:return
        button(getString(R.string.wa_save_name)){
            if(!catalogueCurrent(frame)||name.parent!==frame.root)return@button
            val value=try{WalletName.normalize(name.text.toString())}catch(error:IllegalArgumentException){name.error=WalletWords.shown(this,error.message);name.requestFocus();return@button}
            catalogueRequest(frame,JSONObject().put("op","rename").put("id",e.id).put("name",value)){
                renderV2Catalogue(it);notice(getString(R.string.wa_name_saved))
            }
        }
    }
    private fun catalogueRemove(e:WalletCatalog.Entry) {
        // A connected wallet (Trust Wallet, MetaMask) goes whole - its connection with every row of it -
        // from here too (with the external wallets off there is no connection page to remove it from).
        if(e.topic!=null)return catalogueRemoveConnection(e)
        screen(getString(R.string.wa_remove_wallet),"wallet-catalog-remove");text(e.label,20f);text(e.platform,14f)
        text(if(e.id=="native")getString(R.string.wa_the_wallet_will_be)
            else getString(R.string.wa_the_saved_address_will))
        val frame=newCatalogueFrame()?:return
        button(getString(R.string.wa_remove)){catalogueRequest(frame,JSONObject().put("op","removeEntry").put("id",e.id)){renderV2Catalogue(it);notice(getString(R.string.wa_wallet_removed_from_the))}}
        button(getString(R.string.wa_cancel)){if(catalogueCurrent(frame))openV2Catalogue()}
    }
    private fun catalogueRemoveConnection(e:WalletCatalog.Entry) {
        screen(getString(R.string.wa_remove_wallet),"wallet-catalog-remove");text(e.label,20f);text(e.platform,14f)
        text(getString(R.string.wa_remove_connection_text,e.platform))
        val frame=newCatalogueFrame()?:return
        button(getString(R.string.wa_remove)){catalogueRequest(frame,JSONObject().put("op","removeConnection").put("id",e.id)){renderV2Catalogue(it)
            notice(getString(R.string.wa_connection_removed,e.platform))}}
        button(getString(R.string.wa_cancel)){if(catalogueCurrent(frame))openV2Catalogue()}
    }
    private fun catalogueAddresses(e:WalletCatalog.Entry) {
        screen(getString(R.string.wa_wallet),"wallet-catalog-addresses");text(e.label,22f);text(e.platform,14f)
        text(getString(R.string.wa_view_only),12f)
        val frame=newCatalogueFrame()?:return
        for(asset in WalletAsset.main.filter{it in e.addresses})body.addView(ui.receive(asset.title,e.addresses.getValue(asset)){
            if(catalogueCurrent(frame)){getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(asset.title,e.addresses.getValue(asset)));notice(getString(R.string.wa_address_copied))}
        })
    }

    /** The padlock (top right) locks the wallet for this run of SKAM - the next opening asks the SKAM
     * PIN or fingerprint again - and returns to the chats. A transfer already handed over stays in the account's outbox. */
    private fun lockWallet(){
        WalletOpenGate.lock()
        clearSecret();accounts=null
        setResult(RESULT_OK,android.content.Intent().putExtra(WalletOpenGate.WALLET_LOCKED,true));finish()
    }
    private fun back(){
        // A payout: before its one operation nothing was signed - SKAM's journal releases its lines; during it Back waits.
        if(intent.hasExtra("payoutLines")){
            if(page=="review"&&reviewBusy)return
            if(page in setOf("payout-loading","review")&&payoutResults.isEmpty())payoutFinish()
            finish();return
        }
        if(page.startsWith("wallet-catalog")){if(v2?.available()!=true)closedV2()else if(page=="wallet-catalog"||page=="wallet-catalog-loading")home()else openV2Catalogue();return}
        if(page=="wallet-v2-restore"){createV2();return}
        if(page=="wallet-v2-saving")return // The one CREATE is in flight; its answer decides the next screen.
        if(page=="wallet-v2-settings"){home();return}
        if(page in setOf("words","verify")){clearSecret();if(createdV2)finishCreated() else finish();return}
        if(page.startsWith("wallet-v2")||page=="home"){finish();return}
        if(giftAction!=null&&page!="intro"){
            if(page=="review"||page=="gift-form"){chooseGift();return}
            clearSecret();finish();return
        }
        if(page=="intro"){
            clearSecret();accounts=null
            finish()
        }else if(page in setOf("receive","send","send-pending","history","review")&&accounts!=null)assetDetails()
        else if(accounts!=null)home()
        else closedV2()
    }
    override fun onResume(){
        super.onResume();resumed=true
        if(phrasePending)window.decorView.post{if(phrasePending&&!isFinishing&&!isDestroyed)fetchPhrase()}
        // v2: the visit's own lifecycle keeps or ends the lease (STOP outside the phone's prompt, screen off, deadline); no
        // global wallet to lock. A visit that ended before its operation began says so.
        catalogueFrame?.lifetime?.resume();v2Watch.run()
        val frame=catalogueFrame
        if(page=="home"&&catalogueData==null&&frame!=null) {
            val resumedTicket=frame.lifetime.capture()
            // View.post waits for THIS original View to attach when necessary.
            // Retain its epoch before scheduling; pause/resume cannot admit the old read.
            frame.root.post {
                if(resumedTicket.current())catalogueRequest(frame,JSONObject().put("op","snapshot")){data->
                    val label=catalogueEntries(data).firstOrNull{it.id=="native"}?.label?:getString(R.string.wa_account_wallet)
                    catalogueHomeName?.apply{text=getString(R.string.wa_catalogue_switch,label);contentDescription=text}
                }
            }
        }
    }
    override fun onPause(){catalogueFrame?.lifetime?.pause();handler.removeCallbacks(v2Watch);stopBalanceObserver?.invoke();stopBalanceObserver=null;resumed=false;super.onPause()}
    override fun onStop(){catalogueFrame?.lifetime?.close();super.onStop();generation++
        // v2: a phrase on screen is not kept while the wallet is out of sight.
        if(secret!=null&&page in setOf("words","verify")){clearSecret();if(createdV2)finishCreated() else finish()}}
    override fun onDestroy(){
        catalogueFrame?.lifetime?.close();catalogueFrame=null;catalogueHomeName=null
        catalogueMenu?.dismiss();catalogueMenu=null
        v2?.close();handler.removeCallbacks(v2Watch);clearSecret();worker.shutdown();super.onDestroy()}
}
