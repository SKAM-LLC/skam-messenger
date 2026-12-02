package com.skammessenger.chats

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import com.skammessenger.chats.NadeMath.TAU
import com.skammessenger.chats.NadeMath.mix
import com.skammessenger.chats.NadeMath.smooth
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** The smoke cloud and the HE burst as the preview moves and draws them (stepSmoke/drawSmoke, stepBurst/drawBurst), in its
 * css px on a canvas the overlay has scaled. */
internal object NadeFx {
    private fun rnd(a:Float,b:Float)=a+Random.nextFloat()*(b-a)
    private val SPRITE=Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val ADD=Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply { xfermode=PorterDuffXfermode(PorterDuff.Mode.ADD) }
    private val dst=RectF()
    private fun sprite(c:Canvas,b:Bitmap,x:Float,y:Float,r:Float,rot:Float,alpha:Float,p:Paint=SPRITE) {
        if(alpha<=.01f)return
        p.alpha=(alpha.coerceIn(0f,1f)*255).toInt();c.save();c.translate(x,y);c.rotate(Math.toDegrees(rot.toDouble()).toFloat())
        dst.set(-r,-r,r,r);c.drawBitmap(b,null,dst,p);c.restore() }

    /** The smoke's two drifting layers: opacity, drift x and y (css px a second), tile scale. */
    private val FIELD=arrayOf(floatArrayOf(.85f,9f,4f,2.1f),floatArrayOf(.6f,-6f,7f,2.9f))
    class Puff(var x:Float,var y:Float,var vx:Float,var vy:Float,var r:Float,val gr:Float,val s:Int,var rot:Float,val w:Float,val gone:Float) { var life=0f }
    class Smoke(private val sx:Float,private val sy:Float) {
        var t=0f;private var acc=0f;private val puffs=ArrayList<Puff>()
        val done get()=t>11f
        fun step(dt:Float) {
            t+=dt
            if(t<3) { acc+=(if(t<.7f)70 else 34)*dt
                while(acc>=1) { acc-=1;val jet=t<.7f
                    val a=if(jet)-Math.PI.toFloat()/2+rnd(-1.2f,1.2f) else rnd(0f,TAU);val sp=if(jet)rnd(380f,720f) else rnd(70f,300f)
                    puffs.add(Puff(sx+rnd(-4f,4f),sy-10,cos(a)*sp,sin(a)*sp,if(jet)rnd(9f,16f) else rnd(26f,48f),if(jet)rnd(70f,120f) else rnd(48f,96f),
                        Random.nextInt(5),rnd(0f,TAU),rnd(-.25f,.25f),rnd(8f,11.5f))) } }
            val k=.22f.pow(dt)
            for(p in puffs) { p.life+=dt;p.vx*=k;p.vy*=k
                val cx=sin(p.y*.012f+t*.6f)*14;val cy=cos(p.x*.012f-t*.5f)*10
                p.x+=(p.vx+cx)*dt;p.y+=(p.vy+cy-8)*dt;p.r+=p.gr*dt*max(.12f,1-p.life/5);p.rot+=p.w*dt }
        }
        fun draw(c:Canvas,w:Float,h:Float) {
            val sp=NadeMath.sprites ?: return
            val fill=smooth(.9f,3f,t)*(1-smooth(7.6f,9.6f,t))*.9f
            if(fill>.005f) {
                c.drawColor(Color.argb((fill*255).toInt(),0xA9,0xAF,0xB6))
                for(layer in FIELD) { val (k,vx,vy,sc)=layer
                    val s=220*sc;val ox=(t*vx)%s;val oy=(t*vy)%s;SPRITE.alpha=(fill*k*255).toInt()
                    var x=-s+ox;while(x<w) { var y=-s+oy;while(y<h) { dst.set(x,y,x+s+1,y+s+1);c.drawBitmap(sp.field,null,dst,SPRITE);y+=s };x+=s }
                }
            }
            // The cloud thins as one,
            // each puff within half a second of the others, and it is gone with the haze.
            for(p in puffs) { val at=8.2f+(p.gone-8f)*.15f
                sprite(c,sp.puffs[p.s],p.x,p.y,p.r*1.3f,p.rot,min(1f,p.life*2.5f)*(1-smooth(at,at+2f,t))) }
        }
    }

