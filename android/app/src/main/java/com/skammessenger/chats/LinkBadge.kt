package com.skammessenger.chats

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/** The direct link's medium [icon] with four bars after it, [bars] of them
 * lit, as a phone shows its Wi-Fi signal. Drawn the height of its bounds; [width] says how wide. */
internal class LinkBadge(private val icon:Drawable,private val bars:Int,private val color:Int,private val gap:Float,private val bar:Float):Drawable() {
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect=RectF()
    fun width(side:Int)=(side+gap+4*bar+3*bar*.7f).toInt()+1
    override fun draw(canvas:Canvas) {
        val b=bounds;val side=b.height()
        icon.setBounds(b.left,b.top,b.left+side,b.top+side);icon.draw(canvas)
        var x=b.left+side+gap
        val bottom=b.top+side*.88f
        for(i in 0 until 4) {
            val h=side*(.3f+.18f*i)
            paint.color=color;paint.alpha=if(i<bars)255 else 70
            rect.set(x,bottom-h,x+bar,bottom);canvas.drawRoundRect(rect,bar/2,bar/2,paint)
            x+=bar*1.7f
        }
    }
    override fun setAlpha(alpha:Int) { icon.alpha=alpha;paint.alpha=alpha }
    override fun setColorFilter(filter:ColorFilter?) { icon.colorFilter=filter;paint.colorFilter=filter }
    @Deprecated("Deprecated in Java") override fun getOpacity()=PixelFormat.TRANSLUCENT
}
