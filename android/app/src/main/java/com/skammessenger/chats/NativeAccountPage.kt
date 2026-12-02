package com.skammessenger.chats

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import org.json.JSONObject
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** What the native account page reads and does (NativeTextPlugin). The page keeps the logic for now: its rename, its handle
 * check and save, its photo change and «Кто видит фото» answer these taps. */
internal interface AccountPageSource {
    val me:String
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    /** Text thread: this account's kept photo, or null. */
    fun photo():ByteArray?
    /** Main: {name, handle, handleStatus: free|taken|"", handleHint, handleBad} from the page. */
    fun facts(done:(JSONObject?)->Unit)
    /** Main: one of the page's own actions - back, frames, photo, access, rename {name}, handle {value}, handleSave {value}. */
    fun action(kind:String,data:JSONObject)
    /** Main: this account's own frame (ChatListSource.frames). */
    fun frames(keys:List<String>,done:(JSONObject?)->Unit)
    /** 2026-10-21 (no page puppeteering): whether [handle] is someone's (null: not known now). Answered on Main. */
    fun handleTaken(handle:String,done:(Boolean?)->Unit)
    /** The new name saved on the server and told to the page: null, or the refusal's words. Answered on Main. */
    fun rename(name:String,done:(String?)->Unit)
    /** The new @handle ("" removes it): the handle the server keeps, or the refusal's words. Answered on Main. */
    fun saveHandle(handle:String,done:(Result<String>)->Unit)
}

/** «Аккаунт» natively - the page's renderProfileView: the 88 avatar in this account's
 * frame over its soft background (a tap opens «Фото и рамка»), «Изменить фото», «Кто видит фото», the name with its «Сохранить»,
 * the @handle checked as it is typed with its own «Сохранить», and the S.K.A.M ID (shown on the eye, copied). Main thread. */
