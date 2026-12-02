package com.skammessenger.chats

import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.R
import com.skammessenger.spaces.SpaceEdit
import com.skammessenger.spaces.SpaceManifest
import com.skammessenger.spaces.SpaceManifest.Channel
import com.skammessenger.spaces.SpaceManifest.Kind
import com.skammessenger.spaces.SpaceManifest.Level
import com.skammessenger.spaces.SpaceManifest.Perm

/** What «Пространства» reads and does (NativeTextPlugin over the same native methods the page called). Off Main ([run]):
 * everything but [openGroup], [openChat], [joinVoice], [pay] and [atRoot]. A refusal throws (its message is shown). */
internal interface SpacesSource {
    val me:String
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    /** The spaces this account is in: each its signed document as kept (SpaceManifestWire). */
    fun manifests():List<SpaceManifest>
    /** This account's contacts and the people it has chats with. */
    fun people():List<Invitee>
    fun name(account:String):String
    fun newSpaceId():String
    /** A new group of this account; its number. */
    fun createGroup(name:String):Long
    /** The draft ({space, base, name, categories, roles, channels, members}) published: each channel's group made to hold
     * exactly who sees it (the missing invited first, the ones who no longer see it taken out after); how many phones did
     * not take it now. */
    fun publish(draft:JSONObject):Int
    /** How many of the last publish's rights changes (who writes, who moderates) did not go through now. */
    fun rightsLeft():Int = 0
    /** The owner of [group] as this phone knows it (null: not known). */
    fun groupOwner(group:Long):String?
    /** The spaces list's whole read: this account's spaces, everyone's names in them and each channel group's owner. One
     * step. */
    fun overview():Triple<List<SpaceManifest>,Map<String,String>,Map<Long,String?>> {
        val all=manifests().filter { it.owner==me || me in it.members }
        val names=all.flatMap { listOf(it.owner)+it.members.keys }.toSet().associateWith { runCatching { name(it) }.getOrDefault(it.take(8)+"…") }
        return Triple(all,names,all.flatMap { m -> m.channels.map { it.group } }.associateWith { runCatching { groupOwner(it) }.getOrNull() })
    }
    fun openGroup(group:Long)
    /** The chat with [peer]. */
    fun openChat(peer:String) {}
    fun joinVoice(space:String,group:Long)
    /** {terms, sales, journal} of the owner's own space, or null. */
    fun book(space:String):JSONObject?
    fun setTerms(space:String,terms:JSONObject,sales:JSONObject)
    fun checkPayouts(space:String):Int
    /** {lines, noAddress, token}. */
    fun preparePayout(space:String,period:String,members:List<String>):JSONObject
    fun otherPhones():Int
    /** The wallet pays the planned lines of [token]. */
    fun pay(space:String,token:String)
    fun resend()
    /** Main: the list - the tab's own page - is on top ([root]: the tab bar goes over it), or a page past it. */
    fun atRoot(root:Boolean) {}
}

/** Micro-USDT and basis points as the page's spaces.js reads and writes them. */
internal object SpaceMoney {
    private const val MICRO=1_000_000L
    fun parse(text:String):Long? {
        val s=text.replace(Regex("[\\s  ]"),"").replace(",",".")
        if(!Regex("^[0-9]{1,9}(\\.[0-9]{0,6})?$").matches(s))return null
        val parts=s.split(".");return parts[0].toLong()*MICRO+(parts.getOrNull(1).orEmpty().padEnd(6,'0').toLongOrNull() ?: 0L)
    }
    fun format(micro:Long):String {
        val whole=micro/MICRO;val frac=(micro%MICRO).toString().padStart(6,'0').trimEnd('0')
        val w=java.text.NumberFormat.getIntegerInstance(java.util.Locale("ru")).format(whole)
        return if(frac.isEmpty())w else "$w,$frac"
    }
    /** Salary plus the share of the sales, fractions dropped (Payroll.plan). */
    fun pay(terms:JSONObject?,sales:Long)=(terms?.optLong("salary") ?: 0L)+sales*(terms?.optLong("share") ?: 0L)/10_000
}

/** «Пространства» natively, as the canvas «SKAM — Пространства» draws them (08-spaces-ui.md): the
 * tab's list of spaces, a new one in three steps, a space as Discord's - folds of text and voice channels, each shown only
 * to the roles that see it - its members, its roles and what each role may in each channel (hidden, reads, writes; in a
 * voice channel hidden, listens, speaks) and with messages, and the owner's payroll. Only the owner changes a space (its
 * document is the owner's signature). Main thread. */
