package com.skammessenger.chats

import android.content.Context
import android.graphics.Canvas
import android.os.Build
import android.widget.FrameLayout

/** The tab bar is solid now (no glass) - this stays only for SpaceCover (Spaces are not touched).
 * A screen's cover that
 * draws itself through its own RenderNode - its background, its screen and whatever is over it - and the tab bar's glass
 * (the former GlassBar) drew that same node, blurred: one frame for both, never a copy, nothing drawn twice on the main thread.
 * Android 12+ (the blur's own floor); an older phone, or a software canvas (a picture of the view), draws it as any
 * FrameLayout. Main thread. */
internal open class LiveCover(context:Context):FrameLayout(context) {
    /** What this cover drew last; null below Android 12. */
    val node:android.graphics.RenderNode?=if(Build.VERSION.SDK_INT>=31)android.graphics.RenderNode("screen") else null
    init { setWillNotDraw(false) } // draw() always runs (a cover without a background would go to dispatchDraw alone)
    override fun draw(canvas:Canvas) {
        val n=node
        if(Build.VERSION.SDK_INT<31 || n==null || !canvas.isHardwareAccelerated || width<=0 || height<=0) { super.draw(canvas);return }
        n.setPosition(0,0,width,height)
        val rec=n.beginRecording(width,height)
        try { super.draw(rec) } finally { n.endRecording() }
        canvas.drawRenderNode(n)
    }
}
