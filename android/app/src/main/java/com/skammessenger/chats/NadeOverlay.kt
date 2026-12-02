package com.skammessenger.chats

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import com.skammessenger.chats.NadeMath.TAU
import com.skammessenger.chats.NadeMath.mix
import com.skammessenger.chats.NadeMath.smooth
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** Over a group's messages (QA): the thrown grenades flying and bouncing off the bubbles, the smoke, the
 * flash and the HE blast with its flying pieces, as the preview does them. It takes no touches; [host] is the chat view.
 * The view lies over the messages. A grenade comes in from the screen's own edges and the flash takes the whole screen, so what is outside the view is drawn by the host over the header and the composer ([drawOver]). */
@SuppressLint("ViewConstructor")
internal class NadeOverlay(context:Context,private val host:Host):View(context) {
    class Plat(val key:String,val x:Float,val y:Float,val w:Float,val h:Float)
    interface Host {
        /** Device px per the preview's css px. */
        val unit:Float
        /** The bubbles on the screen, in this view's css px. */
        fun platforms():List<Plat>
        /** The bubbles near a blast at (cx,cy) with their pictures, and the one the scorch stays with ([on] first). */
        fun targets(cx:Float,cy:Float,on:String?):Pair<List<NadeWreck.Target>,NadeWreck.Target?>
        fun wrecked(r:NadeWreck.Result)
        /** The messages as they look now (the flash's afterimage), at half size; null: none. */
        fun capture():Bitmap?
        fun blur(px:Float)
        fun shake(dx:Float,dy:Float,deg:Float)
        /** The screen over this view (the header) and under it (the composer, down to the keyboard or the screen's edge), and
         * the whole screen's height, in css px. */
        val above:Float
        val below:Float
        val full:Float
        /** What the host draws over itself ([drawOver]) changed. */
        fun redraw()
    }
    private class Nade(val kind:String,var x:Float,var y:Float,var vx:Float,var vy:Float,var rot:Float,var spin:Float,val aim:String?,
                       /** The throw's
                        * own seed and the spot on its message, the same on every phone - it comes to rest there and bursts there. */
                       val seed:Int,val fx:Float) {
        var on:String?=null;var onX=0f;var resting=false;var rest=0f;var age=0f;var bounces=0;var entered=false;var free=false
        /** Where the aimed message was a frame ago (NaN: not looked at yet). */
        var aimX=Float.NaN;var aimY=0f
        var smoke:NadeFx.Smoke?=null }
    private class Flying(val p:NadeWreck.Piece) { var x=0f;var y=0f;var a=0f;var t=0f }
    private val nades=ArrayList<Nade>();private val smokes=ArrayList<NadeFx.Smoke>();private val bursts=ArrayList<NadeFx.Burst>()
    private val pieces=ArrayList<Flying>()
    private var flashT=-1f;private var flashAt=0f to 0f;private var ghost:Bitmap?=null
    private var shake=0f
    private var last=0L;private var running=false
    var capturing=false
    private fun rnd(a:Float,b:Float)=a+Random.nextFloat()*(b-a)
    init { isClickable=false;isFocusable=false;importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO }

    private val cw get()=width/host.unit
    private val vh get()=height/host.unit

