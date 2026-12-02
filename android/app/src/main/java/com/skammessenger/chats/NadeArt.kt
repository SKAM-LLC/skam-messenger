package com.skammessenger.chats

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import kotlin.math.min

/** The three grenades as the preview paints them (paintNade): a 40x48 sprite around (20,24), made once at 3x. */
internal object NadeArt {
    private const val RES=3f
    private val made=HashMap<String,Bitmap>()
    @Synchronized fun sprite(kind:String):Bitmap=made.getOrPut(kind) {
        val b=Bitmap.createBitmap((40*RES).toInt(),(48*RES).toInt(),Bitmap.Config.ARGB_8888)
        val g=Canvas(b);g.scale(RES,RES);g.translate(20f,24f);paint(g,kind);b }
    /** [kind] at (x,y) in the caller's units, turned by [rot] radians and scaled by [s]. */
    fun draw(c:Canvas,kind:String,x:Float,y:Float,rot:Float,s:Float=1f,paint:Paint?=null) {
        c.save();c.translate(x,y);c.rotate(Math.toDegrees(rot.toDouble()).toFloat());c.scale(s,s)
        c.drawBitmap(sprite(kind),null,RectF(-20f,-24f,20f,24f),paint ?: BITMAP);c.restore() }
    private val BITMAP=Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    private fun c(s:String)=Color.parseColor(s)
    private fun lin(x0:Float,x1:Float,vararg stops:Pair<Float,Int>)=LinearGradient(x0,0f,x1,0f,stops.map { it.second }.toIntArray(),
        stops.map { it.first }.toFloatArray(),Shader.TileMode.CLAMP)
    private val OLIVE=arrayOf(0f to c("#262B19"),.22f to c("#505A36"),.4f to c("#7C8758"),.55f to c("#5B653D"),.8f to c("#3A4126"),1f to c("#22261A"))
    private val STEEL=arrayOf(0f to c("#4A4F53"),.3f to c("#9EA4A8"),.45f to c("#D7DBDE"),.65f to c("#8D9397"),1f to c("#43484C"))
    private fun fill(sh:Shader?=null,col:Int=Color.BLACK)=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.FILL;color=col;shader=sh }
    private fun stroke(w:Float,col:Int=Color.BLACK,sh:Shader?=null)=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style=Paint.Style.STROKE;strokeWidth=w;color=col;shader=sh;strokeJoin=Paint.Join.ROUND;strokeCap=Paint.Cap.ROUND }
    private fun rr(g:Canvas,x:Float,y:Float,w:Float,h:Float,r:Float,p:Paint)=g.drawRoundRect(RectF(x,y,x+w,y+h),r,r,p)

    private fun fuze(g:Canvas,top:Float,half:Float) {
        rr(g,-half,top,half*2,6.5f,1.2f,fill(lin(-half,half,*STEEL)))
        g.drawRect(-half,top+5.2f,half,top+6.5f,fill(col=Color.argb(89,0,0,0)))
        rr(g,-2.4f,top-2.2f,4.8f,2.6f,.8f,fill(lin(-2.4f,2.4f,*STEEL)))
    }
    private fun lever(g:Canvas,top:Float,path:Path) {
        g.drawPath(path,fill(lin(-2f,12f,0f to c("#5E6640"),.5f to c("#8E9767"),1f to c("#4A5131"))))
        g.drawPath(path,stroke(.5f,c("#2B3020")))
        g.drawLine(-1.5f,top-3f,5.2f,top-3.4f,stroke(.5f,Color.argb(115,230,236,210)))
    }
    private fun ring(g:Canvas,x:Float,y:Float,r:Float) {
        fun oval(cx:Float,cy:Float)=RectF(cx-r,cy-r*.86f,cx+r,cy+r*.86f)
        g.save();g.rotate(-20f,x,y);g.drawOval(oval(x,y),stroke(1.7f,c("#5E6468")))
        g.drawArc(oval(x-.2f,y-.3f),194.8f,114.6f,false,stroke(.7f,c("#E6EAEC")));g.restore()
        g.drawLine(x+r*.8f,y+.6f,x+r+2.4f,y+1.6f,stroke(1f,c("#7C8286")))
    }
    private fun path(vararg pts:Float):Path=Path().apply {
        // M x y, then L (2 numbers) or Q (4 numbers) by the marker: NaN before a Q.
        moveTo(pts[0],pts[1]);var i=2
        while(i<pts.size) { if(pts[i].isNaN()) { quadTo(pts[i+1],pts[i+2],pts[i+3],pts[i+4]);i+=5 } else { lineTo(pts[i],pts[i+1]);i+=2 } }
        close() }
    private val Q=Float.NaN

    private fun paint(g:Canvas,kind:String) {
        when(kind) {
            "smoke" -> {
                val body=Path().apply { addRoundRect(RectF(-8.5f,-9f,8.5f,17f),floatArrayOf(2f,2f,2f,2f,2.6f,2.6f,2.6f,2.6f),Path.Direction.CW) }
                g.drawPath(body,fill(lin(-8.5f,8.5f,*OLIVE)))
                g.drawRect(-8.5f,-6.5f,8.5f,-2.3f,fill(lin(-8.5f,8.5f,0f to c("#8F928A"),.4f to c("#E4E6E0"),.6f to c("#C6C9C1"),1f to c("#7C7F77"))))
                g.drawRect(-8.5f,-9f,8.5f,-8.1f,fill(col=Color.argb(89,255,255,255)))
                g.drawRect(-8.5f,15.8f,8.5f,17f,fill(col=Color.argb(89,0,0,0)))
                for(y in floatArrayOf(3f,9f))g.drawRect(-8.5f,y,8.5f,y+.6f,fill(col=Color.argb(46,0,0,0)))
                fuze(g,-15.5f,4.2f)
                lever(g,-15.5f,path(-1.5f,-18.2f,5.5f,-18.6f,Q,10.6f,-17.4f,10.2f,-11f,9.9f,6f,8.4f,6.2f,8.6f,-11f,Q,8.8f,-15.4f,5f,-16.4f,-1.5f,-16.2f))
                ring(g,-7.2f,-16.4f,3.9f)
            }
            "flash" -> {
                rr(g,-8f,-9.5f,16f,25.5f,1.5f,fill(lin(-8f,8f,*OLIVE)))
                for(y in floatArrayOf(-11f,14.5f))rr(g,-8.8f,y,17.6f,3f,1f,fill(lin(-8.8f,8.8f,0f to c("#1E2215"),.4f to c("#58613E"),1f to c("#1C1F14"))))
                for(y in floatArrayOf(-4.5f,2.5f,9.5f)) for((x,rx) in listOf(-5.6f to 1.1f,0f to 1.9f,5.6f to 1.1f)) {
                    val o=RectF(x-rx,y-2.6f,x+rx,y+2.6f);g.drawOval(o,fill(col=c("#0E100B")))
                    g.drawArc(o,11.5f,157.1f,false,stroke(.5f,Color.argb(89,190,200,160))) }
                fuze(g,-17f,4f)
                lever(g,-17f,path(-1.5f,-19.7f,5.2f,-20.1f,Q,10f,-19f,9.8f,-12.5f,9.6f,8f,8.1f,8.2f,8.2f,-12.5f,Q,8.4f,-17f,4.8f,-17.9f,-1.5f,-17.7f))
                ring(g,-7f,-17.8f,3.8f)
            }
            else -> {
                g.drawCircle(0f,5f,11.5f,fill(RadialGradient(-3.4f,1.4f,14.5f,intArrayOf(c("#9AA474"),c("#5C6740"),c("#353C25"),c("#1B1F13")),
                    floatArrayOf(0f,.3f,.72f,1f),Shader.TileMode.CLAMP)))
                g.save();g.clipPath(Path().apply { addCircle(0f,5f,11.5f,Path.Direction.CW) })
                g.drawArc(RectF(-11.4f,-4f,11.4f,1.6f),4.6f,170.8f,false,stroke(1.6f,sh=lin(-11f,11f,0f to c("#7A6520"),.35f to c("#E8CB4E"),.6f to c("#C9AC36"),1f to c("#6E5A1A"))))
                g.restore()
                g.drawRect(-3.4f,-8.5f,3.4f,-4.9f,fill(lin(-3.4f,3.4f,*STEEL)))
                fuze(g,-13f,4f)
                lever(g,-13f,path(-1.5f,-15.7f,5.2f,-16.1f,Q,9.4f,-15f,9.6f,-9.5f,Q,12.6f,-3f,11.6f,5f,10.2f,5f,Q,11f,-2.6f,8f,-9.3f,Q,7.8f,-13.2f,4.8f,-13.9f,-1.5f,-13.7f))
                ring(g,-7f,-13.8f,3.7f)
            }
        }
    }
    /** The grenade as an icon (the radio card, the command list): tilted a little, filling its bounds. */
    class Icon(private val kind:String):Drawable() {
        override fun draw(canvas:Canvas) { val b=bounds;val s=min(b.width()/40f,b.height()/48f)*1.12f
            NadeArt.draw(canvas,kind,b.exactCenterX(),b.exactCenterY(),.1f,s) }
        override fun setAlpha(alpha:Int)=Unit
        override fun setColorFilter(colorFilter:ColorFilter?)=Unit
        @Deprecated("Deprecated in Java") override fun getOpacity()=PixelFormat.TRANSLUCENT
    }
}