internal class NativeSpacesScreen private constructor(activity:ComponentActivity,private val source:SpacesSource,private val tab:Boolean,onClosed:()->Unit):
    SpaceCover<NativeSpacesScreen.Page>(activity,NativeSpacesScreen.Page.Spaces,onClosed) {
    companion object {
        /** [tab]: opened from the tab bar (the list is the tab's page, the bar over it), else from Settings. */
        fun show(activity:ComponentActivity,source:SpacesSource,tab:Boolean=false,onClosed:()->Unit)=NativeSpacesScreen(activity,source,tab,onClosed).also { it.mount() }
        private var lastResend=0L
        private fun month(offset:Int):String { val c=java.util.Calendar.getInstance();c.set(java.util.Calendar.DAY_OF_MONTH,1);c.add(java.util.Calendar.MONTH,offset)
            return String.format(java.util.Locale.ROOT,"%04d-%02d",c.get(java.util.Calendar.YEAR),c.get(java.util.Calendar.MONTH)+1) }
        private const val NAME_MAX=40
    }
    sealed class Page {
        object Spaces:Page()
        data class Create(val step:Int):Page()
        data class Home(val space:String):Page()
        data class Members(val space:String):Page()
        data class Member(val space:String,val account:String):Page()
        data class Roles(val space:String):Page()
        data class RoleEdit(val space:String,val role:String?):Page()
        data class Payroll(val space:String):Page()
    }
    private var spaces:List<SpaceManifest>?=null
    private var failed:String?=null
    private val names=HashMap<String,String>()
    private val owners=HashMap<Long,String?>()
    private var people:List<Invitee>?=null
    private val folds=activity.getSharedPreferences("skam_space_folds",android.content.Context.MODE_PRIVATE)

    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    override fun start() {
        reload()
        // Sent again to members who joined since, at most once a minute (spaces.js resendSoon).
        val now=android.os.SystemClock.elapsedRealtime()
        if(now-lastResend>=60_000L) { lastResend=now;run(Runnable { runCatching { source.resend() } }) }
    }
    override fun resumed() { val p=page;if(p is Page.Payroll && !busy)space(p.space)?.let { checked=false;readBook(it) } }
    override fun shown(page:Page) { if(tab)source.atRoot(page==Page.Spaces) }
    override fun raised() { if(tab && page==Page.Spaces)source.atRoot(true) }
    /** The tab chosen again (NativeTextPlugin's tab bar): the list read again (emulators 2026-11-19: a space that arrived
     * meanwhile stayed unseen until SKAM started again). */
    fun tabChosen() { if(tab && page==Page.Spaces && !busy)reload() }
    override fun leaving(page:Page,next:Page?):Boolean {
        if(page !is Page.RoleEdit || (next!=null && depthOf(next)>depthOf(page)) || !roleDirty())return false
        confirm(s(R.string.sp_leave_title),s(R.string.sp_leave_text),s(R.string.sp_leave),"alert") { editing=null;dropTop() }
        return true
    }
    private fun depthOf(p:Page)=when(p) { Page.Spaces -> 0;is Page.Create -> 1;is Page.Home -> 1;is Page.Members,is Page.Roles,is Page.Payroll -> 2
        is Page.Member,is Page.RoleEdit -> 3 }

    private fun space(id:String)=spaces?.firstOrNull { it.space==id }
    private fun name(pk:String)=if(pk==source.me)s(R.string.sp_you) else names[pk] ?: (pk.take(8)+"…")
    /** The text a member's photo letter comes from: this account's own name, never «Вы» (2026-11-19). */
    private fun faceName(pk:String)=if(pk==source.me)names[pk] ?: name(pk) else name(pk)
    private fun firstName(pk:String)=name(pk).trim().split(' ').firstOrNull { it.isNotEmpty() } ?: name(pk)
    private val collator=java.text.Collator.getInstance(java.util.Locale("ru"))
    private fun sortedMembers(m:SpaceManifest)=m.members.keys.sortedWith(compareBy(collator) { name(it) })
    private fun owns(m:SpaceManifest)=m.owner==source.me

    private fun reload(then:()->Unit={}) {
        load({ source.overview() }) { r ->
            r.getOrNull()?.let { (all,got,own) -> names.putAll(got);owners.putAll(own);spaces=all;failed=null }
            r.exceptionOrNull()?.let { failed=it.message?.takeIf { m -> m.length<160 } ?: s(R.string.sp_load_failed) }
            render();then()
        }
    }
    /** [next] published as the space's next revision, then everything read again and [after]. */
    private fun publish(next:SpaceManifest,done:String?,after:()->Unit={}) {
        val draft=try { next.copy(v=if(next.needsV2()) SpaceManifest.VERSION else 1).validate();draftOf(next) }
            catch(_:SpaceManifest.Invalid) { toast(s(R.string.sp_save_failed),"alert");return }
        if(!SpaceEdit.reachesEveryone(next)) { toast(s(R.string.sp_reach_everyone),"alert");return }
        var later=0;var rights=0
        work({ later=source.publish(draft);rights=source.rightsLeft() },s(R.string.sp_save_failed)) { ok ->
            if(!ok) { reload();return@work }
            reload {
                when { rights>0 -> toast(s(R.string.sp_rights_later),"clock");later>0 -> toast(s(R.string.sp_later),"clock");done!=null -> toast(done) }
                after()
            }
        }
    }
    private fun draftOf(m:SpaceManifest)=JSONObject().put("space",m.space).put("base",m.revision).put("name",m.name)
        .put("categories",JSONArray().apply { for(c in m.categories)put(JSONObject().put("id",c.id).put("name",c.name)) })
        .put("roles",JSONArray().apply { for(r in m.roles)put(JSONObject().put("id",r.id).put("name",r.name).put("color",r.color).put("perms",r.perms)
            .put("access",JSONObject().apply { for((k,v) in r.access)put(k,v.name.lowercase()) })) })
        .put("channels",JSONArray().apply { for(c in m.channels)put(JSONObject().put("id",c.id).put("group",c.group).put("name",c.name)
            .put("kind",c.kind.name.lowercase()).put("roles",JSONArray().apply { c.roles.forEach { put(it) } }).put("category",c.category ?: JSONObject.NULL)) })
        .put("members",JSONObject().apply { for((k,v) in m.members)put(k,v) })

    override fun draw(page:Page) {
        when(page) {
            Page.Spaces -> list()
            is Page.Create -> when(page.step) { 1 -> createName();2 -> createPeople();else -> created() }
            is Page.Home -> space(page.space)?.let { home(it) } ?: gone()
            is Page.Members -> space(page.space)?.let { members(it) } ?: gone()
            is Page.Member -> space(page.space)?.let { member(it,page.account) } ?: gone()
            is Page.Roles -> space(page.space)?.let { roles(it) } ?: gone()
            is Page.RoleEdit -> if(space(page.space)!=null)roleEditor(page.role) else gone()
            is Page.Payroll -> space(page.space)?.let { payroll(it) } ?: gone()
        }
    }
    /** The space is no longer this account's (removed, or not read yet). */
    private fun gone() {
        headBack()
        if(spaces==null) { body.addView(sp.text(s(R.string.mod_loading),15f,0,ui.muted).apply { setPadding(ui.dp(24),ui.dp(16),ui.dp(24),0) });return }
        body.addView(sp.text(s(R.string.sp_gone),15f,0,ui.muted).apply { setPadding(ui.dp(24),ui.dp(16),ui.dp(24),0) })
    }

    // ---------- shared pieces ----------
    private fun lp(w:Int=-1,h:Int=-2,l:Int=0,t:Int=0,r:Int=0,b:Int=0)=LinearLayout.LayoutParams(w,h).apply { setMargins(ui.dp(l),ui.dp(t),ui.dp(r),ui.dp(b)) }
    /** [v] into the page with these margins, at the size it asked for (a field's 56, a button's 52), else across. */
    private fun add(v:View,l:Int=12,t:Int=0,r:Int=l,b:Int=0)=body.addView(v,keep(v,l,t,r,b))
    private fun keep(v:View,l:Int=0,t:Int=0,r:Int=0,b:Int=0):LinearLayout.LayoutParams {
        val asked=v.layoutParams as? LinearLayout.LayoutParams
        return lp(w=asked?.width ?: -1,h=asked?.height ?: -2,l=l,t=t,r=r,b=b)
    }
    /** UI audit 2026-11-01 (the titles jumped while the tabs paged): the tab's title exactly as Chats' (NativeChatListView: 30
     * css at its scale, semibold, -.022em, its head's padding and its 40 css row of buttons, the title centred in it). */
    private fun h1(text:String) {
        fun css(v:Float)=NativeChatListView.css(activity,v).toInt()
        head.setPadding(css(18f),css(14f),css(16f),css(10f))
        head.addView(ui.text(text,30f,bold=true).apply { textSize=30f*NativeChatListView.SCALE;letterSpacing=-.022f;maxLines=1
            ellipsize=android.text.TextUtils.TruncateAt.END;gravity=Gravity.CENTER_VERTICAL;minHeight=css(40f)
            ViewCompat.setAccessibilityHeading(this,true) },LinearLayout.LayoutParams(0,-2,1f))
    }
    private fun steps(at:Int) {
        val bars=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
        for(i in 1..3)bars.addView(View(activity).apply { background=sp.round(if(i<=at)ui.accent else SpaceUi.TRACK,sp.dpf(2f)) },
            LinearLayout.LayoutParams(0,ui.dp(3),1f).apply { if(i<3)rightMargin=ui.dp(6) })
        add(bars,20,4)
    }
    private fun stepCount(at:Int)=head.addView(sp.line(s(R.string.sp_step,at,3),13.5f,0,ui.muted).apply { setPadding(ui.dp(14),0,ui.dp(14),0) })
    /** A row in a card: [lead] (an avatar, an icon), its title and subtitle, [end] after. */
    private fun row(title:CharSequence,sub:CharSequence?=null,lead:View?=null,end:View?=null,minHeight:Int=56,titleSize:Float=16.5f,titleWeight:Int=2,
                    titleColor:Int=ui.ink,long:(()->Unit)?=null,tap:(()->Unit)?=null)=LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(16),ui.dp(10),ui.dp(16),ui.dp(10));minimumHeight=ui.dp(minHeight)
        if(lead!=null)addView(lead,(lead.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(-2,-2)).apply { rightMargin=ui.dp(14) })
        val words=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        words.addView(sp.line(title,titleSize,titleWeight,titleColor))
        if(!sub.isNullOrEmpty())words.addView(sp.line(sub,13.5f,0,ui.muted).apply { setPadding(0,ui.dp(2),0,0) })
        addView(words,LinearLayout.LayoutParams(0,-2,1f))
        if(end!=null)addView(end,(end.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(-2,-2)).apply { leftMargin=ui.dp(10) })
        if(tap!=null || long!=null) { isClickable=true;isFocusable=true;background=sp.press(0) }
        tap?.let { t -> setOnClickListener { if(!busy)t() } }
        long?.let { l -> setOnLongClickListener { if(!busy)l();true } }
        contentDescription=listOfNotNull(title.toString(),sub?.toString()).joinToString(", ")
    }
    private fun chevron()=sp.iconView("chevron-right",SpaceUi.CHEVRON,20)
    private fun iconTile(name:String,color:Int=ui.accent,fill:Int=ui.surface2,size:Int=36,radius:Float=12f)=FrameLayout(activity).apply {
        background=sp.round(fill,sp.dpf(radius));importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(sp.iconView(name,color,if(size>=40)22 else 20),FrameLayout.LayoutParams(ui.dp(if(size>=40)22 else 20),ui.dp(if(size>=40)22 else 20),Gravity.CENTER))
        layoutParams=LinearLayout.LayoutParams(ui.dp(size),ui.dp(size))
    }
    private fun peopleCount(n:Int)=plural(R.plurals.sp_people,n)
    private fun roleChip(m:SpaceManifest,account:String,height:Int=22):View =
        if(account==m.owner) sp.ownerChip(s(R.string.sp_owner),height) else m.roleOf(account)?.let { sp.chip(it.name,it.color,height,12f) } ?: View(activity)
    /** The error card (StError): what did not load, «Повторить». */
    private fun failedCard(title:String,retry:()->Unit) {
        val box=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(16),ui.dp(14),ui.dp(14),ui.dp(14))
            background=android.graphics.drawable.GradientDrawable().apply { setColor(SpaceUi.ALERT);cornerRadius=sp.dpf(18f);setStroke(maxOf(1,ui.dp(1)),SpaceUi.ALERT_LINE) }
            accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE }
        box.addView(sp.iconView("alert",ui.danger),lp(w=ui.dp(24),h=ui.dp(24),r=12))
        box.addView(sp.text(title,15f,2),LinearLayout.LayoutParams(0,-2,1f))
        box.addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;setPadding(ui.dp(14),0,ui.dp(14),0)
            background=sp.press(20,ui.ink);isClickable=true;contentDescription=s(R.string.privacy_retry)
            addView(sp.iconView("refresh",ui.ground,18).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=ui.dp(6) })
            addView(sp.line(s(R.string.privacy_retry),14f,2,ui.ground))
            setOnClickListener { retry() } },LinearLayout.LayoutParams(-2,ui.dp(40)))
        add(box,12,8,12,14)
    }

    // ---------- the list (SpacesList, SpacesEmpty, StListLoading) ----------
    private fun list() {
        if(tab)h1(s(R.string.settings_spaces)) else { headBack();headTitle(s(R.string.settings_spaces)) }
        val all=spaces
        if(all==null) {
            if(failed!=null) { failedCard(s(R.string.sp_load_failed)) { failed=null;render();reload() };return }
            val wait=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;contentDescription=s(R.string.sp_loading);accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE }
            for(i in 0 until 3) {
                val c=sp.card().apply { setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(14)) }
                val top=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL }
                top.addView(sp.skeleton(52,52,26f,i*120L))
                val lines=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(14),0,0,0) }
                lines.addView(sp.skeleton(150-i*20,15,8f,i*120L));lines.addView(sp.skeleton(210-i*14,12,8f,i*120L).apply { (layoutParams as LinearLayout.LayoutParams).topMargin=ui.dp(8) })
                top.addView(lines);c.addView(top)
                wait.addView(c,lp(t=if(i==0)8 else 10))
            }
            add(wait)
            return
        }
        if(all.isEmpty()) { empty();return }
        for((i,m) in all.withIndex()) {
            val n=m.members.size+1
            val sub=if(owns(m)) s(R.string.sp_you_own)+" · "+peopleCount(n) else s(R.string.sp_owner_is,name(m.owner))+" · "+n
            val card=sp.card()
            card.addView(row(m.name,sub,sp.avatar(m.name,m.space,52,20f),minHeight=76,tap={ push(Page.Home(m.space)) }).apply { setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(12)) })
            add(card,12,if(i==0)8 else 10)
        }
        val fab=sp.button(s(R.string.sp_create_go),SpaceUi.Kind.PRIMARY,"plus",56) { startCreate() }.apply {
            background=sp.press(18,ui.accent);elevation=sp.dpf(8f) }
        foot.addView(fab,FrameLayout.LayoutParams(-2,ui.dp(56),Gravity.BOTTOM or Gravity.END).apply { rightMargin=ui.dp(16);bottomMargin=ui.dp(if(tab)100 else 28) })
        body.setPadding(0,0,0,ui.dp(if(tab)180 else 100))
    }
    private fun empty() {
        val box=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;setPadding(ui.dp(36),ui.dp(70),ui.dp(36),0) }
        val art=FrameLayout(activity).apply { importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
        fun tile(x:Int,y:Int,size:Int,fill:Int,line:Int,icon:String,color:Int,round:Boolean=false)=art.addView(FrameLayout(activity).apply {
            background=android.graphics.drawable.GradientDrawable().apply { setColor(fill);cornerRadius=sp.dpf(if(round)size/2f else 26f);setStroke(maxOf(1,ui.dp(1)),line) }
            addView(sp.iconView(icon,color,if(size>60)34 else 24),FrameLayout.LayoutParams(ui.dp(if(size>60)34 else 24),ui.dp(if(size>60)34 else 24),Gravity.CENTER))
        },FrameLayout.LayoutParams(ui.dp(size),ui.dp(size)).apply { leftMargin=ui.dp(x);topMargin=ui.dp(y) })
        tile(8,18,92,ui.surface,SpaceUi.SEP,"hash",ui.muted)
        // UI audit 2026-11-01: the lit tile in the theme's accent (10 % fill, 20 % edge, made opaque on the surface: it lies over
        // the first tile); «Мята» keeps its greens.
        fun lit(a:Float)=androidx.core.graphics.ColorUtils.compositeColors(SkamTheme.alpha(ui.accent,a),ui.surface)
        tile(68,0,92,if(!ui.theme.gradient)Color.parseColor("#1F2A25") else lit(.1f),if(!ui.theme.gradient)Color.parseColor("#2C3D35") else lit(.2f),"grid",ui.accent)
        tile(96,76,56,ui.surface2,SpaceUi.SWITCH_OFF,"mic",ui.ink,true)
        box.addView(art,LinearLayout.LayoutParams(ui.dp(168),ui.dp(132)).apply { bottomMargin=ui.dp(28) })
        box.addView(sp.text(s(R.string.sp_empty_title),22f,2).apply { gravity=Gravity.CENTER })
        box.addView(sp.text(s(R.string.sp_empty_text),15f,0,ui.muted).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(10),0,ui.dp(28)) })
        box.addView(sp.button(s(R.string.sp_create_go),SpaceUi.Kind.PRIMARY,"plus") { startCreate() })
        box.addView(sp.text(s(R.string.sp_empty_hint),13.5f,0,ui.muted).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(18),0,0) })
        add(box,0)
    }

    // ---------- a new space (Create1-3) ----------
    private var draftName=""
    private val chosen=LinkedHashSet<String>()
    private var search=""
    /** What a create made before it failed (a slow answer): the next try finishes the same space, not a second one. */
    private var createdGroup:Long?=null;private var createdSpace:String?=null
    private var made:String?=null;private var madeName="";private var madeWith=emptyList<String>()
    private fun startCreate() {
        draftName="";chosen.clear();search="";createdGroup=null;createdSpace=null
        push(Page.Create(1))
        if(people==null)load({ source.people() }) { r -> people=r.getOrNull() ?: emptyList();if(page==Page.Create(2))render() }
    }
    private fun createName() {
        headBack(s(R.string.sp_close),close=true);headTitle(s(R.string.sp_new));stepCount(1)
        steps(1)
        val face=sp.avatar(draftName.ifBlank { "?" },createdSpace ?: "new",112,44f)
        val top=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;setPadding(0,ui.dp(40),0,0) }
        top.addView(face)
        top.addView(sp.text(s(R.string.sp_letter_note),13.5f,0,ui.muted).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(12),0,0) })
        add(top,20)
        add(sp.line(s(R.string.sp_name),13f,1,ui.muted).apply { setPadding(ui.dp(4),0,0,ui.dp(8)) },20,32)
        lateinit var next:View
        val f=sp.field(draftName,s(R.string.sp_name),NAME_MAX,counter=true) { t -> draftName=t;face.text=SpaceUi.letter(t.ifBlank { "?" });sp.enable(next,t.isNotBlank()) }
        add(f.view,20)
        add(sp.text(s(R.string.sp_name_note),13.5f,0,ui.muted).apply { setPadding(ui.dp(4),ui.dp(8),0,0) },20)
        next=sp.button(s(R.string.sp_next)) { if(draftName.isNotBlank())push(Page.Create(2)) }
        sp.enable(next,draftName.isNotBlank())
        pin(next,110)
        if(draftName.isEmpty())f.edit.post { f.edit.requestFocus() }
    }
    private fun createPeople() {
        headBack();headTitle(s(R.string.sp_members));stepCount(2)
        steps(2)
        val ps=people
        if(ps==null) { add(sp.text(s(R.string.mod_loading),15f,0,ui.muted).apply { setPadding(ui.dp(12),ui.dp(20),0,0) });return }
        if(ps.isEmpty()) {
            val box=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;setPadding(ui.dp(40),ui.dp(110),ui.dp(40),0) }
            box.addView(iconTile("members",ui.muted,ui.surface,88,44f))
            box.addView(sp.text(s(R.string.sp_nobody_title),20f,2).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(24),0,ui.dp(8)) })
            box.addView(sp.text(s(R.string.sp_nobody_text),15f,0,ui.muted).apply { gravity=Gravity.CENTER })
            add(box,0)
            pin(sp.button(s(R.string.sp_next),tap={ createSpace() }).also { sp.enable(it,!busy) },110)
            return
        }
        val f=sp.field(search,s(R.string.sp_search_contacts),60,iconName="search",height=48) { t -> search=t;fill() }
        add(f.view,16,16,16)
        chipsBox=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL }
        add(HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled=false;addView(chipsBox) },16,12,16)
        add(sp.line(s(R.string.sp_in_skam),13f,1,ui.muted).apply { setPadding(ui.dp(12),ui.dp(18),0,ui.dp(6)) })
        listBox=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        add(listBox!!,0)
        goButton=FrameLayout(activity)
        pin(goButton!!,120)
        fill()
    }
    private var chipsBox:LinearLayout?=null;private var listBox:LinearLayout?=null;private var goButton:FrameLayout?=null
    /** Create2's chosen chips, its list as searched and its button, drawn again without the search field. */
    private fun fill() {
        val ps=people ?: return;val chips=chipsBox ?: return;val list=listBox ?: return;val go=goButton ?: return
        chips.removeAllViews();list.removeAllViews();go.removeAllViews()
        (chips.parent as? View)?.visibility=if(chosen.isEmpty()) View.GONE else View.VISIBLE
        for(pk in chosen) { val p=ps.firstOrNull { it.account==pk } ?: continue
            chips.addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(4),0,ui.dp(8),0)
                background=sp.press(18,ui.surface2);isClickable=true;contentDescription=s(R.string.sp_unpick,p.name)
                addView(sp.avatar(p.name,p.account,28,12f).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=ui.dp(6) })
                addView(sp.line(p.name.split(' ').first(),14f));addView(sp.iconView("cross",ui.muted,16).apply { (layoutParams as LinearLayout.LayoutParams).leftMargin=ui.dp(4) })
                setOnClickListener { chosen.remove(pk);fill() } },LinearLayout.LayoutParams(-2,ui.dp(36)).apply { rightMargin=ui.dp(8) }) }
        val q=search.trim().lowercase()
        for(p in ps.filter { q.isEmpty() || it.name.lowercase().contains(q) }) {
            val on=p.account in chosen
            val mark=if(on) FrameLayout(activity).apply { background=sp.round(ui.accent,sp.dpf(13f))
                addView(sp.iconView("check",SpaceUi.ACCENT_INK,18),FrameLayout.LayoutParams(ui.dp(18),ui.dp(18),Gravity.CENTER)) }
                else View(activity).apply { background=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL;setStroke(sp.dpf(1.65f).toInt(),SpaceUi.RING) } }
            mark.layoutParams=LinearLayout.LayoutParams(ui.dp(26),ui.dp(26))
            list.addView(row(p.name,null,sp.avatar(p.name,p.account,44,17f),mark,64,tap={ if(!chosen.remove(p.account))chosen.add(p.account);fill() }).apply {
                setPadding(ui.dp(20),ui.dp(8),ui.dp(20),ui.dp(8));sp.switchRole(this,p.name,on,s(R.string.notif_on),s(R.string.notif_off))
                ViewCompat.setAccessibilityDelegate(this,object:androidx.core.view.AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(host:View,info:androidx.core.view.accessibility.AccessibilityNodeInfoCompat) {
                        super.onInitializeAccessibilityNodeInfo(host,info);info.className="android.widget.CheckBox";info.isCheckable=true;info.isChecked=on } })
                contentDescription=p.name })
        }
        val b=if(chosen.isEmpty()) sp.button(s(R.string.sp_skip),SpaceUi.Kind.SECONDARY) { createSpace() }
            else sp.button(s(R.string.sp_next_n,chosen.size)) { createSpace() }
        sp.enable(b,!busy)
        go.addView(b,FrameLayout.LayoutParams(-1,ui.dp(52)))
    }
    private fun createSpace() {
        val title=draftName.trim().take(NAME_MAX)
        if(title.isEmpty()) { toast(s(R.string.sp_name_needed),"alert");return }
        val members=chosen.toList()
        var id:String?=null
        work({
            val group=createdGroup ?: source.createGroup(title.take(60)).also { createdGroup=it }
            val space=createdSpace ?: source.newSpaceId().also { createdSpace=it }
            val m=SpaceManifest(1,"https://draft",space,source.me,0,null,title,
                listOf(SpaceManifest.Role("staff",s(R.string.sp_staff),SpaceUi.ROLE_COLORS[0])),
                listOf(Channel("general",group,s(R.string.sp_general_channel),Kind.TEXT,emptyList())),members.associateWith { "staff" },1)
            source.publish(draftOf(m))
            id=space
        },s(R.string.sp_save_failed)) { ok ->
            val space=id
            if(!ok || space==null) { fill();return@work }
            createdGroup=null;createdSpace=null;made=space;madeName=title;madeWith=members
            reload { rootThen(Page.Create(3)) }
        }
    }
    private fun created() {
        headBack(s(R.string.sp_close),close=true);head.addView(View(activity),LinearLayout.LayoutParams(0,1,1f));stepCount(3)
        steps(3)
        val id=made ?: return
        val top=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;setPadding(ui.dp(20),ui.dp(56),ui.dp(20),ui.dp(28)) }
        val face=FrameLayout(activity)
        face.addView(sp.avatar(madeName,id,104,42f),FrameLayout.LayoutParams(ui.dp(104),ui.dp(104)))
        face.addView(FrameLayout(activity).apply { background=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL;setColor(ui.accent);setStroke(ui.dp(4),ui.ground) }
            addView(sp.iconView("check",SpaceUi.ACCENT_INK,20),FrameLayout.LayoutParams(ui.dp(20),ui.dp(20),Gravity.CENTER)) },
            FrameLayout.LayoutParams(ui.dp(44),ui.dp(44),Gravity.BOTTOM or Gravity.END).apply { rightMargin=-ui.dp(4);bottomMargin=-ui.dp(4) })
        top.addView(face,LinearLayout.LayoutParams(ui.dp(108),ui.dp(108)))
        top.addView(sp.text(s(R.string.sp_created),26f,2).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(22),0,ui.dp(6));accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE })
        top.addView(sp.text(madeName+" · "+s(R.string.sp_you_own).lowercase(),15f,0,ui.muted).apply { gravity=Gravity.CENTER })
        add(top,0)
        val card=sp.card()
        card.addView(row(s(R.string.sp_general_channel),s(R.string.sp_general_sub),iconTile("hash"),titleSize=16f))
        if(madeWith.isNotEmpty()) {
            sp.divider(card,66)
            card.addView(row(s(R.string.sp_invited),madeWith.joinToString(", ") { firstName(it) },iconTile("plane"),titleSize=16f))
        }
        sp.divider(card,66)
        card.addView(row(s(R.string.sp_e2e),s(R.string.sp_e2e_sub),iconTile("shield"),titleSize=16f))
        add(card,20)
        val buttons=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        buttons.addView(sp.button(s(R.string.sp_channel),SpaceUi.Kind.SECONDARY,"plus") { replace(Page.Home(id));space(id)?.let { addChannel(it,null) } },lp(b=10))
        buttons.addView(sp.button(s(R.string.sp_open)) { replace(Page.Home(id)) })
        pin(buttons,180)
    }

    // ---------- a space (SpaceHome, SpaceHomeMember) ----------
    private fun foldKey(m:SpaceManifest,fold:String)="${m.space}/$fold"
    private fun folded(m:SpaceManifest,fold:String)=runCatching { folds.getBoolean(foldKey(m,fold),false) }.getOrDefault(false)
    private fun everyoneSees(m:SpaceManifest,c:Channel)=c.roles.isEmpty() && m.roles.all { m.levelOf(it,c)!=Level.HIDE }
    /** Whether the channel is shown under the space's labels: never a group this phone knows as someone else's. */
    private fun trusted(m:SpaceManifest,c:Channel)=owners[c.group].let { it==null || it==m.owner }
    private fun home(m:SpaceManifest) {
        val owner=owns(m)
        headBack()
        val who=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;isClickable=true;background=sp.press(14)
            contentDescription=s(R.string.sp_menu_of,m.name);setOnClickListener { if(!busy)spaceMenu(m) } }
        who.addView(sp.avatar(m.name,m.space,38,16f).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=ui.dp(10) })
        val words=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        words.addView(sp.line(m.name,18f,2).apply { ViewCompat.setAccessibilityHeading(this,true) })
        val mine=m.roleOf(source.me)
        words.addView(sp.line(peopleCount(m.members.size+1)+" · "+(if(owner) s(R.string.sp_you_own).lowercase() else s(R.string.sp_you_in,mine?.name.orEmpty())),13f,0,ui.muted))
        who.addView(words,LinearLayout.LayoutParams(0,-2,1f))
        head.addView(who,LinearLayout.LayoutParams(0,ui.dp(52),1f))
        head.addView(sp.iconButton("dots",s(R.string.sp_menu_of,m.name),ui.ink) { if(!busy)spaceMenu(m) })
        // The tiles (5 × 68): people, roles, the owner's payroll.
        val tiles=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL }
        fun tile(icon:String,label:String,go:()->Unit)=tiles.addView(LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;background=sp.press(18,ui.surface);isClickable=true;isFocusable=true;contentDescription=label
            addView(sp.iconView(icon,ui.accent,22));addView(sp.line(label,12f,1).apply { gravity=Gravity.CENTER;setPadding(ui.dp(2),ui.dp(5),ui.dp(2),0);importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO })
            setOnClickListener { if(!busy)go() } },LinearLayout.LayoutParams(0,ui.dp(68),1f).apply { if(tiles.childCount>0)leftMargin=ui.dp(6) })
        tile("members",s(R.string.sp_members)) { push(Page.Members(m.space)) }
        tile("tag",s(R.string.sp_roles)) { push(Page.Roles(m.space)) }
        if(owner)tile("wallet",s(R.string.sp_payroll)) { openPayroll(m) }
        add(tiles,12,10)
        // The folds (Discord's categories): what this account sees, above every fold first.
        val visible=m.channels.filter { m.levelOf(source.me,it)!=Level.HIDE && trusted(m,it) }
        val list=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(0,ui.dp(4),0,0) }
        for(c in visible.filter { it.category==null || m.categories.none { k -> k.id==it.category } })list.addView(channelRow(m,c))
        for(fold in m.categories) {
            val inside=visible.filter { it.category==fold.id }
            if(inside.isEmpty() && !owner)continue
            val shut=folded(m,fold.id)
            val bar=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(18),0,ui.dp(8),0);minimumHeight=ui.dp(40)
                isClickable=true;isFocusable=true;background=sp.press(12)
                contentDescription=fold.name+", "+(if(shut) s(R.string.sp_fold_shut,plural(R.plurals.sp_channels_n,inside.size)) else s(R.string.sp_fold_open))
                setOnClickListener { runCatching { folds.edit().putBoolean(foldKey(m,fold.id),!shut).apply() };render() }
                if(owner)setOnLongClickListener { if(!busy)foldMenu(m,fold);true } }
            bar.addView(sp.iconView(if(shut)"chevron-right" else "chevron-down",ui.muted,16).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=ui.dp(6) })
            bar.addView(sp.caps(fold.name),LinearLayout.LayoutParams(0,-2,1f))
            if(shut)bar.addView(sp.line(plural(R.plurals.sp_channels_n,inside.size),12.5f,1,SpaceUi.HINT))
            if(owner)bar.addView(sp.iconButton("plus",s(R.string.sp_add_to_fold,fold.name),ui.muted) { if(!busy)addChannel(m,fold.id) }.apply {
                layoutParams=LinearLayout.LayoutParams(ui.dp(40),ui.dp(40)).apply { leftMargin=ui.dp(4) } })
            ViewCompat.setAccessibilityDelegate(bar,object:androidx.core.view.AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host:View,info:androidx.core.view.accessibility.AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host,info);info.className="android.widget.Button"
                    info.addAction(if(shut) androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_EXPAND
                        else androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_COLLAPSE) } })
            list.addView(bar,lp(t=6))
            if(!shut)for(c in inside)list.addView(channelRow(m,c))
        }
        add(list,0)
        if(visible.isEmpty())add(sp.text(s(R.string.sp_no_channels),15f,0,ui.muted).apply { setPadding(ui.dp(12),ui.dp(12),ui.dp(12),0) })
    }
    private fun channelRow(m:SpaceManifest,c:Channel):View {
        val mine=m.levelOf(source.me,c)
        val owner=owns(m)
        val voice=c.kind==Kind.VOICE
        // Read only: nobody but the owner and the moderators writes there (TextChannelRead's megaphone).
        val readOnly=if(owner) m.members.keys.any { m.levelOf(it,c)==Level.READ } &&
            m.members.keys.none { m.levelOf(it,c)==Level.WRITE && !com.skammessenger.spaces.SpaceRights.moderates(m,c,it) } else mine==Level.READ
        val icon=when { voice -> "voice";readOnly -> "megaphone";owner && !everyoneSees(m,c) -> "hash-lock";else -> "hash" }
        val r=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(12),0,ui.dp(12),0);minimumHeight=ui.dp(48)
            isClickable=true;isFocusable=true;background=sp.press(12)
            contentDescription=(if(voice) s(R.string.sp_voice_channel_a11y,c.name) else s(R.string.sp_text_channel_a11y,c.name))+
                (if(readOnly && !voice) ", "+s(R.string.sp_read_only).lowercase() else "")+(if(voice && mine==Level.READ) ", "+s(R.string.sp_lv_listen).lowercase() else "")
            setOnClickListener { if(busy)return@setOnClickListener
                if(!voice)source.openGroup(c.group)
                else if(mine==Level.READ)toast(s(R.string.sp_listen_later),"voice")
                else source.joinVoice(m.space,c.group) }
            if(owner)setOnLongClickListener { if(!busy)channelMenu(m,c);true } }
        r.addView(sp.iconView(icon,ui.muted,20).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=ui.dp(12) })
        r.addView(sp.line(c.name,16f,0,SpaceUi.CHANNEL).apply { importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO },LinearLayout.LayoutParams(0,-2,1f))
        if(voice && mine==Level.READ)r.addView(sp.line(s(R.string.sp_lv_listen),13f,1,ui.muted))
        return r.also { it.layoutParams=lp(l=8,r=8) }
    }

    // ---------- sheets of a space (SpaceMenu, AddChannel, a fold, a channel) ----------
    private fun spaceMenu(m:SpaceManifest) {
        val sh=sheet(null);val owner=owns(m)
        val top=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(24),ui.dp(4),ui.dp(24),ui.dp(14)) }
        top.addView(sp.avatar(m.name,m.space,40,17f).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=ui.dp(12) })
        top.addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
            addView(sp.line(m.name,17f,2));addView(sp.line(if(owner) s(R.string.sp_you_own) else s(R.string.sp_you_role,m.roleOf(source.me)?.name.orEmpty()),13.5f,0,ui.muted)) },
            LinearLayout.LayoutParams(0,-2,1f))
        sh.body.addView(top)
        sh.body.addView(View(activity).apply { setBackgroundColor(SpaceUi.SEP) },lp(h=maxOf(1,ui.dp(1)),b=6))
        fun item(icon:String,label:Int,danger:Boolean=false,go:()->Unit)=sh.body.addView(sp.menuRow(icon,s(label),danger) { sh.dialog.dismiss();if(!isClosed && !busy)go() })
        if(owner) {
            item("plus",R.string.sp_channel) { addChannel(m,null) }
            item("folder",R.string.sp_fold) { addFold(m) }
            item("add-member",R.string.sp_invite) { addMembers(m) }
            item("pencil",R.string.sp_rename) { renameSheet(s(R.string.sp_rename_space),m.name,NAME_MAX) { t -> publish(SpaceEdit.rename(m,t),s(R.string.sp_saved)) } }
            item("wallet",R.string.sp_payroll) { openPayroll(m) }
        }
        item("members",R.string.sp_members) { push(Page.Members(m.space)) }
        item("tag",R.string.sp_roles) { push(Page.Roles(m.space)) }
        showSheet(sh)
    }
    private fun renameSheet(title:String,value:String,max:Int,then:(String)->Unit) {
        val sh=sheet(title)
        var text=value
        val f=sp.field(value,title,max,ui.surface2,counter=true) { text=it }
        sh.body.addView(f.view,keep(f.view,20,8,20))
        sh.body.addView(sp.button(s(R.string.sp_save)) { val t=text.trim();if(t.isEmpty())return@button;sh.dialog.dismiss();if(t!=value)then(t) },lp(l=20,t=20,r=20))
        showSheet(sh)
        f.edit.post { f.edit.requestFocus();f.edit.setSelection(f.edit.text.length) }
    }
    /** AddChannel: in [fold], a text or a voice channel, seen by everyone or only some roles. */
    private fun addChannel(m:SpaceManifest,fold:String?) {
        val sh=sheet(s(R.string.sp_new_channel))
        var at=fold?.takeIf { f -> m.categories.any { it.id==f } };var voice=false;var title="";var onlySome=false
        val picked=LinkedHashSet<String>()
        val box=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        sh.body.addView(box)
        fun draw() {
            box.removeAllViews()
            if(m.categories.isNotEmpty()) {
                val foldName=m.categories.firstOrNull { it.id==at }?.name ?: s(R.string.sp_no_fold)
                box.addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(14),0,ui.dp(10),0)
                    background=sp.press(14,ui.surface2);isClickable=true;contentDescription=s(R.string.sp_fold_pick_a11y,foldName)
                    addView(sp.line(s(R.string.sp_fold),13f,0,ui.muted).apply { (layoutParams as? LinearLayout.LayoutParams)?.rightMargin=ui.dp(10) },LinearLayout.LayoutParams(-2,-2).apply { rightMargin=ui.dp(10) })
                    addView(sp.line(foldName,15.5f,2),LinearLayout.LayoutParams(0,-2,1f));addView(sp.iconView("chevron-down",ui.muted,20))
                    setOnClickListener { pickFold(m,at) { at=it;draw() } } },lp(h=ui.dp(48),l=20,t=2,r=20,b=8))
            }
            val kinds=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL }
            for((k,isVoice) in listOf(R.string.sp_kind_text to false,R.string.sp_kind_voice to true)) {
                val on=voice==isVoice
                kinds.addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;isClickable=true
                    background=android.graphics.drawable.GradientDrawable().apply { setColor(if(on) SpaceUi.shade(SkamTheme.now.accent,.16f) else ui.surface2);cornerRadius=sp.dpf(18f)
                        if(on)setStroke(sp.dpf(1.5f).toInt(),ui.accent) }
                    addView(sp.iconView(if(isVoice)"voice" else "hash",if(on) ui.accent else ui.ink))
                    addView(sp.line(s(k),14f,2,if(on) ui.accent else ui.ink).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(6),0,0) })
                    sp.radioRole(this,s(k),on)
                    setOnClickListener { if(!on) { voice=isVoice;draw() } } },LinearLayout.LayoutParams(0,ui.dp(72),1f).apply { if(kinds.childCount>0)leftMargin=ui.dp(8) })
            }
            box.addView(kinds,lp(l=20,t=6,r=20))
            box.addView(sp.line(s(R.string.sp_name),13f,1,ui.muted).apply { setPadding(ui.dp(24),ui.dp(18),0,ui.dp(8)) })
            val f=sp.field(title,s(R.string.sp_channel_name),NAME_MAX,ui.surface2,if(voice)"voice" else "hash") { title=it }
            box.addView(f.view,keep(f.view,20,0,20))
            if(voice)box.addView(sp.text(s(R.string.sp_voice_limit),13.5f,0,ui.muted).apply { setPadding(ui.dp(24),ui.dp(8),ui.dp(24),0) })
            box.addView(sp.line(s(R.string.sp_who_sees),13f,1,ui.muted).apply { setPadding(ui.dp(24),ui.dp(20),0,ui.dp(4)) })
            for((label,some) in listOf(R.string.sp_all_members to false,R.string.sp_only_roles to true)) {
                val on=onlySome==some
                box.addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(24),0,ui.dp(24),0);minimumHeight=ui.dp(56)
                    isClickable=true;background=sp.press(0);sp.radioRole(this,s(label),on)
                    addView(radioDot(on),LinearLayout.LayoutParams(ui.dp(22),ui.dp(22)).apply { rightMargin=ui.dp(14) })
                    addView(sp.line(s(label),16f).apply { importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO })
                    setOnClickListener { if(!on) { onlySome=some;draw() } } })
            }
            if(onlySome) {
                val chips=FlowRow(activity,ui.dp(8))
                for(r in m.roles) { val on=r.id in picked
                    chips.addView(sp.line(r.name,14f,2,if(on) SpaceUi.opaque(r.color) else ui.muted).apply { gravity=Gravity.CENTER;setPadding(ui.dp(14),0,ui.dp(14),0);minHeight=ui.dp(40)
                        background=android.graphics.drawable.GradientDrawable().apply { setColor(if(on) SpaceUi.shade(r.color,.16f) else ui.surface2);cornerRadius=sp.dpf(20f)
                            if(on)setStroke(sp.dpf(1.5f).toInt(),SpaceUi.opaque(r.color)) }
                        isClickable=true;sp.switchRole(this,r.name,on,s(R.string.notif_on),s(R.string.notif_off))
                        setOnClickListener { if(!picked.remove(r.id))picked.add(r.id);draw() } },android.view.ViewGroup.LayoutParams(-2,ui.dp(40))) }
                box.addView(chips,lp(l=60,t=4,r=20))
            }
            box.addView(sp.button(s(R.string.sp_create_go)) {
                val name=title.trim()
                if(name.isEmpty()) { toast(s(R.string.sp_channel_needed),"alert");return@button }
                if(onlySome && picked.isEmpty()) { toast(s(R.string.sp_pick_role),"alert");return@button }
                sh.dialog.dismiss()
                makeChannel(m,name,if(voice) Kind.VOICE else Kind.TEXT,at,if(onlySome) m.roles.map { it.id }.filter { it !in picked }.toSet() else emptySet())
            },lp(l=20,t=24,r=20))
        }
        draw()
        showSheet(sh)
    }
    private fun radioDot(on:Boolean)=FrameLayout(activity).apply {
        background=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL;setStroke(sp.dpf(1.65f).toInt(),if(on) ui.accent else SpaceUi.RING) }
        if(on)addView(View(activity).apply { background=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL;setColor(ui.accent) } },
            FrameLayout.LayoutParams(ui.dp(12),ui.dp(12),Gravity.CENTER))
        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private fun makeChannel(m:SpaceManifest,name:String,kind:Kind,fold:String?,hidden:Set<String>) {
        var made:SpaceManifest?=null
        var later=0;var rights=0
        work({
            val group=source.createGroup((m.name+" · "+name).take(60))
            val next=SpaceEdit.addChannel(m,Channel(SpaceEdit.freshId(m,"c",System.currentTimeMillis()),group,name,kind,emptyList(),fold),hidden)
            next.copy(v=if(next.needsV2()) SpaceManifest.VERSION else 1).validate()
            later=source.publish(draftOf(next));rights=source.rightsLeft();made=next
        },s(R.string.sp_save_failed)) { ok ->
            reload {
                if(!ok)return@reload
                val c=made?.channels?.lastOrNull()
                when { rights>0 -> toast(s(R.string.sp_rights_later),"clock");later>0 -> toast(s(R.string.sp_later),"clock")
                    c!=null && c.kind==Kind.TEXT -> toast(s(R.string.sp_channel_made,name),"check",s(R.string.sp_open) to { source.openGroup(c.group) })
                    else -> toast(s(R.string.sp_channel_made,name)) }
            }
        }
    }
    private fun pickFold(m:SpaceManifest,now:String?,then:(String?)->Unit) {
        val sh=sheet(s(R.string.sp_fold))
        for((id,label) in listOf<Pair<String?,String>>(null to s(R.string.sp_no_fold))+m.categories.map { it.id to it.name }) {
            val on=id==now
            sh.body.addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(24),0,ui.dp(24),0);minimumHeight=ui.dp(56)
                isClickable=true;background=sp.press(0);sp.radioRole(this,label,on)
                addView(radioDot(on),LinearLayout.LayoutParams(ui.dp(22),ui.dp(22)).apply { rightMargin=ui.dp(14) })
                addView(sp.line(label,16f).apply { importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO })
                setOnClickListener { sh.dialog.dismiss();if(!on)then(id) } })
        }
        showSheet(sh)
    }
    private fun addFold(m:SpaceManifest) {
        if(m.categories.size>=SpaceManifest.MAX_CATEGORIES) { toast(s(R.string.sp_too_many_folds),"alert");return }
        val sh=sheet(s(R.string.sp_new_fold))
        var text=""
        val f=sp.field("",s(R.string.sp_fold_name),NAME_MAX,ui.surface2,"folder") { text=it }
        sh.body.addView(f.view,keep(f.view,20,8,20))
        sh.body.addView(sp.text(s(R.string.sp_fold_note),13.5f,0,ui.muted).apply { setPadding(ui.dp(24),ui.dp(8),ui.dp(24),0) })
        sh.body.addView(sp.button(s(R.string.sp_create_go)) {
            val t=text.trim();if(t.isEmpty()) { toast(s(R.string.sp_fold_needed),"alert");return@button }
            sh.dialog.dismiss()
            publish(SpaceEdit.addCategory(m,SpaceEdit.freshId(m,"k",System.currentTimeMillis()),t),s(R.string.sp_fold_made,t))
        },lp(l=20,t=20,r=20))
        showSheet(sh)
        f.edit.post { f.edit.requestFocus() }
    }
    private fun foldMenu(m:SpaceManifest,fold:SpaceManifest.Category) {
        val sh=sheet(fold.name)
        sh.body.addView(sp.menuRow("pencil",s(R.string.sp_rename)) { sh.dialog.dismiss()
            renameSheet(s(R.string.sp_rename_fold),fold.name,NAME_MAX) { t -> publish(SpaceEdit.renameCategory(m,fold.id,t),s(R.string.sp_saved)) } })
        sh.body.addView(sp.menuRow("trash",s(R.string.sp_fold_remove),true) { sh.dialog.dismiss()
            confirm(s(R.string.sp_fold_remove_q,fold.name),s(R.string.sp_fold_remove_text),s(R.string.sp_remove_short)) {
                publish(SpaceEdit.removeCategory(m,fold.id),s(R.string.sp_saved)) } })
        showSheet(sh)
    }
    private fun channelMenu(m:SpaceManifest,c:Channel) {
        val sh=sheet(c.name)
        sh.body.addView(sp.menuRow("pencil",s(R.string.sp_rename)) { sh.dialog.dismiss()
            renameSheet(s(R.string.sp_rename_channel),c.name,NAME_MAX) { t -> publish(SpaceEdit.renameChannel(m,c.id,t),s(R.string.sp_saved)) } })
        if(m.categories.isNotEmpty())sh.body.addView(sp.menuRow("folder",s(R.string.sp_move_to_fold)) { sh.dialog.dismiss()
            pickFold(m,c.category) { to -> publish(SpaceEdit.moveChannel(m,c.id,to),s(R.string.sp_saved)) } })
        if(m.channels.size>1)sh.body.addView(sp.menuRow("trash",s(R.string.sp_channel_remove),true) { sh.dialog.dismiss()
            confirm(s(R.string.sp_channel_remove_q,c.name),s(R.string.sp_channel_remove_text),s(R.string.sp_remove_short)) {
                publish(SpaceEdit.removeChannel(m,c.id),s(R.string.sp_saved)) } })
        showSheet(sh)
    }

    // ---------- people (Members, MemberCard, MemberRemove) ----------
    private fun members(m:SpaceManifest) {
        val owner=owns(m)
        headBack();headTitle(s(R.string.sp_members),(m.members.size+1).toString())
        if(owner)head.addView(sp.iconButton("add-member",s(R.string.sp_invite),ui.accent) { if(!busy)addMembers(m) })
        val card=sp.card()
        for(pk in listOf(m.owner)+sortedMembers(m)) {
            sp.divider(card,74)
            val chips=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;addView(roleChip(m,pk)) }
            val r=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(16),ui.dp(10),ui.dp(16),ui.dp(10));minimumHeight=ui.dp(68)
                isClickable=true;isFocusable=true;background=sp.press(0)
                contentDescription=name(pk)+", "+(if(pk==m.owner) s(R.string.sp_owner) else m.roleOf(pk)?.name.orEmpty())
                setOnClickListener { if(!busy)push(Page.Member(m.space,pk)) } }
            // The letter from this account's own name, not from «Вы» (names holds it: SpacesSource.name).
            r.addView(sp.avatar(faceName(pk),pk,44,17f).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=ui.dp(14) })
            r.addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(sp.line(name(pk),16.5f,2));addView(chips,lp(t=4)) },LinearLayout.LayoutParams(0,-2,1f))
            card.addView(r)
        }
        add(card,12,8)
    }
    private fun member(m:SpaceManifest,pk:String) {
        val owner=owns(m);val isOwner=pk==m.owner
        if(!isOwner && pk !in m.members) { gone();return }
        headBack()
        val top=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;setPadding(ui.dp(20),0,ui.dp(20),ui.dp(20)) }
        top.addView(sp.avatar(faceName(pk),pk,104,42f))
        top.addView(sp.text(name(pk),24f,2).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(14),0,ui.dp(4));ViewCompat.setAccessibilityHeading(this,true) })
        top.addView(sp.text(if(isOwner) s(R.string.sp_owner) else m.roleOf(pk)?.name.orEmpty(),14f,0,ui.muted).apply { gravity=Gravity.CENTER })
        add(top,0)
        if(pk!=source.me) {
            val tiles=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL }
            tiles.addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;background=sp.press(18,ui.surface);isClickable=true
                contentDescription=s(R.string.sp_write);addView(sp.iconView("chats",ui.accent))
                addView(sp.line(s(R.string.sp_write),12.5f,1).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(6),0,0) })
                setOnClickListener { if(!busy)source.openChat(pk) } },LinearLayout.LayoutParams(0,ui.dp(72),1f))
            add(tiles,12,0,12,18)
        }
        val roleCard=sp.card()
        roleCard.addView(sp.line(s(R.string.sp_role),13f,0,ui.muted).apply { setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(6)) })
        val line=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(16),0,ui.dp(8),ui.dp(10));minimumHeight=ui.dp(48) }
        line.addView(roleChip(m,pk,28))
        line.addView(View(activity),LinearLayout.LayoutParams(0,1,1f))
        if(owner && !isOwner)line.addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(8),0,ui.dp(8),0)
            isClickable=true;background=sp.press(16);contentDescription=s(R.string.sp_change_role)
            addView(sp.iconView("pencil",ui.accent,18).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=ui.dp(4) })
            addView(sp.line(s(R.string.sp_change),14.5f,2,ui.accent))
            setOnClickListener { if(!busy)pickRole(m,pk) } },LinearLayout.LayoutParams(-2,ui.dp(48)))
        roleCard.addView(line)
        add(roleCard,12)
        val info=sp.card()
        val seen=m.channels.filter { m.levelOf(pk,it)!=Level.HIDE }.joinToString(", ") { it.name }
        info.addView(row(s(R.string.sp_channels),null,sp.iconView("hash",ui.muted),sp.line(seen,14.5f,0,ui.muted).apply { maxWidth=ui.dp(190) },titleSize=16f,titleWeight=0))
        if(owner && !isOwner) {
            sp.divider(info,54)
            info.addView(row(s(R.string.sp_payroll),s(R.string.sp_only_you),sp.iconView("wallet",ui.muted),chevron(),titleSize=16f,titleWeight=0) { openPayroll(m) })
        }
        add(info,12,10)
        if(owner && !isOwner) {
            val out=sp.card()
            out.addView(row(s(R.string.sp_remove),null,sp.iconView("user-minus",ui.danger),titleSize=16f,titleWeight=0,titleColor=ui.danger) {
                confirm(s(R.string.sp_remove_q,firstName(pk)),s(R.string.sp_remove_text),s(R.string.sp_remove_short),"user-minus") {
                    publish(SpaceEdit.removeMember(m,pk),s(R.string.sp_removed,firstName(pk))) { if(page==Page.Member(m.space,pk))dropTop() } } })
            add(out,12,10)
        }
    }
    private fun pickRole(m:SpaceManifest,pk:String) {
        val sh=sheet(s(R.string.sp_role_of,firstName(pk)))
        val now=m.members[pk]
        for(r in m.roles) { val on=r.id==now
            sh.body.addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(24),0,ui.dp(24),0);minimumHeight=ui.dp(56)
                isClickable=true;background=sp.press(0);sp.radioRole(this,r.name,on)
                addView(radioDot(on),LinearLayout.LayoutParams(ui.dp(22),ui.dp(22)).apply { rightMargin=ui.dp(14) })
                addView(sp.chip(r.name,r.color,28,13f))
                setOnClickListener { sh.dialog.dismiss();if(!on)publish(SpaceEdit.setMember(m,pk,r.id),s(R.string.sp_role_set,firstName(pk),r.name)) } }) }
        showSheet(sh)
    }
    private fun addMembers(m:SpaceManifest) {
        if(m.members.size>=SpaceManifest.MAX_MEMBERS) { toast(s(R.string.sp_too_many_people),"alert");return }
        load({ source.people() }) { r ->
            r.getOrNull()?.let { people=it }
            val list=people.orEmpty().filter { it.account !in m.members && it.account!=m.owner }
            if(list.isEmpty()) { toast(s(R.string.sp_nobody),"alert");return@load }
            val sh=sheet(s(R.string.sp_invite))
            var role=(m.roles.firstOrNull { it.perms==Perm.DEFAULT && it.access.isEmpty() } ?: m.roles.first()).id
            val picked=LinkedHashSet<String>()
            val box=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
            sh.body.addView(box)
            fun draw() {
                box.removeAllViews()
                box.addView(sp.line(s(R.string.sp_with_role),13f,1,ui.muted).apply { setPadding(ui.dp(24),ui.dp(4),0,ui.dp(8)) })
                val chips=FlowRow(activity,ui.dp(8))
                for(x in m.roles) { val on=x.id==role
                    chips.addView(sp.line(x.name,14f,2,if(on) SpaceUi.opaque(x.color) else ui.muted).apply { gravity=Gravity.CENTER;setPadding(ui.dp(14),0,ui.dp(14),0);minHeight=ui.dp(40)
                        background=android.graphics.drawable.GradientDrawable().apply { setColor(if(on) SpaceUi.shade(x.color,.16f) else ui.surface2);cornerRadius=sp.dpf(20f)
                            if(on)setStroke(sp.dpf(1.5f).toInt(),SpaceUi.opaque(x.color)) }
                        isClickable=true;sp.radioRole(this,x.name,on);setOnClickListener { role=x.id;draw() } },android.view.ViewGroup.LayoutParams(-2,ui.dp(40))) }
                box.addView(chips,lp(l=20,r=20,b=10))
                for(p in list) { val on=p.account in picked
                    val mark=if(on) FrameLayout(activity).apply { background=sp.round(ui.accent,sp.dpf(13f))
                        addView(sp.iconView("check",SpaceUi.ACCENT_INK,18),FrameLayout.LayoutParams(ui.dp(18),ui.dp(18),Gravity.CENTER)) }
                        else View(activity).apply { background=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL;setStroke(sp.dpf(1.65f).toInt(),SpaceUi.RING) } }
                    mark.layoutParams=LinearLayout.LayoutParams(ui.dp(26),ui.dp(26))
                    box.addView(row(p.name,null,sp.avatar(p.name,p.account,40,16f),mark,60,tap={ if(!picked.remove(p.account))picked.add(p.account);draw() }).apply {
                        setPadding(ui.dp(24),ui.dp(6),ui.dp(24),ui.dp(6));sp.switchRole(this,p.name,on,s(R.string.notif_on),s(R.string.notif_off)) })
                }
                val go=sp.button(if(picked.isEmpty()) s(R.string.sp_add) else s(R.string.sp_add_n,picked.size)) {
                    if(picked.isEmpty())return@button
                    if(m.members.size+picked.size>SpaceManifest.MAX_MEMBERS) { toast(s(R.string.sp_too_many_people),"alert");return@button }
                    sh.dialog.dismiss();publish(SpaceEdit.addMembers(m,picked.toList(),role),s(R.string.sp_invited)) }
                sp.enable(go,picked.isNotEmpty())
                box.addView(go,lp(l=20,t=16,r=20))
            }
            draw()
            showSheet(sh)
        }
    }

    // ---------- roles (Roles, RoleEditor) ----------
    private fun roles(m:SpaceManifest) {
        val owner=owns(m)
        headBack();headTitle(s(R.string.sp_roles))
        if(owner)headAction(s(R.string.sp_role),"plus") { startRole(m,null) }
        add(sp.text(s(R.string.sp_roles_note),14f,0,ui.muted).apply { setPadding(ui.dp(12),ui.dp(4),ui.dp(12),ui.dp(14)) },12)
        val card=sp.card()
        for(r in m.roles) {
            sp.divider(card,70)
            val n=m.members.values.count { it==r.id }
            val sees=m.channels.count { m.levelOf(r,it)!=Level.HIDE }
            val sub=peopleCount(n)+" · "+s(R.string.sp_sees_of,sees,m.channels.size)
            card.addView(row(r.name,sub,iconTile("tag",SpaceUi.opaque(r.color),SpaceUi.shade(r.color,.16f),40,14f),if(owner) chevron() else null,72,
                tap=if(owner) ({ startRole(m,r.id) }) else null))
        }
        add(card,12)
        if(owner) {
            val box=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(14))
                background=android.graphics.drawable.GradientDrawable().apply { setColor(SpaceUi.NOTE);cornerRadius=sp.dpf(18f);setStroke(maxOf(1,ui.dp(1)),SpaceUi.NOTE_LINE) } }
            box.addView(sp.iconView("lock",ui.muted,20),lp(w=ui.dp(20),h=ui.dp(20),r=12))
            box.addView(sp.text(s(R.string.sp_salary_private),13.5f,0,SpaceUi.SOFT),LinearLayout.LayoutParams(0,-2,1f))
            add(box,12,14)
        }
    }
    /** The role being edited: the whole document with its changes, the document it started from, its name and colour. */
    private var editing:SpaceManifest?=null;private var original:SpaceManifest?=null;private var editingRole=""
    private var roleName="";private var roleColor=0
    private var editBook:JSONObject?=null;private var salaryText:String?=null;private var shareText:String?=null
    private var editStartName="";private var editStartColor=0
    private fun startRole(m:SpaceManifest,id:String?) {
        original=m
        if(id==null) {
            val color=SpaceUi.ROLE_COLORS[m.roles.size%SpaceUi.ROLE_COLORS.size]
            val fresh=SpaceManifest.Role(SpaceEdit.freshId(m,"r",System.currentTimeMillis()),s(R.string.sp_new_role),color)
            if(m.roles.size>=SpaceManifest.MAX_ROLES) { toast(s(R.string.sp_too_many_roles),"alert");return }
            editing=SpaceEdit.addRole(m,fresh);editingRole=fresh.id;roleName="";roleColor=color
        } else { val r=m.role(id) ?: return;editing=m;editingRole=id;roleName=r.name;roleColor=r.color }
        editStartName=roleName;editStartColor=roleColor;editBook=null;salaryText=null;shareText=null
        push(Page.RoleEdit(m.space,id))
        // The pay is shown only when the book was read: a failed read never writes the other roles' terms over.
        load({ source.book(m.space) }) { r -> if(page==Page.RoleEdit(m.space,id) && r.isSuccess) { editBook=r.getOrNull() ?: JSONObject();render() } }
    }
    private fun roleDirty():Boolean {
        val e=editing ?: return false
        return e!=original || roleName!=editStartName || roleColor!=editStartColor || salaryText!=null || shareText!=null
    }
    private fun terms():JSONObject? = editBook?.optJSONObject("terms")?.optJSONObject(editingRole)
    private fun roleEditor(id:String?) {
        val m=editing
        val role=m?.role(editingRole)
        if(m==null || role==null) { gone();return }
        headBack();headTitle(if(id==null) s(R.string.sp_new_role) else s(R.string.sp_role))
        headAction(s(R.string.sp_done),"check",!busy) { saveRole() }
        add(sp.line(s(R.string.sp_name),13f,1,ui.muted).apply { setPadding(ui.dp(4),ui.dp(8),0,ui.dp(8)) },20)
        val preview=sp.chip(roleName.ifBlank { s(R.string.sp_role) },roleColor,28,13f)
        val f=sp.field(roleName,s(R.string.sp_role_name),NAME_MAX) { t -> roleName=t;preview.text=t.ifBlank { s(R.string.sp_role) } }
        f.view.setPadding(ui.dp(16),0,ui.dp(8),0)
        f.view.addView(preview,LinearLayout.LayoutParams(-2,ui.dp(28)).apply { leftMargin=ui.dp(8) })
        add(f.view,20)
        val colors=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;contentDescription=s(R.string.sp_role_color) }
        val colorNames=activity.resources.getStringArray(R.array.sp_color_names)
        for((i,c) in SpaceUi.ROLE_COLORS.withIndex()) { val on=c==roleColor
            colors.addView(FrameLayout(activity).apply { isClickable=true;sp.radioRole(this,colorNames.getOrElse(i) { "#%06X".format(c) },on)
                addView(View(activity).apply { background=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL;setColor(SpaceUi.opaque(c)) } },
                    FrameLayout.LayoutParams(ui.dp(30),ui.dp(30),Gravity.CENTER))
                if(on)addView(View(activity).apply { background=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL;setStroke(ui.dp(2),SpaceUi.opaque(c)) } },
                    FrameLayout.LayoutParams(ui.dp(40),ui.dp(40),Gravity.CENTER))
                setOnClickListener { if(!on) { roleColor=c;render() } } },LinearLayout.LayoutParams(ui.dp(46),ui.dp(48)))
        }
        add(colors,18,12,12)
        // What the role sees and may in each channel, fold by fold, and in a whole fold.
        add(sp.line(s(R.string.sp_role_channels),13f,1,ui.muted).apply { setPadding(ui.dp(12),ui.dp(22),0,ui.dp(8)) })
        val card=sp.card()
        val text=listOf(s(R.string.sp_lv_hide),s(R.string.sp_lv_read),s(R.string.sp_lv_write))
        val voice=listOf(s(R.string.sp_lv_hide),s(R.string.sp_lv_listen),s(R.string.sp_lv_speak))
        fun level(c:Channel,enabled:Boolean) {
            val now=m.levelOf(role,c)
            val r=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(16),ui.dp(8),ui.dp(10),ui.dp(8));minimumHeight=ui.dp(52) }
            r.addView(sp.iconView(if(c.kind==Kind.VOICE)"voice" else "hash",ui.muted,20).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=ui.dp(12) })
            r.addView(sp.line(c.name,15f),LinearLayout.LayoutParams(0,-2,1f).apply { rightMargin=ui.dp(8) })
            r.addView(sp.segment(if(c.kind==Kind.VOICE) voice else text,now.ordinal,c.name,enabled=enabled && !busy) { i ->
                editing=SpaceEdit.setLevel(m,role.id,c.id,Level.values()[i]);render() })
            card.addView(r)
        }
        val loose=m.channels.filter { it.category==null || m.categories.none { k -> k.id==it.category } }
        for(c in loose)level(c,true)
        for(fold in m.categories) {
            val inside=m.channels.filter { it.category==fold.id }
            if(inside.isEmpty())continue
            card.addView(sp.caps(fold.name,SpaceUi.HINT).apply { setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(2));textSize=12f })
            val hidden=role.access[fold.id]==Level.HIDE
            for(c in inside)level(c,!hidden)
            val r=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(16),ui.dp(8),ui.dp(10),ui.dp(8));minimumHeight=ui.dp(56) }
            r.addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
                addView(sp.line(s(R.string.sp_whole_fold,fold.name),15f))
                addView(sp.line(plural(R.plurals.sp_channels_n,inside.size)+(if(hidden) " · "+s(R.string.sp_role_sees_none) else ""),12.5f,0,ui.muted)) },
                LinearLayout.LayoutParams(0,-2,1f).apply { rightMargin=ui.dp(8) })
            r.addView(sp.segment(listOf(s(R.string.sp_lv_hide),s(R.string.sp_as_channel)),if(hidden) 0 else 1,s(R.string.sp_whole_fold,fold.name),enabled=!busy) { i ->
                editing=SpaceEdit.setLevel(m,role.id,fold.id,if(i==0) Level.HIDE else null);render() })
            card.addView(View(activity).apply { setBackgroundColor(SpaceUi.SEP) },LinearLayout.LayoutParams(-1,maxOf(1,ui.dp(1))))
            card.addView(r)
        }
        add(card,12)
        add(sp.text(s(R.string.sp_levels_note),12.5f,0,ui.muted).apply { setPadding(ui.dp(12),ui.dp(8),ui.dp(12),0) },12)
        // Messages: what is laid onto the channels' groups now (SpaceRights).
        add(sp.line(s(R.string.sp_messages),13f,1,ui.muted).apply { setPadding(ui.dp(12),ui.dp(22),0,ui.dp(8)) })
        val perms=sp.card()
        fun perm(bit:Int,label:Int,hint:Int?) {
            val on=role.perms and bit==bit
            sp.divider(perms,16)
            val sw=SpaceUi.Switch(activity,sp,on)
            val r=row(s(label),hint?.let { s(it) },null,sw,56,16f,0) { editing=SpaceEdit.setPerm(m,role.id,bit,!on);render() }
            sp.switchRole(r,s(label),on,s(R.string.notif_on),s(R.string.notif_off))
            perms.addView(r)
        }
        perm(Perm.DELETE_ANY,R.string.sp_p_delete_any,R.string.sp_p_delete_any_hint)
        perm(Perm.RESTRICT,R.string.sp_p_restrict,R.string.sp_p_restrict_hint)
        add(perms,12)
        // The pay: the owner's own (its vault), never in the document.
        val b=editBook
        if(b!=null) {
            val l=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(12),ui.dp(22),0,ui.dp(8)) }
            l.addView(sp.iconView("lock",ui.muted,16).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin=ui.dp(8) })
            l.addView(sp.line(s(R.string.sp_pay_private),13f,1,ui.muted))
            add(l)
            val pay=sp.card()
            val t=terms()
            pay.addView(row(s(R.string.sp_base_pay),s(R.string.sp_base_pay_sub),null,amount(salaryText ?: SpaceMoney.format(t?.optLong("salary") ?: 0L),"USDT",64) { salaryText=it },72,16f,0))
            sp.divider(pay,16)
            pay.addView(row(s(R.string.sp_share),null,null,amount(shareText ?: shareOf(t),"%",48) { shareText=it },64,16f,0))
            add(pay,12)
        }
        // Who has it.
        val holders=m.members.filterValues { it==role.id }.keys.sortedWith(compareBy(collator) { name(it) })
        if(holders.isNotEmpty()) {
            add(sp.line(s(R.string.sp_with_this_role,holders.size),13f,1,ui.muted).apply { setPadding(ui.dp(12),ui.dp(22),0,ui.dp(8)) })
            val who=sp.card()
            for(pk in holders) { sp.divider(who,70);who.addView(row(name(pk),null,sp.avatar(faceName(pk),pk,40,16f),null,64)) }
            add(who,12)
        }
        if(id!=null && m.roles.size>1) {
            val out=sp.card()
            out.addView(row(s(R.string.sp_role_remove),null,sp.iconView("trash",ui.danger),titleSize=16f,titleWeight=0,titleColor=ui.danger) {
                val fallback=m.roles.first { it.id!=role.id }
                confirm(s(R.string.sp_role_remove_q,role.name),s(R.string.sp_role_remove_text,fallback.name),s(R.string.sp_remove_short)) {
                    val o=original ?: return@confirm
                    editing=null
                    publish(SpaceEdit.removeRole(o,role.id,fallback.id),s(R.string.sp_role_removed)) { if(page is Page.RoleEdit)dropTop() } } })
            add(out,12,18)
        }
    }
    private fun shareOf(t:JSONObject?)=((t?.optLong("share") ?: 0L)/100.0).let { v -> if(v==Math.floor(v))v.toLong().toString() else v.toString().replace('.',',') }
    private fun amount(value:String,unit:String,width:Int,changed:(String)->Unit)=LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(14),0,ui.dp(14),0);background=sp.round(ui.surface2,sp.dpf(14f))
        addView(EditText(activity).apply { setText(value);setSingleLine(true);setTextColor(ui.ink);typeface=ui.titleFont;textSize=17f;background=null;setPadding(0,0,0,0)
            gravity=Gravity.END;minWidth=ui.dp(width);isSaveEnabled=false
            inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL;keyListener=android.text.method.DigitsKeyListener.getInstance("0123456789., ")
            addTextChangedListener(object:android.text.TextWatcher { override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
                override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {};override fun afterTextChanged(e:android.text.Editable?) { changed(e?.toString().orEmpty()) } }) })
        addView(sp.line(unit,14f,1,ui.muted).apply { setPadding(ui.dp(6),0,0,0) })
        layoutParams=LinearLayout.LayoutParams(-2,ui.dp(48))
    }
    private fun saveRole() {
        val m=editing ?: return;val o=original ?: return
        val title=roleName.trim()
        if(title.isEmpty()) { toast(s(R.string.sp_role_needed),"alert");return }
        val next=SpaceEdit.restyleRole(m,editingRole,title,roleColor)
        // The pay as typed, checked as the page did.
        var terms:JSONObject?=null
        val b=editBook
        if(b!=null && (salaryText!=null || shareText!=null)) {
            val t=terms()
            val salary=SpaceMoney.parse(salaryText ?: SpaceMoney.format(t?.optLong("salary") ?: 0L))
            val sh=(shareText ?: shareOf(t)).replace(",",".").trim()
            val share=if(Regex("^[0-9]{1,3}(\\.[0-9]{1,2})?$").matches(sh))Math.round(sh.toDouble()*100) else null
            if(salary==null || share==null || share>10_000) { toast(s(R.string.sp_check_role,title),"alert");return }
            terms=JSONObject(b.optJSONObject("terms")?.toString() ?: "{}").put(editingRole,JSONObject().put("salary",salary).put("share",share))
        }
        val changed=next!=o
        if(!changed && terms==null) { editing=null;dropTop();return }
        if(changed) {
            try { next.copy(v=if(next.needsV2()) SpaceManifest.VERSION else 1).validate() } catch(_:SpaceManifest.Invalid) { toast(s(R.string.sp_save_failed),"alert");return }
            if(!SpaceEdit.reachesEveryone(next)) { toast(s(R.string.sp_reach_everyone),"alert");return }
        }
        val draft=if(changed) draftOf(next) else null
        val sales=JSONObject(b?.optJSONObject("sales")?.toString() ?: "{}")
        var later=0;var rights=0
        work({
            if(draft!=null) { later=source.publish(draft);rights=source.rightsLeft() }
            if(terms!=null)source.setTerms(o.space,terms,sales)
        },s(R.string.sp_save_failed)) { ok ->
            if(!ok) { reload();return@work }
            editing=null
            reload {
                when { rights>0 -> toast(s(R.string.sp_rights_later),"clock");later>0 -> toast(s(R.string.sp_later),"clock");else -> toast(s(R.string.sp_role_saved)) }
                if(page is Page.RoleEdit)dropTop()
            }
        }
    }

    // ---------- the payroll ----------
    private var book:JSONObject?=null
    private var period=month(0)
    private var checked=false
    /** The payroll's fields as typed (kept across redraws). */
    private val typed=HashMap<String,String>()
    private fun openPayroll(m:SpaceManifest) { period=month(0);checked=false;typed.clear();book=null;push(Page.Payroll(m.space));readBook(m) }
    private fun readBook(m:SpaceManifest) {
        val id=m.space
        run(Runnable { val b=runCatching { source.book(id) }
            main.post { if(isClosed || page!=Page.Payroll(id))return@post
                b.exceptionOrNull()?.let { toast(it.message ?: s(R.string.sp_book_failed),"alert");dropTop();return@post }
                book=b.getOrNull() ?: JSONObject();render()
                // What went out is checked on the chain once per opening (credited, or failed and payable again).
                val journal=book?.optJSONArray("journal") ?: JSONArray()
                if(!checked && (0 until journal.length()).any { journal.optJSONObject(it)?.optString("state") in setOf("sent","unknown") }) {
                    checked=true
                    run(Runnable { val n=runCatching { source.checkPayouts(id) }.getOrDefault(0)
                        if(n>0)main.postDelayed({ if(!isClosed && page==Page.Payroll(id))space(id)?.let { readBook(it) } },12_000) })
                }
            } })
    }
    private fun pCard(title:Int?):LinearLayout {
        if(title!=null)add(sp.line(s(title),13f,1,ui.muted).apply { setPadding(ui.dp(12),ui.dp(20),0,ui.dp(8)) })
        return sp.card().also { add(it,12,if(title==null)12 else 0) }
    }
    private fun pNote(text:String)=add(sp.text(text,13f,0,ui.muted).apply { setPadding(ui.dp(12),ui.dp(10),ui.dp(12),0) })
    private fun payroll(m:SpaceManifest) {
        headBack();headTitle(s(R.string.sp_payroll))
        val b=book
        if(b==null) { pNote(s(R.string.mod_loading));return }
        val terms=b.optJSONObject("terms") ?: JSONObject()
        val sales=b.optJSONObject("sales")?.optJSONObject(period) ?: JSONObject()
        val journal=b.optJSONArray("journal") ?: JSONArray()
        val state=HashMap<String,String>()
        for(i in 0 until journal.length()) { val l=journal.optJSONObject(i) ?: continue;if(l.optString("period")==period && l.optString("state")!="failed")state[l.optString("member")]=l.optString("state") }
        // The month.
        val months=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;setPadding(0,ui.dp(8),0,0) }
        for(o in 0 downTo -2) { val mo=month(o);val on=mo==period
            months.addView(sp.line(mo,14f,if(on) 2 else 0,if(on) SpaceUi.ACCENT_INK else ui.ink).apply { setPadding(ui.dp(14),ui.dp(8),ui.dp(14),ui.dp(8))
                background=sp.round(if(on)ui.accent else ui.surface2,sp.dpf(16f));sp.radioRole(this,mo,on)
                isClickable=true;setOnClickListener { if(!on && !busy) { period=mo;typed.keys.removeAll { it.startsWith("sales:") };render() } } },
                LinearLayout.LayoutParams(-2,-2).apply { rightMargin=ui.dp(8) }) }
        add(months)
        for(r in m.roles) { val t=terms.optJSONObject(r.id)
            val card=pCard(null)
            card.addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(4))
                addView(sp.chip(r.name,r.color,26,13f)) })
            card.addView(field(s(R.string.sp_salary_usdt),"salary:${r.id}",SpaceMoney.format(t?.optLong("salary") ?: 0L)))
            card.addView(field(s(R.string.sp_share),"share:${r.id}",((t?.optLong("share") ?: 0L)/100.0).let { v -> if(v==Math.floor(v))v.toLong().toString() else v.toString() }))
        }
        val members=sortedMembers(m)
        add(sp.line(s(R.string.sp_sales_for,period),13f,1,ui.muted).apply { setPadding(ui.dp(12),ui.dp(20),0,ui.dp(8)) })
        val salesCard=sp.card().also { add(it,12) }
        for(pk in members) {
            val st=state[pk]
            salesCard.addView(sp.text(name(pk)+(st?.let { " · "+s(when(it) { "planned" -> R.string.sp_st_planned;"sent" -> R.string.sp_st_sent;"unknown" -> R.string.sp_st_unknown
                "confirmed" -> R.string.sp_st_confirmed;else -> R.string.sp_st_paid }) } ?: ""),15f,2).apply { setPadding(ui.dp(16),ui.dp(12),ui.dp(16),0) })
            salesCard.addView(field(s(R.string.sp_sales),"sales:$pk",sales.optLong(pk).takeIf { it>0 }?.let(SpaceMoney::format).orEmpty()))
        }
        if(members.isEmpty())salesCard.addView(sp.text(s(R.string.sp_nobody_due,period),15f,0,ui.muted).apply { setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(14)) })
        pNote(s(R.string.sp_pay_note))
        val actions=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        actions.addView(sp.button(s(R.string.sp_save),SpaceUi.Kind.SECONDARY) { val c=collect(m,b,members) ?: return@button
            work({ source.setTerms(m.space,c.first,c.second) },s(R.string.sp_save_failed)) { ok -> if(ok)toast(s(R.string.sp_saved));book=null;render();readBook(m) } }.also { sp.enable(it,!busy) },lp(b=10))
        actions.addView(sp.button(s(R.string.sp_pay_for,period),SpaceUi.Kind.PRIMARY,"wallet") { payout(m,b,members,state.keys) }.also { sp.enable(it,!busy) })
        add(actions,12,16)
    }
    private fun field(label:String,key:String,value:String)=LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(16),ui.dp(4),ui.dp(12),ui.dp(10))
        addView(sp.text(label,14f,0,ui.muted),LinearLayout.LayoutParams(0,-2,1f))
        addView(EditText(activity).apply { setText(typed[key] ?: value);setSingleLine(true);setTextColor(ui.ink);setHintTextColor(ui.muted);typeface=ui.titleFont;textSize=16f
            inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL;keyListener=android.text.method.DigitsKeyListener.getInstance("0123456789., ")
            gravity=Gravity.END;minWidth=ui.dp(120);isSaveEnabled=false;contentDescription=label
            background=sp.round(ui.surface2,sp.dpf(14f));setPadding(ui.dp(14),ui.dp(10),ui.dp(14),ui.dp(10))
            addTextChangedListener(object:android.text.TextWatcher { override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
                override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {};override fun afterTextChanged(e:android.text.Editable?) { typed[key]=e?.toString().orEmpty() } }) })
    }
    /** The typed terms and this month's sales, checked as the page did; null (told why) when something does not read. */
    private fun collect(m:SpaceManifest,b:JSONObject,members:List<String>):Pair<JSONObject,JSONObject>? {
        val terms=JSONObject(b.optJSONObject("terms")?.toString() ?: "{}")
        for(r in m.roles) { val t=terms.optJSONObject(r.id)
            val salary=SpaceMoney.parse(typed["salary:${r.id}"] ?: SpaceMoney.format(t?.optLong("salary") ?: 0L))
            val shareText=(typed["share:${r.id}"] ?: ((t?.optLong("share") ?: 0L)/100.0).toString()).replace(",",".").trim()
            val share=if(Regex("^[0-9]{1,3}(\\.[0-9]{1,2})?$").matches(shareText))Math.round(shareText.toDouble()*100) else null
            if(salary==null || share==null || share>10_000) { toast(s(R.string.sp_check_role,r.name),"alert");return null }
            terms.put(r.id,JSONObject().put("salary",salary).put("share",share))
        }
        val sales=JSONObject(b.optJSONObject("sales")?.toString() ?: "{}")
        val entered=JSONObject()
        for(pk in members) { val v=typed["sales:$pk"] ?: (b.optJSONObject("sales")?.optJSONObject(period)?.optLong(pk)?.takeIf { it>0 }?.let(SpaceMoney::format) ?: "")
            if(v.isBlank())continue
            val n=SpaceMoney.parse(v)
            if(n==null) { toast(s(R.string.sp_check_sales,name(pk)),"alert");return null }
            if(n>0)entered.put(pk,n) }
        if(entered.length()>0)sales.put(period,entered) else sales.remove(period)
        return terms to sales
    }
    private fun payout(m:SpaceManifest,b:JSONObject,members:List<String>,paid:Set<String>) {
        val c=collect(m,b,members) ?: return
        val total={ pk:String -> SpaceMoney.pay(c.first.optJSONObject(m.members[pk] ?: ""),c.second.optJSONObject(period)?.optLong(pk) ?: 0L) }
        val due=members.filter { it !in paid && total(it)>0 }
        val id=m.space
        var others=0
        work({ source.setTerms(id,c.first,c.second);others=runCatching { source.otherPhones() }.getOrDefault(0) },s(R.string.sp_save_failed)) { saved ->
            if(!saved)return@work // never a payout of terms that were not kept (review 2026-10-21)
            if(due.isEmpty()) { toast(s(R.string.sp_nobody_due,period),"alert");return@work }
            val sum=due.sumOf(total)
            val text=due.joinToString("; ") { name(it)+" — "+SpaceMoney.format(total(it))+" USDT" }+". "+s(R.string.sp_pay_total,SpaceMoney.format(sum))+
                (if(others>0)" "+s(R.string.sp_other_phone) else "")
            confirm(s(R.string.sp_pay_title,period),text,s(R.string.sp_to_pay),"wallet",danger=false) {
                var planned:JSONObject?=null
                work({ planned=source.preparePayout(id,period,due) },s(R.string.sp_save_failed)) { ok ->
                    val p=planned
                    if(!ok || p==null) { book=null;render();readBook(m);return@work }
                    val no=p.optJSONArray("noAddress") ?: JSONArray()
                    if(no.length()>0)toast(s(R.string.sp_no_address,(0 until no.length()).joinToString(", ") { name(no.optString(it)) }),"alert")
                    val token=p.opt("token") as? String
                    if((p.optJSONArray("lines")?.length() ?: 0)>0 && token!=null)source.pay(id,token)
                    book=null;render();readBook(m)
                }
            }
        }
    }
}