    /** A grenade of [kind] thrown now (the preview's throwNade). It comes from the screen's edges - the left, the right, from
     * under the composer or from over the header - not from the messages' own window. Every phone throws it
     * the same - its side, its flight and its spin from the throw's [seed], at the message [target] chosen by the throw (one of
     * the messages before it, which every phone has), at [fx] of that message's width; a target not on the screen: one that is,
     * chosen by the same seed. */
    fun throwNade(kind:String,seed:Int,target:String?,fx:Float) {
        if(!Motion.enabled() || width==0)return
        NadeMath.prepare()
        val r=Random(seed)
        fun rnd(a:Float,b:Float)=a+r.nextFloat()*(b-a)
        val g=G;val all=host.platforms().filter { it.y>30 && it.y<vh-20 }
        val aim=all.firstOrNull { it.key==target } ?: all.getOrNull(seed%maxOf(1,all.size))
        val tx=if(aim!=null)aim.x+fx*aim.w else cw*rnd(.3f,.7f);val ty=(aim?.y ?: (vh-4))-17
        val above=max(20f,ty-rnd(40f,260f))
        val side=(seed/13)%4
        var x0:Float;var y0:Float;var t:Float
        when(side) {
            0 -> { x0=-30f;y0=above;t=rnd(.75f,1f) }
            1 -> { x0=cw+30;y0=above;t=rnd(.75f,1f) }
            2 -> { x0=(tx+rnd(-90f,90f)).coerceIn(20f,cw-20);y0=vh+host.below+40;t=rnd(1f,1.2f) }
            // From over the header it only falls: a longer flight would send it up out of the screen first.
            else -> { x0=(tx+rnd(-70f,70f)).coerceIn(20f,cw-20);y0=-host.above-30;t=min(rnd(.55f,.75f),.9f*sqrt(2*(ty-y0)/g)) }
        }
        fun apex(tt:Float):Float { val v=(ty-y0)/tt-.5f*g*tt;return if(v<0)y0-v*v/(2*g) else Float.POSITIVE_INFINITY }
        if(side!=3) { var n=0;while(n++<40 && apex(t)<24 && t>.32f)t*=.95f }
        nades.add(Nade(kind,x0,y0,(tx-x0)/t,(ty-y0)/t-.5f*g*t,rnd(0f,TAU),rnd(8f,14f)*(if(r.nextBoolean())1 else -1),aim?.key,seed,fx))
        start()
    }
    private fun start() { if(running)return;running=true;last=System.nanoTime();postOnAnimation(frame) }
    private val frame=object:Runnable { override fun run() {
        if(!running)return
        val now=System.nanoTime();val dt=min(1/30f,(now-last)/1e9f);last=now
        runCatching { step(dt) }.onFailure { android.util.Log.w("SKAM","nades: "+it.javaClass.simpleName);stop() }
        invalidate()
        val out=nades.isNotEmpty() || flashT>=0;if(out || over)host.redraw();over=out
        if(nades.isEmpty() && smokes.isEmpty() && bursts.isEmpty() && pieces.isEmpty() && flashT<0 && shake<=0) { running=false;host.shake(0f,0f,0f) }
        else postOnAnimation(this)
    } }
    /** The chat closed: everything flying stops (the damage done stays with the bubbles). */
    fun stop() { running=false;removeCallbacks(frame);nades.clear();smokes.clear();bursts.clear();pieces.clear()
        if(flashT>=0)host.blur(0f);flashT=-1f;ghost=null;shake=0f;host.shake(0f,0f,0f);invalidate();over=false;host.redraw() }
    /** The host drew a grenade or the flash at the last frame. */
    private var over=false

