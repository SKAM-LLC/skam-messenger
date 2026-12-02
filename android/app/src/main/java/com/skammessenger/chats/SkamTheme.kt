package com.skammessenger.chats

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import com.skammessenger.R

/** The app's colour themes. «Мята» is SKAM as it was;
 * the others are matte colours with soft gradients inside one family of hues - the ground fades from a tinted top to the
 * near-black bottom with a neighbouring hue glowing in the far corner, and surfaces, bubbles and the accent each fade between
 * two close shades. «Чёрная дыра» adds a still dust of stars (no animation). The theme is this phone's, read once when SKAM
 * starts: a change starts SKAM again, so every screen is drawn in one theme. */
internal object SkamTheme {
    class Palette(
        val id:String, val name:Int,
        val ink:Int, val muted:Int, val accent:Int, val accentB:Int, val accentInk:Int,
        /** The ground: its colour at the bottom, its tinted top and middle. */
        val ground:Int, val top:Int, val mid:Int,
        /** The two lights of the ground (their rgb; the alpha is the drawable's): top-left and the far corner. */
        val glow:Int, val glow2:Int,
        val surface:Int, val surfaceB:Int, val surface2:Int, val line:Int,
        /** Own bubbles and the others' (each a fade between two shades). */
        val out:Int, val outB:Int, val bubbleIn:Int, val bubbleInB:Int,
        val stars:Boolean=false) {
        /** False for «Мята»: flat colours, SKAM as it was. */
        val gradient get()=top!=ground
    }
    private fun c(hex:String)=Color.parseColor(hex)

    // The ground a soft grey (WhatsApp's is
    // #090F13, Telegram's #181818), the surfaces raised by as much so the search field and the cards stand out as before.
    val MINT=Palette("mint",R.string.theme_mint,c("#F3F3F5"),c("#9D9DA4"),c("#97C7B1"),c("#97C7B1"),c("#0B1712"),
        c("#141618"),c("#141618"),c("#141618"),c("#97C7B1"),c("#97C7B1"),
        c("#1F2124"),c("#1F2124"),c("#2A2C30"),c("#2A2C30"),c("#375B4C"),c("#375B4C"),c("#25272A"),c("#25272A"))
    val BLUE=Palette("blue",R.string.theme_blue,c("#EFF2F7"),c("#97A0AE"),c("#9AB0DB"),c("#758EC2"),c("#0A1730"),
        c("#0A0C12"),c("#18223C"),c("#0F1425"),c("#8CA6D6"),c("#7378B9"),
        c("#1C212D"),c("#151922"),c("#1F2531"),c("#272E3B"),c("#384F82"),c("#25375E"),c("#20252F"),c("#181C24"))
    val VIOLET=Palette("violet",R.string.theme_violet,c("#F3F1F8"),c("#A19CAE"),c("#BFB2E4"),c("#988ACA"),c("#1A1033"),
        c("#0B0A11"),c("#1F1934"),c("#120F1E"),c("#B2A4DE"),c("#A570AA"),
        c("#1F1C28"),c("#17151F"),c("#23202D"),c("#2C2839"),c("#544582"),c("#3A2F5E"),c("#23202C"),c("#1A1822"))
    /** In the picker's order. */
    val ALL=listOf(MINT,BLUE,VIOLET)
    /** The theme of a phone that never chose one, or chose one SKAM no longer has. */
    val DEFAULT get()=MINT

