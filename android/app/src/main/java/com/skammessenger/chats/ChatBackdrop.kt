package com.skammessenger.chats

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable

/** The chat's background as the page's «Оформление чатов» draws it (style.css data-chat-background): the dots (a .8 px dot
 * every 18 px in the muted colour) or the account's photo, covering, under a 20 % dark veil. */
internal class ChatBackdrop private constructor(private val ground:Int,private val dot:Int,private val step:Float,private val radius:Float,
                                                private val photo:Bitmap?):Drawable() {
    companion object {
        fun dots(ground:Int,dot:Int,density:Float)=ChatBackdrop(ground,dot,18f*density*NativeChatListView.SCALE,.8f*density*NativeChatListView.SCALE,null)
        fun photo(ground:Int,photo:Bitmap)=ChatBackdrop(ground,0,0f,0f,photo)
    }
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    override fun draw(canvas:Canvas) {
        val b=bounds;canvas.drawColor(ground)
        val p=photo
        if(p!=null && !p.isRecycled) {
            // Cover: the photo's middle at the size that fills the bounds.
            val scale=maxOf(b.width().toFloat()/p.width,b.height().toFloat()/p.height)
            val w=(b.width()/scale).toInt();val h=(b.height()/scale).toInt()
            val src=Rect((p.width-w)/2,(p.height-h)/2,(p.width+w)/2,(p.height+h)/2)
            canvas.drawBitmap(p,src,b,paint);canvas.drawColor(0x33000000)
            return
        }
        if(step<=0f)return
        paint.color=dot
        var y=b.top+step/2f
        while(y<b.bottom) { var x=b.left+step/2f;while(x<b.right) { canvas.drawCircle(x,y,radius,paint);x+=step };y+=step }
    }
    override fun setAlpha(alpha:Int) { paint.alpha=alpha }
    override fun setColorFilter(colorFilter:ColorFilter?) { paint.colorFilter=colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity()=PixelFormat.OPAQUE
}