    private fun step(dt:Float) {
        val plats=host.platforms();val floorY=vh-4
        val ni=nades.iterator()
        while(ni.hasNext()) { val n=ni.next();n.age+=dt
            when(n.kind) {
                // Review 2026-11-10: two clouds at most - a third smoke lands and goes out.
                "smoke" -> { if(n.resting && n.rest>.25f && n.smoke==null) { if(smokes.size>=2) { ni.remove();continue }
                        n.smoke=NadeFx.Smoke(n.x,n.y).also { smokes.add(it) };NadeSound.hiss() }
                    if((n.smoke?.t ?: 0f)>1.4f) { ni.remove();continue } }
                "flash" -> if(n.age>1.6f && (n.resting || n.age>2.2f)) { popFlash(n);ni.remove();continue }
                else -> if((n.resting && n.rest>.45f) || n.age>2.4f) { explode(n);ni.remove();continue }
            }
            if(n.resting) {
                n.rest+=dt;n.vx*=.04f.pow(dt);n.x+=n.vx*dt;n.rot+=n.vx/11*dt
                val p=n.on?.let { k -> plats.firstOrNull { it.key==k } }
                if(p!=null) { n.x+=p.x-n.onX;n.onX=p.x;n.y=p.y-17
                    if(p.key==n.aim)n.x=p.x+n.fx*p.w
                    if(n.x<p.x+2 || n.x>p.x+p.w-2) { n.resting=false;n.on=null;n.vy=0f;n.free=true } }
                continue
            }
            if(!n.free && n.aim!=null) {
                // The aimed message moved (a new one came under it, the keyboard went): the flight moves with it and still
                // lands on it. Gone from the screen, the grenade lands on whatever it meets.
                val a=plats.firstOrNull { it.key==n.aim }
                if(a==null || a.y<=30 || a.y>=vh-20)n.free=true
                else { if(!n.aimX.isNaN()) { n.x+=a.x-n.aimX;n.y+=a.y-n.aimY };n.aimX=a.x;n.aimY=a.y }
            }
            val before=n.y+17;n.vy+=G*dt;n.x+=n.vx*dt;n.y+=n.vy*dt;n.rot+=n.spin*dt
            if(!n.entered && n.x>10 && n.x<cw-10 && n.y>0)n.entered=true
            if(n.entered && (n.x<8 || n.x>cw-8)) { n.x=n.x.coerceIn(8f,cw-8);n.vx=-n.vx*.45f;NadeSound.clink() }
            if(n.vy>0) { val after=n.y+17
                val hit=plats.filter { (n.free || it.key==n.aim) && before<=it.y && after>=it.y && n.x>=it.x+3 && n.x<=it.x+it.w-3 }.minByOrNull { it.y }
                if(hit!=null || after>=floorY) {
                    n.y=(hit?.y ?: floorY)-17;n.on=hit?.key;n.onX=hit?.x ?: 0f;n.bounces++
                    if(hit!=null && hit.key==n.aim) { n.x=hit.x+n.fx*hit.w;n.vx=0f }
                    if(n.vy>300 && n.bounces<4) { NadeSound.clink();n.vy=-n.vy*(if(n.kind=="he").32f else .42f);n.vx*=.72f;n.spin=n.vx/11+rnd(-3f,3f) }
                    else { n.resting=true;n.vy=0f;n.spin=0f }
                }
            }
        }
        smokes.forEach { it.step(dt) };smokes.removeAll { it.done }
        if(flashT>=0) { flashT+=dt;val s=flashT/FLASH;host.blur(9*(1-smooth(.6f,3.6f,s))*host.unit);if(s>4.7f) { flashT=-1f;ghost=null;host.blur(0f) } }
        bursts.forEach { it.step(dt) };bursts.removeAll { it.done }
        if(shake>0) { shake=max(0f,shake-dt);val m=30*(shake/.75f).pow(2)*host.unit
            host.shake(rnd(-m,m),rnd(-m,m),rnd(-m,m)/host.unit*.04f) }
        val pit=pieces.iterator()
        while(pit.hasNext()) { val f=pit.next();val p=f.p;f.t+=dt
            // The torn pieces go about five seconds after the blast (the preview left them lying).
            if(f.t>5f) { pit.remove();continue }
            val k=(if(f.t<.45f).05f else .002f).pow(dt);p.vx*=k;p.vy*=k
            f.x+=p.vx*dt;f.y+=p.vy*dt;f.a+=p.va*.03f.pow(f.t)*dt
            val gx=p.ox+p.px+f.x;val gy=p.oy+p.py+f.y
            if(gx<16) { f.x+=16-gx;p.vx=abs(p.vx)*.35f } else if(gx>cw-16) { f.x-=gx-(cw-16);p.vx=-abs(p.vx)*.35f }
            if(gy>vh-10) { f.y-=gy-(vh-10);p.vy=-abs(p.vy)*.3f } else if(gy<10) { f.y+=10-gy;p.vy=abs(p.vy)*.3f }
        }
    }
    private fun popFlash(n:Nade) {
        // Review 2026-11-10: a flash while one still blinds adds nothing (a flash every two seconds kept the chat white).
        if(flashT>=0)return
        NadeSound.bang(false);NadeSound.ring()
        capturing=true;ghost=runCatching { host.capture() }.getOrNull();capturing=false
        flashT=0f;flashAt=n.x to n.y
    }
    private fun explode(n:Nade) {
        NadeSound.bang(true);shake=.75f;bursts.add(NadeFx.Burst(n.x,n.y))
        wreck(n.x,n.y+17+5,n.on,n.seed,live=true)
    }
    /** Two grenades or blasts already going: the next one only leaves its damage (a busy group never piles them up). */
    fun busy()=nades.size+bursts.size>=2
    /** What an HE left, with no animation. */
    fun aftermath(cx:Float,cy:Float,on:String,seed:Int) { if(width>0)wreck(cx,cy,on,seed,live=false) }
    private fun wreck(cx:Float,cy:Float,on:String?,seed:Int,live:Boolean) {
        val (targets,anchor)=runCatching { host.targets(cx,cy,on) }.getOrDefault(emptyList<NadeWreck.Target>() to null)
        if(targets.isEmpty() && anchor==null)return
        val born=if(live)System.currentTimeMillis() else System.currentTimeMillis()-60_000
        // Review 2026-11-10: one blast worked out at a time and one waiting at most - a flood of them is dropped, not a thread
        // each.
        val queued=runCatching { WRECKS.execute {
            val r=runCatching { NadeWreck.compute(cx,cy,targets,anchor,seed,born) }.onFailure { android.util.Log.w("SKAM","nades: wreck "+it.javaClass.simpleName) }.getOrNull()
            if(r!=null)post { host.wrecked(r);if(live) { r.pieces.forEach { pieces.add(Flying(it)) };start() } }
        } }.isSuccess
        if(!queued)targets.forEach { it.snapshot?.recycle() }
    }

