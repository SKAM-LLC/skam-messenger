package com.skammessenger.history

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.skammessenger.chats.Motion
import com.skammessenger.wallet.WalletUi
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** The look the new entry's screens share - the
 * theme's colours as the mock-up names them, its type sizes, its buttons, fields and cards, SKAM's mark square by square and
 * the flat pictures. Main thread. */
internal class EntryLook(val context: Context) {
    val ui = WalletUi(context)
    val p = ui.theme
    val ink = p.ink; val muted = p.muted; val accent = p.accent; val accentB = p.accentB; val accentInk = p.accentInk
    val ground = p.ground; val surface = p.surface; val surface2 = p.surface2; val line = p.line
    val mark = EntryWater.markColor(p)
    val hi = mix(accent, Color.WHITE, 0.3f)
    val pane = mix(surface2, ink, 0.16f)
    val danger = Color.parseColor("#FF8A80")
    fun dp(n: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, n, context.resources.displayMetrics)
    fun dp(n: Int) = dp(n.toFloat()).toInt()

    /** A text in the entry's type: the title face for titles and buttons, the body face for the rest. */
    fun text(value: CharSequence, size: Float, color: Int = ink, face: Typeface = ui.bodyFont, center: Boolean = false) = TextView(context).apply {
        text = value; setTextSize(TypedValue.COMPLEX_UNIT_SP, size); setTextColor(color); typeface = face; isSaveEnabled = false
        includeFontPadding = false; if (center) gravity = Gravity.CENTER_HORIZONTAL
    }
    fun title(value: CharSequence, size: Float = 28f, center: Boolean = false) =
        NativeEntryUi.heading(text(value, size, ink, ui.titleFont, center).apply { letterSpacing = -0.01f; setLineSpacing(0f, 1.12f) })
    fun sub(value: CharSequence, center: Boolean = false, size: Float = 15.5f) = text(value, size, muted, ui.bodyFont, center).apply { setLineSpacing(0f, 1.42f) }
    fun err() = text("", 14f, danger, ui.bodyFont, true).apply {
        minHeight = dp(22); setLineSpacing(0f, 1.3f); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    /** The main button: the theme's gradient, 56 dp high; [dim] while it cannot go on yet (it still answers, as the mock-up's). */
    fun primary(value: String, action: () -> Unit): TextView = text(value, 17f, accentInk, ui.titleFont, true).apply {
        gravity = Gravity.CENTER; minHeight = dp(56); isClickable = true; isFocusable = true
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(accent, accentB)).apply { cornerRadius = dp(18f) }
        pressable(this); setOnClickListener { haptic(this); action() }
    }
    fun dim(button: View, on: Boolean) { button.alpha = if (on) 0.42f else 1f }
    /** A quieter way on, under the main button. */
    fun link(value: String, action: () -> Unit): TextView = text(value, 15.5f, ink, ui.bodyFont, true).apply {
        alpha = 0.86f; setPadding(0, dp(16), 0, dp(6)); gravity = Gravity.CENTER; isClickable = true; isFocusable = true
        setOnClickListener { action() }
    }
    private fun haptic(v: View) { runCatching { v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY) } }
    @SuppressLint("ClickableViewAccessibility")
    fun pressable(v: View) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
            }
            false
        }
    }
    /** A rounded field of the entry: the surface a little see-through over the water, a thin line round it. */
    fun box(radius: Float, fill: Int = withAlpha(surface, 0.84f), stroke: Int = line, width: Float = 1.5f) = GradientDrawable().apply {
        cornerRadius = dp(radius); setColor(fill); setStroke(dp(width).toInt().coerceAtLeast(1), stroke)
    }

    /** The bar over a screen: «Назад», SKAM's mark small in the middle, [right] (a «Пропустить»). */
    fun top(back: (() -> Unit)?, right: View? = null, showMark: Boolean = true): FrameLayout = FrameLayout(context).apply {
        if (back != null) addView(ImageView(context).apply {
            setImageDrawable(ui.icon("back", ink)); contentDescription = context.getString(com.skammessenger.R.string.find_back)
            isClickable = true; isFocusable = true; setPadding(dp(8), dp(8), dp(8), dp(8)); setOnClickListener { back() }
        }, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.START or Gravity.CENTER_VERTICAL).apply { leftMargin = -dp(10) })
        if (showMark) addView(EntryMarkView(context, this@EntryLook, big = false), FrameLayout.LayoutParams(dp(16), dp(22), Gravity.CENTER))
        if (right != null) addView(right, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
    }
    fun skip(value: String, action: () -> Unit) = text(value, 14.5f, muted).apply {
        setPadding(dp(8), dp(10), 0, dp(10)); isClickable = true; isFocusable = true; setOnClickListener { action() }
    }
    fun grow(weight: Float = 1f) = View(context).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, weight) }

    companion object {
        fun mix(a: Int, b: Int, t: Float): Int {
            fun ch(x: Int, y: Int) = (x + (y - x) * t).toInt().coerceIn(0, 255)
            return Color.argb(ch(Color.alpha(a), Color.alpha(b)), ch(Color.red(a), Color.red(b)), ch(Color.green(a), Color.green(b)), ch(Color.blue(a), Color.blue(b)))
        }
        fun withAlpha(c: Int, a: Float) = (c and 0xFFFFFF) or ((a * 255).toInt().coerceIn(0, 255) shl 24)
        /** The pictures' own tones for a person's first letter (the mock-up's six), by the name. */
        val TONES = listOf(0xFF8DD0C4.toInt() to 0xFF4F9A8E.toInt(), 0xFF9AB0DB.toInt() to 0xFF6079B4.toInt(), 0xFFBFB2E4.toInt() to 0xFF8A7AC2.toInt(),
            0xFFE8B38E.toInt() to 0xFFBE7C52.toInt(), 0xFFA6D0E3.toInt() to 0xFF6C9FBA.toInt(), 0xFFE3A6B8.toInt() to 0xFFB56C84.toInt())
        fun tone(name: String): Pair<Int, Int> { var h = 0L; for (ch in name) h = (h * 31 + ch.code) and 0xFFFFFFFFL; return TONES[(h % TONES.size).toInt()] }
    }
}

