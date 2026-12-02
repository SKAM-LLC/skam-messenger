package com.skammessenger.chats

import android.content.Context
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText

/** On a form, a tap outside the field being typed in
 * ends the typing - the keyboard and the cursor go. A screen's cover calls [down] from its dispatchTouchEvent; [sink] is a
 * view of it focusable in touch mode (not clickable) that takes the focus from the field. Main thread. */
internal object TypingEnds {
    private val rect=Rect()
    /** [ev] reached [root]: a finger down outside the focused field, and not on another field (that one takes the typing
     * over, without the keyboard going and coming back), ends the typing. The touch itself goes on as it would. */
    fun down(root:View,ev:MotionEvent,sink:View) {
        if(ev.actionMasked!=MotionEvent.ACTION_DOWN)return
        val focused=root.findFocus() as? EditText ?: return
        val x=ev.rawX.toInt();val y=ev.rawY.toInt()
        if(focused.isShown && focused.getGlobalVisibleRect(rect) && rect.contains(x,y))return
        if(fieldAt(root,x,y))return
        end(root,sink)
    }
    /** The typing ends: no keyboard, no cursor ([sink] takes the focus; or the focus is cleared). */
    fun end(root:View,sink:View) {
        runCatching { (root.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(root.windowToken,0) }
        if(!sink.requestFocus())root.findFocus()?.clearFocus()
    }
    private fun fieldAt(v:View,x:Int,y:Int):Boolean {
        if(!v.isShown || !v.getGlobalVisibleRect(rect) || !rect.contains(x,y))return false
        if(v is EditText)return v.isEnabled
        if(v is ViewGroup)for(i in v.childCount-1 downTo 0)if(fieldAt(v.getChildAt(i),x,y))return true
        return false
    }
}
