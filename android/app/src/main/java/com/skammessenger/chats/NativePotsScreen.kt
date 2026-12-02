package com.skammessenger.chats

import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.R

/** A pot as the list shows it. */
internal data class PotItem(val hash:String,val group:Long,val name:String,val threshold:Int,val members:List<String>,val groupTitle:String)

/** What the native pots read and do (NativeTextPlugin; the groups' history is the journal, the wallet decides). */
internal interface PotsSource {
    val me:String
    fun alive():Boolean
    /** Off Main, its own thread. */
    fun run(task:Runnable):Boolean
    /** Off Main: the pots of [group] (null: every group) this account is in, read fresh from the groups' history. */
    fun pots(group:Long?):List<PotItem>
    /** Off Main: one pot's state (PotState json: config, joins, proposals, deposits, activation, declined); null: unknown here. */
    fun snapshot(hash:String,group:Long):JSONObject?
    /** Off Main: the pot on chain (PotBridgePolicy.chainStatus; the network). */
    fun chain(hash:String,group:Long):JSONObject?
    /** Off Main: how many of this pot's approved events wait to reach the group. */
    fun pendingDelivery(hash:String):Int
    /** Off Main: each account's name as this account knows it. */
    fun names(group:Long,accounts:List<String>):Map<String,String>
    /** Off Main: the payout addresses the members' own signed cards gave this phone, each to its member's name. */
    fun labels(group:Long,members:List<String>):Map<String,String>
    /** Off Main: the group's members now, null when it is not open to this account. */
    fun groupMembers(group:Long):List<String>?
    /** Main: a pot's saved copy picked from the phone (pots.js «Восстановить из конфигурации»), every event checked before any
     * is kept; [done] gets the pot (hash, group) or the reason it was not taken. */
    fun restore(done:(Result<Pair<String,Long>>)->Unit)
    /** Main: the wallet's step [action] for the pot [hash] ([config]: a new pot's) - its own screen decides and signs. */
    fun act(action:String,hash:String?,group:Long,txID:String?,config:JSONObject?)
}

/** A group's shared pots, the page's pots.js and
 * pot-view.js natively - the list, a new pot (3-5 members, the votes a payout needs) and a pot's page: its balance and
 * state, the decisions waiting for this member, the others' and the history, who decides, the terms and the backup. A vote
 * and every money step is the wallet's own screen (the signed pot events of pot-protocol.js, unchanged); this screen counts
 * nothing in place of signatures. Main thread. */
