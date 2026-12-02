package com.skammessenger.chats

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Choreographer
import android.view.View
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** An avatar frame as the page gives it (avatar-frame-choice.js settingsOf): the style, its level and tint, still or moving,
 * and «Классика»'s ring colour. */
internal data class FrameSpec(val style:String,val level:Int,val tint:String,val still:Boolean,val ring:Int?) {
    companion object {
        /** The page's object, or null (no frame: a group, or nothing the page knows). */
        fun of(o:JSONObject?):FrameSpec? {
            if(o==null)return null
            val style=o.optString("style").takeIf { it.isNotEmpty() } ?: return null
            val ring=o.optString("ring").takeIf { !o.isNull("ring") && it.matches(Regex("#[0-9A-Fa-f]{6}")) }?.let { Color.parseColor(it) }
            // «Ушки»'s kind is its level, cat ears (0) by default.
            return FrameSpec(style,o.optInt("level",if(style=="ears")0 else 2).coerceIn(0,3),o.optString("tint","neon"),o.optBoolean("still"),ring)
        }
    }
}

/** The page's avatar frames drawn natively with the page's own
 * shaders (res/raw/avatar_frames.json, written from public/js/avatar-frames.js by scripts/gen-native-avatar-frames.mjs).
 * As the page: one GL renderer for every frame - each frame drawn by its shader into one offscreen surface and copied into its
 * own bitmap -, at most 30 frames a second, only frames on screen, a still picture with animations off; without GL the
 * frame's plain ring. Sizes are the page's CSS pixels (a frame around an avatar of [cssPx] pixels a CSS pixel). Main thread
 * unless noted. */
internal object AvatarFrames {
    private class Sources(val vs:String,val head:String,val tail:String,val fs:Map<String,String>,val pal:Map<String,List<FloatArray>>,
                          val speed:Map<String,Float>,val waveLevels:List<FloatArray>,val fireLevels:List<FloatArray>,val fires:Set<String>,val tiers:Map<String,String>,
                          val ears:List<String>,val earsH:FloatArray,val tex:Map<String,String>)
    @Volatile private var sources:Sources?=null
    private fun sources(context:Context):Sources? {
        sources?.let { return it }
        return try {
            val text=context.resources.openRawResource(com.skammessenger.R.raw.avatar_frames).bufferedReader().use { it.readText() }
            val o=JSONObject(text)
            fun floats(a:org.json.JSONArray)=FloatArray(a.length()) { a.getDouble(it).toFloat() }
            val fs=o.getJSONObject("FS").let { f -> f.keys().asSequence().associateWith { f.getString(it) } }
            val pal=o.getJSONObject("PAL").let { p -> p.keys().asSequence().associateWith { k -> p.getJSONObject(k).getJSONArray("dark").let { a -> (0 until a.length()).map { floats(a.getJSONArray(it)) } } } }
            val speed=o.getJSONObject("SPEED").let { s -> s.keys().asSequence().associateWith { s.getDouble(it).toFloat() } }
            val levels={ name:String -> o.getJSONArray(name).let { a -> (0 until a.length()).map { floats(a.getJSONArray(it)) } } }
            val fires=o.getJSONArray("FIRES").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
            val tiers=o.getJSONObject("TIERS").let { t -> t.keys().asSequence().associateWith { t.getString(it) } }
            val ears=o.optJSONArray("EARS")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
            val earsH=o.optJSONArray("EARS_H")?.let { floats(it) } ?: FloatArray(0)
            val tex=o.optJSONObject("TEX")?.let { t -> t.keys().asSequence().associateWith { t.getString(it) } } ?: emptyMap()
            Sources(o.getString("VS"),o.getString("HEAD"),o.getString("TAIL"),fs,pal,speed,levels("WAVE_LEVELS"),levels("FIRE_LEVELS"),fires,tiers,ears,earsH,tex).also { sources=it }
        } catch(_:Throwable) { null }
    }

