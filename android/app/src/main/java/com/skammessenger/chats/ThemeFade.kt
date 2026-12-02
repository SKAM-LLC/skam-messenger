package com.skammessenger.chats

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.ImageView

/** A theme change flows from the old colours into the
 * new ones. A picture of the window as it was is laid over it, every open screen is drawn again in the new theme under it, and
 * the picture fades out - each point of the screen goes from its old colour to its new one. The system's «animations off»
 * makes it instant (ViewPropertyAnimator follows the animator duration scale). */
internal object ThemeFade {
    private const val MS=450L
    /** A finger on the screen during the fade: the old look goes this fast (the page moved under it and left a trail). */
    private const val TOUCHED_MS=90L
    /** The new screens settle (the themes' row takes its place, the lists their rows) before the old look starts to go. */
    private const val SETTLE_MS=60L
    private val ease=PathInterpolator(.4f,0f,.2f,1f)

    /** Main: [change] draws the screens again in the new theme; it runs once, under the old look's picture when one can be
     * taken (the window's own pixels, its surfaces too; a draw of its views on older phones), at once when not. */
    fun over(activity:Activity,change:()->Unit) {
        val decor=activity.window?.decorView as? ViewGroup
        val w=decor?.width ?: 0;val h=decor?.height ?: 0
        if(decor==null || w<=0 || h<=0 || !decor.isAttachedToWindow) { change();return }
        val bitmap=runCatching { Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888) }.getOrNull() ?: run { change();return }
        var done=false
        val main=Handler(Looper.getMainLooper())
        val lay={ took:Boolean ->
            if(!done) {
                done=true
                if(took && !activity.isFinishing && !activity.isDestroyed && decor.isAttachedToWindow) cover(decor,bitmap,change)
                // Never recycled here: a copy that answers late may still be writing into it (the collector takes it).
                else change()
            }
        }
        if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.O) {
            val window=activity.window
            val asked=runCatching { PixelCopy.request(window,bitmap,{ result -> lay(result==PixelCopy.SUCCESS) },main) }.isSuccess
            if(!asked) lay(drawn(decor,bitmap))
            // A copy that never answers never holds the change back.
            else main.postDelayed({ lay(false) },250L)
        } else lay(drawn(decor,bitmap))
    }
    private fun drawn(decor:View,bitmap:Bitmap)=runCatching { decor.draw(Canvas(bitmap));true }.getOrDefault(false)
    private fun cover(decor:ViewGroup,bitmap:Bitmap,change:()->Unit) {
        val picture=ImageView(decor.context).apply {
            setImageBitmap(bitmap);scaleType=ImageView.ScaleType.FIT_XY
            importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            // Above every screen drawn again under it (they come later and some rise), with no shadow of its own.
            outlineProvider=null;translationZ=100_000f
        }
        decor.addView(picture,ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
        var gone=false
        val remove={ if(!gone) { gone=true;decor.removeView(picture);picture.setImageDrawable(null);bitmap.recycle() } }
        // A touch takes the old look
        // away at once and is passed on - the picture is no target of its own.
        picture.setOnTouchListener { _,e ->
            if(e.actionMasked==android.view.MotionEvent.ACTION_DOWN && !gone) {
                picture.animate().cancel();picture.animate().alpha(0f).setStartDelay(0).setDuration(TOUCHED_MS).withEndAction(remove).start() }
            false }
        try { change() }
        finally {
            picture.animate().alpha(0f).setStartDelay(SETTLE_MS).setDuration(MS).setInterpolator(ease).withEndAction(remove).start()
        }
    }
}
