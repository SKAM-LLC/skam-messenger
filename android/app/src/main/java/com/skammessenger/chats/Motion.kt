package com.skammessenger.chats

import android.animation.ValueAnimator
import android.os.Build
import android.view.View
import android.view.animation.PathInterpolator

/** The page's screen motion natively (public/css/tone-v2.css,
 * style.css): a screen pushed over slides in from the right in --motion-view (280 ms) and back out in --motion-back
 * (240 ms) on the page's --ease, a sheet rises from the bottom (sheet-up), a menu pops in (context-in). With the phone's
 * animations off everything is instant, as the page's prefers-reduced-motion. Main thread. */
internal object Motion {
    private const val VIEW_MS=280L
    private const val BACK_MS=240L
    private const val SHEET_MS=300L
    private const val POP_MS=160L
    private val ease=PathInterpolator(.32f,.72f,0f,1f)
    /** A screen going back to the right and the one below coming back: the push's own even curve. An accelerate (.4,0,1,1)
     * started slowly, sped up sharply and ended at full speed, both screens stopping at once - a jolt half way, with no
     * slow frame behind it. */
    private val leave=PathInterpolator(.25f,.1f,.25f,1f)
    /** A screen pushed in and the one it covers. The
     * push felt too sharp at its start. The page's ease went two thirds of the way in its first fifth (4.2 times its mean
     * speed at the peak), and the curve 2.0.70 took instead (.2,0,0,1) was hardly softer - half the way in the first fifth,
     * 4 times the mean speed - then a long crawl. The css «ease» speeds up and settles evenly: 2.3 times the mean at most. */
    private val slide=PathInterpolator(.25f,.1f,.25f,1f)
    private const val PUSH_MS=300L
    /** The share of the push after which the screen below is wholly gone into its own ground (the new one is then at 85 %).
     * Dimmed only, the screen below
     * stayed readable in the strip beside the new one's edge - an avatar and a name cut in half - all the long settle. */
    private const val COVER_SHARE=.55f
    private val main=android.os.Handler(android.os.Looper.getMainLooper())