/** A screen of the entry: the water behind, the column of its content in front (inside the system bars and the keyboard,
 * at most a phone's width on a wide screen). A finger anywhere moves the water; [show] puts the next page in. */
@SuppressLint("ViewConstructor")
internal class EntryStage(context: Context, private val look: EntryLook) : FrameLayout(context) {
    val water = WaterView(context)
    private val holder = FrameLayout(context)
    private val column = NativeEntryColumn(context, look.dp(460), holder)
    var page: View? = null; private set
    init {
        isSaveEnabled = false; isSaveFromParentEnabled = false; setBackgroundColor(look.ground)
        if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= 30) importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        addView(water, LayoutParams(-1, -1))
        addView(column, LayoutParams(-1, -1))
        // The page fills the screen's height (its buttons at the bottom, its weights shared out), not only its content's.
        holder.layoutParams = LayoutParams(-1, -1)
        // The padding goes to the page's holder: the column itself only centres it at a phone's width.
        NativeEntryUi.insetPadding(this, holder, look.dp(24), look.dp(10), look.dp(24), look.dp(28))
    }
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val at = IntArray(2); val me = IntArray(2); water.getLocationInWindow(at); getLocationInWindow(me)
        water.feed(ev.actionMasked, ev.x + me[0] - at[0], ev.y + me[1] - at[1], ev.eventTime)
        return super.dispatchTouchEvent(ev)
    }
    /** The next page: the old one fades, the new one comes in a short way from [forward]'s side. */
    fun show(next: View, forward: Boolean = true) {
        val old = page; page = next
        if (next.parent !== holder) { (next.parent as? ViewGroup)?.removeView(next); holder.addView(next, LayoutParams(-1, -1)) }
        if (old != null && old !== next) {
            if (Motion.enabled()) old.animate().alpha(0f).setDuration(200).withEndAction { holder.removeView(old) }.start() else holder.removeView(old)
        }
        if (Motion.enabled() && old != null) {
            next.alpha = 0f; next.translationX = look.dp(if (forward) 28f else -28f)
            next.animate().alpha(1f).translationX(0f).setStartDelay(60).setDuration(380).setInterpolator(DecelerateInterpolator(2f)).start()
        } else { next.alpha = 1f; next.translationX = 0f }
    }
    /** A ring under [view] (as the mock-up's lock snapping shut or the last screen's words). */
    fun touch(view: View, strength: Float = 0.28f, radius: Float = 2.2f) {
        val at = IntArray(2); val w = IntArray(2); view.getLocationInWindow(at); water.getLocationInWindow(w)
        water.drop(at[0] - w[0] + view.width / 2f, at[1] - w[1] + view.height * 0.93f, strength, radius)
    }
}

