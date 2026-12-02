package com.skammessenger

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.media.ExifInterface
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.skammessenger.wallet.WalletUi
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** «Обрезать фото» natively, instead of the page's canvas sheet (which the native
 * mirror cannot draw, so the raw page showed). The picked photo is moved with a finger and zoomed with two fingers inside the circle the photo is seen in; «Сохранить и разослать» gives [done] the 512 × 512 JPEG of what the circle
 * shows (white under a transparent PNG, as the page drew it), cancel gives null - exactly once. The page then encodes and
 * sends it as it did its own crop. Main thread. */
internal class NativeAvatarCrop private constructor(private val activity:Activity,private val source:Bitmap,note:String,
                                                    private var done:((ByteArray?)->Unit)?) {
    companion object {
        const val SIDE=512
        /** [bytes]: the picked JPEG/PNG (already checked by the picker); its EXIF orientation is applied. Off Main. */
        fun decode(bytes:ByteArray):Bitmap? {
            val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
            BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
            var sample=1
            while(maxOf(bounds.outWidth,bounds.outHeight)/(sample*2)>=1024)sample*=2 // The output is 512 px (review 2026-10-21).
            val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size,BitmapFactory.Options().apply { inSampleSize=sample }) ?: return null
            val orientation=runCatching { ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION,ExifInterface.ORIENTATION_NORMAL) }
                .getOrDefault(ExifInterface.ORIENTATION_NORMAL)
            val turn=Matrix()
            when(orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> turn.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> turn.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> turn.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> turn.postScale(-1f,1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> turn.postScale(1f,-1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { turn.postRotate(90f);turn.postScale(-1f,1f) }
                ExifInterface.ORIENTATION_TRANSVERSE -> { turn.postRotate(270f);turn.postScale(-1f,1f) }
                else -> return bitmap
            }
            return Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,turn,true).also { if(it!==bitmap)bitmap.recycle() }
        }
        private var open:NativeAvatarCrop?=null
        fun show(activity:Activity,source:Bitmap,note:String,done:(ByteArray?)->Unit):NativeAvatarCrop {
            open?.close()
            return NativeAvatarCrop(activity,source,note,done).also { open=it;it.mount(note) }
        }
        /** Review 2026-10-21: the account locking or the page going closes an open crop (answered as cancelled). Main thread. */
        fun closeOpen() { open?.close();open=null }
    }
    private val ui=WalletUi(activity)
    private val dialog=Dialog(activity,android.R.style.Theme_DeviceDefault_NoActionBar)
    // The crop: the centre of the square taken (fractions of the photo) and its zoom, as the page's editor kept them.
    // Not «x»/«y»:
    // inside CropView those names are the View's own position, so the pinch and the drag moved the view, not the crop.
    private var centreX=.5f;private var centreY=.5f;private var zoom=1f
    private val crop=CropView(activity)

    private fun mount(note:String) {
        val column=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(24),ui.dp(32),ui.dp(24),ui.dp(24));setBackground(ui.background())
            addView(ui.text(activity.getString(R.string.avatar_crop_title),24f,true))
            addView(ui.text(activity.getString(R.string.avatar_crop_hint),15f,secondary=true).apply { setPadding(0,ui.dp(8),0,ui.dp(18)) })
            // The circle takes the room left (no scrolling page around it: a scroll view took the finger's drags).
            addView(crop,LinearLayout.LayoutParams(-1,0,1f))
            if(note.isNotBlank())addView(ui.text(note,14f,secondary=true).apply { setPadding(0,ui.dp(14),0,0) })
            addView(ui.button(activity.getString(R.string.avatar_crop_save)) { finish(true) },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(22) })
            addView(ui.text(activity.getString(R.string.avatar_crop_cancel),15f,secondary=true).apply {
                gravity=Gravity.CENTER;setPadding(0,ui.dp(14),0,ui.dp(8));isClickable=true;setOnClickListener { finish(false) } })
        }
        dialog.setContentView(column,ViewGroup.LayoutParams(-1,-1))
        dialog.window?.apply { setBackgroundDrawable(ColorDrawable(ui.ground));setLayout(-1,-1)
            com.skammessenger.ScreenCapturePolicy.follow(activity,this) }
        dialog.setCancelable(true);dialog.setOnCancelListener { finish(false) }
        dialog.show()
    }
    /** The square taken from the photo, in its pixels. */
    private fun square():RectF {
        val side=minOf(source.width,source.height)/zoom
        val left=(centreX*source.width-side/2).coerceIn(0f,source.width-side)
        val top=(centreY*source.height-side/2).coerceIn(0f,source.height-side)
        return RectF(left,top,left+side,top+side)
    }
    private fun clamp() { val s=square();centreX=(s.left+s.width()/2)/source.width;centreY=(s.top+s.height()/2)/source.height }
    private fun finish(save:Boolean) {
        val answer=done ?: return
        done=null
        if(open===this)open=null
        val bytes=if(save)runCatching { render() }.getOrNull() else null
        try { dialog.setOnCancelListener(null);dialog.dismiss() } catch(_:Exception) { }
        source.recycle()
        answer(bytes)
    }
    private fun render():ByteArray {
        val out=Bitmap.createBitmap(SIDE,SIDE,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(out);canvas.drawColor(Color.WHITE)
        val s=square()
        canvas.drawBitmap(source,Rect(s.left.toInt(),s.top.toInt(),s.right.toInt(),s.bottom.toInt()),Rect(0,0,SIDE,SIDE),Paint(Paint.FILTER_BITMAP_FLAG))
        return ByteArrayOutputStream().also { out.compress(Bitmap.CompressFormat.JPEG,92,it);out.recycle() }.toByteArray()
    }
    /** Close from outside (the activity going): the crop answers as cancelled. */
    fun close()=finish(false)

    private inner class CropView(context:Context):View(context) {
        private val paint=Paint(Paint.FILTER_BITMAP_FLAG)
        private val shade=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.argb(150,0,0,0) }
        private val ring=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE;strokeWidth=ui.dp(2).toFloat();color=ui.accent }
        private val hole=Path()
        private var lastX=0f;private var lastY=0f;private var finger=-1
        private val pinch=ScaleGestureDetector(context,object:ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d:ScaleGestureDetector):Boolean {
                // Zoomed around the fingers: the point between them stays under them.
                val side=minOf(width,height).toFloat();val left=(width-side)/2
                val before=square()
                val fx=((d.focusX-left)/side).coerceIn(0f,1f);val fy=(d.focusY/side).coerceIn(0f,1f)
                val px=before.left+fx*before.width();val py=before.top+fy*before.height()
                zoom=(zoom*d.scaleFactor).coerceIn(1f,6f)
                val s=minOf(source.width,source.height)/zoom
                centreX=(px-fx*s+s/2)/source.width;centreY=(py-fy*s+s/2)/source.height
                clamp();invalidate();return true
            }
        })
        init { contentDescription=context.getString(R.string.avatar_crop_title) }
        override fun onMeasure(w:Int,h:Int) {
            val width=MeasureSpec.getSize(w);val room=if(MeasureSpec.getMode(h)==MeasureSpec.UNSPECIFIED)width else MeasureSpec.getSize(h)
            setMeasuredDimension(width,minOf(width,room,ui.dp(420)))
        }
        override fun onDraw(canvas:Canvas) {
            val side=minOf(width,height).toFloat();val left=(width-side)/2
            val target=RectF(left,0f,left+side,side)
            val s=square()
            canvas.drawBitmap(source,Rect(s.left.toInt(),s.top.toInt(),s.right.toInt(),s.bottom.toInt()),target,paint)
            hole.reset();hole.addRect(target,Path.Direction.CW);hole.addCircle(target.centerX(),target.centerY(),side/2,Path.Direction.CCW)
            hole.fillType=Path.FillType.EVEN_ODD
            canvas.drawPath(hole,shade)
            canvas.drawCircle(target.centerX(),target.centerY(),side/2-ring.strokeWidth/2,ring)
        }
        @android.annotation.SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e:MotionEvent):Boolean {
            pinch.onTouchEvent(e)
            parent?.requestDisallowInterceptTouchEvent(true)
            when(e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { finger=e.getPointerId(0);lastX=e.x;lastY=e.y }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> finger=-1
                MotionEvent.ACTION_MOVE -> if(!pinch.isInProgress && e.pointerCount==1) {
                    if(finger!=e.getPointerId(0)) { finger=e.getPointerId(0);lastX=e.x;lastY=e.y }
                    else {
                        val ratio=square().width()/minOf(width,height)
                        centreX-=(e.x-lastX)*ratio/source.width;centreY-=(e.y-lastY)*ratio/source.height
                        lastX=e.x;lastY=e.y;clamp();invalidate()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finger=-1
            }
            return true
        }
    }
}
