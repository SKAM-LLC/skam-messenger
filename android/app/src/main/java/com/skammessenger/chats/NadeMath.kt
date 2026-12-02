package com.skammessenger.chats

import android.graphics.Bitmap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Grenades in a group (QA): the preview's numbers (artifacts/nades/nades.html) - its seeded random, the
 * value noise with its fbm, and the smoke, fire, soot and dust sprites made from them (on a daemon thread, once). */
internal object NadeMath {
    const val TAU=(Math.PI*2).toFloat()
    /** Mulberry32, the preview's seeded(). */
    class Rng(seed:Int) {
        private var s=seed
        fun next():Float { s+=0x6D2B79F5;var t=s;t=(t xor (t ushr 15))*(t or 1);t=t xor (t+(t xor (t ushr 7))*(t or 61))
            return (((t xor (t ushr 14)).toLong() and 0xffffffffL)/4294967296.0).toFloat().coerceAtMost(.9999999f) }
        fun range(a:Float,b:Float)=a+next()*(b-a)
    }
    /** makeNoise(seed): a shuffled table of 256 random values, smoothly interpolated. */
    class Noise(seed:Int) {
        private val perm=IntArray(256) { it };private val v=FloatArray(256)
        init { val r=Rng(seed);for(i in 255 downTo 1) { val j=(r.next()*(i+1)).toInt();val t=perm[i];perm[i]=perm[j];perm[j]=t }
            for(i in 0 until 256)v[i]=r.next() }
        private fun at(x:Int,y:Int)=v[perm[(perm[x and 255]+y) and 255]]
        fun nz(x:Float,y:Float):Float {
            val xi=floor(x);val yi=floor(y);val xf=x-xi;val yf=y-yi;val ix=xi.toInt();val iy=yi.toInt()
            val a=at(ix,iy);val b=at(ix+1,iy);val c=at(ix,iy+1);val d=at(ix+1,iy+1)
            val u=xf*xf*(3-2*xf);val w=yf*yf*(3-2*yf);return a+(b-a)*u+(c-a)*w+(a-b-c+d)*u*w
        }
        fun fbm(x:Float,y:Float,oct:Int=5):Float { var s=0f;var a=.5f;var f=1f
            for(i in 0 until oct) { s+=a*nz(x*f+i*17.3f,y*f-i*9.1f);f*=2.03f;a*=.5f };return s/(1-.5f.pow(oct)) }
    }
    val NZ by lazy { Noise(1234) }
    fun smooth(a:Float,b:Float,x:Float):Float { val t=((x-a)/(b-a)).coerceIn(0f,1f);return t*t*(3-2*t) }
    fun mix(a:Float,b:Float,t:Float)=a+(b-a)*t
    private fun mixC(a:IntArray,b:IntArray,t:Float):Int=(mix(a[0].toFloat(),b[0].toFloat(),t).toInt().coerceIn(0,255) shl 16) or
        (mix(a[1].toFloat(),b[1].toFloat(),t).toInt().coerceIn(0,255) shl 8) or mix(a[2].toFloat(),b[2].toFloat(),t).toInt().coerceIn(0,255)

    /** A lumpy round cloud's density, 0..1 per pixel. */
    fun density(size:Int,seed:Int,scale:Float=3.2f,lumpy:Float=.55f,oct:Int=5):FloatArray {
        val d=FloatArray(size*size);val ox=seed*13.7f;val oy=seed*7.3f
        for(y in 0 until size) for(x in 0 until size) {
            val u=x.toFloat()/size-.5f;val v=y.toFloat()/size-.5f;val r=hypot(u,v)*2
            val n=NZ.fbm(u*scale+ox,v*scale+oy,oct);val edge=1-smooth(.35f+lumpy*(n-.5f),1f,r)
            d[y*size+x]=((n*1.35f-.18f)*edge*1.6f).coerceIn(0f,1f)
        }
        return d
    }
    /** The cloud lit from the upper left: [light] where it faces the light, [dark] away from it. */
    fun shaded(d:FloatArray,size:Int,light:IntArray,dark:IntArray,alpha:Float=1f,lit:Float=1f):Bitmap {
        val px=IntArray(size*size)
        for(y in 0 until size) for(x in 0 until size) {
            val i=y*size+x;val v=d[i];if(v<=.002f)continue
            val gx=d[y*size+min(size-1,x+1)]-d[y*size+max(0,x-1)];val gy=d[min(size-1,y+1)*size+x]-d[max(0,y-1)*size+x]
            val s=(.55f+(-gx*.6f-gy*.8f)*9*lit+(v-.5f)*.25f*lit).coerceIn(0f,1f)
            px[i]=(min(255f,v*255*alpha).toInt() shl 24) or mixC(dark,light,s)
        }
        return Bitmap.createBitmap(px,size,size,Bitmap.Config.ARGB_8888)
    }
    private val TEMPS=arrayOf(intArrayOf(255,250,235),intArrayOf(255,236,170),intArrayOf(255,200,80),intArrayOf(255,150,40),
        intArrayOf(240,96,24),intArrayOf(180,48,14),intArrayOf(92,30,12))
    /** Fire at temperature [t] (0 white-hot .. 6 dark red): the thin edge cooler than the core. */
    fun fire(d:FloatArray,size:Int,t:Float):Bitmap {
        val px=IntArray(size*size)
        for(i in d.indices) { val v=d[i];if(v<=.002f)continue
            val k=(t+(.6f-v)*1.6f).coerceIn(0f,6f);val i0=min(5,floor(k).toInt())
            px[i]=(min(255f,v*300).toInt() shl 24) or mixC(TEMPS[i0],TEMPS[i0+1],k-i0) }
        return Bitmap.createBitmap(px,size,size,Bitmap.Config.ARGB_8888)
    }

    class Sprites(val puffs:List<Bitmap>,val fire:List<List<Bitmap>>,val soot:List<Bitmap>,val dust:List<Bitmap>,val field:Bitmap)
    @Volatile var sprites:Sprites?=null;private set
    private val making=AtomicBoolean(false)
    /** Made once per process on a daemon thread (~2 MB); a grenade thrown before they are ready flies without them. */
    fun prepare() {
        if(sprites!=null || !making.compareAndSet(false,true))return
        Thread({
            try {
                val puffs=(0 until 5).map { s -> shaded(density(150,s+1,2.1f,.6f,4).also { d -> for(i in d.indices)d[i]*=.9f },150,
                    intArrayOf(226,229,233),intArrayOf(136,142,150),.9f,.38f) }
                val fire=(0 until 4).map { s -> val d=density(96,s+20,4.2f,.7f);(0..6).map { t -> fire(d,96,t.toFloat()) } }
                val soot=(0 until 4).map { s -> shaded(density(140,s+40,2.6f,.6f,4),140,intArrayOf(92,85,78),intArrayOf(24,21,19),.95f,.5f) }
                val dust=(0 until 3).map { s -> shaded(density(110,s+60,3.8f),110,intArrayOf(150,138,120),intArrayOf(70,62,52),.6f) }
                val f=density(220,90,2.3f,1.6f,4).also { d -> for(i in d.indices)d[i]=min(1f,d[i]*.7f+.3f) }
                sprites=Sprites(puffs,fire,soot,dust,shaded(f,220,intArrayOf(208,212,217),intArrayOf(150,156,163),1f,.3f))
            } catch(t:Throwable) { making.set(false);runCatching { android.util.Log.w("SKAM","nades: sprites failed "+t.javaClass.simpleName) } }
        },"skam-nades").apply { isDaemon=true }.start()
    }
}