/** SKAM's own mark: fifteen squares in the order the letter is written. [big]: the welcome's, each square popping in and
 * touching the water as it lands; otherwise the bars' small one, still. */
@SuppressLint("ViewConstructor")
internal class EntryMarkView(context: Context, private val look: EntryLook, private val big: Boolean, private val water: WaterView? = null) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = look.mark }
    private var started = 0L
    private val rect = RectF()
    /** The welcome's mark is seen in the water (EntryWater's moon); this view shows the
     * drawn mark only while the water under it is still. */
    private val mirrored = big && water != null && Motion.enabled()
    private var placed: EntryWater.MoonPlace? = null
    private val at = IntArray(2); private val wat = IntArray(2)
    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    override fun onAttachedToWindow() { super.onAttachedToWindow()
        if (mirrored) postInvalidateOnAnimation()
        else if (big && Motion.enabled() && started == 0L) { started = SystemClock.uptimeMillis(); postInvalidateOnAnimation() } }
    override fun onDetachedFromWindow() { if (mirrored) { EntryWater.moon(this, null); placed = null }; super.onDetachedFromWindow() }
    override fun onDraw(canvas: Canvas) {
        val k = min(width / 78f, height / 110f); val ox = (width - 78 * k) / 2; val oy = (height - 110 * k) / 2
        if (mirrored && water != null) {
            // Where the mark stands in the water (it moves while the page slides in): told again when it moved.
            getLocationInWindow(at); water.getLocationInWindow(wat)
            val mx = at[0] - wat[0] + ox; val my = at[1] - wat[1] + oy; val p = placed
            if (p == null || abs(p.mx - mx) > 0.5f || abs(p.my - my) > 0.5f || p.k != k) {
                val life = water.markLife ?: EntryWater.MarkLife().also { water.markLife = it }
                placed = EntryWater.MoonPlace(this, water, mx, my, k, life).also { EntryWater.moon(this, it) }
            }
            val shown = EntryWater.markShown()
            if (shown > 0f) { paint.alpha = (shown * 255).toInt(); for ((c, r) in MARK) square(canvas, ox + ((c - 1) * 16 + 7) * k, oy + (r * 16 + 7) * k, k, 1f) }
            postInvalidateOnAnimation()
            return
        }
        paint.alpha = 255
        val now = SystemClock.uptimeMillis(); var moving = false
        for ((n, cr) in MARK.withIndex()) {
            val (c, r) = cr
            var s = 1f
            if (started != 0L) {
                val tt = (now - started - 380 - n * 55) / 500f
                s = when { tt <= 0 -> 0f; tt >= 1 -> 1f; else -> overshoot(tt) }
                if (tt < 1) moving = true
            }
            if (s <= 0f) continue
            square(canvas, ox + ((c - 1) * 16 + 7) * k, oy + (r * 16 + 7) * k, k, s)
        }
        if (moving) postInvalidateOnAnimation()
    }
    private fun square(canvas: Canvas, cx: Float, cy: Float, k: Float, s: Float) {
        val half = 7 * k * s; rect.set(cx - half, cy - half, cx + half, cy + half)
        canvas.drawRoundRect(rect, 3.5f * k * s, 3.5f * k * s, paint)
    }
    /** The mock-up's pop: cubic-bezier(.3, 1.6, .5, 1), a little past full size and back. */
    private fun overshoot(t: Float): Float { val u = 1 - t; return 1 - u * u * (1 - 2.6f * t) }
    companion object {
        val MARK = listOf(5 to 0, 4 to 0, 3 to 0, 2 to 0, 1 to 1, 1 to 2, 2 to 3, 3 to 3, 4 to 3, 5 to 4, 5 to 5, 4 to 6, 3 to 6, 2 to 6, 1 to 6)
    }
}

