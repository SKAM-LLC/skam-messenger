package com.skammessenger.chats

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/** A round avatar of the native chats: the photo (cover) or the letter on the account's tone, with the account's frame
 * around it (AvatarFrames: drawn past the view's bounds, its parents do not clip it). */
internal class ChatAvatarView(context:Context,font:Typeface):View(context) {
    private var letter="";private var photo:Bitmap?=null
    private val fill=Paint(Paint.ANTI_ALIAS_FLAG)
    private val glyph=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.WHITE;textAlign=Paint.Align.CENTER;typeface=font }
    private val clip=Path();private val rect=RectF()
    init { importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO }
    private var tone:Pair<Int,Int> = Color.GRAY to Color.GRAY
    fun set(letter:String,tone:Pair<Int,Int>,photo:Bitmap?) { this.letter=letter;this.tone=tone;this.photo=photo;fill.shader=null;invalidate() }
    private val frame=AvatarFrame(this)
    /** The account's frame (null: none - a group); [seed] its own moment of the frame's motion. */
    fun setFrame(spec:FrameSpec?,seed:Float)=frame.set(spec,seed)
    override fun onAttachedToWindow() { super.onAttachedToWindow();frame.attached() }
    override fun onDetachedFromWindow() { frame.detached();super.onDetachedFromWindow() }
    override fun onDraw(canvas:Canvas) { drawAvatar(canvas);frame.draw(canvas) }
    private fun drawAvatar(canvas:Canvas) {
        val w=width.toFloat();val h=height.toFloat();val r=minOf(w,h)/2f
        val bitmap=photo
        if(bitmap!=null && !bitmap.isRecycled) {
            clip.reset();clip.addCircle(w/2f,h/2f,r,Path.Direction.CW)
            canvas.save();canvas.clipPath(clip)
            val side=minOf(bitmap.width,bitmap.height).toFloat()
            val src=android.graphics.Rect(((bitmap.width-side)/2f).toInt(),((bitmap.height-side)/2f).toInt(),((bitmap.width+side)/2f).toInt(),((bitmap.height+side)/2f).toInt())
            rect.set(w/2f-r,h/2f-r,w/2f+r,h/2f+r);canvas.drawBitmap(bitmap,src,rect,Paint(Paint.FILTER_BITMAP_FLAG));canvas.restore()
            return
        }
        if(fill.shader==null)fill.shader=android.graphics.LinearGradient(0f,0f,0f,h,tone.first,tone.second,android.graphics.Shader.TileMode.CLAMP)
        canvas.drawCircle(w/2f,h/2f,r,fill)
        glyph.textSize=r*.78f
        canvas.drawText(letter,w/2f,h/2f-(glyph.descent()+glyph.ascent())/2f,glyph)
    }
}

internal object ChatAvatar {
    /** A kept profile or group photo (the vault's decrypted 512 JPEG) as a small bitmap; the bytes are wiped. */
    fun decode(bytes:ByteArray?,side:Int):Bitmap? {
        if(bytes==null)return null
        try {
            val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
            BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
            if(bounds.outWidth<=0 || bounds.outHeight<=0)return null
            var sample=1;while(minOf(bounds.outWidth,bounds.outHeight)/(sample*2)>=side)sample*=2
            return BitmapFactory.decodeByteArray(bytes,0,bytes.size,BitmapFactory.Options().apply { inSampleSize=sample })
        } finally { bytes.fill(0) }
    }
}