    private val piecePaint=Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint=Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter=PorterDuffColorFilter(Color.BLACK,PorterDuff.Mode.SRC_IN) }
    private val ghostPaint=Paint(Paint.FILTER_BITMAP_FLAG).apply {
        // grayscale(1) brightness(2.1) contrast(1.35), as one matrix
        val k=2.1f*1.35f;val o=-128*.35f
        colorFilter=ColorMatrixColorFilter(ColorMatrix(floatArrayOf(.2126f*k,.7152f*k,.0722f*k,0f,o, .2126f*k,.7152f*k,.0722f*k,0f,o,
            .2126f*k,.7152f*k,.0722f*k,0f,o, 0f,0f,0f,1f,0f))) }
    private val white=Paint();private val light=Paint(Paint.ANTI_ALIAS_FLAG);private val box=RectF()
    override fun onDraw(canvas:Canvas) {
        if(capturing)return
        val u=host.unit;val w=cw;val h=vh
        canvas.save();canvas.scale(u,u)
        for(f in pieces) { val p=f.p;val lift=max(0f,1-f.t/.45f)
            val s=1+.3f*lift*sin(min(1f,f.t/.45f)*Math.PI.toFloat()+.6f);val flip=1-.35f*lift*abs(sin(f.t*14))
            val alpha=1-smooth(4f,5f,f.t)
            canvas.save();canvas.translate(p.ox+p.px+f.x,p.oy+p.py+f.y);canvas.rotate(Math.toDegrees(f.a.toDouble()).toFloat());canvas.scale(s,s*flip);canvas.translate(-p.px,-p.py)
            box.set(p.bx,p.by,p.bx+p.bmp.width/NadeWreck.R,p.by+p.bmp.height/NadeWreck.R)
            shadowPaint.alpha=((.6f-lift*.15f)*.55f*alpha*255).toInt();canvas.save();canvas.translate(0f,1.2f+lift*16);canvas.drawBitmap(p.bmp,null,box,shadowPaint);canvas.restore()
            piecePaint.alpha=(alpha*255).toInt();canvas.drawBitmap(p.bmp,null,box,piecePaint);canvas.restore() }
        bursts.forEach { it.draw(canvas,w,h) }
        canvas.save();canvas.clipRect(0f,0f,w,h);nades.forEach { NadeArt.draw(canvas,it.kind,it.x,it.y,it.rot) };canvas.restore()
        smokes.forEach { it.draw(canvas,w,h) }
        canvas.restore()
    }
    /** What goes over the whole screen, drawn by the host over everything of its own with the canvas at this view's corner:
     * a grenade still over the header or the composer, and the flash - the screen as it was (burnt into the eyes), the white
     * over it and the burst of light (the preview's flash takes the whole phone). */
    fun drawOver(canvas:Canvas) {
        if(capturing || width==0 || (nades.isEmpty() && flashT<0))return
        val u=host.unit;val w=cw;val h=vh;val top=-host.above;val bottom=top+host.full
        canvas.save();canvas.scale(u,u)
        if(nades.isNotEmpty()) for(zone in 0..1) { val a=if(zone==0)top else h;val b=if(zone==0)0f else h+host.below
            if(b-a<1)continue
            canvas.save();canvas.clipRect(0f,a,w,b);nades.forEach { NadeArt.draw(canvas,it.kind,it.x,it.y,it.rot) };canvas.restore() }
        if(flashT>=0) { val t=flashT/FLASH
            ghost?.let { g -> ghostPaint.alpha=((1-smooth(1f,4.6f,t))*255).toInt();box.set(0f,top,w,bottom);canvas.drawBitmap(g,null,box,ghostPaint) }
            val wa=if(t<.9f)1-t*.12f else max(0f,.89f*(1-smooth(.9f,2.3f,t)))
            white.color=Color.WHITE;white.alpha=(wa*255).toInt();canvas.drawRect(0f,top,w,bottom,white)
            if(flashT<.3f) { val k=flashT/.3f;val r=mix(120f,600f,sqrt(k))
                light.shader=RadialGradient(flashAt.first,flashAt.second,r,Color.WHITE,Color.argb(0,255,255,255),Shader.TileMode.CLAMP)
                light.alpha=((1-k)*(1-k)*255).toInt();canvas.drawRect(0f,top,w,bottom,light) }
        }
        canvas.restore()
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow();NadeMath.prepare() }
    override fun onDetachedFromWindow() { stop();super.onDetachedFromWindow() }
    private companion object { const val G=1900f
        val WRECKS=java.util.concurrent.ThreadPoolExecutor(1,1,30,java.util.concurrent.TimeUnit.SECONDS,java.util.concurrent.ArrayBlockingQueue(1),
            { r -> Thread(r,"skam-nades-wreck").apply { isDaemon=true } },java.util.concurrent.ThreadPoolExecutor.AbortPolicy()).apply { allowCoreThreadTimeOut(true) }
        /** The flash let go too soon - its white, its afterimage and its blur last twice the preview's. */
        const val FLASH=2f }
}