    /** Where a frame is drawn, in CSS pixels as the page's layout(): the avatar's radius, the gap, the reach past it and the
     * shader's own numbers; [half] is half the frame's square; [dpr] the pixels a CSS pixel of the picture. */
    class Geometry(val rho:Float,val gap:Float,val h:Float,val p:FloatArray,val half:Int,val ringWidth:Float,val dpr:Float)
    /** [density]: the one the avatar's screen was built at (AvatarFrame's own - the display's may have changed since). */
    fun geometry(context:Context,spec:FrameSpec,size:Float,density:Float=context.resources.displayMetrics.density):Geometry {
        val s=sources(context)
        val rho=size/2f
        val dpr=renderScale(density)
        // A drawn frame starts at the
        // photo's very edge (1 px over it, no hairline between the two edges' smoothing). In the page's gap (7 % of the radius)
        // the shaders draw nothing, and the ground behind showed as a dark band round the photo. «Классика»'s plain ring hugs the photo too.
        val gap=-1f
        var h=0f;var p=floatArrayOf(0f,0f,0f,0f)
        when(spec.style) {
            "wave","live" -> {
                val lv=s?.waveLevels?.getOrNull(spec.level) ?: s?.waveLevels?.getOrNull(2) ?: floatArrayOf(.06f,.21f)
                val w=min(1.7f,max(1.05f,rho*.026f))
                val n=max(32,(((2*Math.PI*(rho+gap))/(if(rho<30)3.0 else 3.6)/4).roundToInt()*4))
                h=max(lv[1]*rho,w+1)
                p=floatArrayOf(max(w+.2f,lv[0]*rho)*dpr,h*dpr,w*dpr,n.toFloat())
            }
            "fire" -> { val lv=s?.fireLevels?.getOrNull(spec.level) ?: floatArrayOf(1f,1f,1f);h=.4f*rho*lv[0];p=floatArrayOf(0f,lv[1],lv[2],0f) }
            "furious" -> h=.8f*rho
            "lush" -> h=.64f*rho
            "neon" -> h=.42f*rho // The new «Неон» (a tube, its glow a quarter as long)
            "sakura" -> h=.48f*rho
            "lightning" -> h=.42f*rho
            "ice" -> h=.42f*rho
            "galaxy" -> h=.5f*rho
            "blackhole" -> h=.8f*rho
            "corona" -> h=.56f*rho
            "prism" -> { val w=max(2.2f,.07f*rho);h=w+.28f*rho;p=floatArrayOf(w*dpr,0f,0f,0f) }
            "radar" -> h=.27f*rho
            "shield" -> { h=.26f*rho;p=floatArrayOf(max(3.2f,.13f*rho)*dpr,0f,0f,0f) }
            "pulse" -> h=.42f*rho
            "halo" -> h=.34f*rho
            // «Ушки», each kind its own reach above the avatar (the page's EARS_H).
            "ears" -> h=(s?.earsH?.getOrNull(spec.level) ?: s?.earsH?.getOrNull(0) ?: .75f)*rho
        }
        return Geometry(rho,gap,h,p,ceil(rho+gap+h+3).toInt(),max(1.6f,rho*.05f),dpr)
    }
    /** The page's devicePixelRatio cap: frames are drawn at most 2 pixels a CSS pixel and scaled up. */
    fun renderScale(density:Float)=min(2f,density*NativeChatListView.SCALE)

    /** The plain ring's colour: «Классика»'s own, otherwise the frame's middle colour (the page's --af-ring). */
    fun ringColor(context:Context,spec:FrameSpec):Int {
        if(spec.style=="classic" && spec.ring!=null)return spec.ring
        val c=palette(context,spec).let { it.getOrNull(if(it.size>1)1 else 0) } ?: return SkamTheme.current(context).accent
        return Color.rgb((c[0]*255).roundToInt(),(c[1]*255).roundToInt(),(c[2]*255).roundToInt())
    }
    /** The frame's colours, the brightest first (the profile background, avatar-frame-choice.js paintBackdrop). */
    fun colours(context:Context,spec:FrameSpec):List<Int> {
        val list=if(spec.style=="classic")listOf(spec.ring ?: SkamTheme.current(context).accent)
            else palette(context,spec).map { c -> Color.rgb((c[0]*255).roundToInt(),(c[1]*255).roundToInt(),(c[2]*255).roundToInt()) }
        return list.sortedByDescending { Color.red(it)*.2126+Color.green(it)*.7152+Color.blue(it)*.0722 }
    }
    private fun palette(context:Context,spec:FrameSpec):List<FloatArray> {
        val s=sources(context) ?: return emptyList()
        val key=if(spec.style in s.fires)"fire-"+(if(spec.tint in setOf("sage","ember","soul","amethyst"))spec.tint else "neon") else shaderOf(s,spec)
        return s.pal[key] ?: s.pal["classic"] ?: emptyList()
    }
    /** The shader (and palette) [spec] is drawn with: «Ушки»'s by its kind, every other frame's its style's. */
    private fun shaderOf(s:Sources,spec:FrameSpec)=if(spec.style=="ears")s.ears.getOrNull(spec.level) ?: s.ears.firstOrNull() ?: spec.style else spec.style
    /** The two first colours of [spec]'s palette (a swatch of «Ушки»'s kind in the frame sheet), the frame's ring colour without one. */
    fun swatch(context:Context,spec:FrameSpec):Pair<Int,Int> {
        val c=palette(context,spec).map { Color.rgb((it[0]*255).roundToInt(),(it[1]*255).roundToInt(),(it[2]*255).roundToInt()) }
        val first=c.getOrNull(0) ?: ringColor(context,spec)
        return first to (c.getOrNull(1) ?: first)
    }
    /** Whether [spec] moves: not «Классика», not still (the team's frames always move), animations not off. */
    fun moving(context:Context,spec:FrameSpec):Boolean {
        if(spec.style=="classic")return false
        val staff=sources(context)?.tiers?.get(spec.style)=="staff"
        if(spec.still && !staff)return false
        return !reducedMotion(context)
    }
    private fun reducedMotion(context:Context)=EcoMode.active ||
        try { Settings.Global.getFloat(context.contentResolver,Settings.Global.ANIMATOR_DURATION_SCALE,1f)==0f } catch(_:Throwable) { false }

