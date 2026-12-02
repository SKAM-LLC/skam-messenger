package com.skammessenger.chats

import android.animation.ValueAnimator
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.provider.Settings
import android.view.Choreographer
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** The first entry into «S.K.A.M — official» - a fireworks show (seven shells of different kinds), then two
 * confetti cannons from the bottom corners; as the confetti starts to fall it gathers into a heart for half a second and then
 * showers down. The preview the owner approved (artifacts/channel-fireworks/channel-fireworks.html) ported as it is:
 * clean-room physics, units are dp and seconds.
 * Fireworks: shells are heavy and rise without drag; stars and sparks feel the air (quadratic drag) so a burst opens fast,
 * hangs and droops. Confetti: each paper is a flat plate in 3D - the air pushes only on its face, so face-down it falls
 * slowly, edge-on it slices, tilted it glides; the face turns into the flow (flutter or tumble) and vortices shed off its
 * edges rock it like a falling leaf. For the first ~0.8 s the load flies as one dense plume that shields it from the air.
 * Speed: three levels. A phone starts at the one
 * its memory and cores suggest; if frames still come slower than ~42 a second the show steps down a level on the spot
 * (never back up during the show). Lower levels have fewer sparks, stars, smoke puffs and papers (the heart shrinks with
 * them, so it stays as dense). Sparks live in a pool of arrays and are drawn in batches (points by colour and brightness),
 * smoke, flashes and the lit sky are drawn into third-resolution bitmaps and scaled up once each, nothing is allocated per
 * frame. With the phone's animations off (accessibility) only the cannons and the heart play.
 * Over the channel, it takes no touches (they go to the screen under it). Main thread. [onEnd] once, when it is over. */
internal class ChannelShowView(context:Context,private val onEnd:()->Unit):View(context),Choreographer.FrameCallback {
    companion object {
        /** The level a phone starts at: 0 full, 1 lighter, 2 lightest. */
        fun hintTier(context:Context):Int {
            val am=context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 1
            if(am.isLowRamDevice)return 2
            val mem=ActivityManager.MemoryInfo().also { runCatching { am.getMemoryInfo(it) } }.totalMem/1e9
            val cores=Runtime.getRuntime().availableProcessors()
            return if(mem in 0.1..2.5 && cores<=4)2 else if(mem in 0.1..3.5 || cores<=4)1 else 0
        }
        /** The phone's animations are off (Settings → Accessibility → Remove animations). */
        fun reducedMotion(context:Context):Boolean {
            if(EcoMode.active || (Build.VERSION.SDK_INT>=26 && !ValueAnimator.areAnimatorsEnabled()))return true
            return runCatching { Settings.Global.getFloat(context.contentResolver,Settings.Global.ANIMATOR_DURATION_SCALE,1f)==0f }.getOrDefault(false)
        }
        private const val TAU=(PI*2).toFloat()
        private const val SM=1f/3f // the soft layers' scale
        private const val EMAX=5000
        private const val NL=5      // brightness steps of a batch
        private const val END_FULL=9.5f;private const val END_REDUCED=6f
        // Fireworks (dp, s).
        private const val G_SHELL=900f;private const val G_STAR=210f;private const val G_EMBER=70f
        // Confetti.
        private const val G_PAPER=620f;private const val C_FACE=0.032f;private const val C_SKIN=0.0035f
        private const val TORQUE=0.00011f;private const val SHED=0.00005f;private const val SPIN_DAMP=1.3f
        private const val POUR=0.2f
        private const val STREAK=2.6f/60f
        // The heart (seconds after it starts gathering, 0.9 s after the pop).
        private const val H_GATHER=0.9f;private const val H_FORM=0.55f;private const val H_HOLD=0.65f;private const val H_RELEASE=0.15f
        private const val H_SINK=22f;private const val H_OMEGA=6.5f
        private val PALETTE=intArrayOf(0xFFFFC93C.toInt(),0xFFFF4FA3.toInt(),0xFF3D8BFF.toInt(),0xFF8B5CF6.toInt(),0xFF2DD4A7.toInt(),
            0xFFFF8A3D.toInt(),0xFF22D3EE.toInt(),0xFFF43F5E.toInt(),0xFFE8E8F0.toInt())
        private const val SHADES=32
        private val LIGHT=floatArrayOf(-0.35f,-0.6f,0.72f).let { v -> val l=sqrt(v[0]*v[0]+v[1]*v[1]+v[2]*v[2]);floatArrayOf(v[0]/l,v[1]/l,v[2]/l) }
        private fun c(hex:String)=Color.parseColor(hex)
    }

    // ---------------------------------------------------------------- levels
    private class Tier(val spark:Float,val stars:Float,val load:Int,val smoke:Int)
    private val tiers=arrayOf(Tier(1f,1f,150,8),Tier(0.6f,0.75f,110,6),Tier(0.35f,0.55f,75,4))
    private var tier=hintTier(context).coerceIn(0,2)
    private var q=tiers[tier]
    private val reduced=reducedMotion(context)
    private var govN=0;private var govSum=0f;private var govSkip=12
    private fun govern(ms:Float) {
        if(tier>=tiers.size-1)return
        if(govSkip>0) { govSkip--;return }
        govSum+=ms;govN++
        if(govN>=15) { val avg=govSum/govN;govN=0;govSum=0f;if(avg>24f)stepDown() }
    }
    private fun stepDown() {
        val prev=q;tier++;q=tiers[tier];govSkip=12
        val keep=q.spark/prev.spark // the sparks already in the air thinned to match
        if(keep<1f) { var i=en-1;while(i>=0) { if(rng.nextFloat()>keep)emberKill(i);i-- } }
    }

    // ---------------------------------------------------------------- helpers
    private val density=resources.displayMetrics.density
    private val rng=java.util.Random()
    private fun rnd(a:Float,b:Float)=a+rng.nextFloat()*(b-a)
    private fun pick(a:IntArray)=a[rng.nextInt(a.size)]
    private var W=0f;private var H=0f
    private val cols=ArrayList<Int>();private val colIdx=HashMap<Int,Int>()
    private fun ci(color:Int):Int=colIdx.getOrPut(color) { cols.add(color);cols.size-1 }
    private val cSpark=intArrayOf(ci(c("#FFE2A8")),ci(c("#FFB45A")),ci(Color.WHITE))
    private val cTail=intArrayOf(ci(c("#FFE6B0")),ci(c("#FFC46B")),ci(c("#FFF8E8")))
    private val cGold=intArrayOf(ci(c("#FFC15A")),ci(c("#FFDF9A")),ci(c("#E89A3A")))
    private val cWarm=ci(c("#FFF4D8"));private val cWhite=ci(Color.WHITE)

