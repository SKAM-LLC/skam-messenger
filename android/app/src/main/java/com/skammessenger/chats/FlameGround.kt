package com.skammessenger.chats

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.skammessenger.R
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** «Пламя»'s tile: the drawing (res/drawable-nodpi/skam_flame_tile.png, 844 × 844, white lines on clear, seamless both ways)
 * as its alpha only, scaled once to 240 dp. One per process, made off the main thread; a screen that needs it before then
 * draws the theme's ground alone and is told when it is there. */
internal object FlameTile {
    const val DP=240
    @Volatile private var tile:Bitmap?=null
    private var loading=false
    private val waiting=ArrayList<(Bitmap)->Unit>()
    private val main=Handler(Looper.getMainLooper())

    fun size(context:Context)=(DP*context.resources.displayMetrics.density).roundToInt().coerceAtLeast(8)
    /** The tile when made, or null (it is being made). */
    fun ready():Bitmap?=tile
    /** Main: [done] gets the tile now or once it is made. */
    fun want(context:Context,done:(Bitmap)->Unit) {
        tile?.let { done(it);return }
        waiting.add(done);start(context)
    }
    /** Made ahead (the chat list once it is shown), so the first chat opened has it. */
    fun prewarm(context:Context) { if(tile==null)start(context) }
    private fun start(context:Context) {
        if(loading || tile!=null)return
        loading=true
        val app=context.applicationContext;val side=size(app)
        Thread({
            val made=runCatching { make(app,side) }.getOrNull()
            main.post {
                loading=false
                if(made==null) { waiting.clear();return@post }
                tile=made
                val now=ArrayList(waiting);waiting.clear()
                for(w in now)runCatching { w(made) }
            }
        },"skam-flame-tile").apply { isDaemon=true;priority=Thread.NORM_PRIORITY-1 }.start()
    }
    private fun make(context:Context,side:Int):Bitmap? {
        val src=BitmapFactory.decodeResource(context.resources,R.drawable.skam_flame_tile,BitmapFactory.Options().apply { inScaled=false }) ?: return null
        val alpha=src.extractAlpha();src.recycle()
        val scaled=Bitmap.createScaledBitmap(alpha,side,side,true)
        if(scaled!==alpha)alpha.recycle()
        return scaled
    }
}

/** The pattern's colour in a theme, as the reference (drawn-bg.html, patternLayer) has it: the theme's glow at 18 %; a flat
 * theme has no glow, so its accent - at 17 % on a light ground, 14 % on a dark one. */
internal object FlameLook {
    fun flat(p:SkamTheme.Palette)=p.top==p.ground
    fun light(ground:Int)=((ground shr 16 and 255)*299+(ground shr 8 and 255)*587+(ground and 255)*114)/255000.0>.5
    fun strength(flat:Boolean,light:Boolean)=if(flat) { if(light) .17 else .14 } else .18
    fun ink(p:SkamTheme.Palette)=if(flat(p))p.accent else p.glow
    fun strength(p:SkamTheme.Palette)=strength(flat(p),light(p.ground))
}

/** A chat's ground: the theme's (ThemeGround) and «Пламя» over it, the owner's drawing repeated in the theme's colour - one
 * rectangle drawn with the tile as a repeating shader. [live]: the chat's - the pattern moves up to 10 dp each way with the
 * phone's tilt while the chat is on screen; otherwise (the theme cards, the preview) it stands still. Still a ColorDrawable,
 * so every «an opaque full screen» check holds. */