    // ---- the renderer: one GL thread, one offscreen surface ----
    private var thread:HandlerThread?=null
    private var gl:Handler?=null
    private val main=Handler(Looper.getMainLooper())
    /** EGL itself could not start: every frame wears its plain ring. */
    @Volatile var failed=false; private set
    /** A style whose shader did not compile or draw here: its frames wear the plain ring, the others still move. */
    private val failedStyles=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    fun styleFailed(style:String)=failed || style in failedStyles
    private val t0=SystemClock.uptimeMillis()
    /** The time screens slid (the frames held still meanwhile) and since when one slides now (0: none). Main thread. */
    private var heldMs=0L
    private var heldFrom=0L
    private fun hold(now:Long) {
        val sliding=now<Motion.slidingUntil
        if(sliding && heldFrom==0L)heldFrom=now
        else if(!sliding && heldFrom!=0L) { heldMs+=now-heldFrom;heldFrom=0L }
    }
    /** The one clock every moving frame is drawn at. It stands still while a screen slides: they go on from the picture they held. Main thread. */
    internal fun clock():Float { val now=SystemClock.uptimeMillis();hold(now)
        return (now-t0-heldMs-(if(heldFrom!=0L)now-heldFrom else 0L))/1000f }
    /** A moving frame's picture and the clock it was drawn at. */
    internal class Recent(val picture:Bitmap,val at:Float)
    /** The last picture of a moving frame that left the screen, by look (style, size, seed): one of the same look shows it
     * at once instead of nothing until its own first picture (the frame sheet's tiles, a screen rebuilt) - only while it is
     * still about the clock's moment: an older one (a profile opened again later) was replaced a frame later by the picture
     * of now, a jerk. Copies. */
    internal val recent=object:android.util.LruCache<String,Recent>(16) {}
    private val frames=Collections.newSetFromMap(WeakHashMap<AvatarFrame,Boolean>())
    private var ticking=false
    private var lastTick=0L

    private fun glHandler():Handler? {
        if(failed)return null
        gl?.let { return it }
        val t=HandlerThread("skam-avatar-frames").apply { start() }
        thread=t;return Handler(t.looper).also { gl=it }
    }

