package com.skammessenger.chats

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/** What the native chat list reads: the page's open account through its gateway ticket, in the page's wire formats
 * (NativeDmBridgeWire), on the plugin's one text thread ([run]). [openGroup] and [compose] hand over to the page. */
internal interface ChatListSource {
    val me:String
    /** The list's top chats once its first rows are shown: their first look is made in the background (NativeChatScreen.prewarm).
     * [again]: chats that got a message since - a last look they have is read again. */
    fun prewarm(keys:List<String>,again:Boolean=false) {}
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    /** {chats:[{peer, messageCount, lastTimestamp}], nextRecordId} */
    fun chats(after:String?):JSONObject
    /** {chats:[{group, messageCount, lastTimestamp, view}], nextRecordId} */
    fun groupChats(after:String?):JSONObject
    /** The heads of [peers] only (at most 100), shaped as [chats] (no next page); null: not offered - the list reads all. */
    fun heads(peers:List<String>):JSONObject? = null
    /** The heads of [groups] only (at most 100), shaped as [groupChats]; null: not offered. */
    fun groupHeads(groups:List<Long>):JSONObject? = null
    /** The chats ("dm:…", "group:…") whose head or marks were written since the last ask; null: unknown or too many - the
     * list reads every head and mark. Any thread. */
    fun touched():Set<String>? = null
    /** {groups:[{group, pinnedAt, view}]}: the groups this device pins that are not in [listed] (no message yet - just made,
     * just joined), as the page's list had them. */
    fun pinnedGroups(listed:Set<Long>):JSONObject = JSONObject()
    /** Operations thread: the stored rows of a direct chat that changed, as read for its line - its group invitations are
     * accepted here when they add this account by themselves. */
    fun invites(peer:String,messages:JSONArray) {}
    /** Operations thread: a new message to tell about in the app (notifications.js notifyMessage) - [key] "dm:<peer>" /
     * "group:<id>", its title and preview, whether it names this account. The source decides (snooze, mute, the chat on
     * screen, the app in front) and shows the banner and plays the tone. */
    fun notify(key:String,title:String,text:String,mention:Boolean) {}
    /** Operations thread: whether this account takes [kind] ("media" / "voice") from [peer] (IncomingPolicy). */
    fun accepts(peer:String,kind:String):Boolean = true
    /** Main: whether this account is connected to the server now (the «Соединение» chip). */
    fun online():Boolean = true
    /** Operations thread: a mark that changes when that choice does (the lines are folded again then). */
    fun acceptsVersion():String = ""
    /** The incoming choice itself (IncomingPolicy), for each direct chat's own mark; null: not known here. */
    fun incomingPolicy():IncomingPolicy? = null
    /** The lane's thread, between two steps of a pass (nothing of the store held): the reads a tap put first run now; the
     * milliseconds they took. */
    fun yieldToTaps():Long = 0L
    /** Main: the unread messages of every chat shown (the «Чаты» tab's count; chatlist.js counted it on the page). */
    fun unread(total:Int) {}
    /** Main: each chat's unread count by its key («dm:…», «group:…»): an open chat's back arrow counts the others. */
    fun unreadByChat(counts:Map<String,Int>) {}
    /** {chats:[{peer, messages}]} for up to 16 peers */
    fun tails(peers:List<String>,limit:Int):JSONObject
    /** {chats:[{group, messages}]} for up to 16 groups */
    fun groupTails(groups:List<Long>,limit:Int):JSONObject
    /** {seen:{peer:at}, cleared:{peer:at}} for up to 100 peers */
    fun marks(peers:List<String>):JSONObject
    /** What still waits on the server for this device (counts before decrypting), or null. Off Main. */
    fun queued(quick:Boolean=false):com.skammessenger.ratchet.QueueSummary? = null
    /** {marks:[{group, seen, cleared}]} */
    fun groupMarks(groups:List<Long>):JSONObject
    /** Text thread: one page of a chat's history in the page's wire format ({messages, nextSequence}) - a direct chat by
     * [peer], a group by [group] (the message search). */
    fun page(peer:String?,group:Long?,after:Long,limit:Int):JSONObject = JSONObject()
    fun name(peer:String):String?
    /** The names of [peers] at once (one vault read where the source can; a failed read throws). */
    fun names(peers:List<String>):Map<String,String?> = peers.associateWith { name(it) }
    /** Those of [peers] whose accounts were deleted, as known so far. */
    fun deleted(peers:List<String>):Set<String> = emptySet()
    /** The photo id each of up to 100 [peers] names in its newest card (null: none). */
    fun photoIds(peers:List<String>):Map<String,String?> = emptyMap()
    /** The kept photo of a person or a group, null while this phone has not received it. */
    fun photo(peer:String?,group:Long?):ByteArray? = null
    /** On the main thread: the direct chat (native), a group chat or a new chat (the page). */
    fun openChat(peer:String)
    fun openGroup(group:Long)
    /** Main: the chat open now ("dm:<peer>" / "group:<id>", the list's own keys), or null. */
    fun openKey():String? = null
    /** Main, right after [openChat] / [openGroup]: the chat opened scrolls to [id], a message the search found. */
    fun focusMessage(id:String) {}
    /** The compose button [anchor] was tapped (main thread). */
    fun compose(anchor:android.view.View?=null)
    /** «Найти человека» under an empty list (main thread): the compose menu's «contact» at once. */
    fun findPerson() {}
    /** «S.K.A.M — system»'s messages (the text thread); the chat is listed while it has one. */
    fun systemChat():List<SystemChat.Message> = emptyList()
    /** Its chat opened (main thread). */
    fun openSystem() {}
    /** «S.K.A.M — official»: this account's state of the channel (the text thread); null: not listed. */
    fun officialChannel():OfficialChannel.State? = null
    /** Its posts as the server gave them last (the text thread), oldest first; none: not listed. */
    fun officialPosts():List<OfficialChannel.Post> = emptyList()
    /** The channel opened (main thread). */
    fun openOfficial() {}
    /** The page's padlock («Чаты» header): locks the app. */
    fun lock() {}
    /** Text thread: whether locking can be undone - the account has a PIN. */
    fun canLock():Boolean = true
    /** A long press on a chat: its menu beside [anchor] - the sound, clearing, deleting. Main thread. */
    fun hold(key:String,muted:Boolean,anchor:View) {}
    /** The same menu with pinning, the archive and «Отметить прочитанным» too; [changed]
     * when the list should be read again at once. Main thread. */
    fun holdRow(row:ChatRow,archived:Boolean,anchor:View,changed:()->Unit) { hold(row.key,row.muted,anchor) }
    /** Text thread: this account's pinned chats in order and archived ones ({pinned:[key…], archived:{key:at}}). */
    fun organize():JSONObject = JSONObject()
    /** Main: [key] pinned or unpinned, archived or brought back ("pin", "unpin", "archive", "unarchive"); [done] after. */
    fun organizeChat(key:String,action:String,done:()->Unit) { done() }
    /** [key] read up to [newest]; [keys]' sound (one question); the
     * chosen direct chats deleted (one question). Main thread; [done] after. */
    fun markRead(key:String,newest:Long,done:()->Unit) { done() }
    fun mute(keys:List<String>,done:()->Unit) { done() }
    fun deleteChats(keys:List<String>,done:()->Unit) { done() }
    /** The frames and «Админ» chips of these accounts from the page ({v, items: {key: {frame, admin}}}), null without one.
     * Main thread. */
    fun frames(keys:List<String>,done:(JSONObject?)->Unit) { done(null) }
    /** The device record this list's look may be kept under for the next start (StartSnapshot) - the
     * phone's own account without a code only; null: not kept. Main thread. */
    fun startLookDevice():String? = null
    /** An account with a code keeps the list's look in its own encrypted settings instead
     * (StartSnapshot.PIN_SETTING) - the source decides whether this account may. Main thread. */
    fun keepStartLook(rows:List<ChatRow>) {}
    /** Text thread (review 2026-10-25): the messages hidden from this account's view of [key], and a group's kept decisions. */
    fun hidden(key:String):Set<String> = emptySet()
    /** Operations thread: the list's lines kept in the vault (ListLinesCodec; the caller wipes
     * them), or null; [saveLines] replaces them. */
    fun loadLines():ByteArray? = null
    fun saveLines(bytes:ByteArray?) {}
    fun decisions(group:Long):Map<String,Boolean> = emptyMap()
    /** The lines the vault keeps with the messages
     * (NativeChatLines) - the journal's version (null: none kept here), up to 64 chats' lines, and a fold put back over the
     * version it was read at. */
    fun linesJournal():com.skammessenger.history.NativeChatLines.Journal? = null
    fun keptLines(keys:List<String>):Map<String,com.skammessenger.history.NativeChatLines.Kept> = emptyMap()
    fun putLine(key:String,line:ChatSummary.Line,seen:Long,cleared:Long,expected:Long,volatile:Boolean,policy:String) {}
    /** A pass's folds put back at once (one vault transaction where the source can, 2026-11-24). */
    fun putLines(puts:List<LinePut>) { puts.forEach { putLine(it.key,it.line,it.seen,it.cleared,it.expected,it.volatile,it.policy) } }
}
/** A fold the list puts back into the vault: its line, the marks it was folded with and the version it was read at. */
internal class LinePut(val key:String,val line:ChatSummary.Line,val seen:Long,val cleared:Long,val expected:Long,val volatile:Boolean,val policy:String)

/** The V2 chat list natively, over the page's «Чаты» and above its tab bar
 * ([bottomRatio] of the height stays the page's). It reads the list once every 2 s while shown, as the page's loop does:
 * every chat and group with its count and time, this device's marks, and the tails (50 rows) of the chats that changed,
 * folded into the line and the unread count (ChatSummary). Rows go in the order their messages came to this phone. The page
 * decides when it is shown ([setShown]); it closes on the account's lock and with the activity. Main thread for views. */
