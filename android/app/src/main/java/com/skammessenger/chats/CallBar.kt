package com.skammessenger.chats

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** What a call bar says: [text] on it («Анна · 01:23»), [label] for TalkBack, the microphone off, the call over. */
internal data class CallLook(val text:String,val label:String,val muted:Boolean,val ended:Boolean)

/** A minimised call is a mint bar under the header of every screen (SKAM's own call spec): the screens
 * keep a [CallSlot] under their header, and while a call is minimised every slot stands open (52 dp) with the same bar, so
 * a switch between tabs or screens changes only what is under it. The call screen owns the bar while it shows it. Main thread. */
internal object CallBar {
    private val slots=java.util.Collections.newSetFromMap(java.util.WeakHashMap<CallSlot,Boolean>())
    /** The slots stand open (a minimised call). */
    var open=false; private set
    private var look:CallLook?=null
    private var owner:Any?=null
    private var onExpand:()->Unit={}
    private var onHangup:()->Unit={}

    fun attach(slot:CallSlot) { slots.add(slot);look?.let { slot.bar.set(it,false) };slot.snap(open) }
    fun detach(slot:CallSlot) { slots.remove(slot) }
    /** [owner]'s call minimised: every slot opens (sliding where it is seen when [animated]). */
    fun show(owner:Any,look:CallLook,expand:()->Unit,hangup:()->Unit,animated:Boolean) {
        this.owner=owner;this.look=look;onExpand=expand;onHangup=hangup
        val was=open;open=true
        for(s in slots.toList()) { s.bar.set(look,false);if(!was) { if(animated && s.isShown)s.slide(true) else s.snap(true) } }
    }
    fun update(owner:Any,look:CallLook) {
        if(this.owner!==owner)return
        this.look=look
        for(s in slots.toList())s.bar.set(look,true)
    }
    /** The slots close (sliding where seen when [animated]). */
    fun hide(owner:Any,animated:Boolean) {
        if(this.owner!==owner)return
        this.owner=null;onExpand={};onHangup={}
        if(!open)return
        open=false
        for(s in slots.toList()) { if(animated && s.isShown)s.slide(false) else s.snap(false) }
        look=null
    }
    internal fun expand() { if(open)onExpand() }
    internal fun hangup() { if(open)onHangup() }

    /** The slot of the screen on top of [content] - the highest full opaque screen that is not [skip]ped - or null when that
     * screen has none (the call shows its own small bar then). */
    fun target(content:ViewGroup,skip:(View)->Boolean):CallSlot? {
        val screen=topScreen(content,skip) ?: return null
        return slots.firstOrNull { it.isAttachedToWindow && it.isShown && screenOf(it)===screen }
    }
    private fun topScreen(content:ViewGroup,skip:(View)->Boolean):View? {
        val children=(0 until content.childCount).map { content.getChildAt(it) }
        val order=children.withIndex().sortedWith(compareBy({ it.value.z },{ it.index })).asReversed()
        for((_,v) in order) {
            if(skip(v) || CallDepth.isShade(v) || v.visibility!=View.VISIBLE || v.alpha<=0f)continue
            if(v.width<content.width*.9f || v.height<content.height*.6f)continue
            val bg=v.background
            if((bg is ColorDrawable && bg.alpha==255))return v
        }
        return null
    }
    /** The full screen [view] is drawn in (a child of the activity's content). */
    fun screenOf(view:View):View? {
        var v:View=view
        while(true) {
            val p=v.parent as? ViewGroup ?: return null
            if(p.id==android.R.id.content)return v
            v=p
        }
    }
}

/** The place for the call bar under a screen's header: closed it takes no room; open it is 52 dp (the bar 44 dp, 8 dp from
 * the sides). [steady]: a tab's slot - its bar stands still while the tabs page under it. A voice message
 * playing has its bar here too, under the call's ([VoiceBar]), opening and closing the same way. */
