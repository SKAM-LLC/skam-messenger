package com.skammessenger.chats

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.provider.Settings
import android.view.View

/** The «Росчерк»'s timing, apart from the view (tested on the JVM, StrokeTimingTest). */
internal object StrokeTiming {
    /** The cells in writing order (column, row), as chatlist.js CHATS_LOADING_STROKE. */
    val STROKE=listOf(4 to 0,3 to 0,2 to 0,1 to 0,0 to 1,0 to 2,1 to 3,2 to 3,3 to 3,4 to 4,4 to 5,3 to 6,2 to 6,1 to 6,0 to 6)
    /** Milliseconds from [age] (since the mark began, the default timing) until every cell of the S stands at once:
     * cell k holds from 7% to 53.5% of its pass, so the whole letter stands while age-start is in
     * [7%·cycle + 14·step, 53.5%·cycle] of each pass. */
    fun untilWhole(age:Long,cycleMs:Long=3100,stepMs:Long=79,startMs:Long=-1210):Long {
        val from=(cycleMs*.07).toLong()+(STROKE.size-1)*stepMs+40;val to=(cycleMs*.535).toLong()-40
        val t=Math.floorMod(age-startMs,cycleMs)
        return when { t in from..to -> 0L;t<from -> from-t;else -> cycleMs-t+from }
    }
    /** skam-stroke: 0% 0, 2% 1, 7%..53.5% .85, 59.3%..100% 0 (eased out between). */
    fun opacity(t:Float):Float {
        fun ease(x:Float)=1f-(1f-x)*(1f-x)
        return when {
            t<.02f -> ease(t/.02f)
            t<.07f -> 1f-.15f*ease((t-.02f)/.05f)
            t<.535f -> .85f
            t<.593f -> .85f*(1f-ease((t-.535f)/.058f))
            else -> 0f
        }
    }
}

/** The designer's «Росчерк» natively (2026-10-21, public/css/brand.css skam-stroke): the pixel S of the «Сетка» mark (5x7
 * cells of public/brand/mark.svg) written cell by cell from the top right, held, and gone in the same order, again and again.
 * The first frame is the finished S, as on the splash and the page's start screen, so a switch from them has no seam. With
 * the phone's animations off the S just stands. Draws only while attached and shown. */
internal class StrokeMark(context:Context,color:Int,private val cycleMs:Long=3100,private val stepMs:Long=79,private val startMs:Long=-1210):View(context) {
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color=color }
    private val cell=RectF()
    private val still=runCatching { Settings.Global.getFloat(context.contentResolver,Settings.Global.ANIMATOR_DURATION_SCALE,1f)==0f }.getOrDefault(false)
    private val born=SystemClock.uptimeMillis()
    init { importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas:Canvas) {
        val unit=minOf(width,height)/128f;val left=(width-128f*unit)/2;val top=(height-128f*unit)/2
        val now=SystemClock.uptimeMillis()-born
        for((k,c) in StrokeTiming.STROKE.withIndex()) {
            val alpha=if(still)0.85f else {
                val local=Math.floorMod(now-startMs-k*stepMs,cycleMs)
                StrokeTiming.opacity(local.toFloat()/cycleMs)
            }
            if(alpha<=0.01f)continue
            paint.alpha=(alpha*255).toInt().coerceIn(0,255)
            val x=25f+16f*c.first;val y=9f+16f*c.second
            cell.set(left+x*unit,top+y*unit,left+(x+14f)*unit,top+(y+14f)*unit)
            canvas.drawRoundRect(cell,3.5f*unit,3.5f*unit,paint)
        }
        if(!still && isShown)postInvalidateOnAnimation()
    }
    override fun onVisibilityChanged(changed:View,visibility:Int) { super.onVisibilityChanged(changed,visibility);if(visibility==VISIBLE)invalidate() }
}