    private const val PREFS="skam_theme"
    private const val KEY="theme"
    @Volatile private var loaded:Palette?=null
    /** The theme of this run of SKAM (read once; [choose] makes another one this run's at once). */
    fun current(context:Context):Palette {
        loaded?.let { return it }
        return (ALL.firstOrNull { it.id==chosen(context) } ?: DEFAULT).also { loaded=it }
    }
    /** Where no context is at hand: the theme already read (the default before). */
    val now:Palette get()=loaded ?: DEFAULT
    /** The theme chosen: kept for the next starts and this run's from now on. */
    fun choose(context:Context,id:String):Boolean {
        val p=ALL.firstOrNull { it.id==id } ?: return false
        val kept=runCatching { context.applicationContext.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putString(KEY,id).commit() }.getOrDefault(false)
        if(kept) { loaded=p;(context as? android.app.Activity)?.let { splash(it,id) };runCatching { launchCookie(context) } }
        return kept
    }
    /** The start's colours: the
     * splash, the restart window, the start mark and «Загрузка чатов…». «Мята» keeps SKAM's own green, the others their tinted
     * ground and accent; styles.xml (AppTheme.NoActionBarLaunch.*, AppTheme.Restart.*) holds the same colours. */
    fun launchGround(p:Palette)=if(p.id==MINT.id)c("#07110D") else p.mid
    fun launchInk(p:Palette)=if(p.id==MINT.id)c("#8FF5C8") else p.accent
    /** The theme's switches, sliders, cursor and selection (styles.xml SkamControls.*), laid over the activity's theme. */
    fun controls(context:Context)=when(current(context).id) { BLUE.id -> R.style.SkamControls_Blue;VIOLET.id -> R.style.SkamControls_Violet
        else -> R.style.SkamControls_Mint }
    /** The page's start screen took its colours from a cookie; there is no page any more, and touching
     * the cookie store would start the WebView's engine. Nothing to do. */
    @Suppress("UNUSED_PARAMETER")
    fun launchCookie(context:Context) {}
    /** Android 13+ draws the next start's splash in theme [id]'s colours (the system keeps it); older ones keep the green. */
    fun splash(activity:android.app.Activity,id:String) {
        if(android.os.Build.VERSION.SDK_INT<33)return
        val style=when(id) { BLUE.id -> R.style.AppTheme_NoActionBarLaunch_Blue;VIOLET.id -> R.style.AppTheme_NoActionBarLaunch_Violet
            else -> R.style.AppTheme_NoActionBarLaunch_Mint }
        runCatching { activity.splashScreen.setSplashScreenTheme(style) }
    }
    /** The id kept for the next start (the picker marks it); a theme no longer offered reads as the default (the splash at the
     * start follows it too: NativeTextPlugin.load). */
    fun chosen(context:Context):String=runCatching { context.applicationContext.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString(KEY,DEFAULT.id) }.getOrNull()
        ?.takeIf { id -> ALL.any { it.id==id } } ?: DEFAULT.id

    /** [rgb] at [alpha] (0..1). */
    fun alpha(rgb:Int,alpha:Float)=Color.argb((alpha*255).toInt().coerceIn(0,255),Color.red(rgb),Color.green(rgb),Color.blue(rgb))
    /** The accent as a fill: a fade between its two shades (flat in «Мята»). */
    fun accentFill(p:Palette,radius:Float,oval:Boolean=false):Drawable=
        (if(p.gradient)GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(p.accent,p.accentB)) else GradientDrawable().apply { setColor(p.accent) })
            .apply { if(oval)shape=GradientDrawable.OVAL else cornerRadius=radius }
    /** The accent's light shade behind a chosen item (the lit tab). */
    fun softFill(p:Palette,radius:Float):Drawable=
        (if(p.gradient)GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(alpha(p.accent,.26f),alpha(p.accent,.09f)))
         else GradientDrawable().apply { setColor(alpha(p.accent,.181f)) }).apply { cornerRadius=radius }
    /** A surface (a card, a row group): a fade from its top shade down to a slightly deeper one. */
    fun surfaceFill(p:Palette,radius:Float,fill:Int=p.surface):Drawable=
        (if(p.gradient && fill==p.surface)GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(p.surface,p.surfaceB))
         else GradientDrawable().apply { setColor(fill) }).apply { cornerRadius=radius }
}

/** A screen's ground in the theme: its colour (a ColorDrawable, so every «an opaque full screen» check still holds) and, in a
 * gradient theme, the fade from the tinted top, the two soft lights and, in «Чёрная дыра», a still dust of stars. */
