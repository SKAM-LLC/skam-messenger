package com.skammessenger.chats

import android.content.Context
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/** On a wide window
 * (an unfolded Fold, a tablet: 600 dp across and more) the chat list keeps the left side and an opened chat takes the right
 * one, as Telegram's; a phone or a folded Fold keeps one pane.
 * «Контакты» and «Настройки» keep the left side too (the tab bar stays where it is
 * on every tab), and what they open - a section, a contact's card, finding a user, a new group, a group's panel, the account
 * page - takes the right one, as a chat does. */
internal object TwoPane {
    private const val MIN_DP=600f
    /** The list's width for a window [width] px across, or 0 (one pane). */
    fun listWidth(context:Context,width:Int=context.resources.displayMetrics.widthPixels):Int {
        val d=context.resources.displayMetrics.density
        if(width<=0 || width/d<MIN_DP)return 0
        return (width*0.4f).toInt().coerceIn((300*d).toInt(),(420*d).toInt())
    }
    /** The left column's own tint over the window's ground: the
     * theme's surface, see-through - the ground's colours and stars show through it. */
    fun panel(surface:Int):Drawable=android.graphics.drawable.ColorDrawable(SkamTheme.alpha(surface,PANEL_ALPHA))
    private const val PANEL_ALPHA=.34f
    /** Tab screens (chats, contacts, settings) mounted now: only with one of them is there a left column to stand beside. */
    @Volatile private var roots=0
    fun rootOpened() { roots++ }
    fun rootClosed() { if(roots>0)roots-- }

    private fun windowWidth(context:Context,parent:View?)=parent?.width?.takeIf { it>0 } ?: context.resources.displayMetrics.widthPixels
    /** Again whenever [cover]'s parent changes its width (the Fold opened or closed: no new activity). */
    private fun watch(cover:View,fit:()->Unit) {
        val parent=cover.parent as? View ?: return
        val watch=View.OnLayoutChangeListener { _,l,_,r,_,ol,_,orr,_ -> if(r-l!=orr-ol)cover.post { fit() } }
        parent.addOnLayoutChangeListener(watch)
        cover.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v:View)=Unit
            override fun onViewDetachedFromWindow(v:View) { v.removeOnAttachStateChangeListener(this);parent.removeOnLayoutChangeListener(watch) }
        })
    }

    /** A tab's [content] inside its full-window [cover]: the left column on a wide window (the list's width, on [panel] - a
     * shade lighter than the ground), the whole cover otherwise. Called once the cover is added. */
    fun keepLeft(context:Context,cover:View,content:View,ground:()->Drawable?,panel:()->Drawable?) {
        var at=-1
        fun fit() {
            val left=listWidth(context,windowWidth(context,cover.parent as? View))
            if(left==at)return
            at=left
            content.layoutParams=FrameLayout.LayoutParams(if(left>0)left else ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT,Gravity.START)
            content.background=if(left>0)panel() else ground()
        }
        fit();watch(cover,::fit)
    }
    /** The screens standing right of the column now, with how each closes (Main only). */
    private val right=ArrayList<Pair<java.lang.ref.WeakReference<View>,()->Unit>>()
    /** Something chosen in the left column (a chat, a contact, a settings row) takes the right side: what was open there
     * from before closes first, as Telegram's on a tablet - a section opened from a section still stacks. */
    fun clearRight() {
        rightKey=null
        // Only what stands right of the column now: one pane (a folded Fold) keeps a screen another tab left behind.
        for(entry in right.toList()) { val v=entry.first.get()
            if(v==null || !v.isAttachedToWindow) { right.remove(entry);continue }
            // At once (no slide out): the screen taking its place comes in over nothing half-gone.
            if(((v.layoutParams as? FrameLayout.LayoutParams)?.leftMargin ?: 0)>0) { right.remove(entry);runCatching { Motion.instantly { entry.second() } } } }
    }
    /** What the left column chose last that stands on the right now (a settings row's key). */
    private var rightKey:String?=null
    /** A row of the left column chosen ([key]): false when what it opens already stands on the right - tapped again, nothing
     * closes or comes in anew; otherwise what stands there closes (clearRight) and it is to be opened. */
    fun choose(key:String):Boolean {
        val standing=right.any { e -> e.first.get()?.let { v -> v.isAttachedToWindow && ((v.layoutParams as? FrameLayout.LayoutParams)?.leftMargin ?: 0)>0 }==true }
        if(standing && rightKey==key)return false
        clearRight();rightKey=key;return true
    }
    /** A screen [cover] opened over a tab, added full-window: right of the list on a wide window while a tab screen is there,
     * the whole window otherwise. Returns the list's width it stands beside now (0: the whole window), for its slide in.
     * [close] closes it when the column chooses something else (clearRight). */
    fun keepRight(context:Context,cover:View,close:(()->Unit)?=null):Int {
        if(roots<=0)return 0
        if(close!=null) { val entry=java.lang.ref.WeakReference(cover) to close;right.add(entry)
            cover.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v:View)=Unit
                override fun onViewDetachedFromWindow(v:View) { v.removeOnAttachStateChangeListener(this);right.remove(entry);if(right.isEmpty())rightKey=null }
            }) }
        fun fit():Int {
            val left=listWidth(context,windowWidth(context,cover.parent as? View))
            val lp=cover.layoutParams as? FrameLayout.LayoutParams ?: return 0
            if(lp.leftMargin!=left) { lp.leftMargin=left;cover.layoutParams=lp }
            return left
        }
        val left=fit()
        // Opened over the whole window and the Fold opened under it: it now stands right of the list, and the list it had
        // pushed a third to the left, shaded and stopped drawing comes back - the left side stayed empty, black on the Fold5.
        watch(cover) { val was=(cover.layoutParams as? FrameLayout.LayoutParams)?.leftMargin ?: 0;val now=fit();if(was==0 && now>0)Motion.stepAside(cover) }
        return left
    }
}
