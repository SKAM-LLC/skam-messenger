package com.skammessenger.chats

import android.graphics.Rect
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup

/** UI audit 2026-10-21 (point 70): a small button keeps its look but takes taps from at least 48 x 48 dp around it. The
 * parent gets one TouchDelegate that serves all its small children (Android allows one per view), measured after each layout. */
internal object HitArea {
    private class Many(host:View):TouchDelegate(Rect(),host) {
        val areas=LinkedHashMap<View,Rect>()
        private var target:View?=null
        override fun onTouchEvent(event:MotionEvent):Boolean {
            if(event.actionMasked==MotionEvent.ACTION_DOWN)
                target=areas.entries.firstOrNull { (v,r) -> v.isShown && v.isEnabled && r.contains(event.x.toInt(),event.y.toInt()) }?.key
            val v=target ?: return false
            if(event.actionMasked==MotionEvent.ACTION_UP || event.actionMasked==MotionEvent.ACTION_CANCEL)target=null
            // As TouchDelegate does: the event in the child's coordinates, at its centre when outside it.
            val e=MotionEvent.obtain(event)
            val x=(e.x-v.left).coerceIn(0f,v.width-1f);val y=(e.y-v.top).coerceIn(0f,v.height-1f)
            e.setLocation(x,y)
            return try { v.dispatchTouchEvent(e) } finally { e.recycle() }
        }
    }
    /** [view] answers taps within [dp] around its centre (never less than its own bounds). */
    fun expand(view:View,dp:Float=48f) {
        val parent=view.parent as? ViewGroup ?: return view.post { if(view.parent is ViewGroup)expand(view,dp) }.let { }
        val many=(parent.touchDelegate as? Many) ?: Many(parent).also { parent.touchDelegate=it }
        val half=(dp*view.resources.displayMetrics.density/2).toInt()
        val measure={
            if(view.width>0) {
                val cx=view.left+view.width/2;val cy=view.top+view.height/2
                many.areas[view]=Rect(minOf(view.left,cx-half),minOf(view.top,cy-half),maxOf(view.right,cx+half),maxOf(view.bottom,cy+half))
            }
        }
        view.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> measure() }
        view.post(measure)
    }
}