internal class NativePotsScreen private constructor(activity:ComponentActivity,private val source:PotsSource,private val forGroup:Long?,
                                                     onClosed:()->Unit):NativeSettingsCover(activity,R.string.pot_title,onClosed) {
    companion object {
        fun show(activity:ComponentActivity,source:PotsSource,group:Long?,onClosed:()->Unit)=NativePotsScreen(activity,source,group,onClosed).also { it.mount() }
        private const val NETWORK="tron-usdt-nile"
        /** pot-protocol.js potAmount: the smallest units (6 decimals) as a number. */
        fun amount(value:String?):String {
            if(value==null || !Regex("[0-9]{1,78}").matches(value))return "—"
            val n=java.math.BigInteger(value);val (whole,part)=n.divideAndRemainder(java.math.BigInteger.valueOf(1_000_000))
            return whole.toString()+if(part.signum()==0)"" else "."+part.toString().padStart(6,'0').trimEnd('0')
        }
    }
    private enum class Page { LIST, CREATE, POT }
    private var page=Page.LIST
    private var items:List<PotItem>?=null
    private var open:PotItem?=null
    private var snapshot:JSONObject?=null
    private var chain:JSONObject?=null
    private var names:Map<String,String> = emptyMap()
    private var labels:Map<String,String> = emptyMap()
    private var present:List<String>?=null
    private var pending=0
    private var error=""
    private var chainChecking=false
    private var chainAttempts=0
    /** The chain check under way is for this opening only (review 2026-10-25: another pot's answer never blocks this one). */
    private var chainRun=0
    private val chainAgain=Runnable { if(!isClosed && page==Page.POT)checkChain() }

    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    override fun start()=readList()
    // Back from the wallet's screen: its approved event goes to the group (a moment), then the pot is read again.
    override fun resumed() { main.postDelayed({ if(!isClosed)reread() },1200);main.postDelayed({ if(!isClosed)reread() },4000) }
    override fun back():Boolean {
        if(page==Page.LIST)return false
        page=Page.LIST;main.removeCallbacks(chainAgain);retitle(s(R.string.pot_title));readList();return true
    }
    private fun reread() { if(page==Page.POT)open?.let { readPot(it) } else if(page==Page.LIST)readList() }

    // ---- the list ----
    private fun readList() {
        items=null;render()
        load({ source.pots(forGroup) }) { got -> items=got ?: emptyList();if(page==Page.LIST)render() }
    }
    override fun render() {
        body.removeAllViews()
        when(page) { Page.LIST -> renderList();Page.CREATE -> renderCreate();Page.POT -> renderPot() }
    }
    private fun renderList() {
        val list=items
        if(list==null) { note(s(R.string.pot_loading));return }
        val card=group(null)
        for(p in list) row(card,p.name,s(R.string.pot_row_sub,p.threshold,p.members.size,p.groupTitle),null) { openPot(p) }
        if(list.isEmpty())note(s(R.string.pot_none))
        val actions=group(null)
        forGroup?.let { g ->
            row(actions,s(R.string.pot_create),null,null) { startCreate(g) }
            row(actions,s(R.string.pot_scan),null,null) { readList() }
        }
        row(actions,s(R.string.pot_restore),null,null) { restore() }
    }

    private fun restore() {
        source.restore { r ->
            if(isClosed)return@restore
            r.onFailure { toast(it.message ?: s(R.string.pot_restore_bad)) }.onSuccess { (hash,g) ->
                load({ source.pots(g).firstOrNull { it.hash==hash } }) { p -> if(p!=null)openPot(p) else readList() } }
        }
    }
    // ---- a new pot ----
    private var members:List<String> = emptyList()
    private var chosen=LinkedHashSet<String>()
    private var votes=2
    private var potName=""
    private fun startCreate(g:Long) {
        load({ source.groupMembers(g)?.let { m -> m to source.names(g,m) } }) { got ->
            if(got==null) { toast(s(R.string.pot_group_gone));return@load }
            val (m,n)=got
            if(m.size<3) { toast(s(R.string.pot_need3));return@load }
            members=listOf(source.me)+m.filter { it!=source.me };names=n
            chosen=LinkedHashSet(if(members.size<=5)members else listOf(source.me));votes=2;potName=s(R.string.pot_default_name)
            page=Page.CREATE;retitle(s(R.string.pot_new));render()
        }
    }
    private fun renderCreate() {
        val g=forGroup ?: return
        body.addView(ui.text(s(R.string.pot_for),13f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(12),ui.dp(4),ui.dp(6)) })
        body.addView(EditText(activity).apply {
            setText(potName);setSingleLine(true);textSize=17f;setTextColor(ui.ink);filters=arrayOf(android.text.InputFilter.LengthFilter(32))
            typeface=ui.bodyFont // UI audit 2026-11-01: the app's Golos, not the system font.
            background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=ui.dp(14).toFloat() };setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12))
            addTextChangedListener(object:android.text.TextWatcher {
                override fun afterTextChanged(e:android.text.Editable?) { potName=e?.toString().orEmpty() }
                override fun beforeTextChanged(a:CharSequence?,b:Int,c:Int,d:Int) {}
                override fun onTextChanged(a:CharSequence?,b:Int,c:Int,d:Int) {}
            })
        })
        // No notes on this page; the rule shows itself in «N из M».
        body.addView(ui.text(s(R.string.pot_who),13f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(16),ui.dp(4),ui.dp(6)) })
        val people=group(null)
        for(m in members) people.addView(CheckBox(activity).apply {
            text=if(m==source.me)s(R.string.chats_you) else names[m] ?: (m.take(9)+"…");textSize=16f;setTextColor(ui.ink)
            isChecked=m in chosen;isEnabled=m!=source.me && (m in chosen || chosen.size<5);minHeight=ui.dp(52);setPadding(ui.dp(8),0,ui.dp(8),0)
            buttonTintList=android.content.res.ColorStateList.valueOf(ui.accent)
            setOnCheckedChangeListener { _,on -> if(on)chosen.add(m) else chosen.remove(m);if(votes>=chosen.size)votes=2;render() }
        },LinearLayout.LayoutParams(-1,-2))
        body.addView(ui.text(s(R.string.pot_votes),13f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(16),ui.dp(4),ui.dp(6)) })
        val count=chosen.size
        if(count<3)note(s(R.string.pot_pick3)) else body.addView(LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL
            for(n in 2 until count) addView(ui.text(s(R.string.pot_n_of,n,count),14f).apply {
                val on=n==votes;setPadding(ui.dp(14),ui.dp(8),ui.dp(14),ui.dp(8));if(on)setTextColor(NativeChatListView.ACCENT_INK)
                background=GradientDrawable().apply { setColor(if(on)ui.accent else ui.surface2);cornerRadius=ui.dp(16).toFloat() }
                isClickable=true;contentDescription=text.toString()+if(on)", "+s(R.string.notif_on) else ""
                setOnClickListener { votes=n;render() }
            },LinearLayout.LayoutParams(-2,-2).apply { rightMargin=ui.dp(8) })
        })
        body.addView(ui.button(s(R.string.pot_continue)) {
            if(busy)return@button
            val selected=chosen.toList().sorted()
            if(selected.size !in 3..5 || votes !in 2 until selected.size) { toast(s(R.string.pot_pick3));return@button }
            val id=android.util.Base64.encodeToString(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) },
                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
            val config=JSONObject().put("v",2).put("network",NETWORK).put("potId",id).put("groupId",g)
                .put("name",potName.trim().ifEmpty { s(R.string.pot_default_name) }).put("creator",source.me)
                .put("members",JSONArray(selected)).put("threshold",votes)
            source.act("create",null,g,null,config)
            page=Page.LIST;retitle(s(R.string.pot_title));readList()
        },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(16) })
    }

    // ---- a pot ----
    private fun openPot(p:PotItem) {
        open=p;snapshot=null;chain=null;error="";chainAttempts=0;chainRun++;chainChecking=false;main.removeCallbacks(chainAgain)
        page=Page.POT;retitle(p.name);render();readPot(p)
    }
    private fun readPot(p:PotItem) {
        load({
            val snap=source.snapshot(p.hash,p.group)
            Triple(snap,source.pendingDelivery(p.hash),Triple(source.names(p.group,p.members),source.labels(p.group,p.members),source.groupMembers(p.group)))
        }) { got ->
            if(open!==p)return@load
            if(got==null) { error=s(R.string.pot_failed);render();return@load }
            snapshot=got.first;pending=got.second;names=got.third.first;labels=got.third.second;present=got.third.third
            render()
            if(snapshot?.opt("activation") is JSONObject && chain==null && !chainChecking)checkChain()
        }
    }
    private fun checkChain() {
        val p=open ?: return
        if(chainChecking)return
        chainChecking=true;chainAttempts++;main.removeCallbacks(chainAgain);render()
        val turn=++chainRun
        if(!run(Runnable { val r=runCatching { source.chain(p.hash,p.group) }
                main.post {
                    if(turn!=chainRun)return@post
                    chainChecking=false
                    if(isClosed || open!==p)return@post
                    r.onSuccess { chain=it;error="" }.onFailure { chain=null;error=it.message ?: s(R.string.pot_failed) }
                    render()
                    if(chain?.optString("phase")=="activation_pending" && chainAttempts<8)main.postDelayed(chainAgain,minOf(4000L*chainAttempts,15_000L))
                } }))chainChecking=false
    }
    private fun list(a:JSONArray?)=(0 until (a?.length() ?: 0)).map { a!!.optString(it) }
    private fun name(key:String)=names[key] ?: (key.take(9)+"…")
    private fun renderPot() {
        val p=open ?: return
        val st=snapshot
        if(st==null) { note(if(error.isNotEmpty())error else s(R.string.pot_verifying));return }
        val config=st.optJSONObject("config")
        if(config==null) { note(s(R.string.pot_missing));return }
        val me=source.me
        val potMembers=list(config.optJSONArray("members"));val threshold=config.optInt("threshold");val creator=config.optString("creator")
        val joins=st.optJSONObject("joins") ?: JSONObject();val declined=list(st.optJSONArray("declined"))
        val activation=st.optJSONObject("activation")
        val chain=if(activation==null)null else this.chain
        val mine=me in potMembers;val joined=joins.has(me)
        val confirmed=potMembers.count { joins.has(it) };val ready=confirmed==potMembers.size && declined.isEmpty()
        val pendingPhase=chain?.optString("phase")=="activation_pending";val failedPhase=chain?.optString("phase")=="activation_failed"
        val hasBalance=chain?.optBoolean("protected")==true
        val now=System.currentTimeMillis()
        val status=when {
            pendingPhase -> s(R.string.pot_st_pending);failedPhase -> s(R.string.pot_st_failed);hasBalance -> s(R.string.pot_st_ready)
            activation!=null -> s(R.string.pot_st_checking);declined.isNotEmpty() -> s(R.string.pot_st_declined)
            ready -> s(if(me==creator)R.string.pot_st_to_activate else R.string.pot_st_creator)
            else -> s(R.string.pot_st_members,confirmed,potMembers.size)
        }
        // The pot's card: its name with a small «Тест · Nile», the balance, the state, the rule;
        // the fees' reserve only once there is a balance.
        body.addView(LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(18),ui.dp(16),ui.dp(18),ui.dp(16))
            background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=ui.dp(18).toFloat() }
            addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=android.view.Gravity.CENTER_VERTICAL
                addView(ui.text(config.optString("name"),18f,true),LinearLayout.LayoutParams(0,-2,1f))
                addView(ui.text(s(R.string.wp_test_chip),12f).apply { setTextColor(ui.accent);setPadding(ui.dp(10),ui.dp(4),ui.dp(10),ui.dp(4))
                    background=GradientDrawable().apply { setColor(ui.surface2);cornerRadius=ui.dp(12).toFloat() } }) })
            addView(ui.text((if(hasBalance)amount(chain!!.optString("balance")) else "—")+" USDT",28f,true).apply { setPadding(0,ui.dp(6),0,ui.dp(4)) })
            addView(ui.text(status,15f))
            addView(ui.text(s(R.string.wp_rule_short,threshold,potMembers.size),13f,secondary=true).apply { setPadding(0,ui.dp(4),0,0) })
            if(hasBalance)addView(ui.text(s(R.string.pot_fee,amount(chain!!.optString("trx"))),13f,secondary=true))
        },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8) })
        if(pendingPhase)note(s(R.string.pot_activation_sent))
        if(pending>0)note(s(R.string.pot_waiting_group,pending))
        if(error.isNotEmpty())body.addView(ui.text(error,14f).apply { setTextColor(ui.danger);setPadding(ui.dp(4),ui.dp(8),ui.dp(4),0) })
        // The main steps.
        // The first step that is this member's to take is the page's accent button; the others stay rows below it.
        var lead:Pair<String,Int>?=null
        if(mine && !joined && activation==null && me !in declined)lead="join" to R.string.pot_join
        else if(mine && joined && activation==null && me==creator && ready)lead="activate" to R.string.pot_activate
        else if(mine && joined && activation!=null && hasBalance)lead="propose" to R.string.pot_propose
        lead?.let { (action,label) -> body.addView(ui.button(s(label)) { if(!busy)source.act(action,p.hash,p.group,null,null) }.apply {
            background=ui.pressable(26,ui.accent);setTextColor(ui.accentInk) },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(14) }) }
        val steps=group(null)
        fun step(action:String,label:Int,tx:String?=null) { if(lead?.first==action)return
            row(steps,s(label),null,null,enabled=!busy) { source.act(action,p.hash,p.group,tx,null) } }
        if(mine && !joined && activation==null && me !in declined) { step("join",R.string.pot_join);step("decline",R.string.pot_decline) }
        if(mine && joined && activation==null && me==creator && ready)step("activate",R.string.pot_activate)
        if(activation!=null && hasBalance)step("inspect",R.string.pot_deposit)
        if(mine && joined && activation!=null && hasBalance)step("propose",R.string.pot_propose)
        if(pendingPhase && me==creator && now-activation!!.optLong("createdAt")>=90_000)step("broadcast",R.string.pot_check_broadcast,activation.optString("txID"))
        if(activation!=null)row(steps,s(if(chainChecking)R.string.pot_checking_chain else R.string.pot_check),null,null,enabled=!chainChecking) { chainAttempts=0;checkChain() }
        if(steps.childCount==0)body.removeView(steps)
        // The payouts: the decisions waiting for this member first, then the others', then the history.
        val transactions=chain?.optJSONObject("transactions") ?: JSONObject()
        val proposals=(0 until (st.optJSONArray("proposals")?.length() ?: 0)).mapNotNull { st.optJSONArray("proposals")!!.optJSONObject(it) }
        fun finished(x:JSONObject)=transactions.optString(x.optString("txID")) in setOf("confirmed","failed")
        val openOnes=proposals.filter { it.optLong("expiration")>now && !finished(it) }
        val voter=mine && joined && activation!=null
        fun signers(x:JSONObject)=list(x.optJSONArray("signers"))
        fun against(x:JSONObject)=list(x.optJSONArray("declinedBy"))
        fun needsMe(x:JSONObject)=voter && signers(x).size<threshold && me !in signers(x) && me !in against(x)
        val decide=openOnes.filter(::needsMe);val others=openOnes.filter { !needsMe(it) }
        if(decide.isNotEmpty()) { section(s(R.string.pot_decide,decide.size));decide.forEach { proposal(p,it,threshold,potMembers.size,true,voter) } }
        if(others.isNotEmpty()) { section(s(R.string.pot_others));others.forEach { proposal(p,it,threshold,potMembers.size,false,voter) } }
        val deposits=(0 until (st.optJSONArray("deposits")?.length() ?: 0)).mapNotNull { st.optJSONArray("deposits")!!.optJSONObject(it) }
        val ended=proposals.filter { it !in openOnes }
        if(ended.isNotEmpty() || deposits.isNotEmpty()) {
            section(s(R.string.pot_history))
            // Newest first; a payout by when it was proposed, a deposit by when it was made.
            val history=ended.map { Triple(it.optLong("createdAt").takeIf { t -> t>0 } ?: it.optLong("expiration"),false,it) } +
                deposits.map { Triple(it.optLong("createdAt"),true,it) }
            for((_,isDeposit,x) in history.sortedByDescending { it.first }) if(isDeposit)deposit(p,x,transactions) else payout(x,transactions,threshold)
        }
        if(activation!=null && hasBalance && openOnes.isEmpty() && ended.isEmpty() && deposits.isEmpty())note(s(R.string.pot_no_payouts))
        // Who decides.
        val who=group(R.string.pot_who_decides)
        val away=present?.let { now -> potMembers.filter { it !in now } }.orEmpty()
        for((i,k) in potMembers.withIndex()) {
            if(i>0)who.addView(android.view.View(activity).apply { setBackgroundColor(NativeChatListView.SEP) },LinearLayout.LayoutParams(-1,maxOf(1,ui.dp(1)/2)).apply { leftMargin=ui.dp(14) })
            who.addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12))
                addView(ui.text(if(k==me)s(R.string.chats_you) else name(k),16f)) // «Вы» once (it read «Вы · вы»)
                addView(ui.text(s(when { k in away -> R.string.pot_away;joins.has(k) -> R.string.pot_joined;k in declined -> R.string.pot_declined_one;else -> R.string.pot_invited }),13f,secondary=true)) })
        }
        val more=group(null)
        row(more,s(R.string.pot_terms),null,null) { source.act("terms",p.hash,p.group,null,null) }
        row(more,s(R.string.pot_export),null,null) { source.act("export",p.hash,p.group,null,null) }
    }
    private fun section(title:String)=body.addView(ui.text(title,13f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(18),ui.dp(4),ui.dp(6)) })
    private fun card():LinearLayout=LinearLayout(activity).apply {
        orientation=LinearLayout.VERTICAL;setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(14))
        background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=ui.dp(18).toFloat() }
    }.also { body.addView(it,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=ui.dp(8) }) }
    private fun recipient(address:String)=labels[address] ?: address
    private fun timeOf(ms:Long)=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT).format(java.util.Date(ms))
    private fun facts(c:LinearLayout,x:JSONObject,threshold:Int) {
        val signers=list(x.optJSONArray("signers"));val against=list(x.optJSONArray("declinedBy")).filter { it !in signers }
        c.addView(ui.text(amount(x.optString("amount"))+" test USDT",18f,true))
        c.addView(ui.text(s(R.string.pot_recipient,recipient(x.optString("to"))),14f).apply { setTextIsSelectable(true) })
        x.optString("purpose").takeIf { it.isNotEmpty() }?.let { c.addView(ui.text(it,14f)) }
        if(x.has("reserve"))c.addView(ui.text(s(R.string.pot_reserve,amount(x.opt("reserve")?.toString())),13f,secondary=true))
        x.optString("actor").takeIf { it.isNotEmpty() }?.let { c.addView(ui.text(s(R.string.pot_proposed_by,name(it)),13f,secondary=true)) }
        c.addView(ui.text(s(R.string.pot_supported,signers.size,threshold)+if(signers.isNotEmpty())": "+signers.joinToString(", ") { name(it) } else "",13f,secondary=true))
        if(against.isNotEmpty())c.addView(ui.text(s(R.string.pot_against,against.joinToString(", ") { name(it) }),13f,secondary=true))
    }
    private fun button(c:LinearLayout,label:String,primary:Boolean,tap:()->Unit) = c.addView(ui.text(label,15f).apply {
        gravity=Gravity.CENTER;setPadding(ui.dp(14),ui.dp(10),ui.dp(14),ui.dp(10));minHeight=ui.dp(44)
        if(primary)setTextColor(NativeChatListView.ACCENT_INK)
        background=GradientDrawable().apply { setColor(if(primary)ui.accent else ui.surface2);cornerRadius=ui.dp(14).toFloat() }
        isClickable=true;setOnClickListener { if(!busy && !isClosed)tap() }
    },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8) })
    private fun proposal(p:PotItem,x:JSONObject,threshold:Int,count:Int,decide:Boolean,voter:Boolean) {
        val c=card();facts(c,x,threshold)
        val me=source.me;val tx=x.optString("txID")
        val signers=list(x.optJSONArray("signers"));val against=list(x.optJSONArray("declinedBy"))
        c.addView(ui.text(s(R.string.pot_decide_before,timeOf(x.optLong("expiration"))),12f,secondary=true).apply { setPadding(0,ui.dp(4),0,0) })
        if(decide) {
            button(c,s(R.string.pot_sign),true) { source.act("sign",p.hash,p.group,tx,null) }
            button(c,s(R.string.pot_reject),false) { source.act("reject",p.hash,p.group,tx,null) }
            c.addView(ui.text(if(signers.size+1>=threshold)s(R.string.pot_last_vote) else s(R.string.pot_goes_when,threshold,count),13f,secondary=true).apply { setPadding(0,ui.dp(6),0,0) })
            return
        }
        val enough=signers.size>=threshold
        val left=(snapshot?.optJSONObject("config")?.optJSONArray("members")?.let { list(it) } ?: emptyList()).count { it !in signers && it !in against }
        c.addView(ui.text(s(when { enough -> R.string.pot_enough;signers.size+left<threshold -> R.string.pot_short;else -> R.string.pot_waiting_others }),14f).apply { setPadding(0,ui.dp(4),0,0) })
        if(enough && voter)button(c,s(R.string.pot_send),true) { source.act("broadcast",p.hash,p.group,tx,null) }
        if(!enough && voter && me in against && me !in signers)button(c,s(R.string.pot_sign_after),false) { source.act("sign",p.hash,p.group,tx,null) }
        if(me in signers)c.addView(ui.text(s(R.string.pot_you_supported),13f,secondary=true))
        else if(me in against)c.addView(ui.text(s(R.string.pot_you_declined),13f,secondary=true))
    }
    private fun payout(x:JSONObject,transactions:JSONObject,threshold:Int) {
        val c=card()
        c.addView(ui.text(s(R.string.pot_payout,amount(x.optString("amount"))),16f,true))
        c.addView(ui.text(s(R.string.pot_recipient,recipient(x.optString("to"))),14f).apply { setTextIsSelectable(true) })
        x.optString("purpose").takeIf { it.isNotEmpty() }?.let { c.addView(ui.text(it,14f)) }
        c.addView(ui.text(s(when(transactions.optString(x.optString("txID"))) { "confirmed" -> R.string.pot_sent_ok;"failed" -> R.string.pot_sent_failed;else -> R.string.pot_time_over }),14f))
        c.addView(ui.text(s(R.string.pot_supported,list(x.optJSONArray("signers")).size,threshold),13f,secondary=true))
    }
    private fun deposit(p:PotItem,x:JSONObject,transactions:JSONObject) {
        val c=card();val state=transactions.optString(x.optString("txID"))
        c.addView(ui.text(s(R.string.pot_deposit_row,amount(x.optString("amount"))),16f,true))
        x.optString("actor").takeIf { it.isNotEmpty() }?.let { c.addView(ui.text(s(R.string.pot_from,name(it)),13f,secondary=true)) }
        c.addView(ui.text(s(when(state) { "confirmed" -> R.string.pot_deposit_ok;"failed" -> R.string.pot_deposit_failed;else -> R.string.pot_deposit_wait }),14f))
        if(x.optString("actor")==source.me && state !in setOf("confirmed","failed"))button(c,s(R.string.pot_retry),false) { source.act("broadcast",p.hash,p.group,x.optString("txID"),null) }
    }
    override fun close() { main.removeCallbacks(chainAgain);super.close() }
}
