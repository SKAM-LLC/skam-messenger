package com.skammessenger.chats

import android.app.AlertDialog
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** The group as this phone's pinned roster names it, for the panel. */
internal data class PanelGroup(val name:String,val owner:String,val members:List<Invitee>,val admins:Set<String>,val closed:Boolean,
                                 /** The name its document names (null: none yet - no photo or rename of it). */val documentName:String?=null)

/** What the native group panel reads and does (NativeTextPlugin). Off Main ([run]): [load], [candidates], [invite], [roster],
 * [rename], [leave], [close], [photo]. Main: [page] (a step whose sheet is the page's), [changed]. */
internal interface GroupPanelSource {
    val me:String
    val group:Long
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    fun load():PanelGroup?
    fun candidates():List<Invitee>
    fun invite(account:String)
    /** "admin", "unadmin", "transfer" or "remove" of [account]. */
    fun roster(kind:String,account:String)
    fun rename(name:String)
    fun leave()
    fun close()
    fun photo(key:String):ByteArray?
    /** The page's own step: "notif", "capture", "pots", "clear", "remove", "photo" or "profile" (of [account]). */
    fun page(kind:String,account:String="")
    /** The page reads the group again (its list, the chat header). */
    fun changed()
    /** Off Main: the group's shared media from this phone's history (SharedMedia), newest first. */
    fun media():List<SharedItem> = emptyList()
    /** Main: the panel goes and the group's chat shows the message [key]. */
    fun openMessage(key:String) {}
    /** Off Main: a shared photo's or voice message's plain bytes - the kept copy, or with [network] the server's; null when
     * it is not here (or gone). The caller wipes them. */
    fun mediaBytes(id:String,key:String,network:Boolean):ByteArray? = null
    // Invite links: off Main unless said; throw GroupLinkRefusal or a transport failure.
    fun links():List<GroupLinkInfo> = emptyList()
    /** A new link → its URL. */
    fun createLink(approval:Boolean,expiresAt:Long?,usageLimit:Int?):String = throw UnsupportedOperationException()
    fun revokeLink(id:String) {}
    fun requests():List<GroupJoinRequest> = emptyList()
    fun decide(account:String,approve:Boolean) {}
    /** Phase 2, an administrator: the waiting requests, and its decision (an approval its device signs; the owner's phone invites). */
    fun waiting():List<GroupJoinRequest> = emptyList()
    fun adminDecide(r:GroupJoinRequest,approve:Boolean) {}
    /** Off Main: how this account names [account]. */
    fun nameOf(account:String):String = account.take(8)+"…"
    /** Main: the system's «Поделиться» with [text]. */
    fun share(text:String) {}
    /** Off Main: the people this owner invited who have not joined yet (the vault's pending adds), named. */
    fun pending():List<Invitee> = emptyList()
    /** Off Main: until when the group's sound is off (0: on, -1: for good). */
    fun mutedUntil():Long = 0L
    // Who may write: off Main; null when the server's rules cannot be read now.
    fun permissions():PanelPermissions? = null
    fun setMembersWrite(on:Boolean) {}
    /** [forMs]: how long, null for good, 0 lifts it (the server's clock makes the end). */
    fun restrict(account:String,forMs:Long?) {}
    /** Off Main: the owner sets what the administrator [account] may do (GroupRights bits). */
    fun setAdminRights(account:String,rights:Int) {}
    /** Off Main: the group's grenades on or off, and the seconds between one thrower's throws. */
    fun setNades(enabled:Boolean,cooldown:Int) {}
    /** Off Main: a plain member let throw grenades, or stopped. */
    fun setNadeMember(account:String,allowed:Boolean) {}
}
/** The group's rules of writing: whether members write, and the members stopped until a time (null: for good); each
 * administrator's rights (GroupRights; absent: all). */
internal data class PanelPermissions(val membersWrite:Boolean,val restricted:Map<String,Long?>,val adminRights:Map<String,Int> = emptyMap(),
    val nades:ChatNades.Rules = ChatNades.Rules.OFF)

/** A v2 group's panel natively with its own logic (the page's
 * native-group-info.js showNativeGroupInfo): the summary, then «Добавить» (the owner's), «Участники» (the owner's «⋯»:
 * administrator, the hand-over, removal), «Уведомления», «Название» (the owner's or an administrator's) and «Управление»
 * (leave, close). The steps with a sheet of the page's own (the sound, screenshots, clearing, the pots, the photo) are the
 * page's. Main thread. */
