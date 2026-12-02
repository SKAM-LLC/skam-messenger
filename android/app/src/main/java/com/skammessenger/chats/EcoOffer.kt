package com.skammessenger.chats

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.skammessenger.R

/** The battery reached the eco threshold while SKAM is in front - a card at the bottom of the screen offers
 * the eco mode: «Включить» turns it on at once, «Не сейчас» or 15 s leave it off. [answer] once, on Main (true: enable).
 * The same card offers the fingerprint sign-in after a PIN opening ([offer], 2026-11-27). */
internal class EcoOffer private constructor(private val activity:Activity,title:String,words:String?,private val tag:String,private val answer:(Boolean)->Unit) {
    companion object {
        fun show(activity:Activity,level:Int,answer:(Boolean)->Unit):EcoOffer? =
            runCatching { EcoOffer(activity,activity.getString(R.string.eco_offer_title),activity.getString(R.string.eco_offer_text,level),"eco offer",answer) }.getOrNull()
        /** Another offer on the same card: [title], [words] under it (none: the title alone), «Не сейчас» / «Включить». */
        fun offer(activity:Activity,title:String,words:String?,tag:String,answer:(Boolean)->Unit):EcoOffer? =
            runCatching { EcoOffer(activity,title,words,tag,answer) }.getOrNull()
    }
    private var holder:FrameLayout?=null
    private var answered=false

    init {
        val decor=activity.window.decorView as ViewGroup
        val d=activity.resources.displayMetrics.density
        fun dp(v:Float)=(v*d).toInt()
        val theme=SkamTheme.current(activity)
        fun label(words:String,size:Float,color:Int)=TextView(activity).apply { text=words;setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP,size)
            runCatching { typeface=com.skammessenger.wallet.AppFonts.get(activity,R.font.tone_golos_medium) } }
        fun button(words:String,primary:Boolean,tap:()->Unit)=label(words,15f,if(primary)theme.accent else theme.muted).apply {
            setPadding(dp(14f),dp(10f),dp(14f),dp(10f));isClickable=true;isFocusable=true
            background=GradientDrawable().apply { cornerRadius=dp(18f).toFloat();setColor(android.graphics.Color.TRANSPARENT) }
            foreground=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf((theme.accent and 0xffffff) or 0x33000000),null,
                GradientDrawable().apply { cornerRadius=dp(18f).toFloat();setColor(android.graphics.Color.WHITE) })
            setOnClickListener { tap() } }
        val card=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;elevation=dp(12f).toFloat()
            background=GradientDrawable().apply { cornerRadius=dp(22f).toFloat();setColor(theme.surface2);setStroke(maxOf(1,dp(1f)),theme.line) }
            setPadding(dp(18f),dp(14f),dp(8f),dp(6f))
            accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
            addView(label(title,16f,theme.ink))
            if(!words.isNullOrEmpty())addView(label(words,14f,theme.muted).apply { setPadding(0,dp(4f),dp(10f),dp(4f)) })
            addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.END
                addView(button(activity.getString(R.string.eco_offer_later),false) { finish(false) })
                addView(button(activity.getString(R.string.eco_offer_enable),true) { finish(true) }) },LinearLayout.LayoutParams(-1,-2))
        }
        holder=FrameLayout(activity).apply { translationZ=1000f
            addView(card,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM).apply { bottomMargin=dp(132f);leftMargin=dp(16f);rightMargin=dp(16f) }) }
        decor.addView(holder,ViewGroup.LayoutParams(-1,-1))
        holder?.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v:View) {}
            override fun onViewDetachedFromWindow(v:View) { if(!answered)android.util.Log.w("SKAM","$tag: removed from the screen by "+
                Throwable().stackTrace.drop(1).take(8).joinToString(" < ") { it.className.substringAfterLast('.')+"."+it.methodName }) }
        })
        // The holder lets touches through around the card (the screen under it stays usable).
        holder?.isClickable=false
        if(Motion.enabled()) { card.alpha=0f;card.translationY=dp(16f).toFloat();card.animate().alpha(1f).translationY(0f).setDuration(220).start() }
        card.postDelayed({ finish(false) },15_000)
    }
    /** Still on the screen (another hand may have taken it off: the plugin then offers again later). */
    fun shown()=!answered && holder?.isAttachedToWindow==true
    /** Gone without an answer (SKAM closed, a lock). */
    fun close() { if(answered)return;answered=true;android.util.Log.w("SKAM","$tag: closed without an answer");remove() }
    private fun finish(enable:Boolean) {
        if(answered)return
        answered=true;android.util.Log.w("SKAM","$tag: answered enable=$enable");remove();answer(enable)
    }
    private fun remove() { holder?.let { (it.parent as? ViewGroup)?.removeView(it) };holder=null }
}
