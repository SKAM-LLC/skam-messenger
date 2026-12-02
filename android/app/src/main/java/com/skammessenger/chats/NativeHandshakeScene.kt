package com.skammessenger.chats

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import com.skammessenger.wallet.WalletUi
import kotlin.math.abs
import kotlin.math.max

/** handshake.js GEO.compact natively (design/integration/01): a phone and a dashed cloud with dots running between them
 * ([phase] 0..1 of the pulse); [done]: the dots joined into a line ([joined] 0..1) with a check opening in its middle. The
 * 62×20 scene drawn to the view's size - the connection chip and the account's creation (NativeCreatingCover). */
@SuppressLint("ViewConstructor")
internal class NativeHandshakeScene(context:Context,private val ui:WalletUi):View(context) {
    var phase=0f;var done=false;var joined=0f
    private val stroke=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE;strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND }
    private val fill=Paint(Paint.ANTI_ALIAS_FLAG)
    private val cloud=Path();private val r=RectF()
    override fun onDraw(c:Canvas) {
        val k=width/62f;c.save();c.scale(k,height/20f)
        stroke.strokeWidth=1.3f;stroke.color=ui.muted;stroke.pathEffect=null
        r.set(1.2f,2.5f,10.2f,17.5f);c.drawRoundRect(r,2.6f,2.6f,stroke)
        // The cloud, dashed (s .27 of the full one): three bumps over a flat base.
        cloud.reset()
        cloud.moveTo(45f,15f);cloud.lineTo(57f,15f)
        cloud.arcTo(RectF(53.5f,8f,60.5f,15f),90f,-180f,false)
        cloud.arcTo(RectF(47f,4f,56f,13f),-20f,-140f,false)
        cloud.arcTo(RectF(42f,8f,49f,15f),-90f,-180f,false)
        stroke.pathEffect=DashPathEffect(floatArrayOf(1.2f,1.7f),0f);c.drawPath(cloud,stroke);stroke.pathEffect=null
        val n=5;val x1=15.2f;val x2=38.8f;val y=10f
        if(done) {
            stroke.color=ui.accent;stroke.strokeWidth=1.3f
            val mid=(12.6f+41.6f)/2;val half=(41.6f-12.6f)/2*joined
            c.drawLine(mid-half,y,mid+half,y,stroke)
            fill.color=ui.accent;c.drawCircle(mid,y,4.9f*joined,fill)
            if(joined>.5f) { stroke.color=ui.ground;stroke.strokeWidth=1.2f;val a=(joined-.5f)*2
                c.drawLine(mid-2f,y,mid-2f+1.4f*a,y+1.4f*a,stroke);if(a>.5f)c.drawLine(mid-.6f,y+1.4f,mid-.6f+3f*(a-.5f)*2,y+1.4f-3f*(a-.5f)*2,stroke) }
        } else for(i in 0 until n) {
            // A pulse runs from the phone to the cloud: each dot swells (peak 1.5, a .65 halo) as it passes.
            val at=i/(n-1f);val d=abs(phase*1.25f-.12f-at)
            val swell=max(0f,1f-d*3.2f)
            val x=x1+(x2-x1)*at
            if(swell>0f) { fill.color=ui.accent;fill.alpha=(70*swell).toInt();c.drawCircle(x,y,1.15f+3.8f*.65f*swell,fill) }
            fill.color=if(swell>.3f)ui.accent else ui.muted;fill.alpha=255
            c.drawCircle(x,y,1.15f*(1f+.5f*swell),fill)
        }
        c.restore()
    }
}