    // ---------------------------------------------------------------- sprites (made once, before the show)
    private val sprites=HashMap<Long,Bitmap>()
    private fun gradientSprite(color:Int,stops:FloatArray,alphas:FloatArray,core:Boolean):Bitmap {
        val b=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888);val cv=Canvas(b)
        val colors=IntArray(stops.size) { Color.argb((alphas[it]*255).roundToInt(),Color.red(color),Color.green(color),Color.blue(color)) }
        cv.drawRect(0f,0f,64f,64f,Paint().apply { shader=RadialGradient(32f,32f,32f,colors,stops,Shader.TileMode.CLAMP) })
        if(core) cv.drawRect(0f,0f,64f,64f,Paint().apply { xfermode=PorterDuffXfermode(PorterDuff.Mode.ADD)
            shader=RadialGradient(32f,32f,8f,intArrayOf(Color.WHITE,Color.argb(178,255,255,255),Color.TRANSPARENT),floatArrayOf(0f,0.5f,1f),Shader.TileMode.CLAMP) })
        return b
    }
    /** A star's or a flash's glow ([core]: with a white-hot middle). */
    private fun glow(color:Int,core:Boolean=false)=sprites.getOrPut((color.toLong() and 0xFFFFFFFFL) or (if(core)1L shl 40 else 0L)) {
        gradientSprite(color,floatArrayOf(0f,0.18f,0.45f,1f),floatArrayOf(1f,0.55f,0.16f,0f),core) }
    /** A soft puff of smoke. */
    private fun puff(color:Int)=sprites.getOrPut((color.toLong() and 0xFFFFFFFFL) or (1L shl 41)) {
        gradientSprite(color,floatArrayOf(0f,1f),floatArrayOf(1f,0f),false) }
    private val gray=c("#96969E");private val headColor=c("#FFD9A0")
    private fun prewarm() {
        for(x in listOf("#FF4F6E","#FFD27A","#3DB8FF","#FFFFFF","#FFC15A","#7CFF9B","#B784FF","#FF7AC8"))glow(c(x),true)
        for(x in listOf("#FFFFFF","#FFD9A0","#FFF1D6","#FF4F6E","#3DB8FF","#FFC15A","#7CFF9B","#B784FF","#FFD27A"))glow(c(x))
        for(x in listOf("#96969E","#FF4F6E","#3DB8FF","#FFC15A","#7CFF9B","#B784FF","#FFD27A","#FFFFFF"))puff(c(x))
    }

    // ---------------------------------------------------------------- sparks (embers): a pool
    private val ex=FloatArray(EMAX);private val ey=FloatArray(EMAX);private val evx=FloatArray(EMAX);private val evy=FloatArray(EMAX)
    private val elife=FloatArray(EMAX);private val emax=FloatArray(EMAX);private val ek=FloatArray(EMAX);private val eg=FloatArray(EMAX)
    private val esz=FloatArray(EMAX);private val epop=FloatArray(EMAX);private val ecol=IntArray(EMAX);private val eglit=BooleanArray(EMAX)
    private var en=0
    private fun ember(x:Float,y:Float,vx:Float,vy:Float,max:Float,k:Float,g:Float,col:Int,sz:Float,glit:Boolean=false,pop:Float=0f) {
        if(en>=EMAX || (q.spark<1f && rng.nextFloat()>q.spark))return
        val i=en++
        ex[i]=x;ey[i]=y;evx[i]=vx;evy[i]=vy;elife[i]=0f;emax[i]=max;ek[i]=k;eg[i]=g;ecol[i]=col;esz[i]=sz;eglit[i]=glit;epop[i]=pop
    }
    private fun emberKill(i:Int) {
        val j=--en;if(i==j)return
        ex[i]=ex[j];ey[i]=ey[j];evx[i]=evx[j];evy[i]=evy[j];elife[i]=elife[j];emax[i]=emax[j];ek[i]=ek[j];eg[i]=eg[j]
        ecol[i]=ecol[j];esz[i]=esz[j];eglit[i]=eglit[j];epop[i]=epop[j]
    }

    // ---------------------------------------------------------------- fireworks
    private enum class Kind { PEONY,WILLOW,CROSSETTE,CHRYSANTHEMUM,CRACKLE,STROBE }
    private class Shell(val kind:Kind,val c0:Int,val c1:Int,var x:Float,var y:Float,val vx:Float,var vy:Float,var wob:Float) {
        var trailT=0f;var done=false }
    private class Star(var x:Float,var y:Float,var vx:Float,var vy:Float,val z:Float,val max:Float,val k:Float,val ci:Int,val ci2:Int,
                       val change:Float,val trail:Float,val trailMin:Float,val trailMax:Float,val gold:Boolean,val size:Float,val strobe:Boolean,
                       val crackle:Boolean,val split:Int) {
        var life=0f;var trailT=0f;var done=false }
    private class Flash(val x:Float,val y:Float,val r:Float,val max:Float,val color:Int,val soft:Boolean) { var life=0f }
    private class Smoke(var x:Float,var y:Float,var vx:Float,var vy:Float,var r:Float,val gr:Float,val max:Float,val a:Float,var lit:Float,val litColor:Int) { var life=0f }
    private val shells=ArrayList<Shell>();private val stars=ArrayList<Star>();private val flashes=ArrayList<Flash>();private val smoke=ArrayList<Smoke>()
    private var skyR=0;private var skyG=0;private var skyB=0;private var skyA=0f

    private fun mortar(x:Float) {
        // The lift charge at the bottom: a flash, a spray of sparks and a puff of smoke.
        flashes.add(Flash(x,H+4f,70f,0.16f,c("#FFD9A0"),false))
        repeat(26) { val a=-PI.toFloat()/2+rnd(-0.5f,0.5f);val s=rnd(120f,420f)
            ember(x,H,cos(a)*s,sin(a)*s,rnd(0.15f,0.4f),0.012f,400f,pick(cSpark),rnd(1f,1.8f)) }
        repeat(3) { smoke.add(Smoke(x+rnd(-14f,14f),H-rnd(0f,18f),rnd(-14f,14f),rnd(-40f,-18f),rnd(12f,20f),rnd(20f,32f),rnd(1.4f,2.2f),0.2f,0f,0)) }
    }
    private fun launch(kind:Kind,fx:Float,fy:Float,c0:String,c1:String) {
        val x=W*fx;val top=H*fy;val rise=H+10f-top
        mortar(x)
        shells.add(Shell(kind,c(c0),c(c1),x,H+10f,rnd(-18f,18f),-sqrt(2f*G_SHELL*rise),rnd(0f,TAU)))
    }
    /** Unit vectors spread evenly over a sphere (Fibonacci), turned randomly: a real shell packs its stars round a sphere. */
    private inline fun sphere(n0:Int,each:(Float,Float,Float)->Unit) {
        val n=max(6,(n0*q.stars).roundToInt());val rot=rnd(0f,TAU);val off=rng.nextFloat()
        for(i in 0 until n) { val y=1f-(i+off)/n*2f;val r=sqrt(max(0f,1f-y*y));val th=i*2.399963f+rot
            each(cos(th)*r,y,sin(th)*r) }
    }
    private fun star(x:Float,y:Float,dx:Float,dy:Float,dz:Float,speed:Float,max:Float,color:Int,color2:Int=0,change:Float=0.55f,k:Float=0.0074f,
                     trail:Float=0f,trailMin:Float=0.35f,trailMax:Float=0.8f,size:Float=1f,strobe:Boolean=false,crackle:Boolean=false,split:Int=0,gold:Boolean=false) {
        stars.add(Star(x,y,dx*speed,dy*speed,dz,max,k,ci(color),if(color2!=0)ci(color2) else -1,change,trail,trailMin,trailMax,gold,size,strobe,crackle,split))
    }
    private fun burst(s:Shell) {
        val x=s.x;val y=s.y
        flashes.add(Flash(x,y,150f,0.22f,Color.WHITE,false))
        flashes.add(Flash(x,y,260f,0.5f,s.c0,true))
        skyR=Color.red(s.c0);skyG=Color.green(s.c0);skyB=Color.blue(s.c0);skyA=0.16f
        repeat(q.smoke) { smoke.add(Smoke(x+rnd(-34f,34f),y+rnd(-34f,34f),rnd(-26f,26f),rnd(-16f,10f),rnd(22f,38f),rnd(24f,40f),rnd(2.2f,3.4f),0.12f,1f,s.c0)) }
        val v=rnd(300f,340f)
        when(s.kind) {
            Kind.PEONY -> {
                sphere(150) { a,b,c -> star(x,y,a,b,c,v*rnd(0.94f,1.04f),rnd(1.25f,1.55f),s.c0,size=rnd(0.9f,1.15f)) }
                // The pistil: a smaller inner sphere in a second colour.
                sphere(46) { a,b,c -> star(x,y,a,b,c,v*0.42f,rnd(0.9f,1.1f),s.c1,size=0.85f) }
            }
            Kind.CHRYSANTHEMUM -> sphere(120) { a,b,c -> star(x,y,a,b,c,v*rnd(0.95f,1.03f),rnd(1.4f,1.7f),s.c0,s.c1,0.5f,trail=0.07f,size=1.05f) }
            // Long-burning golden stars that keep shedding glitter; they slow hard and hang down like a weeping willow.
            Kind.WILLOW -> sphere(100) { a,b,c -> star(x,y,a,b,c,v*rnd(0.82f,0.95f),rnd(2.3f,2.8f),c("#FFC15A"),k=0.0105f,trail=0.05f,trailMin=0.7f,trailMax=1.4f,size=1f,gold=true) }
            // Few heavy stars that each break into a cross of four at a third of their flight.
            Kind.CROSSETTE -> sphere(26) { a,b,c -> star(x,y,a,b,c,v*0.95f,0.55f,s.c0,trail=0.04f,size=1.35f,split=4) }
            // Gold stars that burn out with a crackle: each pops into a fistful of tiny white sparks.
            Kind.CRACKLE -> sphere(90) { a,b,c -> star(x,y,a,b,c,v*rnd(0.85f,1f),rnd(0.95f,1.25f),c("#FFD27A"),trail=0.08f,size=0.9f,crackle=true) }
            Kind.STROBE -> sphere(110) { a,b,c -> star(x,y,a,b,c,v*rnd(0.9f,1f),rnd(1.9f,2.3f),s.c0,size=1f,strobe=true) }
        }
    }
    private fun updateFireworks(dt:Float) {
        for(s in shells) {
            if(s.done)continue
            s.wob+=dt*9f;s.vy+=G_SHELL*dt;s.x+=(s.vx+sin(s.wob)*14f)*dt;s.y+=s.vy*dt
            // The comet tail: sparks shed every few ms, falling away behind the shell.
            s.trailT+=dt
            while(s.trailT>0.01f) { s.trailT-=0.01f
                ember(s.x+rnd(-1.5f,1.5f),s.y+rnd(0f,4f),rnd(-30f,30f),s.vy*0.15f+rnd(-20f,40f),rnd(0.25f,0.6f),0.02f,G_EMBER*2,pick(cTail),rnd(1f,1.7f)) }
            if(s.vy>-60f) { s.done=true;burst(s) }
        }
        shells.removeAll { it.done }
        var n=stars.size;var i=0
        while(i<n) {
            val p=stars[i];i++
            if(p.done)continue
            p.life+=dt
            val sp=hypot(p.vx,p.vy);val drag=max(0f,1f-p.k*sp*dt)
            p.vx*=drag;p.vy=p.vy*drag+G_STAR*dt
            p.x+=p.vx*dt;p.y+=p.vy*dt
            if(p.trail>0f) { p.trailT+=dt
                while(p.trailT>p.trail) { p.trailT-=p.trail
                    val col=if(p.gold)pick(cGold) else if(rng.nextBoolean())(if(p.ci2>=0 && p.life>p.max*p.change)p.ci2 else p.ci) else cWarm
                    ember(p.x,p.y,p.vx*0.08f+rnd(-8f,8f),p.vy*0.08f+rnd(-6f,10f),rnd(p.trailMin,p.trailMax),0.03f,G_EMBER,col,rnd(0.9f,1.5f),p.gold) } }
            if(p.life>=p.max) {
                p.done=true
                for(k in 0 until p.split) { val a=k.toFloat()/p.split*TAU+rnd(0f,0.4f);val s=rnd(130f,160f)
                    stars.add(Star(p.x,p.y,p.vx*0.4f+cos(a)*s,p.vy*0.4f+sin(a)*s,p.z,rnd(0.6f,0.85f),0.009f,cWhite,p.ci,0.15f,0.05f,0.35f,0.8f,false,0.8f,false,false,0))
                    flashes.add(Flash(p.x,p.y,22f,0.12f,Color.WHITE,false)) }
                if(p.crackle) repeat(7) { val a=rnd(0f,TAU);val s=rnd(40f,110f)
                    ember(p.x,p.y,p.vx*0.3f+cos(a)*s,p.vy*0.3f+sin(a)*s,rnd(0.08f,0.22f),0.02f,40f,cWhite,rnd(1f,1.7f),pop=rnd(0f,0.18f)) }
            }
            n=stars.size
        }
        stars.removeAll { it.done }
        i=0
        while(i<en) {
            if(epop[i]>0f) { epop[i]-=dt;i++;continue }
            elife[i]+=dt
            if(elife[i]>emax[i] || ey[i]>H+20f) { emberKill(i);continue }
            val sp=hypot(evx[i],evy[i]);val drag=max(0f,1f-ek[i]*sp*dt)
            evx[i]*=drag;evy[i]=evy[i]*drag+eg[i]*dt;ex[i]+=evx[i]*dt;ey[i]+=evy[i]*dt;i++
        }
        for(m in smoke) { m.life+=dt;m.x+=m.vx*dt;m.y+=m.vy*dt;m.vx*=1f-0.6f*dt;m.vy=m.vy*(1f-0.6f*dt)-6f*dt;m.r+=m.gr*dt;m.lit=max(0f,m.lit-dt*2.5f) }
        for(f in flashes)f.life+=dt
        skyA=max(0f,skyA-dt*0.4f)
        smoke.removeAll { it.life>it.max };flashes.removeAll { it.life>it.max }
    }

    // ---------------------------------------------------------------- confetti
    private class Paper(var x:Float,var y:Float,var z:Float,var vx:Float,var vy:Float,var vz:Float,
                        var nx:Float,var ny:Float,var nz:Float,var ax:Float,var ay:Float,var az:Float,
                        var wx:Float,var wy:Float,var wz:Float,val w:Float,val h:Float,val round:Boolean,val foil:Boolean,val c:Int,var ph:Float,var age:Float) {
        var inHeart=false;var hx=0f;var hy=0f;var fx=0f;var fy=0f;var fz=1f }
    private class Emitter(val x:Float,val y:Float,val dir:Float,var left:Int,val rate:Float) { var acc=0f }
    private val papers=ArrayList<Paper>();private val emitters=ArrayList<Emitter>()
    private val byDepth=Comparator<Paper> { a,b -> a.z.compareTo(b.z) }
    private fun cannon(x:Float,y:Float,dir:Float) {
        // The pop: a flash, a puff, and the load thrown up and inward in a cone, poured out over a fifth of a second.
        flashes.add(Flash(x,y,90f,0.18f,c("#FFF1D6"),false))
        repeat(4) { smoke.add(Smoke(x+rnd(-10f,10f),y+rnd(-10f,10f),dir*rnd(10f,50f),rnd(-60f,-20f),rnd(14f,22f),rnd(20f,34f),rnd(1f,1.6f),0.16f,0f,0)) }
        emitters.add(Emitter(x,y,dir,q.load,q.load/POUR))
    }
    private fun paper(e:Emitter,late:Float) {
        // [late]: how long ago, within this frame, it left the barrel; moved on by that much so the stream is even.
        val a=-PI.toFloat()/2+e.dir*0.42f+rnd(-0.3f,0.3f);val s=rnd(1200f,1760f);val round=rng.nextFloat()<0.18f
        val w=if(round)rnd(7f,9f) else rnd(6f,9f);val h=if(round)w else rnd(10f,15f)
        var nx=rnd(-1f,1f);var ny=rnd(-1f,1f);var nz=rnd(-1f,1f);var l=sqrt(nx*nx+ny*ny+nz*nz).takeIf { it>1e-4f } ?: 1f;nx/=l;ny/=l;nz/=l
        var ax=rnd(-1f,1f);var ay=rnd(-1f,1f);var az=rnd(-1f,1f);val d=ax*nx+ay*ny+az*nz
        ax-=d*nx;ay-=d*ny;az-=d*nz;l=sqrt(ax*ax+ay*ay+az*az).takeIf { it>1e-4f } ?: 1f;ax/=l;ay/=l;az/=l
        val vx=cos(a)*s;val vy=sin(a)*s
        papers.add(Paper(e.x+rnd(-6f,6f)+vx*late,e.y+rnd(-6f,6f)+vy*late,rnd(-60f,60f),vx,vy,rnd(-120f,120f),nx,ny,nz,ax,ay,az,
            rnd(-14f,14f),rnd(-14f,14f),rnd(-14f,14f),w,h,round,rng.nextFloat()<0.12f,rng.nextInt(PALETTE.size),rnd(0f,TAU),late))
    }

    // ---------------------------------------------------------------- the heart
    // As the confetti starts to fall, every paper is given a place in a heart (a third of them along its outline for a crisp
    // edge, the rest filling it). A spring that fades in pulls each to its place while the air's forces fade out, and the
    // papers turn their faces to the viewer, still shimmering a little. The heart hangs, sinking slowly, for about half a
    // second; then each paper gets its own small push and spin and falls on its own, so it breaks up and showers down.
    private var heartAt=-1f;private var heartCx=0f;private var heartCy=0f;private var heartLet=false
    private fun heartShape(width:Float):Array<FloatArray> {
        val m=360;val pts=Array(m) { i -> val t=i.toFloat()/m*TAU;val s=sin(t)
            floatArrayOf(16f*s*s*s,-(13f*cos(t)-5f*cos(2*t)-2f*cos(3*t)-cos(4*t))) }
        var y0=Float.MAX_VALUE;var y1=-Float.MAX_VALUE;for(p in pts) { y0=min(y0,p[1]);y1=max(y1,p[1]) }
        val k=width/32f;val mid=(y0+y1)/2f
        for(p in pts) { p[0]*=k;p[1]=(p[1]-mid)*k }
        return pts
    }
    private fun inside(poly:Array<FloatArray>,x:Float,y:Float):Boolean {
        var c=false;var j=poly.size-1
        for(i in poly.indices) { val xi=poly[i][0];val yi=poly[i][1];val xj=poly[j][0];val yj=poly[j][1]
            if((yi>y)!=(yj>y) && x<(xj-xi)*(y-yi)/(yj-yi)+xi)c=!c;j=i }
        return c
    }
    private fun heartTargets(n:Int,width:Float):List<FloatArray> {
        val poly=heartShape(width);val nOut=(n*0.34f).roundToInt();val nIn=n-nOut;val out=ArrayList<FloatArray>(n)
        // The outline: evenly spaced along its length.
        val len=FloatArray(poly.size+1)
        for(i in 1..poly.size) { val a=poly[i-1];val b=poly[i%poly.size];len[i]=len[i-1]+hypot(b[0]-a[0],b[1]-a[1]) }
        val total=len[poly.size];var j=0
        for(k in 0 until nOut) { val d=(k+0.5f)/nOut*total;while(len[j+1]<d)j++
            val a=poly[j];val b=poly[(j+1)%poly.size];val f=(d-len[j])/(len[j+1]-len[j])
            out.add(floatArrayOf(a[0]+(b[0]-a[0])*f,a[1]+(b[1]-a[1])*f)) }
        // The inside: a jittered grid in a slightly smaller heart, thinned to the count.
        var area=0f;for(i in poly.indices) { val a=poly[i];val b=poly[(i+1)%poly.size];area+=a[0]*b[1]-b[0]*a[1] }
        val inner=poly.filterIndexed { i,_ -> i%3==0 }.map { floatArrayOf(it[0]*0.9f,it[1]*0.9f) }.toTypedArray()
        val g=sqrt(abs(area)/2f*0.81f/max(1,nIn))*0.92f;val pts=ArrayList<FloatArray>()
        var y=-width*0.5f
        while(y<width*0.5f) { var x=-width*0.55f
            while(x<width*0.55f) { val px=x+rnd(-0.3f,0.3f)*g;val py=y+rnd(-0.3f,0.3f)*g;if(inside(inner,px,py))pts.add(floatArrayOf(px,py));x+=g }
            y+=g }
        pts.shuffle(rng)
        var guard=0
        while(pts.size<nIn && guard++<5000) { val px=rnd(-width/2,width/2);val py=rnd(-width/2,width/2);if(inside(inner,px,py))pts.add(floatArrayOf(px,py)) }
        out.addAll(pts.take(nIn))
        return out
    }
    private fun heartForm() {
        // Who goes where: papers and places are both ordered by angle round their own centre, taken in small runs, and
        // within a run matched by distance from the centre: neighbours stay neighbours, nobody crosses the whole heart.
        val n=papers.size;if(n==0)return
        val width=min(250f,W*0.62f)*sqrt(min(1f,n/300f))
        val targets=heartTargets(n,width)
        var mx=0f;var my=0f;for(p in papers) { mx+=p.x;my+=p.y };mx/=n;my/=n
        val ps=papers.sortedBy { atan2(it.y-my,it.x-mx) }
        val ts=targets.sortedBy { atan2(it[1],it[0]) }
        val run=12;var i=0
        while(i<n) {
            val a=ps.subList(i,min(n,i+run)).sortedBy { hypot(it.x-mx,it.y-my) }
            val b=ts.subList(i,min(ts.size,i+run)).sortedBy { hypot(it[0],it[1]) }
            for(k in 0 until min(a.size,b.size)) { val p=a[k];p.hx=b[k][0];p.hy=b[k][1];p.inHeart=true
                // The way its face will settle: toward the viewer, each tilted its own way, so they part differently later.
                val tx=rnd(-0.3f,0.3f);val ty=rnd(-0.3f,0.3f);val tz=if(p.nz<0f)-1f else 1f;val l=sqrt(tx*tx+ty*ty+tz*tz)
                p.fx=tx/l;p.fy=ty/l;p.fz=tz/l }
            i+=run
        }
        heartAt=t;heartCx=W/2f;heartCy=H*0.4f;heartLet=false
    }
    private fun smooth(x:Float)=if(x<=0f)0f else if(x>=1f)1f else x*x*(3f-2f*x)
    private fun heartWeight():Float {
        if(heartAt<0f)return 0f
        val s=t-heartAt;val end=H_FORM+H_HOLD
        return if(s<end)smooth(s/H_FORM) else 1f-smooth((s-end)/H_RELEASE)
    }

    private fun updateConfetti(dt:Float) {
        for(e in emitters) { e.acc+=dt*e.rate
            while(e.acc>=1f && e.left>0) { e.acc-=1f;e.left--;paper(e,e.acc/e.rate) } }
        emitters.removeAll { it.left<=0 }
        val hw=heartWeight();val free=1f-hw;val om=H_OMEGA
        var hcx=0f;var hcy=0f
        if(heartAt>=0f) {
            hcx=heartCx;hcy=heartCy+H_SINK*max(0f,t-heartAt)
            if(!heartLet && t-heartAt>=H_FORM+H_HOLD) { heartLet=true // letting go: each paper its own small push and spin
                for(p in papers) if(p.inHeart) { p.vx+=rnd(-40f,40f);p.vy+=rnd(-15f,70f);p.wx+=rnd(-9f,9f);p.wy+=rnd(-9f,9f);p.wz+=rnd(-6f,6f);p.ph=rnd(0f,TAU) } }
            if(hw==0f && heartLet) { heartAt=-1f;for(p in papers)p.inHeart=false }
        }
        val steps=max(1,ceil(dt*180f).toInt());val h=dt/steps
        for(s in 0 until steps) for(p in papers) {
            val vx=p.vx;val vy=p.vy;val vz=p.vz;val nx=p.nx;val ny=p.ny;val nz=p.nz
            val vn=vx*nx+vy*ny+vz*nz;val fn=-C_FACE*vn*abs(vn)
            val sp=sqrt(vx*vx+vy*vy+vz*vz)
            // The plume shields each paper from the air at first; within ~0.8 s every piece is on its own.
            p.age+=h;val u=min(1f,max(0f,(p.age-0.25f)/0.55f));val m=0.06f+0.94f*u*u*(3f-2f*u);val cs=C_SKIN*sp
            var fx=m*(fn*nx-cs*vx);var fy=m*(fn*ny-cs*vy)+G_PAPER;var fz=m*(fn*nz-cs*vz)
            val held=hw>0f && p.inHeart
            if(held) { // the spring to its place in the heart (which sinks slowly), blended with the free flight
                val sx=om*om*(hcx+p.hx-p.x)+2f*om*(0f-vx);val sy=om*om*(hcy+p.hy-p.y)+2f*om*(H_SINK-vy);val sz=om*om*(0f-p.z)*0.5f+2f*om*(0f-vz)
                fx=free*fx+hw*sx;fy=free*fy+hw*sy;fz=free*fz+hw*sz }
            p.vx=vx+fx*h;p.vy=vy+fy*h;p.vz=vz+fz*h
            // The face turns into the flow (centre of pressure ahead of the middle), with damping: flutter or tumble.
            var hx=0f;var hy=1f;var hz=0f;if(sp>1f) { hx=vx/sp;hy=vy/sp;hz=vz/sp }
            val tx=ny*hz-nz*hy;val ty=nz*hx-nx*hz;val tz=nx*hy-ny*hx;val dn=nx*hx+ny*hy+nz*hz
            val qq=TORQUE*sp*sp*(if(dn<0f)-1f else 1f)
            // Vortices shed off its edges rock it about its long axis at a pace set by its speed and size: the falling leaf.
            p.ph+=h*sp/p.h*0.55f;val vq=SHED*sp*sp*sin(p.ph)
            if(held) { // in the heart: the air's turning fades, the face turns to the viewer (n × f), a little shimmer stays
                val f=free+0.15f*hw;val al=70f*hw;val dm=SPIN_DAMP+5f*hw
                val cx=ny*p.fz-nz*p.fy;val cy=nz*p.fx-nx*p.fz;val cz=nx*p.fy-ny*p.fx
                p.wx+=(f*(tx*qq+p.ax*vq)+al*cx-dm*p.wx)*h;p.wy+=(f*(ty*qq+p.ay*vq)+al*cy-dm*p.wy)*h;p.wz+=(f*(tz*qq+p.az*vq)+al*cz-dm*p.wz)*h
            } else {
                p.wx+=(tx*qq+p.ax*vq-SPIN_DAMP*p.wx)*h;p.wy+=(ty*qq+p.ay*vq-SPIN_DAMP*p.wy)*h;p.wz+=(tz*qq+p.az*vq-SPIN_DAMP*p.wz)*h
            }
            val w=sqrt(p.wx*p.wx+p.wy*p.wy+p.wz*p.wz)
            if(w>1e-4f) { // turn n and a about the spin axis by w·h (Rodrigues)
                val kx=p.wx/w;val ky=p.wy/w;val kz=p.wz/w;val c=cos(w*h);val sn=sin(w*h);val c1=1f-c
                var d=kx*nx+ky*ny+kz*nz
                val mx=nx*c+(ky*nz-kz*ny)*sn+kx*d*c1;val my=ny*c+(kz*nx-kx*nz)*sn+ky*d*c1;val mz=nz*c+(kx*ny-ky*nx)*sn+kz*d*c1
                val l=sqrt(mx*mx+my*my+mz*mz).takeIf { it>1e-6f } ?: 1f;p.nx=mx/l;p.ny=my/l;p.nz=mz/l
                val ax=p.ax;val ay=p.ay;val az=p.az;d=kx*ax+ky*ay+kz*az
                p.ax=ax*c+(ky*az-kz*ay)*sn+kx*d*c1;p.ay=ay*c+(kz*ax-kx*az)*sn+ky*d*c1;p.az=az*c+(kx*ay-ky*ax)*sn+kz*d*c1
            }
            // Keep a ⟂ n.
            val d2=p.ax*p.nx+p.ay*p.ny+p.az*p.nz;val bx=p.ax-d2*p.nx;val by=p.ay-d2*p.ny;val bz=p.az-d2*p.nz
            val l2=sqrt(bx*bx+by*by+bz*bz).takeIf { it>1e-6f } ?: 1f;p.ax=bx/l2;p.ay=by/l2;p.az=bz/l2
            p.x+=p.vx*h;p.y+=p.vy*h;p.z+=p.vz*h
        }
        papers.removeAll { it.y>H+40f }
    }

    // ---------------------------------------------------------------- the show
    private var t=0f;private var end=END_FULL;private var last=0L
    private var started=false;private var running=false;private var ended=false
    /** Stepped by [seek] (tests, previews), not by the frames. */
    private var manual=false
    private val plan=ArrayList<Pair<Float,()->Unit>>()
    /** Starts the show (once); it waits for the view to have its size. */
    fun start() {
        if(started)return
        started=true;running=true;prewarm()
        val corners={ cannon(16f,H-30f,1f);cannon(W-16f,H-30f,-1f) }
        if(reduced) { plan.add(0.1f to corners);plan.add(0.1f+H_GATHER to ::heartForm);end=END_REDUCED }
        else {
            plan.add(0.05f to { launch(Kind.PEONY,0.3f,0.3f,"#FF4F6E","#FFD27A") })
            plan.add(0.45f to { launch(Kind.PEONY,0.72f,0.26f,"#3DB8FF","#FFFFFF") })
            plan.add(0.85f to { launch(Kind.WILLOW,0.5f,0.2f,"#FFC15A","#FFE3A0") })
            plan.add(1.25f to { launch(Kind.CROSSETTE,0.22f,0.36f,"#7CFF9B","#7CFF9B") })
            plan.add(1.55f to { launch(Kind.CHRYSANTHEMUM,0.78f,0.33f,"#B784FF","#FF7AC8") })
            plan.add(1.95f to { launch(Kind.CRACKLE,0.38f,0.27f,"#FFD27A","#FFFFFF") })
            plan.add(2.05f to { launch(Kind.STROBE,0.64f,0.22f,"#FFFFFF","#FFFFFF") })
            plan.add(2.9f to corners)
            plan.add(2.9f+H_GATHER to ::heartForm)
            end=END_FULL
        }
        if(isAttachedToWindow && !manual)Choreographer.getInstance().postFrameCallback(this)
    }
    /** Tests and previews: the show at [seconds] of its own time, stepped every 1/60 s as the frames would. */
    @androidx.annotation.VisibleForTesting
    internal fun seek(seconds:Float) {
        if(!started) { manual=true;start() }
        while(seconds-t>1e-4f && !ended) step(min(1f/60f,seconds-t))
        if(t>=end)finish() else invalidate()
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow();if(running && !manual)Choreographer.getInstance().postFrameCallback(this) }
    override fun onDetachedFromWindow() { Choreographer.getInstance().removeFrameCallback(this);last=0L;super.onDetachedFromWindow() }
    override fun onSizeChanged(w:Int,h:Int,ow:Int,oh:Int) {
        super.onSizeChanged(w,h,ow,oh)
        W=w/density;H=h/density
        if(w>0 && h>0) {
            smokeBmp?.recycle();glowBmp?.recycle()
            val bw=max(1,ceil(W*SM).toInt());val bh=max(1,ceil(H*SM).toInt())
            smokeBmp=Bitmap.createBitmap(bw,bh,Bitmap.Config.ARGB_8888).also { smokeCanvas=Canvas(it).apply { scale(SM,SM) } }
            glowBmp=Bitmap.createBitmap(bw,bh,Bitmap.Config.ARGB_8888).also { glowCanvas=Canvas(it).apply { scale(SM,SM) } }
        }
    }
    override fun doFrame(frameTimeNanos:Long) {
        if(!running)return
        if(W<=0f || H<=0f) { Choreographer.getInstance().postFrameCallback(this);return } // not laid out yet
        val raw=if(last==0L)16.7f else (frameTimeNanos-last)/1e6f
        last=frameTimeNanos
        if(raw>0f)govern(raw)
        step(min(1f/30f,max(0f,raw)/1000f)) // one step per frame: a slow frame never costs two
        invalidate()
        if(t<end)Choreographer.getInstance().postFrameCallback(this) else finish()
    }
    private fun step(dt:Float) {
        t+=dt
        while(plan.isNotEmpty() && plan[0].first<=t)plan.removeAt(0).second()
        updateFireworks(dt);updateConfetti(dt)
        alpha=if(t>end-1f)max(0f,end-t) else 1f
    }
    private fun finish() {
        running=false
        if(ended)return
        ended=true;visibility=GONE
        shells.clear();stars.clear();flashes.clear();smoke.clear();papers.clear();emitters.clear();en=0
        smokeBmp?.recycle();smokeBmp=null;glowBmp?.recycle();glowBmp=null
        sprites.values.forEach { it.recycle() };sprites.clear()
        onEnd()
    }
    /** Ends the show at once (the channel was left). */
    fun stop() { if(started && !ended) { Choreographer.getInstance().removeFrameCallback(this);finish() } }

    // ---------------------------------------------------------------- drawing
    private var smokeBmp:Bitmap?=null;private var smokeCanvas:Canvas?=null
    private var glowBmp:Bitmap?=null;private var glowCanvas:Canvas?=null
    private val add=PorterDuffXfermode(PorterDuff.Mode.ADD)
    private val layerPaint=Paint(Paint.FILTER_BITMAP_FLAG)
    private val layerAdd=Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode=add }
    private val spritePaint=Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode=add }
    private val softPaint=Paint(Paint.FILTER_BITMAP_FLAG)
    private val softAdd=Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode=add }
    private val skyPaint=Paint().apply { xfermode=add }
    private val dotPaint=Paint().apply { xfermode=add;strokeCap=Paint.Cap.SQUARE }
    private val linePaint=Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode=add;strokeCap=Paint.Cap.ROUND;strokeWidth=1.6f }
    private val paperPaint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect=RectF();private val matrix=Matrix();private val mvals=FloatArray(9)
    // Batches: each item's bucket (colour × brightness × size), counting-sorted; then one draw call per bucket.
    private val bkey=IntArray(EMAX);private val border=IntArray(EMAX);private var bcount=IntArray(64);private var bstart=IntArray(64)
    private val pts=FloatArray(EMAX*4)
    private fun buckets(n:Int,nb:Int) {
        if(bcount.size<nb+1) { bcount=IntArray(nb*2+1);bstart=IntArray(nb*2+1) }
        java.util.Arrays.fill(bcount,0,nb+1,0)
        for(i in 0 until n) if(bkey[i]>=0)bcount[bkey[i]]++
        var acc=0;for(b in 0 until nb) { bstart[b]=acc;acc+=bcount[b] }
        for(b in 0 until nb)bcount[b]=bstart[b]
        for(i in 0 until n) if(bkey[i]>=0)border[bcount[bkey[i]]++]=i
    }
    private fun withAlpha(color:Int,a:Float)=(min(255,(a*255).roundToInt()) shl 24) or (color and 0xFFFFFF)
    private val shades=HashMap<Int,Int>()
    private fun shade(c:Int,k:Float):Int {
        val qk=min((SHADES*1.2f).toInt(),(k*SHADES).roundToInt());val id=c*64+qk
        return shades.getOrPut(id) { val base=PALETTE[c];val f=qk.toFloat()/SHADES
            Color.rgb(min(255,(Color.red(base)*f).roundToInt()),min(255,(Color.green(base)*f).roundToInt()),min(255,(Color.blue(base)*f).roundToInt())) }
    }

    override fun onDraw(canvas:Canvas) {
        if(!running || W<=0f)return
        canvas.save();canvas.scale(density,density)
        drawSmoke(canvas);drawGlow(canvas)
        // Shells on the way up: a hot head.
        for(s in shells) if(!s.done) { sprite(canvas,glow(headColor),s.x,s.y,16f,0.9f);sprite(canvas,glow(Color.WHITE),s.x,s.y,4f,1f) }
        drawEmbers(canvas);drawStars(canvas);drawConfetti(canvas)
        canvas.restore()
    }
    private fun sprite(canvas:Canvas,img:Bitmap,x:Float,y:Float,r:Float,a:Float) {
        if(a<=0.003f)return
        spritePaint.alpha=min(255,(a*255).roundToInt());rect.set(x-r,y-r,x+r,y+r);canvas.drawBitmap(img,null,rect,spritePaint)
    }
    private fun drawSmoke(canvas:Canvas) {
        // Smoke, lit by the burst's colour for a moment: in the low-resolution layer, then scaled up in one go.
        val bmp=smokeBmp ?: return;val sc=smokeCanvas ?: return
        if(smoke.isEmpty())return
        bmp.eraseColor(Color.TRANSPARENT)
        val g=puff(gray)
        for(m in smoke) {
            val k=m.life/m.max;val a=m.a*sin(min(1f,k*3f)*PI.toFloat()/2f)*(1f-k)
            if(a<=0.003f)continue
            rect.set(m.x-m.r,m.y-m.r,m.x+m.r,m.y+m.r)
            softPaint.alpha=(a*(1f-m.lit)*255).roundToInt();sc.drawBitmap(g,null,rect,softPaint)
            if(m.lit>0f && m.litColor!=0) { softPaint.alpha=(a*m.lit*255).roundToInt();sc.drawBitmap(puff(m.litColor),null,rect,softPaint) }
        }
        rect.set(0f,0f,bmp.width/SM,bmp.height/SM);canvas.drawBitmap(bmp,null,rect,layerPaint)
    }
    private fun drawGlow(canvas:Canvas) {
        // The sky lit by the last burst, and the flashes: in the low-resolution layer, added as light in one go.
        val bmp=glowBmp ?: return;val gc=glowCanvas ?: return
        val lit=skyA>0.004f
        if(!lit && flashes.isEmpty())return
        bmp.eraseColor(Color.TRANSPARENT)
        // A third less than the preview's: added here straight onto the channel (there, its own layer laid over the page).
        if(lit) { skyPaint.color=Color.argb((skyA*0.35f*255).roundToInt(),skyR,skyG,skyB);gc.drawRect(0f,0f,W,H,skyPaint) }
        for(f in flashes) {
            val k=f.life/f.max;val a=if(f.soft)0.45f*(1f-k)*(1f-k) else (1f-k)*(1f-k)
            val r=f.r*(if(f.soft)0.6f+0.4f*k else 0.35f+0.65f*sqrt(k))
            if(a>0.003f) { softAdd.alpha=min(255,(a*255).roundToInt());rect.set(f.x-r,f.y-r,f.x+r,f.y+r);gc.drawBitmap(glow(f.color),null,rect,softAdd) }
        }
        rect.set(0f,0f,bmp.width/SM,bmp.height/SM);canvas.drawBitmap(bmp,null,rect,layerAdd)
    }
    private fun drawEmbers(canvas:Canvas) {
        // Tiny sparks that twinkle; glitter flashes on and off. Batched: one drawPoints per colour × brightness × size.
        val nc=cols.size
        for(i in 0 until en) {
            if(epop[i]>0f || ex[i]< -4f || ex[i]>W+4f || ey[i]< -4f) { bkey[i]=-1;continue }
            val k=elife[i]/emax[i]
            var a=(1f-k)*(0.7f+0.3f*sin(elife[i]*60f+ex[i]))
            if(eglit[i])a*=if(sin(elife[i]*38f+ey[i])>0.2f)1f else 0.15f
            if(a<=0.02f) { bkey[i]=-1;continue }
            bkey[i]=((ecol[i]*NL+min(NL-1,floor(a*NL).toInt()))*2)+(if(esz[i]>=1.3f)1 else 0)
        }
        val nb=nc*NL*2
        buckets(en,nb)
        for(b in 0 until nb) {
            val endAt=bcount[b];val from=bstart[b];if(endAt==from)continue
            var o=0;for(j in from until endAt) { val i=border[j];pts[o++]=ex[i];pts[o++]=ey[i] }
            val level=(b/2)%NL;val col=cols[b/2/NL]
            dotPaint.color=withAlpha(col,(level+0.7f)/NL);dotPaint.strokeWidth=if(b%2==1)1.6f else 1.1f
            canvas.drawPoints(pts,0,o,dotPaint)
        }
    }
    private fun drawStars(canvas:Canvas) {
        // White-hot when they light, then their colour (changing midway for some); a streak along the way they fly.
        val n=min(stars.size,EMAX)
        for(i in 0 until n) {
            val p=stars[i];val k=p.life/p.max
            val col=if(p.life<0.1f)cWhite else if(p.ci2>=0 && k>p.change)p.ci2 else p.ci
            val ignite=min(1f,p.life/0.12f)
            var a=ignite*(if(k<0.72f)1f else 1f-(k-0.72f)/0.28f)*(0.8f+0.2f*p.z)
            a*=0.85f+0.15f*sin(p.life*47f+p.x*0.3f)
            if(p.strobe && k>0.45f)a*=if(sin(p.life*52f+p.x)>0.35f)1.25f else 0.05f
            val r=(8f+4f*p.size)*(0.7f+0.3f*(1f-k))
            if(a<=0.01f || p.x< -r || p.x>W+r || p.y< -r || p.y>H+r) { bkey[i]=-1;continue }
            sprite(canvas,glow(cols[col],true),p.x,p.y,r,a*0.85f)
            bkey[i]=col*NL+min(NL-1,floor(min(1f,a)*NL).toInt())
        }
        val nb=cols.size*NL
        buckets(n,nb)
        for(b in 0 until nb) {
            val endAt=bcount[b];val from=bstart[b];if(endAt==from)continue
            var o=0;for(j in from until endAt) { val p=stars[border[j]]
                // As long as 2.6 sixtieths of a second of its flight, whatever the screen's rate (the preview drew it from
                // the last frame's place, 1/60 s there).
                pts[o++]=p.x-p.vx*STREAK;pts[o++]=p.y-p.vy*STREAK;pts[o++]=p.x;pts[o++]=p.y }
            linePaint.color=withAlpha(cols[b/NL],((b%NL)+0.7f)/NL)
            canvas.drawLines(pts,0,o,linePaint)
        }
    }
    private fun drawConfetti(canvas:Canvas) {
        papers.sortWith(byDepth)
        for(p in papers) {
            if(p.x< -24f || p.x>W+24f || p.y< -24f)continue // off screen
            val persp=1f+p.z/900f
            val bx=p.ny*p.az-p.nz*p.ay;val by=p.nz*p.ax-p.nx*p.az // b = n × a (only x, y are needed)
            val lam=abs(p.nx*LIGHT[0]+p.ny*LIGHT[1]+p.nz*LIGHT[2]);val front=p.nz>0f
            val k=(if(front)0.5f else 0.38f)+(if(front)0.55f else 0.42f)*lam
            paperPaint.color=shade(p.c,k)
            // The paper's box (-½..½ both ways) carried onto its two axes: a parallelogram, or an ellipse for a disc.
            val along=if(p.round)p.w else p.h
            mvals[0]=p.ax*p.w*persp;mvals[1]=bx*along*persp;mvals[2]=p.x
            mvals[3]=p.ay*p.w*persp;mvals[4]=by*along*persp;mvals[5]=p.y
            mvals[6]=0f;mvals[7]=0f;mvals[8]=1f
            matrix.setValues(mvals)
            canvas.save();canvas.concat(matrix)
            if(p.round)canvas.drawOval(-0.5f,-0.5f,0.5f,0.5f,paperPaint) else canvas.drawRect(-0.5f,-0.5f,0.5f,0.5f,paperPaint)
            // Foil catches the light now and then.
            if(p.foil && lam>0.93f) { val keep=paperPaint.color;paperPaint.color=withAlpha(Color.WHITE,(lam-0.93f)/0.07f*0.8f)
                if(p.round)canvas.drawOval(-0.5f,-0.5f,0.5f,0.5f,paperPaint) else canvas.drawRect(-0.5f,-0.5f,0.5f,0.5f,paperPaint);paperPaint.color=keep }
            canvas.restore()
        }
    }

    /** Its fade at the end is applied draw by draw (no offscreen layer for one second of alpha). */
    override fun hasOverlappingRendering()=false
    init {
        isClickable=false;isFocusable=false;importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO
    }
}