internal class CallSlot(context:Context,private val steady:Boolean=false):FrameLayout(context) {
    private val dp=context.resources.displayMetrics.density
    private val full=(52*dp).toInt()
    val bar=CallBarView(context,compact=false)
    private var open=0f
    private var anim:ValueAnimator?=null
    val voice=VoiceBarView(context)
    private var voiceOpen=0f
    private var voiceAnim:ValueAnimator?=null
    private var observer:ViewTreeObserver?=null
    private val steadier=ViewTreeObserver.OnPreDrawListener { keepSteady();true }
    init {
        isSaveEnabled=false;clipChildren=true
        addView(bar,LayoutParams(-1,(44*dp).toInt()).apply { setMargins((8*dp).toInt(),(4*dp).toInt(),(8*dp).toInt(),0) })
        bar.visibility=View.INVISIBLE
        addView(voice,LayoutParams(-1,(44*dp).toInt()).apply { setMargins((8*dp).toInt(),(4*dp).toInt(),(8*dp).toInt(),0) })
        voice.visibility=View.INVISIBLE
    }
    override fun onMeasure(widthSpec:Int,heightSpec:Int) {
        super.onMeasure(widthSpec,MeasureSpec.makeMeasureSpec(2*full,MeasureSpec.EXACTLY))
        setMeasuredDimension(measuredWidth,Math.round(full*open)+Math.round(full*voiceOpen))
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        CallBar.attach(this);VoiceBar.attach(this)
        if(steady)viewTreeObserver.also { observer=it }.addOnPreDrawListener(steadier)
    }
    override fun onDetachedFromWindow() {
        CallBar.detach(this);anim?.cancel();anim=null;VoiceBar.detach(this);voiceAnim?.cancel();voiceAnim=null
        observer?.let { o -> if(o.isAlive)o.removeOnPreDrawListener(steadier) };observer=null
        super.onDetachedFromWindow()
    }
    private fun keepSteady() { val root=CallBar.screenOf(this) ?: return;val tx=-root.translationX;if(bar.translationX!=tx) { bar.translationX=tx;voice.translationX=tx } }
    private fun setOpen(v:Float) {
        open=v
        bar.visibility=if(v>0f)View.VISIBLE else View.INVISIBLE
        voice.translationY=full*v // The voice bar stands under the call's.
        requestLayout()
    }
    private fun setVoiceOpen(v:Float) {
        voiceOpen=v
        voice.visibility=if(v>0f)View.VISIBLE else View.INVISIBLE
        requestLayout()
    }
    /** The voice bar at once, open or closed. */
    fun snapVoice(shown:Boolean) {
        voiceAnim?.cancel();voiceAnim=null;voice.animate().cancel()
        voice.alpha=if(shown)1f else 0f
        setVoiceOpen(if(shown)1f else 0f)
    }
    /** The voice bar opening or closing as the call's does ([slide]). */
    fun slideVoice(shown:Boolean) {
        if(!Motion.enabled() || !isShown) { snapVoice(shown);return }
        voiceAnim?.cancel();voice.animate().cancel()
        voiceAnim=VoiceSlotMotion.animator(voiceOpen,if(shown)1f else 0f,::setVoiceOpen).also { it.start() }
        if(shown) { voice.alpha=0f;voice.animate().alpha(1f).setStartDelay(180).setDuration(160).start() }
        else voice.animate().alpha(0f).setStartDelay(0).setDuration(120).start()
    }
    /** At once, open or closed. */
    fun snap(shown:Boolean) {
        anim?.cancel();anim=null;bar.animate().cancel()
        bar.alpha=if(shown)1f else 0f
        setOpen(if(shown)1f else 0f)
    }
    /** Opening: the room opens in 300 ms and the bar shows in 160 ms after 180 ms; closing: the bar goes in 120 ms and the
     * room in 240 ms. */
    fun slide(shown:Boolean) {
        if(!Motion.enabled() || !isShown) { snap(shown);return }
        anim?.cancel();bar.animate().cancel()
        val from=open;val to=if(shown)1f else 0f
        anim=ValueAnimator.ofFloat(from,to).apply {
            duration=if(shown)300 else 240;interpolator=if(shown)CallMotion.ease else CallMotion.leave
            addUpdateListener { setOpen(it.animatedValue as Float) }
            start()
        }
        if(shown) { bar.alpha=0f;bar.animate().alpha(1f).setStartDelay(180).setDuration(160).start() }
        else bar.animate().alpha(0f).setStartDelay(0).setDuration(120).start()
    }
    /** Where its bar stands once open, in [view]'s coordinates ([view]: a full screen beside this one's, as the call's
     * cover). Read without the screens' momentary scale (the app drawn back under the call): where the bar will be. */
    fun barRectIn(view:View):RectF {
        val root=CallBar.screenOf(this) as? ViewGroup
        if(root!=null && root.parent===view.parent) {
            val r=android.graphics.Rect(0,0,width,height)
            root.offsetDescendantRectToMyCoords(this,r)
            val left=root.left+(if(steady)0f else root.translationX)+r.left-view.left-view.translationX+8*dp
            val top=root.top+root.translationY+r.top-view.top-view.translationY+4*dp
            return RectF(left,top,left+width-16*dp,top+44*dp)
        }
        val me=IntArray(2);getLocationOnScreen(me)
        val there=IntArray(2);view.getLocationOnScreen(there)
        val shift=if(steady)(CallBar.screenOf(this)?.translationX ?: 0f) else 0f
        val left=me[0]-there[0]-shift+8*dp;val top=me[1]-there[1]+4*dp
        return RectF(left,top,left+width-16*dp,top+44*dp)
    }
}