internal class ThemeGround(private val p:SkamTheme.Palette,private val density:Float):ColorDrawable(p.ground) {
    constructor(context:Context):this(SkamTheme.current(context),context.resources.displayMetrics.density)
    private val wash=Paint()
    private val light=Paint()
    private val light2=Paint()
    private val star=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.parseColor("#EFDDC5") }
    private var dust:FloatArray=FloatArray(0)
    override fun onBoundsChange(b:Rect) {
        super.onBoundsChange(b)
        if(!p.gradient || b.isEmpty)return
        val w=b.width().toFloat();val h=b.height().toFloat()
        // Nearly straight down (CSS 172deg): the tinted top, the middle at 38 %, the ground.
        wash.shader=LinearGradient(b.left+w*.43f,b.top.toFloat(),b.left+w*.57f,b.bottom.toFloat(),intArrayOf(p.top,p.mid,p.ground),
            floatArrayOf(0f,.38f,1f),Shader.TileMode.CLAMP)
        // A unit circle stretched to an ellipse: 110 % by 42 % of the box at 18 % / 0, and 95 % by 40 % at the far corner.
        light.shader=RadialGradient(0f,0f,1f,intArrayOf(SkamTheme.alpha(p.glow,.15f),SkamTheme.alpha(p.glow,0f)),floatArrayOf(0f,.7f),Shader.TileMode.CLAMP)
            .apply { setLocalMatrix(Matrix().apply { setScale(w*1.1f,h*.42f);postTranslate(b.left+w*.18f,b.top.toFloat()) }) }
        light2.shader=RadialGradient(0f,0f,1f,intArrayOf(SkamTheme.alpha(p.glow2,.13f),SkamTheme.alpha(p.glow2,0f)),floatArrayOf(0f,.7f),Shader.TileMode.CLAMP)
            .apply { setLocalMatrix(Matrix().apply { setScale(w*.95f,h*.4f);postTranslate(b.right.toFloat(),b.bottom.toFloat()) }) }
        if(p.stars) {
            // The same sky for the same size: one star per ~2600 dp², each 0.5-1.1 dp, a quarter to half bright.
            val r=java.util.Random(7L+b.width()*31L+b.height())
            val n=((w/density)*(h/density)/2600f).toInt().coerceIn(12,160)
            dust=FloatArray(n*4) { 0f }
            for(i in 0 until n) { dust[i*4]=b.left+r.nextFloat()*w;dust[i*4+1]=b.top+r.nextFloat()*h
                dust[i*4+2]=(.5f+.6f*r.nextFloat())*density;dust[i*4+3]=.22f+.33f*r.nextFloat() }
        }
    }
    override fun draw(canvas:Canvas) {
        if(!p.gradient) { super.draw(canvas);return }
        val b=bounds
        // Drawn once into a picture of the screen's size, then that picture.
        // Only a ground at least half the screen's (2026-11-29, an S23 frame walk: the themes page's nine small cards each drew
        // their own picture on the processor, 36 ms in one frame, and pushed the screens' own two out of the cache).
        val screen=android.content.res.Resources.getSystem().displayMetrics.let { it.widthPixels.toLong()*it.heightPixels }
        val picture=if(b.width()>0 && b.height()>0 && b.width().toLong()*b.height()*2>=screen)runCatching { picture(b) }.getOrNull() else null
        if(picture!=null) { canvas.drawBitmap(picture,b.left.toFloat(),b.top.toFloat(),if(alpha<255)Paint().also { it.alpha=alpha } else null);return }
        super.draw(canvas);layers(canvas)
    }
    private fun layers(canvas:Canvas) {
        val b=bounds
        canvas.drawRect(b,wash);canvas.drawRect(b,light);canvas.drawRect(b,light2)
        var i=0
        while(i+3<dust.size) { star.alpha=(dust[i+3]*255).toInt();canvas.drawCircle(dust[i],dust[i+1],dust[i+2],star);i+=4 }
    }
    private fun picture(b:Rect):android.graphics.Bitmap {
        val key=Triple(p,b.width(),b.height())
        synchronized(pictures) { pictures[key]?.let { return it } }
        val bmp=android.graphics.Bitmap.createBitmap(b.width(),b.height(),android.graphics.Bitmap.Config.ARGB_8888).apply { setHasAlpha(false) }
        Canvas(bmp).apply { translate(-b.left.toFloat(),-b.top.toFloat());drawColor(p.ground);layers(this) }
        synchronized(pictures) { pictures[key]=bmp }
        return bmp
    }
    private companion object {
        /** The grounds drawn, shared by every screen: two sizes at most (the Fold's two screens). */
        val pictures=object:LinkedHashMap<Triple<SkamTheme.Palette,Int,Int>,android.graphics.Bitmap>(4,.75f,true) {
            override fun removeEldestEntry(eldest:MutableMap.MutableEntry<Triple<SkamTheme.Palette,Int,Int>,android.graphics.Bitmap>?)=size>2
        }
    }
}
