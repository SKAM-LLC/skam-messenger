package com.skammessenger.history

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.ClickableSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.json.JSONObject
import com.skammessenger.R
import java.io.Closeable

/** 
 * the welcome of a phone with no visible account in a secure window of its own (NativeSecureWindow), over the entry's water.
 * Its pages: the first one (SKAM's mark, «Создать аккаунт», «У меня уже есть аккаунт», the language), the name (with the
 * terms' consent and, without a screen lock, the warning as a sheet), and «Вход в аккаунт» (the phrase or another phone).
 * The page or the no-page session keeps the flow and gives this screen its state: {adding, lang, langCode, langs:[{code,
 * label}], legal:{terms,privacy}|null, busy, error, byCode}. [act] gets "create" {name, accepted}, "lang" {code}, "restore"
 * {way: "words"|"link"}, "code" and "cancel". Main thread. */
internal class NativeWelcomeScreen private constructor(private val activity:ComponentActivity,private var state:JSONObject,
                                                       private val act:(String,JSONObject)->Unit,private val onClosed:()->Unit):NativeStartScreen {
    private enum class Page { HERO, NAME, RET }
    private val look=EntryLook(activity)
    private val ui=look.ui
    private val stage=EntryStage(activity,look)
    /** The window's content (the creation's picture goes over it). */
    private val view:FrameLayout get()=stage
    private var closed=false
    private var busy=false
    private var page=Page.HERO
    private var shown:Closeable?=null
    private var popup:PopupWindow?=null
    private var sheet:View?=null
    private val name=EditText(activity).apply {
        isSaveEnabled=false;isSingleLine=true;hint=str(R.string.entry2_name_hint);gravity=Gravity.CENTER
        filters=arrayOf(InputFilter.LengthFilter(40))
        inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS;imeOptions=EditorInfo.IME_ACTION_DONE
        if(Build.VERSION.SDK_INT>=26)importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        setTextColor(look.ink);setHintTextColor(EntryLook.withAlpha(look.muted,0.7f));textSize=19f;typeface=ui.mediumFont
        background=look.box(18f);setPadding(look.dp(18),0,look.dp(18),0);minHeight=look.dp(58)
        setOnFocusChangeListener { _,has -> background=look.box(18f,stroke=if(has)look.accent else look.line) }
        setOnEditorActionListener { v,_,_ -> hideKeyboard(v);true }
        addTextChangedListener(object:android.text.TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
            override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) { if(!busy)message.text="";avatar() }
            override fun afterTextChanged(s:android.text.Editable?) {}
        })
    }
    private var agreed=false
    private val message=look.err()
    private val avatarLetter=look.text("",40f,Color.WHITE,ui.titleFont,true).apply { gravity=Gravity.CENTER }
    private val avatarBox=FrameLayout(activity)
    private val go=look.primary(str(R.string.entry2_create)) { submit() }
    // Leaving the screen for good closes it; the typed name stays while it is only covered (a terms page in the browser).
    private val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_DESTROY)close() }

    private fun str(id:Int):String=activity.getString(id)
    private fun adding()=state.optBoolean("adding")
    private fun legal()=state.optJSONObject("legal")
    private fun hideKeyboard(v:View) { runCatching { activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken,0) };v.clearFocus() }

    private fun avatar() {
        val typed=name.text?.toString()?.trim().orEmpty()
        avatarBox.background=if(typed.isEmpty()) GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(Color.TRANSPARENT)
            setStroke(look.dp(1.5f).toInt(),EntryLook.withAlpha(look.muted,0.55f),look.dp(5f),look.dp(4f)) }
        else EntryLook.tone(typed).let { (a,b) -> GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(a,b)).apply { shape=GradientDrawable.OVAL } }
        avatarLetter.text=typed.codePoints().findFirst().let { if(it.isPresent) String(Character.toChars(it.asInt)).uppercase() else "" }
        avatarBox.getChildAt(0)?.visibility=if(typed.isEmpty())View.VISIBLE else View.GONE
    }
    private fun column():LinearLayout=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;isSaveEnabled=false }
    private fun LinearLayout.add(v:View,top:Int=0,bottom:Int=0,width:Int=-1,gravity:Int=-1)=addView(v,LinearLayout.LayoutParams(width,-2).apply {
        topMargin=look.dp(top);bottomMargin=look.dp(bottom);if(gravity!=-1)this.gravity=gravity })

    private fun render(next:Page,forward:Boolean=true) {
        page=next;popup?.dismiss()
        for(v in listOf<View>(name,message,go,avatarBox,avatarLetter))(v.parent as? ViewGroup)?.removeView(v)
        stage.show(when(next) { Page.HERO -> hero();Page.NAME -> namePage();Page.RET -> ret() },forward)
    }
    private fun hero():View=column().apply {
        val bar=FrameLayout(activity)
        val langs=state.optJSONArray("langs")
        if(langs!=null && langs.length()>1)bar.addView(languageButton(),FrameLayout.LayoutParams(-2,-2,Gravity.END or Gravity.CENTER_VERTICAL))
        addView(bar,LinearLayout.LayoutParams(-1,look.dp(44)))
        addView(look.grow(0.8f))
        addView(EntryMarkView(activity,look,big=true,water=stage.water),LinearLayout.LayoutParams(look.dp(125),look.dp(176)).apply { gravity=Gravity.CENTER_HORIZONTAL })
        add(look.text("S.K.A.M",15f,look.mark,ui.titleFont,true).apply { letterSpacing=0.42f },26)
        add(look.sub(str(R.string.entry2_lead),center=true,size=16.5f),14)
        addView(look.grow())
        message.text=state.optString("error").take(300);add(message,0,4)
        add(look.primary(str(R.string.entry2_create)) { if(!busy)render(Page.NAME) })
        add(look.link(str(R.string.entry2_have)) { if(!busy)render(Page.RET) })
        // Only beside a hidden account alone - never on a phone without accounts.
        if(state.optBoolean("byCode"))add(look.link(str(R.string.welcome_by_code)) { if(!busy)act("code",JSONObject()) }.apply { setTextColor(look.muted);setPadding(0,look.dp(10),0,look.dp(6)) })
    }
    private fun namePage():View=column().apply {
        addView(look.top({ if(!busy) { hideKeyboard(name);if(adding())act("cancel",JSONObject()) else render(Page.HERO,forward=false) } }),LinearLayout.LayoutParams(-1,look.dp(44)))
        addView(look.grow(0.55f))
        avatarBox.removeAllViews()
        avatarBox.addView(ImageView(activity).apply { setImageDrawable(ui.icon("profile",look.muted));alpha=0.7f },FrameLayout.LayoutParams(look.dp(34),look.dp(34),Gravity.CENTER))
        avatarBox.addView(avatarLetter,FrameLayout.LayoutParams(-1,-1))
        addView(avatarBox,LinearLayout.LayoutParams(look.dp(96),look.dp(96)).apply { gravity=Gravity.CENTER_HORIZONTAL;topMargin=look.dp(14) })
        avatar()
        add(look.title(str(if(adding())R.string.welcome_title_adding else R.string.entry2_name_title),26f,center=true),18)
        add(name,20)
        legal()?.let { add(agreeRow(it),18) }
        add(message,12,8)
        go.text=str(if(busy)R.string.welcome_creating else R.string.entry2_create);look.dim(go,busy)
        add(go)
        addView(look.grow())
    }
    /** The consent: a box of the theme's and the two documents as links. */
    private fun agreeRow(legal:JSONObject):View=LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.TOP;isClickable=true;isFocusable=true
        val box=FrameLayout(activity)
        val tick=ImageView(activity).apply { setImageDrawable(ui.icon("check",look.accentInk));setPadding(look.dp(4),look.dp(4),look.dp(4),look.dp(4)) }
        box.addView(tick,FrameLayout.LayoutParams(-1,-1))
        fun paint() { box.background=GradientDrawable().apply { cornerRadius=look.dp(8f)
            if(agreed)setColor(look.accent) else { setColor(Color.TRANSPARENT);setStroke(look.dp(1.5f).toInt(),EntryLook.withAlpha(look.muted,0.7f)) } }
            tick.visibility=if(agreed)View.VISIBLE else View.INVISIBLE
            contentDescription=str(R.string.welcome_consent);if(Build.VERSION.SDK_INT>=30)stateDescription=if(agreed)"✓" else "" }
        paint()
        addView(box,LinearLayout.LayoutParams(look.dp(24),look.dp(24)).apply { rightMargin=look.dp(12) })
        val terms=str(R.string.entry2_terms_link);val privacy=str(R.string.entry2_privacy_link)
        val all=activity.getString(R.string.entry2_agree,terms,privacy)
        val spans=SpannableStringBuilder(all)
        fun link(part:String,url:String) { val at=all.indexOf(part);if(at<0)return
            spans.setSpan(object:ClickableSpan() { override fun onClick(w:View) { if(!closed)open(url) }
                override fun updateDrawState(p:TextPaint) { p.color=look.accent;p.isUnderlineText=false } },at,at+part.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        link(terms,legal.optString("terms"));link(privacy,legal.optString("privacy"))
        addView(look.text(spans,14f,look.muted).apply { setLineSpacing(0f,1.3f);movementMethod=android.text.method.LinkMovementMethod.getInstance()
            highlightColor=Color.TRANSPARENT },LinearLayout.LayoutParams(0,-2,1f))
        setOnClickListener { agreed=!agreed;paint();if(!busy)message.text="" }
    }
    private fun ret():View=column().apply {
        addView(look.top({ if(!busy)render(Page.HERO,forward=false) }),LinearLayout.LayoutParams(-1,look.dp(44)))
        add(look.title(str(R.string.entry2_ret_title)),8)
        // No subtitle, no lines under the two ways, no note at the bottom.
        add(option("words",str(R.string.entry2_ret_words)) { restore("words") },22)
        add(option("link",str(R.string.entry2_ret_link)) { restore("link") },12)
        addView(look.grow())
        message.text=state.optString("error").take(300);add(message,0,4)
        add(look.link(str(R.string.entry2_ret_new)) { if(!busy)render(Page.NAME) })
    }
    private fun restore(way:String) {
        if(busy || closed)return
        message.text=""
        EntryWelcomeBack.mark(activity,way)
        act("restore",JSONObject().put("way",way))
    }
    private fun option(icon:String,title:String,run:()->Unit):View=LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;isClickable=true;isFocusable=true
        background=look.box(20f,EntryLook.withAlpha(look.surface,0.86f),look.line,1f)
        setPadding(look.dp(15),look.dp(15),look.dp(12),look.dp(15))
        addView(FrameLayout(activity).apply { background=GradientDrawable().apply { cornerRadius=look.dp(15f);setColor(EntryLook.withAlpha(look.accent,0.13f)) }
            addView(EntryOptionIcon(activity,look,icon),FrameLayout.LayoutParams(look.dp(27),look.dp(27),Gravity.CENTER)) },
            LinearLayout.LayoutParams(look.dp(48),look.dp(48)).apply { rightMargin=look.dp(14) })
        addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
            addView(look.text(title,16.5f,look.ink,ui.titleFont)) },
            LinearLayout.LayoutParams(0,-2,1f))
        addView(ImageView(activity).apply { setImageDrawable(ui.icon("back",look.muted));rotation=180f;alpha=0.7f },LinearLayout.LayoutParams(look.dp(20),look.dp(20)))
        look.pressable(this);setOnClickListener { run() }
    }
    /** The language as a globe and its code («RU»), at the top; the list opens under it. */
    private fun languageButton():View=LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;isClickable=true;isFocusable=true
        setPadding(look.dp(12),look.dp(8),look.dp(2),look.dp(8));contentDescription=str(R.string.welcome_language)
        addView(ImageView(activity).apply { setImageDrawable(ui.icon("globe",look.muted)) },LinearLayout.LayoutParams(look.dp(19),look.dp(19)))
        val code=state.optString("langCode").ifEmpty { state.optString("lang").take(2) }.uppercase()
        addView(look.text(code,14f,look.muted,ui.titleFont).apply { letterSpacing=0.03f;setPadding(look.dp(7),0,0,0) })
        setOnClickListener { if(!closed && !busy)chooseLanguage(this) }
    }
    private fun chooseLanguage(anchor:View) {
        val langs=state.optJSONArray("langs") ?: return
        val codes=(0 until langs.length()).mapNotNull { langs.optJSONObject(it) }.filter { it.optString("code").matches(Regex("^[a-z]{2,3}(-[A-Za-z]{2,4})?$")) }
        if(codes.isEmpty())return
        val list=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(look.dp(6),look.dp(6),look.dp(6),look.dp(6)) }
        val window=PopupWindow(ScrollView(activity).apply { addView(list);background=GradientDrawable().apply { cornerRadius=look.dp(16f);setColor(look.surface2) }
            if(Build.VERSION.SDK_INT>=21)elevation=look.dp(16f) },look.dp(200),-2,true)
        for(entry in codes)list.addView(look.text(entry.optString("label").take(40),15f).apply {
            setPadding(look.dp(14),look.dp(11),look.dp(14),look.dp(11));isClickable=true;isFocusable=true
            background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x22FFFFFF),null,GradientDrawable().apply { cornerRadius=look.dp(11f);setColor(Color.WHITE) })
            setOnClickListener { window.dismiss();if(!closed)act("lang",JSONObject().put("code",entry.optString("code"))) } })
        val maxH=(activity.resources.displayMetrics.heightPixels*0.55f).toInt()
        list.measure(View.MeasureSpec.makeMeasureSpec(look.dp(200),View.MeasureSpec.EXACTLY),View.MeasureSpec.UNSPECIFIED)
        if(list.measuredHeight>maxH)window.height=maxH
        popup=window;runCatching { window.showAsDropDown(anchor,-look.dp(120),look.dp(4)) }
    }
    private fun safeUrl(value:String):Uri?=runCatching { Uri.parse(value) }.getOrNull()?.takeIf { it.scheme=="https" && !it.host.isNullOrEmpty() && it.userInfo==null }
    // SKAM's documents inside the app (NativeDocumentViewer); anything else in the phone's browser.
    private fun open(value:String) { val url=safeUrl(value) ?: return
        if(com.skammessenger.chats.NativeDocumentViewer.open(activity,url.toString()))return
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW,url).addCategory(Intent.CATEGORY_BROWSABLE)) } }

    private fun fail(id:Int) { message.text=str(id);message.animate().translationX(look.dp(6f)).setDuration(60).withEndAction { message.animate().translationX(0f).setDuration(120).start() }.start() }
    private fun submit() {
        if(closed || busy)return
        val typed=name.text?.toString()?.trim().orEmpty()
        if(typed.isEmpty()) { fail(R.string.entry2_name_empty);name.requestFocus();return }
        if(legal()!=null && !agreed) { fail(R.string.entry2_agree_needed);return }
        hideKeyboard(name)
        val secure=activity.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceSecure
        if(adding() || secure!=false) { create(typed);return }
        // Without a screen lock anyone holding the phone opens SKAM.
        lockSheet(typed)
    }
    /** The warning of a phone without a screen lock, as the mock-up's sheet from below. */
    private fun lockSheet(typed:String) {
        sheet?.let { stage.removeView(it) }
        val shade=View(activity).apply { setBackgroundColor(0xAA000000.toInt());isClickable=true;alpha=0f }
        val card=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;isClickable=true
            background=GradientDrawable().apply { setColor(look.surface);cornerRadii=floatArrayOf(look.dp(28f),look.dp(28f),look.dp(28f),look.dp(28f),0f,0f,0f,0f) }
            setPadding(look.dp(24),look.dp(10),look.dp(24),look.dp(30))
            addView(View(activity).apply { background=GradientDrawable().apply { cornerRadius=look.dp(4f);setColor(EntryLook.withAlpha(look.ink,0.22f)) } },
                LinearLayout.LayoutParams(look.dp(38),look.dp(4)).apply { gravity=Gravity.CENTER_HORIZONTAL;bottomMargin=look.dp(18) })
            addView(FrameLayout(activity).apply { background=GradientDrawable().apply { cornerRadius=look.dp(14f);setColor(EntryLook.withAlpha(0xFFFFB86B.toInt(),0.16f)) }
                addView(ImageView(activity).apply { setImageDrawable(ui.icon("lock",0xFFFFB86B.toInt())) },FrameLayout.LayoutParams(look.dp(24),look.dp(24),Gravity.CENTER)) },
                LinearLayout.LayoutParams(look.dp(46),look.dp(46)).apply { bottomMargin=look.dp(14) })
            addView(look.text(str(R.string.entry2_lock_title),21f,look.ink,ui.titleFont))
            addView(look.sub(str(R.string.entry2_lock_text),size=15f),LinearLayout.LayoutParams(-1,-2).apply { topMargin=look.dp(9) })
            addView(look.primary(str(R.string.entry2_lock_settings)) { closeSheet();runCatching { activity.startActivity(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)) } },
                LinearLayout.LayoutParams(-1,-2).apply { topMargin=look.dp(20) })
            addView(look.link(str(R.string.entry2_lock_skip)) { closeSheet();if(!closed)create(typed) })
        }
        val holder=FrameLayout(activity).apply {
            addView(shade,FrameLayout.LayoutParams(-1,-1))
            addView(card,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        }
        shade.setOnClickListener { closeSheet() }
        sheet=holder;stage.addView(holder,FrameLayout.LayoutParams(-1,-1))
        shade.animate().alpha(1f).setDuration(300).start()
        card.translationY=look.dp(420f);card.animate().translationY(0f).setDuration(420).setInterpolator(android.view.animation.DecelerateInterpolator(2.2f)).start()
    }
    private fun closeSheet() { sheet?.let { stage.removeView(it) };sheet=null }
    private fun create(typed:String) {
        if(closed || busy)return
        busy=true;message.text="";go.text=str(R.string.welcome_creating);look.dim(go,true)
        EntryWelcomeBack.clear(activity)
        // The creation is one picture from here to the chats - this window's, and under it the whole app's
        // (the same moment of the same picture), which stays when the page closes this window.
        NativeCreatingCover.over(view,ui,str(R.string.welcome_creating))
        NativeCreatingCover.overAll(activity,ui,str(R.string.welcome_creating))
        // The page closes this screen when the native creation takes over; a page that never answers leaves the form again.
        view.postDelayed({ if(!closed)NativeCreatingCover.remove(view) },20_000)
        act("create",JSONObject().put("name",typed).put("accepted",legal()!=null && agreed))
    }
    /** The page's new state: an {error} ends the creation's wait (the held password, if still there, is dropped). */
    override fun update(next:JSONObject) {
        if(closed)return
        val wasBusy=busy
        state=next
        if(next.has("error") || next.has("busy")) {
            busy=next.optBoolean("busy")
            if(!busy) { NativeSetupPassword.clear();NativeCreatingCover.remove(view) }
        }
        if(next.optString("error").isNotEmpty())NativeCreatingCover.remove(view) // Review 2026-10-27: an error is read.
        val error=next.optString("error").take(300)
        if(page==Page.NAME) { go.text=str(if(busy)R.string.welcome_creating else R.string.entry2_create);look.dim(go,busy);if(!busy && wasBusy)avatar() }
        message.text=error
    }
    override fun close() {
        if(closed)return
        closed=true
        NativeSetupPassword.clear()
        listOf<() -> Unit>({ popup?.dismiss() },{ closeSheet() },{ shown?.close() },{ activity.lifecycle.removeObserver(observer) },{ onClosed() })
            .forEach { try { it() } catch(_:Exception) { } }
        shown=null
    }

    companion object {
        fun show(activity:ComponentActivity,state:JSONObject,act:(String,JSONObject)->Unit,onClosed:()->Unit):NativeWelcomeScreen {
            demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
            return NativeWelcomeScreen(activity,state,act,onClosed).also { it.mount() }
        }
    }
    private fun mount() {
        busy=state.optBoolean("busy")
        render(if(adding())Page.NAME else Page.HERO)
        activity.lifecycle.addObserver(observer)
        showWindow()
        if(adding())name.requestFocus()
    }
    /** Back: from the name or «Вход в аккаунт» to the first page; on the first page it leaves the app, as the page's did (the
     * window's back has closed it, so it is shown again at once with what is typed). */
    private fun showWindow(again:Boolean=false) {
        (view.parent as? ViewGroup)?.removeView(view)
        shown=NativeSecureWindow.of(activity,if(again)0 else R.style.SkamFirstWindow).show(view) { if(!closed) {
            shown=null;showWindow(again=true)
            when {
                sheet!=null -> closeSheet()
                busy -> {}
                // «Добавить аккаунт»: Back gives up the new account and goes back to the start (UI audit 2026-10-21).
                adding() -> act("cancel",JSONObject())
                page!=Page.HERO -> render(Page.HERO,forward=false)
                else -> activity.moveTaskToBack(true)
            }
        } }
    }
}