    /** One drawing: [spec] at [t] seconds into [into] (its pixel size), then [done] on the main thread. GL thread. */
    private class Job(val context:Context,val spec:FrameSpec,val geo:Geometry,val seed:Float,val t:Float,val still:Boolean,val into:Bitmap,val done:(Boolean)->Unit)
    private object Gl {
        var display:EGLDisplay?=null;var context:EGLContext?=null;var surface:EGLSurface?=null;var side=0;var config:EGLConfig?=null
        val programs=HashMap<String,Pair<Int,Map<String,Int>>?>()
        /** The shaders' pictures (Sources.tex) by name: their texture, or 0 when one could not be made. */
        val textures=HashMap<String,Int>()
        val quad:java.nio.FloatBuffer=ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(floatArrayOf(-1f,-1f,1f,-1f,-1f,1f,1f,1f));position(0) }
        var pixels:ByteBuffer=ByteBuffer.allocateDirect(4)
    }
    private fun ensureGl(side:Int):Boolean {
        if(Gl.display==null) {
            val d=EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY) ?: return false
            val v=IntArray(2);if(!EGL14.eglInitialize(d,v,0,v,1))return false
            val configs=arrayOfNulls<EGLConfig>(1);val n=IntArray(1)
            val attrs=intArrayOf(EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,EGL14.EGL_SURFACE_TYPE,EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_ALPHA_SIZE,8,EGL14.EGL_NONE)
            if(!EGL14.eglChooseConfig(d,attrs,0,configs,0,1,n,0) || n[0]<1)return false
            val c=EGL14.eglCreateContext(d,configs[0],EGL14.EGL_NO_CONTEXT,intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE),0)
            if(c==null || c==EGL14.EGL_NO_CONTEXT)return false
            Gl.display=d;Gl.context=c;Gl.config=configs[0]
        }
        if(Gl.surface==null || Gl.side<side) {
            Gl.surface?.let { EGL14.eglDestroySurface(Gl.display,it) }
            val s=max(256,Integer.highestOneBit(side-1) shl 1)
            val surface=EGL14.eglCreatePbufferSurface(Gl.display,Gl.config,intArrayOf(EGL14.EGL_WIDTH,s,EGL14.EGL_HEIGHT,s,EGL14.EGL_NONE),0)
            if(surface==null || surface==EGL14.EGL_NO_SURFACE)return false
            Gl.surface=surface;Gl.side=s
            if(!EGL14.eglMakeCurrent(Gl.display,surface,surface,Gl.context))return false
        }
        return true
    }
    private fun program(s:Sources,name:String):Pair<Int,Map<String,Int>>? {
        if(Gl.programs.containsKey(name))return Gl.programs[name]
        val made=try {
            fun shader(type:Int,src:String):Int {
                val sh=GLES20.glCreateShader(type);GLES20.glShaderSource(sh,src);GLES20.glCompileShader(sh)
                val ok=IntArray(1);GLES20.glGetShaderiv(sh,GLES20.GL_COMPILE_STATUS,ok,0)
                if(ok[0]==0) { GLES20.glDeleteShader(sh);throw IllegalStateException("shader") }
                return sh
            }
            val fs=s.fs[name] ?: throw IllegalStateException("style")
            val p=GLES20.glCreateProgram()
            GLES20.glAttachShader(p,shader(GLES20.GL_VERTEX_SHADER,s.vs))
            GLES20.glAttachShader(p,shader(GLES20.GL_FRAGMENT_SHADER,s.head+fs.replaceFirst("void main(){","void mainF(){")+s.tail))
            GLES20.glBindAttribLocation(p,0,"aPos");GLES20.glLinkProgram(p)
            val ok=IntArray(1);GLES20.glGetProgramiv(p,GLES20.GL_LINK_STATUS,ok,0)
            if(ok[0]==0)throw IllegalStateException("link")
            p to listOf("uRes","uT","uAv","uGap","uH","uDpr","uLight","uSeed","uStill","uP","uC1","uC2","uC3","uTex").associateWith { GLES20.glGetUniformLocation(p,it) }
        } catch(_:Throwable) { null } // Quietly: frames of this style fall back to their plain ring (failedStyle).
        Gl.programs[name]=made
        return made
    }
    private fun draw(job:Job):Boolean {
        val s=sources(job.context) ?: return false
        val w=job.into.width;val h=job.into.height
        if(!ensureGl(max(w,h))) { failed=true;return false }
        val shader=shaderOf(s,job.spec)
        val (p,u)=program(s,shader) ?: run { failedStyles.add(job.spec.style);return false }
        val g=job.geo;val dpr=g.dpr
        GLES20.glViewport(0,0,w,h)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);GLES20.glScissor(0,0,w,h)
        GLES20.glClearColor(0f,0f,0f,0f);GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(p)
        GLES20.glEnableVertexAttribArray(0);GLES20.glVertexAttribPointer(0,2,GLES20.GL_FLOAT,false,0,Gl.quad)
        val col=palette(job.context,job.spec).ifEmpty { listOf(floatArrayOf(.592f,.78f,.694f)) }
        GLES20.glUniform2f(u.getValue("uRes"),w.toFloat(),h.toFloat())
        // Wrapped every 10 minutes, as the page: the noise arguments stay small enough for mobile GPUs.
        GLES20.glUniform1f(u.getValue("uT"),((job.t%600f)+job.seed*3.7f)*(s.speed[job.spec.style] ?: 1f))
        GLES20.glUniform1f(u.getValue("uAv"),g.rho*dpr);GLES20.glUniform1f(u.getValue("uGap"),g.gap*dpr);GLES20.glUniform1f(u.getValue("uH"),g.h*dpr)
        GLES20.glUniform1f(u.getValue("uDpr"),dpr);GLES20.glUniform1f(u.getValue("uLight"),0f)
        GLES20.glUniform1f(u.getValue("uSeed"),job.seed);GLES20.glUniform1f(u.getValue("uStill"),if(job.still)1f else 0f)
        GLES20.glUniform4f(u.getValue("uP"),g.p[0],g.p[1],g.p[2],g.p[3])
        val c1=col[0];val c2=col.getOrNull(1) ?: c1;val c3=col.getOrNull(2) ?: c2
        GLES20.glUniform3fv(u.getValue("uC1"),1,c1,0);GLES20.glUniform3fv(u.getValue("uC2"),1,c2,0);GLES20.glUniform3fv(u.getValue("uC3"),1,c3,0)
        // A shader drawn from a picture: its texture on unit 0.
        s.tex[shader]?.let { name -> val id=texture(job.context,name)
            if(id==0) { failedStyles.add(job.spec.style);return false }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,id);GLES20.glUniform1i(u.getValue("uTex"),0) }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4)
        if(Gl.pixels.capacity()<w*h*4)Gl.pixels=ByteBuffer.allocateDirect(w*h*4).order(ByteOrder.nativeOrder())
        Gl.pixels.clear()
        GLES20.glReadPixels(0,0,w,h,GLES20.GL_RGBA,GLES20.GL_UNSIGNED_BYTE,Gl.pixels)
        if(GLES20.glGetError()!=GLES20.GL_NO_ERROR) { failedStyles.add(job.spec.style);return false }
        Gl.pixels.position(0)
        // Rows come bottom first: the frame draws them flipped (AvatarFrame.draw). The shaders give premultiplied colour,
        // as the bitmap keeps it.
        job.into.copyPixelsFromBuffer(Gl.pixels)
        return true
    }
    /** GL thread: a shader's picture (FRAME_SOURCES' TEX, res/raw/frame_<name>.webp) as a mipmapped texture, loaded once;
     * its colours premultiplied, as the shaders give theirs (a Bitmap keeps them so). 0 when it cannot be made. */
    private fun texture(context:Context,name:String):Int {
        Gl.textures[name]?.let { return it }
        val res=when(name) { "ears-white" -> com.skammessenger.R.raw.frame_ears_white else -> 0 }
        val id=try {
            val bmp=context.resources.openRawResource(res).use { android.graphics.BitmapFactory.decodeStream(it) } ?: throw IllegalStateException("picture")
            try {
                val ids=IntArray(1);GLES20.glGenTextures(1,ids,0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,ids[0])
                android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D,0,bmp,0)
                GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR_MIPMAP_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE)
                if(GLES20.glGetError()!=GLES20.GL_NO_ERROR) { GLES20.glDeleteTextures(1,ids,0);0 } else ids[0]
            } finally { bmp.recycle() }
        } catch(_:Throwable) { 0 }
        Gl.textures[name]=id
        return id
    }
    private fun submit(job:Job) {
        val h=glHandler() ?: run { job.done(false);return }
        h.post {
            val ok=try { draw(job) } catch(_:Throwable) { failedStyles.add(job.spec.style);false }
            main.post { job.done(ok) }
        }
    }

    // ---- the frames on screen ----
    internal fun attach(f:AvatarFrame) { frames.add(f);lastAttach=SystemClock.uptimeMillis();kick() }
    internal fun detach(f:AvatarFrame) { frames.remove(f) }
    /** The ticks rest (no moving frame on screen: looked at again in half a second, [wake]). */
    private var parked=false
    private var lastAttach=0L
    private val wake=Runnable { parked=false;ticking=false;kick() }
    /** The ticks go on, at once: a resting tick is woken. */
    internal fun kick() {
        if(failed)return
        if(parked) { main.removeCallbacks(wake);parked=false;ticking=false }
        if(ticking)return
        ticking=true;Choreographer.getInstance().postFrameCallback(tick)
    }
    private val tick=object:Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos:Long) {
            ticking=false
            val moving=frames.filter { it.moving() }
            if(moving.isEmpty() || failed)return
            // None on screen (the list hidden under a chat): looked at again twice a second, not every display frame - unless
            // frames came a moment ago (their screen not laid out yet): then the next display frame looks again.
            if(moving.none { it.onScreen() }) {
                ticking=true
                if(SystemClock.uptimeMillis()-lastAttach<1000)Choreographer.getInstance().postFrameCallback(this)
                else { parked=true;main.postDelayed(wake,500) }
                return
            }
            ticking=true;Choreographer.getInstance().postFrameCallback(this)
            val now=SystemClock.uptimeMillis()
            hold(now)
            if(now<Motion.slidingUntil)return // A screen slides: the frames hold still till it is in place.
            if(now-lastTick<1000/30-2)return
            lastTick=now
            val t=clock()
            for(f in moving)if(f.onScreen())f.render(t)
        }
    }
    internal fun render(f:AvatarFrame,spec:FrameSpec,geo:Geometry,seed:Float,t:Float,still:Boolean,into:Bitmap,done:(Boolean)->Unit)=
        submit(Job(f.view.context.applicationContext,spec,geo,seed,t,still,into,done))

    /** The still pictures already drawn (a frame's look at its still moment), shared by every avatar wearing it. */
    internal val stills=object:android.util.LruCache<String,Bitmap>(24) {}
}

