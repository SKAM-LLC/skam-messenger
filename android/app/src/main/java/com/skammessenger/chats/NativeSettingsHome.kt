package com.skammessenger.chats

import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** What the native settings home needs (NativeTextPlugin). */
internal interface SettingsHomeSource {
    val me:String
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    /** Text thread: this account's kept photo, or null. */
    fun photo():ByteArray?
    /** Main: the page's facts - {name, handle, role, wallet, reports, build}. */
    fun facts(done:(JSONObject?)->Unit)
    /** Main: the page's section [key] (renderSettingsView), or the account page for "profile". */
    fun open(key:String)
    /** Main: the frames of these accounts from the page (ChatListSource.frames): here this account's own. */
    fun frames(keys:List<String>,done:(JSONObject?)->Unit) { done(null) }
}

/** The settings home natively over the page's «Настройки» - the
 * account card, the sections in the web's groups (Общение, Приватность и защита, Финансы, Приложение, Администрирование)
 * and the build line. A section opens the page's own (the home steps aside while it is up). The page says when it is
 * shown; closed with the account's lock and the activity. Main thread for views. */
internal class NativeSettingsHome private constructor(private val activity:ComponentActivity,private val source:SettingsHomeSource,
                                                       bottomRatio:Float,private val onClosed:()->Unit):Closeable {
    companion object {
        fun show(activity:ComponentActivity,source:SettingsHomeSource,bottomRatio:Float,onClosed:()->Unit):NativeSettingsHome {
            require(Looper.myLooper()==Looper.getMainLooper())
            // Made on its first showing: it pages in as the later ones do.
            return NativeSettingsHome(activity,source,bottomRatio,onClosed).also { it.mount();Motion.tabIn(it.cover,3) }
        }
        /** The web's SETTINGS_SECTIONS of the home: key, icon, title, subtitle. */
        private val SECTIONS=mapOf(
            "chats" to Triple("palette",R.string.settings_chats,R.string.settings_chats_sub),
            "notifications" to Triple("bell",R.string.settings_notifications,R.string.settings_notifications_sub),
            "spaces" to Triple("group",R.string.settings_spaces,R.string.settings_spaces_sub),
            "privacy" to Triple("eye",R.string.settings_privacy,R.string.settings_privacy_sub),
            "security" to Triple("lock",R.string.settings_security,R.string.settings_security_sub),
            "backup" to Triple("shield",R.string.settings_backup,R.string.settings_backup_sub),
            "devices" to Triple("devices",R.string.settings_devices,R.string.settings_devices_sub),
            "finance" to Triple("wallet-gift",R.string.settings_finance,R.string.settings_finance_sub), // a wallet with a gift
            "data" to Triple("download",R.string.settings_data,R.string.settings_data_sub),
            "language" to Triple("globe",R.string.settings_language,R.string.settings_language_sub),
            "about" to Triple("type",R.string.settings_about,R.string.settings_about_sub),
            "help" to Triple("bug",R.string.settings_help,R.string.settings_help_sub),
            "reports" to Triple("shield",R.string.settings_reports,R.string.settings_reports_sub),
            "bans" to Triple("lock",R.string.settings_bans,R.string.settings_bans_sub),
            "admins" to Triple("key",R.string.settings_admins,R.string.settings_admins_sub),
            "frameshop" to Triple("gem",R.string.settings_frame_shop,R.string.settings_frame_shop_sub),
            "deletions" to Triple("trash",R.string.settings_deletions,R.string.settings_deletions_sub),
        )
        /** Each section its own colour behind a white icon, so a
         * row is found by its colour before its words. */
        private val TILES=mapOf("chats" to 0xFF32ADE6.toInt(),"notifications" to 0xFFFF453A.toInt(),"spaces" to 0xFF5E5CE6.toInt(),
            "privacy" to 0xFF0A84FF.toInt(),"security" to 0xFF8E8E93.toInt(),"devices" to 0xFF40C8E0.toInt(),"backup" to 0xFF30B0A0.toInt(),"finance" to 0xFFFF9F0A.toInt(),
            "data" to 0xFF30D158.toInt(),"language" to 0xFFBF5AF2.toInt(),"about" to 0xFF64748B.toInt(),"help" to 0xFF5E5CE6.toInt() /* indigo: orange is the wallets' (UI audit 2026-10-31) */,
            "reports" to 0xFFFF453A.toInt(),"bans" to 0xFF8E8E93.toInt(),"admins" to 0xFFFFB340.toInt(),"frameshop" to 0xFFB07CFF.toInt(),"deletions" to 0xFFFF6961.toInt())
        /** What each section holds, for the search (what people type, not how the app names it). */
        private val KEYWORDS=mapOf("profile" to R.string.settings_kw_profile,"chats" to R.string.settings_kw_chats,"notifications" to R.string.settings_kw_notifications,
            "spaces" to R.string.settings_kw_spaces,"privacy" to R.string.settings_kw_privacy,"security" to R.string.settings_kw_security,"devices" to R.string.settings_kw_devices,"backup" to R.string.settings_kw_backup,
            "finance" to R.string.settings_kw_finance,"data" to R.string.settings_kw_data,"language" to R.string.settings_kw_language,"about" to R.string.settings_kw_about,
            "help" to R.string.settings_kw_help)
    }
    private val ui=WalletUi(activity)
    private val main=Handler(Looper.getMainLooper())
    private val closed=AtomicBoolean(false)
    /** Shown now over the page (a page toast is then shown natively: the page's own is under this). */
    fun onTop()=!closed.get() && cover.visibility==View.VISIBLE
    private var stopInsets:()->Unit={}
    private var bottom=bottomRatio.coerceIn(0f,.4f)
    /** The page's tab-bar band in pixels: the content runs on under the native glass bar. */
    private var band=0
    private val cover=android.widget.FrameLayout(activity).apply { isSaveEnabled=false;setBackground(ui.background()) }
    private val body=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(0,0,0,ui.dp(24)) }
    // A search over the sections under the title, as Telegram's; the title
    // and the field stay while the rest is drawn again (typing keeps its keyboard).
    // The account card's frame reaches past the card - the gap under
    // the search field is this list's own, and the frame is not cut at the card's edge.
    private val content=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;clipChildren=false;setPadding(0,ui.dp(10),0,0) }
    private var query=""
    private val search=android.widget.EditText(activity).apply {
        hint=activity.getString(R.string.settings_search);setSingleLine(true);textSize=16f;setTextColor(ui.ink);setHintTextColor(ui.muted)
        typeface=ui.bodyFont // UI audit 2026-11-01: the app's Golos, not the system font.
        background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=ui.dp(14).toFloat() };setPadding(ui.dp(14),ui.dp(10),ui.dp(14),ui.dp(10))
        imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN // the results stay in sight
        addTextChangedListener(object:android.text.TextWatcher {
            override fun afterTextChanged(e:android.text.Editable?) { val q=e?.toString()?.trim().orEmpty();if(q!=query) { query=q;render() } }
            override fun beforeTextChanged(a:CharSequence?,b:Int,c:Int,d:Int) {}
            override fun onTextChanged(a:CharSequence?,b:Int,c:Int,d:Int) {}
        })
    }
    private val scroll=ScrollView(activity).apply { isFillViewport=true;isVerticalScrollBarEnabled=false;addView(body) }
    private var facts:JSONObject?=null;private var photo:android.graphics.Bitmap?=null;private var photoRead=false
    /** On ScreenWatch's beat (TECH-AUDIT-2026-11-24: one timer for every screen, slower with SKAM behind). */
    private var stopWatch:()->Unit={}
    private val watch=object:Runnable { override fun run() { if(closed.get())return;if(!source.alive()) { close();return } } }

    private fun mount() {
        cover.addView(scroll,FrameLayout.LayoutParams(-1,-1))
        activity.addContentView(cover,FrameLayout.LayoutParams(-1,-1))
        stopInsets=ChatInsets.keep(cover,scroll,bottom=false,band={ band },clipTop=true)
        applyBottom()
        // A wide window: the left column, as the chats' list.
        TwoPane.keepLeft(activity,cover,scroll,{ null }) { TwoPane.panel(ui.surface) };TwoPane.rootOpened()
        cover.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v:View)=Unit
            // Posted: closing removes this cover, and the parent may be walking its children now (review 2026-10-20, 11).
            override fun onViewDetachedFromWindow(v:View) { main.post { close() } }
        })
        render();refresh();stopWatch=ScreenWatch.add(watch)
        stopPhotoSignal=ProfilePhotoSignal.listen { peer -> if(peer==source.me)main.post { if(!closed.get()) { photoRead=false;refresh() } } }
    }
    private var stopPhotoSignal:(()->Unit)?=null
    private fun applyBottom()=ChatInsets.overTabs(cover,bottom) { band=it }
    /** The page shows the home on «Настройки» with nothing over it, and hides it otherwise. */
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
        // Shown again with its account drawn (a page reloaded over it): the start's mark ends here too.
        if(shown && tabShown && was) { Motion.tabSeen(3,cover);if(facts!=null) { StartSnapshot.hide();StartSnapshot.finishBrand() };return }
        // Away from this tab it stays a moment for the next one to page over it (Motion.tabLeave), then goes.
        if(!shown && was)Motion.tabLeave(cover,3) { if(!closed.get() && !tabShown)cover.visibility=View.GONE }
        else { if(shown && was)Motion.tabStay(cover);cover.visibility=if(shown)View.VISIBLE else View.GONE }
        tabShown=shown
        if(shown && !was) { scroll.scrollTo(0,0);refresh();Motion.tabIn(cover,3) } else if(shown)Motion.tabSeen(3,cover)
        if(!shown)ChatInsets.hideKeyboard(cover)
    }
    // This account's own frame on the account card, as the page's card wears it.
    private val frames:FrameLooks=FrameLooks(source.me,{ keys,done -> source.frames(keys,done) }) { if(!closed.get())render() }
    private fun refresh() {
        frames.refresh(listOf(source.me))
        source.facts { f -> if(!closed.get()) { facts=f;render()
            // When
            // SKAM opens on «Настройки», the start's mark goes once this screen has its account - not when the chat list is.
            if(tabShown && cover.visibility==View.VISIBLE) { StartSnapshot.hide();StartSnapshot.finishBrand() } } }
        if(photoRead)return
        val side=(56f*activity.resources.displayMetrics.density).toInt()
        val accepted=source.run {
            val p=runCatching { ChatAvatar.decode(source.photo(),side) }.getOrNull()
            main.post { if(closed.get())return@post;photo=p;photoRead=true;render() }
        }
        if(!accepted)close()
    }

    private fun render() {
        if(body.childCount==0) {
            body.addView(ui.text(activity.getString(R.string.settings_title),30f,bold=true).apply {
                textSize=30f*NativeChatListView.SCALE;letterSpacing=-.022f;setPadding(ui.dp(18),ui.dp(14),ui.dp(18),ui.dp(10)) })
            body.addView(CallSlot(activity,steady=true),LinearLayout.LayoutParams(-1,-2))
            body.addView(search,LinearLayout.LayoutParams(-1,-2).apply { setMargins(ui.dp(16),0,ui.dp(16),0) })
            body.addView(content)
        }
        content.removeAllViews()
        val f=facts
        if(query.isNotEmpty()) { results(f);return }
        // The account card: the photo, the name, the handle.
        val name=f?.optString("name")?.takeIf { it.isNotEmpty() } ?: activity.getString(R.string.settings_account)
        val handle=f?.optString("handle")?.takeIf { it.isNotEmpty() }
        content.addView(LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12))
            background=ui.pressable(18,ui.surface);isClickable=true;contentDescription=activity.getString(R.string.settings_account_open)
            setOnClickListener { if(TwoPane.choose("profile"))source.open("profile") };clipChildren=false;clipToPadding=false
            addView(ChatAvatarView(activity,ui.titleFont).apply { set(name.trim().take(1).uppercase(),AvatarTone.colors(source.me),photo)
                setFrame(frames.frame(source.me),frames.seed(source.me)) },
                LinearLayout.LayoutParams(ui.dp(56),ui.dp(56)).apply { rightMargin=ui.dp(14) })
            addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
                addView(ui.text(name,18f,bold=true))
                handle?.let { addView(ui.text("@$it",14f,secondary=true)) } },
                LinearLayout.LayoutParams(0,-2,1f))
            addView(ImageView(activity).apply { setImageDrawable(ui.icon("back",ui.muted));rotation=180f },LinearLayout.LayoutParams(ui.dp(18),ui.dp(18)))
        },LinearLayout.LayoutParams(-1,-2).apply { setMargins(ui.dp(16),0,ui.dp(16),ui.dp(8)) })
        group(R.string.settings_group_talk,if(com.skammessenger.Store.play(activity))listOf("chats","notifications") else listOf("chats","notifications","spaces"))
        // The devices stand in «Безопасность» only again (its row there opens them).
        // «Резервная копия» stands in «Безопасность» now (its row there opens the phrase).
        group(R.string.settings_group_privacy,listOf("privacy","security"))
        // No «Финансы» in the Google Play build: it has no wallet.
        if(f?.optBoolean("wallet")==true && com.skammessenger.Store.wallet(activity))group(R.string.settings_group_finance,listOf("finance"))
        group(R.string.settings_group_app,listOf("data","language","about","help"))
        when(f?.optString("role")) {
            "owner" -> group(R.string.settings_group_admin,listOf("reports","deletions","bans","admins","frameshop"))
            "admin" -> group(R.string.settings_group_admin,listOf("reports","bans"))
        }
        // No version line here - it is in «О приложении».
    }
    private fun group(title:Int,keys:List<String>) {
        content.addView(ui.text(activity.getString(title),13f,secondary=true).apply { setPadding(ui.dp(20),ui.dp(16),ui.dp(20),ui.dp(6)) })
        val card=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=ui.dp(18).toFloat() } }
        for((i,key) in keys.withIndex()) {
            val (icon,titleId,subId)=SECTIONS[key] ?: continue
            // A row says how it stands where that helps - notifications off in
            // Android, in red.
            val notificationsOff=key=="notifications" && !androidx.core.app.NotificationManagerCompat.from(activity).areNotificationsEnabled()
            // No description under a section - only how it stands, where it says something.
            val sub=when(key) {
                "reports" -> facts?.optString("reports")?.takeIf { it.isNotEmpty() }
                "deletions" -> facts?.optString("deletions")?.takeIf { it.isNotEmpty() }
                "notifications" -> if(notificationsOff)activity.getString(R.string.settings_notifications_off) else null
                // An account that opens without a code says so.
                "security" -> if(facts?.optBoolean("noCode")==true)activity.getString(R.string.settings_security_none) else null
                // The language in use, in its own words («Русский», «English»).
                "language" -> activity.resources.configuration.locales[0].let { l -> l.getDisplayLanguage(l).replaceFirstChar { it.titlecase(l) } }
                    .takeIf { it.isNotBlank() }
                else -> null
            }
            card.addView(LinearLayout(activity).apply {
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(14),ui.dp(11),ui.dp(14),ui.dp(11))
                background=ui.pressable(18,android.graphics.Color.TRANSPARENT);isClickable=true;contentDescription=activity.getString(titleId)
                setOnClickListener { if(TwoPane.choose(key))source.open(key) }
                addView(ImageView(activity).apply { setImageDrawable(ui.icon(icon,android.graphics.Color.WHITE));setPadding(ui.dp(7),ui.dp(7),ui.dp(7),ui.dp(7))
                    background=GradientDrawable().apply { setColor(TILES[key] ?: ui.surface2);cornerRadius=ui.dp(10).toFloat() } },
                    LinearLayout.LayoutParams(ui.dp(34),ui.dp(34)).apply { rightMargin=ui.dp(12) })
                addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
                    addView(ui.text(activity.getString(titleId),16f));sub?.let { addView(ui.text(it,13f,secondary=true).apply { if(notificationsOff)setTextColor(ui.danger) }) } },LinearLayout.LayoutParams(0,-2,1f))
            })
            if(i<keys.lastIndex)card.addView(View(activity).apply { setBackgroundColor(NativeChatListView.SEP) },
                LinearLayout.LayoutParams(-1,maxOf(1,ui.dp(1)/2)).apply { leftMargin=ui.dp(60) })
        }
        content.addView(card,LinearLayout.LayoutParams(-1,-2).apply { setMargins(ui.dp(16),0,ui.dp(16),0) })
    }
    /** The sections the query names (in their title, their line or what is inside them), or «Ничего не найдено». */
    private fun results(f:JSONObject?) {
        val keys=buildList {
            add("profile");addAll(listOf("chats","notifications","spaces","privacy","security").filter { it!="spaces" || !com.skammessenger.Store.play(activity) })
            if(f?.optBoolean("wallet")==true && com.skammessenger.Store.wallet(activity))add("finance")
            addAll(listOf("data","language","about","help"))
            when(f?.optString("role")) { "owner" -> addAll(listOf("reports","deletions","bans","admins","frameshop"));"admin" -> addAll(listOf("reports","bans")) }
        }
        val q=query.lowercase()
        val found=keys.filter { key ->
            val words=if(key=="profile")activity.getString(R.string.settings_account)+" "+activity.getString(R.string.settings_account_sub)
                else SECTIONS[key]?.let { (_,t,sub) -> activity.getString(t)+" "+activity.getString(sub) }.orEmpty()
            // «Безопасность» holds «Резервная копия»: its words find it too.
            val backup=if(key=="security")" "+activity.getString(R.string.settings_backup)+" "+activity.getString(R.string.settings_kw_backup) else ""
            (words+" "+(KEYWORDS[key]?.let { activity.getString(it) } ?: "")+backup).lowercase().contains(q)
        }
        if(found.isEmpty()) { content.addView(ui.text(activity.getString(R.string.settings_search_none),15f,secondary=true).apply { gravity=Gravity.CENTER;setPadding(ui.dp(24),ui.dp(24),ui.dp(24),0) });return }
        if(found.first()=="profile") {
            val card=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=ui.dp(18).toFloat() } }
            card.addView(ui.text(activity.getString(R.string.settings_account),16f).apply { setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(14));background=ui.pressable(18,android.graphics.Color.TRANSPARENT)
                isClickable=true;setOnClickListener { if(TwoPane.choose("profile"))source.open("profile") } })
            content.addView(card,LinearLayout.LayoutParams(-1,-2).apply { setMargins(ui.dp(16),0,ui.dp(16),ui.dp(8)) })
        }
        val rest=found.filter { it!="profile" }
        if(rest.isNotEmpty())group(R.string.settings_search_found,rest)
    }

    override fun close() {
        stopPhotoSignal?.invoke();stopPhotoSignal=null
        if(!closed.compareAndSet(false,true))return
        TwoPane.rootClosed()
        frames.closed=true
        val finish={ stopWatch();stopInsets();(cover.parent as? ViewGroup)?.removeView(cover);onClosed() }
        if(Looper.myLooper()==Looper.getMainLooper())finish() else main.post { finish() }
    }
}