internal class NativeChatListScreen private constructor(private val activity:ComponentActivity,private val source:ChatListSource,
                                                         bottomRatio:Float,private val onClosed:()->Unit):Closeable {
    companion object {
        /** The folder last chosen (for the app's run: a list made anew - another theme - keeps it). */
        @Volatile private var lastFolder="all"
        private val FOLDERS=listOf("all","dm","group","unread")
        /** The top chats whose first look is made after the first list. */
        private const val PREWARM=12
        /** «Архив чатов»'s row. */
        const val ARCHIVE_KEY="archive"
        fun show(activity:ComponentActivity,source:ChatListSource,bottomRatio:Float,onClosed:()->Unit):NativeChatListScreen {
            require(Looper.myLooper()==Looper.getMainLooper())
            // Made on «Чаты» (an opening, an unlock): the tab now on screen, so the first switch away pages.
            return NativeChatListScreen(activity,source,bottomRatio,onClosed).also { it.mount();Motion.tabSeen(0,it.cover) }
        }
        private const val TAIL=50
        /** How long a pass reads chats' lines before it shows what it has (the shared lane stays free between passes). */
        private const val LINE_BUDGET_MS=250L
        /** Kept lines checked again by each 10 s sweep: 474 chats in ~13 minutes. */
        private const val KEPT_CHECKS=6
        /** Chats a pass takes at most while the vault keeps lines (a kept line costs one small read,
         * only a tail is budgeted); a line that hangs on the clock or settings is folded again after this long; a poll that
         * finds the journal unchanged reads nothing, yet a whole pass runs at least this often. */
        private const val CHANGED_MAX_KEPT=512
        private const val VOLATILE_MS=60_000L
        private const val FULL_PASS_MS=12_000L
        /** How long the list stands still after a chat closes or the tab returns before its full pass (see settledPassAt). */
        private const val SETTLE_MS=700L
        /** The longest time between two whole reads of heads and marks while passes keep coming (see headsKept). */
        private const val WHOLE_READ_MAX_MS=60_000L
        /** More chats named than this: a whole read (a burst into many chats). */
        private const val HEADS_TARGETED_MAX=200
        /** One slice of a message search on the shared lane (see searchFrom). */
        private const val SEARCH_SLICE_MS=150L
        /** Kept lines read in one pass for at most this long, the rest on the next. */
        private const val VAULT_BUDGET_MS=300L
        /** A message time ahead of this phone's clock by more than this is placed at "now" in the order (the page's skew). */
        private const val SKEW_MS=5*60*1000L
        /** From this many waiting on the server, their counts show at
         * once (before they are decrypted); fewer come in within a second anyway. */
        private const val BACKLOG_MIN=10
    }
    private var ui=WalletUi(activity)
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
    // The text thread only: what was read, so only changed chats read their tails again.
    private val lines=HashMap<String,Pair<String,ChatSummary.Line>>() // key -> (signature, line)
    private data class Arrival(val count:Long,val order:Long,val lastId:String?)
    private val arrived=HashMap<String,Arrival>() // key -> its message count, arrival order and shown last message
    private val names=HashMap<String,String?>()
    private var namesShown:Map<String,String?> = emptyMap() // main thread: the copy render reads (review 4)
    // The text thread only: each chat's photo (its id, so it is read again only when the chat names another).
    private val avatars=HashMap<String,Pair<String,android.graphics.Bitmap>>()
    // The photos by chat key for a notice, from any thread (UnlockedNotices): replaced whole on a change.
    @Volatile private var avatarShot:Map<String,android.graphics.Bitmap> = emptyMap()
    /** The photo of the direct chat with [peer] this list has in memory (a notice's large icon), or null. Any thread. */
    fun avatarFor(peer:String):android.graphics.Bitmap?=avatarShot["dm:$peer"]
    /** The direct chats' photo ids as last read, for which chats and when (elapsed); the text thread's. */
    private var dmPhotoIds:Map<String,String> = emptyMap();private var dmPhotoPeers:Set<String> = emptySet();private var dmPhotoAt=0L
    private val avatarSide=(54f*activity.resources.displayMetrics.density).toInt()
    /** «S.K.A.M — official»'s picture in the list (made once). */
    // Made again when the theme changes.
    @Volatile private var officialPhotoFor:Pair<String,android.graphics.Bitmap?>?=null
    private val officialPhoto:android.graphics.Bitmap? get() { val id=SkamTheme.now.id
        officialPhotoFor?.takeIf { it.first==id }?.let { return it.second }
        return runCatching { OfficialChannel.avatar(activity,avatarSide) }.getOrNull().also { officialPhotoFor=id to it } }
    private var reading=false
    /** The pinned and archived chats (read each pass), whether the archive is open,
     * and the archived chats a new message brought back already asked for. */
    @Volatile private var org=ChatOrg()
    private var archiveOpen=false
    private val autoUnarchived=HashSet<String>()
    private val archiveBack=object:androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if(cover.isShown && list.isShown) { openArchive(false);return }
            isEnabled=false;activity.onBackPressedDispatcher.onBackPressed();isEnabled=archiveOpen
        }
    }
    /** «Архив чатов» opened ([on]) or closed: the same list with the archived chats only, its heading and a back arrow. */
    private fun openArchive(on:Boolean) {
        if(closed.get() || archiveOpen==on)return
        archiveOpen=on;archiveBack.isEnabled=on
        if(on)runCatching { activity.onBackPressedDispatcher.addCallback(archiveBack) } else archiveBack.remove()
        if(query.isNotEmpty()) { query="";list.clearSearch() }
        list.setArchive(on) { openArchive(false) }
        render();Motion.contentIn(list,back=!on)
    }
    /** The archive's round picture (made once per theme). */
    private var archivePhotoFor:Pair<String,android.graphics.Bitmap>?=null
    private val archivePhoto:android.graphics.Bitmap get() { val id=SkamTheme.now.id
        archivePhotoFor?.takeIf { it.first==id }?.let { return it.second }
        val b=android.graphics.Bitmap.createBitmap(avatarSide,avatarSide,android.graphics.Bitmap.Config.ARGB_8888)
        val c=android.graphics.Canvas(b)
        c.drawCircle(avatarSide/2f,avatarSide/2f,avatarSide/2f,android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color=ui.surface2 })
        val icon=ui.icon("archive",ui.muted);val side=avatarSide*11/24;val at=(avatarSide-side)/2
        icon.setBounds(at,at,at+side,at+side);icon.draw(c)
        archivePhotoFor=id to b;return b }
    /** Passes that read lines (the source's lane only). */
    private var linePasses=0
    private data class Entry(val key:String,val peer:String?,val group:Long?,val title:String,val line:ChatSummary.Line?,val ts:Long,val order:Long,val muted:Boolean,val photo:android.graphics.Bitmap?=null,
                             val cleared:Long=0L,val quiet:String="",val unread:Int=0,val searchOnly:Boolean=false,
                             /** Messages still waiting on the server for this chat (counted before they are decrypted). */
                             val pending:Int=0,val pendingAt:Long=0L)

    private val poll=object:Runnable { override fun run() { if(closed.get())return;if(!source.alive()) { close();return }
        // Read whatever is on screen (review 2026-10-21: the in-app banner and the tab's count keep their pace on every tab, as
        // the page's loop did); the frames are asked only while the list shows.
        // With the app behind, nothing is read (nothing is shown or told then; review 2026-10-21).
        // Under an open native chat every third time, and at once when the chat closes (watch).
        // Beside an open chat (two panes) the list is on screen: read as usual.
        val underChat=NativeChatScreen.Open.count>0 && paneWidth==0
        // A received message wakes
        // the list at once (NativeChange), so the poll alone reads every 6 s, every 12 s under an open chat; the line's chip
        // keeps its 2 s pace.
        if(com.skammessenger.MainActivity.isInForeground()) {
            // 2026-11-21 (the local server counted ~1 summary request a second from one idle open app): every 10 s; on coming
            // to the front and at the mount at once, and a received message brings the list its own pass anyway.
            if(++queuedPolls%5==0)askQueued()
            if(if(underChat)++coveredPolls%6==0 else ++idlePolls%3==0) { refresh(full=false);if(cover.visibility==View.VISIBLE)askFrames() }
            list.connChip.setOnline(runCatching { source.online() }.getOrDefault(true)) };main.postDelayed(this,2000) } }
    // -1, so the first poll - at the
    // mount - reads at once; from 0 the first read waited for the third poll, 4 s, while the start's kept look stood there.
    private var coveredPolls=-1;private var idlePolls=-1;private var queuedPolls=-1
    private var stopChange:()->Unit={}
    private var wasUnderChat=false
    private var markedKey:String?=null
    /** On ScreenWatch's beat (TECH-AUDIT-2026-11-24 A: a quarter second in front as before, a second with SKAM behind, one
     * timer for every screen); back in front it looks at once - what waits on the server is asked then. */
    private var stopWatch:()->Unit={}
    // QA 2026-11-26: the app left with the search focused - the keyboard opened again by itself on return. The system brings
    // it back with the window's focus, so it is put away then, once per return (the search, its words and cursor stay).
    @Volatile private var leftApp=false
    private val resumed=androidx.lifecycle.LifecycleEventObserver { _,e -> when(e) {
        androidx.lifecycle.Lifecycle.Event.ON_RESUME -> main.post(watch)
        androidx.lifecycle.Lifecycle.Event.ON_STOP -> leftApp=true
        else -> Unit } }
    private val backInApp=android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if(!focused || !leftApp || closed.get())return@OnWindowFocusChangeListener
        leftApp=false
        if(cover.findFocus() is android.widget.EditText)main.post { runCatching {
            (activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                ?.hideSoftInputFromWindow(cover.windowToken,0) } } }
    private val watch=object:Runnable { override fun run() { if(closed.get())return;if(!source.alive()) { close();return }
        val underChat=NativeChatScreen.Open.count>0 && paneWidth==0
        // Two panes: the row of the chat on the right marked, again when another opens or it closes.
        if(paneWidth>0) { val key=runCatching { source.openKey() }.getOrNull();if(key!=markedKey) { markedKey=key;if(revealed)render() } }
        // The closing's pass comes once the list has stood still for
        // SETTLE_MS; a chat opened meanwhile puts it off to its own closing.
        val now=android.os.SystemClock.elapsedRealtime()
        if(wasUnderChat && !underChat)settledPassAt=now+SETTLE_MS
        if(settledPassAt>0L && !underChat && now>=settledPassAt && com.skammessenger.MainActivity.isInForeground()) { settledPassAt=0L;refresh() }
        // Back in front: what waits on the server at once, not at the next poll.
        val front=com.skammessenger.MainActivity.isInForeground()
        if(front && !wasInFront)askQueued()
        wasInFront=front
        wasUnderChat=underChat } }
    private var wasInFront=false
    /** When the full pass a chat's closing or the tab's return owes is due (elapsedRealtime; 0: none owed). */
    private var settledPassAt=0L

    private fun makeList()=NativeChatListView(activity,ui,onOpen={ row -> if(picked.isNotEmpty())togglePick(row) else { TwoPane.clearRight();open(row.key) } },onCompose={ v -> TwoPane.clearRight();source.compose(v) },onSearch={ q -> query=q.trim();searchBackOn(q.isNotEmpty());scheduleSearch();render() },
        // A long press chooses the chat (a bar of actions over the
        // list), a tap then chooses more; a chat swiped left goes to the archive (out of it, in the archive).
        onLock={ source.lock() },onHold={ row,_ -> togglePick(row) },
        // No pull to read again.
        onSwipe={ row -> if(picked.isEmpty() && (row.key.startsWith("dm:") || row.key.startsWith("group:")))
            source.organizeChat(row.key,if(archiveOpen)"unarchive" else "archive") { if(!closed.get())refresh() } },hidesSearch=true,elastic=true)
    /** The newest messages' small pictures (their senders' blurred previews, a tiny JPEG each), decoded once:. */
    private val thumbs=object:LinkedHashMap<String,android.graphics.Bitmap?>(64,.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,android.graphics.Bitmap?>?)=size>200 }
    private fun listThumb(id:String,b64:String):android.graphics.Bitmap? {
        if(thumbs.containsKey(id))return thumbs[id]
        val bmp=runCatching { val bytes=android.util.Base64.decode(b64,android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
            if(bytes.size in 1..64*1024)android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size) else null }.getOrNull()
        thumbs[id]=bmp;return bmp
    }
    /** The folder shown - all, direct chats, groups, unread. Main. */
    private var folder=lastFolder
    private fun unreadOf(e:Entry)=(e.line?.unread ?: e.unread)+e.pending>0 || e.line?.mentioned==true
    /** The folder the rows follow: «Все» while the folders are off in «Оформление чатов» (ChatFolders). */
    private fun shownFolder()=if(ChatFolders.on(activity))folder else "all"
    private val foldersChanged:()->Unit={ if(!closed.get()) { clearPicked();render() } }
    private fun inFolder(e:Entry,f:String=shownFolder())=when(f) { "dm" -> e.peer!=null;"group" -> e.group!=null;"unread" -> unreadOf(e);else -> true }
    // Only the
    // rows slide, from the side of the folder chosen.
    private fun pickFolder(f:String) { if(f==folder || closed.get())return
        val back=FOLDERS.indexOf(f)<FOLDERS.indexOf(folder);list.rowsLeaving();folder=f;lastFolder=f;clearPicked();render();list.rowsIn(back) }
    /** The chats chosen by a long press, in the order chosen (empty: none). Main. */
    private val picked=LinkedHashSet<String>()
    /** The rows of the last pass by key (their pin, sound and unread for the bar's actions). Main. */
    private var lastRows:Map<String,ChatRow> = emptyMap()
    private val pickBack=object:androidx.activity.OnBackPressedCallback(false) { override fun handleOnBackPressed() { clearPicked() } }
    /** Emulator check 2026-11-23 (as in Telegram): Back with words in the search field clears them first - it took SKAM
     * behind with the words left. Not while another tab covers the list. */
    private val searchBack=object:androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if(cover.isShown && list.isShown) { list.clearSearch();ChatInsets.hideKeyboard(list);return }
            isEnabled=false;activity.onBackPressedDispatcher.onBackPressed();isEnabled=searchBackWanted
        }
    }
    private var searchBackWanted=false
    private fun searchBackOn(on:Boolean) {
        if(on==searchBackWanted)return
        searchBackWanted=on;searchBack.isEnabled=on
        if(on)runCatching { activity.onBackPressedDispatcher.addCallback(searchBack) } else searchBack.remove()
    }
    private fun togglePick(row:ChatRow) {
        if(closed.get() || !(row.key.startsWith("dm:") || row.key.startsWith("group:")))return
        if(!picked.remove(row.key))picked.add(row.key)
        showPicked()
    }
    private fun clearPicked() { if(picked.isEmpty())return;picked.clear();showPicked() }
    private fun showPicked() {
        val on=picked.isNotEmpty()
        if(on && !pickBack.isEnabled) { pickBack.isEnabled=true;runCatching { activity.onBackPressedDispatcher.addCallback(pickBack) } }
        else if(!on && pickBack.isEnabled) { pickBack.isEnabled=false;pickBack.remove() }
        list.setSelection(picked.size,if(on)pickActions() else emptyList(),{ a -> pickAction(a) },{ clearPicked() })
        render()
    }
    /** The bar's actions for the chosen chats: (ref, icon, label). */
    private fun pickActions():List<Triple<String,String,Int>> {
        val rows=picked.mapNotNull { lastRows[it] }
        val out=ArrayList<Triple<String,String,Int>>()
        if(!archiveOpen) out.add(if(rows.isNotEmpty() && rows.all { it.pinned })Triple("unpin","pin-off",R.string.chat_menu_unpin) else Triple("pin","pin",R.string.chat_menu_pin))
        out.add(if(rows.isNotEmpty() && rows.all { it.muted })Triple("mute","bell",R.string.chat_menu_sound_on) else Triple("mute","bell-off",R.string.chat_menu_sound_off))
        out.add(if(archiveOpen)Triple("unarchive","unarchive",R.string.chat_menu_unarchive) else Triple("archive","archive",R.string.chat_menu_archive))
        if(rows.any { it.unread>0 })out.add(Triple("read","read",R.string.chat_menu_read))
        if(picked.all { it.startsWith("dm:") })out.add(Triple("delete","trash",R.string.chat_menu_delete))
        return out
    }
    private fun pickAction(action:String) {
        val keys=picked.toList();if(keys.isEmpty() || closed.get())return
        val after={ if(!closed.get()) { picked.clear();showPicked();wholeNext=true;refresh() } }
        var left=keys.size
        when(action) {
            "pin","unpin","archive","unarchive" -> for(k in keys)source.organizeChat(k,action) { if(--left==0)after() }
            "read" -> for(k in keys)source.markRead(k,lastRows[k]?.newest ?: 0L) { if(--left==0)after() }
            "mute" -> source.mute(keys) { after() }
            "delete" -> source.deleteChats(keys) { after() }
        }
    }
    /** Whether the list offers the lock now (the last pass's answer), for a list drawn again. */
    private var lockShown=false
    /** 
     * the list drawn again in the theme just chosen - its ground and its view made anew, the rows it has read put back; what it
     * reads, keeps and tells goes on as it was. Main thread. */
    fun retheme() {
        if(closed.get())return
        ui=WalletUi(activity);cover.background=ui.background()
        val old=list
        stopInsets()
        list=makeList();list.visibility=old.visibility
        cover.addView(list,cover.indexOfChild(old),FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
        cover.removeView(old)
        stopInsets=ChatInsets.keep(cover,list,bottom=false);applyBottom()
        paneWidth=-1;applyPanes()
        query="";searchBackOn(false);list.setLockShown(lockShown);list.connChip.setOnline(runCatching { source.online() }.getOrDefault(true))
        if(archiveOpen)list.setArchive(true) { openArchive(false) }
        if(revealed) { render();refresh() } // the rows read again: «S.K.A.M - news»'s picture in the new colours
    }

    private fun mount() {
        StartSnapshot.allow()
        list=makeList()
        // Hidden until its first look is ready (revealed): never an empty list, nor rows without their frames, for a moment.
        list.visibility=View.INVISIBLE
        // A first read that never ends (an error, a lock in between) still shows the list after 3 s - up to 10 s while the
        // start's kept look stands in for it.
        main.postDelayed(object:Runnable { var waited=3000L; override fun run() { if(closed.get() || revealed)return
            if(StartSnapshot.showing && waited<10_000) { waited+=500;main.postDelayed(this,500) } else revealed() } },3000)
        cover.addView(list,FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
        // Until the first look the designer's «Росчерк» on the start screen's
        // colours, so the page's start screen hands over to it without a seam.
        // The S where the splash's and the start mark's stood (StartSnapshot.markSide), the words under it without moving it.
        val side=StartSnapshot.markSide(activity)
        loading=FrameLayout(activity).apply {
            // In the theme's start colours.
            setBackgroundColor(SkamTheme.launchGround(ui.theme))
            addView(StrokeMark(activity,SkamTheme.launchInk(ui.theme)),FrameLayout.LayoutParams(side,side,android.view.Gravity.CENTER))
            val words=ui.text(activity.getString(R.string.chats_loading),13f,secondary=true).apply { gravity=android.view.Gravity.CENTER }
            words.measure(View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
            words.translationY=side/2f+ui.dp(22)+words.measuredHeight/2f
            addView(words,FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,ViewGroup.LayoutParams.WRAP_CONTENT,android.view.Gravity.CENTER))
        }
        cover.addView(loading,FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
        activity.addContentView(cover,FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
        ChatFolders.listen(foldersChanged)
        stopInsets=ChatInsets.keep(cover,list,bottom=false) // The rows keep their own room under the glass bar (NativeChatListView).
        applyBottom()
        // Two panes on a wide window (TwoPane), again whenever its width changes (the Fold opened or closed: no new activity).
        applyPanes();TwoPane.rootOpened()
        cover.addOnLayoutChangeListener { _,l,_,r,_,ol,_,orr,_ -> if(r-l!=orr-ol)main.post { applyPanes() } }
        cover.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v:View)=Unit
            // Posted: closing removes this cover, and the parent may be walking its children now (review 2026-10-20, 11).
            override fun onViewDetachedFromWindow(v:View) { main.post { close() } }
        })
        main.post(poll);stopWatch=ScreenWatch.add(watch);activity.lifecycle.addObserver(resumed);cover.viewTreeObserver.addOnWindowFocusChangeListener(backInApp)
        // A received message: read again now, not at the next poll. Also with SKAM behind (emulator
        // check 2026-11-19): the server wakes only phones without an open line, so a message that came down the open line is
        // told here (NativeTextPlugin.notifyIncoming posts the system notice then); the 2 s poll stays foreground-only.
        stopChange=com.skammessenger.history.NativeChange.listen { if(!closed.get())changedSoon() }
    }
    /** The list's width on a wide window (TwoPane), 0 with one pane, -1 before the first look. */
    private var paneWidth=-1
    /** On a wide window the list keeps the left side as a panel of its own, a shade lighter than the ground; the right side
     * is the chats' own ground until a chat opens over it. */
    private fun applyPanes() {
        if(closed.get())return
        val left=TwoPane.listWidth(activity,cover.width.takeIf { it>0 } ?: activity.resources.displayMetrics.widthPixels)
        if(left==paneWidth)return
        paneWidth=left
        list.layoutParams=FrameLayout.LayoutParams(if(left>0)left else ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT,android.view.Gravity.START)
        list.background=if(left>0)TwoPane.panel(ui.surface) else null // whole width: the screen's own ground is under it
    }
    /** The page's tab bar stays visible and tappable below the list. */
    private fun applyBottom()=ChatInsets.overTabs(cover,bottom) { list.setBottomRoom(it) }
    /** The line of [key] is read again on the next pass (review 2026-10-25: messages hidden in it change no count). */
    // A line forgotten (a message hidden, a group renamed) leaves the kept ones at once: a start must never show it again.
    fun forget(key:String) { if(!closed.get())source.run(Runnable { lines.remove(key);vaultRead.remove(key);refoldDue.remove(key);forceNext=true;headsDue.add(key)
        if(kept.remove(key)!=null)saveKept(null) }) }
    /** The lines kept in the vault, by chat key (ListLinesCodec) - the source's lane only.
     * Loaded once by the first pass; a chat whose signature is still the kept one takes its line from here. */
    private val kept=HashMap<String,ListLinesCodec.Kept>()
    /** The rows shown are the start's kept ones (earlyLook) until the first pass draws its own. Main thread. */
    private var earlyRows=false
    private var keptLoaded=false;private var keptMatched=false;private var keptSavedAt=0L;private var keptChanged=false
    /** Names shown from the kept lines, still to be asked again (32 a pass with the unknown ones). */
    private val namesToVerify=HashSet<String>()
    private fun keptLocale()=runCatching { activity.resources.configuration.locales[0].toLanguageTag() }.getOrDefault("")
    /** The kept lines written now ([order]: each chat's time, for which to keep when there are too many). */
    private fun saveKept(order:Map<String,Long>?) {
        val bytes=ListLinesCodec.encode(kept,order ?: emptyMap(),keptLocale())
        try { runCatching { source.saveLines(bytes) }.onSuccess { keptChanged=false;keptSavedAt=android.os.SystemClock.elapsedRealtime() } }
        finally { bytes.fill(0) }
    }
    /** The page shows the list on «Чаты» with no chat, sheet or lock over it, and hides it otherwise. */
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
        // Shown again already drawn (a page reloaded over it): the start's mark ends now, not after its 8 s.
        if(shown && tabShown && was) { Motion.tabSeen(0,cover);if(revealed)StartSnapshot.finishBrand();return }
        // Back to the list (a group just made or joined in the chat that was open): the pins are read on the next pass.
        if(shown && !was)pinnedPass=0
        // Away from this tab it stays a moment for the next one to page over it (Motion.tabLeave), then goes.
        if(!shown && was)Motion.tabLeave(cover,0) { if(!closed.get() && !tabShown)cover.visibility=View.GONE }
        else { if(shown && was)Motion.tabStay(cover);cover.visibility=if(shown)View.VISIBLE else View.GONE }
        tabShown=shown
        // The return's full pass after the tab's own animation (the watch runs it; review: the rows shown are the last ones).
        if(shown && !was) { settledPassAt=android.os.SystemClock.elapsedRealtime()+SETTLE_MS;Motion.tabIn(cover,0) } else if(shown)Motion.tabSeen(0,cover)
        if(shown && revealed)StartSnapshot.finishBrand()
        if(!shown) { ChatInsets.hideKeyboard(cover);dropHistory() }
    }

    /** The names now on the list, for the header of a chat opened from it (NativeChatScreen.ShownTitles). */
    private fun rememberTitles(entries:List<Entry>) {
        val loading=activity.getString(R.string.chats_name_loading)
        for(e in entries) { if(e.searchOnly || e.title==loading)continue
            val id=e.peer ?: e.group?.let { "group:$it" } ?: continue
            NativeChatScreen.ShownTitles.put(source.me,id,e.title) }
    }
    private fun open(key:String) {
        // The search's keyboard goes with the list (2026-11-19: it stayed over the chat a found message opened).
        ChatInsets.hideKeyboard(cover)
        // A found message: its chat, scrolled to it (2026-11-19: it opened at the bottom, the message maybe far above).
        if(key.startsWith("hit:")) { val hit=key.removePrefix("hit:");open(hit.substringBefore('|'))
            hit.substringAfter('|',"").takeIf { it.isNotEmpty() }?.let { source.focusMessage(it) };return }
        when {
            key==ARCHIVE_KEY -> openArchive(true)
            key==SystemChat.KEY -> source.openSystem()
            key==OfficialChannel.KEY -> source.openOfficial()
            key.startsWith("dm:") -> source.openChat(key.removePrefix("dm:"))
            key.startsWith("group:") -> key.removePrefix("group:").toLongOrNull()?.let { source.openGroup(it) }
        }
    }

    /** A group view's owner and administrators (who may remove others' messages and clear it for everyone). */
    private fun moderatorsOf(view:JSONObject?):Set<String> {
        if(view==null)return emptySet()
        val out=HashSet<String>();view.optString("owner").takeIf { it.isNotEmpty() }?.let(out::add)
        view.optJSONArray("admins")?.let { a -> for(i in 0 until a.length())a.optString(i).takeIf { it.isNotEmpty() }?.let(out::add) }
        return out
    }
    /** Today's times in the list as the phone shows them (ChatTime.clock); made again when the zone or the setting changes. */
    private var clockCache:Triple<String,Boolean,java.text.SimpleDateFormat>?=null
    private fun clockOf(zone:java.util.TimeZone):(Long)->String {
        val h24=runCatching { android.text.format.DateFormat.is24HourFormat(activity) }.getOrDefault(true)
        val c=clockCache?.takeIf { it.first==zone.id && it.second==h24 } ?: Triple(zone.id,h24,ChatTime.clock(activity,zone=zone)).also { clockCache=it }
        return { ts -> c.third.format(java.util.Date(ts)) }
    }
    private fun texts()=FoldTexts(activity.getString(R.string.chats_unsupported),activity.getString(R.string.chats_unreadable),
        // A call says what happened, as its card in the chat (NativeChatScreen.callCard; emulator 2026-11-04: a cancelled or
        // declined call read only «Call», and a call nobody answered «Missed call» to the one who made it).
        activity.getString(R.string.chats_group_invite),{ d,o,_ -> activity.getString(when(o) {
            "answered" -> if(d=="out")R.string.chats_call_out_short else R.string.chats_call_in_short
            "declined" -> if(d=="out")R.string.chats_call_declined_out else R.string.chats_call_declined_in
            "cancelled" -> R.string.chats_call_cancelled
            "missed" -> if(d=="out")R.string.chats_call_no_answer else R.string.chats_call_missed
            else -> R.string.chats_call_short }) },{ a,v -> if(!com.skammessenger.Store.wallet(activity))activity.getString(R.string.chats_not_in_play) else activity.getString(R.string.chats_gift,"$v $a") },
        activity.getString(R.string.chats_history_cleared))

    /** The newest message time each chat had when last read (the page's nativeLastShown): the first pass only learns them. */
    private val lastShown=HashMap<String,Long>()
    @Volatile private var pinnedPass=0
    /** When the newest chats' lines were last folded again regardless of their count and time (refresh). */
    private var refolded=0L
    /** Where the round of names read again stopped (refresh: 16 a pass besides the changed and the unknown). */
    private var nameTurn=0
    /** The server's queue summary as the last ask on its own thread brought it (askQueued), and when. Fold5 on the production
     * server 2026-11-20: asked inside the list pass, its round trip held the shared lane ~250 ms every pass. */
    @Volatile private var queuedAt=0L
    @Volatile private var queuedLast:com.skammessenger.ratchet.QueueSummary?=null
    private val queuedAsking=java.util.concurrent.atomic.AtomicBoolean(false)
    /** What waits on the server, asked on a thread of its own and
     * laid over the list as it stands - no store read, so it is not held behind the intake or a slow pass of the list
     * (S23: the first pass after a burst took 16 s). The next full pass replaces it with what is read here. */
    private fun askQueued() {
        if(closed.get() || !queuedAsking.compareAndSet(false,true))return
        Thread({
            try {
                // The server's count over the rows at once (no store read), then the same answer less what this phone
                // received and has not acknowledged yet, for the list's next pass.
                runCatching { source.queued(quick=true) }.getOrNull()?.let { q -> main.post { if(!closed.get())applyQueued(q) } }
                runCatching { source.queued() }.getOrNull()?.let { q -> queuedLast=q;queuedAt=android.os.SystemClock.elapsedRealtime() }
            } finally { queuedAsking.set(false) }
        },"skam-queued").apply { isDaemon=true }.start()
    }
    /** Main: [q] over the rows shown - counts and places of the chats waiting, a row for a sender with no chat yet. */
    /** The waiting counts the last summary brought ("sender=count,…"): a pass is forced only when they change. */
    private var queuedSeen:String?=null
    private fun applyQueued(q:com.skammessenger.ratchet.QueueSummary) {
        // The waiting counts are not in the journal (review 2026-11-23): a change of them forces the next pass to read in full.
        // Only a change - the summary comes every 10 s and forced a whole pass each time.
        val counts=q.senders.entries.sortedBy { it.key }.joinToString(",") { it.key+"="+it.value.count }+"|"+
            q.groups.entries.sortedBy { it.key }.joinToString(",") { "${it.key}="+it.value.count }
        if(counts!=queuedSeen) { queuedSeen=counts;forceNext=true }
        val waiting=HashMap<String,com.skammessenger.ratchet.QueuedCount>()
        if(q.senders.values.sumOf { it.count }+q.groups.values.sumOf { it.count }>=BACKLOG_MIN) {
            q.senders.forEach { (a,c) -> waiting["dm:$a"]=c };q.groups.forEach { (g,c) -> waiting["group:$g"]=c } }
        // Only ever more here: what the intake decrypts meanwhile leaves the server's count before the list reads it from the
        // store (S23: 70 shown, then 62, 54, … while nothing was lost) - the next full pass sets the exact count.
        if(waiting.isEmpty())return
        val now=System.currentTimeMillis()
        val have=all.map { it.key }.toHashSet()
        val next=all.map { e -> val c=waiting[e.key]
            if(c!=null && c.count>e.pending)e.copy(pending=c.count,pendingAt=maxOf(e.pendingAt,c.last),order=maxOf(e.order,minOf(c.last,now+SKEW_MS))) else e }+
            waiting.filter { (k,_) -> k.startsWith("dm:") && k !in have }.map { (k,c) -> val peer=k.removePrefix("dm:")
                Entry(k,peer,null,namesShown[peer] ?: q.names[peer] ?: activity.getString(R.string.chats_name_loading),null,c.last,minOf(c.last,now+SKEW_MS),false,
                    quiet=activity.getString(R.string.chats_waiting_messages,c.count),pending=c.count,pendingAt=c.last) }
        all=next.sortedByDescending { it.order };render()
    }
    /** A chat whose last TAIL rows are all unread: "count:seen" it was found for and its real unread count. */
    private val deepUnread=HashMap<String,Pair<String,Int>>()
    private var pinned:List<JSONObject> = emptyList()
    /** Every received message woke a pass of 2-3 s,
     * back to back - the list held the shared store most of the burst and the intake waited behind it. A pass a change asks for
     * now waits until half as long again as the last pass took has gone by since it ended (the polls read as before). */
    private var passEndedAt=0L;private var passTook=0L;private var changeQueued=false
    private fun changedSoon() {
        val wait=passEndedAt+passTook*3/2-android.os.SystemClock.elapsedRealtime()
        if(wait<=0)return refresh(full=false)
        if(changeQueued)return
        changeQueued=true
        main.postDelayed({ changeQueued=false;if(!closed.get())refresh(full=false) },wait)
    }
    /** The journal version the last whole pass read, and when it ran. */
    @Volatile private var linesSeen:Long?=null;private var fullPassAt=0L
    /** Chats folded from their tails, when (a kept line that hangs on the clock or settings is folded again after VOLATILE_MS),
     * and the chats whose kept line does (read from the vault). */
    private val foldedAt=HashMap<String,Long>();private val volatileKeys=HashSet<String>()
    /** Chats whose kept line this run read already (read again only when the journal names them). */
    private val vaultRead=HashSet<String>()
    /** 2026-11-24 (emulator, 383 chats: every start read 258 kept lines, refused them all for an old incoming choice and folded
     * a few): chats whose kept line was read and refused (its marks or the choice moved on) and not folded yet - the version
     * read, so the fold that comes on a later pass is put over it. Without it such a chat was read (no candidate again) and
     * stayed refused in the vault, start after start. */
    private val refoldDue=HashMap<String,Long>()
    /** Chats the journal named that a pass could not finish (its budget, the cap): the next pass takes them (review 2026-11-23). */
    private val carried=HashSet<String>()
    /** Something outside the journal changed (the waiting counts, a forgotten line): the next poll reads in full. */
    @Volatile private var forceNext=false
    /** A chat's or group's head as a pass reads it: its count and newest time (a group: its view). */
    private data class Head(val key:String,val peer:String?,val group:Long?,val count:Long,val ts:Long,val view:JSONObject?)
    private fun dmHead(o:JSONObject)=Head("dm:"+o.optString("peer"),o.optString("peer"),null,o.optLong("messageCount"),o.optLong("lastTimestamp"),null)
    private fun groupHead(o:JSONObject)=Head("group:"+o.optLong("group"),null,o.optLong("group"),o.optLong("messageCount"),o.optLong("lastTimestamp"),o.optJSONObject("view"))
    /** The heads and marks the passes read, by chat key (the
     * source's lane only). A pass between two whole reads reads again only the chats written to since - the lines journal's,
     * the vault's touches, one forgotten or open meanwhile ([headsDue]) - not all of them (475 chats: ~0.3-0.9 s of the shared
     * lane a pass, each tap's reads waiting behind it). */
    private val headsKept=LinkedHashMap<String,Head>()
    private val seenKept=HashMap<String,Long>();private val clearedKept=HashMap<String,Long>();private val mutedKept=HashMap<String,Long>()
    /** The chats whose marks were read since the last whole read (a pinned group or a waiting sender's first time here). */
    private val marksKnown=HashSet<String>()
    /** When heads and marks were last read whole (elapsedRealtime; 0: never or a pass failed - the next one reads whole). */
    private var wholeReadAt=0L
    /** Chats the next pass reads the head and marks of whatever else it reads. */
    private val headsDue=HashSet<String>()
    /** An action of the list (a pull, the chosen chats' actions: a mute writes no journal): the next pass reads whole. */
    @Volatile private var wholeNext=false
    /** [full]: false for the polls and a change's wake - nothing is read while the vault's journal of kept lines stands
     * where the last pass found it (and a whole pass ran within FULL_PASS_MS). */
    private fun refresh(full:Boolean=true) {
        if(reading)return
        reading=true
        // Hidden under a chat it reads only what the journal names (a
        // new message's banner still comes); the chat's closing reads in full (watch).
        val covered=NativeChatScreen.Open.count>0 && paneWidth==0
        val openKey=if(covered)runCatching { source.openKey() }.getOrNull() else null
        val accepted=source.run {
            try {
                val lineJournal=source.linesJournal();val journal=lineJournal?.version
                if(!full && !forceNext && !wholeNext && journal!=null && journal==linesSeen && carried.isEmpty() &&
                    (covered || android.os.SystemClock.elapsedRealtime()-fullPassAt<FULL_PASS_MS)) { main.post { reading=false };return@run }
                val forced=forceNext;forceNext=false
                // The chats whose kept line changed since the last pass read it (an edit or a deletion moves no count or time,
                // so only the journal tells); null: more changed than the journal names - every kept line is read.
                val seenAt=linesSeen
                val journalKeys:Set<String>? = if(lineJournal==null || seenAt==null)null else {
                    // 2026-11-24: a change this pass has not seen left the ring - every line is read. (The ring's oldest entry
                    // past seenAt+1 said so before; the list's own puts move the version without naming a chat now.)
                    if(lineJournal.evicted>seenAt)null else lineJournal.recent.filter { it.second>seenAt }.mapTo(HashSet()) { it.first }
                }
                // Under the open chat only its own line moved: nothing here to show or tell (the emulator: every message of it
                // read all heads, ~1 s); its line is read again when it closes (forget).
                if(!full && !forced && covered && openKey!=null && journalKeys!=null && carried.isEmpty() && journalKeys.all { it==openKey }) {
                    headsDue.add(openKey);linesSeen=journal;main.post { reading=false };return@run }
                runCatching { ChatOrg.of(source.organize()) }.getOrNull()?.let { org=it }
                val texts=texts();val me=source.me;val now=System.currentTimeMillis();val t0=android.os.SystemClock.elapsedRealtime()
                // The vault's kept lines are drawn first, before any head is read; this pass checks every row under them.
                if(!keptLoaded) { keptLoaded=true
                    runCatching { source.loadLines() }.getOrNull()?.let { b -> try { kept.putAll(ListLinesCodec.decode(b,keptLocale())) } finally { b.fill(0) } }
                    if(kept.isNotEmpty())earlyLook(now)
                }
                // Review 2026-11-24: the taps' reads run at the steps (yieldTaps) - their time is not this pass's own (its budgets,
                // its pace and its timing line count without it).
                var yielded=0L
                fun clock()=android.os.SystemClock.elapsedRealtime()-yielded
                fun yieldTaps() { yielded+=source.yieldToTaps() }
                // Every chat and group with its count and time: all of them at least every WHOLE_READ_MAX_MS and after a list
                // action; a pass in between reads again only the chats written to since (headsKept). S23 2026-11-24 (475 chats,
                // 0.34-0.62 s of the lane every 12 s with nothing new): an idle pass no longer reads whole - ChatTouches names
                // every write a head or a mark moves with.
                val whole=wholeNext;wholeNext=false
                val touched=runCatching { source.touched() }.getOrNull()
                val wanted:Set<String>? = if(whole || wholeReadAt==0L || journal==null || journalKeys==null || touched==null ||
                    t0-wholeReadAt>=WHOLE_READ_MAX_MS)null else (journalKeys+carried+headsDue+touched).takeIf { w -> w.size<=HEADS_TARGETED_MAX }
                val heads=ArrayList<Head>()
                val targeted=wanted!=null && runCatching {
                    val read=ArrayList<Head>()
                    for(chunk in wanted.filter { it.startsWith("dm:") }.map { it.removePrefix("dm:") }.chunked(100)) {
                        val a=(source.heads(chunk) ?: return@runCatching false).optJSONArray("chats")
                        for(i in 0 until (a?.length() ?: 0)) a!!.optJSONObject(i)?.let { read.add(dmHead(it)) }
                        yieldTaps()
                    }
                    for(chunk in wanted.filter { it.startsWith("group:") }.mapNotNull { it.removePrefix("group:").toLongOrNull() }.chunked(100)) {
                        val a=(source.groupHeads(chunk) ?: return@runCatching false).optJSONArray("chats")
                        for(i in 0 until (a?.length() ?: 0)) a!!.optJSONObject(i)?.let { read.add(groupHead(it)) }
                        yieldTaps()
                    }
                    // A chat named and not listed any more leaves; the others are as just read.
                    wanted.forEach { headsKept.remove(it) };read.forEach { headsKept[it.key]=it }
                    true
                }.getOrDefault(false)
                if(targeted)heads.addAll(headsKept.values) else {
                    var after:String?=null;var pages=0
                    do { val p=source.chats(after);val a=p.optJSONArray("chats")
                        for(i in 0 until (a?.length() ?: 0)) a!!.optJSONObject(i)?.let { heads.add(dmHead(it)) }
                        after=p.optString("nextRecordId").takeIf { !p.isNull("nextRecordId") && it.isNotEmpty() }
                        yieldTaps()
                    } while(after!=null && ++pages<128)
                    after=null;pages=0
                    do { val p=source.groupChats(after);val a=p.optJSONArray("chats")
                        for(i in 0 until (a?.length() ?: 0)) a!!.optJSONObject(i)?.let { heads.add(groupHead(it)) }
                        after=p.optString("nextRecordId").takeIf { !p.isNull("nextRecordId") && it.isNotEmpty() }
                        yieldTaps()
                    } while(after!=null && ++pages<128)
                    headsKept.clear();heads.forEach { headsKept[it.key]=it }
                }
                // A group without a message yet (just made, just joined) from this device's pins, as the page's list had it -
                // without it a new group was only in its open chat and was gone once that closed.
                // Read every third pass; a failed read keeps the ones shown before.
                val listed=heads.mapNotNull { it.group }.toSet()
                if(pinnedPass++%3==0) runCatching { source.pinnedGroups(listed).optJSONArray("groups") }.getOrNull()?.let { a ->
                    pinned=(0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.optLong("group")>0 } }
                for(o in pinned) { val g=o.optLong("group");if(g !in listed)heads.add(Head("group:$g",null,g,0,o.optLong("pinnedAt"),o.optJSONObject("view"))) }
                // With hundreds or thousands waiting, each chat shows how many at once - before they are
                // decrypted (a few seconds per hundred); a sender without a chat here yet gets a row of its own meanwhile.
                // The summary the last ask brought (askQueued, every poll and on coming back in front) - none past 15 s.
                val queuedNow=queuedLast?.takeIf { android.os.SystemClock.elapsedRealtime()-queuedAt<15_000L }
                val waiting=HashMap<String,com.skammessenger.ratchet.QueuedCount>()
                queuedNow?.let { q ->
                    if(q.senders.values.sumOf { it.count }+q.groups.values.sumOf { it.count }>=BACKLOG_MIN) {
                        q.senders.forEach { (a,c) -> waiting["dm:$a"]=c };q.groups.forEach { (g,c) -> waiting["group:$g"]=c } }
                }
                val headKeys=heads.map { it.key }.toHashSet()
                for((key,c) in waiting) if(key.startsWith("dm:") && key !in headKeys) heads.add(Head(key,key.removePrefix("dm:"),null,0,c.last,null))
                val tHeads=clock()
                // This device's marks - with the heads read again, only the named chats' (and a chat's first time here).
                val marksFor=if(!targeted)null else (wanted ?: emptySet())+heads.filter { it.key !in marksKnown }.map { it.key }
                if(marksFor==null) { seenKept.clear();clearedKept.clear();mutedKept.clear();marksKnown.clear() }
                else marksFor.forEach { seenKept.remove(it);clearedKept.remove(it);mutedKept.remove(it) }
                val markHeads=if(marksFor==null)heads else heads.filter { it.key in marksFor }
                markHeads.mapNotNull { it.peer }.chunked(100).forEach { chunk ->
                    val m=source.marks(chunk)
                    m.optJSONObject("seen")?.let { o -> o.keys().forEach { k -> seenKept["dm:$k"]=o.optLong(k) } }
                    m.optJSONObject("cleared")?.let { o -> o.keys().forEach { k -> clearedKept["dm:$k"]=o.optLong(k) } }
                    m.optJSONObject("muted")?.let { o -> o.keys().forEach { k -> mutedKept["dm:$k"]=o.optLong(k) } }
                    yieldTaps()
                }
                markHeads.mapNotNull { it.group }.chunked(100).forEach { chunk ->
                    val a=source.groupMarks(chunk).optJSONArray("marks")
                    for(i in 0 until (a?.length() ?: 0)) a!!.optJSONObject(i)?.let { seenKept["group:"+it.optLong("group")]=it.optLong("seen");clearedKept["group:"+it.optLong("group")]=it.optLong("cleared")
                        mutedKept["group:"+it.optLong("group")]=it.optLong("muted") }
                    yieldTaps()
                }
                markHeads.mapTo(marksKnown) { it.key }
                if(targeted)headsDue.removeAll(wanted ?: emptySet()) else { wholeReadAt=t0;headsDue.clear() }
                val seen=HashMap(seenKept);val cleared=HashMap(clearedKept);val mutedUntil=HashMap(mutedKept)
                val tMarks=clock()
                // The tails of the chats that changed (count, time or marks), 16 a read.
                // The incoming choice is part of it (review 2026-10-21): a changed choice folds every direct line again.
                // QA 2026-11-26 (emulator, 393 chats: a contact added and every direct chat's kept line was folded again, 40 s of
                // the lane): a line depends only on what is taken from ITS peer - its own mark, not the whole choice with every
                // mutual contact in it. A line kept under the old whole-choice mark still holds while that choice is the same.
                val legacyMark=runCatching { source.acceptsVersion() }.getOrDefault("")
                val policy=runCatching { source.incomingPolicy() }.getOrNull()
                fun policyMark(peer:String)=if(policy==null)legacyMark else "p"+((if(policy.accepts(peer,"message"))1 else 0) or
                    (if(policy.accepts(peer,"media"))2 else 0) or (if(policy.accepts(peer,"voice"))4 else 0))
                fun signature(h:Head)="${h.count}:${h.ts}:${seen[h.key] ?: 0}:${cleared[h.key] ?: 0}"+(h.peer?.let { ":"+policyMark(it) } ?: "")
                var keptShown=0
                if(!keptMatched) { keptMatched=true
                    for(h in heads) { val k=kept[h.key] ?: continue
                        if(lines[h.key]!=null || k.signature!=signature(h))continue
                        // Shown at once and checked again a few at a time by the sweeps below: an edit or a deletion for
                        // everyone moves no count or time, so a kept line is not the last word.
                        lines[h.key]=("kept:"+k.signature) to k.line;keptShown++
                        // Its last message counts as shown: a new one after it still tells about itself (the line is not read again).
                        k.line.last?.let { l -> lastShown[h.key]=minOf(l.ts,now+SKEW_MS) }
                        if(h.peer!=null && k.name!=null && names[h.peer]==null) { names[h.peer]=k.name;namesToVerify.add(h.peer) }
                        if(k.line.more && k.deep!=null)deepUnread[h.key]="${h.count}:${seen[h.key] ?: 0L}" to k.deep }
                }
                // An edit, a deletion or a reaction is a new revision
                // of a message - neither the count nor the time moves - so the newest chats' lines are folded again every 10 s too
                // (a chat's line also when its screen closes, NativeTextPlugin).
                val sweep=t0-refolded>=10_000L
                if(sweep)refolded=t0
                // A kept
                // line whose counts still match is no change - each sweep checks KEPT_CHECKS of them, newest first.
                fun stale(h:Head):Boolean { val f=lines[h.key]?.first;val sig=signature(h);return f!=sig && f!="kept:"+sig }
                // While the vault keeps lines, a line shown from the start's kept ones is swapped for
                // the vault's (one small read) or folded once and put there - after that every start takes it at once.
                val due=volatileKeys.filterTo(HashSet()) { now-(foldedAt[it] ?: now)>=VOLATILE_MS }
                // More changed than the journal names: every kept line is read again (within the budget, pass by pass).
                if(journal!=null && journalKeys==null && seenAt!=null) { vaultRead.clear();refoldDue.clear() }
                fun unread(key:String)=key !in vaultRead
                val wantedJournal=(journalKeys ?: emptySet())+carried
                val candidates=heads.filter { stale(it) || (journal!=null && ((lines[it.key]?.first?.startsWith("kept:")==true && unread(it.key)) ||
                        it.key in wantedJournal || (journalKeys==null && unread(it.key)) || it.key in due || it.key in refoldDue)) }.let { c ->
                    // With kept lines an edit or a deletion is in the journal: no sweep of the newest chats is needed.
                    if(!sweep || journal!=null)c else {
                        val newest=heads.filter { it !in c && it.count>0 }.sortedByDescending { it.ts }.take(8)
                        val keptNow=heads.filter { it !in c && it !in newest && lines[it.key]?.first?.startsWith("kept:")==true }
                            .sortedByDescending { it.ts }.take(KEPT_CHECKS)
                        c+newest+keptNow } }
                    // S23 2026-11-20 (a burst into 113 chats): every chat changed at once and their tails took 14 s, the intake
                    // waiting on the same store - the newest 24 a pass, the others on the next passes.
                    .sortedByDescending { maxOf(it.ts,waiting[it.key]?.last ?: 0L) }.take(if(journal!=null)CHANGED_MAX_KEPT else 24)
                // The vault keeps each chat's line with its
                // messages. A kept line folded with the marks this pass read (its peer's media not refused, not due for a fold
                // by the clock or settings) is taken as it is - no tail read; the others are folded from their tails below and
                // put back over the version read here.
                val keptLines=HashMap<String,com.skammessenger.history.NativeChatLines.Kept>()
                val fromVault=HashSet<String>()
                // A line shown from the start's kept ones, or none yet: taken from the vault it changes no name (review
                // 2026-11-23: every chat of a start asked its name again otherwise).
                val firstSight=candidates.filterTo(HashSet()) { val f=lines[it.key]?.first;f==null || f.startsWith("kept:") }.mapTo(HashSet()) { it.key }
                // Kept lines are read for at most VAULT_BUDGET_MS; a chat left unread waits for the next pass whole (no tail is
                // read for it either), so no pass holds the shared lanes for seconds.
                val deferred=HashSet<String>()
                // A first
                // look from the kept lines checks none of them in the vault - they are on the screen; the pass right after it does.
                // Review 2026-11-24: only the rows shown from the kept lines wait - a chat whose kept line no longer matched (new
                // messages while SKAM was closed) has no line, and its vault line is read now as before.
                if(journal!=null) { val from=clock()
                    val firstKept=linePasses==0 && keptShown>0
                    val toRead=(if(!firstKept)candidates else candidates.filter { lines[it.key]?.first?.startsWith("kept:")!=true })
                        .filter { it.key !in refoldDue || it.key in wantedJournal }
                    if(firstKept) { val read=toRead.mapTo(HashSet()) { it.key };candidates.forEach { if(it.key !in read)deferred.add(it.key) } }
                    for(chunk in toRead.map { it.key }.chunked(32)) {
                        if(clock()-from>=VAULT_BUDGET_MS) { deferred.addAll(chunk);continue }
                        runCatching { source.keptLines(chunk) }.getOrNull()?.let { keptLines.putAll(it);vaultRead.addAll(chunk) }
                        yieldTaps()
                    }
                }
                val changed=if(deferred.isEmpty())candidates else candidates.filter { it.key !in deferred }
                for(h in changed) {
                    val k=keptLines[h.key] ?: continue
                    if(k.volatile)volatileKeys.add(h.key) else volatileKeys.remove(h.key)
                    refoldDue[h.key]=k.version
                    val line=k.line ?: continue
                    if(k.seen!=(seen[h.key] ?: 0L) || k.cleared!=(cleared[h.key] ?: 0L))continue
                    // A direct chat's line holds only under the incoming choice it was folded with (refused media are left out).
                    if(h.peer!=null && k.policy!=policyMark(h.peer) && k.policy!=legacyMark)continue
                    if(k.volatile && now-(foldedAt[h.key] ?: 0L)>=VOLATILE_MS)continue
                    lines[h.key]=signature(h) to ChatLines.localize(line,texts);fromVault.add(h.key);refoldDue.remove(h.key)
                }
                // 2026-11-24 (emulator: a put a transaction, ~25 ms each - 8 folds a pass): the pass's folds go back in one.
                val toPut=ArrayList<LinePut>()
                fun putBack(h:Head,neutral:ChatSummary.Line,volatile:Boolean) {
                    foldedAt[h.key]=now
                    if(journal==null)return
                    toPut.add(LinePut(h.key,neutral,seen[h.key] ?: 0L,cleared[h.key] ?: 0L,keptLines[h.key]?.version ?: refoldDue[h.key] ?: 0L,volatile,
                        h.peer?.let { policyMark(it) } ?: ""))
                    refoldDue.remove(h.key)
                }
                // One pass
                // read 24 chats' last 50 rows in one task of the shared lane (~6 s) - sign-in and an opening chat waited behind it.
                // A pass now reads lines for ~a quarter second and shows what it has; the next pass, right after, goes on.
                var more=deferred.isNotEmpty()
                val keptAtStart=changed.filterTo(HashSet()) { lines[it.key]?.first?.startsWith("kept:")==true ||
                    (it.key in fromVault && it.key in firstSight) }.mapTo(HashSet()) { it.key }
                val linesFrom=clock()
                // A first look with kept lines reads none: they are on the screen already, the next passes read them again.
                val keptLook=linePasses==0 && keptShown>0
                fun spent()=keptLook || clock()-linesFrom>=LINE_BUDGET_MS
                // The first pass of an opening reads one chat a call: the list shows after the newest chat's line, not after four.
                // (No line at all showed the first screen without its unread counts for seconds - worse than 0.3 s later.)
                val firstLook=linePasses++==0
                val per=if(firstLook)1 else 4
                for(chunk in changed.filter { it.peer!=null && it.key !in fromVault }.chunked(per)) {
                    if(spent()) { more=true;break }
                    yieldTaps()
                    val a=source.tails(chunk.map { it.peer!! },TAIL).optJSONArray("chats")
                    for(i in 0 until (a?.length() ?: 0)) a!!.optJSONObject(i)?.let { o ->
                        val h=chunk.firstOrNull { it.peer==o.optString("peer") } ?: return@let
                        val raw=o.optJSONArray("messages")
                        raw?.let { runCatching { source.invites(h.peer!!,it) } }
                        val invites=raw!=null && (0 until raw.length()).any { raw.optJSONObject(it)?.optString("kind")=="group-invite" }
                        val rows=RowParse.rows(raw)
                        val hidden=runCatching { source.hidden(h.key) }.getOrDefault(emptySet())
                        val neutral=ChatLines.direct(rows,h.peer!!,me,seen[h.key] ?: 0,cleared[h.key] ?: 0,TAIL,{ p,k -> source.accepts(p,k) },hidden)
                        lines[h.key]=signature(h) to ChatLines.localize(neutral,texts)
                        putBack(h,neutral,invites)
                    }
                }
                for(chunk in changed.filter { it.group!=null && it.key !in fromVault }.chunked(per)) {
                    if(spent()) { more=true;break }
                    yieldTaps()
                    val a=source.groupTails(chunk.map { it.group!! },TAIL).optJSONArray("chats")
                    for(i in 0 until (a?.length() ?: 0)) a!!.optJSONObject(i)?.let { o ->
                        val h=chunk.firstOrNull { it.group==o.optLong("group") } ?: return@let
                        val rows=RowParse.rows(o.optJSONArray("messages"))
                        val hidden=runCatching { source.hidden(h.key) }.getOrDefault(emptySet())
                        val kept=runCatching { source.decisions(h.group!!) }.getOrDefault(emptyMap())
                        val neutral=ChatLines.group(rows,me,seen[h.key] ?: 0,cleared[h.key] ?: 0,TAIL,moderatorsOf(h.view),hidden,kept)
                        lines[h.key]=signature(h) to ChatLines.localize(neutral,texts)
                        putBack(h,neutral,false)
                    }
                }
                for(chunk in toPut.chunked(64))runCatching { source.putLines(chunk) }
                // A line counts its last TAIL rows - with all of them unread, the
                // first message after the seen mark is found by a binary search over the chat's positions (a row a probe).
                for(h in changed) {
                    val line=lines[h.key]?.second ?: continue
                    if(!line.more || h.count<=TAIL) { deepUnread.remove(h.key);continue }
                    yieldTaps()
                    val seenAt=seen[h.key] ?: 0L;val mark="${h.count}:$seenAt"
                    if(deepUnread[h.key]?.first==mark)continue
                    fun tsAt(pos:Long):Long? = runCatching { source.page(h.peer,h.group,pos,1).optJSONArray("messages")?.optJSONObject(0)?.optLong("ts") }.getOrNull()
                    var lo=0L;var hi=h.count-TAIL;var ok=true
                    while(lo<hi) { val mid=(lo+hi)/2;val ts=tsAt(mid);if(ts==null) { ok=false;break };if(ts>seenAt)hi=mid else lo=mid+1 }
                    if(ok)deepUnread[h.key]=mark to (h.count-lo).toInt().coerceAtLeast(line.unread)
                }
                run {
                    val present=heads.mapTo(HashSet()) { it.key }
                    var atOnce=false
                    if(kept.keys.retainAll(present))atOnce=true // a chat deleted: its line leaves the vault at once
                    for(h in changed) { val sig=signature(h)
                        // A clear (the signature's fourth field) takes the chat's kept line out at once, read again or not yet:
                        // the cleared messages' line must not stay in the vault.
                        if(kept[h.key]?.let { it.signature.split(':').getOrNull(3)!=sig.split(':').getOrNull(3) }==true) { kept.remove(h.key);atOnce=true }
                        val l=lines[h.key]?.takeIf { it.first==sig } ?: continue
                        // 2026-11-24 (emulator, 383 chats: the start's check of every kept line saved them all again, ~0.3 s): only a
                        // line that is not the kept one already makes them saved.
                        val next=ListLinesCodec.Kept(l.first,l.second,deepUnread[h.key]?.second?.takeIf { l.second.more },h.peer?.let { names[it] },
                            h.group?.let { keptTitle(h.view) },mutedUntil[h.key] ?: 0L)
                        if(!ListLinesCodec.same(kept[h.key],next)) { kept[h.key]=next;keptChanged=true } }
                    // A group renamed or a chat muted since its line was kept: the start's first look shows them as they are now.
                    for(h in heads) { val k=kept[h.key] ?: continue
                        val title=h.group?.let { keptTitle(h.view) };val mute=mutedUntil[h.key] ?: 0L
                        if(k.title!=title || k.muted!=mute) { kept[h.key]=k.copy(title=title,muted=mute);keptChanged=true } }
                    if(atOnce || (keptChanged && android.os.SystemClock.elapsedRealtime()-keptSavedAt>=4_000L))saveKept(heads.associate { it.key to it.ts })
                }
                // A new message from someone else, not read yet, tells about itself (messages.js refreshNativeSummaries did it on
                // the page): only after the first pass, newer than what was shown, not deleted, a call only when missed.
                var tell:(()->Unit)?=null;var tellAt=0L
                val grown=ArrayList<String>()
                for(h in changed) {
                    val line=lines[h.key]?.second ?: continue;val last=line.last ?: continue
                    val shown=lastShown[h.key];lastShown[h.key]=maxOf(shown ?: 0L,minOf(last.ts,now+SKEW_MS))
                    if(shown==null)continue
                    if(last.ts>shown)grown.add(h.key)
                    val fromOther=if(h.peer!=null)last.sender==h.peer else last.sender!=me
                    if(!fromOther || last.deleted || last.ts<=shown || line.unread<=0 || (last.isCall && last.callOutcome!="missed"))continue
                    val name={ p:String -> names[p] ?: runCatching { source.name(p) }.getOrNull() }
                    val title=if(h.peer!=null)name(h.peer) ?: activity.getString(R.string.banner_new_message) else groupTitle(h.view,me)
                    val text=ChatSummary.preview(last,me,h.group!=null,"",{ p -> name(p) ?: "…" },
                        { k -> activity.getString(when(k) { "photo","album" -> R.string.chats_photo;"voice" -> R.string.chats_voice_message;"gif" -> R.string.chats_gif;else -> R.string.chats_file }) },
                        activity.getString(R.string.chats_deleted)) { x -> ChatNades.label(activity,h.group,x) }
                    // Only the newest of a pass is told (one tone, one banner); a mention is the new message's own.
                    val mention=h.group!=null && last.mentions?.contains(me)==true
                    if(last.ts>=tellAt) { tellAt=last.ts;tell={ runCatching { source.notify(h.key,title,text,mention) } } }
                }
                tell?.invoke()
                if(grown.isNotEmpty()) { val keys=grown.take(6);main.post { if(!closed.get())source.prewarm(keys,again=true) } }
                // Names: read every pass, as this phone keeps them (S23 2026-11-13: a renamed person kept the old name here - it
                // was read once; source.name asks the person's card again now and then). A name that went stays as it was.
                // S23 2026-11-20 (138 chats, nothing new: every pass held the shared lane ~1 s with a card read per chat): the
                // changed chats and the ones without a name yet every pass, the others 16 a pass in turn (all within a minute).
                // Newest first: the names on the screen's rows are asked before the ones further down.
                val peerHeads=heads.filter { it.peer!=null }.sortedByDescending { it.ts }
                // A chat changed only because its line came from the kept ones has its name asked through namesToVerify.
                val changedKeys=changed.filter { it.key !in keptAtStart }.map { it.key }.toHashSet()
                // The names asked again in turn (a renamed card): with the 10-second sweep only - every pass of a start or a burst
                // asked 16 of them again, each a vault read of its own.
                val turn=if(peerHeads.isEmpty() || !sweep)emptySet() else (0 until minOf(16,peerHeads.size)).map { peerHeads[(nameTurn+it)%peerHeads.size].key }.toHashSet()
                if(peerHeads.isNotEmpty() && sweep)nameTurn=(nameTurn+16)%peerHeads.size
                var unknownAsked=0;var namesAsked=0
                // The first look asks only the names on its first screen (each name is a vault read of its own: ~70 of them were
                // most of its second on the emulator); the passes right after it ask the rest.
                // (A name the kept lines gave is on the screen already: asked again later, with the unknown ones.)
                val firstNames=if(firstLook)peerHeads.filter { it.peer !in namesToVerify }.take(16).mapTo(HashSet()) { it.key } else null
                val asking=LinkedHashSet<String>()
                for(h in peerHeads) if(firstNames?.contains(h.key) ?: (h.key in changedKeys || h.key in turn || names[h.peer]==null || h.peer in namesToVerify)) {
                    // Names not known yet: 32 a pass (472 at a first pass held the lane too).
                    if((names[h.peer]==null || h.peer in namesToVerify) && h.key !in changedKeys && h.key !in turn && ++unknownAsked>32)continue
                    namesToVerify.remove(h.peer);asking.add(h.peer!!) }
                // 2026-11-24 (emulator, 383 chats: the names from the kept lines checked 32 a pass, ~0.2 s of the shared lane each
                // pass for minutes): 32 names a read, not a read a name. A failed read leaves the names known as they were.
                for(chunk in asking.chunked(32)) {
                    val got=runCatching { source.names(chunk) }.getOrNull() ?: emptyMap()
                    for(p in chunk) { val n=got[p];if(n!=null || p !in names)names[p]=n }
                    namesAsked+=chunk.size;yieldTaps() }
                // And a group's latest author (UI audit 2026-11-01: «…: Ivan here» - a member who is no contact was never asked).
                // Only a name that came is kept: none (not yet, or a failed ask) stays «…» (review 2026-11-01).
                // The first look asks only its first screen's groups (16, newest first); the passes right after it ask the rest.
                val firstGroups=if(firstLook)heads.filter { it.group!=null }.sortedByDescending { it.ts }.take(16).mapTo(HashSet()) { it.key } else null
                for(h in heads) if(h.group!=null && (firstGroups==null || h.key in firstGroups)) lines[h.key]?.second?.last?.sender?.takeIf { it!=me && (h.key in changedKeys || names[it]==null) }?.let { s ->
                    runCatching { source.name(s) }.getOrNull()?.let { names[s]=it } }
                val tTails=clock()
                // Photos: the id each card or group document names; a changed one is read (8 a pass), a gone one dropped.
                // The direct chats' photo ids are read every 10 s, or at once when the chats changed - a
                // vault read every pass before; a failed read keeps the last ones and is tried again on the next pass.
                val peersNow=heads.mapNotNull { it.peer }.toSet();val readAt=android.os.SystemClock.elapsedRealtime()
                // A first look from the kept lines leaves the photo ids and the deleted accounts to the pass right after it
                // (each a vault read per chat): its rows are on the screen sooner, the photos come as they would anyway.
                if(!keptLook && (peersNow!=dmPhotoPeers || readAt-dmPhotoAt>=10_000)) {
                    val read=HashMap<String,String>();var whole=true
                    peersNow.chunked(100).forEach { c -> runCatching { source.photoIds(c) }.onSuccess { r -> r.forEach { (p,id) -> if(id!=null)read["dm:$p"]=id } }.onFailure { whole=false } }
                    if(whole) { dmPhotoIds=read;dmPhotoPeers=peersNow;dmPhotoAt=readAt }
                }
                val photoIds=HashMap<String,String>(dmPhotoIds)
                for(h in heads) h.view?.optJSONObject("photo")?.optString("id")?.takeIf { it.isNotEmpty() }?.let { photoIds[h.key]=it }
                avatars.keys.retainAll(photoIds.keys)
                // The photos are read in a step of their own after the list is drawn - the first
                // pass after a sign-in held the shared lane 1.3 s with them, the chat it was asked for waiting behind.
                val gone=if(keptLook)emptySet() else runCatching { source.deleted(heads.mapNotNull { it.peer }) }.getOrDefault(emptySet())
                val goneName=activity.getString(R.string.peer_deleted_name)
                val photosWanted=heads.filter { h -> h.peer !in gone && photoIds[h.key]?.let { avatars[h.key]?.first!=it }==true }
                val entries=heads.mapNotNull { h ->
                    val line=lines[h.key]?.second?.let { l -> deepUnread[h.key]?.takeIf { l.more }?.let { l.copy(unread=maxOf(l.unread,it.second)) } ?: l }
                    // A cleared chat with nothing newer is not shown (the page's nativeShown) - but A group cleared (an even mark; an odd
                    // one is its removal) stays, saying its history was cleared.
                    val clearedOnly=(cleared[h.key] ?: 0L)>0L && line?.last==null
                    if(clearedOnly && (h.peer!=null || (cleared[h.key] ?: 0L)%2L!=0L))return@mapNotNull null
                    if(h.view?.optBoolean("closed")==true && line?.last==null)return@mapNotNull null
                    // A direct chat with not one message (only a hidden group invitation came down it) is no row - it came empty.
                    if(h.peer!=null && line?.nothing==true && waiting[h.key]==null)return@mapNotNull null
                    // The order the messages came to this phone: a chat whose count grew moves up now - when what it shows
                    // changed (emulators 2026-11-19: a group invite comes down the inviter's direct line as a hidden row, and that
                    // chat jumped over newer ones each time). First placed at its shown last message's time, not a hidden row's.
                    val prev=arrived[h.key];val lastId=line?.last?.id;val fresh=lines[h.key]?.first==signature(h)
                    val queuedHere=waiting[h.key]
                    val placed=when { prev==null -> minOf(line?.last?.ts ?: h.ts,now+SKEW_MS)
                        fresh && h.count>prev.count && lastId!=prev.lastId -> maxOf(now,prev.order);else -> prev.order }
                    // Waiting on the server: placed at its newest waiting message's time.
                    val order=if(queuedHere!=null)maxOf(placed,minOf(queuedHere.last,now+SKEW_MS)) else placed
                    if(prev==null || fresh)arrived[h.key]=Arrival(h.count,order,lastId)
                    val title=if(h.peer!=null && h.peer in gone)goneName else if(h.peer!=null)names[h.peer] ?: queuedNow?.names?.get(h.peer)
                        ?: activity.getString(R.string.chats_name_loading) else groupTitle(h.view,me)
                    // Muted for good (-1) or until a time still ahead: the bell-off beside the time (chatlist.js .chat-mute-badge).
                    val muted=(mutedUntil[h.key] ?: 0L).let { it==-1L || it>now }
                    Entry(h.key,h.peer,h.group,title,line,h.ts,order,muted,if(h.peer in gone)null else avatars[h.key]?.second,cleared[h.key] ?: 0L,
                        // Who cleared is not known here (this account itself, on this phone or for everyone): a plain «История
                        // очищена» (2026-11-19: it said «…администратором» to the one who cleared it and to a member's own clear).
                        if(clearedOnly)activity.getString(R.string.chats_history_cleared_here)
                        else if(line?.last==null && queuedHere!=null)activity.getString(R.string.chats_waiting_messages,queuedHere.count)
                        else groupLine(h.view,me),pending=queuedHere?.count ?: 0,pendingAt=queuedHere?.last ?: 0L)
                }.let { listed ->
                    // «S.K.A.M — system» among the chats, at its last message's place, while it has one.
                    val sys=runCatching { SystemChat.current(source.systemChat(),now) }.getOrDefault(emptyList())
                    val last=sys.lastOrNull() ?: return@let listed
                    // A code arrives as a message does - unread until the chat is opened (never opened for one).
                    val unread=sys.count { (it.state==SystemChat.State.WAITING || it.state==SystemChat.State.THANKS || it.state==SystemChat.State.DELETE) && it.id !in NativeSystemChatScreen.seenIn(activity) }
                    listed+Entry(SystemChat.KEY,null,null,SystemChat.NAME,null,last.ts,last.ts,false,quiet=systemPreview(last),unread=unread)
                }.let { listed ->
                    // «S.K.A.M — official» among the chats at its newest post's time,
                    // unread until opened.
                    val state=runCatching { source.officialChannel() }.getOrNull() ?: return@let listed
                    val posts=runCatching { source.officialPosts() }.getOrNull().orEmpty()
                    val last=posts.lastOrNull() ?: return@let listed
                    val preview=last.title+": "+last.text
                    // Left: only the search finds it.
                    listed+Entry(OfficialChannel.KEY,null,null,OfficialChannel.NAME,null,last.ts,last.ts,false,officialPhoto,quiet=preview,
                        unread=OfficialChannel.unread(state,posts),searchOnly=state.left)
                }.sortedByDescending { it.order }
                val namesNow=HashMap(names);gone.forEach { namesNow[it]=goneName }
                // A slow pass of the list (every 2 s) says where its time went, as the chat's does.
                val tEnd=clock()
                if(tEnd-t0>=60)runCatching { android.util.Log.w("SKAM","timing: list pass "+(tEnd-t0)+" ms (heads "+(tHeads-t0)+
                    ", marks "+(tMarks-tHeads)+", tails "+(tTails-tMarks)+", photos and rows "+(tEnd-tTails)+", "+heads.size+" chats, "+
                    changed.size+" changed, "+fromVault.size+" kept"+(if(targeted)", "+(wanted?.size ?: 0)+" heads read" else ", whole read")+(if(full)", full" else if(forced)", forced" else if(journalKeys==null)", every line" else ", journal "+journalKeys.size)+
                    (if(covered)", under a chat" else "")+(if(yielded>0L)", taps "+yielded+" ms" else "")+")") }
                val unreadTotal=entries.sumOf { maxOf(0,it.line?.unread ?: it.unread)+it.pending }
                val lockable=runCatching { source.canLock() }.getOrDefault(false)
                if(photosWanted.isNotEmpty())source.run { loadPhotos(photosWanted.map { Triple(it.key,it.peer,it.group) },photoIds) }
                val took=clock()-t0
                // A chat with no line yet, or one that really
                // changed, is read on at once; a sweep's re-checks leave the lanes a pause between passes.
                val urgent=more && heads.any { stale(it) }
                // The journal this pass read is the one later passes count from (also while more lines wait: they re-read
                // every kept line otherwise - S23 2026-11-23, passes of 3-4 s).
                if(journal!=null) {
                    // The journal-named chats this pass did not take or fold wait for the next one.
                    val present=heads.mapTo(HashSet()) { it.key }
                    val done=changed.filterTo(HashSet()) { h -> h.key in fromVault || lines[h.key]?.first==signature(h) }.mapTo(HashSet()) { it.key }
                    carried.clear();wantedJournal.filterTo(carried) { it in present && it !in done }
                    linesSeen=journal
                }
                if(!more)fullPassAt=android.os.SystemClock.elapsedRealtime()
                main.post { reading=false;passEndedAt=android.os.SystemClock.elapsedRealtime();passTook=took
                    if(more && !closed.get()) main.postDelayed({ if(!closed.get())refresh() },if(urgent)30L else maxOf(1000L,took*2))
                    if(!closed.get()) { val first=all.isEmpty() || earlyRows;earlyRows=false;all=entries;namesShown=namesNow;rememberTitles(entries);lockShown=lockable;list.setLockShown(lockable);render();if(first)askFrames();runCatching { source.unread(unreadTotal) }
                    runCatching { source.unreadByChat(entries.associate { it.key to maxOf(0,it.line?.unread ?: it.unread)+it.pending }) } } }
            } catch(error:Throwable) {
                wholeReadAt=0L
                // Nothing read yet: the list says so instead of standing empty (UI audit 2026-10-21); the next pass tries again.
                main.post { reading=false;if(!source.alive())close() else if(all.isEmpty() && !closed.get())list.setRows(emptyList(),activity.getString(R.string.chats_load_failed)) }
            }
        }
        if(!accepted) { reading=false;close() }
    }
    /** The text thread: up to 8 photos read (only one actually read counts - review 2026-10-21: missing ones starved the
     * rest), then the rows shown get them. The next pass reads the others. */
    private fun loadPhotos(wanted:List<Triple<String,String?,Long?>>,ids:Map<String,String>) {
        if(closed.get())return
        val got=HashMap<String,android.graphics.Bitmap>();var loads=0
        for((key,peer,group) in wanted) {
            if(loads>=8)break
            val id=ids[key] ?: continue
            val bytes=runCatching { source.photo(peer,group) }.getOrNull() ?: continue
            loads++
            val bitmap=runCatching { ChatAvatar.decode(bytes,avatarSide) }.getOrNull() ?: continue
            avatars[key]=id to bitmap;got[key]=bitmap
        }
        if(got.isNotEmpty())avatarShot=avatars.mapValues { it.value.second }
        if(got.isNotEmpty())main.post { if(!closed.get()) { all=all.map { e -> got[e.key]?.let { e.copy(photo=it) } ?: e };render() } }
    }
    /** A group's line without a message (the page's nativeGroupLine): its members, or why this account no longer writes there. */
    private fun groupLine(view:JSONObject?,me:String):String {
        val members=view?.optJSONArray("members") ?: return ""
        val all=(0 until members.length()).map { members.optString(it) }
        return when {
            me !in all -> activity.getString(R.string.panel_not_member)
            view.optBoolean("closed") -> activity.getString(R.string.chats_group_closed)
            else -> activity.getString(R.string.chats_group)+" · "+activity.resources.getQuantityString(R.plurals.chats_members,all.size,all.size)
        }
    }
    /** The rows as the vault's kept lines last had them, drawn before any head is read
     * (the source's lane); the pass right after replaces them with what it reads. Only while the list shows nothing yet. */
    private fun earlyLook(now:Long) {
        val entries=kept.mapNotNull { (key,k) ->
            val peer=if(key.startsWith("dm:"))key.removePrefix("dm:") else null
            val group=if(key.startsWith("group:"))key.removePrefix("group:").toLongOrNull() else null
            if(peer==null && group==null)return@mapNotNull null
            val sig=k.signature.split(':');val ts=sig.getOrNull(1)?.toLongOrNull() ?: 0L;val cleared=sig.getOrNull(3)?.toLongOrNull() ?: 0L
            val line=k.line.let { l -> if(l.more && k.deep!=null)l.copy(unread=maxOf(l.unread,k.deep)) else l }
            // As the pass leaves them out: a cleared chat with nothing newer (a group's even mark stays), an empty direct one.
            val clearedOnly=cleared>0L && line.last==null
            if(clearedOnly && (peer!=null || cleared%2L!=0L))return@mapNotNull null
            if(peer!=null && line.nothing)return@mapNotNull null
            val title=if(peer!=null)k.name ?: activity.getString(R.string.chats_name_loading) else k.title ?: activity.getString(R.string.chats_group)
            Entry(key,peer,group,title,line,ts,minOf(line.last?.ts ?: ts,now+SKEW_MS),k.muted==-1L || k.muted>now,cleared=cleared,
                quiet=if(clearedOnly)activity.getString(R.string.chats_history_cleared_here) else "")
        }
        if(entries.isEmpty())return
        val namesNow=kept.entries.mapNotNull { (key,k) -> k.name?.takeIf { key.startsWith("dm:") }?.let { key.removePrefix("dm:") to it } }.toMap()
        main.post {
            if(closed.get() || all.isNotEmpty())return@post
            earlyRows=true;all=entries.sortedByDescending { it.order };namesShown=namesNow;rememberTitles(all);render();askFrames()
            com.skammessenger.StartTiming.mark("list from kept lines",again=true)
        }
    }
    /** A group's own name for the kept lines, or null (a title made of its members' names is made again when drawn). */
    private fun keptTitle(view:JSONObject?):String? = view?.optString("name")?.takeIf { view.has("name") && !view.isNull("name") && it.isNotBlank() }
    private fun groupTitle(view:JSONObject?,me:String):String {
        val name=view?.optString("name")?.takeIf { view.has("name") && !view.isNull("name") && it.isNotBlank() }
        if(name!=null)return name
        val members=view?.optJSONArray("members") ?: return activity.getString(R.string.chats_group)
        val people=(0 until members.length()).map { members.optString(it) }.filter { it!=me }.take(3).map { names[it] ?: "…" }
        return if(people.isEmpty())activity.getString(R.string.chats_group) else people.joinToString(", ")
    }

    // Main thread: each account's frame and chip as the page has them, asked with every refresh.
    private val frames:FrameLooks=FrameLooks(source.me,{ keys,done -> source.frames(keys,done) }) { if(!closed.get())render() }
    private fun askFrames()=frames.refresh(all.mapNotNull { it.peer })
    // ---- message search (the page's «Поиск чатов и сообщений» over this account's native history) ----
    private data class Hit(val key:String,val messageId:String,val ts:Long,val text:String,val at:Int,val length:Int)
    // The text thread only: each chat's rows read so far (read on from where the last search stopped; dropped on close).
    private val history=HashMap<String,Pair<Long,ArrayList<NativeRow>>>()
    private var hits:List<Hit> = emptyList();private var hitsFor=""
    /** QA 2026-11-26 (emulator, 394 chats: a word in a group said «Ничего не найдено» for seconds and was found only when every
     * chat was read): the query still being searched - «Ищем…» instead, and what was found so far shown after each slice. */
    private var searchingFor=""
    @Volatile private var searchSeq=0
    /** Rows a search reads in all (the text thread is shared with sends and refreshes): the newest chats come first. */
    private val SEARCH_ROWS=20_000
    private val searchTask=Runnable { search() }
    /** Every letter showed «Ничего не найдено», then
     * «Ищем…», then the messages. Now what is on screen stays until the letter's answer: the messages found before that still
     * hold the words (searchHits), the empty line kept, «Ищем…» only for a search that takes longer than SLOW_SEARCH_MS. */
    private var searchStarted=0L
    private val SLOW_SEARCH_MS=700L
    private val slowSearch=Runnable { if(!closed.get() && searchingFor.isNotEmpty() && searchingFor==query)render() }
    private var emptyShown=""
    /** The search was on screen at the last render: its rows come and go at once (setRows instant). */
    private var searchedLast=false
    /** Called by onSearch, which then renders. */
    private fun scheduleSearch() {
        main.removeCallbacks(searchTask);main.removeCallbacks(slowSearch);searchStarted=0L
        if(query.length<2) { searchSeq++;searchingFor="";dropHistory();hits=emptyList();hitsFor="";return }
        searchingFor=query;main.postDelayed(searchTask,300)
    }
    /** Finds [query] in every chat's messages (two letters at least, as the page): the newest 30, each with its place. */
    private fun search() {
        val q=query;val seq=++searchSeq;val chats=all.toList()
        if(q.length<2 || closed.get())return
        searchingFor=q;searchStarted=android.os.SystemClock.elapsedRealtime();main.postDelayed(slowSearch,SLOW_SEARCH_MS)
        searchFrom(q,seq,chats,0,ArrayList(),SEARCH_ROWS)
    }
    /** The messages to show for [query]: its own, or while it is searched those found before that hold it too. */
    private fun searchHits():List<Hit> = when {
        hitsFor.isEmpty() || query.length<2 -> emptyList()
        hitsFor==query -> hits
        else -> hits.mapNotNull { h -> h.text.indexOf(query,ignoreCase=true).takeIf { it>=0 }?.let { h.copy(at=it,length=query.length) } }
    }
    /** A chat's messages as the search reads them, folded once for the rows read so far. Dropped with [history]. */
    private class Said(val id:String,val ts:Long,val text:String)
    private val saidCache=HashMap<String,Pair<Int,List<Said>>>()
    /** The chats are searched SEARCH_SLICE_MS at a time, each slice at the back of the lane. */
    private fun searchFrom(q:String,seq:Int,chats:List<Entry>,from:Int,found:ArrayList<Hit>,budgetLeft:Int) {
        source.run {
            try {
                val texts=texts();var budget=budgetLeft;val sliceAt=android.os.SystemClock.elapsedRealtime()
                var at=from
                while(at<chats.size) {
                    val e=chats[at++]
                    if(seq!=searchSeq || closed.get())return@run
                    // 2026-11-19 (emulators: nothing was ever found): «S.K.A.M — system» and «S.K.A.M — official» are neither a
                    // person's chat nor a group's - their page read threw and took the whole search with it.
                    if(e.peer==null && e.group==null)continue
                    try {
                        var (next,rows)=history[e.key] ?: (0L to ArrayList())
                        var guard=0
                        while(guard++<200 && rows.size<budget) {
                            val page=source.page(e.peer,e.group,next,100)
                            val messages=page.optJSONArray("messages") ?: JSONArray()
                            for(i in 0 until messages.length())messages.optJSONObject(i)?.let { RowParse.row(it) }?.let { rows.add(it) }
                            val n=page.opt("nextSequence")
                            if(n is Number && n.toLong()>next) next=n.toLong() else { next+=messages.length().toLong();break }
                            if(messages.length()==0)break
                        }
                        history[e.key]=next to rows
                        budget-=rows.size
                        val said=saidCache[e.key]?.takeIf { it.first==rows.size }?.second ?: run {
                            val folded=if(e.peer!=null)NativeRowFold.fold(rows,texts,source.me) { p,k -> source.accepts(p,k) }
                                else NativeRowFold.fold(rows,texts,source.me,group=true,kept=runCatching { source.decisions(e.group!!) }.getOrDefault(emptyMap()))
                            folded.messages.mapNotNull { m -> if(m.notice || m.deleted)null else m.text?.let { Said(m.id,m.ts,it) } }
                                .also { saidCache[e.key]=rows.size to it } }
                        val hidden=runCatching { source.hidden(e.key) }.getOrDefault(emptySet())
                        for(m in said) {
                            if(m.ts<=e.cleared || m.id in hidden)continue
                            // In the text itself, ignoring case (a lowercased copy can be longer: «İ»).
                            val at=m.text.indexOf(q,ignoreCase=true)
                            if(at>=0)found.add(Hit(e.key,m.id,m.ts,m.text,at,q.length))
                        }
                    } catch(error:Throwable) {
                        // One chat that cannot be read is left out, the others are still searched (a lock ends it all).
                        if((error as? com.skammessenger.history.VaultException)?.code==com.skammessenger.history.VaultError.LOCKED)throw error
                        runCatching { android.util.Log.w("SKAM","search: a chat left out: "+error.javaClass.simpleName) }
                    }
                    if(budget<=0)break
                    if(at<chats.size && android.os.SystemClock.elapsedRealtime()-sliceAt>=SEARCH_SLICE_MS) {
                        // What was found so far is shown now; the next slice goes on behind it.
                        if(found.isNotEmpty()) { val soFar=found.sortedByDescending { it.ts }.take(30)
                            main.post { if(seq==searchSeq && !closed.get() && query==q) { hits=soFar;hitsFor=q;render() } } }
                        searchFrom(q,seq,chats,at,found,budget);return@run }
                }
                val top=found.sortedByDescending { it.ts }.take(30)
                main.post { if(seq==searchSeq && !closed.get() && query==q) { hits=top;hitsFor=q;searchingFor="";render() } }
            } catch(_:Throwable) { main.post { if(seq==searchSeq && searchingFor==q) { searchingFor="";if(!closed.get())render() } } }
        }
    }
    /** The read history goes (the text thread): no plain history is held while nothing is searched. */
    private fun dropHistory() { source.run { history.clear();saidCache.clear() } }
    /** Around the match, the match in the accent (the page's snippetHtml). */
    private fun snippet(h:Hit):CharSequence {
        val start=maxOf(0,h.at-24).coerceAtMost(h.text.length);val end=minOf(h.text.length,h.at+h.length+80).coerceAtLeast(start)
        val prefix=if(start>0)"…" else ""
        val body=prefix+h.text.substring(start,end).replace('\n',' ')
        val from=prefix.length+(h.at-start)
        return android.text.SpannableString(body).apply {
            if(from>=0 && from+h.length<=length) {
                setSpan(android.text.style.ForegroundColorSpan(ui.accent),from,from+h.length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD),from,from+h.length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }
    // The list's first look: shown with its first rows (or none), never empty for a moment before them. It does not wait
    // for the frames; they come as they come.
    private var revealed=false
    private var loading:View?=null
    private fun revealed():Boolean {
        // The loading picture fades as the start's mark does (UI audit 2026-11-01: it was cut away at once).
        if(!revealed) { revealed=true;list.visibility=View.VISIBLE;com.skammessenger.StartTiming.mark("list live",again=true)
            main.postDelayed({ if(!closed.get())FlameTile.prewarm(activity) },1500) // the chats' «Пламя» ready before the first one opens
            // Under the start's kept look it goes at once: that look fades into the list, never into this picture (review).
            // Under
            // the start's mark this picture (its own S at another moment of its stroke) goes at once - only the mark's broken-off
            // stroke fades, straight into the list.
            loading?.let { v -> if(Motion.enabled() && !StartSnapshot.showing && !StartSnapshot.brandUp)v.animate().alpha(0f).setDuration(220).withEndAction { cover.removeView(v) }.start() else cover.removeView(v) };loading=null }
        // The start's kept look goes once the live list is drawn; a chat tapped on it opens now (one of this list's).
        // Only while this list is in front with no chat open (review 2026-11-03: a tap kept through a slow start never replaces
        // a chat opened since); until it opens it counts as waiting (no reminder comes up between the tap and its chat).
        StartSnapshot.hide(live=true,under=cover)?.let { key -> if(!all.any { it.key==key })StartSnapshot.keepTap(key)
            else if(tabShown && NativeChatScreen.Open.count==0) { StartSnapshot.opening=true
                main.post { StartSnapshot.opening=false;if(!closed.get() && tabShown && NativeChatScreen.Open.count==0)open(key) } } }
        StartSnapshot.finishBrand()
        com.skammessenger.history.NativeCreatingCover.finishWhole() // A new account's one picture ends over its chats.
        return true
    }
    /** The system chat's last message for its row: never the code itself. */
    private fun systemPreview(m:SystemChat.Message)=activity.getString(when(m.state) {
        SystemChat.State.WAITING -> R.string.system_preview_code;SystemChat.State.DONE -> R.string.system_link_done
        SystemChat.State.REFUSED -> R.string.system_link_refused;SystemChat.State.ENDED -> R.string.system_link_ended
        SystemChat.State.THANKS -> R.string.system_frame_thanks;SystemChat.State.DELETE -> R.string.system_preview_delete
        SystemChat.State.DELETE_ENDED -> R.string.system_delete_ended })
    private var prewarmed=false
    private fun render() {
        revealed()
        if(!prewarmed && all.isNotEmpty()) { prewarmed=true;val keys=all.take(PREWARM).map { it.key };main.post { if(!closed.get())source.prewarm(keys) } }
        val zone=TimeZone.getDefault();val now=System.currentTimeMillis()
        val days=activity.resources.getStringArray(R.array.chats_weekdays).toList()
        val q=query.lowercase(Locale.getDefault())
        // An archived chat that is not muted comes back to the list with a new message,
        // as Telegram's; pinned chats first, in their order; the archive is a row of its own at the top.
        val o=org
        // Review 2026-11-24: not from the start's kept rows - a kept line from before mutes were kept says «not muted» of a muted
        // archived chat, which would leave the archive for good.
        val back=if(earlyRows)emptyList() else all.filter { e -> o.archived[e.key]?.let { at -> !e.muted && (e.line?.unread ?: e.unread)+e.pending>0 && maxOf(e.line?.last?.ts ?: e.ts,e.pendingAt)>at }==true }.map { it.key }
        for(k in back) if(autoUnarchived.add(k))source.organizeChat(k,"unarchive") { if(!closed.get())refresh() }
        val archived=o.archived.keys-back.toSet()
        val pinOrder=o.pinned.withIndex().associate { (i,k) -> k to i }
        val inView=if(q.isNotEmpty())all else if(archiveOpen)all.filter { it.key in archived } else all.filter { it.key !in archived && inFolder(it) }
        // The folders over the list: each with how many of its chats wait unread (not while searching or in the archive).
        val home=all.filter { it.key !in archived }
        list.setFolders(listOf(
            Triple("all",activity.getString(R.string.folder_all),0),
            Triple("dm",activity.getString(R.string.folder_dm),home.count { inFolder(it,"dm") && unreadOf(it) }),
            Triple("group",activity.getString(R.string.folder_groups),home.count { inFolder(it,"group") && unreadOf(it) }),
            Triple("unread",activity.getString(R.string.folder_unread),home.count { unreadOf(it) })),
            folder,q.isEmpty() && !archiveOpen && ChatFolders.on(activity)) { f -> pickFolder(f) }
        val ordered=if(q.isEmpty() && !archiveOpen)inView.sortedWith(compareBy<Entry> { pinOrder[it.key] ?: Int.MAX_VALUE }) else inView
        // «S.K.A.M - news» is found by «SKAM» as well; once left, only so.
        val listed=ordered.filter { e -> val news=e.key==OfficialChannel.KEY && OfficialChannel.matches(q)
            if(e.searchOnly)news else q.isEmpty() || news || e.title.lowercase(Locale.getDefault()).contains(q) }.map { e ->
            val last=e.line?.last
            val preview=if(last==null)(if(e.group!=null)e.quiet.ifEmpty { activity.getString(R.string.chats_group) } else e.quiet)
                else ChatSummary.preview(last,source.me,e.group!=null,activity.getString(R.string.chats_you_prefix),{ namesShown[it] ?: "…" },
                    { k -> activity.getString(when(k) { "photo","album" -> R.string.chats_photo;"voice" -> R.string.chats_voice_message;"gif" -> R.string.chats_gif;else -> R.string.chats_file }) },
                    activity.getString(R.string.chats_deleted)) { x -> ChatNades.label(activity,e.group,x) }
            val time=ChatTime.format(maxOf(last?.ts ?: e.ts,if(e.pending>0)minOf(e.pendingAt,now) else 0L),now,zone,activity.getString(R.string.chats_yesterday_short),days,clockOf(zone))
            val id=e.peer ?: e.key
            ChatRow(e.key,e.title,preview,time,(e.line?.unread ?: e.unread)+e.pending,e.line?.mentioned==true,last?.isCall==true && last.callOutcome=="missed" && last.callDirection=="in",
                e.title.trim().take(1).uppercase(),AvatarTone.colors(id),e.photo,frames.frame(e.peer?.takeIf { it!=source.me }),frames.admin(e.peer?.takeIf { it!=source.me }),frames.seed(id),muted=e.muted,
                selected=paneWidth>0 && e.key==markedKey,pinned=q.isEmpty() && !archiveOpen && e.key in pinOrder,quietBadge=e.muted,
                newest=maxOf(last?.ts ?: e.ts,e.pendingAt),checked=e.key in picked,
                thumb=last?.takeIf { !it.deleted && it.mediaKind!=null && it.mediaKind!="voice" }?.mediaThumb?.let { t -> listThumb(last.id,t) },
                thumbPlay=last?.mediaKind=="video" || last?.mediaKind=="gif")
        }
        lastRows=listed.associateBy { it.key }
        val archivedRows=if(q.isEmpty() && !archiveOpen && shownFolder()=="all")all.filter { it.key in archived } else emptyList()
        val rows=if(archivedRows.isEmpty())listed else listOf(ChatRow(ARCHIVE_KEY,activity.getString(R.string.chats_archive_title),
            archivedRows.sortedByDescending { it.order }.joinToString(", ") { it.title },"",archivedRows.sumOf { maxOf(0,it.line?.unread ?: it.unread)+it.pending },
            letter="",tone=ui.surface2 to ui.surface2,photo=archivePhoto,quietBadge=true))+listed
        // The messages found, under the chats (the page's search: «Сообщения»).
        val byKey=all.associateBy { it.key }
        val found=searchHits().mapNotNull { h -> byKey[h.key]?.let { e ->
            val id=e.peer ?: e.key
            ChatRow("hit:"+h.key+"|"+h.messageId,e.title,snippet(h),ChatTime.format(h.ts,now,zone,activity.getString(R.string.chats_yesterday_short),days,clockOf(zone)),
                letter=e.title.trim().take(1).uppercase(),tone=AvatarTone.colors(id),photo=e.photo,frame=frames.frame(e.peer?.takeIf { it!=source.me }),admin=frames.admin(e.peer?.takeIf { it!=source.me }),seed=frames.seed(id)) } }
        val shown=if(found.isEmpty())rows else rows+ChatRow("section:messages",activity.getString(R.string.chats_search_messages),"","",letter="",tone=0 to 0,section=true)+found
        val searching=activity.getString(R.string.chats_searching);val none=activity.getString(R.string.chats_nothing_found)
        val emptyText=if(all.isEmpty())activity.getString(R.string.chats_empty) else if(archiveOpen && shown.isEmpty())activity.getString(R.string.chats_archive_empty)
            else if(shown.isEmpty() && q.isEmpty() && shownFolder()!="all")activity.getString(R.string.folder_empty)
            // While this query is still searched: «Ищем…» once it is slow, else the line already there (nothing new to say yet).
            else if(shown.isEmpty() && q.isNotEmpty() && searchingFor==query)
                (if(searchStarted>0 && android.os.SystemClock.elapsedRealtime()-searchStarted>=SLOW_SEARCH_MS)searching
                    else emptyShown.takeIf { it==none || it==searching } ?: "")
            else if(shown.isEmpty())none else ""
        emptyShown=emptyText
        val instant=q.isNotEmpty() || searchedLast;searchedLast=q.isNotEmpty()
        list.setRows(shown,emptyText,if(all.isEmpty() && q.isEmpty())activity.getString(R.string.find_title) to { source.findPerson() } else null,instant)
        if(archiveOpen && archived.isEmpty() && q.isEmpty())main.post { openArchive(false) } // the last chat brought back: the list again
        if(q.isEmpty() && !archiveOpen && rows.isNotEmpty()) { val device=source.startLookDevice()
            if(device!=null)StartSnapshot.save(activity,source.me,device,rows) { task -> source.run(task) } else source.keepStartLook(rows) }
    }

    override fun close() {
        if(!closed.compareAndSet(false,true))return
        archiveBack.remove();pickBack.remove();searchBack.remove();ChatFolders.unlisten(foldersChanged)
        TwoPane.rootClosed()
        frames.closed=true;searchSeq++;main.removeCallbacks(searchTask);main.removeCallbacks(slowSearch)
        source.run { history.clear();saidCache.clear() }
        stopChange()
        val finish={ main.removeCallbacks(poll);stopWatch();activity.lifecycle.removeObserver(resumed);runCatching { cover.viewTreeObserver.removeOnWindowFocusChangeListener(backInApp) };stopInsets();(cover.parent as? ViewGroup)?.removeView(cover);onClosed() }
        if(Looper.myLooper()==Looper.getMainLooper())finish() else main.post { finish() }
    }
}