/** The entry's flat pictures in the theme's colours, drawn from the mock-up's own shapes (a 160 x 160 box): the lock (the
 * account being made, [progress] its ring), the two phones of «Автономный» and the key of «Только ваш». They bob slowly
 * over a soft shadow, as the mock-up's do. */
@SuppressLint("ViewConstructor")
internal class EntryPicView(context: Context, private val look: EntryLook, val kind: String) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val r = RectF()
    var progress = 0f; set(v) { field = v; invalidate() }
    var open = false; set(v) { field = v; invalidate() }
    private val still = kind == "make" || kind == "restore"
    private var t0 = 0L
    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); t0 = SystemClock.uptimeMillis(); if (!still && Motion.enabled()) postInvalidateOnAnimation() }
    private fun gA(x0: Float, y0: Float, x1: Float, y1: Float): Shader = LinearGradient(x0, y0, x1, y1, look.accent, look.accentB, Shader.TileMode.CLAMP)
    private fun gB(x0: Float, y0: Float, x1: Float, y1: Float): Shader = LinearGradient(x0, y0, x1, y1, look.hi, look.accentB, Shader.TileMode.CLAMP)
    private fun stroke(width: Float, color: Int, alpha: Float = 1f) { paint.reset(); paint.isAntiAlias = true; paint.style = Paint.Style.STROKE
        paint.strokeWidth = width; paint.strokeCap = Paint.Cap.ROUND; paint.strokeJoin = Paint.Join.ROUND; paint.color = EntryLook.withAlpha(color, alpha) }
    private fun fill(color: Int, alpha: Float = 1f) { paint.reset(); paint.isAntiAlias = true; paint.style = Paint.Style.FILL; paint.color = EntryLook.withAlpha(color, alpha) }
    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val bob = if (still || !Motion.enabled()) 0f else sin(((now - t0) % 4600) / 4600f * 2 * PI).toFloat() * 3.5f
        val side = min(width, height).toFloat(); val k = side / 160f
        // The shadow under a picture that floats.
        if (!still) {
            val cx = width / 2f; val cy = height / 2f + side / 2 + look.dp(4f)
            paint.reset(); paint.isAntiAlias = true
            paint.shader = RadialGradient(cx, cy, look.dp(56f), EntryLook.withAlpha(Color.BLACK, 0.42f * (1 - bob.coerceAtLeast(0f) / 14)), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            canvas.save(); canvas.scale(1f, 0.13f, cx, cy); canvas.drawCircle(cx, cy, look.dp(56f), paint); canvas.restore(); paint.shader = null
        }
        canvas.save()
        canvas.translate((width - side) / 2, (height - side) / 2 + bob * k); canvas.scale(k, k)
        when (kind) {
            "make", "restore" -> make(canvas)
            "near" -> near(canvas, now)
            "key" -> key(canvas)
            else -> lock(canvas, open)
        }
        canvas.restore()
        if (!still && Motion.enabled()) postInvalidateOnAnimation()
    }
    private fun lock(c: Canvas, opened: Boolean) {
        c.save(); if (opened) c.translate(0f, -16f)
        stroke(13f, look.accent); paint.shader = gB(53f, 30f, 107f, 80f)
        path.reset(); path.moveTo(53f, 80f); path.lineTo(53f, 57f); path.arcTo(RectF(53f, 30f, 107f, 84f), 180f, 180f); path.lineTo(107f, 80f)
        c.drawPath(path, paint); paint.shader = null
        c.restore()
        fill(look.accent); paint.shader = gA(29f, 72f, 131f, 148f); r.set(29f, 72f, 131f, 148f); c.drawRoundRect(r, 23f, 23f, paint); paint.shader = null
        stroke(2f, Color.WHITE, 0.38f); path.reset(); path.moveTo(41f, 83f); path.quadTo(44f, 75f, 54f, 75f); path.lineTo(106f, 75f); path.quadTo(116f, 75f, 119f, 83f); c.drawPath(path, paint)
        fill(look.accentInk); c.drawCircle(80f, 103f, 10f, paint); r.set(75.5f, 104f, 84.5f, 128f); c.drawRoundRect(r, 4.5f, 4.5f, paint)
    }
    private fun make(c: Canvas) {
        stroke(5f, look.ink, 0.12f); c.drawCircle(80f, 80f, 74f, paint)
        stroke(5f, look.accent); r.set(6f, 6f, 154f, 154f); c.drawArc(r, -90f, 360f * progress.coerceIn(0f, 1f), false, paint)
        c.save(); c.translate(80f, 82f); c.scale(0.56f, 0.56f); c.translate(-80f, -96f); lock(c, kind == "restore" || open); c.restore()
    }
    /** A phone as a line drawing; on its screen a chat - The bubbles and the field flat and long, as a
     * chat's own. [mine]: whose message the picture is about. */
    private fun phone(c: Canvas, x: Float, mine: Boolean) {
        stroke(2.4f, look.accent); paint.shader = gA(x, 23f, x + 54, 137f)
        c.drawLine(x + 55.4f, 54f, x + 55.4f, 69f, paint); c.drawLine(x - 1.4f, 49f, x - 1.4f, 58f, paint); c.drawLine(x - 1.4f, 62f, x - 1.4f, 71f, paint)
        paint.shader = null
        fill(look.ground, 0.72f); r.set(x, 23f, x + 54, 137f); c.drawRoundRect(r, 9.5f, 9.5f, paint)
        stroke(3f, look.accent); paint.shader = gA(x, 23f, x + 54, 137f); c.drawRoundRect(r, 9.5f, 9.5f, paint); paint.shader = null
        stroke(1.1f, look.ink, 0.2f); r.set(x + 4.6f, 27.6f, x + 49.4f, 132.4f); c.drawRoundRect(r, 5.6f, 5.6f, paint)
        stroke(1.1f, look.ink, 0.5f); c.drawCircle(x + 27, 34.4f, 2f, paint)
        stroke(1.7f, look.ink, 0.42f); c.drawLine(x + 20.5f, 127.2f, x + 33.5f, 127.2f, paint)
        // The other person's message, then this phone's own: long and low, one corner tighter, as bubbles are.
        val theirs = if (mine) x + 8f else x + 20f; val own = if (mine) x + 20f else x + 8f
        stroke(1.4f, look.ink, 0.3f); bubble(c, theirs, 52f, 26f, 8f, tightLeft = true)
        stroke(1.9f, look.accent); paint.shader = gA(own, 68f, own + 26, 78f); bubble(c, own, 68f, 26f, 9f, tightLeft = false); paint.shader = null
        // The message field and its button.
        stroke(1.2f, look.ink, 0.22f); r.set(x + 8.6f, 110.5f, x + 36.6f, 117.5f); c.drawRoundRect(r, 3.5f, 3.5f, paint)
        stroke(1.2f, look.ink, 0.3f); c.drawCircle(x + 42.2f, 114f, 3f, paint)
    }
    private fun bubble(c: Canvas, x: Float, y: Float, w: Float, h: Float, tightLeft: Boolean) {
        val big = h * 0.5f; val small = 1.4f
        val radii = if (tightLeft) floatArrayOf(big, big, big, big, big, big, small, small) else floatArrayOf(big, big, big, big, small, small, big, big)
        path.reset(); path.addRoundRect(RectF(x, y, x + w, y + h), radii, Path.Direction.CW); c.drawPath(path, paint)
    }
    private fun near(c: Canvas, now: Long) {
        phone(c, 3f, true); phone(c, 103f, false)
        stroke(2.6f, look.ink, 0.3f); paint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(1f, 6.25f), 0f)
        c.drawLine(65f, 77f, 95f, 77f, paint); paint.pathEffect = null
        val u = if (Motion.enabled()) ((now - t0) % 1800) / 1800f else 0.5f
        fill(look.mark); c.drawCircle(65f + 30f * (0.5f - 0.5f * kotlin.math.cos(u * 2 * PI).toFloat()), 77f, 4.6f, paint)
        // No internet: the globe struck through.
        stroke(2f, look.muted); c.drawCircle(80f, 42f, 10f, paint); c.drawLine(70f, 42f, 90f, 42f, paint)
        path.reset(); path.moveTo(80f, 32f); path.cubicTo(84f, 35.6f, 84f, 48.4f, 80f, 52f); path.moveTo(80f, 32f); path.cubicTo(76f, 35.6f, 76f, 48.4f, 80f, 52f); c.drawPath(path, paint)
        stroke(6.5f, look.ground); c.drawLine(69.5f, 31.5f, 90.5f, 52.5f, paint)
        stroke(2.4f, look.muted); c.drawLine(69.5f, 31.5f, 90.5f, 52.5f, paint)
    }
    private fun key(c: Canvas) {
        c.save(); c.rotate(-7f, 80f, 80f)
        fill(look.pane); r.set(36f, 18f, 128f, 140f); c.drawRoundRect(r, 15f, 15f, paint)
        val left = floatArrayOf(30f, 24f, 28f, 22f, 30f, 26f); val right = floatArrayOf(24f, 28f, 22f, 30f, 24f, 28f)
        fill(look.ink, 0.24f)
        for (row in 0..5) { val y = 36f + row * 16
            r.set(50f, y, 50f + left[row], y + 6); c.drawRoundRect(r, 3f, 3f, paint); r.set(88f, y, 88f + right[row], y + 6); c.drawRoundRect(r, 3f, 3f, paint) }
        c.restore()
        c.save(); c.translate(54f, 116f); c.rotate(-38f)
        stroke(12f, look.accent); paint.shader = gA(-19f, -19f, 83f, 20f); c.drawCircle(0f, 0f, 19f, paint)
        fill(look.accent); paint.shader = gA(-19f, -19f, 83f, 20f)
        r.set(17f, -6f, 83f, 6f); c.drawRoundRect(r, 6f, 6f, paint); r.set(58f, 2f, 68f, 20f); c.drawRoundRect(r, 3.5f, 3.5f, paint); r.set(73f, 2f, 82f, 15f); c.drawRoundRect(r, 3.5f, 3.5f, paint)
        paint.shader = null; c.restore()
    }
}

