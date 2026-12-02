package com.skammessenger.chats

import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** A person who may be invited: their account and the name this phone shows for them. */
internal data class Invitee(val account:String,val name:String)

/** What «Новая группа» reads and does (NativeTextPlugin); [people], [create] and [invite] run off Main ([run]). */
internal interface CreateGroupSource {
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    fun people():List<Invitee>
    /** The new group's number; the same [requestId] finds the same group again (a lost reply). Throws on a refusal. */
    fun create(requestId:String,name:String):Long
    fun invite(group:Long,account:String)
    /** Main: the group made - the page reads its groups again and the group's chat opens. */
    fun created(group:Long)
    /** Off Main: the person's kept photo, null without one. */
    fun photo(account:String):ByteArray? = null
}

/** «Новая группа» natively with its own logic (the page's
 * native-group-info.js openNativeCreateGroupModal): the name (60 at most, no quotes, backslash or control characters), the
 * people to invite (contacts and chats, searchable), «Создать»: one request per sheet - a retry repeats this exact attempt
 * (the same request, name and people), so the fields are fixed from the first tap; then each invitation. Main thread. */
internal class NativeCreateGroup private constructor(private val activity:ComponentActivity,private val source:CreateGroupSource,
                                                     private val onClosed:()->Unit):Closeable {
    companion object {
        fun show(activity:ComponentActivity,source:CreateGroupSource,onClosed:()->Unit)=NativeCreateGroup(activity,source,onClosed).also { it.mount() }
        private val FORBIDDEN=Regex("[\"\\\\\\u0000-\\u001f\\u007f-\\u009f]")
        private fun requestId():String { val b=ByteArray(16);java.security.SecureRandom().nextBytes(b)
            return android.util.Base64.encodeToString(b,android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP) }
    }
    private val ui=WalletUi(activity)
    private val main=Handler(Looper.getMainLooper())
    private val closed=AtomicBoolean(false)
    // A page of its own over the whole screen (not a sheet), «Создать» in its header - nothing rides up
    // with the keyboard; only the content above the keyboard scrolls.
    // A tap outside the field being typed in ends the typing (TypingEnds: the cursor went on blinking in the name).
    private val cover=object:FrameLayout(activity) {
        override fun dispatchTouchEvent(ev:android.view.MotionEvent):Boolean { TypingEnds.down(this,ev,sheet);return super.dispatchTouchEvent(ev) }
    }.apply { isSaveEnabled=false;setBackground(ui.background());isClickable=true }
    private val column=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
    private val sheet=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(16),ui.dp(4),ui.dp(16),ui.dp(24))
        isFocusable=true;isFocusableInTouchMode=true }
    private val name=EditText(activity).apply { isSaveEnabled=false;isSingleLine=true;filters=arrayOf(InputFilter.LengthFilter(60));ui.styleInput(this)
        imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        setOnEditorActionListener { _,a,_ -> if(a==android.view.inputmethod.EditorInfo.IME_ACTION_DONE) { TypingEnds.end(cover,sheet);true } else false } }
    private val count=ui.text("0/60",12f,secondary=true).apply { gravity=Gravity.END }
    private val error=ui.text("",13f).apply { accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE;setTextColor(ui.danger);visibility=View.GONE }
    private val list=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
    private val boxes=ArrayList<Pair<Invitee,CheckBox>>()
    private val create=ui.button(activity.getString(R.string.group_new_create)) { create() }
    private var busy=false
    private var requestId:String?=null
    @Volatile private var made:Long?=null
    private var draft:Pair<String,List<String>>?=null
    private var back:androidx.activity.OnBackPressedCallback?=null
    private var stopInsets:()->Unit={}

    private fun mount() {
        val head=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(8),ui.dp(6),ui.dp(12),ui.dp(6)) }
        head.addView(android.widget.ImageView(activity).apply { setImageDrawable(ui.icon("back"));setPadding(ui.dp(10),ui.dp(10),ui.dp(10),ui.dp(10))
            contentDescription=activity.getString(R.string.group_new_cancel);isClickable=true;setOnClickListener { if(!busy)close() } },
            LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)))
        head.addView(ui.text(activity.getString(R.string.group_new_title),20f,true).apply { setPadding(ui.dp(6),0,0,0) },LinearLayout.LayoutParams(0,-2,1f))
        create.apply { setTextColor(ui.accent);background=ui.pressable(18,android.graphics.Color.TRANSPARENT);minHeight=ui.dp(44)
            setPadding(ui.dp(14),0,ui.dp(14),0);isAllCaps=false }
        head.addView(create,LinearLayout.LayoutParams(-2,ui.dp(44)))
        column.addView(head,LinearLayout.LayoutParams(-1,-2))
        column.addView(CallSlot(activity),LinearLayout.LayoutParams(-1,-2))
        sheet.addView(ui.text(activity.getString(R.string.group_new_name),14f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(8),0,ui.dp(6)) })
        sheet.addView(name,LinearLayout.LayoutParams(-1,-2))
        sheet.addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;setPadding(ui.dp(4),ui.dp(4),ui.dp(4),0)
            addView(error,LinearLayout.LayoutParams(0,-2,1f));addView(count) })
        // «Пригласить» alone - the note under it («Люди появятся в группе сразу…») is gone.
        sheet.addView(ui.text(activity.getString(R.string.group_new_invite),13f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(14),0,ui.dp(8)) })
        sheet.addView(list,LinearLayout.LayoutParams(-1,-2))
        val scroll=ScrollView(activity).apply { isFillViewport=true;isVerticalScrollBarEnabled=false;addView(sheet) }
        column.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        cover.addView(column,FrameLayout.LayoutParams(-1,-1))
        cover.translationZ=Motion.OVER_TABS;activity.addContentView(cover,FrameLayout.LayoutParams(-1,-1))
        TwoPane.keepRight(activity,cover) { if(!busy)close() } // never while the group is being made; A wide window: right of the left column.
        stopInsets=ChatInsets.keep(cover,column,bottom=true)
        Motion.pushIn(cover)
        name.addTextChangedListener(object:TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
            override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
            override fun afterTextChanged(s:Editable?) { count.text="${s?.length ?: 0}/60";error.visibility=View.GONE }
        })
        back=object:androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed() { if(!busy)close() } }.also { activity.onBackPressedDispatcher.addCallback(activity,it) }
        list.addView(ui.text(activity.getString(R.string.group_new_loading),14f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(8),0,0) })
        source.run(Runnable {
            val people=runCatching { source.people() }
            main.post {
                if(closed.get())return@post
                people.onSuccess { showPeople(it) }.onFailure {
                    list.removeAllViews();list.addView(ui.text(activity.getString(R.string.group_new_people_failed),14f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(8),0,0) }) }
            }
        })
        stopWatch=ScreenWatch.add(watch)
    }
    /** On ScreenWatch's beat (TECH-AUDIT-2026-11-24: one timer for every screen, slower with SKAM behind). */
    private var stopWatch:()->Unit={}
    private val watch=object:Runnable { override fun run() { if(closed.get())return;if(!source.alive()) { close();return } } }
    private fun showPeople(people:List<Invitee>) {
        list.removeAllViews();boxes.clear()
        if(people.isEmpty()) { list.addView(ui.text(activity.getString(R.string.group_new_nobody),14f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(8),0,0) });return }
        val rows=ArrayList<Pair<String,View>>()
        if(people.size>6) {
            val search=EditText(activity).apply { isSaveEnabled=false;isSingleLine=true;hint=activity.getString(R.string.group_new_search);ui.styleInput(this) }
            search.addTextChangedListener(object:TextWatcher {
                override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
                override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
                override fun afterTextChanged(s:Editable?) { val q=s?.toString()?.trim()?.lowercase().orEmpty();for((n,v) in rows)v.visibility=if(q.isEmpty() || n.contains(q))View.VISIBLE else View.GONE }
            })
            list.addView(search,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=ui.dp(8) })
        }
        for(p in people) {
            val box=CheckBox(activity).apply { ui.styleChoice(this);isSaveEnabled=false }
            val row=LinearLayout(activity).apply {
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(4),ui.dp(6),ui.dp(4),ui.dp(6));isClickable=true
                setOnClickListener { if(box.isEnabled)box.isChecked=!box.isChecked }
                addView(ChatAvatarView(activity,ui.titleFont).apply { val letter=p.name.trim().take(1).uppercase();set(letter,AvatarTone.colors(p.account),null)
                    faces.add(Triple(p.account,letter,this)) },LinearLayout.LayoutParams(ui.dp(40),ui.dp(40)))
                addView(ui.text(p.name,16f).apply { maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END;setPadding(ui.dp(12),0,0,0) },LinearLayout.LayoutParams(0,-2,1f))
                addView(box)
            }
            boxes.add(p to box);rows.add(p.name.lowercase() to row);list.addView(row)
        }
        // The kept photos, one after another on one worker (never a thread per person).
        val wanted=faces.toList()
        source.run(Runnable {
            for((account,letter,face) in wanted) {
                if(closed.get())return@Runnable
                val b=runCatching { source.photo(account) }.getOrNull()
                val bmp=try { ChatAvatar.decode(b,ui.dp(40)) } finally { b?.fill(0) }
                if(bmp!=null)main.post { if(!closed.get())face.set(letter,AvatarTone.colors(account),bmp) }
            }
        })
    }
    private val faces=ArrayList<Triple<String,String,ChatAvatarView>>()
    private fun fail(id:Int) { error.text=activity.getString(id);error.visibility=View.VISIBLE;name.requestFocus() }
    private fun pinned(on:Boolean) { name.isEnabled=!on;for((_,b) in boxes)b.isEnabled=!on }
    private fun create() {
        if(closed.get() || busy)return
        val typed=name.text?.toString()?.trim { (it.isWhitespace() && it !in '\u001c'..'\u001f') || it=='\ufeff' }.orEmpty()
        if(draft==null) {
            if(typed.isEmpty())return fail(R.string.group_new_name_empty)
            if(typed.length>60)return fail(R.string.group_new_name_long)
            if(FORBIDDEN.containsMatchIn(typed))return fail(R.string.group_new_name_bad)
            draft=typed to boxes.filter { it.second.isChecked }.map { it.first.account }
        }
        val (groupName,chosen)=draft!!
        pinned(true);busy=true;create.isEnabled=false
        // Said while it works (UI audit 2026-10-21).
        create.text=activity.getString(R.string.group_new_creating);create.announceForAccessibility(create.text)
        val id=requestId ?: requestId().also { requestId=it }
        val names=boxes.associate { it.first.account to it.first.name }
        val started=source.run(Runnable {
            val group=made ?: runCatching { source.create(id,groupName) }.getOrElse { e ->
                main.post { if(!closed.get())refused(e) };return@Runnable }
            made=group
            // Who did not get one is named; the log keeps only
            // the kind of refusal, never the account.
            val missed=ArrayList<String>()
            for(peer in chosen) { if(closed.get())return@Runnable
                runCatching { source.invite(group,peer) }.onFailure { e -> missed.add(peer)
                    android.util.Log.w("SkamGroupInvite","invite failed: "+((e as? com.skammessenger.history.VaultException)?.code ?: e.javaClass.simpleName)) } }
            val failed=missed.size
            main.post {
                if(closed.get())return@post
                busy=false
                val words=when {
                    failed>0 && failed==chosen.size -> activity.getString(R.string.group_new_invites_failed)
                    failed>0 -> activity.getString(R.string.group_new_invites_some,missed.joinToString(", ") { names[it]?.ifEmpty { null } ?: (it.take(8)+"…") })
                    chosen.isNotEmpty() -> activity.getString(R.string.group_new_invites_sent)
                    else -> ""
                }
                if(words.isNotEmpty())com.skammessenger.chats.AppNotice.show(activity,words,long=true)
                close();source.created(group)
            }
        })
        if(!started) { busy=false;create.isEnabled=true;create.text=activity.getString(R.string.group_new_create);pinned(false) }
    }
    private fun refused(e:Throwable) {
        busy=false;create.isEnabled=true;create.text=activity.getString(R.string.group_new_create)
        val invalid=(e as? com.skammessenger.history.VaultException)?.code==com.skammessenger.history.VaultError.INVALID
        com.skammessenger.chats.AppNotice.show(activity,activity.getString(if(invalid)R.string.group_new_name_refused else R.string.group_new_failed),long=true)
        // A refused name created nothing: the person may change it and start a new attempt.
        if(invalid) { draft=null;requestId=null;pinned(false);create.text=activity.getString(R.string.group_new_create) }
        else create.text=activity.getString(R.string.group_new_retry)
    }
    fun raise() { if(!closed.get())cover.bringToFront() }
    override fun close() {
        if(!closed.compareAndSet(false,true))return
        stopWatch();back?.remove();back=null;runCatching { stopInsets() }
        runCatching { activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(name.windowToken,0) }
        Motion.pushOut(cover) { (cover.parent as? ViewGroup)?.removeView(cover) }
        onClosed()
    }
}
