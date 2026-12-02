package com.skammessenger.chats

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** The «Соединение» word beside «Чаты» while the connection is lost. No picture any more - the word
 * and its dots coming one by one, gone at three and starting again while the line is still down; back online it goes. It
 * shows only after 600 ms off (a blink is not told). Main thread. */
@SuppressLint("ViewConstructor")
internal class NativeConnChip(context:Context,private val ui:WalletUi,textPx:Float?=null):LinearLayout(context) {
    // The font, its weight and its fade as they are, the size of «Чаты» beside it ([textPx], in px).
    private val label=ui.text("",12.5f,secondary=true).apply { textPx?.let { setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,it) };maxLines=1 }
    /** The dots in a box as wide as three of them: the word never moves while they come and go. */
    private val dots=ui.text("",12.5f,secondary=true).apply { textPx?.let { setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,it) };maxLines=1 }
    private val main=android.os.Handler(android.os.Looper.getMainLooper())
    private var online=true
    private var count=0
    private val appear=Runnable { if(!online)begin() }
    private val leave=Runnable { if(online)fadeOut() }
    private val tick=object:Runnable { override fun run() {
        if(online || visibility!=View.VISIBLE)return
        count=(count+1)%4;dots.text=".".repeat(count)
        main.postDelayed(this,DOT_MS) } }

    init {
        orientation=HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;visibility=View.GONE
        setPadding(ui.dp(8),ui.dp(3),ui.dp(4),ui.dp(3))
        addView(label,LayoutParams(LayoutParams.WRAP_CONTENT,LayoutParams.WRAP_CONTENT))
        addView(dots,LayoutParams(dots.paint.measureText("...").toInt()+ui.dp(2),LayoutParams.WRAP_CONTENT))
        accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    /** The connection's state now; called as often as it is read. */
    fun setOnline(value:Boolean) {
        if(value==online)return
        online=value
        main.removeCallbacks(appear);main.removeCallbacks(leave);main.removeCallbacks(tick)
        if(!value) { main.postDelayed(appear,600);return }
        if(visibility==View.VISIBLE)main.post(leave)
    }
    private fun begin() {
        label.text=context.getString(R.string.conn_connecting);contentDescription=label.text
        animate().cancel();alpha=0f;visibility=View.VISIBLE
        animate().alpha(1f).setDuration(200).start()
        main.removeCallbacks(tick)
        // Without motion the three dots stand still.
        if(Motion.enabled()) { count=0;dots.text="";main.postDelayed(tick,DOT_MS) } else dots.text="..."
    }
    private fun fadeOut() { main.removeCallbacks(tick);animate().cancel();animate().alpha(0f).setDuration(220).withEndAction { if(online)visibility=View.GONE }.start() }
    override fun onDetachedFromWindow() { main.removeCallbacks(tick);main.removeCallbacks(appear);main.removeCallbacks(leave);super.onDetachedFromWindow() }

    private companion object { const val DOT_MS=450L }
}