/** Three short bars over the tutorial: how far it has come. */
@SuppressLint("ViewConstructor")
internal class EntrySegments(context: Context, private val look: EntryLook, private val count: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    private var shown = 0f
    private var anim: ValueAnimator? = null
    var at = 0; set(v) { field = v; animateTo(v + 1f) }
    private fun animateTo(target: Float) {
        anim?.cancel()
        if (!Motion.enabled()) { shown = target; invalidate(); return }
        anim = ValueAnimator.ofFloat(shown, target).apply { duration = 500; interpolator = DecelerateInterpolator(2f)
            addUpdateListener { shown = it.animatedValue as Float; invalidate() }; start() }
    }
    override fun onDraw(canvas: Canvas) {
        val gap = look.dp(6f); val w = (width - gap * (count - 1)) / count; val h = look.dp(3.5f); val y = (height - h) / 2
        for (i in 0 until count) {
            val x = i * (w + gap); r.set(x, y, x + w, y + h)
            paint.color = EntryLook.withAlpha(look.ink, 0.14f); canvas.drawRoundRect(r, h, h, paint)
            val f = (shown - i).coerceIn(0f, 1f)
            if (f > 0) { r.set(x, y, x + w * f, y + h); paint.color = look.mark; canvas.drawRoundRect(r, h, h, paint) }
        }
    }
}

/** Three dots that rise in turn: something is being waited for. */
@SuppressLint("ViewConstructor")
internal class EntryDots(context: Context, private val look: EntryLook) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = look.mark }
    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis(); val d = look.dp(5f); val gap = look.dp(4f)
        for (i in 0..2) {
            val ph = (((now - i * 170) % 1350) / 1350f)
            val lift = if (Motion.enabled()) max(0f, sin(ph * 2 * PI).toFloat()) else 0f
            paint.alpha = (110 + 145 * lift).toInt()
            canvas.drawCircle(d / 2 + i * (d + gap), height / 2f - lift * look.dp(3f), d / 2, paint)
        }
        if (Motion.enabled()) postInvalidateOnAnimation()
    }
    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension((look.dp(5f) * 3 + look.dp(4f) * 2).toInt(), look.dp(14))
}

/** A line of text that is cut with «…» instead of breaking (the words in their cells). */
internal fun TextView.oneLine(): TextView { maxLines = 1; isSingleLine = true; ellipsize = TextUtils.TruncateAt.END; return this }
