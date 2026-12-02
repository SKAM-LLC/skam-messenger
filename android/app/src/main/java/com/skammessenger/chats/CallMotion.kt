package com.skammessenger.chats

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator

/** The curves, the colours of the call
 * bar and the small pieces the call screen, the bar and the floating circle share. Main thread. */
internal object CallMotion {
    /** skam_ease: things arriving and moving into place. */
    val ease:Interpolator=PathInterpolator(.32f,.72f,0f,1f)
    /** skam_leave: things going away. */
    val leave:Interpolator=PathInterpolator(.4f,0f,1f,1f)
    /** Only the floating circle settling at an edge: a slight overshoot. */
    val spring:Interpolator=PathInterpolator(.34f,1.4f,.64f,1f)
    /** The avatar's rings while it rings. */
    val ringOut:Interpolator=PathInterpolator(.2f,.6f,.4f,1f)
    /** The theme's accent and the text on it. */
    val MINT get()=SkamTheme.now.accent
    val MINT_INK get()=SkamTheme.now.accentInk
    const val ENDED=0xFF3A2422.toInt()
    const val ENDED_INK=0xFFFFD9D4.toInt()
    const val DANGER=0xFFFF6A5E.toInt()
    /** A call's running time as the call logic writes it (mm:ss; minutes may pass 99). */
    private val TIME=Regex("^\\d{1,4}:\\d{2}$")
    fun isTime(status:String)=TIME.matches(status)

    /** [block] once, right before [view]'s window draws next (laid out by then). */
    fun beforeDraw(view:View,block:()->Unit) {
        val observer=view.viewTreeObserver
        observer.addOnPreDrawListener(object:ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw():Boolean {
                val live=if(observer.isAlive)observer else view.viewTreeObserver
                runCatching { live.removeOnPreDrawListener(this) }
                block();return true
            }
        })
        view.invalidate()
    }
    fun lerp(a:Float,b:Float,f:Float)=a+(b-a)*f
}

/** Where the call was asked from (the phone button tapped, the floating circle), on the screen: the call screen opens as a
 * circle out of it. Taken once; older than 3 s it is not used (a call that started much later came from elsewhere). */
internal object CallOrigin {
    private var at:PointF?=null
    private var stamp=0L
    fun mark(view:View) {
        val loc=IntArray(2);view.getLocationOnScreen(loc)
        markScreen(loc[0]+view.width/2f,loc[1]+view.height/2f)
    }
    fun markScreen(x:Float,y:Float) { at=PointF(x,y);stamp=SystemClock.uptimeMillis() }
    /** The point inside [view] (its own coordinates), or null. */
    fun take(view:View):PointF? {
        val p=at ?: return null;at=null
        if(SystemClock.uptimeMillis()-stamp>3000)return null
        val loc=IntArray(2);view.getLocationOnScreen(loc)
        return PointF(p.x-loc[0],p.y-loc[1])
    }
    fun forget() { at=null }
}

/** The app under a full call screen: it draws back to 0.94 and darkens to 55 % while the call covers it, and comes back as
 * the call shrinks into its bar or goes. Every screen drawn under [cover] scales about one point of the window (the middle,
 * 40 % down), so the app shrinks as one picture; a shade right under the cover darkens it. */
internal class CallDepth(private val cover:View) {
    companion object {
        private const val SCALE=.06f
        private const val DARK=.45f
        /** The shades: never taken for a screen (the call bar's place). */
        private val shades=java.util.Collections.newSetFromMap(java.util.WeakHashMap<View,Boolean>())
        fun isShade(v:View)=v in shades
    }
    var value=0f; private set
    private var anim:ValueAnimator?=null
    private var shade:View?=null
    private val scaled=java.util.Collections.newSetFromMap(java.util.WeakHashMap<View,Boolean>())

    /** To [target] (0 at rest, 1 under the call) in [ms]; at once with the phone's animations off. */
    fun to(target:Float,ms:Long,curve:Interpolator=CallMotion.ease) {
        anim?.cancel();anim=null
        if(!Motion.enabled() || !cover.isAttachedToWindow || ms<=0) { apply(target);return }
        apply(value)
        val from=value
        if(from==target) { apply(target);return }
        anim=ValueAnimator.ofFloat(0f,1f).apply {
            duration=ms;interpolator=curve
            addUpdateListener { apply(CallMotion.lerp(from,target,it.animatedValue as Float)) }
            start()
        }
    }
    fun now(target:Float) { anim?.cancel();anim=null;apply(target) }
    /** Its shade goes back right under the cover (the cover was raised over a screen opened meanwhile). */
    fun follow() { if(shade!=null)placeShade() }

