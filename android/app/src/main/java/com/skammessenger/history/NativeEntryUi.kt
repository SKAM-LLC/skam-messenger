package com.skammessenger.history

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** What the native entry, preparation and wallet-consent screens share for the limited UI audit (2026-10-08): content that
 * a host drawn edge to edge never hides under the system bars, a cutout or the keyboard, a readable column on a wide screen
 * (an unfolded Fold), and titles TalkBack reads as headings. */
internal object NativeEntryUi {
    /** [content] keeps its own padding plus whatever the system bars, a display cutout and the keyboard take from [root]. */
    fun insetPadding(root: View, content: View, left: Int, top: Int, right: Int, bottom: Int) {
        // The page's own margins at once (emulators 2026-11-19: a window whose insets never reached this screen showed the
        // welcome's «Войти в аккаунт» edge to edge, its title against the glass); the bars' insets are added when they come.
        content.setPadding(left, top, right, bottom)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val taken = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            content.setPadding(left + taken.left, top + taken.top, right + taken.right, bottom + taken.bottom)
            insets
        }
        if (root.isAttachedToWindow) ViewCompat.requestApplyInsets(root)
        // A screen attached later - straight into the window,
        // after its first insets pass - asks for them when it is attached.
        else root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { v.removeOnAttachStateChangeListener(this); ViewCompat.requestApplyInsets(v) }
            override fun onViewDetachedFromWindow(v: View) = Unit
        })
    }
    /** A screen title: TalkBack announces it as a heading and can jump to it. */
    fun <T : TextView> heading(view: T): T { ViewCompat.setAccessibilityHeading(view, true); return view }
}

/** One child in a centred column at most [maxWidth] wide: on a wide screen (an unfolded Fold, a tablet) the code pad and the
 * buttons keep a phone's proportions instead of stretching across the screen. */
internal class NativeEntryColumn(context: Context, private val maxWidth: Int, child: View) : ViewGroup(context) {
    init { isSaveEnabled = false; addView(child, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
    private var lastInner = -1
    /** A new width (a Fold folded or unfolded: the app keeps its views): nothing inside may answer from a size measured for
     * another width. A text changed to one of the same height at the old width keeps Android's measure cache, so at the new
     * width it would come back with the old text's size and be cut (found by the UI audit, 2026-10-08). */
    private fun forgetSizes(view: View) { view.forceLayout(); if (view is ViewGroup) for (i in 0 until view.childCount) forgetSizes(view.getChildAt(i)) }
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val child = getChildAt(0)
        val width = MeasureSpec.getSize(widthSpec)
        val inner = if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) maxWidth else minOf(width, maxWidth)
        if (inner != lastInner) { lastInner = inner; forgetSizes(child) }
        child.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.EXACTLY), getChildMeasureSpec(heightSpec, 0, child.layoutParams.height))
        val height = if (MeasureSpec.getMode(heightSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(heightSpec) else child.measuredHeight
        setMeasuredDimension(if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) inner else width, height)
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val child = getChildAt(0); val left = maxOf(0, (r - l - child.measuredWidth) / 2)
        child.layout(left, 0, left + child.measuredWidth, child.measuredHeight)
    }
}