    /** Inside [instantly] (a lock, the activity going, a page reset, one chat replacing another): no motion at all. */
    private var still=0
    fun instantly(block:()->Unit) {
        still++
        try {
            // Slides already under way end now too (review 2026-10-21: a chat closed just before a lock).
            for((view,end) in pending.entries.toList()) { view.animate().cancel();end() }
            // A push still waiting for its screen's layout is in place at once.
            for(view in starting.keys.toList()) { starting.remove(view);view.translationX=0f }
            block()
        } finally { still-- }
    }
    private val pending=java.util.WeakHashMap<View,()->Unit>()
    /** The eco mode (EcoMode, a low battery) moves nothing too. */
    fun enabled():Boolean = still==0 && !EcoMode.active && (if(Build.VERSION.SDK_INT>=26) ValueAnimator.areAnimatorsEnabled() else true)
    /** A list's content stretches at its ends and springs back
     * (Android 12's stretch); before it the old glow would show, so there the list stops as before. */
    fun edge():Int = if(Build.VERSION.SDK_INT>=31) android.view.View.OVER_SCROLL_ALWAYS else android.view.View.OVER_SCROLL_NEVER
    /** Until when a screen slides (uptime ms). The moving avatar frames hold
     * their picture meanwhile (AvatarFrames), so a slide's frames draw no GL work and no layer of a sliding screen is drawn
     * again for them. */
    @Volatile var slidingUntil=0L
        private set
    private fun sliding(view:View,ms:Long) {
        val until=android.os.SystemClock.uptimeMillis()+(ms*scale(view)).toLong()+40
        if(until>slidingUntil)slidingUntil=until
    }
    private fun scale(view:View)=runCatching { android.provider.Settings.Global.getFloat(view.context.contentResolver,android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,1f) }.getOrDefault(1f).coerceIn(.1f,10f)
    private val tokens=java.util.WeakHashMap<View,Any>()
    private val shields=java.util.WeakHashMap<View,View>()
    /** A transparent layer over a leaving screen: no tap reaches it while it goes. */
    private fun shield(view:View) {
        val group=view as? android.view.ViewGroup ?: return
        if(shields[view]!=null)return
        val s=View(view.context).apply { isClickable=true;isFocusable=false }
        group.addView(s,android.view.ViewGroup.LayoutParams(-1,-1));shields[view]=s
    }
    private fun unshield(view:View) { shields.remove(view)?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) } }
    private fun width(view:View)=(view.width.takeIf { it>0 } ?: view.resources.displayMetrics.widthPixels).toFloat()
    private fun height(view:View)=(view.height.takeIf { it>0 } ?: view.resources.displayMetrics.heightPixels).toFloat()

    /** The screen each pushed screen covers, moved a third to the left meanwhile (the page's parallax: the screen below
     * goes to -32 % as the new one comes in, and back as it leaves). */
    private val unders=java.util.WeakHashMap<View,View>()
    private val watched=java.util.Collections.newSetFromMap(java.util.WeakHashMap<View,Boolean>())
    /** The opaque full screen right under [view] among its siblings (a transparent layer, the tab bar or a banner is not one). */
    private fun below(view:View):View? {
        val parent=view.parent as? android.view.ViewGroup ?: return null
        for(j in parent.indexOfChild(view)-1 downTo 0) {
            val v=parent.getChildAt(j)
            // A screen on its way out is not the one below (review 2026-10-21: its own slide was cancelled), nor a ground laid
            // under a screen coming in.
            if(v.visibility!=View.VISIBLE || v.width<parent.width*.9f || v.height<parent.height*.6f || tokens.containsKey(v) || v in backdrops.values)continue
            val bg=v.background
            if((bg is android.graphics.drawable.ColorDrawable && bg.alpha==255))return v
        }
        return null
    }
    /** The screen under a pushed one is kept from TalkBack while covered (it read the
     * settings home under its sections); given back when the screen over it goes. */
    private val muted=java.util.WeakHashMap<View,List<View>>()
    private fun hideBelow(view:View) {
        val parent=view.parent as? android.view.ViewGroup ?: return
        val hidden=ArrayList<View>()
        for(j in parent.indexOfChild(view)-1 downTo 0) {
            val v=parent.getChildAt(j)
            // Every whole screen under it (the settings home under a section, the tab's list under it), not bars or sheets.
            if(v.visibility!=View.VISIBLE || v.width<parent.width*.9f || v.height<parent.height*.6f)continue
            val ours=muted.values.any { v in it }
            if(v.importantForAccessibility==View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS && !ours)continue // hidden by its own owner
            v.importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS;hidden.add(v)
        }
        if(hidden.isNotEmpty())muted[view]=hidden
    }
    private fun showBelow(view:View) {
        val hidden=muted.remove(view) ?: return
        for(v in hidden) if(muted.values.none { v in it })v.importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }
    /** The whole screens under an opaque screen pushed over them are not
     * drawn while it stands there ([park], once its push is done); they are back before anything uncovers them ([unpark]:
     * its slide back, a finger carrying it, its removal). */
    private val parked=java.util.WeakHashMap<View,List<View>>()
    fun isParked(v:View)=parked.values.any { v in it }
    private fun solid(v:View)=(v.background as? android.graphics.drawable.ColorDrawable)?.alpha==255
    /** [view] hides all below it: its own ground is solid, or its first child's, whole and in place. */
    private fun opaque(view:View):Boolean {
        if(solid(view))return true
        val c=(view as? android.view.ViewGroup)?.getChildAt(0) ?: return false
        return c.visibility==View.VISIBLE && c.alpha>=1f && c.translationX==0f && c.width>=view.width && c.height>=view.height && solid(c)
    }
    private fun park(view:View) {
        if(parked.containsKey(view) || !view.isAttachedToWindow)return
        // A park posted at the end of a tab's
        // paging ran on the first frame of the next one - the tab now going hid the tab coming in under it, and with no
        // ground under them the going one left copies of itself behind. A tab going or paging hides nothing.
        if(leavingTab?.first===view || paging.let { it!=null && (it.first===view || it.second===view) })return
        val parent=view.parent as? android.view.ViewGroup ?: return
        if(view.visibility!=View.VISIBLE || view.translationX!=0f || view.alpha<1f || view.width<parent.width || view.height<parent.height || !opaque(view))return
        val hidden=ArrayList<View>()
        for(j in parent.indexOfChild(view)-1 downTo 0) {
            val v=parent.getChildAt(j)
            // Whole screens drawn under it only (not one leaving, not a layer standing over it by its height).
            if(v.visibility!=View.VISIBLE || v.width<parent.width*.9f || v.height<parent.height*.6f || v.z>view.z || tokens.containsKey(v) || v in backdrops.values)continue
            v.visibility=View.INVISIBLE;hidden.add(v)
        }
        if(hidden.isEmpty())return
        parked[view]=hidden
        // Whatever takes it away or hides it (a lock, an account change, a screen made anew) gives the ones below back at once.
        val tree=view.viewTreeObserver
        val guard=object:android.view.ViewTreeObserver.OnGlobalLayoutListener { override fun onGlobalLayout() {
            if(!parked.containsKey(view)) { if(tree.isAlive)tree.removeOnGlobalLayoutListener(this);return }
            // Hidden by a screen pushed over it is not taken away: what lies under it stays undrawn too.
            if(!view.isAttachedToWindow || view.parent!==parent || view.visibility!=View.VISIBLE && !isParked(view))unpark(view) } }
        tree.addOnGlobalLayoutListener(guard)
        // The window's own ground is not drawn under it either (one more fill of the whole screen each frame).
        if(parent.id==android.R.id.content)(view.context as? android.app.Activity)?.window?.let { w ->
            if(windowGround==null) { windowGround=java.lang.ref.WeakReference(w) to w.decorView.background;w.setBackgroundDrawable(null) } }
    }
    /** The window whose ground was taken away while something is parked, and that ground. */
    private var windowGround:Pair<java.lang.ref.WeakReference<android.view.Window>,android.graphics.drawable.Drawable?>?=null
    private fun unpark(view:View) {
        val hidden=parked.remove(view) ?: return
        for(v in hidden) if(v.visibility==View.INVISIBLE && !isParked(v))v.visibility=View.VISIBLE
        if(parked.isEmpty())windowGround?.let { (w,g) -> windowGround=null;w.get()?.setBackgroundDrawable(g) }
    }
    private fun release(view:View,animated:Boolean) {
        unpark(view)
        showBelow(view)
        drop(view)
        val under=unders.remove(view) ?: return
        if(tokens.containsKey(under))return // closing itself: its own slide owns it
        under.animate().cancel()
        // Back in step with the screen going off it (the same curve): it comes out of its ground as it is uncovered.
        if(animated && enabled() && under.isAttachedToWindow) { under.animate().translationX(0f).alpha(1f).setDuration(BACK_MS).setInterpolator(leave).start()
            shade(under,0,BACK_MS,leave) { unshade(under) } }
        else { under.translationX=0f;under.alpha=1f;unshade(under) }
    }
    /** [v]'s own empty ground laid over it at [getAlpha] (its foreground): the screen fades into its background, nothing
     * see-through - under a native screen lies the page with its own copy of the same lists. */
    private class Ground(v:View):android.graphics.drawable.Drawable() {
        private val own=v.background as? android.graphics.drawable.ColorDrawable
        private val ground:android.graphics.drawable.Drawable=own ?: ThemeGround(v.context)
        private var level=0
        override fun onBoundsChange(b:android.graphics.Rect) { if(ground!==own)ground.bounds=b }
        override fun draw(canvas:android.graphics.Canvas) {
            if(level<=0)return
            if(level>=255) { ground.draw(canvas);return }
            val b=bounds
            canvas.saveLayerAlpha(b.left.toFloat(),b.top.toFloat(),b.right.toFloat(),b.bottom.toFloat(),level)
            ground.draw(canvas);canvas.restore()
        }
        override fun setAlpha(alpha:Int) { if(level!=alpha) { level=alpha;invalidateSelf() } }
        override fun getAlpha()=level
        override fun setColorFilter(filter:android.graphics.ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity()=android.graphics.PixelFormat.TRANSLUCENT
    }
    /** [v]'s ground over it (its foreground: [v] itself stays whole), going to [to] of 255 in [ms] on [curve]; [end] once there. */
    private val shades=java.util.WeakHashMap<View,Pair<Ground,ValueAnimator?>>()
    private fun shade(v:View,to:Int,ms:Long,curve:android.animation.TimeInterpolator,end:(()->Unit)?=null) {
        val (d,old)=shades[v] ?: (Ground(v) to null)
        shades[v]=d to null;old?.cancel()                   // a shade going the other way stops where it is
        if(v.foreground!==d)v.foreground=d
        if(ms<=0 || !enabled()) { d.alpha=to;v.invalidate();end?.invoke();return }
        val a=ValueAnimator.ofInt(d.alpha,to).apply { duration=ms;interpolator=curve
            addUpdateListener { d.alpha=it.animatedValue as Int;v.invalidate() }
            if(end!=null)addListener(object:android.animation.AnimatorListenerAdapter() {
                var cut=false
                override fun onAnimationCancel(x:android.animation.Animator) { cut=true }
                override fun onAnimationEnd(x:android.animation.Animator) { if(!cut)end() } }) }
        shades[v]=d to a;a.start()
    }
    private fun unshade(v:View) { shades.remove(v)?.let { (d,a) -> a?.cancel();if(v.foreground===d)v.foreground=null } }
    /** The ground laid right under a screen coming in, over whatever is below it, while it comes. Emulator 2026-11-05
     * (slowed tenfold): «Настройки» opening «Аккаунт» leaves its tab 150 ms in (Motion.tabLeave) - halfway through the
     * push - and the page under it showed in the strip, its own «Аккаунт» with the picture and the name. Whatever is
     * under (a screen leaving, the page, a screen reset mid-way), the strip is this ground. */
    private val backdrops=java.util.WeakHashMap<View,View>()
    private fun lay(view:View) {
        drop(view)
        val parent=view.parent as? android.view.ViewGroup ?: return
        val b=View(view.context).apply {
            background=ThemeGround(view.context);alpha=0f;isClickable=false;isFocusable=false;outlineProvider=null
            importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            // In the same layer as the screen (the tab bar's and the covers'), right under it.
            translationZ=view.translationZ;elevation=view.elevation
        }
        parent.addView(b,parent.indexOfChild(view),android.view.ViewGroup.LayoutParams(-1,-1))
        backdrops[view]=b
        // Most of the way early (99 % at the tab's 150 ms, where the screen below may already be gone).
        b.animate().alpha(1f).setDuration((PUSH_MS*COVER_SHARE).toLong()).setInterpolator(android.view.animation.DecelerateInterpolator()).withLayer().start()
        // A push whose end is never told (its animation cut short with no new one) still takes its ground away.
        main.postDelayed({ if(backdrops[view]===b && tokens[view]==null)settled(view) },(PUSH_MS*scale(view)).toLong()+200)
    }
    private fun drop(view:View) { backdrops.remove(view)?.let { it.animate().cancel();(it.parent as? android.view.ViewGroup)?.removeView(it) } }
    /** The push done: the ground under it goes, and the screen below keeps it as its own shade instead (wholly covered, it
     * comes out of it as it is uncovered - [release]). */
    private fun settled(view:View) {
        if(backdrops[view]==null)return
        unders[view]?.takeIf { it.isAttachedToWindow }?.let { shade(it,255,0,slide) }
        drop(view)
        park(view)
    }
    /** [view] hidden in place (the page's screen over everything): the one below takes its place back at once. */
    fun stepAside(view:View)=release(view,false)
    /** [view] brought to the front of its siblings, but under every screen that was over it and is on its way out: it is
     * there when that one has gone, not over it while it goes (emulator 2026-11-05, slowed tenfold: a chat closed and the
     * tab bar came up over the chat's still sliding half at once). */
    fun raise(view:View) {
        val parent=view.parent as? android.view.ViewGroup
        val over=if(parent==null)emptyList() else tokens.keys.filter { it.parent===parent && parent.indexOfChild(it)>parent.indexOfChild(view) }
            .sortedBy { parent!!.indexOfChild(it) }
        view.bringToFront()
        for(v in over)v.bringToFront()
    }
    /** A screen pushed over the one below: from the right edge to its place. */
    fun pushIn(view:View) {
        // A screen standing beside the list (two panes, TwoPane.keepRight): its own short slide - the left column is neither
        // moved nor dimmed.
        if(((view.layoutParams as? android.widget.FrameLayout.LayoutParams)?.leftMargin ?: 0)>0) { paneIn(view);return }
        // Whole: hidden while a screen over it had dimmed it, it would come back see-through (UI audit 2026-11-04).
        view.animate().cancel();view.alpha=1f;unshade(view);tokens.remove(view);pending.remove(view);unshield(view);leaving.remove(view)
        release(view,false)
        hideBelow(view)
        if(watched.add(view))view.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v:View) {}
            override fun onViewDetachedFromWindow(v:View) { v.removeOnAttachStateChangeListener(this);watched.remove(v);release(v,false) }
        })
        if(!enabled()) { view.translationX=0f;view.post { park(view) };return }
        view.translationX=width(view)
        val under=below(view)?.takeIf { it !in unders.values }
        // The slide starts on the frame after the new screen's
        // first layout. Until then it stands off to the right and nothing moves.
        val mark=Any();starting[view]=mark
        val go={ if(starting[view]===mark) { starting.remove(view);if(view.isAttachedToWindow)slideIn(view,under) else view.translationX=0f } }
        whenLaidOut(view,go)
        // A layout that never comes (the screen hidden at once) still lets it in.
        main.postDelayed(go,START_WAIT_MS)
        // A screen removed without its slide (a lock, an instant close) still gives the one below its place back, and takes
        // its ground away.
        if(watched.add(view))view.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v:View) {}
            override fun onViewDetachedFromWindow(v:View) { v.removeOnAttachStateChangeListener(this);watched.remove(v);release(v,false) }
        })
    }
    /** Pushes waiting for their screen's first layout ([pushIn]); a later push, a close or an instant change ends the wait. */
    private val starting=java.util.WeakHashMap<View,Any>()
    private const val START_WAIT_MS=450L
    /** [go] on the frame after [view]'s layout (at once when it is laid out already): the frame that builds the screen is
     * not the slide's first. */
    private fun whenLaidOut(view:View,go:()->Unit) {
        if(view.isLaidOut && !view.isLayoutRequested) { go();return }
        val tree=view.viewTreeObserver
        tree.addOnPreDrawListener(object:android.view.ViewTreeObserver.OnPreDrawListener { override fun onPreDraw():Boolean {
            if(tree.isAlive)tree.removeOnPreDrawListener(this) else view.viewTreeObserver.removeOnPreDrawListener(this)
            view.postOnAnimation { go() };return true } })
    }
    private fun slideIn(view:View,under:View?) {
        // The strip beside the new screen's edge showed what
        // was below - first two lists overlapping (the native one made see-through to dim it, the page's own copy under it,
        // a deleted account there still with its old picture and name), then, dimmed only, the screen below cut in half.
        // Now a ground comes up under the new screen over all of it, wholly there by [COVER_SHARE] of the push.
        lay(view)
        sliding(view,PUSH_MS)
        view.animate().translationX(0f).setDuration(PUSH_MS).setInterpolator(slide).withLayer().withEndAction { settled(view) }.start()
        if(under!=null) {
            unders[view]=under
            // A tab's fade cut short leaves no see-through list (review 2026-10-21); whole, it moves a third left meanwhile.
            under.animate().cancel();under.alpha=1f;unshade(under)
            under.animate().translationX(-width(under)*.32f).setDuration(PUSH_MS).setInterpolator(slide).start()
            // Raised over the new one right after (a call screen raised over a chat): it is not the one below.
            view.post { val p=view.parent as? android.view.ViewGroup;if(p!=null && unders[view]===under && p.indexOfChild(under)>p.indexOfChild(view))release(view,false) }
        }
    }
    /** [view] carried [dx] to the right by the finger, the
     * screen below coming out of its shade and back from its third to the left as far as the finger went - the way its own
     * slide back ([pushOut], which goes on from here) would show it. */
    fun follow(view:View,dx:Float) {
        starting.remove(view)
        unpark(view) // what the finger uncovers is drawn again
        view.animate().cancel();view.translationX=maxOf(0f,dx)
        if(!enabled() || backdrops[view]!=null)return // still coming in: its ground covers what is below
        val under=unders[view]?.takeIf { it.isAttachedToWindow } ?: return
        val f=(view.translationX/width(view)).coerceIn(0f,1f)
        under.animate().cancel();under.translationX=-width(under)*.32f*(1f-f)
        shade(under,(255*(1f-f)).toInt(),0,slide)
    }
    /** The finger let go short of going back: [view] in place again, the screen below covered as before. */
    fun followBack(view:View) {
        view.animate().translationX(0f).setDuration(180).setInterpolator(slide).withEndAction { park(view) }.start()
        if(!enabled())return
        val under=unders[view]?.takeIf { it.isAttachedToWindow } ?: return
        under.animate().translationX(-width(under)*.32f).setDuration(180).setInterpolator(slide).start()
        shade(under,255,180,slide)
    }
    /** The screen goes back to the right; [done] then (at once without animations). */
    /** A screen opened beside the list (two panes, TwoPane): a short slide in its own pane - nothing below is dimmed, moved
     * or covered by a ground (Fold5 2026-11-19: pushIn's ground hid the list the chat stood beside). */
    fun paneIn(view:View) {
        starting.remove(view)
        view.animate().cancel();view.alpha=1f;view.translationX=0f;unshade(view);tokens.remove(view);pending.remove(view);unshield(view);leaving.remove(view)
        val group=view as? android.view.ViewGroup
        if(!enabled() || group==null || group.childCount==0)return
        // The screen stands whole in its place on its own ground from the first frame - nothing under it shows; only what it
        // holds comes in a short way.
        val dx=width(view)*.04f
        for(i in 0 until group.childCount) { val c=group.getChildAt(i)
            c.animate().cancel();val to=if(c.alpha>0f)c.alpha else 1f
            c.translationX=dx;c.alpha=0f
            c.animate().translationX(0f).alpha(to).setDuration(PUSH_MS).setInterpolator(slide).withLayer().start() }
    }
    fun pushOut(view:View,done:()->Unit) {
        starting.remove(view)
        view.animate().cancel()
        // Back before it was all in: the ground under it goes over to the screen below as far as it had come, and back from there.
        val laid=backdrops[view]?.alpha
        if(laid!=null)unders[view]?.takeIf { it.isAttachedToWindow }?.let { shade(it,(laid*255).toInt(),0,slide) }
        release(view,true)
        if(!enabled() || !view.isAttachedToWindow || view.visibility!=View.VISIBLE) { done();return }
        shield(view)
        val token=Any();tokens[view]=token
        val end={ if(tokens[view]===token) { tokens.remove(view);pending.remove(view);unshield(view);done() } }
        pending[view]=end
        sliding(view,BACK_MS)
        view.animate().translationX(width(view)).setDuration(BACK_MS).setInterpolator(leave).withLayer().withEndAction { end() }.start()
        // An animation cut short (the view detached) still ends the screen; a newer push in or out owns the view then.
        main.postDelayed({ end() },(BACK_MS*scale(view)).toLong()+120)
    }
    /** Shown or hidden in place (the page shows the screen again, or something over it): in from the right, out to it. */
    private val leaving=java.util.WeakHashMap<View,Boolean>()
    fun show(view:View,shown:Boolean) {
        // A screen parked under another one is shown (only not drawn): hidden now, it goes at once, nothing sees it go.
        if(isParked(view)) { if(!shown) { for(k in parked.keys.toList())parked[k]=parked[k]!!.filter { it!==view };view.visibility=View.GONE };return }
        val now=view.visibility==View.VISIBLE
        if(shown) { if(!now || leaving[view]==true) { leaving.remove(view);view.visibility=View.VISIBLE;pushIn(view) } }
        else if(now && leaving[view]!=true) {
            leaving[view]=true
            pushOut(view) { if(leaving.remove(view)==true) { view.visibility=View.GONE;view.translationX=0f } }
        }
    }
    /** New content in a screen already shown (another settings section): a short way in from the right, fading in. */
    /** [back]: from the left (a section's previous page). */
    fun contentIn(view:View,back:Boolean=false) {
        view.animate().cancel()
        if(!enabled()) { view.translationX=0f;view.alpha=1f;return }
        view.translationX=width(view)*(if(back)-.25f else .25f);view.alpha=0f
        sliding(view,VIEW_MS)
        view.animate().translationX(0f).alpha(1f).setDuration(VIEW_MS).setInterpolator(ease).start()
    }
    /** A sheet rising from the bottom edge. */
    fun sheetUp(view:View,dialog:android.app.Dialog?=null) {
        view.animate().cancel()
        val window=dialog?.window
        if(!enabled()) { window?.setDimAmount(DIM);return }
        // It rises its own height once laid out (not the
        // screen's in the same time), and the shade behind it comes up with it instead of at once.
        window?.setDimAmount(0f)
        view.alpha=0f
        view.viewTreeObserver.addOnPreDrawListener(object:android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw():Boolean {
                if(view.viewTreeObserver.isAlive)view.viewTreeObserver.removeOnPreDrawListener(this)
                view.translationY=height(view);view.alpha=1f
                view.animate().translationY(0f).setDuration(SHEET_MS).setInterpolator(ease).withLayer()
                    .setUpdateListener { a -> window?.setDimAmount(DIM*a.animatedFraction) }.withEndAction { window?.setDimAmount(DIM) }.start()
                return true
            }
        })
    }
    private const val DIM=.5f
    private val out=android.view.animation.DecelerateInterpolator()
    /** A bar coming up into place ([dp] below, from [alpha]): the reply banner (reply-in, 180 ms ease-out) and the voice
     * bar (voice-line-in, --motion-base 200 ms). */
    fun rise(view:View,dp:Float,ms:Long,alpha:Float=0f) {
        view.animate().cancel()
        if(!enabled()) { view.translationY=0f;view.alpha=1f;return }
        view.translationY=dp*view.resources.displayMetrics.density;view.alpha=alpha
        view.animate().translationY(0f).alpha(1f).setDuration(ms).setInterpolator(if(ms<200)out else ease).start()
    }
    /** A pill under the
     * chat's header comes once the chat's first rows are drawn (a start delay - with them it lost its frames and jumped in),
     * slowly, from a little above and a little smaller. */
    fun softDrop(view:View) {
        view.animate().cancel()
        if(!enabled()) { view.translationY=0f;view.alpha=1f;view.scaleX=1f;view.scaleY=1f;return }
        val d=view.resources.displayMetrics.density
        view.translationY=-10f*d;view.alpha=0f;view.scaleX=.94f;view.scaleY=.94f
        view.animate().translationY(0f).alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(180).setDuration(460)
            .setInterpolator(soft).start()
    }
    /** [softDrop]'s way back: up a little and out, then [gone]. */
    fun softLift(view:View,gone:()->Unit) {
        view.animate().cancel()
        if(!enabled()) { gone();return }
        val d=view.resources.displayMetrics.density
        view.animate().translationY(-8f*d).alpha(0f).scaleX(.96f).scaleY(.96f).setStartDelay(0).setDuration(220).setInterpolator(ease)
            .withEndAction { gone();view.translationY=0f;view.alpha=1f;view.scaleX=1f;view.scaleY=1f }.start()
    }
    /** Slow at the start as at the end (CSS «ease»): no first jump. */
    private val soft=PathInterpolator(.25f,.1f,.25f,1f)
    /** The composer's button changing what it is (composer-action-in: from .7 and -25°, 140 ms). */
    fun swap(view:View) {
        view.animate().cancel()
        if(!enabled()) { view.scaleX=1f;view.scaleY=1f;view.rotation=0f;view.alpha=1f;return }
        view.scaleX=.7f;view.scaleY=.7f;view.rotation=-25f;view.alpha=0f
        view.animate().scaleX(1f).scaleY(1f).rotation(0f).alpha(1f).setDuration(140).setInterpolator(out).start()
    }
    /** A dot blinking while something records (voice-pulse: 1 s, down to .25 halfway), until the returned stop. */
    fun pulse(view:View):()->Unit {
        if(!enabled()) { view.alpha=1f;return {} }
        val a=ValueAnimator.ofFloat(1f,.25f,1f).apply { duration=1000;repeatCount=ValueAnimator.INFINITE
            interpolator=android.view.animation.AccelerateDecelerateInterpolator();addUpdateListener { view.alpha=it.animatedValue as Float };start() }
        return { a.cancel();view.alpha=1f }
    }
    /** The tab shown last (0 «Чаты», 1 «Контакты», 3 «Настройки»): a switch between tabs slides the new one in from its
     * side (the page's #sidebar-views transform); coming back to the same tab (a chat closed, a sheet gone) does not. */
    private var lastTab=-1
    /** The tab going away, kept on screen for the tab coming next to page over it (or hidden at once after [LEAVE_WAIT]). */
    /** The height of every layer that is not a tab (screens over the tabs, the tab bar, the banner, the call, sheets): a tab
     * paging (side by side, at the tabs' own height) never goes over them. */
    const val OVER_TABS=1f
    private var leavingTab:Triple<View,Int,()->Unit>?=null
    /** The paging under way: the tab coming, the tab going and the going one's hide. */
    private var paging:Triple<View,View,()->Unit>?=null
    private const val LEAVE_WAIT=150L
    /** A lock or an account change: no tab is on screen any more, so the first one after it does not page (review 2026-10-21). */
    fun tabReset() { endPaging();leavingTab=null;lastTab=-1 }
    /** The tab already on screen (a screen made while shown): remembered, nothing moves; what lies under [view] is not drawn. */
    fun tabSeen(tab:Int,view:View) { lastTab=tab;settle(view) }
    /** [park] once [view] is laid out (a screen just made is not yet). */
    private fun settle(view:View) {
        if(view.isLaidOut && view.width>0) { view.post { park(view) };return }
        val tree=view.viewTreeObserver
        tree.addOnPreDrawListener(object:android.view.ViewTreeObserver.OnPreDrawListener { override fun onPreDraw():Boolean {
            if(tree.isAlive)tree.removeOnPreDrawListener(this) else view.viewTreeObserver.removeOnPreDrawListener(this)
            view.post { park(view) };return true } })
    }
    // Whole too (UI audit 2026-11-04, emulator: «Настройки» stayed see-through over the page's own settings after the screen
    // size or the font size changed - the dim of a screen pushed over it was on its way back to whole when a tab step
    // stopped it here, and nothing set it whole again).
    private fun rest(v:View) { v.animate().cancel();v.translationX=0f;v.translationZ=0f;v.alpha=1f;v.clipBounds=null;unshade(v) }
    /** The paging under way ends now: both tabs at rest, the going one hidden (its hide checks it is still not shown). */
    private fun endPaging() { pageRun?.let { pageRun=null;it.cancel() };val p=paging ?: return;paging=null;rest(p.first);rest(p.second);p.third() }
    /** [view] of [tab] is no longer the tab shown: it stays a moment for the next tab's paging, then [hide]. */
    fun tabLeave(view:View,tab:Int,hide:()->Unit) {
        unpark(view) // what lies under it is drawn again before the next tab pages over it
        endPaging()
        val hideAtRest={ rest(view);hide() }
        leavingTab?.let { (v,_,h) -> if(v!==view)h() }
        // Without motion
        // the hide waits for the main thread's next turn - its caller marks the tab as no longer shown right after this call,
        // and a hide run at once found it still shown and kept it.
        if(!enabled()) { leavingTab=null;main.post { hideAtRest() };return }
        val entry=Triple(view,tab,hideAtRest);leavingTab=entry
        // Under a screen still coming in over it, it stays till that one is in (emulator 2026-11-05: «Настройки» went 150 ms
        // into «Аккаунт»'s push and the page's own «Аккаунт» showed beside its edge); a laid ground always goes ([lay]).
        val later=object:Runnable { override fun run() {
            if(leavingTab!==entry)return
            if(covered(view)) { main.postDelayed(this,32);return }
            leavingTab=null;hideAtRest() } }
        main.postDelayed(later,LEAVE_WAIT)
    }
    /** [v] is the screen below one still coming in (its ground laid). */
    private fun covered(v:View)=unders.entries.any { it.value===v && backdrops[it.key]!=null }
    /** [view] shown again before it went: it simply stays, and a paging it was in ends (review 2026-10-21: a quick back and
     * forth left the other tab over it). */
    fun tabStay(view:View) {
        if(leavingTab?.first===view)leavingTab=null
        val p=paging
        if(p!=null && (p.first===view || p.second===view))endPaging()
        rest(view)
    }
    /**
     * The tabs
     * page as Telegram's folders - the going tab and the coming one side by side, each the whole width (in two panes the
     * left column's, clipped to it), moving towards the coming tab's place in the bar. No fade, no jump.
     */
    fun tabIn(view:View,tab:Int) {
        endPaging()
        val from=lastTab;lastTab=tab
        val out=leavingTab?.takeIf { it.first!==view };leavingTab=null
        // A tab at rest is opaque and whole - what lies under it is not drawn.
        if(from==-1 || from==tab || !enabled()) { rest(view);out?.third?.invoke();view.post { park(view) };return }
        val w=width(view)
        val column=TwoPane.listWidth(view.context,w.toInt()).takeIf { it>0 }?.toFloat() ?: w
        val shift=if(tab>from) column else -column
        // Both drawn while they page: whatever had hidden either under itself gives it back first.
        for(parker in parked.entries.filter { view in it.value || (out!=null && out.first in it.value) }.map { it.key })unpark(parker)
        if(out==null) { rest(view);page(view,null,shift,column) { view.post { park(view) } };return }
        val (old,_,hide)=out
        rest(old);rest(view)
        val pair=Triple(view,old,hide);paging=pair
        val done={ if(paging===pair) { endPaging();view.post { park(view) } } }
        page(view,old,shift,column,done)
        // A paging cut short (the view detached, a lock) still ends.
        main.postDelayed({ done() },(VIEW_MS*scale(view)).toLong()+150)
    }
    private var pageRun:ValueAnimator?=null
    /** [coming] in from [shift] and [going] out to -[shift] together, each seen only within the first [column] pixels. */
    private fun page(coming:View,going:View?,shift:Float,column:Float,end:()->Unit) {
        val views=listOfNotNull(coming,going)
        val layers=views.map { it.layerType }
        sliding(coming,VIEW_MS)
        views.forEach { it.setLayerType(View.LAYER_TYPE_HARDWARE,null) }
        fun at(f:Float) { pageAt(coming,shift*(1-f),column);going?.let { pageAt(it,-shift*f,column) } }
        at(0f)
        val run=ValueAnimator.ofFloat(0f,1f).setDuration(VIEW_MS);run.interpolator=ease
        run.addUpdateListener { at(it.animatedValue as Float) }
        run.addListener(object:android.animation.AnimatorListenerAdapter() {
            private var over=false
            override fun onAnimationEnd(a:android.animation.Animator) { if(over)return;over=true
                if(pageRun===run)pageRun=null
                views.forEachIndexed { i,v -> v.translationX=0f;v.clipBounds=null;v.setLayerType(layers[i],null) }
                end() }
        })
        pageRun=run;run.start()
    }
    /** [v] moved by [x], drawn only where the column is (its left edge at the parent's 0). */
    private fun pageAt(v:View,x:Float,column:Float) {
        v.translationX=x
        val left=(-x).coerceAtLeast(0f).toInt();val right=(column-x).coerceAtMost(v.width.toFloat()).toInt()
        v.clipBounds=android.graphics.Rect(left,0,maxOf(left,right),maxOf(1,v.height))
    }
    private var rowsRun:ValueAnimator?=null
    /** The folders' rows page the same way - [list] (its new rows) comes in from
     * the side of the folder chosen while [shot], the picture of the rows before, goes out the other way, both inside the
     * list's own parent (which clips them). [shot] is recycled here. */
    fun rowsPage(list:View,shot:android.graphics.Bitmap?,back:Boolean) {
        rowsRun?.let { rowsRun=null;it.cancel() }
        val parent=list.parent as? android.view.ViewGroup
        val w=list.width.toFloat()
        if(!enabled() || parent==null || w<=0f) { list.translationX=0f;shot?.recycle();return }
        val shift=if(back) -w else w
        val drawn=shot?.let { android.graphics.drawable.BitmapDrawable(list.resources,it) }
        drawn?.let { parent.overlay.add(it) }
        val layer=list.layerType;list.setLayerType(View.LAYER_TYPE_HARDWARE,null)
        sliding(list,VIEW_MS)
        fun at(f:Float) { list.translationX=shift*(1-f)
            drawn?.let { val dx=(-shift*f).toInt();it.setBounds(list.left+dx,list.top,list.left+dx+it.bitmap.width,list.top+it.bitmap.height) } }
        at(0f)
        val run=ValueAnimator.ofFloat(0f,1f).setDuration(VIEW_MS);run.interpolator=ease
        run.addUpdateListener { at(it.animatedValue as Float) }
        run.addListener(object:android.animation.AnimatorListenerAdapter() {
            private var over=false
            override fun onAnimationEnd(a:android.animation.Animator) { if(over)return;over=true
                if(rowsRun===run)rowsRun=null
                list.translationX=0f;list.setLayerType(layer,null)
                drawn?.let { parent.overlay.remove(it);it.bitmap.recycle() } }
        })
        rowsRun=run;run.start()
    }
    /** A menu popping in where it stands. */
    fun pop(view:View) {
        view.animate().cancel()
        if(!enabled())return
        view.alpha=0f;view.scaleX=.96f;view.scaleY=.96f
        view.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(POP_MS).setInterpolator(ease).start()
    }
}
