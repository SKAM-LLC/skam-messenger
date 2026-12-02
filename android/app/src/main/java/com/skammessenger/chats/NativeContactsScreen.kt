package com.skammessenger.chats

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import java.io.Closeable
import java.text.Collator
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** What the native contacts read from the account (NativeTextPlugin; every call on its one text thread). */
internal interface ContactsSource {
    val me:String
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    /** The address book (the contacts added): peer, the name shown (a nickname first) or null, the handle or "". */
    fun contacts():List<Triple<String,String?,String>>
    /** The photo id each of up to 100 [peers] names in its newest card (null: none). */
    fun photoIds(peers:List<String>):Map<String,String?>
    /** The kept photo of [peer], null while this phone has not received it. */
    fun photo(peer:String):ByteArray?
    /** Main thread: the direct chat natively, with the page's chat list under it (the web's openChatOverList). */
    fun openChat(peer:String)
    /** Main thread: the page's «Найти пользователя». */
    fun add()
    /** Main thread: «Недавние звонки». */
    fun openCalls() {}
    /** Main thread: the frames and «Админ» chips of these accounts from the page (ChatListSource.frames). */
    fun frames(keys:List<String>,done:(org.json.JSONObject?)->Unit) { done(null) }
}

/** The V2 contacts natively over the page's «Контакты», above its tab
 * bar - the same look as the web's (the name in alphabetical order, the avatar's photo or letter, the handle), the search by
 * name and «+» for «Найти пользователя». Read once every 2 s while shown; the page decides when it is shown; closed with
 * the account's lock and with the activity. Main thread for views. */