internal class FlameGround(context:Context,private val p:SkamTheme.Palette,private val live:Boolean,
                           private val lifecycle:Lifecycle?=null):ColorDrawable(p.ground),SensorEventListener,Choreographer.FrameCallback,LifecycleEventObserver {
    private val app=context.applicationContext
    private val density=context.resources.displayMetrics.density
    private val base=ThemeGround(p,density)
    private val paint=Paint(Paint.FILTER_BITMAP_FLAG)
    /** The pattern's colour: the theme's glow; a flat theme («Мята») has none, so its accent, a little stronger on a light ground. */
    private val ink:Int
    private val strength:Double
    private val shift=Matrix()
    /** Where the pattern starts (the reference's -20 dp) and how far the tilt takes it. */
    private val start=-20f*density
    private val reach=10f*density
    private var tile:Bitmap?=null
    /** The chat's background is its photo: no pattern over it. */
    private var photo=false
    private var stopEco:java.io.Closeable?=null

    init {
        ink=FlameLook.ink(p);strength=FlameLook.strength(p)
        paint.color=ink
        FlameTile.ready()?.let { use(it) }
        // Not shown until its view says so: a view tells its ground only when that changes, and a drawable starts out «visible».
        super.setVisible(false,false)
    }

    fun setPhoto(on:Boolean) { if(photo!=on) { photo=on;update();invalidateSelf() } }
    /** The chat closed: nothing listens for it any more. */
    fun release() {
        if(observing) { observing=false;lifecycle?.removeObserver(this) }
        stopEco?.close();stopEco=null
        visibleNow=false;update()
    }

    private fun use(t:Bitmap) {
        tile=t
        paint.shader=BitmapShader(t,Shader.TileMode.REPEAT,Shader.TileMode.REPEAT).also { it.setLocalMatrix(placed()) }
    }
    private fun placed():Matrix {
        val b=bounds
        shift.setTranslate(b.left+start+(drawnX*reach).toFloat(),b.top+start+(drawnY*reach).toFloat())
        return shift
    }
    private fun wanted()=!photo

    override fun onBoundsChange(b:Rect) {
        super.onBoundsChange(b)
        base.bounds=b
        need()
        (paint.shader as? BitmapShader)?.setLocalMatrix(placed())
    }
    /** The tile asked for once the pattern shows somewhere. */
    private fun need() { if(tile==null && !bounds.isEmpty && wanted())FlameTile.want(app) { t -> if(tile==null) { use(t);update();invalidateSelf() } } }

    override fun draw(canvas:Canvas) {
        base.alpha=alpha
        base.draw(canvas)
        if(tile==null || !wanted())return
        paint.alpha=(strength*alpha).roundToInt().coerceIn(0,255)
        canvas.drawRect(bounds,paint)
    }

    // ---- the parallax: the tilt since the chat came (12° is all the way), smoothed each frame

    private var visibleNow=false
    private var observing=false
    private var resumed=lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) ?: true
    private var sensing=false
    private var framing=false
    private var zeroX=Double.NaN;private var zeroY=0.0
    private var tiltX=0.0;private var tiltY=0.0
    private var px=0.0;private var py=0.0
    private var drawnX=0.0;private var drawnY=0.0
    private val rotation=FloatArray(9)

    override fun setVisible(visible:Boolean,restart:Boolean):Boolean {
        val changed=super.setVisible(visible,restart)
        // Watched from the first time the chat is on screen (on the main thread; a chat read ahead and never shown never watches).
        if(visible && live && !observing && lifecycle!=null) {
            observing=true;lifecycle.addObserver(this)
            stopEco=EcoMode.listen { update() }
        }
        if(visibleNow!=visible) { visibleNow=visible;update() }
        return changed
    }
    override fun onStateChanged(source:LifecycleOwner,event:Lifecycle.Event) {
        when(event) { Lifecycle.Event.ON_RESUME -> { resumed=true;update() };Lifecycle.Event.ON_PAUSE -> { resumed=false;update() };else -> Unit }
    }
    /** The sensor and the frames on only while the chat is on screen, shows the pattern and the animations are on. */
    private fun update() {
        val tilt=live && visibleNow && resumed && tile!=null && wanted() && Motion.enabled()
        if(tilt && !sensing)sensing=listen()
        else if(!tilt && sensing) { (app.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.unregisterListener(this);sensing=false }
        if(sensing)return
        tiltX=0.0;tiltY=0.0
        if(framing) { Choreographer.getInstance().removeFrameCallback(this);framing=false }
        // Nothing moves (no sensor, the animations or the battery say no): the pattern stands where it starts.
        if(drawnX!=0.0 || drawnY!=0.0) { px=0.0;py=0.0;drawnX=0.0;drawnY=0.0;(paint.shader as? BitmapShader)?.setLocalMatrix(placed());invalidateSelf() }
    }
    private fun listen():Boolean {
        val sm=app.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return false
        val sensor=sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return false
        zeroX=Double.NaN
        return runCatching { sm.registerListener(this,sensor,SensorManager.SENSOR_DELAY_UI) }.getOrDefault(false)
    }
    override fun onAccuracyChanged(sensor:Sensor?,accuracy:Int) {}
    override fun onSensorChanged(e:SensorEvent) {
        // Where «up» lies in the phone's own axes.
        val ux:Double;val uy:Double;val uz:Double
        if(e.sensor.type==Sensor.TYPE_GAME_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(rotation,e.values)
            ux=rotation[6].toDouble();uy=rotation[7].toDouble();uz=rotation[8].toDouble()
        } else {
            val n=sqrt((e.values[0]*e.values[0]+e.values[1]*e.values[1]+e.values[2]*e.values[2]).toDouble())
            if(n<1e-3)return
            ux=e.values[0]/n;uy=e.values[1]/n;uz=e.values[2]/n
        }
        val ax=asin(ux.coerceIn(-1.0,1.0));val ay=atan2(uy,uz)
        if(zeroX.isNaN()) { zeroX=ax;zeroY=ay }
        var dy=ay-zeroY
        if(dy>Math.PI)dy-=2*Math.PI else if(dy< -Math.PI)dy+=2*Math.PI
        // Downhill: the side going down draws the pattern towards it.
        tiltX=(-(ax-zeroX)/RANGE).coerceIn(-1.0,1.0)
        tiltY=(dy/RANGE).coerceIn(-1.0,1.0)
        frame()
    }
    private fun frame() { if(!framing) { framing=true;Choreographer.getInstance().postFrameCallback(this) } }
    override fun doFrame(frameTimeNanos:Long) {
        framing=false
        if(!sensing)return
        px+=(tiltX-px)*.06;py+=(tiltY-py)*.06
        // Drawn again only once the pattern has gone a third of a pixel.
        if(abs(px-drawnX)*reach>.3 || abs(py-drawnY)*reach>.3) { drawnX=px;drawnY=py;(paint.shader as? BitmapShader)?.setLocalMatrix(placed());invalidateSelf() }
        if(abs(tiltX-px)>.002 || abs(tiltY-py)>.002)frame()
    }

    private companion object {
        val RANGE=Math.toRadians(12.0)
    }
}
