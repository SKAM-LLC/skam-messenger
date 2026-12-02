package com.skammessenger.chats

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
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
import androidx.activity.OnBackPressedCallback
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** One contact as the card shows it. [shown] the name shown (the nickname first), [own] the name its owner gave. */
internal data class CardContact(val shown:String?,val own:String,val handle:String,val nickname:String,val added:Boolean,val revision:Long)

/** What the native contact card reads and does (NativeTextPlugin). Text thread unless it says main. */
internal interface ContactCardSource {
    val peer:String
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    fun contact():CardContact?
    /** The contact permission's open work: "pending" or "conflict" with what it wants (true: add), or null. */
    fun work():Pair<String,Boolean>?
    fun verified():Boolean
    fun setVerified(verified:Boolean)
    fun photo():ByteArray?
    /** Adds or removes the contact (the permission exchange); the stage it ends in: "applied", "pending" or "conflict". */
    fun choose(added:Boolean,revision:Long):String
    /** The own name for the contact ("" its owner's); throws VaultException(CONFLICT) when it changed meanwhile. */
    fun nickname(revision:Long,nickname:String)
    /** Main: the page's facts the card shows - whether the chat is muted and the account blocked. */
    fun facts(done:(muted:Boolean,blocked:Boolean)->Unit)
    /** Main: one of the page's own actions with its own sheet: mute, block, report, clear, delete. */
    fun page(action:String)
    /** Main: a call (the page's call screen). */
    fun call()
    /** Main: the page reads this contact again (its list, the chat header). */
    fun changed()
    /** Main: the frames and «Админ» chips of these accounts from the page (ChatListSource.frames). */
    fun frames(keys:List<String>,done:(org.json.JSONObject?)->Unit) { done(null) }
    /** The account as the server knows it: "deleted", "blocked" (by SKAM's administration) or null. */
    fun state():String? = null
    /** How this phone sends to the contact (LinkMode's code; the direct chat's LINK mark). Off Main. */
    fun link():Long = 0L
    /** Off Main: the contact's link choice set. */
    fun setLink(code:Long) {}
    /** Main: «Устройства поблизости» asked when missing (a direct way needs it); [done] on Main, all granted. */
    fun askNearby(done:(Boolean)->Unit) { done(true) }
    /** This account's id (the in-person code names it). */
    fun me():String? = null
    /** Main: «Устройства поблизости» asked, then the link looks for the phone that
     * shows or scanned the code with [secret]; [done] false without the permission. */
    fun pairInPerson(secret:ByteArray,done:(Boolean)->Unit) { done(false) }
    /** Main: the camera on the other phone's code; [done] with its text, or null. */
    fun scanPair(done:(String?)->Unit):java.io.Closeable? = null
}

/** A contact's profile natively, as the web's Tone profile - the photo, the name,
 * «@handle · В ваших контактах», write / call / sound / more, the security code and block / report. The actions with a
 * sheet of their own are the page's (the card steps aside while it shows them). Opened from the native chat's header;
 * closed by back, the chat's close and the account's lock. Main thread. */
