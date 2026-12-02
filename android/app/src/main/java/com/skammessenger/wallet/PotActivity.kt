package com.skammessenger.wallet

import com.skammessenger.R
import android.os.Bundle
import android.os.Build
import android.content.Intent
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.annotation.RequiresApi
import org.json.JSONObject
import org.json.JSONArray
import java.math.BigInteger
import java.util.concurrent.Executors

/** Explicit native review of every money/key action. Not exported, :wallet process, no mainnet route. */
@RequiresApi(30)
class PotActivity:AppCompatActivity() {
    override fun attachBaseContext(base:android.content.Context){super.attachBaseContext(WalletUiScale.context(base))}
    private lateinit var ui:WalletUi
    private lateinit var body:LinearLayout
    private lateinit var owner:String
    private lateinit var config:PotConfig
    private var state:PotState?=null
    private val worker=Executors.newSingleThreadExecutor()
    private val nile=PotNile()
    private var busy=false
    private companion object {
        /** Kept on the pot's address at its launch for the first payouts' fees (energy, multisignature), in sun: 30 TRX. */
        val FEE_BUFFER:BigInteger=BigInteger.valueOf(30_000_000)
        /** What sending TRX to a new address costs the wallet besides the amount (account creation and bytes), in sun. */
        val SEND_MARGIN:BigInteger=BigInteger.valueOf(1_500_000)
    }
    // The account's pot: its wallet is the account's own, reached through a
    // visit of the exact open slot, and its journal is that slot's POT_JOURNAL, kept by SKAM's main process for this action's
    // one-time token (WalletPotsV2). The phone-wide wallet and its pot files went 2026-11-28.
    private var visit:WalletV2Session?=null
    private interface Journal { fun queue(payload:String); fun write(id:String,value:JSONObject); fun read(id:String):JSONObject? }
    /** Worker: a journal row is a request to SKAM's main process. */
    private fun journal():Journal {
        val token=intent.getStringExtra("potToken") ?: throw com.skammessenger.history.VaultException(com.skammessenger.history.VaultError.LOCKED)
        fun ask(request:JSONObject)=com.skammessenger.GiftAuthorization.potJournal(this,owner,request.put("token",token))
        return object:Journal {
            override fun queue(payload:String) { ask(JSONObject().put("op","queue").put("payload",payload)) }
            override fun write(id:String,value:JSONObject) { ask(JSONObject().put("op","write").put("id",id).put("value",value)) }
            override fun read(id:String)=ask(JSONObject().put("op","read").put("id",id))
        }
    }
    private var exportData:ByteArray?=null
    private val exportDocument=registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")){uri->
        val bytes=exportData;exportData=null
        if(uri!=null&&bytes!=null)work({contentResolver.openOutputStream(uri,"wt")?.use{it.write(bytes)}?:error("Could not save configuration")}){text(getString(R.string.wp_configuration_saved))}
    }
    /** Kotlin port, stage 7: the app's own language (as every native screen), English for any other than Russian. */
    private val english get()=!com.skammessenger.AppLanguage.russian || resources.configuration.locales[0].language!="ru"
    private fun words(ru:String,en:String)=if(english)en else ru
    private fun errorMessage(error:Throwable):String=when(val message=error.message){
        "First fund the launch address with test TRX from the Nile faucet"->getString(R.string.wp_the_launch_address_has)
        "Launch funds on the way"->getString(R.string.wp_launch_funds_on_the_way)
        "Use a positive amount with at most 6 decimals"->getString(R.string.wp_amount_invalid)
        "Invalid Tron address"->getString(R.string.wp_tron_address_invalid)
        null,"Invalid pot data"->getString(R.string.wp_pot_data_could_not)
        "Wallet unavailable"->getString(R.string.wp_wallet_unavailable)
        "Invalid payment","Invalid deposit"->getString(R.string.wp_payment_invalid)
        else->message
    }
    private fun text(s:String,size:Float=16f)=ui.text(s,size).also{it.setPadding(0,ui.dp(8),0,ui.dp(8));body.addView(it)}
    private fun button(s:String,fn:()->Unit)=ui.button(s){if(!busy)fn()}.also{body.addView(it,LinearLayout.LayoutParams(-1,-2).apply{topMargin=ui.dp(10)})}
    private fun field(caption:String,max:Int):EditText {val label=text(caption,14f);return EditText(this).apply{ id=View.generateViewId();label.labelFor=id;isSaveEnabled=false;importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS;filters=arrayOf(android.text.InputFilter.LengthFilter(max));ui.styleInput(this);body.addView(this)}}
    private fun screen(title:String){
        val root=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;background=ui.background();isSaveEnabled=false}
        root.addView(ui.header(title,getString(R.string.wp_close),{finish()}))
        body=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(ui.dp(16),ui.dp(4),ui.dp(16),ui.dp(24))}
        root.addView(ScrollView(this).apply{addView(body)},LinearLayout.LayoutParams(-1,0,1f));WalletInsets.install(this,root);setContentView(root)
    }
    // Every pot screen is the pot's card, its facts as rows, one main
    // action and at most one short line; addresses, keys and fees' fine print wait under «Подробнее».
    /** The pot on top: its name, a small «test» chip, an optional big line and the rule (or [sub]). */
    private fun hero(big:String?=null,sub:String?=null){
        val card=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;background=ui.card(22);setPadding(ui.dp(18),ui.dp(16),ui.dp(18),ui.dp(18))}
        card.addView(LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER_VERTICAL
            addView(ui.text(config.name,20f,bold=true).apply{maxLines=2},LinearLayout.LayoutParams(0,-2,1f))
            addView(TextView(this@PotActivity).apply{text=getString(R.string.wp_test_chip);textSize=12f;typeface=ui.bodyFont;setTextColor(ui.accent)
                setPadding(ui.dp(10),ui.dp(4),ui.dp(10),ui.dp(4));background=android.graphics.drawable.GradientDrawable().apply{setColor(ui.surface2);cornerRadius=ui.dp(12).toFloat()}})})
        big?.let{card.addView(ui.text(it,30f,bold=true).apply{setPadding(0,ui.dp(10),0,0)})}
        card.addView(ui.text(sub?:getString(R.string.wp_rule_short,config.threshold,config.members.size),14f,secondary=true).apply{setPadding(0,ui.dp(6),0,0)})
        body.addView(card,LinearLayout.LayoutParams(-1,-2).apply{topMargin=ui.dp(8)})
    }
    /** Facts as rows of one card (a label, its value at the end); the value views, to fill in later. */
    private fun facts(rows:List<Pair<String,String>>):List<TextView>{
        val card=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;background=ui.card(18);setPadding(ui.dp(16),ui.dp(6),ui.dp(16),ui.dp(6))}
        val values=rows.mapIndexed{i,(label,value)->
            if(i>0)card.addView(View(this).apply{setBackgroundColor(ui.line)},LinearLayout.LayoutParams(-1,maxOf(1,ui.dp(1)/2)))
            val v=ui.text(value,15f,bold=true).apply{gravity=android.view.Gravity.END;maxLines=2}
            card.addView(LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER_VERTICAL;minimumHeight=ui.dp(48)
                addView(ui.text(label,15f,secondary=true),LinearLayout.LayoutParams(0,-2,1f));addView(v,LinearLayout.LayoutParams(-2,-2).apply{marginStart=ui.dp(12)})})
            v
        }
        body.addView(card,LinearLayout.LayoutParams(-1,-2).apply{topMargin=ui.dp(12)})
        return values
    }
    private fun hint(s:String)=ui.text(s,13f,secondary=true).also{it.setPadding(ui.dp(4),ui.dp(10),ui.dp(4),0);body.addView(it)}
    /** The screen's one main action, in the accent. */
    private fun primary(label:String,fn:()->Unit)=ui.button(label){if(!busy)fn()}.apply{background=ui.pressable(26,ui.accent);setTextColor(ui.accentInk)}
        .also{body.addView(it,LinearLayout.LayoutParams(-1,-2).apply{topMargin=ui.dp(18)})}
    /** «Подробнее»: [rows] (a label and a selectable value) folded until asked for. */
    private fun details(rows:List<Pair<String,String>>){
        val box=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;visibility=View.GONE;background=ui.card(18);setPadding(ui.dp(16),ui.dp(10),ui.dp(16),ui.dp(12))}
        rows.forEach{(label,value)->box.addView(ui.text(label,12f,secondary=true).apply{setPadding(0,ui.dp(6),0,0)})
            box.addView(ui.text(value,13f).apply{typeface=android.graphics.Typeface.MONOSPACE;setTextIsSelectable(true)})}
        val toggle=ui.text(getString(R.string.wp_more),14f).apply{setTextColor(ui.accent);setPadding(ui.dp(4),ui.dp(14),ui.dp(4),ui.dp(6));isClickable=true
            setOnClickListener{val open=box.visibility!=View.VISIBLE;box.visibility=if(open)View.VISIBLE else View.GONE;text=getString(if(open)R.string.wp_less else R.string.wp_more)}}
        body.addView(toggle);body.addView(box,LinearLayout.LayoutParams(-1,-2))
    }
    private fun memberRows():List<Pair<String,String>> = config.members.map{key->(if(key==owner)getString(R.string.wp_you).trim().trimEnd('·').trim() else getString(R.string.wp_member)) to key}+
        listOf(getString(R.string.wp_fingerprint) to config.hash)
    private fun trx(v:BigInteger)=WalletAmount.format(v,6)+" TRX"
    /** This account's own wallet's Tron address (the visit's public accounts). */
    private fun walletTron():String?=try{intent.getStringExtra("walletAccounts")?.let{runCatching{WalletV2Accounts.parse(it).tron}.getOrNull()}}catch(_:Exception){null}
    override fun onCreate(saved:Bundle?){
        super.onCreate(saved);if(Build.VERSION.SDK_INT<30 || !intent.getBooleanExtra("potV2",false)){finish();return}
        if(!com.skammessenger.QaAccessMode.enabled(this))com.skammessenger.ScreenCapturePolicy.apply(this);com.skammessenger.ScreenCapturePolicy.hideFromRecents(this);window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        ui=WalletUi(this);ui.styleSystemBars(window)
        // An action that signs or keeps journal rows runs under SKAM's visit of the exact slot (its lease and the action's
        // token come from SKAM, never the page). Terms and the export of public data need neither; inspection needs it only
        // for a deposit from the account's wallet.
        val lease=intent.getStringExtra("walletLease");val token=intent.getStringExtra("potToken")
        if(lease!=null&&token!=null)visit=WalletV2Session.attach(this,lease,worker,intent.getBooleanExtra("walletSealed",false),intent.getStringExtra("walletCodeKind"))
        else if(intent.getStringExtra("potAction") !in setOf("terms","inspect","export")) {
            screen(getString(R.string.wp_pot_unavailable));text(getString(R.string.wp_open_the_pot_again));return
        }
        try{
            owner=intent.getStringExtra("potOwner")!!;PotPolicy.member(owner)
            val payloads=JSONArray(intent.getStringExtra("potEvents")?:"[]")
            if(intent.getStringExtra("potAction")=="create")config=PotJson.config(JSONObject(intent.getStringExtra("potConfig")!!))
            else{state=PotState((0 until payloads.length()).map{payloads.getString(it)});config=state!!.config}
            when(intent.getStringExtra("potAction")){"create"->create();"join"->join();"terms"->{screen(getString(R.string.wp_terms_of_use));WalletTermsUi.show(this,ui,"pot",english){finish()}};"activate"->activation();"propose"->propose();"sign"->signReview();"decline"->decline();"reject"->reject();"inspect"->inspect();"export"->export();"broadcast"->retryBroadcast();"deposit"->deposit();else->error("Unknown pot action")}
        }catch(e:Exception){screen(getString(R.string.wp_pot_unavailable));text(errorMessage(e))}
    }
    override fun onDestroy(){visit?.close();worker.shutdown();super.onDestroy()}
    private fun <T> work(job:()->T,done:(T)->Unit){
        if(busy)return;busy=true;val progress=ProgressBar(this);body.addView(progress)
        worker.execute{val result=runCatching(job);runOnUiThread{busy=false;if(isDestroyed||isFinishing)return@runOnUiThread;body.removeView(progress);result.fold(done){text(errorMessage(it))}}}
    }
    private fun approved(title:String,job:(WalletRecovery)->JSONObject){
        if(busy)return
        approvedV2(title,job)
    }
    /** A v2 account: the visit's one operation. The phone's confirmation over the slot's wallet key, then [job] and its
     * event's journal row while the visit's lease holds; never the phone's global wallet. */
    private fun approvedV2(title:String,job:(WalletRecovery)->JSONObject){
        val session=visit ?: run { text(getString(R.string.wp_open_the_pot_again));return }
        busy=true;val progress=ProgressBar(this);body.addView(progress)
        session.operate(title,{recovery,report->
            try { job(recovery).also { journal().queue(it.toString()) } }
            catch(e:Exception) { report.refusal=errorMessage(e);throw e } // The recovery's use reports only a code.
        }) { result,report->
            busy=false;if(isDestroyed||isFinishing)return@operate
            body.removeView(progress)
            result.fold({event->setResult(RESULT_OK,Intent().putExtra("potEvent",event.toString()));finish()},{text(WalletWords.shown(this,report.refusal ?: v2Refusal(it)))})
        }
    }
    private fun v2Refusal(error:Throwable):String=when((error as? com.skammessenger.history.VaultException)?.code) {
        null->errorMessage(error)
        com.skammessenger.history.VaultError.LOCKED->getString(R.string.wp_the_account_s_wallet)
        com.skammessenger.history.VaultError.CONFLICT->getString(R.string.wp_this_action_is_already)
        else->getString(R.string.wp_the_account_s_wallet_2)
    }
    private fun configInfo(){
        hero();details(memberRows())
    }
    private fun create(){
        require(config.creator==owner);screen(getString(R.string.wp_create_pot));hero()
        details(memberRows())
        WalletTermsUi.consent(this,ui,body,"pot",english,getString(R.string.wp_create_pot)){
            if(!busy)approved(getString(R.string.wp_create_pot)){recovery->
                val events=PotSetup.creatorEvents(config,owner,recovery)
                val journal=journal()
                // Durable independent events use the existing retry/deduplication path.
                events.forEach{journal.queue(it.toString())}
                events.first()
            }
        }
    }
    private fun join(){
        require(owner in config.members&&state!!.activated==null&&owner !in state!!.declined)
        screen(getString(R.string.wp_join_pot));hero()
        details(memberRows())
        WalletTermsUi.consent(this,ui,body,"pot",english,getString(R.string.wp_join_pot_2)){
            if(!busy)approved(getString(R.string.wp_join_pot)){recovery->PotSetup.join(config,owner,recovery)}
        }
    }
    private fun decline(){require(owner in config.members&&state!!.activated==null&&owner !in state!!.joins);screen(getString(R.string.wp_decline_invitation));configInfo();button(getString(R.string.wp_confirm_decline)){approved(getString(R.string.wp_decline_pot_invitation)){PotJson.event(config,owner,"pot_decline")}}}
    /** The launch is paid from the creator's own SKAM wallet - one confirmation sends its TRX to the pot's address (the launch's
     * network cost plus [FEE_BUFFER] for the first payouts' fees), waits for them on the chain and signs the launch. */
    private fun activation(){
        val s=state!!;s.ready();require(owner==config.creator);val address=s.address!!
        screen(getString(R.string.wp_launch_title));hero()
        val wallet=walletTron()
        val rows=facts(listOf(getString(R.string.wp_launch_cost) to getString(R.string.wp_checking),getString(R.string.wp_fees_reserve) to trx(FEE_BUFFER),
            getString(R.string.wp_your_balance) to getString(R.string.wp_checking)))
        details(listOf(getString(R.string.wp_pot_address) to address)+(wallet?.let{listOf(getString(R.string.wp_wallet_address) to it)}?:emptyList())+memberRows())
        work({
            s.activated?.let{previous->val id=previous.getString("txID");val old=journal().read(id)?.getJSONObject("transaction")?:error("Original activation record is required on this device")
                require(nile.status(id)=="pending"&&nile.head().time>old.getJSONObject("raw_data").getLong("expiration")+60_000){"Previous activation is pending or confirmed; check its status first"}}
            val reserve=BigInteger.valueOf(nile.launchReserve(config,address,s.signerAddresses().toList()))
            Triple(reserve,nile.trx(address),wallet?.let{nile.trx(it)})
        }){(reserve,onPot,mine)->
            rows[0].text=trx(reserve);rows[2].text=mine?.let{trx(it)}?:"—"
            // What the wallet sends: the launch and the fee reserve, less what the pot's address already holds; sending to a new
            // address costs the wallet about 1.1 TRX more.
            val send=(reserve+FEE_BUFFER-onPot).max(BigInteger.ZERO)
            val total=if(send.signum()>0)send+SEND_MARGIN else BigInteger.ZERO
            if(wallet==null){hint(getString(R.string.wp_this_account_s_wallet));return@work}
            if(mine==null||mine<total){
                hint(getString(R.string.wp_not_enough_trx,trx(total)))
                ui.button(getString(R.string.wp_copy_wallet_address)){copy(wallet)}.also{body.addView(it,LinearLayout.LayoutParams(-1,-2).apply{topMargin=ui.dp(14)})}
                return@work
            }
            primary(if(total.signum()>0)getString(R.string.wp_launch_for,WalletAmount.format(total,6)) else getString(R.string.wp_activate_pot)){
                approved(getString(R.string.wp_launch_title)){recovery->
                    check(PotNativeKeys.address(recovery,config,1)==address){"Restore the original creator wallet"}
                    val signers=s.signerAddresses().toList()
                    val cost=nile.launchReserve(config,address,signers)
                    val have=nile.trx(address);val target=BigInteger.valueOf(cost)+FEE_BUFFER
                    if(have<target){
                        val client=WalletTronClient.of(WalletTronNet.NILE);val now=android.os.SystemClock.elapsedRealtime()
                        val draft=client.prepare(wallet,address,target-have,false,now)
                        client.broadcast(WalletTronSigner.sign(recovery,draft,now))
                        // Nile makes a block every 3 s: up to a minute for the TRX to reach the pot's address.
                        var arrived=false
                        for(i in 0 until 20){Thread.sleep(3_000);if(nile.trx(address)>=BigInteger.valueOf(cost)){arrived=true;break}}
                        check(arrived){"Launch funds on the way"}
                    }
                    val fresh=nile.activation(config,address,signers);check(fresh.third<=cost){"Fee increased; review again"}
                    val signature=PotNativeKeys.sign(recovery,config,PotPolicy.hash(fresh.first),1);val signed=PotJson.signed(fresh.first,fresh.second,listOf(signature));val id=signed.getString("txID")
                    val journal=journal();journal.write(id,JSONObject().put("transaction",signed).put("config",PotJson.config(config)))
                    val event=PotJson.event(config,owner,"pot_activated").put("address",address).put("txID",id)
                    journal.queue(event.toString());runCatching{nile.broadcast(signed)}
                    event
                }
            }
        }
    }
    private fun copy(address:String){(getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("Nile testnet address",address))
        com.skammessenger.chats.AppNotice.show(this,getString(R.string.wp_address_copied))}
    private fun copyAddress(address:String){facts(listOf(getString(R.string.wp_pot_address) to address.take(6)+"…"+address.takeLast(6)))
        ui.button(getString(R.string.wp_copy_address)){copy(address)}.also{body.addView(it,LinearLayout.LayoutParams(-1,-2).apply{topMargin=ui.dp(10)})}}
    private fun propose(){
        val s=state!!;s.ready();require(s.activated!=null&&owner in s.joins);screen(getString(R.string.wp_propose_a_payout));hero()
        val to=field(getString(R.string.wp_recipient_address_on_nile),34);val amount=field(getString(R.string.wp_test_usdt_amount),20);amount.inputType=android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        val candidates=JSONArray(intent.getStringExtra("potRecipients")?:"[]")
        val known=(0 until candidates.length()).map{candidates.getJSONObject(it)}.filter{it.getString("peer") in config.members}
        if(known.isNotEmpty())button(getString(R.string.wp_choose_a_member)){
            android.app.AlertDialog.Builder(this).setTitle(getString(R.string.wp_signed_gift_addresses_nile))
                .setItems(known.map{it.getString("label")+" · "+it.getString("address")}.toTypedArray()){_,index->to.setText(WalletTronAddress.canonical(known[index].getString("address")))}.create().also{ui.showSteady(it)}
        }
        val purpose=field(getString(R.string.wp_purpose_optional),80)
        primary(getString(R.string.wp_review_the_payout)){
            try{val recipient=WalletTronAddress.canonical(to.text.toString());val value=PotPolicy.amount(amount.text.toString().trim().replace(',','.'));val note=purpose.text.toString()
                work({nile.prepare(config,s.address!!,s.signerAddresses(),recipient,value)}){draft->
                    val e=PotJson.event(config,owner,"pot_proposal").put("rawTx",PotPolicy.hex(draft.raw)).put("txID",PotPolicy.hex(PotPolicy.hash(draft.raw))).put("reference",draft.reference).put("to",recipient).put("amount",value.toString()).put("purpose",note).put("reserve",draft.reserve)
                    review(e,emptyList(),getString(R.string.wp_propose_to_the_members),true){approved(getString(R.string.wp_propose_a_payout)){recovery->
                        require(PotNativeKeys.address(recovery,config)==s.joins.getValue(owner).getString("address")){"Restore the wallet used to join this pot"}
                        nile.validateProposal(config,s.address!!,s.signerAddresses(),e)
                        e.put("signature",PotNativeKeys.sign(recovery,config,PotPolicy.hash(draft.raw)))
                    }}
                }
            }catch(e:Exception){text(errorMessage(e))}
        }
    }
    private fun review(e:JSONObject,signers:List<String>,confirmLabel:String,proposing:Boolean=false,confirm:()->Unit){
        val tx=PotTransaction.parse(e.getString("rawTx").hexBytes());screen(getString(R.string.wp_review_the_payout_2))
        val candidates=JSONArray(intent.getStringExtra("potRecipients")?:"[]")
        val known=(0 until candidates.length()).map{candidates.getJSONObject(it)}.filter{it.getString("address")==e.getString("to")}.singleOrNull()
        val self=known?.getString("peer")==e.getString("actor")||e.getString("to")==state?.joins?.get(e.getString("actor"))?.getString("address")
        hero(WalletAmount.format(tx.amount,6)+" USDT",e.optString("purpose").ifEmpty{null})
        val to=e.getString("to")
        facts(listOfNotNull(getString(R.string.wp_recipient).trim().trimEnd(':') to (known?.getString("label")?:to.take(6)+"…"+to.takeLast(6)),
            if(!proposing)getString(R.string.wp_votes) to "${signers.size} / ${config.threshold}" else null,
            getString(R.string.wp_fee_up_to_short) to trx(BigInteger.valueOf(PotJson.number(e,"reserve"))),
            getString(R.string.wp_decide_until) to java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT).format(java.util.Date(tx.expiration))))
        if(self)hint(getString(R.string.wp_the_proposer_is_the))
        hint(if(signers.size+1>=config.threshold)getString(R.string.wp_your_support_is_the)
            else if(proposing)getString(R.string.wp_your_proposal_is_the,config.threshold,config.members.size)
            else getString(R.string.wp_the_payout_goes_at,config.threshold,config.members.size))
        details(listOf(getString(R.string.wp_recipient_address) to to,getString(R.string.wp_energy_fee_cap).trim().trimEnd(':') to trx(BigInteger.valueOf(tx.feeLimit)))+
            (known?.let{listOf(getString(R.string.wp_member) to it.getString("peer"))}?:emptyList()))
        primary(confirmLabel,confirm)
        hint(getString(R.string.wp_support_cannot_be_taken))
    }
    private fun signReview(){
        val s=state!!;s.ready();val id=intent.getStringExtra("potTxID")!!;val e=s.proposals[id]?:error("Proposal unavailable")
        require(owner in s.joins&&owner !in s.signatures.getValue(id));screen(getString(R.string.wp_checking_proposal))
        work({nile.validateProposal(config,s.address!!,s.signerAddresses(),e)}){
            review(e,s.signatures.getValue(id).keys.toList(),getString(R.string.wp_support_the_payout)){approved(getString(R.string.wp_support_the_payout)){recovery->
                require(PotNativeKeys.address(recovery,config)==s.joins.getValue(owner).getString("address")){"Restore the wallet used to join this pot"}
                nile.validateProposal(config,s.address!!,s.signerAddresses(),e)
                val sig=PotNativeKeys.sign(recovery,config,id.hexBytes());val event=PotJson.event(config,owner,"pot_sign").put("txID",id).put("signature",sig)
                val signatures=s.signatures.getValue(id).toMutableMap().apply{put(owner,sig)}
                // Persist the approval before broadcast; an uncertain response must not erase it.
                val journal=journal();journal.queue(event.toString())
                if(signatures.size>=config.threshold){
                    val signed=PotJson.signedTransfer(e.getString("rawTx").hexBytes(),signatures.values.toList());journal.write(id,JSONObject().put("transaction",signed).put("config",PotJson.config(config)))
                    runCatching{nile.broadcast(signed)} // Receipt/state determines success; never claim execution here.
                };event
            }}
        }
    }
    private fun reject(){require(owner in state!!.joins);val id=intent.getStringExtra("potTxID")!!;require(state!!.proposals.containsKey(id));screen(getString(R.string.wp_decline_the_payout))
        val e=state!!.proposals.getValue(id);val to=e.optString("to")
        hero(e.optString("amount").toBigIntegerOrNull()?.let{WalletAmount.format(it,6)+" USDT"})
        facts(listOf(getString(R.string.wp_recipient).trim().trimEnd(':') to to.take(6)+"…"+to.takeLast(6)))
        hint(getString(R.string.wp_you_decline_this_payout,config.threshold,config.members.size))
        primary(getString(R.string.wp_decline)){approved(getString(R.string.wp_decline_the_payout)){PotJson.event(config,owner,"pot_reject").put("txID",id)}}
    }
    private fun deposit(){
        val s=state!!;s.ready();require(owner in s.joins&&s.activated!=null);val address=s.address!!
        screen(getString(R.string.wp_deposit_from_your_wallet));hero()
        // The account's own address comes from its slot's custody (the visit's public accounts).
        val from=walletTron()
        if(from==null){text(getString(R.string.wp_this_account_s_wallet));return}
        val amount=field(getString(R.string.wp_amount_in_test_usdt),20);amount.inputType=android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        primary(getString(R.string.wp_review_deposit)){
            try{val value=PotPolicy.amount(amount.text.toString().trim().replace(',','.'));work({nile.prepareDeposit(config,address,s.signerAddresses(),from,value)}){draft->
                screen(getString(R.string.wp_review_deposit_2));hero(WalletAmount.format(value,6)+" USDT")
                facts(listOf(getString(R.string.wp_fee_up_to_short) to trx(BigInteger.valueOf(draft.reserve))));details(listOf(getString(R.string.wp_pot_address) to address,getString(R.string.wp_wallet_address) to from))
                primary(getString(R.string.wp_sign_and_broadcast)){approved(getString(R.string.wp_fund_the_test_pot)){recovery->
                    nile.validateDeposit(config,address,s.signerAddresses(),from,draft)
                    // Point 57: one deposit of this account into this pot in flight at a time. A deposit
                    // signed and broadcast before the screen died is not yet in the pot's events, so a new tap must not sign a
                    // second transfer while the earlier one may still be mined (Nile still reports it pending and it has not
                    // expired). A failed status check is a refusal too.
                    val journal=journal()
                    val inflight=PotPolicy.hex(PotPolicy.hash(("pot-deposit-inflight:"+config.id+":"+owner).toByteArray(Charsets.UTF_8)))
                    journal.read(inflight)?.let{prior->
                        val pending=nile.status(prior.getString("txID"))=="pending"
                        require(!pending||prior.getLong("expiration")<System.currentTimeMillis()){getString(R.string.wp_the_previous_deposit_into)}
                    }
                    val sig=PotNativeKeys.signPersonalDeposit(recovery,draft.raw,from,address)
                    val signed=PotJson.signedTransfer(draft.raw,listOf(sig),0);val id=signed.getString("txID")
                    val event=PotJson.event(config,owner,"pot_deposit").put("txID",id).put("amount",value.toString()).put("from",from).put("address",address)
                    journal.write(id,JSONObject().put("transaction",signed).put("config",PotJson.config(config)).put("personalDeposit",true))
                    journal.write(inflight,JSONObject().put("txID",id).put("expiration",signed.getJSONObject("raw_data").getLong("expiration")))
                    journal.queue(event.toString())
                    runCatching{nile.broadcast(signed)};event
                }}
            }}catch(e:Exception){text(errorMessage(e))}
        }
    }
    private fun export(){
        screen(getString(R.string.wp_save_configuration));configInfo()
        button(getString(R.string.wp_choose_save_location)){
            exportData=JSONObject().put("format","skam-pot-public-v1").put("events",JSONArray(intent.getStringExtra("potEnvelopes")?:"[]")).toString().toByteArray(Charsets.UTF_8)
            exportDocument.launch("SKAM-pot-"+config.id+".json")
        }
    }
    private fun retryBroadcast(){
        val s=state!!;s.ready();require(owner in config.members);val id=intent.getStringExtra("potTxID")!!
        screen(getString(R.string.wp_retry_broadcast));configInfo();text(id,12f)
        text(getString(R.string.wp_the_same_signed_transaction))
        // The journal is read on the worker: a v2 account's is a request to SKAM's main process.
        if(s.activated?.getString("txID")==id&&owner==config.creator)work({journal().read(id)?.optJSONObject("transaction")}){saved->
            if(saved!=null&&saved.getJSONObject("raw_data").getLong("expiration")<System.currentTimeMillis())button(getString(R.string.wp_renew_expired_activation)){activation()}
        }
        button(getString(R.string.wp_check_and_broadcast)){work({
            val status=nile.status(id)
            if(status!="pending")return@work status
            if(s.activated?.getString("txID")==id){
                require(owner==config.creator);val record=journal().read(id)?:error("Activation transaction not stored on this device")
                require(PotJson.config(record.getJSONObject("config")).hash==config.hash)
                val signed=record.getJSONObject("transaction");require(signed.getString("txID")==id)
                require(signed.getJSONObject("raw_data").getLong("expiration")>System.currentTimeMillis()){ "Activation expired. Create a new pot; do not deposit funds here" }
                nile.broadcast(signed)
            }else if(s.deposits.containsKey(id)){
                val event=s.deposits.getValue(id);require(event.getString("actor")==owner)
                val record=journal().read(id)?:error("Signed deposit is only on the original device")
                require(record.optBoolean("personalDeposit")&&PotJson.config(record.getJSONObject("config")).hash==config.hash)
                val signed=record.getJSONObject("transaction");require(signed.getString("txID")==id)
                val tx=PotTransaction.parse(signed.getString("raw_data_hex").hexBytes(),0)
                require(tx.expiration>System.currentTimeMillis()&&tx.to==WalletTronAddress.hex(s.address!!))
                nile.permissions(s.address!!,s.signerAddresses(),config.threshold,true);nile.broadcast(signed)
            }else{
                val e=s.proposals[id]?:error("Proposal missing");require(s.signatures.getValue(id).size>=config.threshold){"More signatures required"}
                nile.validateProposal(config,s.address!!,s.signerAddresses(),e)
                val signed=PotJson.signedTransfer(e.getString("rawTx").hexBytes(),s.signatures.getValue(id).values.toList())
                journal().write(id,JSONObject().put("transaction",signed).put("config",PotJson.config(config)))
                nile.broadcast(signed)
            };"pending"
        }){status->text(getString(R.string.wp_chain_status)+status)}}
    }
    private fun inspect(){
        val s=state!!;screen(getString(R.string.wp_verify_shared_pot));val address=s.address?:run{hero();return}
        work({nile.network();nile.permissions(address,s.signerAddresses(),config.threshold,true);nile.balance(address) to nile.trx(address)}){(usdt,trx)->
            hero(WalletAmount.format(usdt,6)+" USDT",getString(R.string.wp_checked_rule,config.threshold,config.members.size))
            facts(listOf(getString(R.string.wp_fees_reserve) to trx(trx)))
            if(owner in s.joins&&visit!=null)primary(getString(R.string.wp_from_my_wallet_nile)){deposit()}
            copyAddress(address)
            details(memberRows())
            s.proposals.keys.toList().takeLast(15).forEach{id->button(getString(R.string.wp_check_payout)+id.take(10)){work({nile.status(id)}){text(id+" · "+it)}}}
        }
    }

}