/** Each account's frame and «Админ» chip as the page has them (avatar-frame-choice.js through window.__skamNativeChats.frames),
 * for a native list: [ask] reads the page, [changed] redraws when an answer differs from the last. Main thread. */
internal class FrameLooks(private val owner:String,private val ask:(List<String>,(JSONObject?)->Unit)->Unit,private val changed:()->Unit) {
    companion object {
        /** The last settled frames each account's screens saw in this process (main thread): a screen opened again (after a
         * lock, another tab) starts with them instead of the default ring. Per account, never shown to another. */
        private val memory=HashMap<String,Map<String,Pair<FrameSpec?,Boolean>>>()
    }
    var looks:Map<String,Pair<FrameSpec?,Boolean>> = (if(owner.isEmpty())null else memory[owner]) ?: emptyMap(); private set
    /** The page has the server's frames of every account asked (not only the default ring while its lookup runs). */
    var settled=looks.isNotEmpty(); private set
    private var text=""
    private var asking=false;private var askedAt=0L
    var closed=false
    fun frame(peer:String?)=peer?.let { looks[it]?.first }
    fun admin(peer:String?)=peer?.let { looks[it]?.second }==true
    /** The seed of [id]'s frame motion: its own, the same on every screen. */
    fun seed(id:String)=(id.hashCode().toLong() and 0xffff)/65536f
    fun refresh(peers:List<String>) {
        // A page that never answered (its renderer gone) is asked again after 5 s.
        if((asking && android.os.SystemClock.uptimeMillis()-askedAt<5000) || closed || peers.isEmpty())return
        asking=true;askedAt=android.os.SystemClock.uptimeMillis()
        ask(peers.distinct()) { o ->
            asking=false
            val items=o?.optJSONObject("items")
            if(closed || items==null)return@ask
            val nowSettled=o.optBoolean("settled")
            val t=items.toString()+nowSettled
            if(t==text)return@ask
            text=t;settled=nowSettled
            val answer=items.keys().asSequence().associateWith { k -> items.optJSONObject(k).let { FrameSpec.of(it?.optJSONObject("frame")) to (it?.optBoolean("admin")==true) } }
            // Before the page's lookup came, what this process already knew stays shown rather than the default ring.
            looks=if(nowSettled || owner.isEmpty())answer else answer+looks.filterKeys { it in answer }
            if(nowSettled && owner.isNotEmpty())memory[owner]=(memory[owner] ?: emptyMap())+answer
            changed()
        }
    }
}