/** The bar itself: an equaliser (or the microphone crossed out), «Имя · 01:23», «Вернуться» and the end button. [compact]:
 * the call's own small bar at the top of a screen without a slot (no «Вернуться», its words at most 60 % of the width). */
internal class CallBarView(context:Context,private val compact:Boolean):LinearLayout(context) {
    private val ui=WalletUi(context)
    private var ink=CallMotion.MINT_INK
    private val ground=GradientDrawable().apply { setColor(CallMotion.MINT);cornerRadius=14*context.resources.displayMetrics.density }
    private val eq=Equalizer(context)
    private val mic=ImageView(context).apply { importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val text=TextView(context).apply { typeface=ui.titleFont;textSize=15f;maxLines=1;ellipsize=TextUtils.TruncateAt.END;fontFeatureSettings="tnum"
        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val back=TextView(context).apply { typeface=ui.mediumFont;textSize=13.5f;alpha=.8f;maxLines=1;ellipsize=TextUtils.TruncateAt.END;text=context.getString(R.string.call_bar_return)
        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    // UI audit 2026-11-01: the disc and the press in the theme's ink on the accent (they were «Мята»'s).
    private val endDisc=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor((ui.accentInk and 0xffffff) or 0x29000000) }
    private val endIcon=ImageView(context).apply { scaleType=ImageView.ScaleType.CENTER_INSIDE;background=endDisc }
    private val face=LinearLayout(context).apply {
        orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;isClickable=true;isFocusable=true
        setPadding(ui.dp(14),0,ui.dp(6),0)
        background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf((ui.accentInk and 0xffffff) or 0x22000000),null,GradientDrawable().apply { setColor(-1);cornerRadius=14*context.resources.displayMetrics.density })
        setOnClickListener { if(look?.ended==false)(onTap ?: CallBar::expand)() }
    }
    private val end=FrameLayout(context).apply {
        isClickable=true;isFocusable=true;contentDescription=context.getString(R.string.chats_call_hangup)
        setOnClickListener { if(look?.ended==false)(onEnd ?: CallBar::hangup)() }
        addView(endIcon,FrameLayout.LayoutParams(ui.dp(30),ui.dp(30),Gravity.CENTER))
    }
    /** The compact bar's own taps (the slots' bars go through [CallBar]). */
    var onTap:(()->Unit)?=null
    var onEnd:(()->Unit)?=null
    private var look:CallLook?=null
    private var tint:ValueAnimator?=null
    init {
        orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;isSaveEnabled=false;background=ground
        face.addView(eq,LayoutParams(ui.dp(14),ui.dp(14)))
        face.addView(mic,LayoutParams(ui.dp(18),ui.dp(18)))
        face.addView(text,LayoutParams(if(compact)-2 else 0,-2,if(compact)0f else 1f).apply { leftMargin=ui.dp(10) })
        if(!compact)face.addView(back,LayoutParams(-2,-2).apply { leftMargin=ui.dp(8) })
        addView(face,LayoutParams(if(compact)-2 else 0,-1,if(compact)0f else 1f))
        addView(end,LayoutParams(ui.dp(44),ui.dp(44)))
        if(compact)text.maxWidth=(context.resources.displayMetrics.widthPixels*.6f).toInt()
        paint(CallMotion.MINT,CallMotion.MINT_INK)
    }
    private fun paint(fill:Int,color:Int) {
        ground.setColor(fill);ink=color
        text.setTextColor(color);back.setTextColor(color);eq.color=color
        mic.setImageDrawable(runCatching { ui.icon("mic-off",color) }.getOrNull())
        endIcon.setImageDrawable(runCatching { ui.icon("phone-end",color) }.getOrNull());endIcon.setPadding(ui.dp(6),ui.dp(6),ui.dp(6),ui.dp(6))
    }
    /** What it shows; [animated]: the turn to «over» fades its colours in 200 ms (else at once). */
    fun set(next:CallLook,animated:Boolean) {
        val before=look;look=next
        if(text.text.toString()!=next.text)text.text=next.text
        face.contentDescription=next.label
        eq.visibility=if(next.muted || next.ended)View.GONE else View.VISIBLE
        mic.visibility=if(next.muted && !next.ended)View.VISIBLE else View.GONE
        back.visibility=if(next.ended)View.GONE else View.VISIBLE
        end.visibility=if(next.ended)View.INVISIBLE else View.VISIBLE
        val endedNow=next.ended && before?.ended!=true
        val liveAgain=!next.ended && (before==null || before.ended)
        if(endedNow) {
            tint?.cancel()
            if(animated && Motion.enabled() && isShown) {
                val colors=ArgbEvaluator()
                tint=ValueAnimator.ofFloat(0f,1f).apply { duration=200
                    addUpdateListener { val f=it.animatedValue as Float
                        paint(colors.evaluate(f,CallMotion.MINT,CallMotion.ENDED) as Int,colors.evaluate(f,CallMotion.MINT_INK,CallMotion.ENDED_INK) as Int) }
                    start() }
            } else paint(CallMotion.ENDED,CallMotion.ENDED_INK)
            if(isShown)announceForAccessibility(next.text)
        } else if(liveAgain) { tint?.cancel();paint(CallMotion.MINT,CallMotion.MINT_INK) }
    }
    override fun onDetachedFromWindow() { tint?.cancel();super.onDetachedFromWindow() }

    /** Three small bars going up and down (900 ms, a third apart) while the call talks. */
    class Equalizer(context:Context):View(context) {
        private val dp=context.resources.displayMetrics.density
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        private val box=RectF()
        var color:Int=CallMotion.MINT_INK
            set(value) { field=value;paint.color=value;invalidate() }
        init { importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO;paint.color=color }
        override fun onDraw(canvas:Canvas) {
            val moving=Motion.enabled()
            val t=SystemClock.uptimeMillis()
            val w=3f*dp;val gap=2f*dp
            val left=(width-(3*w+2*gap))/2f
            for(i in 0..2) {
                val p=if(moving)(((t+300L*i)%900L)/900f) else .5f-.15f*i
                val f=(1f-Math.cos(p*2*Math.PI).toFloat())/2f
                val h=(4f+10f*f)*dp
                val x=left+i*(w+gap)
                box.set(x,height-h,x+w,height.toFloat())
                canvas.drawRoundRect(box,w/2,w/2,paint)
            }
            if(moving)postInvalidateOnAnimation()
        }
    }
}
