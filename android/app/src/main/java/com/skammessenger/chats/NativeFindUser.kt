package com.skammessenger.chats

import android.content.ClipData
import android.content.ClipboardManager
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** A person found: their account, the name and @handle to show, whether they are this account's contact already. */
internal data class FoundUser(val account:String,val name:String,val handle:String,val added:Boolean,val revision:Long)

/** What «Найти пользователя» reads and does (NativeTextPlugin). [find] runs off Main and answers the person or throws a
 * FindRefusal with the words to show; [add] adds the contact (the permission exchange) and answers its stage. */
internal interface FindUserSource {
    val me:String
    fun alive():Boolean
    fun find(input:String):FoundUser
    fun add(user:FoundUser):String
    /** Main: the native chat with [account]. */
    fun write(account:String)
    /** Main: this account's own @handle ("" without one), for «Как вас найти». */
    fun ownHandle(done:(String)->Unit)
    /** This account's short SKAM ID ("" until the server gave one). */
    fun ownShortId():String = ""
    fun run(task:Runnable):Boolean
    /** Off Main: the person's kept photo, null without one. */
    fun photo(account:String):ByteArray? = null
    /** Main: [input] is a group's invite link - its «Вступить в группу?» opens (true); else false. */
    fun groupLink(input:String):Boolean = false
    /** Whether [scan] can open the camera (the screen shows its QR button then). */
    val canScan:Boolean get()=false
    /** Main: the camera reading a QR code (its permission asked first); [done] has the code's text, or null when it closed
     * without one. The returned handle closes the camera (null: it could not open). */
    fun scan(done:(String?)->Unit):Closeable? = null
}
internal class FindRefusal(message:String):Exception(message)

/** «Найти пользователя» natively, with its own logic (the page's
 * contacts.js openAddContactModal): a nickname is looked up as it is typed (exact match only, from 5 characters), an ID by
 * «Найти»; the person found is written to or added; below, how others find this account. Main thread. */