/** The small pictures of «Вход в аккаунт»: the written phrase (a sheet with lines) and another phone with its QR. */
@android.annotation.SuppressLint("ViewConstructor")
internal class EntryOptionIcon(context:android.content.Context,private val look:EntryLook,private val kind:String):View(context) {
    private val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { style=android.graphics.Paint.Style.STROKE;strokeCap=android.graphics.Paint.Cap.ROUND
        strokeJoin=android.graphics.Paint.Join.ROUND;color=look.accent }
    private val r=android.graphics.RectF()
    override fun onDraw(c:android.graphics.Canvas) {
        val k=width/24f;c.save();c.scale(k,k);paint.strokeWidth=1.7f
        if(kind=="words") { r.set(5f,3f,19f,21f);c.drawRoundRect(r,2.5f,2.5f,paint)
            for(y in listOf(8f,12f,16f)) { c.drawLine(8f,y,11f,y,paint);c.drawLine(13f,y,16f,y,paint) } }
        else { r.set(6f,2f,18f,22f);c.drawRoundRect(r,2.8f,2.8f,paint);r.set(9f,7f,15f,13f);c.drawRoundRect(r,0.8f,0.8f,paint);c.drawLine(10.5f,18.5f,13.5f,18.5f,paint) }
        c.restore()
    }
}

/** How the welcome's restore went: the
 * way chosen at «Вход в аккаунт» is kept until the first chat list after it, which greets it once. Only the way - nothing of
 * an account. A creation or a new welcome forgets it. */
internal object EntryWelcomeBack {
    private fun prefs(c:android.content.Context)=c.getSharedPreferences("skam-entry",android.content.Context.MODE_PRIVATE)
    fun mark(c:android.content.Context,way:String) { prefs(c).edit().putString("back",way).apply() }
    fun clear(c:android.content.Context) { prefs(c).edit().remove("back").apply() }
    fun way(c:android.content.Context):String? = prefs(c).getString("back",null)
}