/** Chips that wrap onto the next line. */
internal class FlowRow(context:android.content.Context,private val gap:Int):android.view.ViewGroup(context) {
    override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int) {
        val max=MeasureSpec.getSize(widthMeasureSpec)-paddingLeft-paddingRight
        var x=0;var y=0;var line=0
        for(i in 0 until childCount) { val c=getChildAt(i);if(c.visibility==View.GONE)continue
            c.measure(MeasureSpec.makeMeasureSpec(max,MeasureSpec.AT_MOST),getChildMeasureSpec(heightMeasureSpec,0,c.layoutParams.height))
            if(x>0 && x+c.measuredWidth>max) { x=0;y+=line+gap;line=0 }
            x+=c.measuredWidth+gap;line=maxOf(line,c.measuredHeight) }
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec),y+line+paddingTop+paddingBottom)
    }
    override fun onLayout(changed:Boolean,l:Int,t:Int,r:Int,b:Int) {
        val max=r-l-paddingLeft-paddingRight
        var x=0;var y=0;var line=0
        for(i in 0 until childCount) { val c=getChildAt(i);if(c.visibility==View.GONE)continue
            if(x>0 && x+c.measuredWidth>max) { x=0;y+=line+gap;line=0 }
            c.layout(paddingLeft+x,paddingTop+y,paddingLeft+x+c.measuredWidth,paddingTop+y+c.measuredHeight)
            x+=c.measuredWidth+gap;line=maxOf(line,c.measuredHeight) }
    }
}