internal class NativeFindUser private constructor(private val activity:ComponentActivity,private val source:FindUserSource,
                                                  private val onClosed:()->Unit):Closeable {
    companion object {
        fun show(activity:ComponentActivity,source:FindUserSource,onClosed:()->Unit)=NativeFindUser(activity,source,onClosed).also { it.mount() }
        private val HANDLE=Regex("^[A-Za-z0-9_]{5,32}$")
        /** A nickname as typed (with or without @ or #, any letter case), or null - as contacts.js contactHandle. */
        fun handleOf(input:String):String? = input.trim().removePrefix("@").removePrefix("#").takeIf { HANDLE.matches(it) }?.lowercase()
        const val LINK="https://app.skammessenger.com/u/#"
        private val GROUP_LINK=Regex("^https://[a-z0-9.-]{1,253}(?::[0-9]{1,5})?/g/?#[A-Za-z0-9_-]{43}$")
        /** A scanned QR code as the field takes it: a SKAM profile link (ProfileQr, /u/#nick
         * or /u/#K7M2QX) gives the nickname or the short SKAM ID, a group's invite link stays whole; anything else null. */
        fun scanned(text:String):String? {
            val t=text.trim()
            if(t.startsWith(LINK))return t.removePrefix(LINK).trim().removePrefix("@").takeIf { HANDLE.matches(it) }
            return t.takeIf { GROUP_LINK.matches(it) }
        }
    }
    private val ui=WalletUi(activity)
    private val main=Handler(Looper.getMainLooper())
    private val closed=AtomicBoolean(false)
    private var revision=0
    private val cover=FrameLayout(activity).apply { isSaveEnabled=false;setBackground(ui.background());isClickable=true }
    private val body=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(40)) }
    private val field=EditText(activity).apply {
        isSaveEnabled=false;isSingleLine=true;hint=activity.getString(R.string.find_hint)
        inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        imeOptions=EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN;ui.styleInput(this)
        setOnEditorActionListener { _,a,_ -> if(a==EditorInfo.IME_ACTION_SEARCH) { find();true } else false }
    }
    private val status=ui.text("",14f,secondary=true).apply { accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE;setPadding(ui.dp(4),ui.dp(10),ui.dp(4),ui.dp(6)) }
    private val result=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
    private val go=ui.button(activity.getString(R.string.find_go)) { find() }
    private val typing=Runnable { find() }
    private var back:androidx.activity.OnBackPressedCallback?=null
    private var stopInsets:()->Unit={}
    /** The camera reading a QR code, while it is open. */
    private var scanning:Closeable?=null

    private fun mount() {
        val head=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(4),ui.dp(8),ui.dp(16),ui.dp(8)) }
        head.addView(ui.iconButton("back",activity.getString(R.string.find_back)) { close() },LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
        head.addView(ui.text(activity.getString(R.string.find_title),19f,true).apply { setPadding(ui.dp(8),0,0,0) },LinearLayout.LayoutParams(0,-2,1f))
        // The camera on another phone's
        // «Мой QR-код» finds that person at once.
        if(source.canScan)head.addView(ImageView(activity).apply {
            setImageDrawable(androidx.appcompat.content.res.AppCompatResources.getDrawable(activity,R.drawable.skam_ic_scan)?.mutate()?.apply { setTint(ui.ink) })
            setPadding(ui.dp(12),ui.dp(12),ui.dp(12),ui.dp(12));contentDescription=activity.getString(R.string.find_scan)
            background=ui.pressable(24,Color.TRANSPARENT);isClickable=true;setOnClickListener { scan() }
        },LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
        body.addView(ui.text(activity.getString(R.string.find_label),14f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(8),0,ui.dp(6)) })
        body.addView(field,LinearLayout.LayoutParams(-1,-2))
        // No note under the field («Нік пишіть як є — без @…») and no «Як вас знайти» panel below - the
        // field's own «Наприклад, …» says it; the own QR and link are on «Аккаунт».
        body.addView(status);body.addView(result)
        body.addView(go,LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(6) })
        val column=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;addView(head);addView(CallSlot(activity),LinearLayout.LayoutParams(-1,-2))
            addView(ScrollView(activity).apply { isFillViewport=true;isVerticalScrollBarEnabled=false;addView(body) },LinearLayout.LayoutParams(-1,0,1f)) }
        cover.addView(column,FrameLayout.LayoutParams(-1,-1))
        cover.translationZ=Motion.OVER_TABS;activity.addContentView(cover,FrameLayout.LayoutParams(-1,-1))
        TwoPane.keepRight(activity,cover) { close() } // A wide window: right of the left column.
        Motion.pushIn(cover)
        stopInsets=ChatInsets.keep(cover,column,bottom=true)
        field.addTextChangedListener(object:TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
            override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
            override fun afterTextChanged(s:Editable?) {
                revision++;result.removeAllViews();status.text="";go.visibility=View.VISIBLE;go.isEnabled=true;go.text=activity.getString(R.string.find_go)
                main.removeCallbacks(typing)
                if(handleOf(s?.toString().orEmpty())!=null)main.postDelayed(typing,450) // A nickname is looked up as typed.
            }
        })
        field.requestFocus()
        back=object:androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed()=close() }.also { activity.onBackPressedDispatcher.addCallback(activity,it) }
        stopWatch=ScreenWatch.add(watch)
    }
    /** On ScreenWatch's beat (TECH-AUDIT-2026-11-24: one timer for every screen, slower with SKAM behind). */
    private var stopWatch:()->Unit={}
    private val watch=object:Runnable { override fun run() { if(closed.get())return;if(!source.alive()) { close();return } } }
    /** Main: the camera; a SKAM profile's (or a group's) QR code read is typed in and looked up (prefill). */
    private fun scan() {
        if(closed.get() || scanning!=null || !source.alive())return
        runCatching { activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(field.windowToken,0) }
        var ended=false
        val handle=source.scan { text ->
            ended=true;scanning=null
            if(closed.get())return@scan
            text?.let { scanned(it) }?.let { prefill(it) }
        }
        if(!ended)scanning=handle
    }
    /** Main: [text] typed in and looked up at once (a /u/# profile link opened the app). */
    fun prefill(text:String) { if(closed.get())return;field.setText(text.take(64));field.setSelection(field.text?.length ?: 0);find() }
    private fun find() {
        main.removeCallbacks(typing)
        if(closed.get() || !go.isEnabled)return
        val input=field.text?.toString()?.trim().orEmpty()
        if(input.isEmpty()) { status.text=activity.getString(R.string.find_empty);return }
        // A pasted invite link: the group, not a person.
        if(source.groupLink(input)) { close();return }
        val token=++revision
        go.isEnabled=false;go.text=activity.getString(R.string.find_searching);result.removeAllViews();status.text=""
        val accepted=source.run(Runnable {
            val outcome=runCatching { source.find(input) }
            main.post {
                if(closed.get() || token!=revision)return@post
                go.isEnabled=true;go.text=activity.getString(R.string.find_go)
                outcome.onSuccess { show(it,token) }.onFailure { status.text=(it as? FindRefusal)?.message ?: activity.getString(R.string.find_failed) }
            }
        })
        if(!accepted) { go.isEnabled=true;go.text=activity.getString(R.string.find_go);status.text=activity.getString(R.string.find_failed) }
    }
    private fun show(user:FoundUser,token:Int) {
        result.removeAllViews()
        val title=user.name.ifEmpty { if(user.handle.isNotEmpty())"@"+user.handle else user.account.take(8)+"…" }
        val row=LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;background=ui.pressable(18,ui.surface)
            setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12));isClickable=true;setOnClickListener { write(user,token) }
            addView(ChatAvatarView(activity,ui.titleFont).apply { val letter=title.trim().take(1).uppercase();set(letter,AvatarTone.colors(user.account),null)
                val face=this;source.run(Runnable { val b=runCatching { source.photo(user.account) }.getOrNull()
                    val bmp=try { ChatAvatar.decode(b,ui.dp(46)) } finally { b?.fill(0) }
                    if(bmp!=null)main.post { if(!closed.get() && token==revision)face.set(letter,AvatarTone.colors(user.account),bmp) } }) },LinearLayout.LayoutParams(ui.dp(46),ui.dp(46)))
            addView(LinearLayout(activity).apply {
                orientation=LinearLayout.VERTICAL;setPadding(ui.dp(12),0,0,0)
                addView(ui.text(title,16f,true).apply { maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END })
                if(user.handle.isNotEmpty() && user.name.isNotEmpty())addView(ui.text("@"+user.handle,13f,secondary=true))
            },LinearLayout.LayoutParams(0,-2,1f))
        }
        result.addView(row,LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8) })
        // After a match the next steps are the main buttons, not «Найти» (the page's UI audit S6-03).
        result.addView(ui.button(activity.getString(R.string.find_write)) { write(user,token) },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(10) })
        if(!user.added) {
            var add:android.widget.Button?=null
            add=ui.button(activity.getString(R.string.find_add)) { add(user,token,add!!) }
            result.addView(add,LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8) })
        }
        go.visibility=View.GONE
    }
    private fun write(user:FoundUser,token:Int) { if(closed.get() || token!=revision || !source.alive())return;close();source.write(user.account) }
    private fun add(user:FoundUser,token:Int,button:android.widget.Button) {
        if(closed.get() || token!=revision || !button.isEnabled)return
        button.isEnabled=false
        val accepted=source.run(Runnable {
            val stage=runCatching { source.add(user) }
            main.post {
                if(closed.get() || token!=revision)return@post
                when(stage.getOrNull()) {
                    "applied" -> { button.text=activity.getString(R.string.find_in_contacts);com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.find_added)) }
                    "pending" -> { button.text=activity.getString(R.string.find_pending) }
                    "conflict" -> { button.isEnabled=true;com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.find_conflict),long=true) }
                    else -> { button.isEnabled=true;com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.find_add_failed),long=true) }
                }
            }
        })
        if(!accepted)button.isEnabled=true
    }
    fun raise() { if(!closed.get())cover.bringToFront() }
    override fun close() {
        if(!closed.compareAndSet(false,true))return
        main.removeCallbacks(typing);stopWatch();back?.remove();back=null;runCatching { stopInsets() }
        scanning?.let { s -> scanning=null;runCatching { s.close() } }
        runCatching { (activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java))?.hideSoftInputFromWindow(field.windowToken,0) }
        field.text?.clear()
        Motion.pushOut(cover) { (cover.parent as? ViewGroup)?.removeView(cover) }
        onClosed()
    }
}
