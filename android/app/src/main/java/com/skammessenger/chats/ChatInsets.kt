package com.skammessenger.chats

import android.view.View
import android.view.ViewTreeObserver
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** A native chat screen over the page keeps clear of the status bar, the navigation bar, a cutout and the keyboard (Fold5
 * photo 2026-10-19: the header under the clock, the composer under the navigation buttons). Added over the page with
 * addContentView, the cover may not be given the window's insets (the page's own views took them first), so they are read
 * from the window itself whenever its layout changes. [bottom]: false when the page's tab bar keeps the bottom. */
internal object ChatInsets {
    /** The keyboard of a field in [view] goes (a screen closed or covered must not leave it up) - only when the focused field
     * is one of [view]'s: another screen's field keeps its keyboard. */
    fun hideKeyboard(view:View) {
        val focused=view.findFocus() ?: return
        if(focused !is android.widget.EditText)return
        runCatching { (view.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
            ?.hideSoftInputFromWindow(view.windowToken,0) }
        view.findFocus()?.clearFocus()
    }
    /** The screens over the page's tab bar: the cover reaches the screen's bottom (its content runs on
     * under the glass bar) and [band] gets the page's tab band in pixels ([ratio] of the window's height) once it is laid out. */
    fun overTabs(cover:View,ratio:Float,band:(Int)->Unit) {
        val root=cover.rootView.takeIf { it.height>0 } ?: (cover.context as? android.app.Activity)?.window?.decorView ?: return
        val apply={ (cover.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp -> lp.bottomMargin=0;cover.layoutParams=lp;band((root.height*ratio).toInt()) } }
        if(root.height>0)apply() else root.post { apply() }
    }
    /** A full-screen window of its own (the photo review, the photo viewer, the media player): [apply] gets the room the
     * system bars, a cutout and the keyboard take (left, top, right, bottom) whenever it changes. Android 15 draws such a
     * window edge to edge. */
    fun edges(root:View,apply:(Int,Int,Int,Int)->Unit) {
        val types=WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
        ViewCompat.setOnApplyWindowInsetsListener(root) { _,insets -> val t=insets.getInsets(types);apply(t.left,t.top,t.right,t.bottom);insets }
        root.post { ViewCompat.requestApplyInsets(root) }
    }
    /** [band]: over the tab bar (bottom=false) the bar's height in pixels - the content is padded by it so the last row is
     * not hidden behind the glass bar. */
    /** [clipTop]: the status bar's room goes on the cover instead of the content, so content scrolled up stops below the
     * status bar rather than running under the clock (UI audit 2026-10-31, the settings home). */
    fun keep(cover:View,content:View,bottom:Boolean=true,band:()->Int={ 0 },clipTop:Boolean=false):()->Unit {
        if(!bottom)(content as? android.view.ViewGroup)?.clipToPadding=false
        val types=WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
        var last=IntArray(4) { -1 }
        // While the keyboard slides in or out, the room under the
        // content follows it frame by frame (as Telegram's composer rides on the keyboard), not jumping to the end at once.
        var sliding=false
        fun apply() {
            if(sliding)return
            val insets=ViewCompat.getRootWindowInsets(cover) ?: return
            // The bars' room even while the system hides them for a moment - only the keyboard's comes and goes.
            val bars=insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val shown=insets.getInsets(types)
            val t=androidx.core.graphics.Insets.of(maxOf(bars.left,shown.left),maxOf(bars.top,shown.top),maxOf(bars.right,shown.right),maxOf(bars.bottom,shown.bottom))
            // Over the page's tab bar (bottom=false) the keyboard still pushes the content up, by what reaches above the bar
            // (UI audit 2026-10-21: the Account and settings fields sat under the keyboard).
            val ime=insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val kept=(cover.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
            // A cutout or a bar on one
            // side pads only the screen that reaches that side - a chat standing right of the list (TwoPane) was pushed right by
            // the camera's room on the far left and ran off the screen; the list's column never touches the right edge.
            val (l,r)=sides(cover,content,t.left,t.right)
            val next=intArrayOf(l,t.top,r,if(bottom)t.bottom else maxOf(band(),ime-kept))
            if(next.contentEquals(last))return
            val grew=last[3]>=0 && next[3]>last[3]
            last=next
            if(clipTop) { cover.setPadding(cover.paddingLeft,next[1],cover.paddingRight,cover.paddingBottom);content.setPadding(next[0],0,next[2],next[3]) }
            else content.setPadding(next[0],next[1],next[2],next[3])
            // The room under the page grew
            // for the keyboard, but the page stood still; the field being typed in (and the line under it) is brought above it.
            if(grew && ime>0 && content is android.widget.ScrollView) content.post { showFocused(content) }
        }
        ViewCompat.setOnApplyWindowInsetsListener(cover) { _,insets -> apply();insets }
        if(bottom) ViewCompat.setWindowInsetsAnimationCallback(cover,object:androidx.core.view.WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            private fun ime(a:androidx.core.view.WindowInsetsAnimationCompat)=a.typeMask and WindowInsetsCompat.Type.ime()!=0
            override fun onPrepare(a:androidx.core.view.WindowInsetsAnimationCompat) { if(ime(a))sliding=true }
            override fun onProgress(insets:WindowInsetsCompat,running:MutableList<androidx.core.view.WindowInsetsAnimationCompat>):WindowInsetsCompat {
                if(!sliding || running.none { ime(it) })return insets
                val bars=insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars()).bottom
                val room=maxOf(bars,insets.getInsets(WindowInsetsCompat.Type.ime()).bottom)
                if(content.paddingBottom!=room)content.setPadding(content.paddingLeft,content.paddingTop,content.paddingRight,room)
                return insets
            }
            override fun onEnd(a:androidx.core.view.WindowInsetsAnimationCompat) {
                if(!ime(a))return
                sliding=false;last=IntArray(4) { -1 };apply() // the end state as the window has it, whatever the slide left
            }
        })
        val listener=ViewTreeObserver.OnGlobalLayoutListener { apply() }
        cover.viewTreeObserver.addOnGlobalLayoutListener(listener)
        cover.post { apply();ViewCompat.requestApplyInsets(cover) }
        return { runCatching { cover.viewTreeObserver.removeOnGlobalLayoutListener(listener) } }
    }
    /** The room the system takes goes to [apply] - left, top, right,
     * the bars' bottom (kept while the system hides them a moment) and the keyboard's - instead of padding [content]; while
     * the keyboard slides, frame by frame. */
    fun keepEdges(cover:View,content:View,apply:(Int,Int,Int,Int,Int)->Unit):()->Unit {
        val barTypes=WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        var last=IntArray(5) { -1 }
        var sliding=false
        fun send(l:Int,t:Int,r:Int,bars:Int,ime:Int) {
            val next=intArrayOf(l,t,r,bars,ime);if(next.contentEquals(last))return
            last=next;apply(l,t,r,bars,ime)
        }
        fun read() {
            if(sliding)return
            val insets=ViewCompat.getRootWindowInsets(cover) ?: return
            val bars=insets.getInsetsIgnoringVisibility(barTypes);val shown=insets.getInsets(barTypes)
            val (l,r)=sides(cover,content,maxOf(bars.left,shown.left),maxOf(bars.right,shown.right))
            send(l,maxOf(bars.top,shown.top),r,maxOf(bars.bottom,shown.bottom),insets.getInsets(WindowInsetsCompat.Type.ime()).bottom)
        }
        ViewCompat.setOnApplyWindowInsetsListener(cover) { _,insets -> read();insets }
        ViewCompat.setWindowInsetsAnimationCallback(cover,object:androidx.core.view.WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            private fun ime(a:androidx.core.view.WindowInsetsAnimationCompat)=a.typeMask and WindowInsetsCompat.Type.ime()!=0
            override fun onPrepare(a:androidx.core.view.WindowInsetsAnimationCompat) { if(ime(a))sliding=true }
            override fun onProgress(insets:WindowInsetsCompat,running:MutableList<androidx.core.view.WindowInsetsAnimationCompat>):WindowInsetsCompat {
                if(!sliding || running.none { ime(it) })return insets
                val bars=insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars()).bottom
                val l=last[0].coerceAtLeast(0);val t=last[1].coerceAtLeast(0);val r=last[2].coerceAtLeast(0)
                val next=intArrayOf(l,t,r,bars,insets.getInsets(WindowInsetsCompat.Type.ime()).bottom)
                if(!next.contentEquals(last)) { last=next;apply(l,t,r,next[3],next[4]) }
                return insets
            }
            override fun onEnd(a:androidx.core.view.WindowInsetsAnimationCompat) {
                if(!ime(a))return
                sliding=false;last=IntArray(5) { -1 };read() // the end state as the window has it, whatever the slide left
            }
        })
        val listener=ViewTreeObserver.OnGlobalLayoutListener { read() }
        cover.viewTreeObserver.addOnGlobalLayoutListener(listener)
        cover.post { read();ViewCompat.requestApplyInsets(cover) }
        return { runCatching { cover.viewTreeObserver.removeOnGlobalLayoutListener(listener) } }
    }
    /** The room on the left and the right for [content] in [cover]: a cover added with a left margin (right of the list)
     * starts that far in, and a content of a fixed width at the cover's start (the list's column) ends before the right edge. */
    private fun sides(cover:View,content:View,left:Int,right:Int):Pair<Int,Int> {
        val width=(cover.parent as? View)?.width ?: 0
        if(width<=0)return left to right
        val x=((cover.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.leftMargin ?: 0).coerceAtLeast(0)
        val fixed=content.layoutParams?.width?.takeIf { it>0 && content.parent===cover }
        val end=if(fixed!=null)minOf(width,x+fixed) else width
        return maxOf(0,left-x) to maxOf(0,right-(width-end))
    }
    /** Scrolls [page] so its focused field, with room for the hint under it, stands above the keyboard's edge. */
    private fun showFocused(page:android.widget.ScrollView) {
        val f=page.findFocus() ?: return
        val r=android.graphics.Rect();f.getDrawingRect(r);page.offsetDescendantRectToMyCoords(f,r)
        val room=(page.resources.displayMetrics.density*56).toInt()
        val visibleBottom=page.scrollY+page.height-page.paddingBottom
        if(r.bottom+room>visibleBottom)page.smoothScrollBy(0,r.bottom+room-visibleBottom)
    }
}