/** The frame of one avatar view: drawn by the view's own onDraw around the avatar's circle (the frame reaches past the view;
 * its parents do not clip it). Main thread. */
internal class AvatarFrame(val view:View) {
    private var spec:FrameSpec?=null
    private var seed=0f
    private var geo:AvatarFrames.Geometry?=null
    private var front:Bitmap?=null;private var back:Bitmap?=null
    /** The clock [front] was drawn at. */
    private var frontAt=0f
    /** [front] is a shared still picture (AvatarFrames.stills): never reused as a moving frame's own bitmap. */
    private var frontShared=false
    private var pending=false;private var drawnKey=""
    private val ring=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE }
    private val bitmapPaint=Paint(Paint.FILTER_BITMAP_FLAG)
    private val rect=RectF()
    private var attached=false
    /** The density the avatar's screen was built at: the views keep their sizes when the display's changes while SKAM is
     * open (Android's «Масштаб экрана»; the activity takes the change itself), and so does the frame (emulator 2026-11-04:
     * the rings grew past the avatars by the new density's share, a geometry of the old one drawn at the new one). */
    private val density=view.resources.displayMetrics.density

    /** [spec] around the avatar (null: none); [seed] keeps each account's frame its own moment. */
    fun set(spec:FrameSpec?,seed:Float) {
        if(spec==this.spec && seed==this.seed)return
        keepRecent()
        this.spec=spec;this.seed=seed;geo=null;drawnKey="";front=null;back=null;frontShared=false
        view.invalidate()
        if(attached)AvatarFrames.kick()
    }
    fun attached() { attached=true;AvatarFrames.attach(this) }
    fun detached() { keepRecent();attached=false;AvatarFrames.detach(this) }
    private fun lookKey(s:FrameSpec)="${s}|${view.width}|$seed|$density"
    /** This frame's last moving picture, copied for the next frame of the same look (AvatarFrames.recent). */
    private fun keepRecent() {
        val s=spec ?: return;val picture=front ?: return
        if(frontShared || picture.isRecycled || view.width==0)return
        runCatching { picture.copy(Bitmap.Config.ARGB_8888,false) }.getOrNull()?.let { AvatarFrames.recent.put(lookKey(s),AvatarFrames.Recent(it,frontAt)) }
    }
    internal fun moving():Boolean { val s=spec ?: return false;return attached && AvatarFrames.moving(view.context,s) && !AvatarFrames.styleFailed(s.style) }
    private val visible=android.graphics.Rect()
    internal fun onScreen()=view.isShown && view.getGlobalVisibleRect(visible)

    private fun cssPx()=density*NativeChatListView.SCALE
    private fun geometry(spec:FrameSpec):AvatarFrames.Geometry {
        geo?.let { return it }
        return AvatarFrames.geometry(view.context,spec,min(view.width,view.height)/cssPx(),density).also { geo=it }
    }
    private fun bitmap(g:AvatarFrames.Geometry):Bitmap {
        val side=(g.half*2*g.dpr).roundToInt().coerceIn(8,1024)
        return Bitmap.createBitmap(side,side,Bitmap.Config.ARGB_8888)
    }
    internal fun render(t:Float) {
        val s=spec ?: return
        if(pending || view.width==0)return
        val g=geometry(s)
        val into=back?.takeIf { !it.isRecycled } ?: bitmap(g).also { back=it }
        pending=true
        val asked=s
        AvatarFrames.render(this,s,g,seed,t,false,into) { ok ->
            pending=false
            if(asked!=spec)return@render
            if(ok) { back=if(frontShared)null else front;front=into;frontAt=t;frontShared=false;view.invalidate() } else view.invalidate()
        }
    }
    private fun still(s:FrameSpec,g:AvatarFrames.Geometry) {
        val key=lookKey(s)
        if(drawnKey==key || pending)return
        AvatarFrames.stills.get(key)?.let { front=it;frontShared=true;drawnKey=key;return }
        val into=bitmap(g);pending=true
        AvatarFrames.render(this,s,g,seed,2.6f+seed*4f,true,into) { ok ->
            pending=false
            if(s!=spec)return@render
            if(ok) { AvatarFrames.stills.put(key,into);front=into;frontShared=true;drawnKey=key }
            view.invalidate()
        }
    }

    /** Draws the frame centred on the view (the canvas is the view's own). */
    fun draw(canvas:Canvas) {
        val s=spec ?: return
        if(view.width==0)return
        val g=geometry(s);val u=cssPx()
        val cx=view.width/2f;val cy=view.height/2f
        val shader=s.style!="classic" && !AvatarFrames.styleFailed(s.style)
        if(shader && !AvatarFrames.moving(view.context,s))still(s,g)
        else if(shader && front==null && !pending) {
            // The same look's last picture meanwhile (never drawn into: shared), then its own at the common clock.
            AvatarFrames.recent.get(lookKey(s))?.takeIf { !it.picture.isRecycled && Math.abs(AvatarFrames.clock()-it.at)<.15f }
                ?.let { front=it.picture;frontAt=it.at;frontShared=true }
            render(AvatarFrames.clock())
        }
        val picture=front
        if(shader && picture!=null && !picture.isRecycled) {
            val half=g.half*u
            rect.set(cx-half,cy-half,cx+half,cy+half)
            canvas.save();canvas.scale(1f,-1f,cx,cy);canvas.drawBitmap(picture,null,rect,bitmapPaint);canvas.restore()
            return
        }
        if(shader)return // Being drawn: nothing rather than a ring that changes a moment later.
        // «Классика», or no GL: the plain ring at the avatar's edge.
        ring.color=AvatarFrames.ringColor(view.context,s);ring.strokeWidth=g.ringWidth*u
        canvas.drawCircle(cx,cy,(g.rho+g.gap+g.ringWidth/2f)*u,ring)
    }
}