internal class NativeContactCard private constructor(private val activity:ComponentActivity,private val source:ContactCardSource,
                                                      private val onWrite:()->Unit,private val onClosed:()->Unit):Closeable {
    companion object {
        fun show(activity:ComponentActivity,source:ContactCardSource,onWrite:()->Unit,onClosed:()->Unit):NativeContactCard {
            require(Looper.myLooper()==Looper.getMainLooper())
            return NativeContactCard(activity,source,onWrite,onClosed).also { it.mount() }
        }
        /** The web's security code: BLAKE2b-128 of the account key, in groups of four hex digits. */
        fun code(peer:String):String {
            val key=android.util.Base64.decode(peer,android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
            val out=ByteArray(16)
            check(com.skammessenger.SodiumRuntime.instance.cryptoGenericHash(out,16,key,key.size.toLong()))
            return out.joinToString("") { "%02X".format(it) }.chunked(4).joinToString(" ")
        }
    }
    private val ui=WalletUi(activity)
    private val main=Handler(Looper.getMainLooper())
    private val closed=AtomicBoolean(false)
    /** Shown now over the page (a page toast is then shown natively: the page's own is under this). */
    fun onTop()=!closed.get() && cover.visibility==View.VISIBLE
    private val cover=FrameLayout(activity).apply { isClickable=true;isSaveEnabled=false;setBackground(ui.background()) }
    private val body=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
    private var back:OnBackPressedCallback?=null
    private var stopInsets:()->Unit={}
    private var contact:CardContact?=null;private var work:Pair<String,Boolean>?=null;private var verified=false
    private var photo:android.graphics.Bitmap?=null;private var muted=false;private var blocked=false;private var state:String?=null
    private var link=LinkMode.AUTO
    private var busy=false
    // Main thread: the dialogs the card opened - protected as the app's window is (ScreenCapturePolicy.follow) and closed with it.
    private val dialogs=ArrayList<android.app.Dialog>()
    private fun <T:android.app.Dialog> held(dialog:T):T {
        dialogs.add(dialog);dialog.setOnDismissListener { dialogs.remove(dialog) }
        com.skammessenger.ScreenCapturePolicy.follow(activity,dialog.window);return dialog
    }
    /** On ScreenWatch's beat (TECH-AUDIT-2026-11-24: one timer for every screen, slower with SKAM behind). */
    private var stopWatch:()->Unit={}
    private val watch=object:Runnable { override fun run() { if(closed.get())return;if(!source.alive()) { close();return } } }
    // The contact's frame, its «Администрация SKAM» and the page's background in the frame's colours (the page's panel).
    private val frames:FrameLooks=FrameLooks("",{ keys,done -> source.frames(keys,done) }) { if(!closed.get())render() }
    private val backdrop=FrameBackdrop(activity)

    private fun mount() {
        val column=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        val page=FrameLayout(activity)
        page.addView(body,FrameLayout.LayoutParams(-1,-2))
        column.addView(CallSlot(activity),LinearLayout.LayoutParams(-1,-2))
        val scroll=ScrollView(activity).apply { isFillViewport=true;isVerticalScrollBarEnabled=false;addView(page) }
        column.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        // The frame's halo from the very top of the screen, under the status bar too (as «Аккаунт»): on the cover,
        // behind the column that keeps the bar's room, as tall as the bar more, going up with the page.
        val halo=NativeChatListView.css(activity,NativeAccountPage.BACKDROP).toInt()
        cover.addView(backdrop,FrameLayout.LayoutParams(-1,halo))
        column.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> val lp=backdrop.layoutParams;val h=halo+column.paddingTop
            if(lp.height!=h) { lp.height=h;backdrop.layoutParams=lp } }
        scroll.setOnScrollChangeListener { _,_,y,_,_ -> backdrop.translationY=-y.toFloat() }
        cover.addView(column,FrameLayout.LayoutParams(-1,-1))
        cover.translationZ=Motion.OVER_TABS;activity.addContentView(cover,ViewGroup.LayoutParams(-1,-1))
        TwoPane.keepRight(activity,cover) { close() } // A wide window: right of the left column.
        Motion.pushIn(cover)
        stopInsets=ChatInsets.keep(cover,column,bottom=true)
        cover.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v:View)=Unit
            // Posted: closing removes this cover, and the parent may be walking its children now (review 2026-10-20, 11).
            override fun onViewDetachedFromWindow(v:View) { main.post { close() } }
        })
        back=object:OnBackPressedCallback(true) { override fun handleOnBackPressed()=close() }.also { activity.onBackPressedDispatcher.addCallback(activity,it) }
        render();reload();stopWatch=ScreenWatch.add(watch);frames.refresh(listOf(source.peer))
        // The page's first answer can come before its lookup of this account: asked again a moment later.
        main.postDelayed({ if(!closed.get())frames.refresh(listOf(source.peer)) },1500)
    }
    private fun toast(text:String)=com.skammessenger.chats.AppNotice.show(activity,text)
    private fun s(id:Int,vararg args:Any)=activity.getString(id,*args)

    /** Reads the contact (and asks the page for its facts), then draws. */
    /** Main: read again (a block or another change made from the card). */
    fun refresh() { if(!closed.get())reload() }
    private fun reload() {
        val side=(NativeAccountPage.AVATAR*activity.resources.displayMetrics.density).toInt()
        val accepted=source.run {
            val c=runCatching { source.contact() }.getOrNull();val w=runCatching { source.work() }.getOrNull()
            val v=runCatching { source.verified() }.getOrDefault(false)
            val st=runCatching { source.state() }.getOrNull()
            val l=if(LinkMode.offered(activity))runCatching { LinkMode.of(source.link()) }.getOrDefault(LinkMode.AUTO) else LinkMode.AUTO
            val p=if(st=="deleted" || st=="blockedMe")null else runCatching { ChatAvatar.decode(source.photo(),side) }.getOrNull()
            main.post { if(closed.get())return@post;contact=c;work=w;verified=v;photo=p;state=st;link=l;loaded=true;render()
                source.facts { m,b -> if(!closed.get()) { muted=m;blocked=b;render() } } }
        }
        if(!accepted)close()
    }

    /** The contact read once: until then the hero is blank. */
    private var loaded=false
    private fun render() {
        body.removeAllViews()
        val c=contact
        val gone=state=="deleted"
        // Someone who blocked this account shows only «Заблокирован» and «⋮» (clear and delete the chat).
        val blockedMe=state=="blockedMe"
        val name=if(gone)s(R.string.peer_deleted_name) else c?.shown ?: if(loaded)s(R.string.chats_no_name) else ""
        // The header: back, «Профиль», «Изменить» for a saved contact.
        val head=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(8),ui.dp(6),ui.dp(12),ui.dp(6)) }
        head.addView(ImageView(activity).apply { setImageDrawable(ui.icon("back"));setPadding(ui.dp(10),ui.dp(10),ui.dp(10),ui.dp(10))
            contentDescription=s(R.string.chats_back);isClickable=true;setOnClickListener { close() } },LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)))
        head.addView(ui.text(s(R.string.contact_profile),18f,bold=true).apply { gravity=Gravity.CENTER },LinearLayout.LayoutParams(0,-2,1f))
        if(c?.added==true && !gone && !blockedMe)head.addView(ui.text(s(R.string.contact_edit),16f).apply { setTextColor(ui.accent);setPadding(ui.dp(8),ui.dp(10),ui.dp(8),ui.dp(10))
            isClickable=true;setOnClickListener { editName() } }) else head.addView(View(activity),LinearLayout.LayoutParams(ui.dp(44),1))
        body.addView(head)
        // The hero.
        val frame=if(blockedMe)null else frames.frame(source.peer)
        backdrop.set(frame)
        // The avatar as large as on «Аккаунт» (220),
        // in the same room around it for its frame's reach.
        val side=NativeChatListView.css(activity,NativeAccountPage.AVATAR).toInt()
        val hero=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;clipChildren=false;clipToPadding=false
            setPadding(ui.dp(20),ui.dp(4),ui.dp(20),ui.dp(16)) }
        hero.addView(FrameLayout(activity).apply { clipChildren=false
            addView(ChatAvatarView(activity,ui.titleFont).apply { set(name.trim().take(1).uppercase(),AvatarTone.colors(source.peer),photo);setFrame(frame,frames.seed(source.peer))
                backdrop.follow(this) // the halo round this avatar
                // A tap opens the photo full size.
                if(photo!=null) { isClickable=true;contentDescription=s(R.string.avatar_open)
                    setOnClickListener { if(!closed.get())AvatarViewer.open(activity,ui,name,photo,{ source.photo() },{ !closed.get() && source.alive() }) } } },
                FrameLayout.LayoutParams(side,side,Gravity.CENTER))
        },LinearLayout.LayoutParams(-1,NativeChatListView.css(activity,NativeAccountPage.AVATAR+110f).toInt()))
        hero.addView(ui.text(name,24f,bold=true).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(12),0,ui.dp(4))
            if(frames.admin(source.peer)) { text=RoleChip.append(name,s(R.string.chats_admin_full),ui) { v -> v*activity.resources.displayMetrics.density }
                RoleChip.tappable(this) { toast(s(R.string.chats_official)) } } })
        val about=if(!loaded)"" else if(gone)s(R.string.peer_deleted_sub) else if(state=="blocked")s(R.string.peer_blocked_sub) else if(blockedMe)s(R.string.peer_blocked_you)
            else listOfNotNull(c?.handle?.takeIf { it.isNotEmpty() }?.let { "@$it" },s(if(c?.added==true)R.string.contact_in else R.string.contact_not_in)).joinToString(" · ")
        hero.addView(ui.text(about,14f,secondary=true).apply { gravity=Gravity.CENTER })
        val w=work
        if(w!=null) hero.addView(ui.text(s(if(w.first=="conflict")R.string.contact_conflict else if(w.second)R.string.contact_pending_add else R.string.contact_pending_remove),13f,secondary=true)
            .apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(6),0,0) })
        if(c!=null && !c.added && state==null) hero.addView(ui.button(s(R.string.contact_add)) { choose(true) }.apply { isEnabled=w?.first!="pending" && !busy },
            LinearLayout.LayoutParams(-2,-2).apply { topMargin=ui.dp(14) })
        body.addView(hero)
        // Write, call, sound, more.
        val actions=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;setPadding(ui.dp(12),0,ui.dp(12),ui.dp(16)) }
        fun tile(icon:String,label:String,action:()->Unit)=actions.addView(LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;setPadding(0,ui.dp(12),0,ui.dp(10));background=ui.pressable(14,ui.surface)
            // «Позвонить»: the call screen opens as a circle out of the tile.
            isClickable=true;contentDescription=label;setOnClickListener { if(!busy) { if(icon=="phone")CallOrigin.mark(this);action() } }
            addView(ImageView(activity).apply { setImageDrawable(ui.icon(icon,ui.accent)) },LinearLayout.LayoutParams(ui.dp(24),ui.dp(24)))
            addView(ui.text(label,12.5f).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(6),0,0) })
        },LinearLayout.LayoutParams(0,-2,1f).apply { setMargins(ui.dp(4),0,ui.dp(4),0) })
        if(!blockedMe)tile("chats",s(R.string.contact_write)) { close();onWrite() }
        if(state==null)tile("phone",s(R.string.contact_call)) { source.call() }
        if(!blockedMe)tile(if(muted)"bell-off" else "bell",s(if(muted)R.string.contact_sound_off else R.string.contact_sound)) { source.page("mute") }
        tile("menu",s(R.string.contact_more)) { more() }
        body.addView(actions)
        if(blockedMe)return
        // The chat's photos, files, voice messages and links, as a group's panel has.
        body.addView(row("gallery",s(R.string.contact_media),null) { source.page("media") })
        // Encryption: the security code.
        body.addView(ui.text(s(R.string.contact_encryption),13f,secondary=true).apply { setPadding(ui.dp(20),ui.dp(4),ui.dp(20),ui.dp(6)) })
        body.addView(row("shield",s(R.string.contact_code),s(if(verified)R.string.contact_code_ok else R.string.contact_code_no)) { codePage() })
        // How messages to this contact go - over the internet, or directly by Bluetooth or Wi-Fi.
        if(LinkMode.offered(activity) && state==null) {
            body.addView(ui.text(s(R.string.conn_section),13f,secondary=true).apply { setPadding(ui.dp(20),ui.dp(14),ui.dp(20),ui.dp(6)) })
            body.addView(row(link.shown().icon,s(R.string.conn_title),s(link.shown().title)) { linkSheet() })
        }
        // Safety.
        body.addView(View(activity),LinearLayout.LayoutParams(1,ui.dp(18)))
        if(gone)return // A deleted account is neither blocked nor reported.
        body.addView(row(null,s(if(blocked)R.string.contact_unblock else R.string.contact_block),null,danger=true) { source.page("block") })
        body.addView(row(null,s(R.string.contact_report),null,danger=true) { source.page("report") })
    }
    private fun row(icon:String?,title:String,sub:String?,danger:Boolean=false,action:()->Unit)=LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(12))
        background=ui.pressable(14,ui.surface);isClickable=true;setOnClickListener { if(!busy)action() }
        layoutParams=LinearLayout.LayoutParams(-1,-2).apply { setMargins(ui.dp(16),ui.dp(3),ui.dp(16),ui.dp(3)) }
        if(icon!=null)addView(ImageView(activity).apply { setImageDrawable(ui.icon(icon,ui.accent)) },LinearLayout.LayoutParams(ui.dp(22),ui.dp(22)).apply { rightMargin=ui.dp(14) })
        addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
            addView(ui.text(title,16f).apply { if(danger)setTextColor(ui.danger) })
            if(sub!=null)addView(ui.text(sub,13f,secondary=true)) },LinearLayout.LayoutParams(0,-2,1f))
    }

    /** «Способ связи»: the three ways, each a bare name, the chosen one checked; a tap keeps it (the chat's LINK mark) and closes the sheet. An
     * earlier «Авто» shows as «Интернет»; choosing «Интернет» then keeps it for real. */
    private fun linkSheet() {
        val dialog=held(android.app.Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar))
        val sheet=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(8),ui.dp(14),ui.dp(8),ui.dp(16)) }
        sheet.addView(ui.text(s(R.string.conn_title),18f,bold=true).apply { setPadding(ui.dp(16),0,ui.dp(16),ui.dp(4)) })
        sheet.addView(View(activity),LinearLayout.LayoutParams(1,ui.dp(6)))
        val shown=link.shown()
        for(m in LinkMode.offeredWays) sheet.addView(LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(12))
            background=ui.pressable(14,ui.surface);isClickable=true;contentDescription=s(m.title)
            addView(ImageView(activity).apply { setImageDrawable(ui.icon(m.icon,ui.accent)) },LinearLayout.LayoutParams(ui.dp(22),ui.dp(22)).apply { rightMargin=ui.dp(14) })
            addView(ui.text(s(m.title),16f),LinearLayout.LayoutParams(0,-2,1f))
            if(m==shown)addView(ImageView(activity).apply { setImageDrawable(ui.icon("check",ui.accent)) },LinearLayout.LayoutParams(ui.dp(22),ui.dp(22)).apply { leftMargin=ui.dp(10) })
            // A direct way opens the code at
            // once; the way already chosen opens it again (another phone of the contact, or the last code ran out).
            setOnClickListener { dialog.dismiss();if(closed.get())return@setOnClickListener
                if(m!=link)chooseLink(m) else if(m!=LinkMode.INTERNET)qrSheet() }
        })
        // Its own sizes and greys (styleDialog would make every line 17 sp and ink: it is made for the system's dialogs). The width is
        // set, as for every sheet: left to the dialog theme, the window shrank to a sliver on the unfolded Fold5.
        SheetLook.apply(sheet,ui);dialog.setContentView(sheet)
        dialog.window?.apply { setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));setGravity(Gravity.BOTTOM)
            setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            com.skammessenger.ScreenCapturePolicy.follow(activity,this);setWindowAnimations(R.style.SkamSheetWindow) }
        dialog.show();Motion.sheetUp(sheet,dialog)
    }
    /** This phone's code for the contact at
     * once, «Сканировать код собеседника» for theirs; either way the link looks for the other phone for 3 minutes and the two
     * make the pair over Bluetooth, no server. Once the contact is reached directly the sheet says so and goes; closed, the
     * proposal sent through the internet does the rest when the phones meet. */
    private fun qrSheet() {
        val accepted=source.run { val me=runCatching { source.me() }.getOrNull()
            main.post { if(closed.get())return@post;if(me==null) { toast(s(R.string.conn_failed));return@post };qrSheet(me) } }
        if(!accepted)toast(s(R.string.conn_failed))
    }
    private fun qrSheet(me:String) {
        val secret=ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val bitmap=ProfileQr.bitmap(PairCode.text(me,secret)) ?: run { secret.fill(0);toast(s(R.string.conn_failed));return }
        val dialog=held(android.app.Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar))
        val status=ui.text(s(R.string.conn_qr_waiting),15f,secondary=true).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(10),0,ui.dp(2)) }
        var scanning:java.io.Closeable?=null
        var reached=false
        val sheet=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(18),ui.dp(20),ui.dp(16));background=ui.card(24,ui.surface)
            addView(ui.text(s(R.string.conn_qr_title),20f,bold=true))
            addView(ui.text(s(R.string.conn_qr_note),15f,secondary=true).apply { setPadding(0,ui.dp(6),0,0) })
            // The code on its own white card: a camera reads it on a dark sheet too.
            addView(FrameLayout(activity).apply { background=ui.card(20,android.graphics.Color.WHITE);setPadding(ui.dp(12),ui.dp(12),ui.dp(12),ui.dp(12))
                addView(ImageView(activity).apply { setImageBitmap(bitmap);contentDescription=s(R.string.conn_qr_title) },FrameLayout.LayoutParams(ui.dp(220),ui.dp(220))) },
                LinearLayout.LayoutParams(-2,-2).apply { gravity=Gravity.CENTER_HORIZONTAL;topMargin=ui.dp(16) })
            addView(status,LinearLayout.LayoutParams(-1,-2))
            addView(ui.button(s(R.string.conn_qr_scan)) {
                if(reached || scanning!=null)return@button
                scanning=source.scanPair { text -> scanning=null
                    val code=text?.let { PairCode.parse(it) } ?: return@scanPair
                    if(code.first!=source.peer) { code.second.fill(0);toast(s(R.string.conn_qr_other));return@scanPair }
                    source.pairInPerson(code.second) { ok -> code.second.fill(0);if(!ok && !closed.get())toast(s(R.string.conn_permission)) } }
            },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(10) })
            addView(ui.button(s(R.string.entry_close)) { dialog.dismiss() },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8) })
        }
        // Reached directly: «Подключено», the card shows the way kept, and the sheet goes a moment later.
        val check={ if(!reached && !closed.get() && dialog.isShowing && com.skammessenger.link.LinkCourier.medium(source.peer)!=null) {
            reached=true;status.text=s(R.string.conn_qr_done);status.setTextColor(ui.accent)
            source.run { val l=runCatching { source.link() }.getOrNull();main.post { if(closed.get())return@post;if(l!=null) { link=LinkMode.of(l);render() } } }
            main.postDelayed({ dialog.dismiss() },1200) } }
        val stop=com.skammessenger.link.LinkCourier.watch { main.post(check) }
        dialog.setOnDismissListener { dialogs.remove(dialog);stop();scanning?.close();scanning=null }
        dialog.setContentView(sheet)
        dialog.window?.apply { setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));setGravity(Gravity.BOTTOM)
            setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,android.view.ViewGroup.LayoutParams.WRAP_CONTENT) }
        dialog.show()
        source.pairInPerson(secret) { ok -> secret.fill(0);if(!ok) { if(!closed.get())toast(s(R.string.conn_permission));dialog.dismiss() } else check() }
    }
    private fun chooseLink(m:LinkMode) {
        val before=link;link=m;render()
        val accepted=source.run { val ok=runCatching { source.setLink(m.code) }.isSuccess
            main.post { if(closed.get())return@post;if(!ok) { link=before;render();toast(s(R.string.conn_failed));return@post }
                // A direct way needs «Устройства поблизости»: asked now; without it the messages go over the internet only.
                // Then the code: the contact nearby scans it; one far away gets the proposal through the internet.
                if(m!=LinkMode.INTERNET)source.askNearby { granted -> if(closed.get())return@askNearby
                    if(!granted)toast(s(R.string.conn_permission)) else qrSheet() } } }
        if(!accepted) { link=before;render() }
    }
    /** «Ещё»: send a gift (the page's sendGift: the wallet's own window); copy the ID; remove the contact; clear and delete the chat (the page's). */
    private fun more() {
        val items=ArrayList<Pair<String,()->Unit>>()
        // No gifts in the Google Play build: it has no wallet.
        if(!blocked && state==null && com.skammessenger.Store.wallet(activity))items.add(s(R.string.contact_gift) to { source.page("gift") })
        if(state!="blockedMe")items.add(s(R.string.contact_copy_id) to {
            (activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("S.K.A.M ID",source.peer))
            toast(s(R.string.contact_id_copied))
        })
        if(contact?.added==true && state!="blockedMe")items.add(s(R.string.contact_remove) to { confirmRemove() })
        items.add(s(R.string.contact_clear) to { source.page("clear") })
        items.add(s(R.string.contact_delete_chat) to { close();source.page("delete") })
        val dialog=held(android.app.Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar))
        val sheet=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(8),ui.dp(8),ui.dp(8),ui.dp(8));background=ui.card(20,ui.surface) }
        for((i,item) in items.withIndex()) sheet.addView(ui.text(item.first,16f).apply {
            if(i>=items.size-2 || item.first==s(R.string.contact_remove))setTextColor(ui.danger)
            setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(14));isClickable=true;setOnClickListener { dialog.dismiss();if(!closed.get())item.second() }
        })
        dialog.setContentView(sheet);ui.styleDialog(dialog.window);dialog.show()
    }
    private fun confirmRemove() {
        val name=contact?.shown ?: s(R.string.chats_no_name)
        android.app.AlertDialog.Builder(activity).setTitle(s(R.string.contact_remove_q)).setMessage(s(R.string.contact_remove_text,name))
            .setNegativeButton(s(R.string.chats_cancel),null).setPositiveButton(s(R.string.contact_remove)) { _,_ -> if(!closed.get())choose(false) }
            .create().let(::held).also { it.show();ui.styleDialog(it.window) }
    }
    /** Adds or removes the contact; a pending or conflicting change says so. */
    private fun choose(added:Boolean) {
        val c=contact ?: return
        if(busy)return
        if(work?.first=="pending") { toast(s(if(work!!.second)R.string.contact_pending_add else R.string.contact_pending_remove));return }
        busy=true;render()
        val accepted=source.run {
            val stage=runCatching { source.choose(added,c.revision) }.getOrNull()
            main.post {
                busy=false;if(closed.get())return@post
                when(stage) {
                    "applied" -> toast(s(if(added)R.string.contact_added else R.string.contact_removed))
                    "pending" -> toast(s(if(added)R.string.contact_pending_add else R.string.contact_pending_remove))
                    "conflict" -> toast(s(R.string.contact_conflict))
                    "deleted" -> toast(s(R.string.peer_deleted_write))
                    "blocked" -> toast(s(R.string.peer_blocked_write))
                    else -> toast(s(R.string.contact_failed))
                }
                source.changed();reload()
            }
        }
        if(!accepted)close()
    }
    /** «Изменить»: the own name for the contact (only this account sees it; empty: the owner's name). */
    private fun editName() {
        val c=contact ?: return
        val field=EditText(activity).apply { setText(c.nickname);setSelection(text.length);hint=c.own.ifEmpty { s(R.string.chats_no_name) }
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS;filters=arrayOf(android.text.InputFilter.LengthFilter(40));ui.styleInput(this) }
        val box=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(8),ui.dp(20),0)
            addView(field);addView(ui.text(s(R.string.contact_name_hint),13f,secondary=true).apply { setPadding(0,ui.dp(8),0,0) }) }
        android.app.AlertDialog.Builder(activity).setTitle(s(R.string.contact_name_title)).setView(box)
            .setNegativeButton(s(R.string.chats_cancel),null).setPositiveButton(s(R.string.contact_save)) { _,_ ->
                val nickname=field.text?.toString()?.trim().orEmpty()
                if(closed.get() || nickname==c.nickname)return@setPositiveButton
                val accepted=source.run {
                    val error=runCatching { source.nickname(c.revision,nickname) }.exceptionOrNull()
                    main.post {
                        if(closed.get())return@post
                        if(error==null) { toast(s(R.string.contact_saved));source.changed() }
                        else toast(s(if((error as? com.skammessenger.history.VaultException)?.code==com.skammessenger.history.VaultError.CONFLICT)
                            R.string.contact_name_changed else R.string.contact_failed))
                        reload()
                    }
                }
                if(!accepted)close()
            }.create().let(::held).also { it.show();ui.styleDialog(it.window) }
    }
    /** The security code: compared with the peer's phone, then marked (the mark lives in this account's vault). */
    private fun codePage() {
        val code=runCatching { code(source.peer) }.getOrNull() ?: return
        val dialog=held(android.app.Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar))
        val sheet=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(22),ui.dp(20),ui.dp(22),ui.dp(18));background=ui.card(22,ui.surface) }
        sheet.addView(ui.text(s(R.string.contact_code),20f,bold=true))
        sheet.addView(ui.text(s(R.string.contact_code_text),14f,secondary=true).apply { setPadding(0,ui.dp(8),0,ui.dp(14)) })
        sheet.addView(TextView(activity).apply { text=code;typeface=android.graphics.Typeface.MONOSPACE;textSize=20f;setTextColor(ui.ink);gravity=Gravity.CENTER
            setTextIsSelectable(true);setPadding(ui.dp(8),ui.dp(14),ui.dp(8),ui.dp(14));background=GradientDrawable().apply { setColor(ui.surface2);cornerRadius=ui.dp(14).toFloat() } })
        sheet.addView(ui.text(s(if(verified)R.string.contact_code_marked else R.string.contact_code_unmarked),13f,secondary=true).apply { setPadding(0,ui.dp(10),0,ui.dp(12)) })
        sheet.addView(ui.button(s(if(verified)R.string.contact_code_unmark else R.string.contact_codes_match)) {
            val next=!verified;dialog.dismiss()
            val accepted=source.run {
                val ok=runCatching { source.setVerified(next) }.isSuccess
                main.post { if(closed.get())return@post;if(!ok)toast(s(R.string.contact_failed)) else source.changed();reload() }
            }
            if(!accepted)close()
        })
        dialog.setContentView(sheet);ui.styleDialog(dialog.window);dialog.show()
    }

    /** The page shows its own sheet over everything: the card steps aside, as the chat does. */
    /** Over everything again (a list mounted later must not hide the card; review 9). */
    fun raise() { if(!closed.get())cover.bringToFront() }
    fun setCovered(covered:Boolean) {
        if(closed.get())return
        val was=cover.visibility!=View.VISIBLE
        cover.visibility=if(covered)View.GONE else View.VISIBLE;back?.isEnabled=!covered;if(covered)Motion.stepAside(cover)
        if(was && !covered)reload() // Back from a page sheet: what it changed shows.
    }
    override fun close() {
        if(!closed.compareAndSet(false,true))return
        frames.closed=true
        val finish={ stopWatch();for(d in ArrayList(dialogs))runCatching { d.dismiss() };dialogs.clear()
            back?.remove();back=null;stopInsets();Motion.pushOut(cover) { (cover.parent as? ViewGroup)?.removeView(cover) };onClosed() }
        if(Looper.myLooper()==Looper.getMainLooper())finish() else main.post { finish() }
    }
}