internal class NativeContactsScreen private constructor(private val activity:ComponentActivity,private val source:ContactsSource,
                                                         bottomRatio:Float,private val onClosed:()->Unit):Closeable {
    companion object {
        const val CALLS_KEY="calls"
        fun show(activity:ComponentActivity,source:ContactsSource,bottomRatio:Float,onClosed:()->Unit):NativeContactsScreen {
            require(Looper.myLooper()==Looper.getMainLooper())
            // Made on its first showing: it pages in as the later ones do.
            return NativeContactsScreen(activity,source,bottomRatio,onClosed).also { it.mount();Motion.tabIn(it.cover,1) }
        }
    }
    private data class Entry(val peer:String,val name:String?,val handle:String,val photo:android.graphics.Bitmap?)
    private val ui=WalletUi(activity)
    private val main=Handler(Looper.getMainLooper())
    private val closed=AtomicBoolean(false)
    /** Shown now over the page (a page toast is then shown natively: the page's own is under this). */
    fun onTop()=!closed.get() && cover.visibility==View.VISIBLE
    private var stopInsets:()->Unit={}
    private var bottom=bottomRatio.coerceIn(0f,.4f)
    private val cover=android.widget.FrameLayout(activity).apply { isSaveEnabled=false;setBackground(ui.background()) }
    private lateinit var list:NativeChatListView
    private var query=""
    private var all:List<Entry> = emptyList()
    private var reading=false
    // The text thread only: each contact's photo, read again only when the card names another.
    private val avatars=HashMap<String,Pair<String,android.graphics.Bitmap>>()
    private val avatarSide=(54f*activity.resources.displayMetrics.density).toInt()

    // TECH-AUDIT-2026-11-24 A: the list reads on its events - a contact written (NativeChange.contactsChanged), a photo kept
    // (ProfilePhotoSignal), the tab shown (setShown) - and every 15 s besides (people with a new chat, the frames); it read
    // the vault every 2 s while shown before.
    private val poll=object:Runnable { override fun run() { if(closed.get())return;if(!source.alive()) { close();return }
        if(cover.visibility==View.VISIBLE) { refresh();frames.refresh(all.map { it.peer }) };main.postDelayed(this,15_000L) } }
    private var stopEvents:()->Unit={}
    private val frames:FrameLooks=FrameLooks(source.me,{ keys,done -> source.frames(keys,done) }) { if(!closed.get())render() }
    /** On ScreenWatch's beat (TECH-AUDIT-2026-11-24: one timer for every screen, slower with SKAM behind). */
    private var stopWatch:()->Unit={}
    private val watch=object:Runnable { override fun run() { if(closed.get())return;if(!source.alive()) { close();return } } }

    private fun mount() {
        list=NativeChatListView(activity,ui,onOpen={ row -> TwoPane.clearRight();if(row.key==CALLS_KEY)source.openCalls() else source.openChat(row.key.removePrefix("c:")) },onCompose={ _ -> TwoPane.clearRight();source.add() },
            onSearch={ q -> query=q.trim();render() },title=activity.getString(R.string.contacts_title),actionIcon="plus",
            actionLabel=activity.getString(R.string.contacts_add),searchHint=activity.getString(R.string.contacts_search_hint))
        cover.addView(list,FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
        activity.addContentView(cover,FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
        stopInsets=ChatInsets.keep(cover,list,bottom=false) // The rows keep their own room under the glass bar (NativeChatListView).
        applyBottom()
        // A wide window: the left column, as the chats' list.
        TwoPane.keepLeft(activity,cover,list,{ null }) { TwoPane.panel(ui.surface) };TwoPane.rootOpened()
        cover.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v:View)=Unit
            // Posted: closing removes this cover, and the parent may be walking its children now (review 2026-10-20, 11).
            override fun onViewDetachedFromWindow(v:View) { main.post { close() } }
        })
        main.post(poll);stopWatch=ScreenWatch.add(watch)
        val wake={ if(!closed.get() && cover.visibility==View.VISIBLE)refresh() }
        val contacts=com.skammessenger.history.NativeChange.listenContacts(wake)
        val photos=ProfilePhotoSignal.listen { main.post(wake) }
        stopEvents={ contacts();photos() }
    }
    private fun applyBottom()=ChatInsets.overTabs(cover,bottom) { list.setBottomRoom(it) }
    /** The page shows the contacts on «Контакты» with nothing over them, and hides them otherwise. */
    private var tabShown=true
    /** Whether the page's tab has this screen now (a leaving one is not). */
    fun tabOn()=!closed.get() && tabShown
    fun setShown(shown:Boolean,bottomRatio:Float) {
        if(closed.get())return
        bottom=bottomRatio.coerceIn(0f,.4f);applyBottom()
        val was=cover.visibility==View.VISIBLE
        // The same again (the page's pass after a tab switched natively, step 2a): only the room below changes - a second
        // hide or show would cut the slide or the fade short (review 2026-11-03).
        if(!shown && !tabShown)return
        // Shown again with its people drawn (a page reloaded over it): the start's mark ends here too.
        if(shown && tabShown && was) { Motion.tabSeen(1,cover);if(all.isNotEmpty()) { StartSnapshot.hide();StartSnapshot.finishBrand() };return }
        // Away from this tab it stays a moment for the next one to page over it (Motion.tabLeave), then goes.
        if(!shown && was)Motion.tabLeave(cover,1) { if(!closed.get() && !tabShown)cover.visibility=View.GONE }
        else { if(shown && was)Motion.tabStay(cover);cover.visibility=if(shown)View.VISIBLE else View.GONE }
        tabShown=shown
        if(shown && !was) { refresh();Motion.tabIn(cover,1) } else if(shown)Motion.tabSeen(1,cover)
        if(!shown)ChatInsets.hideKeyboard(cover)
    }

    private fun refresh() {
        if(reading)return
        reading=true
        val accepted=source.run {
            try {
                val people=source.contacts()
                val ids=HashMap<String,String>()
                people.map { it.first }.chunked(100).forEach { c -> runCatching { source.photoIds(c) }.getOrNull()?.forEach { (p,id) -> if(id!=null)ids[p]=id } }
                avatars.keys.retainAll(ids.keys)
                var loads=0
                for((peer,_,_) in people) {
                    val id=ids[peer] ?: continue
                    if(avatars[peer]?.first==id || loads>=8)continue
                    loads++
                    val bitmap=runCatching { ChatAvatar.decode(source.photo(peer),avatarSide) }.getOrNull() ?: continue
                    avatars[peer]=id to bitmap
                }
                val entries=people.map { (peer,name,handle) -> Entry(peer,name,handle,avatars[peer]?.second) }
                main.post { reading=false;if(!closed.get()) { val first=all.isEmpty();all=entries;render();if(first)frames.refresh(all.map { it.peer })
                    // As the settings: SKAM opened on «Контакты» - the start's mark goes once they are drawn.
                    if(tabShown && cover.visibility==View.VISIBLE) { StartSnapshot.hide();StartSnapshot.finishBrand() } } }
            } catch(error:Throwable) {
                main.post { reading=false;if(!source.alive())close() }
            }
        }
        if(!accepted) { reading=false;close() }
    }

    /** «Недавние звонки»'s round picture (made once). */
    private val callsPhoto:android.graphics.Bitmap by lazy {
        val side=(54f*activity.resources.displayMetrics.density).toInt()
        val b=android.graphics.Bitmap.createBitmap(side,side,android.graphics.Bitmap.Config.ARGB_8888);val c=android.graphics.Canvas(b)
        c.drawCircle(side/2f,side/2f,side/2f,android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color=SkamTheme.alpha(0x30D158,1f) })
        val icon=ui.icon("phone",android.graphics.Color.WHITE);val s=side*11/24;val at=(side-s)/2;icon.setBounds(at,at,at+s,at+s);icon.draw(c);b }
    private fun render() {
        val locale=Locale.getDefault();val q=query.lowercase(locale)
        val collator=Collator.getInstance(Locale("ru")).apply { strength=Collator.SECONDARY }
        val noName=activity.getString(R.string.chats_no_name)
        val rows=all.map { e -> e to (e.name ?: noName) }
            .filter { (_,name) -> q.isEmpty() || name.lowercase(locale).contains(q) }
            .sortedWith { a,b -> collator.compare(a.second,b.second) }
            .map { (e,name) -> ChatRow("c:"+e.peer,name,if(e.handle.isNotEmpty())"@"+e.handle else "","",0,false,false,
                name.trim().take(1).uppercase(),AvatarTone.colors(e.peer),e.photo,frames.frame(e.peer),frames.admin(e.peer),frames.seed(e.peer)) }
        // «Недавние звонки» first, as Telegram's contacts have it.
        // No line under it («Входящие, исходящие…» went).
        val shown=if(q.isNotEmpty())rows else listOf(ChatRow(CALLS_KEY,activity.getString(R.string.calls_title),"","",
            letter="",tone=ui.surface2 to ui.surface2,photo=callsPhoto,compact=true))+rows
        // No contacts: the way to one under the words, as the empty chat list has (UI audit 2026-11-04) - the «+» does the same.
        list.setRows(shown,if(all.isEmpty())activity.getString(R.string.contacts_empty)
            else if(rows.isEmpty())activity.getString(R.string.chats_nothing_found) else "",
            if(all.isEmpty() && q.isEmpty())activity.getString(R.string.contacts_add) to { source.add() } else null)
    }

    override fun close() {
        if(!closed.compareAndSet(false,true))return
        TwoPane.rootClosed()
        frames.closed=true
        val finish={ main.removeCallbacks(poll);stopWatch();stopEvents();stopInsets();(cover.parent as? ViewGroup)?.removeView(cover);onClosed() }
        if(Looper.myLooper()==Looper.getMainLooper())finish() else main.post { finish() }
    }
}