    private const val LIGHT=0;private const val CORE=1;private const val RING=2;private const val DUST=3;private const val FIRE=4
    private const val JET=5;private const val SPARK=6;private const val CHUNK=7;private const val SOOT=8
    private val DRAG=floatArrayOf(1f,1f,1f,.03f,.012f,.05f,.1f,.06f,.25f)
    class P(val type:Int,var x:Float,var y:Float,var vx:Float=0f,var vy:Float=0f,var r:Float=0f,val gr:Float=0f,val s:Int=0,var rot:Float=0f,
            var w:Float=0f,var life:Float=0f,val max:Float=1f,val heat:Float=0f,val small:Boolean=false,val poly:FloatArray?=null,val burning:Boolean=false) { var trail=0f }
    class Burst(cx:Float,cy:Float) {
        private val ps=ArrayList<P>()
        val done get()=ps.isEmpty()
        init {
            ps.add(P(LIGHT,cx,cy,max=.75f));ps.add(P(CORE,cx,cy,max=.22f));ps.add(P(RING,cx,cy,max=.42f))
            fun dir(sp:Float):Pair<Float,Float> { val a=rnd(0f,TAU);return cos(a)*sp to sin(a)*sp }
            repeat(46) { val a=rnd(0f,TAU);val sp=rnd(420f,760f)
                ps.add(P(DUST,cx+cos(a)*14,cy+sin(a)*14,cos(a)*sp,sin(a)*sp,rnd(10f,22f),s=Random.nextInt(3),rot=rnd(0f,TAU),max=rnd(.8f,1.5f))) }
            repeat(78) { val (vx,vy)=dir(Random.nextFloat().pow(.7f)*rnd(120f,760f))
                ps.add(P(FIRE,cx+rnd(-6f,6f),cy+rnd(-6f,6f),vx,vy-40,rnd(20f,50f),s=Random.nextInt(4),rot=rnd(0f,TAU),w=rnd(-2f,2f),max=rnd(.45f,1.15f),heat=rnd(0f,.8f))) }
            repeat(18) { val (vx,vy)=dir(rnd(700f,1100f));ps.add(P(JET,cx,cy,vx,vy,rnd(14f,24f),s=Random.nextInt(4),max=rnd(.18f,.32f))) }
            repeat(110) { val (vx,vy)=dir(rnd(600f,1700f));ps.add(P(SPARK,cx,cy,vx,vy,max=rnd(.2f,.75f))) }
            repeat(64) { val (vx,vy)=dir(rnd(300f,1150f));val burn=Random.nextFloat()<.3f
                val poly=FloatArray(10).also { for(k in 0 until 5) { val a=k/5f*TAU+rnd(-.4f,.4f);val r=rnd(1f,4.5f);it[k*2]=cos(a)*r;it[k*2+1]=sin(a)*r } }
                ps.add(P(CHUNK,cx,cy,vx,vy,rot=rnd(0f,TAU),w=rnd(-20f,20f),max=if(burn)rnd(1.2f,2.6f) else rnd(.6f,1.4f),poly=poly,burning=burn)) }
            repeat(46) { val (vx,vy)=dir(rnd(30f,240f))
                ps.add(P(SOOT,cx+rnd(-20f,20f),cy+rnd(-20f,20f),vx,vy-30,rnd(26f,58f),rnd(30f,70f),Random.nextInt(4),rnd(0f,TAU),rnd(-.4f,.4f),-rnd(.06f,.6f),rnd(2.6f,5f))) }
        }
        fun step(dt:Float) {
            val born=ArrayList<P>()
            val it=ps.iterator()
            while(it.hasNext()) { val p=it.next();p.life+=dt;if(p.life<0)continue
                if(p.life>p.max) { it.remove();continue }
                val k=DRAG[p.type].pow(dt);p.vx*=k;p.vy*=k;p.x+=p.vx*dt;p.y+=p.vy*dt
                when(p.type) {
                    FIRE -> { p.vy-=70*dt;p.r+=38*dt;p.rot+=p.w*dt }
                    SOOT -> { p.vy-=22*dt;p.r+=p.gr*dt*max(.1f,1-p.life/4);p.rot+=p.w*dt }
                    DUST -> p.r+=60*dt
                    CHUNK -> { p.rot+=p.w*dt;p.w*=.2f.pow(dt)
                        if(p.burning) { p.trail+=dt;while(p.trail>=.05f) { p.trail-=.05f
                            born.add(P(SOOT,p.x,p.y,0f,-10f,4f,26f,Random.nextInt(4),rnd(0f,TAU),0f,0f,.9f,small=true)) } } }
                }
            }
            ps.addAll(born)
        }
        private val chunkPaint=Paint(Paint.ANTI_ALIAS_FLAG)
        private val line=Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth=1.4f;strokeCap=Paint.Cap.ROUND;xfermode=PorterDuffXfermode(PorterDuff.Mode.ADD) }
        private val ring=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE;color=Color.rgb(0xFF,0xF0,0xD8);xfermode=PorterDuffXfermode(PorterDuff.Mode.ADD) }
        private val glow=Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode=PorterDuffXfermode(PorterDuff.Mode.ADD) }
        private val path=Path()
        fun draw(c:Canvas,w:Float,h:Float) {
            val sp=NadeMath.sprites
            for(p in ps) { if(p.life<0)continue;val k=p.life/p.max
                when(p.type) {
                    SOOT -> if(sp!=null)sprite(c,sp.soot[p.s],p.x,p.y,p.r*1.2f,p.rot,(if(p.small).4f else .62f)*min(1f,p.life*3)*(1-smooth(.3f,1f,k)))
                    DUST -> if(sp!=null)sprite(c,sp.dust[p.s],p.x,p.y,p.r*1.3f,p.rot,.45f*(1-k))
                    CHUNK -> { val poly=p.poly ?: continue
                        chunkPaint.color=if(p.burning)Color.rgb(0x2a,0x14,0x08) else Color.rgb(0x16,0x12,0x0f);chunkPaint.alpha=((1-smooth(.7f,1f,k))*255).toInt()
                        path.rewind();for(i in 0 until 5) { val cs=cos(p.rot);val sn=sin(p.rot);val px=p.x+poly[i*2]*cs-poly[i*2+1]*sn;val py=p.y+poly[i*2]*sn+poly[i*2+1]*cs
                            if(i==0)path.moveTo(px,py) else path.lineTo(px,py) };path.close();c.drawPath(path,chunkPaint) }
                }
            }
            for(p in ps) { if(p.life<0)continue;val k=p.life/p.max
                when(p.type) {
                    FIRE -> if(sp!=null) { val temp=min(6f,(k+p.heat*.2f)*7.5f);val i0=floor(temp).toInt().coerceIn(0,6);val f=temp-i0;val a=(1-smooth(.6f,1f,k))*.95f
                        sprite(c,sp.fire[p.s][i0],p.x,p.y,p.r,p.rot,a*(1-f),ADD);sprite(c,sp.fire[p.s][min(6,i0+1)],p.x,p.y,p.r,p.rot,a*f,ADD) }
                    JET -> if(sp!=null) { ADD.alpha=((1-k)*.9f*255).toInt();c.save();c.translate(p.x,p.y);c.rotate(Math.toDegrees(atan2(p.vy,p.vx).toDouble()).toFloat())
                        dst.set(-3*p.r,-p.r,p.r,p.r);c.drawBitmap(sp.fire[p.s][1],null,dst,ADD);c.restore() }
                    SPARK -> { line.color=if(k<.3f)Color.rgb(0xFF,0xF3,0xC4) else Color.rgb(0xFF,0xB2,0x4A);line.alpha=((1-k)*255).toInt()
                        c.drawLine(p.x,p.y,p.x-p.vx*.02f,p.y-p.vy*.02f,line) }
                    CHUNK -> if(p.burning) { glow.shader=RadialGradient(p.x,p.y,7f,Color.rgb(0xFF,0xC0,0x60),Color.argb(0,255,90,20),Shader.TileMode.CLAMP)
                        glow.alpha=((1-k)*.9f*255).toInt();c.drawCircle(p.x,p.y,7f,glow) }
                    CORE -> if(sp!=null) { sprite(c,sp.fire[0][0],p.x,p.y,70+k*120,0f,1-k,ADD);sprite(c,sp.fire[1][0],p.x,p.y,50+k*80,1f,1-k,ADD) }
                    RING -> { ring.strokeWidth=2+(1-k)*5;ring.alpha=((1-k)*.55f*255).toInt();c.drawCircle(p.x,p.y,18+k.pow(.6f)*290,ring) }
                    LIGHT -> { val a=(1-k)*(1-k)*(.85f+.15f*sin(p.life*90));val r=mix(160f,760f,sqrt(k))
                        glow.shader=RadialGradient(p.x,p.y,r,intArrayOf(Color.argb(242,255,190,110),Color.argb(89,255,152,66),Color.argb(0,255,190,110)),floatArrayOf(0f,.35f,1f),Shader.TileMode.CLAMP)
                        glow.alpha=(a.coerceIn(0f,1f)*255).toInt();c.drawRect(0f,0f,w,h,glow) }
                }
            }
            glow.shader=null
        }
    }
}
