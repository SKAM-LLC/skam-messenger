package com.skammessenger.history

import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.json.JSONObject
import com.skammessenger.R
import com.skammessenger.chats.AvatarTone
import com.skammessenger.chats.ChatAvatarView
import com.skammessenger.wallet.WalletUi
import java.io.Closeable

/** A start screen the page asks natively before any account is open (NativeTextPlugin.welcome): its state from the page, its
 * taps back to it. */
internal interface NativeStartScreen:Closeable { fun update(next:JSONObject) }

/** The start page of the accounts on this phone (public/js/accounts-page.js)
 * natively - a card per visible account (its letter, name, @handle, «Вы вышли из аккаунта» under one signed out of),
 * «Добавить аккаунт» and «Войти по коду» when the page offers them. State: {screen:"accounts", cards:[{id,name,handle,out}],
 * add, byCode}; [act] gets "open" {index}, "add" and "byCode" - the page opens the account as from its own card. Main thread. */
internal class NativeAccountsStartScreen private constructor(private val activity:ComponentActivity,private var state:JSONObject,
                                                             private val act:(String,JSONObject)->Unit,private val onClosed:()->Unit):NativeStartScreen {
    private val ui=WalletUi(activity)
    private val content=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
    private var closed=false
    private var busyUntil=0L
    private var shown:Closeable?=null
    private val view=FrameLayout(activity).apply {
        isSaveEnabled=false;setBackground(ui.background())
        addView(ScrollView(activity).apply {
            isFillViewport=true;isSaveEnabled=false
            addView(NativeEntryColumn(activity,ui.dp(560),content),ViewGroup.LayoutParams(-1,-2))
        },FrameLayout.LayoutParams(-1,-1))
    }.also { NativeEntryUi.insetPadding(it,content,ui.dp(24),ui.dp(48),ui.dp(24),ui.dp(28)) }
    private val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_DESTROY)close() }

    private fun tap(kind:String,data:JSONObject=JSONObject()) {
        val now=android.os.SystemClock.elapsedRealtime()
        if(closed || now<busyUntil)return
        busyUntil=now+1500 // As the page's cards: one tap at a time while the account opens.
        act(kind,data)
    }
    private fun card(letter:String,tone:Pair<Int,Int>?,title:String,lines:List<Pair<String,Boolean>>,run:()->Unit)=LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;background=ui.pressable(20,ui.surface)
        setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(14));isClickable=true;isFocusable=true;setOnClickListener { run() }
        val side=ui.dp(48)
        if(tone!=null) addView(ChatAvatarView(activity,ui.titleFont).apply { set(letter,tone,null) },LinearLayout.LayoutParams(side,side))
        else addView(ui.text("+",24f,true).apply {
            gravity=Gravity.CENTER;setTextColor(ui.accent);background=ui.card(24,ui.surface2) },LinearLayout.LayoutParams(side,side))
        addView(LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(14),0,0,0)
            addView(ui.text(title,17f,true).apply { maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END })
            for((line,accent) in lines)addView(ui.text(line,14f,secondary=!accent).apply {
                maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END;if(accent)setTextColor(ui.accent) })
        },LinearLayout.LayoutParams(0,-2,1f))
        contentDescription=(listOf(title)+lines.map { it.first }).joinToString(", ")
    }
    private fun render() {
        content.removeAllViews()
        // UI audit 2026-11-01: the mark in the theme's accent («Мята» keeps the drawable's own green).
        content.addView(ImageView(activity).apply { setImageResource(R.drawable.skam_launch_mark);importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            if(ui.theme.gradient)imageTintList=android.content.res.ColorStateList.valueOf(ui.accent) },
            LinearLayout.LayoutParams(ui.dp(56),ui.dp(56)))
        content.addView(NativeEntryUi.heading(ui.text(activity.getString(R.string.accounts_start_title),26f,true)),
            LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(18);bottomMargin=ui.dp(6) })
        content.addView(ui.text(activity.getString(R.string.accounts_start_lead),16f,secondary=true),LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=ui.dp(20) })
        val cards=state.optJSONArray("cards")
        val count=minOf(cards?.length() ?: 0,3)
        for(i in 0 until count) {
            val c=cards!!.optJSONObject(i) ?: continue
            val name=c.optString("name").take(40).ifBlank { "SKAM" }
            val handle=c.optString("handle").take(32)
            val lines=buildList {
                if(handle.isNotEmpty())add("@$handle" to false)
                if(c.optBoolean("out"))add(activity.getString(R.string.accounts_start_signed_out) to true)
            }
            val letter=name.trim().codePoints().findFirst().let { if(it.isPresent)String(Character.toChars(it.asInt)).uppercase() else "S" }
            content.addView(card(letter,AvatarTone.colors(c.optString("id").ifEmpty { name }),name,lines) { tap("open",JSONObject().put("index",i)) },
                LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=ui.dp(10) })
        }
        if(state.optBoolean("add"))content.addView(card("",null,activity.getString(R.string.accounts_start_add),emptyList()) { tap("add") },
            LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=ui.dp(10) })
        if(state.optBoolean("byCode"))content.addView(ui.text(activity.getString(R.string.accounts_start_by_code),15f).apply {
            setTextColor(ui.accent);gravity=Gravity.CENTER;setPadding(0,ui.dp(14),0,ui.dp(14));isClickable=true;isFocusable=true
            setOnClickListener { tap("byCode") }
        },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(6) })
    }
    override fun update(next:JSONObject) { if(closed)return;state=next;busyUntil=0L;render() }
    override fun close() {
        if(closed)return
        closed=true
        listOf<() -> Unit>({ shown?.close() },{ activity.lifecycle.removeObserver(observer) },{ onClosed() }).forEach { try { it() } catch(_:Exception) { } }
        shown=null
    }
    /** Back leaves the app, as on the page's start page: the window's back has closed it, so it is shown again. */
    private fun showWindow(again:Boolean=false) {
        (view.parent as? ViewGroup)?.removeView(view)
        // The first screen appears in place; shown again after Back, it is simply there.
        shown=NativeSecureWindow.of(activity,if(again)0 else R.style.SkamFirstWindow).show(view) { if(!closed) { shown=null;showWindow(again=true);activity.moveTaskToBack(true) } }
    }

    companion object {
        fun show(activity:ComponentActivity,state:JSONObject,act:(String,JSONObject)->Unit,onClosed:()->Unit):NativeAccountsStartScreen {
            demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
            return NativeAccountsStartScreen(activity,state,act,onClosed).also { it.render();activity.lifecycle.addObserver(it.observer);it.showWindow() }
        }
    }
}