    private fun apply(v:Float) {
        value=v
        val parent=cover.parent as? ViewGroup
        if(parent==null || v<=0f) { restore();return }
        placeShade();placeFloor(parent)
        shade?.alpha=DARK*v
        val s=1f-SCALE*v
        val px=parent.width/2f;val py=parent.height*.4f
        for(i in 0 until parent.indexOfChild(cover)) {
            val child=parent.getChildAt(i)
            if(child===shade || child===floor)continue
            child.pivotX=px-child.left-child.translationX;child.pivotY=py-child.top-child.translationY
            child.scaleX=s;child.scaleY=s;scaled.add(child)
        }
    }
    private fun placeShade() {
        val parent=cover.parent as? ViewGroup ?: return
        val made=shade ?: View(cover.context).apply {
            // A gradient, not a ColorDrawable: the app's «is a full screen here» checks never take it for one.
            background=GradientDrawable().apply { setColor(android.graphics.Color.BLACK) }
            alpha=0f;isClickable=false;isFocusable=false;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }.also { shade=it;shades.add(it) }
        made.translationZ=cover.translationZ
        if(made.parent===parent && parent.indexOfChild(made)==parent.indexOfChild(cover)-1)return
        (made.parent as? ViewGroup)?.removeView(made)
        parent.addView(made,parent.indexOfChild(cover),ViewGroup.LayoutParams(-1,-1))
    }
    /** Black under every screen while they are drawn back: the edge they leave shows no window background. */
    private var floor:View?=null
    private fun placeFloor(parent:ViewGroup) {
        val made=floor ?: View(cover.context).apply {
            background=GradientDrawable().apply { setColor(android.graphics.Color.BLACK) }
            isClickable=false;isFocusable=false;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }.also { floor=it;shades.add(it) }
        if(made.parent===parent && parent.indexOfChild(made)==0)return
        (made.parent as? ViewGroup)?.removeView(made)
        parent.addView(made,0,ViewGroup.LayoutParams(-1,-1))
    }
    private fun restore() {
        shade?.let { s -> (s.parent as? ViewGroup)?.removeView(s) };shade=null
        floor?.let { f -> (f.parent as? ViewGroup)?.removeView(f) };floor=null
        for(v in scaled) { v.scaleX=1f;v.scaleY=1f;if(Build.VERSION.SDK_INT>=28)v.resetPivot() }
        scaled.clear()
    }
    fun reset() { anim?.cancel();anim=null;value=0f;restore() }
}

/** Around an avatar: while the call rings, two rings go out from it to 1.7× and fade (1.8 s, the second half a turn later);
 * while it talks, a soft glow breathes (1.2 s). Drawn outside its own bounds: its parents do not clip children. */
internal class CallHalo(context:Context):View(context) {
    enum class Mode { NONE,RING,TALK }
    var mode=Mode.NONE
        set(value) { if(field!=value) { field=value;invalidate() } }
    private val start=SystemClock.uptimeMillis()
    private val dp=context.resources.displayMetrics.density
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE;color=CallMotion.MINT }
    init { importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    override fun onDraw(canvas:Canvas) {
        if(mode==Mode.NONE)return
        val moving=Motion.enabled()
        val t=if(moving)SystemClock.uptimeMillis()-start else 0L
        val r0=minOf(width,height)/2f;val cx=width/2f;val cy=height/2f
        when(mode) {
            Mode.RING -> for(k in 0..1) {
                val p=if(moving)((t+k*900L)%1800L)/1800f else .35f+k*.3f
                val e=CallMotion.ringOut.getInterpolation(p)
                paint.strokeWidth=2f*dp;paint.alpha=(255*.55f*.9f*(1f-e)).toInt()
                canvas.drawCircle(cx,cy,r0*(1f+.7f*e),paint)
            }
            Mode.TALK -> {
                val p=(t%1200L)/1200f
                val tri=if(p<.5f)p*2f else (1f-p)*2f
                val f=tri*tri*(3f-2f*tri)
                val spread=12f*dp*f
                if(spread<.5f)return finish(moving)
                paint.strokeWidth=spread;paint.alpha=(255*.5f*(1f-f)).toInt()
                canvas.drawCircle(cx,cy,r0+4f*dp+spread/2f,paint)
            }
            Mode.NONE -> Unit
        }
        finish(moving)
    }
    private fun finish(moving:Boolean) { if(moving && mode!=Mode.NONE)postInvalidateOnAnimation() }
}