/** A profile page wears an even halo in its frame's colours round the avatar: the frame's colours in a closed circle round its centre, strongest at the ring and
 * gone by 1.62 of the avatar's radius. Drawn only once the page says where the avatar is ([setAnchor] / [follow]). */
internal class FrameBackdrop(context:Context):View(context) {
    private var colours:List<Int> = emptyList()
    private var cx=0f;private var cy=0f;private var r=0f
    private var anchored=false
    private val fill=Paint(Paint.ANTI_ALIAS_FLAG)
    private val mask=Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode=android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN) }
    /** The shaders are made for these (size, anchor, colours) and kept until one changes. */
    private var madeFor:List<Any>?=null
    init { importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO;isClickable=false }
    /** The frame's colours (null or none: no background). */
    fun set(spec:FrameSpec?) { colours=spec?.let { AvatarFrames.colours(context,it) } ?: emptyList();visibility=if(colours.isEmpty())GONE else VISIBLE;invalidate() }
    /** The avatar's centre and radius in this view's own pixels. */
    fun setAnchor(cx:Float,cy:Float,r:Float) {
        if(anchored && cx==this.cx && cy==this.cy && r==this.r)return
        this.cx=cx;this.cy=cy;this.r=r;anchored=r>0f;invalidate()
    }
    /** The anchor kept on [avatar] wherever the two are laid out (the avatar's place less this view's, half its width); a
     * page drawn again gives its new avatar. */
    fun follow(avatar:View) {
        followed?.removeOnLayoutChangeListener(placing)
        followed=avatar;avatar.addOnLayoutChangeListener(placing)
        if(!watched) { watched=true;addOnLayoutChangeListener(placing) }
        avatar.post { place() }
    }
    private var followed:View?=null
    private var watched=false
    private val placing=OnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> place() }
    private val at=IntArray(2);private val mine=IntArray(2)
    private fun place() {
        val avatar=followed ?: return
        if(!avatar.isAttachedToWindow || avatar.width==0 || !isAttachedToWindow)return
        avatar.getLocationInWindow(at);getLocationInWindow(mine)
        // Both move with the page (the halo follows its scroll), so their translation cancels out.
        setAnchor(at[0]-mine[0]+avatar.width/2f,at[1]-mine[1]+avatar.height/2f,avatar.width/2f)
    }
    private fun shaders() {
        val key=listOf(width,height,cx,cy,r,colours)
        if(key==madeFor)return
        madeFor=key
        // The frame's colours, the near-white ones left out when there are others.
        var cs=colours.filter { c -> val hsv=FloatArray(3);Color.colorToHSV(c,hsv);hsv[1]>.15f }
        if(cs.isEmpty())cs=colours
        val r0=r*1.02f;val r1=r*1.62f;val k=r1-r0
        fill.shader=android.graphics.SweepGradient(cx,cy,(cs+cs[0]).toIntArray(),null).apply {
            setLocalMatrix(android.graphics.Matrix().apply { setRotate(-90f,cx,cy) }) } // from the top
        mask.shader=android.graphics.RadialGradient(cx,cy,r1,intArrayOf(0xFF000000.toInt(),0xB3000000.toInt(),0x38000000,0x00000000),
            floatArrayOf(r0/r1,(r0+k*.25f)/r1,(r0+k*.6f)/r1,1f),android.graphics.Shader.TileMode.CLAMP)
    }
    override fun onDraw(canvas:Canvas) {
        if(colours.isEmpty() || !anchored || width==0 || height==0)return
        shaders()
        val r1=r*1.62f
        val layer=canvas.saveLayerAlpha(cx-r1,cy-r1,cx+r1,cy+r1,110)
        canvas.drawCircle(cx,cy,r1,fill)
        canvas.drawCircle(cx,cy,r1,mask)
        canvas.restoreToCount(layer)
    }
}