internal class NativeGroupPanel private constructor(private val activity:ComponentActivity,private val source:GroupPanelSource,
                                                    private val onClosed:()->Unit):Closeable {
    companion object {
        private val TILE_ICONS=mapOf("add" to "add-member","manage" to "group","media" to "gallery","notif" to "bell","rename" to "pencil","options" to "settings")
        private val TILE_WORDS=mapOf("add" to R.string.panel_tile_add,"manage" to R.string.panel_tile_members,"media" to R.string.panel_tile_media,
            "notif" to R.string.panel_tile_sound,"rename" to R.string.panel_tile_name,"options" to R.string.panel_tile_more)
        private const val FRESH_MS=4_000L
        private const val FRESH_BIG_MS=15_000L
        /** [start]: a section opened at once (the chat's «N заявок на вступление»: "requests"); Back from it is the summary. */
        fun show(activity:ComponentActivity,source:GroupPanelSource,onClosed:()->Unit,start:String?=null)=
            NativeGroupPanel(activity,source,onClosed).also { it.section=start;it.mount() }
        private val FORBIDDEN=Regex("[\"\\\\\\u0000-\\u001f\\u007f-\\u009f]")
    }
    private val ui=WalletUi(activity)
    private val main=Handler(Looper.getMainLooper())
    private val closed=AtomicBoolean(false)
    // A tap outside the field being typed in ends the typing (TypingEnds: the name edited in place kept its cursor).
    private val cover=object:FrameLayout(activity) {
        override fun dispatchTouchEvent(ev:android.view.MotionEvent):Boolean { TypingEnds.down(this,ev,body);return super.dispatchTouchEvent(ev) }
    }.apply { isSaveEnabled=false;setBackground(ui.background());isClickable=true }
    private val title=ui.text("",19f,true).apply { maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END }
    private val body=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(16),ui.dp(4),ui.dp(16),ui.dp(40))
        isFocusable=true;isFocusableInTouchMode=true }
    private var section:String?=null
    /** The name is changed in place, by the pencil beside it (no «Название» tile). */
    private var naming=false
    /** What is typed in the name while it is renamed (review 2026-11-10: a voice message playing in the panel drew it again
     * every second and the typed name went back to the old one). */
    private var namingText:String?=null
    /** «⋮» top right: the group's other steps; only on the summary. */
    private val more=ImageView(activity).apply {
        setImageDrawable(androidx.appcompat.content.res.AppCompatResources.getDrawable(activity,R.drawable.space_ic_dots)?.mutate()?.apply { setTint(ui.ink) })
        setPadding(ui.dp(12),ui.dp(12),ui.dp(12),ui.dp(12));contentDescription=activity.getString(R.string.contact_more);isClickable=true
        background=ui.pressable(24,android.graphics.Color.TRANSPARENT)
        setOnClickListener { if(busy || closed.get())return@setOnClickListener;open("options") }
    }
    private var group:PanelGroup?=null
    private var busy=false
    private var loaded=false
    private var failedLoad=false
    /** The member menu or a question shown: closed with the panel (a lock never leaves names over the lock screen). */
    private var asked:AlertDialog?=null
    private val invited=HashSet<String>()
    /** «Добавить»'s people as read last: shown at once when it opens again, and read anew behind them. */
    private var people:List<Invitee>?=null
    /** Invited and not joined yet, under «Участники» for the owner. */
    private var pendingPeople:List<Invitee> = emptyList()
    private var mutedUntil=0L
    private val photos=HashMap<String,Bitmap?>()
    private val faces=java.util.concurrent.Executors.newSingleThreadExecutor()
    private var back:androidx.activity.OnBackPressedCallback?=null
    private var stopInsets:()->Unit={}
    /** The keyboard going away ends the edit, unsaved, as a tap elsewhere does. */
    private var imeSeen=false
    private val imeWatch=android.view.ViewTreeObserver.OnGlobalLayoutListener {
        if(closed.get())return@OnGlobalLayoutListener
        if(!naming) { imeSeen=false;return@OnGlobalLayoutListener }
        val up=androidx.core.view.ViewCompat.getRootWindowInsets(cover)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==true
        if(up)imeSeen=true else if(imeSeen && !busy) { imeSeen=false;naming=false;main.post { if(!closed.get())render() } }
    }

    private fun str(id:Int)=activity.getString(id)
    private fun toast(text:String)=com.skammessenger.chats.AppNotice.show(activity,text,long=true)
    private fun mount() {
        val head=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(4),ui.dp(8),ui.dp(16),ui.dp(8)) }
        head.addView(ui.iconButton("back",str(R.string.find_back)) { goBack() },LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
        head.addView(title.apply { setPadding(ui.dp(8),0,0,0) },LinearLayout.LayoutParams(0,-2,1f))
        head.addView(more,LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
        val column=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;addView(head);addView(CallSlot(activity),LinearLayout.LayoutParams(-1,-2))
            addView(ScrollView(activity).apply { isFillViewport=true;isVerticalScrollBarEnabled=false;addView(body) },LinearLayout.LayoutParams(-1,0,1f)) }
        cover.addView(column,FrameLayout.LayoutParams(-1,-1))
        cover.translationZ=Motion.OVER_TABS;activity.addContentView(cover,FrameLayout.LayoutParams(-1,-1))
        TwoPane.keepRight(activity,cover) { close() } // A wide window: right of the left column.
        Motion.pushIn(cover)
        stopInsets=ChatInsets.keep(cover,column,bottom=true)
        cover.viewTreeObserver.addOnGlobalLayoutListener(imeWatch)
        back=object:androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed()=goBack() }.also { activity.onBackPressedDispatcher.addCallback(activity,it) }
        reload()
        stopWatch=ScreenWatch.add(watch);main.postDelayed(fresh,FRESH_MS)
    }
    /** On ScreenWatch's beat (TECH-AUDIT-2026-11-24: one timer for every screen, slower with SKAM behind). */
    private var stopWatch:()->Unit={}
    private val watch=object:Runnable { override fun run() { if(closed.get())return;if(!source.alive()) { close();return } } }
    /** 2026-11-19 (emulators): a panel opened before the roster changed kept the old count, members and «приглашение
     * отправлено» - the group is read again every few seconds while nothing is being done, typed or asked, and drawn again
     * only when it changed (on the summary, the members and «Добавить»; other sections just keep the new facts). */
    private val fresh=object:Runnable { override fun run() { if(closed.get())return
        // A big group's roster is read less often (each read names every member from the vault, on the shared lane).
        main.postDelayed(this,if((group?.members?.size ?: 0)>50)FRESH_BIG_MS else FRESH_MS)
        if(busy || naming || asked?.isShowing==true || !loaded)return
        source.run(Runnable { val r=runCatching { source.load() }.getOrNull() ?: return@Runnable
            val pend=runCatching { source.pending() }.getOrNull();val mute=runCatching { source.mutedUntil() }.getOrNull()
            main.post { if(closed.get() || busy || naming)return@post
                val nowPending=pend ?: pendingPeople;val nowMuted=mute ?: mutedUntil
                if(r==group && nowPending==pendingPeople && nowMuted==mutedUntil)return@post
                invited.removeAll(r.members.map { it.account }.toSet()+group?.members?.map { it.account }.orEmpty())
                group=r;pendingPeople=nowPending;mutedUntil=nowMuted;if(section==null || section=="manage")render() } }) } }
    /** The arrow and Back: a section returns to the panel, the panel closes (as the page's). */
    /** The sections «назад» goes back through (UI audit 2026-11-04: «Ссылки-приглашения» opened from «Добавить» went back to
     * the summary, past «Добавить»); a section shown again after its own step is not a step. Empty on the summary. */
    private val trail=ArrayList<String?>()
    private fun open(next:String) { endNaming();trail.add(section);section=next;render();Motion.contentIn(body) }
    /** A tap anywhere else ends the renaming, unsaved, and the keyboard goes. */
    private fun endNaming() { if(!naming)return;naming=false;ChatInsets.hideKeyboard(cover) }
    private fun goBack() { if(busy)return;if(naming) { naming=false;ChatInsets.hideKeyboard(cover);render();return }
        if(section!=null) { var prev:String?=null
            while(trail.isNotEmpty()) { val p=trail.removeAt(trail.lastIndex);if(p!=section) { prev=p;break } }
            section=prev;render();Motion.contentIn(body) } else close() }
    private fun reload(after:()->Unit={}) {
        source.run(Runnable {
            val r=runCatching { source.load() }
            val pend=runCatching { source.pending() }.getOrNull();val mute=runCatching { source.mutedUntil() }.getOrNull()
            main.post { if(closed.get())return@post
                pend?.let { pendingPeople=it };mute?.let { mutedUntil=it }
                // A load that failed (offline, a timeout) keeps what is shown and says so: only a real «none» is «not a member».
                if(r.isFailure) { failedLoad=group==null;if(group!=null)toast(str(R.string.panel_failed));render();return@post }
                failedLoad=false;group=r.getOrNull();loaded=true;render();after() } 
        })
    }
    private fun writable(g:PanelGroup)=!g.closed && source.me in g.members.map { it.account }
    private fun canEdit(g:PanelGroup)=writable(g) && (g.owner==source.me || source.me in g.admins)
    private fun isOwner(g:PanelGroup)=writable(g) && g.owner==source.me
    private fun line(g:PanelGroup)=when {
        source.me !in g.members.map { it.account } -> str(R.string.panel_not_member)
        g.closed -> str(R.string.chats_group_closed)
        else -> activity.resources.getQuantityString(R.plurals.panel_members,g.members.size,g.members.size)
    }
    private fun face(key:String,letter:String,side:Int)=ChatAvatarView(activity,ui.titleFont).apply {
        set(letter,AvatarTone.colors(key.removePrefix("peer:")),photos[key])
        if(!photos.containsKey(key)) { photos[key]=null;val v=this
            // One queue for every photo of the panel (never a thread per person).
            if(!closed.get())runCatching { faces.execute { if(closed.get())return@execute
                val b=runCatching { source.photo(key) }.getOrNull();val bmp=try { ChatAvatar.decode(b,side) } finally { b?.fill(0) }
                main.post { if(closed.get()) { bmp?.recycle();return@post };photos[key]=bmp;if(bmp!=null && v.isAttachedToWindow)v.set(letter,AvatarTone.colors(key.removePrefix("peer:")),bmp) } } } }
    }
    private fun row(text:String,danger:Boolean=false,run:()->Unit)=ui.text(text,16f).apply {
        if(danger)setTextColor(ui.danger);setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(14));background=ui.pressable(16,ui.surface);isClickable=true
        setOnClickListener { if(!busy && !closed.get())run() }
    }
    private fun add(v:View,top:Int=0)=body.addView(v,LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(top) })
    private fun note(text:String)=add(ui.text(text,14f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(10),ui.dp(4),ui.dp(6)) })

    private fun render() {
        body.removeAllViews()
        val g=group ?: run { title.text=str(R.string.panel_title);note(str(if(failedLoad)R.string.panel_failed else if(loaded)R.string.panel_not_member else R.string.group_new_loading));return }
        // The name by its pencil, «Ещё» in «⋮», the media right on the summary - the other tiles stay.
        val tabs=buildList {
            if(isOwner(g))add("add" to R.string.panel_tab_add)
            add("manage" to R.string.panel_tab_members);add("notif" to R.string.panel_tab_notif)
        }
        more.visibility=if(section==null)View.VISIBLE else View.GONE
        title.text=tabs.firstOrNull { it.first==section }?.let { str(it.second) } ?: when(section) {
            "links" -> str(R.string.panel_links);"rights" -> str(R.string.panel_rights);"link_new" -> str(R.string.links_create);"requests" -> str(R.string.panel_requests);"rules" -> str(R.string.group_rules)
            "nades" -> str(R.string.panel_nades);"options" -> str(R.string.panel_tab_options);"media" -> str(R.string.panel_tab_media);"rename" -> str(R.string.panel_tab_rename)
            else -> str(R.string.panel_title) }
        if(section==null)trail.clear()
        if(section==null) {
            val photoEditable=canEdit(g) && !g.documentName.isNullOrEmpty()
            add(LinearLayout(activity).apply {
                orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;setPadding(0,ui.dp(12),0,ui.dp(8))
                addView(FrameLayout(activity).apply { clipChildren=false
                    addView(face("group:${source.group}",g.name.trim().take(1).uppercase(),ui.dp(96)).apply {
                        // The group's photo full size on a tap; none yet: where from, for whoever may set it.
                        contentDescription=str(R.string.avatar_open);isClickable=true
                        setOnClickListener { val p=photos["group:${source.group}"]
                            if(p!=null && !closed.get())AvatarViewer.open(activity,ui,g.name,p,{ source.photo("group:${source.group}") },{ !closed.get() && source.alive() })
                            else if(p==null && photoEditable && !busy)source.page("photo") } },
                        FrameLayout.LayoutParams(ui.dp(96),ui.dp(96)))
                    // The group photo changes from the pencil by the empty avatar.
                    if(photoEditable)addView(ImageView(activity).apply {
                        setImageDrawable(ui.icon("pencil",NativeChatListView.ACCENT_INK));setPadding(ui.dp(7),ui.dp(7),ui.dp(7),ui.dp(7))
                        background=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL;setColor(ui.accent) }
                        contentDescription=str(R.string.panel_photo);isClickable=true
                        setOnClickListener { if(!busy && !closed.get())source.page("photo") }
                    },FrameLayout.LayoutParams(ui.dp(32),ui.dp(32),Gravity.BOTTOM or Gravity.END))
                },LinearLayout.LayoutParams(ui.dp(96),ui.dp(96)))
                addView(nameRow(g),LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(10) })
                addView(ui.text(line(g),14f,secondary=true).apply { gravity=Gravity.CENTER })
            })
            // Each section an icon tile with a short word under it, as the contact card's.
            val bar=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;setPadding(0,ui.dp(12),0,ui.dp(8)) }
            for((key,label) in tabs) bar.addView(LinearLayout(activity).apply {
                orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;setPadding(ui.dp(2),ui.dp(12),ui.dp(2),ui.dp(10));background=ui.pressable(14,ui.surface)
                isClickable=true;contentDescription=str(label)
                val silent=key=="notif" && silent()
                if(silent)contentDescription=str(label)+", "+soundWord()
                addView(ImageView(activity).apply { setImageDrawable(ui.icon(if(silent)"bell-off" else TILE_ICONS[key] ?: "menu",ui.accent)) },LinearLayout.LayoutParams(ui.dp(24),ui.dp(24)))
                addView(ui.text(if(silent)soundWord() else str(TILE_WORDS[key] ?: label),11.5f).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(6),0,0);maxLines=1
                    if(android.os.Build.VERSION.SDK_INT>=26)setAutoSizeTextTypeUniformWithConfiguration(8,12,1,android.util.TypedValue.COMPLEX_UNIT_SP) },
                    LinearLayout.LayoutParams(-1,ui.dp(22)))
                setOnClickListener { if(busy || closed.get())return@setOnClickListener;if(key=="notif") { source.page("notif");return@setOnClickListener };open(key) }
            },LinearLayout.LayoutParams(0,-2,1f).apply { setMargins(ui.dp(3),0,ui.dp(3),0) })
            add(bar)
            media() // The group's media open at once in its profile.
            return
        }
        when(section) {
            "manage" -> members(g)
            "add" -> candidates()
            "rename" -> rename(g)
            "options" -> options(g)
            "media" -> media()
            "links" -> if(isOwner(g))links() else { section=null;render() }
            "link_new" -> if(isOwner(g))linkNew() else { section=null;render() }
            "requests" -> if(canEdit(g))requests(isOwner(g)) else { section=null;render() }
            "rules" -> if(canEdit(g))rules(g) else { section=null;render() }
            "nades" -> if(canEdit(g) && ChatNades.on)nades(g) else { section=null;render() }
            "rights" -> if(isOwner(g))rights(g) else { section=null;render() }
        }
    }
    private fun silent()=mutedUntil==-1L || mutedUntil>System.currentTimeMillis()
    /** Until when it is silent: «навсегда», or the time (and the day, when not today). */
    private fun soundWord():String {
        if(mutedUntil==-1L)return str(R.string.panel_sound_forever)
        val today=android.text.format.DateUtils.isToday(mutedUntil)
        val at=android.text.format.DateUtils.formatDateTime(activity,mutedUntil,android.text.format.DateUtils.FORMAT_SHOW_TIME or
            (if(today)0 else android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_ABBREV_MONTH or android.text.format.DateUtils.FORMAT_NO_YEAR))
        return activity.getString(R.string.panel_sound_until,at)
    }
    /** Main: the sound was chosen: the tile shows it at once. */
    fun soundChanged() {
        if(closed.get())return
        source.run(Runnable { val mute=runCatching { source.mutedUntil() }.getOrNull() ?: return@Runnable
            main.post { if(closed.get() || mute==mutedUntil)return@post;mutedUntil=mute;if(section==null && !naming)render() } })
    }
    // ---- invite links and join requests ----
    /** Off Main [read], then [show] on Main while the section is still [at]. */
    private fun <T> read(at:String,body:LinearLayout,read:()->T,show:(T)->Unit) {
        source.run(Runnable { val r=runCatching { read() }
            main.post { if(closed.get() || section!=at)return@post;body.removeAllViews()
                r.onSuccess(show).onFailure { body.addView(ui.text(str(R.string.panel_failed),14f,secondary=true)) } } })
    }
    private fun links() {
        add(ui.button(str(R.string.links_create)) { if(!busy) { open("link_new") } },8)
        val list=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL };add(list,12)
        list.addView(ui.text(str(R.string.group_new_loading),14f,secondary=true))
        val date=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT)
        read("links",list,{ source.links() }) { got ->
            if(got.isEmpty()) { list.addView(ui.text(str(R.string.links_none),14f,secondary=true));return@read }
            for(l in got) list.addView(LinearLayout(activity).apply {
                orientation=LinearLayout.VERTICAL;setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12));background=ui.pressable(14,ui.surface)
                // Every link lets whoever comes in at once.
                val state=when { l.revoked -> str(R.string.link_state_revoked);!l.live -> str(R.string.link_state_dead);l.approval -> str(R.string.link_by_approval);else -> "" }
                val made=activity.getString(R.string.link_from,date.format(java.util.Date(l.created)))
                addView(ui.text(if(state.isEmpty())made else "$state · $made",15f,true))
                val facts=buildList {
                    add(if(l.usageLimit!=null)activity.getString(R.string.link_uses_of,l.uses,l.usageLimit) else activity.getString(R.string.link_uses,l.uses))
                    l.expiresAt?.let { add(activity.getString(R.string.link_until,date.format(java.util.Date(it)))) }
                    if(l.pending>0)add(activity.getString(R.string.link_pending,l.pending))
                }
                addView(ui.text(facts.joinToString(" · "),13f,secondary=true))
                if(l.url==null && !l.revoked)addView(ui.text(str(R.string.link_other_phone),12f,secondary=true))
                val url=l.url
                if(url!=null && !l.revoked && l.live)addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL
                    addView(ui.button(str(R.string.link_copy)) { copyLink(url) },LinearLayout.LayoutParams(0,-2,1f).apply { rightMargin=ui.dp(4) })
                    addView(ui.button(str(R.string.link_share)) { if(!busy && !closed.get())source.share(url) },LinearLayout.LayoutParams(0,-2,1f).apply { leftMargin=ui.dp(4) })
                },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(10) })
                if(!l.revoked) { isClickable=true;setOnClickListener { if(!busy)linkMenu(l) } }
                contentDescription=(if(state.isEmpty())made else "$state, $made")+", "+facts.joinToString(", ")
            },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(6) })
        }
    }
    private fun linkMenu(l:GroupLinkInfo) {
        val url=l.url
        val items=buildList {
            if(url!=null) {
                add(str(R.string.link_copy) to { copyLink(url) })
                add(str(R.string.link_share) to { source.share(url) })
            }
            add(str(R.string.link_revoke) to { confirm(str(R.string.link_revoke_title) to str(R.string.link_revoke_text)) {
                work({ source.revokeLink(l.id) },R.string.link_revoked_done) { section="links";render() } } })
        }
        val d=AlertDialog.Builder(activity).setItems(items.map { it.first }.toTypedArray()) { _,i -> items[i].second() }.create()
        asked=d;ui.showSteady(d)
    }
    private fun copyLink(url:String) {
        val clip=android.content.ClipData.newPlainText(str(R.string.panel_links),url)
        // Android 13+: the clipboard preview does not show it (the link is a key to the group).
        clip.description.extras=android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE",true) }
        activity.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(clip);toast(str(R.string.link_copied))
    }
    /** A new
     * link is always «без одобрения» (this phone adds whoever asks by it, GroupLinkLane.autoPass) with no use limit, and
     * lives an hour or for good. Links made before keep their own choice. */
    private var linkForever=false
    private fun linkNew() {
        val card=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;background=ui.card(16) }
        for((forever,label) in listOf(false to R.string.link_expiry_hour,true to R.string.link_forever)) {
            card.addView(LinearLayout(activity).apply {
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(14))
                background=ui.pressable(16,android.graphics.Color.TRANSPARENT);isClickable=true;contentDescription=str(label);isSelected=forever==linkForever
                addView(ui.text(str(label),16f),LinearLayout.LayoutParams(0,-2,1f))
                if(forever==linkForever)addView(android.widget.ImageView(activity).apply { setImageDrawable(ui.icon("check",ui.accent)) },LinearLayout.LayoutParams(ui.dp(22),ui.dp(22)))
                setOnClickListener { if(!busy && !closed.get() && linkForever!=forever) { linkForever=forever;render() } }
            },LinearLayout.LayoutParams(-1,-2))
        }
        add(ui.text(str(R.string.link_expiry),13f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(8),ui.dp(4),ui.dp(6)) },4)
        add(card)
        add(ui.button(str(R.string.links_create)) {
            if(busy || closed.get())return@button
            val expiresAt=if(linkForever)null else System.currentTimeMillis()+3600_000L
            var url:String?=null
            // Shown in the list with its «Скопировать» and «Поделиться».
            work({ url=source.createLink(false,expiresAt,null) },R.string.link_made) { if(url!=null) { section="links";render() } }
        },16)
    }
    // ---- who may write ----
    private var rulesRead:PanelPermissions?=null
    private fun rules(g:PanelGroup) {
        val list=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL };add(list)
        list.addView(ui.text(str(R.string.group_new_loading),14f,secondary=true))
        read("rules",list,{ source.permissions() ?: throw IllegalStateException() }) { p ->
            rulesRead=p
            list.addView(ui.text(str(R.string.group_rules_who),14f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(4),0,ui.dp(6)) })
            for((on,label) in listOf(true to R.string.group_rules_all,false to R.string.group_rules_admins)) list.addView(row((if(p.membersWrite==on)"● " else "○ ")+str(label)) {
                if(p.membersWrite!=on)work({ source.setMembersWrite(on) },R.string.group_rules_saved) { section="rules";render() } },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(6) })
            val stopped=g.members.filter { it.account in p.restricted }
            list.addView(ui.text(str(R.string.group_rules_stopped),14f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(18),0,ui.dp(6)) })
            if(stopped.isEmpty())list.addView(ui.text(str(R.string.group_rules_nobody),14f,secondary=true).apply { setPadding(ui.dp(4),0,0,0) })
            val date=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT)
            for(m in stopped) list.addView(row(m.name+" · "+(p.restricted[m.account]?.let { activity.getString(R.string.group_rules_until,date.format(java.util.Date(it))) } ?: str(R.string.group_rules_forever))) {
                confirm(m.name to str(R.string.group_rules_lift_text)) { work({ source.restrict(m.account,0L) },R.string.group_rules_lifted) { section="rules";render() } } },
                LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(6) })
        }
    }
    private fun restrictMenu(m:Invitee) {
        val terms=listOf(R.string.link_expiry_hour to 3600_000L,R.string.link_expiry_day to 86400_000L,R.string.link_expiry_week to 7*86400_000L,R.string.group_rules_forever to -1L)
        val d=AlertDialog.Builder(activity).setTitle(activity.getString(R.string.group_restrict_title,m.name)).setItems(terms.map { str(it.first) }.toTypedArray()) { _,i ->
            val ms=terms[i].second
            work({ source.restrict(m.account,if(ms<0)null else ms) },R.string.group_restricted_done) }.create()
        asked=d;ui.showSteady(d)
    }
    // ---- grenades: on or off, how often each one throws, who ----
    private fun nades(g:PanelGroup) {
        val list=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL };add(list)
        list.addView(ui.text(str(R.string.group_new_loading),14f,secondary=true))
        read("nades",list,{ source.permissions() ?: throw IllegalStateException() }) { p ->
            val n=p.nades;val sec=(n.cooldownMs/1000).toInt()
            val gap={ LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(6) } }
            val again={ section="nades";render() }
            list.addView(toggle(str(R.string.nades_on),n.enabled) { on -> work({ source.setNades(on,sec) },R.string.group_rules_saved,again) },gap())
            list.addView(ui.text(str(R.string.nades_how_often),14f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(18),0,ui.dp(6)) })
            for(s in ChatNades.PRESETS) list.addView(row((if(sec==s)"● " else "○ ")+ChatNades.every(activity,s)) {
                if(sec!=s)work({ source.setNades(n.enabled,s) },R.string.group_rules_saved,again) },gap())
            val own=sec !in ChatNades.PRESETS
            list.addView(row(if(own)"● "+activity.getString(R.string.nades_own_value,ChatNades.every(activity,sec)) else "○ "+str(R.string.nades_own)) {
                ownTime(n.enabled,sec) },gap())
            list.addView(ui.text(str(R.string.nades_who),14f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(18),0,ui.dp(6)) })
            val plain=g.members.filter { it.account!=g.owner && it.account !in g.admins && it.account!=source.me }
            if(plain.isEmpty())list.addView(ui.text(str(R.string.nades_nobody),13f,secondary=true).apply { setPadding(ui.dp(4),0,ui.dp(4),ui.dp(4)) })
            for(m in plain) list.addView(toggle(m.name,m.account in n.throwers) { on -> work({ source.setNadeMember(m.account,on) },R.string.group_rules_saved,again) },gap())
        }
    }
    private fun toggle(label:String,on:Boolean,changed:(Boolean)->Unit)=android.widget.Switch(activity).apply {
        text=label;textSize=16f;setTextColor(ui.ink);isChecked=on;typeface=ui.bodyFont
        setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(12));background=ui.pressable(16,ui.surface);minHeight=ui.dp(52)
        setOnCheckedChangeListener { _,now -> changed(now) } }
    /** «Своё время»: hours, minutes and seconds, from 5 s to 24 h. */
    private fun ownTime(enabled:Boolean,seconds:Int) {
        if(busy)return
        fun picker(max:Int,at:Int)=android.widget.NumberPicker(activity).apply { minValue=0;maxValue=max;value=at.coerceIn(0,max)
            if(android.os.Build.VERSION.SDK_INT>=29)textColor=ui.ink }
        val h=picker(24,seconds/3600);val m=picker(59,seconds%3600/60);val s=picker(59,seconds%60)
        val box=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;setPadding(ui.dp(8),ui.dp(12),ui.dp(8),0)
            for((p,label) in listOf(h to R.string.nades_h,m to R.string.nades_m,s to R.string.nades_s)) {
                addView(p,LinearLayout.LayoutParams(-2,-2));addView(ui.text(str(label),15f,secondary=true).apply { setPadding(ui.dp(4),0,ui.dp(10),0) }) } }
        val d=AlertDialog.Builder(activity).setTitle(str(R.string.nades_own_title)).setView(box)
            .setPositiveButton(str(R.string.panel_save)) { _,_ -> val total=h.value*3600+m.value*60+s.value
                if(total<5 || total>86_400)toast(str(R.string.nades_own_bad))
                else if(total!=seconds)work({ source.setNades(enabled,total) },R.string.group_rules_saved) { section="nades";render() } }
            .setNegativeButton(str(R.string.group_new_cancel),null).create()
        asked=d;ui.showSteady(d)
    }
    private fun requests(owner:Boolean) {
        val list=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL };add(list)
        list.addView(ui.text(str(R.string.group_new_loading),14f,secondary=true))
        val decide={ r:GroupJoinRequest,yes:Boolean -> if(owner)source.decide(r.account,yes) else source.adminDecide(r,yes) }
        read("requests",list,{ (if(owner)source.requests() else source.waiting()).map { it to source.nameOf(it.account) } }) { got ->
            if(got.isEmpty()) { list.addView(ui.text(str(R.string.requests_none),14f,secondary=true));return@read }
            for((r,name) in got) list.addView(LinearLayout(activity).apply {
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(4),ui.dp(8),ui.dp(4),ui.dp(8));minimumHeight=ui.dp(58)
                addView(face("peer:"+r.account,name.trim().take(1).uppercase(),ui.dp(42)),LinearLayout.LayoutParams(ui.dp(42),ui.dp(42)))
                addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(12),0,0,0)
                    addView(ui.text(name,16f).apply { maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END })
                    if(r.approvedBy!=null)addView(ui.text(str(R.string.request_by_admin),12f,secondary=true)) },LinearLayout.LayoutParams(0,-2,1f))
                run {
                    addView(ui.text(str(R.string.request_decline),14f).apply { setTextColor(ui.danger);setPadding(ui.dp(10),ui.dp(10),ui.dp(10),ui.dp(10));isClickable=true
                        setOnClickListener { work({ decide(r,false) },R.string.request_declined) { section="requests";render() } } })
                    addView(ui.text(str(R.string.request_approve),14f).apply { setTextColor(ui.accent);setPadding(ui.dp(10),ui.dp(10),ui.dp(10),ui.dp(10));isClickable=true
                        setOnClickListener { work({ decide(r,true) },if(owner)R.string.request_approved else R.string.request_approved_admin) { section="requests";render() } } })
                }
            },LinearLayout.LayoutParams(-1,-2))
        }
    }
    // «Медиа»: photos, files, voice and links of this phone's history.
    private var mediaKind="photo"
    private var mediaItems:List<SharedItem>?=null
    private fun media() {
        val chips=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;isBaselineAligned=false;setPadding(0,ui.dp(4),0,ui.dp(8)) }
        val labels=mapOf("photo" to R.string.panel_media_photo,"file" to R.string.panel_media_file,"voice" to R.string.panel_media_voice,"link" to R.string.panel_media_link)
        for(k in SharedMedia.KINDS) chips.addView(ui.text(str(labels.getValue(k)),13f).apply {
            gravity=Gravity.CENTER;setPadding(ui.dp(6),ui.dp(8),ui.dp(6),ui.dp(8));isClickable=true;isSelected=k==mediaKind
            // One line, smaller when needed (German «Sprachnachrichten» broke in the middle of the word, emulator 2026-11-04).
            maxLines=1;if(android.os.Build.VERSION.SDK_INT>=26)setAutoSizeTextTypeUniformWithConfiguration(8,13,1,android.util.TypedValue.COMPLEX_UNIT_SP)
            setTextColor(if(k==mediaKind)NativeChatListView.ACCENT_INK else ui.accent)
            background=ui.pressable(16,if(k==mediaKind)ui.accent else ui.surface)
            setOnClickListener { if(closed.get())return@setOnClickListener;endNaming();mediaKind=k;render() }
        },LinearLayout.LayoutParams(0,ui.dp(42),1f).apply { setMargins(ui.dp(3),0,ui.dp(3),0) })
        add(chips)
        val items=mediaItems
        if(items==null) {
            note(str(R.string.group_new_loading))
            source.run(Runnable { val r=runCatching { source.media() }.getOrDefault(emptyList())
                main.post { if(closed.get())return@post;mediaItems=r;if(section=="media" || (section==null && !naming))render() } })
            return
        }
        val shown=items.filter { it.kind==mediaKind }
        if(shown.isEmpty()) { note(str(R.string.panel_media_none));return }
        if(mediaKind=="photo") { photoGrid(shown);return }
        val when_=java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM)
        if(mediaKind=="voice") { for(it in shown.take(300)) add(voiceRow(it,when_),6);return }
        for(it in shown.take(300)) add(LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(12),ui.dp(10),ui.dp(12),ui.dp(10));background=ui.pressable(14,ui.surface);isClickable=true
            addView(ui.text(it.title.ifEmpty { str(labels.getValue(it.kind)) },15f).apply { maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END })
            addView(ui.text(when_.format(java.util.Date(it.ts)),12f,secondary=true))
            contentDescription=it.title+", "+when_.format(java.util.Date(it.ts))
            setOnClickListener { _ -> if(!closed.get())source.openMessage(it.key.substringBefore('#')) }
        },6)
    }
    // «Фото» shows the photos themselves (a tap: full screen; a hold: «Показать в чате»), «Голосовые» plays
    // them right here.
    private val thumbs=object:LinkedHashMap<String,android.graphics.Bitmap>(32,.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,android.graphics.Bitmap>?)=size>120 }
    private val thumbsAsked=HashSet<String>()
    private fun photoGrid(shown:List<SharedItem>) {
        val cols=3;val gap=ui.dp(3)
        val side=((activity.resources.displayMetrics.widthPixels-ui.dp(32))/cols-gap).coerceAtLeast(ui.dp(60))
        val grid=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        var row:LinearLayout?=null
        val list=shown.take(300)
        val wanted=ArrayList<Triple<String,String,ImageView>>()
        for((i,it) in list.withIndex()) {
            if(i%cols==0) { row=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL };grid.addView(row,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=gap }) }
            val cell=ImageView(activity).apply { scaleType=ImageView.ScaleType.CENTER_CROP;setBackgroundColor(ui.surface2);isClickable=true
                clipToOutline=true;outlineProvider=object:android.view.ViewOutlineProvider() {
                    override fun getOutline(v:View,o:android.graphics.Outline) { o.setRoundRect(0,0,v.width,v.height,ui.dp(6).toFloat()) } }
                contentDescription=str(R.string.panel_media_photo)
                val id=it.mediaId
                val cached=id?.let { k -> thumbs[k] }
                if(cached!=null)setImageBitmap(cached) else it.thumb?.let { t -> softThumb(t)?.let { b -> setImageBitmap(b) } }
                setOnClickListener { _ -> if(!closed.get())openPhoto(it) }
                setOnLongClickListener { _ -> if(!closed.get())photoMenu(it);true }
            }
            row!!.addView(cell,LinearLayout.LayoutParams(side,side).apply { rightMargin=gap })
            val id=it.mediaId;val key=it.mediaKey
            if(id!=null && key!=null && thumbs[id]==null && thumbsAsked.add(id))wanted.add(Triple(id,key,cell))
        }
        add(grid)
        // One after another on one thread (the vault reads them in turn anyway), only the copies kept on this phone.
        if(wanted.isNotEmpty()) source.run(Runnable {
            for((id,key,cell) in wanted) { if(closed.get())break
                val plain=runCatching { source.mediaBytes(id,key,network=false) }.getOrNull()
                val bmp=try { plain?.let { p -> ChatMedia.decode(p,side) } } finally { plain?.fill(0) }
                main.post { if(closed.get()) { bmp?.recycle();return@post }
                    if(bmp!=null) { thumbs[id]=bmp;if(cell.isAttachedToWindow)cell.setImageBitmap(bmp) } } } })
    }
    /** A photo's sent preview (a tiny JPEG), blurred by scaling: until the photo itself is read. */
    private fun softThumb(thumb:String):android.graphics.Bitmap? = runCatching {
        val bytes=android.util.Base64.decode(thumb,android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
        if(bytes.size>2048)return@runCatching null
        val src=android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: return@runCatching null
        if(src.width>96 || src.height>96) { src.recycle();return@runCatching null }
        android.graphics.Bitmap.createScaledBitmap(src,maxOf(4,src.width/2),maxOf(4,src.height/2),true).also { if(it!==src)src.recycle() }
    }.getOrNull()
    private fun openPhoto(it:SharedItem) {
        val id=it.mediaId ?: run { source.openMessage(it.key.substringBefore('#'));return }
        val key=it.mediaKey ?: return
        val viewer=AvatarViewer.open(activity,ui,it.title.ifEmpty { str(R.string.panel_media_photo) },thumbs[id],{ source.mediaBytes(id,key,network=true) },
            { !closed.get() && source.alive() },listOf(str(R.string.panel_show_in_chat) to { if(!closed.get())source.openMessage(it.key.substringBefore('#')) }))
        photoViewer=viewer
    }
    private var photoViewer:NativePhotoViewer?=null
    private fun photoMenu(it:SharedItem) {
        val items=listOf(str(R.string.panel_show_in_chat) to { if(!closed.get())source.openMessage(it.key.substringBefore('#')) })
        val d=AlertDialog.Builder(activity).setItems(items.map { i -> i.first }.toTypedArray()) { _,i -> items[i].second() }.create()
        asked=d;ui.showSteady(d)
    }
    /** A voice message's row: play / pause on the left, its length and date; a tap on the rest shows it in the chat. */
    private fun voiceRow(it:SharedItem,when_:java.text.DateFormat):View = LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(10),ui.dp(8),ui.dp(12),ui.dp(8))
        background=ui.pressable(14,ui.surface);isClickable=true
        val playing=VoicePlayback.current(it.key) && !VoicePlayback.paused
        val loading=voiceLoading==it.key
        addView(ImageView(activity).apply { setImageDrawable(ui.icon(if(playing)"pause" else "play",NativeChatListView.ACCENT_INK))
            scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ui.dp(10),ui.dp(10),ui.dp(10),ui.dp(10));background=ui.accentFill(0f,oval=true)
            alpha=if(loading).5f else 1f;contentDescription=str(R.string.chats_voice_message);isClickable=true
            setOnClickListener { _ -> playVoice(it) } },LinearLayout.LayoutParams(ui.dp(42),ui.dp(42)).apply { rightMargin=ui.dp(12) })
        addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
            val secs=(it.durationMs+500)/1000 // rounded as the chat's voice bubble shows it (NativeChatScreen.clock)
            addView(ui.text(str(R.string.chats_voice_message)+" · "+String.format(java.util.Locale.ROOT,"%d:%02d",secs/60,secs%60),15f))
            addView(ui.text(when_.format(java.util.Date(it.ts)),12f,secondary=true)) },LinearLayout.LayoutParams(0,-2,1f))
        setOnClickListener { _ -> if(!closed.get())source.openMessage(it.key.substringBefore('#')) }
    }
    private var voiceLoading:String?=null
    private val voiceTick=object:Runnable { override fun run() { if(closed.get())return
        if(!naming && (section=="media" || section==null)) { if(mediaKind=="voice")render() }
        if(VoicePlayback.item!=null && !VoicePlayback.paused)main.postDelayed(this,1000) } }
    private fun playVoice(it:SharedItem) {
        if(closed.get())return
        if(VoicePlayback.current(it.key)) { VoicePlayback.toggle(activity);render();main.postDelayed(voiceTick,300);return }
        val id=it.mediaId ?: return;val key=it.mediaKey ?: return
        if(voiceLoading!=null)return
        voiceLoading=it.key;render()
        source.run(Runnable {
            val bytes=runCatching { source.mediaBytes(id,key,network=true) }.getOrNull()
            main.post {
                voiceLoading=null
                if(closed.get()) { bytes?.fill(0);return@post }
                if(bytes==null) { render();toast(str(R.string.chats_voice_failed));return@post }
                VoicePlayback.start(activity,VoicePlayback.Item(it.key,"group:"+source.group,group?.name ?: "",it.durationMs),bytes) {
                    if(!closed.get())toast(str(R.string.chats_voice_failed)) }
                render();main.postDelayed(voiceTick,300)
            }
        })
    }
    private fun members(g:PanelGroup) {
        val owner=isOwner(g)
        // The owner first, then the administrators, then everyone else in the group's order (UI audit 2026-10-31).
        for(m in g.members.sortedBy { when { it.account==g.owner -> 0;it.account in g.admins -> 1;else -> 2 } }) {
            val role=when { m.account==g.owner -> str(R.string.panel_role_owner);m.account in g.admins -> str(R.string.panel_role_admin);else -> "" }
            val me=m.account==source.me
            add(LinearLayout(activity).apply {
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(4),ui.dp(8),ui.dp(4),ui.dp(8));minimumHeight=ui.dp(58)
                addView(face(if(me)"me" else "peer:"+m.account,(if(me)m.name.ifBlank { str(R.string.chats_you) } else m.name).trim().take(1).uppercase(),ui.dp(42)),LinearLayout.LayoutParams(ui.dp(42),ui.dp(42)))
                addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(12),0,0,0)
                    addView(ui.text(if(me)str(R.string.chats_you) else m.name,16f).apply { maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END })
                    if(role.isNotEmpty())addView(ui.text(role,13f,secondary=true)) },LinearLayout.LayoutParams(0,-2,1f))
                if(!me) { isClickable=true;setOnClickListener { if(!busy)source.page("profile",m.account) } }
                val manager=owner || (canEdit(g) && m.account!=g.owner && m.account !in g.admins)
                if(manager && !me)addView(ui.iconButton("menu",str(R.string.panel_member_actions)) { memberMenu(g,m) },LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)))
            })
        }
        if(!owner)return
        val joined=g.members.map { it.account }.toSet()
        val known=(people.orEmpty()+pendingPeople).associateBy { it.account }
        val waiting=(pendingPeople.map { it.account }+invited).distinct().filter { it !in joined }
        if(waiting.isEmpty())return
        add(ui.text(str(R.string.panel_pending_title),13f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(18),ui.dp(4),ui.dp(4)) })
        for(account in waiting) {
            val name=known[account]?.name ?: (account.take(8)+"…")
            add(LinearLayout(activity).apply {
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(4),ui.dp(8),ui.dp(4),ui.dp(8));minimumHeight=ui.dp(58);alpha=.75f
                addView(face("peer:$account",name.trim().take(1).uppercase(),ui.dp(42)),LinearLayout.LayoutParams(ui.dp(42),ui.dp(42)))
                addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(12),0,0,0)
                    addView(ui.text(name,16f).apply { maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END })
                    addView(ui.text(str(R.string.panel_pending_wait),13f,secondary=true)) },LinearLayout.LayoutParams(0,-2,1f))
                isClickable=true;setOnClickListener { if(!busy)source.page("profile",account) }
            })
        }
    }
    /** A member who may not write gets
     * «Разрешить писать» right in its menu (the list under «Кто может писать» was the only way). */
    private fun writeItem(m:Invitee,p:PanelPermissions?):Pair<String,()->Unit> =
        if(p?.restricted?.containsKey(m.account)==true) str(R.string.group_unrestrict) to {
            work({ source.restrict(m.account,0L) },R.string.group_rules_lifted) { render() } }
        else str(R.string.group_restrict) to { restrictMenu(m) }
    /** A plain member is let throw grenades, or stopped, from its menu too (null: the rules are not read). */
    private fun nadeItem(m:Invitee,p:PanelPermissions?):Pair<String,()->Unit>? {
        if(!ChatNades.on)return null
        val on=m.account in (p ?: return null).nades.throwers
        return str(if(on)R.string.group_nade_deny else R.string.group_nade_allow) to {
            work({ source.setNadeMember(m.account,!on) },R.string.group_rules_saved) { render() } }
    }
    private fun memberMenu(g:PanelGroup,m:Invitee) {
        if(busy)return
        val admin=m.account in g.admins
        if(!isOwner(g)) { if(!admin && m.account!=g.owner)adminMenu(g,m);return }
        if(admin) { ownerMenu(g,m,null);return }
        busy=true
        source.run(Runnable { val p=runCatching { source.permissions() }.getOrNull()
            main.post { busy=false;if(!closed.get())ownerMenu(g,m,p) } })
    }
    private fun ownerMenu(g:PanelGroup,m:Invitee,p:PanelPermissions?) {
        val admin=m.account in g.admins
        val items=listOfNotNull(
            if(admin) null else writeItem(m,p),
            if(admin) null else nadeItem(m,p),
            if(admin) str(R.string.panel_rights) to { rightsFor=m;open("rights") } else null,
            str(if(admin)R.string.panel_unadmin else R.string.panel_admin) to { change(if(admin)"unadmin" else "admin",m,if(admin)R.string.panel_unadmin_done else R.string.panel_admin_done,null) },
            str(R.string.panel_transfer) to { change("transfer",m,R.string.panel_transfer_done,str(R.string.panel_transfer_title) to activity.getString(R.string.panel_transfer_text,m.name)) },
            str(R.string.panel_remove) to { change("remove",m,R.string.panel_remove_done,str(R.string.panel_remove_title) to activity.getString(R.string.panel_remove_text,m.name)) })
        val d=AlertDialog.Builder(activity).setTitle(m.name).setItems(items.map { it.first }.toTypedArray()) { _,i -> items[i].second() }.create()
        asked=d;ui.showSteady(d)
    }
    /** An administrator's menu for a plain member: what its rights allow - restricting, removing. */
    private fun adminMenu(g:PanelGroup,m:Invitee) {
        busy=true
        source.run(Runnable {
            val p=runCatching { source.permissions() }.getOrNull()
            main.post {
                busy=false;if(closed.get())return@post
                val rights=p?.adminRights
                val items=listOfNotNull(
                    if(GroupRights.may(source.me,g.owner,g.admins,rights,GroupRights.RESTRICT))writeItem(m,p) else null,
                    nadeItem(m,p),
                    if(GroupRights.may(source.me,g.owner,g.admins,rights,GroupRights.REMOVE))str(R.string.panel_remove) to {
                        change("remove",m,R.string.panel_remove_done,str(R.string.panel_remove_title) to activity.getString(R.string.panel_remove_text,m.name)) } else null)
                if(items.isEmpty()) { toast(str(R.string.panel_no_right));return@post }
                val d=AlertDialog.Builder(activity).setTitle(m.name).setItems(items.map { it.first }.toTypedArray()) { _,i -> items[i].second() }.create()
                asked=d;ui.showSteady(d)
            }
        })
    }
    // ---- an administrator's rights, the owner's «мультитул» ----
    private var rightsFor:Invitee?=null
    private fun rights(g:PanelGroup) {
        val m=rightsFor?.takeIf { it.account in g.admins } ?: run { section="manage";render();return }
        note(activity.getString(R.string.rights_of,m.name))
        val list=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL };add(list)
        list.addView(ui.text(str(R.string.group_new_loading),14f,secondary=true))
        read("rights",list,{ source.permissions() ?: throw IllegalStateException() }) { p ->
            val now=p.adminRights[m.account] ?: GroupRights.ALL
            for((bit,label) in GroupRights.LIST) list.addView(android.widget.Switch(activity).apply {
                text=str(label);textSize=16f;setTextColor(ui.ink);isChecked=(now and bit)!=0;typeface=ui.bodyFont // UI audit 2026-11-01: Golos.
                setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(12));background=ui.pressable(16,ui.surface);minHeight=ui.dp(52)
                setOnCheckedChangeListener { _,on -> val next=if(on)now or bit else now and bit.inv()
                    work({ source.setAdminRights(m.account,next) },R.string.rights_saved) { section="rights";render() } }
            },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(6) })
        }
    }
    private fun confirm(question:Pair<String,String>?,run:()->Unit) {
        if(question==null) { run();return }
        val d=AlertDialog.Builder(activity).setTitle(question.first).setMessage(question.second)
            .setPositiveButton(str(R.string.panel_yes)) { _,_ -> run() }.setNegativeButton(str(R.string.group_new_cancel),null).create()
        asked=d;ui.showSteady(d)
    }
    /** One change of the roster at a time; the panel reads the group again after it (as the page's). */
    private fun work(job:()->Unit,done:Int,after:()->Unit={}) {
        if(busy || closed.get())return
        busy=true
        // Said while it works (UI audit 2026-10-21: the panel looked dead during a slow change).
        val shownTitle=title.text;title.text=str(R.string.panel_working);title.announceForAccessibility(title.text)
        source.run(Runnable {
            val r=runCatching { job() }
            main.post {
                busy=false
                if(closed.get())return@post
                title.text=shownTitle
                // No notice for a change the panel itself shows («Группа переименована» over everything).
                r.onSuccess { source.changed();reload(after) }.onFailure { e ->
                    toast(str(if((e.message ?: "").contains("owner_transfer_required"))R.string.panel_owner_leave else R.string.panel_failed));reload() }
            }
        })
    }
    private fun change(kind:String,m:Invitee,done:Int,question:Pair<String,String>?)=confirm(question) { work({ source.roster(kind,m.account) },done) }
    private fun candidates() {
        add(row(str(R.string.panel_links)) { open("links") },4)
        add(row(str(R.string.panel_requests)) { open("requests") },6)
        val list=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL };add(list)
        val kept=people
        if(kept!=null)drawPeople(list,kept) else list.addView(ui.text(str(R.string.group_new_loading),14f,secondary=true))
        source.run(Runnable {
            val read=runCatching { source.candidates() }
            main.post {
                if(closed.get() || section!="add" || list.parent==null)return@post
                val got=read.getOrNull() ?: run { if(kept==null) { list.removeAllViews();list.addView(ui.text(str(R.string.group_new_people_failed),14f,secondary=true)) };return@post }
                if(got==kept)return@post
                people=got;drawPeople(list,got)
            }
        })
    }
    private fun drawPeople(list:LinearLayout,got:List<Invitee>) {
        list.removeAllViews()
        if(got.isEmpty()) { list.addView(ui.text(str(R.string.panel_add_none),14f,secondary=true));return }
        val waiting=pendingPeople.map { it.account }.toSet()
        for(p in got) list.addView(LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(4),ui.dp(8),ui.dp(4),ui.dp(8))
            addView(face("peer:"+p.account,p.name.trim().take(1).uppercase(),ui.dp(40)),LinearLayout.LayoutParams(ui.dp(40),ui.dp(40)))
            addView(ui.text(p.name,16f).apply { maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END;setPadding(ui.dp(12),0,0,0) },LinearLayout.LayoutParams(0,-2,1f))
            if(p.account in invited || p.account in waiting)addView(ui.text(str(R.string.panel_invited),13f,secondary=true))
            else { val row=this
                addView(ui.text(str(R.string.panel_invite),14f).apply { setTextColor(ui.accent);setPadding(ui.dp(10),ui.dp(10),ui.dp(10),ui.dp(10));isClickable=true
                    setOnClickListener { inviteInPlace(p,row,this) } }) }
        },LinearLayout.LayoutParams(-1,-2))
    }
    /** «пригласить» fades into «приглашение отправлено» where it stood; nothing else is drawn again. */
    private fun inviteInPlace(p:Invitee,row:LinearLayout,button:TextView) {
        if(busy || closed.get() || !button.isEnabled)return
        button.isEnabled=false;button.animate().alpha(.45f).setDuration(120).start()
        source.run(Runnable {
            val r=runCatching { source.invite(p.account) }
            main.post {
                if(closed.get())return@post
                if(r.isFailure) { button.isEnabled=true;button.animate().alpha(1f).setDuration(120).start();toast(str(R.string.panel_failed));return@post }
                invited.add(p.account);source.changed()
                val sent=ui.text(str(R.string.panel_invited),13f,secondary=true).apply { alpha=0f }
                button.animate().alpha(0f).setDuration(140).withEndAction {
                    val at=row.indexOfChild(button);if(at<0 || closed.get())return@withEndAction
                    row.removeViewAt(at);row.addView(sent,at);sent.animate().alpha(1f).setDuration(200).start() }.start()
            }
        })
    }
    /** The name and, for whoever may change it, its pencil; once tapped, the name itself is the field, the keyboard up. */
    private fun nameRow(g:PanelGroup):View {
        if(!naming || !canEdit(g)) return LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER
            addView(ui.text(g.name,22f,true).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(2),0,ui.dp(4)) },LinearLayout.LayoutParams(-2,-2))
            if(canEdit(g))addView(ImageView(activity).apply {
                setImageDrawable(ui.icon("pencil",ui.muted));setPadding(ui.dp(8),ui.dp(8),ui.dp(8),ui.dp(8));isClickable=true
                contentDescription=str(R.string.panel_tab_rename);background=ui.pressable(20,android.graphics.Color.TRANSPARENT)
                setOnClickListener { if(busy || closed.get())return@setOnClickListener;naming=true;namingText=null;render() }
            },LinearLayout.LayoutParams(ui.dp(38),ui.dp(38)).apply { leftMargin=ui.dp(4) })
        }
        // The name itself, in the title's size and
        // face, is edited in place - no box round it; the check beside it saves.
        val field=EditText(activity).apply { isSaveEnabled=false;isSingleLine=true;filters=arrayOf(InputFilter.LengthFilter(60))
            setText(namingText ?: g.documentName.orEmpty());typeface=ui.titleFont;textSize=22f;setTextColor(ui.ink);gravity=Gravity.CENTER
            background=null;backgroundTintList=null;setPadding(0,ui.dp(2),0,ui.dp(4))
            imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            setSelection(text.length) }
        field.addTextChangedListener(object:android.text.TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
            override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
            override fun afterTextChanged(s:android.text.Editable?) { if(naming)namingText=s?.toString() } })
        val save={ saveName(g,field.text?.toString().orEmpty()) }
        field.setOnEditorActionListener { _,action,_ -> if(action==android.view.inputmethod.EditorInfo.IME_ACTION_DONE) { save();true } else false }
        field.post { if(closed.get() || !naming)return@post;field.requestFocus()
            (activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.showSoftInput(field,0) }
        return LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
            addView(View(activity),LinearLayout.LayoutParams(ui.dp(54),1)) // as wide as the check: the name stays centred
            addView(field,LinearLayout.LayoutParams(0,-2,1f))
            addView(ui.iconButton("check",str(R.string.panel_save)) { save() },LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)).apply { leftMargin=ui.dp(6) })
        }
    }
    private fun saveName(g:PanelGroup,typed:String) {
        if(busy || closed.get())return
        val name=typed.trim { (it.isWhitespace() && it !in '\u001c'..'\u001f') || it=='\uFEFF' }
        when {
            name.isEmpty() -> toast(str(R.string.group_new_name_empty))
            FORBIDDEN.containsMatchIn(name) -> toast(str(R.string.group_new_name_bad))
            name==g.documentName -> { naming=false;ChatInsets.hideKeyboard(cover);render() }
            else -> { ChatInsets.hideKeyboard(cover);work({ source.rename(name) },R.string.panel_renamed) { naming=false;render() } }
        }
    }
    private fun rename(g:PanelGroup) {
        val field=EditText(activity).apply { isSaveEnabled=false;isSingleLine=true;filters=arrayOf(InputFilter.LengthFilter(60));setText(g.documentName.orEmpty());ui.styleInput(this) }
        add(ui.text(str(R.string.group_new_name),14f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(12),0,ui.dp(6)) });add(field)
        add(ui.button(str(R.string.panel_save)) {
            val name=field.text?.toString()?.trim { (it.isWhitespace() && it !in '\u001c'..'\u001f') || it=='﻿' }.orEmpty()
            when {
                name.isEmpty() -> toast(str(R.string.group_new_name_empty))
                FORBIDDEN.containsMatchIn(name) -> toast(str(R.string.group_new_name_bad))
                name==g.documentName -> {}
                else -> work({ source.rename(name) },R.string.panel_renamed) { section=null;render() }
            }
        },12)
    }
    private fun options(g:PanelGroup) {
        val member=writable(g) // A closed group, or one left: removed from the list, nothing else (as the page's).
        val owner=isOwner(g)
        if(canEdit(g))add(row(str(R.string.group_rules)) { open("rules") },8)
        if(canEdit(g) && ChatNades.on)add(row(str(R.string.panel_nades)) { open("nades") },8)
        // Phase 2: an administrator decides join requests too (the owner's are in «Пригласить»).
        if(canEdit(g) && !owner)add(row(str(R.string.panel_requests)) { open("requests") },8)
        // No shared pots in the Google Play build: it has no wallet.
        if(member && com.skammessenger.Store.testnet(activity))add(row(str(R.string.panel_pots)) { source.page("pots") },8)
        add(row(str(R.string.panel_capture)) { source.page("capture") },8)
        if(member)add(row(str(R.string.panel_clear),true) { source.page("clear") },16) else add(row(str(R.string.panel_remove_chat),true) { source.page("remove") },16)
        if(member && !owner)add(row(str(R.string.panel_leave),true) { confirm(str(R.string.panel_leave_title) to str(R.string.panel_leave_text)) {
            work({ source.leave() },R.string.panel_left) { close() } } },8)
        if(owner) {
            add(row(str(R.string.panel_leave),true) { toast(str(R.string.panel_owner_leave));open("manage") },8)
            if(!g.closed)add(row(str(R.string.panel_close),true) { confirm(str(R.string.panel_close_title) to str(R.string.panel_close_text)) {
                work({ source.close() },R.string.panel_closed) { close() } } },8)
        }
    }
    fun raise() { if(!closed.get())cover.bringToFront() }
    /** A page sheet over the panel (its sound, its photo, the pots): Back is the sheet's; back from it, what it changed shows. */
    fun setCovered(covered:Boolean) {
        if(closed.get())return
        val was=cover.visibility!=View.VISIBLE
        cover.visibility=if(covered)View.GONE else View.VISIBLE;back?.isEnabled=!covered;if(covered)Motion.stepAside(cover)
        // The photo is dropped, not recycled: the face may still draw it until the reload.
        if(was && !covered) { photos.remove("group:${source.group}");reload() }
    }
    override fun close() {
        if(!closed.compareAndSet(false,true))return
        stopWatch();main.removeCallbacks(fresh);runCatching { cover.viewTreeObserver.removeOnGlobalLayoutListener(imeWatch) };back?.remove();back=null;runCatching { stopInsets() };faces.shutdownNow();runCatching { asked?.dismiss() };asked=null;ChatInsets.hideKeyboard(cover)
        Motion.pushOut(cover) { (cover.parent as? ViewGroup)?.removeView(cover);for(b in photos.values)b?.recycle();photos.clear() }
        onClosed()
    }
}