internal class NativeAccountPage private constructor(private val activity:ComponentActivity,private val source:AccountPageSource,
                                                     bottomRatio:Float,private val onClosed:()->Unit):Closeable {
    companion object {
        /** The account page's avatar and its halo's height. */
        const val AVATAR=220f
        const val BACKDROP=620f
        /** A new @handle: 5 to 12 latin letters and digits. */
        const val HANDLE_MAX=12
        fun show(activity:ComponentActivity,source:AccountPageSource,bottomRatio:Float,onClosed:()->Unit)=
            NativeAccountPage(activity,source,bottomRatio,onClosed).also { it.mount() }
    }
    private val ui=WalletUi(activity)
    private val main=Handler(Looper.getMainLooper())
    private val closed=AtomicBoolean(false)
    fun onTop()=!closed.get() && cover.visibility==View.VISIBLE
    private var stopInsets:()->Unit={}
    private var bottom=bottomRatio.coerceIn(0f,.4f)
    /** The page's tab-bar band in pixels: the content runs on under the native glass bar. */
    private var band=0
    private fun css(v:Float)=NativeChatListView.css(activity,v)
    private fun icss(v:Float)=css(v).toInt()
    /** A tap outside the field being typed in ends the
     * typing - the cursor and the keyboard go (the page's body takes the focus). */
    private val cover=object:android.widget.FrameLayout(activity) {
        override fun dispatchTouchEvent(ev:android.view.MotionEvent):Boolean { TypingEnds.down(this,ev,body);return super.dispatchTouchEvent(ev) }
    }.apply { isSaveEnabled=false;setBackground(ui.background());clipToPadding=false }
    private val backdrop=FrameBackdrop(activity)
    private val body=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(icss(16f),0,icss(16f),icss(24f));clipChildren=false;clipToPadding=false
        isFocusable=true;isFocusableInTouchMode=true } // takes the focus from a field when the typing ends (no other field then)
    private val scroll=ScrollView(activity).apply { isFillViewport=true;isVerticalScrollBarEnabled=false;clipChildren=false }
    private val avatar=ChatAvatarView(activity,ui.titleFont)
    private val name=EditText(activity)
    private val handle=EditText(activity);private val handleStatus=ImageView(activity);private val handleHint=TextView(activity);private val handleSave=TextView(activity)
    private val idValue=TextView(activity);private var idShown=false
    /** The short SKAM ID (K7M2QX) on its row, its link copied and shown as a QR code. */
    private val codeValue=TextView(activity);private var qrSheet:android.app.Dialog?=null
    private fun shortId()=facts?.optString("shortId").orEmpty()
    private fun link()=ProfileLink.of(shortId(),facts?.optString("handle"))
    private var facts:JSONObject?=null;private var photoRead=false;private var photo:android.graphics.Bitmap?=null
    private var typingHandle=false
    // TECH-AUDIT-2026-11-24 A: the lock is watched on ScreenWatch's beat; the facts are read every 2 s (every 500 ms before) -
    // the page's own saves write them at once (rename, handle), a photo kept comes by ProfilePhotoSignal.
    private val poll=object:Runnable { override fun run() {
        if(closed.get())return
        if(cover.visibility==View.VISIBLE) { source.facts { f -> if(!closed.get() && f!=null) { facts=f;apply() } }
            // The own frame is read again every 2 s
            // while the page is on screen - a frame bought or chosen on its sheet shows at once (FrameLooks redraws on a change).
            frames.refresh(listOf(source.me)) }
        main.postDelayed(this,2000) } }
    private var stopWatch:()->Unit={}
    private val watch=Runnable { if(!closed.get() && !source.alive())close() }
    private val frames:FrameLooks=FrameLooks(source.me,{ keys,done -> source.frames(keys,done) }) { if(!closed.get())apply() }

    private fun pill(text:String,primary:Boolean,click:()->Unit)=TextView(activity).apply {
        this.text=text;typeface=ui.titleFont;setTextSize(TypedValue.COMPLEX_UNIT_SP,16f*NativeChatListView.SCALE);gravity=Gravity.CENTER
        setTextColor(if(primary)NativeChatListView.ACCENT_INK else ui.ink);setPadding(icss(20f),icss(10f),icss(20f),icss(10f))
        background=GradientDrawable().apply { setColor(if(primary)ui.accent else ui.surface2);cornerRadius=css(22f) }
        isClickable=true;setOnClickListener { if(!closed.get())click() }
    }
    private fun label(text:String)=ui.text(text,13f,secondary=true).apply { setPadding(icss(4f),icss(16f),0,icss(6f)) }
    private fun headIcon(icon:Int,label:Int,click:()->Unit)=ImageView(activity).apply {
        setImageDrawable(androidx.appcompat.content.res.AppCompatResources.getDrawable(activity,icon)?.mutate()?.apply { setTint(ui.ink) })
        setPadding(icss(10f),icss(10f),icss(10f),icss(10f));contentDescription=activity.getString(label);isClickable=true
        setOnClickListener { if(!closed.get())click() } }
    /** The profile's QR code (ProfileQr): scanned by another phone, it opens this account to add. */
    private fun showQr() {
        val l=link() ?: return com.skammessenger.chats.AppNotice.show(activity,R.string.find_no_handle)
        if(qrSheet?.isShowing==true)return
        qrSheet=ProfileQr.show(activity,l,if(shortId().isNotEmpty())"S.K.A.M ID: ${shortId()}" else "@"+facts?.optString("handle"))
    }
    /** The profile's link through the phone's own share sheet (any messenger). */
    private fun shareLink() {
        val l=link() ?: return com.skammessenger.chats.AppNotice.show(activity,R.string.find_no_handle)
        val send=android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT,l)
        runCatching { activity.startActivity(android.content.Intent.createChooser(send,activity.getString(R.string.photo_menu_share))) }
    }
    /** The typing ends: no cursor, no keyboard (the body takes the focus from the field). */
    private fun endTyping()=TypingEnds.end(cover,body)
    /** The @handle saved without a «Сохранить» when the field is left (an emptied one too: the handle goes). Nothing while it
     * is too short, taken or the saved one; still being checked, its check saves it. */
    private fun autoSave() {
        val v=handle.text.toString();val f=facts ?: return
        if(v==f.optString("handle") || (v.isNotEmpty() && (v.length<5 || handleState=="taken")))return
        if(v.isNotEmpty() && handleState!="free")return
        saveHandle()
    }
    private fun field(e:EditText,hint:String,max:Int) {
        ui.styleInput(e);e.isSaveEnabled=false;e.hint=hint;e.filters=arrayOf(InputFilter.LengthFilter(max));e.setSingleLine(true)
        e.background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=css(14f) };e.setPadding(icss(14f),icss(12f),icss(14f),icss(12f))
    }

    private fun mount() {
        // The header: back and «Аккаунт».
        body.addView(LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
            addView(ImageView(activity).apply { setImageDrawable(ui.icon("back"));setPadding(icss(10f),icss(10f),icss(10f),icss(10f))
                contentDescription=activity.getString(R.string.account_back);isClickable=true;setOnClickListener { source.action("back",JSONObject()) } },
                LinearLayout.LayoutParams(icss(44f),icss(44f)))
            addView(ui.text(activity.getString(R.string.account_title),20f,bold=true),LinearLayout.LayoutParams(0,-2,1f))
            // Beside «⋮» the profile's QR code (scanned, it adds this account to contacts) and its link shared
            // through any app (it was the S.K.A.M ID row's QR).
            addView(headIcon(R.drawable.skam_ic_qr,R.string.find_qr) { showQr() },LinearLayout.LayoutParams(icss(44f),icss(44f)))
            addView(headIcon(R.drawable.skam_ic_share,R.string.photo_menu_share) { shareLink() },LinearLayout.LayoutParams(icss(44f),icss(44f)))
            // Everything about the photo in one «⋮» - change it, remove it, its frame.
            addView(ImageView(activity).apply { setImageDrawable(androidx.appcompat.content.res.AppCompatResources.getDrawable(activity,R.drawable.space_ic_dots)
                ?.mutate()?.apply { setTint(ui.ink) });setPadding(icss(10f),icss(10f),icss(10f),icss(10f))
                contentDescription=activity.getString(R.string.contact_more);isClickable=true;setOnClickListener { v -> photoMenu(v) } },
                LinearLayout.LayoutParams(icss(44f),icss(44f)))
        },LinearLayout.LayoutParams(-1,icss(56f)))
        body.addView(CallSlot(activity),LinearLayout.LayoutParams(-1,-2).apply { leftMargin=-icss(16f);rightMargin=-icss(16f) })
        // The avatar in its frame: room around for the frame's reach. Two and a half times as large (88 → 220).
        body.addView(FrameLayout(activity).apply { clipChildren=false
            addView(avatar,FrameLayout.LayoutParams(icss(AVATAR),icss(AVATAR),Gravity.CENTER));backdrop.follow(avatar)
            avatar.contentDescription=activity.getString(R.string.avatar_open);avatar.isClickable=true
            // The own avatar opens full size. Its «⋮» is «Сохранить в галерею» and «Удалить»
            // (asked, as the header's «Убрать фото»); without a photo a tap asks where a new one comes from (gallery or camera).
            avatar.setOnClickListener {
                if(closed.get())return@setOnClickListener
                val p=photo
                if(p==null) { source.action("photo",JSONObject());return@setOnClickListener }
                AvatarViewer.open(activity,ui,activity.getString(R.string.account_title),p,{ source.photo() },{ !closed.get() && source.alive() },
                    after=listOf(activity.getString(R.string.chats_delete) to { if(!closed.get() && source.alive())source.action("removePhoto",JSONObject()) }))
            }
        },LinearLayout.LayoutParams(-1,icss(AVATAR+110f)))
        // No «Кто видит фото» under it (the choice stays in Privacy).
        // The name.
        body.addView(label(activity.getString(R.string.account_name)))
        field(name,activity.getString(R.string.account_name),40);name.imeOptions=EditorInfo.IME_ACTION_DONE
        name.addTextChangedListener(watcher { syncSaves() })
        body.addView(name,LinearLayout.LayoutParams(-1,-2))
        body.addView(pill(activity.getString(R.string.account_save),true) {
            val v=name.text.toString().trim().take(40)
            if(v.isEmpty())com.skammessenger.chats.AppNotice.show(activity,R.string.account_name_empty)
            else if(!busy) { busy=true;source.rename(v) { refused -> busy=false;if(closed.get())return@rename
                com.skammessenger.chats.AppNotice.show(activity,refused ?: activity.getString(R.string.account_saved))
                if(refused==null) { facts?.put("name",v);syncSaves() } } }
        }.also { b -> nameSaveButton=b;b.visibility=View.GONE },LinearLayout.LayoutParams(-2,-2).apply { topMargin=icss(10f) })
        // The @handle, checked as it is typed (the page's find_by_handle, debounced there).
        body.addView(label(activity.getString(R.string.account_handle)))
        val row=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(icss(14f),0,icss(10f),0)
            background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=css(14f) } }
        row.addView(ui.text("@",17f,secondary=true))
        field(handle,activity.getString(R.string.account_handle_hint_field),HANDLE_MAX);handle.background=null
        // Saved without a confirmation when the typing ends - «Готово», a tap elsewhere, the page left (not on a
        // pause: a half-typed handle is never taken).
        handle.imeOptions=EditorInfo.IME_ACTION_DONE
        // A hardware Enter (a keyboard on a Fold or a tablet) comes as IME_NULL with its key event: the same «Готово».
        handle.setOnEditorActionListener { _,a,e -> if(a==EditorInfo.IME_ACTION_DONE || (a==EditorInfo.IME_NULL && e?.keyCode==android.view.KeyEvent.KEYCODE_ENTER)) {
            if(e==null || e.action==android.view.KeyEvent.ACTION_DOWN)endTyping();true } else false }
        // The typing ended: a «Не подходит: …» about a character dropped then is old news - the field's own hint again.
        handle.setOnFocusChangeListener { _,has -> if(!has) { if(handleHint.currentTextColor==ui.danger)checkHandle(handle.text.toString(),handle.text.toString());autoSave() } }
        handle.inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        handle.addTextChangedListener(watcher {
            if(typingHandle)return@watcher
            // Lower case, only latin letters and digits.
            val clean=it.lowercase().replace(Regex("[^a-z0-9]"),"").take(HANDLE_MAX)
            if(clean!=it) { typingHandle=true;handle.setText(clean);handle.setSelection(clean.length);typingHandle=false }
            checkHandle(it,clean);syncSaves()
        })
        row.addView(handle,LinearLayout.LayoutParams(0,-2,1f))
        row.addView(handleStatus,LinearLayout.LayoutParams(icss(18f),icss(18f)))
        handleHint.accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
        body.addView(row,LinearLayout.LayoutParams(-1,-2))
        handleHint.apply { typeface=ui.bodyFont;setTextSize(TypedValue.COMPLEX_UNIT_SP,13f*NativeChatListView.SCALE);setTextColor(ui.muted);setPadding(icss(4f),icss(6f),0,0) }
        body.addView(handleHint)
        // The S.K.A.M ID: shown on the eye, copied.
        val idRow=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(icss(14f),icss(10f),icss(8f),icss(10f))
            background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=css(16f) } }
        idRow.addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
            // No QR code on this row - the «card» mark at its start looked like one too (the QR is in the header).
            // The short code beside «S.K.A.M ID», not under it, in a lighter weight.
            addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
                addView(ui.text("S.K.A.M ID",16f))
                addView(codeValue.apply { typeface=ui.mediumFont;setTextSize(TypedValue.COMPLEX_UNIT_SP,17f);setTextColor(ui.ink);letterSpacing=.06f
                    visibility=View.GONE;setTextIsSelectable(true) },LinearLayout.LayoutParams(-2,-2).apply { leftMargin=icss(10f) }) },LinearLayout.LayoutParams(0,-2,1f))
            addView(ImageView(activity).apply { setImageDrawable(ui.icon("eye",ui.muted));setPadding(icss(10f),icss(10f),icss(10f),icss(10f))
                contentDescription=activity.getString(R.string.account_id_show);isClickable=true
                setOnClickListener { idShown=!idShown;idValue.visibility=if(idShown)View.VISIBLE else View.GONE } },LinearLayout.LayoutParams(icss(42f),icss(42f)))
            addView(ImageView(activity).apply { setImageDrawable(ui.icon("copy",ui.muted));setPadding(icss(10f),icss(10f),icss(10f),icss(10f))
                contentDescription=activity.getString(R.string.contact_copy_id);isClickable=true
                setOnClickListener {
                    // The profile link with the short ID when there is one; the full key otherwise.
                    val l=link()
                    if(l!=null) { ProfileLink.copy(activity,l);return@setOnClickListener }
                    (activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("S.K.A.M ID",source.me))
                    com.skammessenger.chats.AppNotice.show(activity,R.string.contact_id_copied)
                } },LinearLayout.LayoutParams(icss(42f),icss(42f)))
        })
        idValue.apply { text=source.me;typeface=android.graphics.Typeface.MONOSPACE;setTextSize(TypedValue.COMPLEX_UNIT_SP,13f);setTextColor(ui.muted)
            setTextIsSelectable(true);visibility=View.GONE;setPadding(0,icss(6f),0,0) }
        idRow.addView(idValue)
        body.addView(idRow,LinearLayout.LayoutParams(-1,-2).apply { topMargin=icss(22f) })

        val page=FrameLayout(activity).apply { clipChildren=false }
        page.addView(body,FrameLayout.LayoutParams(-1,-2))
        scroll.addView(page)
        // The halo
        // lies on the cover from its very top edge, under the status bar, and moves with the page.
        cover.addView(backdrop,FrameLayout.LayoutParams(-1,icss(BACKDROP)))
        cover.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> val lp=backdrop.layoutParams as FrameLayout.LayoutParams;val top=cover.paddingTop
            if(lp.topMargin!=-top || lp.height!=icss(BACKDROP)+top) { lp.topMargin=-top;lp.height=icss(BACKDROP)+top;backdrop.layoutParams=lp } }
        scroll.setOnScrollChangeListener { _,_,y,_,_ -> backdrop.translationY=-y.toFloat() }
        cover.addView(scroll,FrameLayout.LayoutParams(-1,-1))
        cover.translationZ=Motion.OVER_TABS;activity.addContentView(cover,FrameLayout.LayoutParams(-1,-1))
        TwoPane.keepRight(activity,cover) { close() } // A wide window: right of the left column.
        Motion.pushIn(cover)
        stopInsets=ChatInsets.keep(cover,scroll,bottom=false,band={ band },clipTop=true)
        applyBottom()
        cover.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v:View)=Unit
            override fun onViewDetachedFromWindow(v:View) { main.post { close() } }
        })
        refresh();main.post(poll);stopWatch=ScreenWatch.add(watch)
        stopPhotoSignal=ProfilePhotoSignal.listen { peer -> if(peer==source.me)main.post { if(!closed.get()) { photoRead=false;refresh() } } }
    }
    private var menu:NativeActionMenu?=null
    /** «⋮»: «Сменить фото» (where from is asked), «Убрать фото» when there is one, «Рамка» (the frames sheet). */
    private fun photoMenu(anchor:View) {
        if(closed.get() || menu!=null)return
        val screen=activity.resources.displayMetrics.widthPixels
        val at=IntArray(2).also { anchor.getLocationOnScreen(it) }.let { p ->
            JSONObject().put("x",p[0]).put("y",p[1]+anchor.height+icss(4f)).put("w",anchor.width).put("vw",screen) }
        val items=org.json.JSONArray()
            .put(JSONObject().put("ref","photo").put("label",activity.getString(R.string.frames_photo)).put("icon","camera"))
            .apply { if(photo!=null)put(JSONObject().put("ref","remove").put("label",activity.getString(R.string.frames_photo_remove)).put("icon","trash").put("danger",true)) }
            .put(JSONObject().put("ref","frames").put("label",activity.getString(R.string.account_menu_frame)).put("icon","palette"))
        val shown=object:ActionMenuSource {
            override fun mirror(done:(JSONObject?)->Unit)=done(JSONObject().put("label",activity.getString(R.string.contact_more)).put("items",items).put("at",at))
            override fun tap(ref:String,label:String) {
                if(closed.get() || !source.alive())return
                when(ref) { "photo" -> source.action("photo",JSONObject());"remove" -> source.action("removePhoto",JSONObject())
                    "frames" -> source.action("frames",JSONObject()) }
            }
            override fun dismissed() {}
            override fun page():IntArray=intArrayOf(0,0,screen)
        }
        var made:NativeActionMenu?=null
        made=NativeActionMenu.show(activity,shown) { if(menu===made)menu=null }
        if(menu==null && made!=null)menu=made
    }
    private var stopPhotoSignal:(()->Unit)?=null
    private var nameSaveButton:View?=null
    private var busy=false
    // The @handle's own check (the page's: hints, 350 ms, a late answer for an older value dropped, the own one is free).
    private var handleState="";private var checkSeq=0
    private val checkLater=Runnable { val v=handle.text.toString();val seq=++checkSeq
        source.handleTaken(v) { taken -> if(closed.get() || seq!=checkSeq || handle.text.toString()!=v)return@handleTaken
            handleState=when(taken) { true -> "taken";false -> "free";null -> "" };showHandleState()
            if(handleState=="free" && !handle.hasFocus())autoSave() } } // left while it was being checked: saved now
    private fun checkHandle(typed:String,clean:String) {
        main.removeCallbacks(checkLater);checkSeq++
        val dropped=typed.replace(Regex("[A-Za-z0-9]"),"").toSet().joinToString("").replace(" ",activity.getString(R.string.account_handle_space)+" ").trim()
        handleHint.text=when {
            dropped.isNotEmpty() -> activity.getString(R.string.account_handle_dropped,dropped)
            clean.isNotEmpty() && clean.length<5 -> activity.getString(R.string.account_handle_more,5-clean.length)
            else -> activity.getString(R.string.account_handle_rule)
        }
        handleHint.setTextColor(if(dropped.isNotEmpty())ui.danger else ui.muted)
        handleState=if(clean.length<5)"" else if(clean==facts?.optString("handle"))"free" else handleState
        showHandleState()
        if(clean.length>=5 && clean!=facts?.optString("handle")) { handleState="";showHandleState();main.postDelayed(checkLater,350) }
    }
    private fun showHandleState() {
        handleStatus.setImageDrawable(when(handleState) { "free" -> ui.icon("check",ui.accent);"taken" -> ui.icon("cross",ui.danger);else -> null })
        handle.stateDescriptionCompat(when(handleState) { "free" -> activity.getString(R.string.account_handle_free);"taken" -> activity.getString(R.string.account_handle_taken);else -> null })
    }
    private fun View.stateDescriptionCompat(text:String?) { androidx.core.view.ViewCompat.setStateDescription(this,text) }
    private fun saveHandle() {
        val v=handle.text.toString()
        if(v.isNotEmpty() && v.length<5)return com.skammessenger.chats.AppNotice.show(activity,R.string.account_handle_short)
        if(busy)return
        busy=true
        source.saveHandle(v) { r -> busy=false;if(closed.get())return@saveHandle
            r.onSuccess { kept -> facts?.put("handle",kept);handleState=if(kept.isEmpty())"" else "free";showHandleState();syncSaves()

                com.skammessenger.chats.AppNotice.show(activity,if(kept.isEmpty())R.string.account_handle_cleared else R.string.account_handle_saved) }
            .onFailure { e -> com.skammessenger.chats.AppNotice.show(activity,e.message ?: activity.getString(R.string.account_failed)) } }
    }
    private fun watcher(after:(String)->Unit)=object:TextWatcher {
        override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int)=Unit
        override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int)=Unit
        override fun afterTextChanged(s:Editable?) { if(!closed.get())after(s?.toString().orEmpty()) }
    }
    private fun applyBottom()=ChatInsets.overTabs(cover,bottom) { band=it }
    fun setShown(shown:Boolean,bottomRatio:Float) {
        if(closed.get())return
        bottom=bottomRatio.coerceIn(0f,.4f);applyBottom()
        val was=cover.visibility==View.VISIBLE
        // Shown again over a chat opened since (two panes).
        if(shown && !was)Motion.raise(cover)
        Motion.show(cover,shown)
        if(shown && !was)refresh()
        if(!shown) { if(handle.hasFocus())autoSave();ChatInsets.hideKeyboard(cover) } // left with the handle typed: kept
    }
    fun raise() { if(!closed.get())cover.bringToFront() }
    private fun refresh() {
        frames.refresh(listOf(source.me))
        source.facts { f -> if(!closed.get() && f!=null) { val first=facts==null;facts=f;if(first)fill();apply() } }
        if(photoRead)return
        val side=(AVATAR*activity.resources.displayMetrics.density).toInt()
        val accepted=source.run {
            val p=runCatching { ChatAvatar.decode(source.photo(),side) }.getOrNull()
            main.post { if(closed.get())return@post;photo=p;photoRead=true;apply() }
        }
        if(!accepted)close()
    }
    /** The fields from the page, once (afterwards they are the person's typing). */
    private fun fill() {
        val f=facts ?: return
        typingHandle=true;name.setText(f.optString("name"));handle.setText(f.optString("handle"));typingHandle=false
    }
    private fun syncSaves() {
        val f=facts ?: return
        nameSaveButton?.visibility=if(name.text.toString().trim()!=f.optString("name") && name.text.isNotBlank())View.VISIBLE else View.GONE
    }
    private fun apply() {
        val f=facts
        val shownName=f?.optString("name").orEmpty().ifEmpty { "?" }
        val frame=frames.frame(source.me)
        avatar.set(shownName.trim().take(1).uppercase(),AvatarTone.colors(source.me),photo);avatar.setFrame(frame,frames.seed(source.me))
        backdrop.set(frame)
        if(f==null)return
        if(handleHint.text.isNullOrEmpty())handleHint.text=activity.getString(R.string.account_handle_rule)
        shortId().let { c -> codeValue.text=c;codeValue.visibility=if(c.isEmpty())View.GONE else View.VISIBLE }
        syncSaves()
    }
    override fun close() {
        stopPhotoSignal?.invoke();stopPhotoSignal=null
        if(!closed.get() && handle.hasFocus())autoSave() // the page left with the handle typed: kept
        if(!closed.compareAndSet(false,true))return
        frames.closed=true
        qrSheet?.let { d -> qrSheet=null;runCatching { d.dismiss() } } // a lock or a closing page takes its sheet too
        menu?.let { m -> menu=null;runCatching { m.close() } }
        val finish={ main.removeCallbacks(poll);stopWatch();main.removeCallbacks(checkLater);ChatInsets.hideKeyboard(cover);stopInsets();Motion.pushOut(cover) { (cover.parent as? ViewGroup)?.removeView(cover) };onClosed() }
        if(Looper.myLooper()==Looper.getMainLooper())finish() else main.post { finish() }
    }
}
