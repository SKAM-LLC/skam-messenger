package com.skammessenger.history

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.provider.Settings
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.max
import kotlin.math.min

/** Design B's account deletion (design/pin-wallet-accounts, 2026-10-19 on V2): the avatar in a ring that fills step by
 * step, and the avatar turning to dust on the last step (account-dissolve.js ported to a Canvas). Drawing only. */
internal object NativeEraseVisuals {
    private val TONES = listOf(intArrayOf(0xFF98A6B6.toInt(), 0xFF6E7D8E.toInt()), intArrayOf(0xFF9CB3A6.toInt(), 0xFF6C8878.toInt()),
        intArrayOf(0xFFC3AE94.toInt(), 0xFF957D61.toInt()), intArrayOf(0xFFC49C91.toInt(), 0xFF96706A.toInt()),
        intArrayOf(0xFFAB9BB6.toInt(), 0xFF7E6C8C.toInt()), intArrayOf(0xFFAAA8A2.toInt(), 0xFF7E7C76.toInt()))
    fun tone(seed: String): IntArray { var h = 0; for (c in seed) h = h * 31 + c.code; return TONES[Math.floorMod(h, TONES.size)] }
    fun reducedMotion(context: Context) = try {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    } catch (_: Exception) { false }
}

/** The avatar disc (its initial on the account's tone) with the deletion ring around it; [progress] 0..1 fills the ring,
 * [dissolve] turns the disc to dust (or fades it with reduced motion), [done] shows the check in its place. */
internal class NativeEraseAvatar(context: Context, private val letter: String, seed: String, private val ring: Int, private val ash: Int,
                                 private val accent: Int, private val accentInk: Int, private val track: Int) : View(context) {
    private val density = resources.displayMetrics.density
    private val tone = NativeEraseVisuals.tone(seed)
    private val reduced = NativeEraseVisuals.reducedMotion(context)
    private var shown = 0f; private var target = 0f
    private var ringAnim: ValueAnimator? = null
    private var dust: FloatArray? = null // per particle: x, y, vx, vy, delay, color(as float bits)
    private var dustT = -1f; private var discAlpha = 1f; private var checkT = 0f; private var ringAlpha = 1f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    /** The initial in the app's Golos semibold (UI audit 2026-11-01: it was the system's bold). */
    private val face: Typeface = runCatching { com.skammessenger.wallet.AppFonts.get(context, com.skammessenger.R.font.tone_golos_semibold) }.getOrDefault(Typeface.DEFAULT_BOLD)
    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    override fun onMeasure(w: Int, h: Int) { val s = (132 * density).toInt(); setMeasuredDimension(s, s) }
    private val discR get() = 48 * density
    var progress: Float
        get() = target
        set(value) {
            target = value.coerceIn(0f, 1f); ringAnim?.cancel()
            if (reduced) { shown = target; invalidate(); return }
            ringAnim = ValueAnimator.ofFloat(shown, target).apply { duration = 800; interpolator = DecelerateInterpolator()
                addUpdateListener { shown = it.animatedValue as Float; invalidate() }; start() }
        }
    private fun disc(): Bitmap {
        val s = (discR * 2).toInt(); val b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888); val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(0f, 0f, 0f, s.toFloat(), tone[0], tone[1], Shader.TileMode.CLAMP) }
        c.drawCircle(s / 2f, s / 2f, s / 2f, p)
        p.shader = null; p.color = Color.WHITE; p.textAlign = Paint.Align.CENTER; p.textSize = s * .4f; p.typeface = face
        c.drawText(letter, s / 2f, s / 2f - (p.descent() + p.ascent()) / 2, p)
        return b
    }
    /** The disc turns to dust left to right (about 0.95 s), or fades in 0.32 s with reduced motion. */
    fun dissolve() {
        if (reduced) { ValueAnimator.ofFloat(1f, 0f).apply { duration = 320; addUpdateListener { discAlpha = it.animatedValue as Float; invalidate() }; start() }; return }
        val bmp = disc(); val s = bmp.width; val cell = max(2, (2.6f * density).toInt())
        val list = ArrayList<Float>()
        var y = 0
        while (y < s) { var x = 0
            while (x < s) { val px = bmp.getPixel(min(x + cell / 2, s - 1), min(y + cell / 2, s - 1))
                if (Color.alpha(px) > 40) { list += x.toFloat(); list += y.toFloat(); list += (0.6f + Math.random().toFloat()) * 60 * density
                    list += -(0.4f + Math.random().toFloat()) * 70 * density; list += (x.toFloat() / s) * .45f + Math.random().toFloat() * .12f; list += Float.fromBits(px) }
                x += cell }
            y += cell }
        bmp.recycle(); dust = list.toFloatArray(); discAlpha = 0f
        ValueAnimator.ofFloat(0f, 1f).apply { duration = 950; addUpdateListener { dustT = it.animatedValue as Float; invalidate() }
            doOnEnd { dust = null; dustT = -1f; invalidate() }; start() }
    }
    fun done() {
        val anim = ValueAnimator.ofFloat(0f, 1f).apply { duration = if (reduced) 1 else 420; addUpdateListener { checkT = it.animatedValue as Float; ringAlpha = 1 - checkT; invalidate() } }
        anim.start()
    }
    private fun ValueAnimator.doOnEnd(run: () -> Unit) = addListener(object : android.animation.AnimatorListenerAdapter() {
        override fun onAnimationEnd(animation: android.animation.Animator) = run() })
    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f; val cy = height / 2f; val r = 63 * density
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 3 * density; paint.strokeCap = Paint.Cap.ROUND
        paint.color = track; paint.alpha = (255 * ringAlpha).toInt(); canvas.drawCircle(cx, cy, r, paint)
        paint.color = ring; paint.alpha = (255 * ringAlpha).toInt()
        canvas.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), -90f, 360f * shown, false, paint)
        paint.style = Paint.Style.FILL; paint.alpha = 255
        if (discAlpha > 0f) {
            paint.shader = LinearGradient(0f, cy - discR, 0f, cy + discR, tone[0], tone[1], Shader.TileMode.CLAMP); paint.alpha = (255 * discAlpha).toInt()
            canvas.drawCircle(cx, cy, discR, paint); paint.shader = null
            paint.color = Color.WHITE; paint.alpha = (255 * discAlpha).toInt(); paint.textAlign = Paint.Align.CENTER; paint.textSize = discR * .8f; paint.typeface = face
            canvas.drawText(letter, cx, cy - (paint.descent() + paint.ascent()) / 2, paint); paint.alpha = 255
        }
        val d = dust
        if (d != null && dustT >= 0f) {
            val ox = cx - discR; val oy = cy - discR; val size = 2.6f * density
            var i = 0
            while (i < d.size) { val local = ((dustT - d[i + 4]) / .55f).coerceIn(0f, 1f)
                if (local < 1f) { val col = d[i + 5].toBits()
                    val mix = local; val cr = (Color.red(col) * (1 - mix) + Color.red(ash) * mix).toInt(); val cg = (Color.green(col) * (1 - mix) + Color.green(ash) * mix).toInt(); val cb = (Color.blue(col) * (1 - mix) + Color.blue(ash) * mix).toInt()
                    paint.color = Color.rgb(cr, cg, cb); paint.alpha = (255 * (1 - local)).toInt()
                    canvas.drawRect(ox + d[i] + d[i + 2] * local, oy + d[i + 1] + d[i + 3] * local, ox + d[i] + d[i + 2] * local + size, oy + d[i + 1] + d[i + 3] * local + size, paint) }
                i += 6 }
            paint.alpha = 255
        }
        if (checkT > 0f) {
            paint.color = accent; paint.alpha = (255 * checkT).toInt(); canvas.drawCircle(cx, cy, 30 * density * (0.6f + .4f * checkT), paint)
            paint.color = accentInk; paint.style = Paint.Style.STROKE; paint.strokeWidth = 3.4f * density; paint.alpha = (255 * checkT).toInt()
            val s = 12 * density; canvas.drawLine(cx - s, cy, cx - s * .25f, cy + s * .75f, paint); canvas.drawLine(cx - s * .25f, cy + s * .75f, cx + s, cy - s * .6f, paint)
            paint.style = Paint.Style.FILL; paint.alpha = 255
        }
    }
}

/** One step's mark: waiting (a ring), running (a spinning arc), done (a filled check), failed (red). */
internal class NativeEraseStepMark(context: Context, private val muted: Int, private val ink: Int, private val accent: Int,
                                   private val accentInk: Int, private val danger: Int) : View(context) {
    enum class State { WAIT, RUN, OK, ERR }
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var spin: ValueAnimator? = null; private var angle = 0f
    var state = State.WAIT
        set(value) { field = value; spin?.cancel(); spin = null
            if (value == State.RUN && !NativeEraseVisuals.reducedMotion(context)) spin = ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 800; repeatCount = ValueAnimator.INFINITE; interpolator = null; addUpdateListener { angle = it.animatedValue as Float; invalidate() }; start() }
            invalidate() }
    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    override fun onMeasure(w: Int, h: Int) { val s = (22 * density).toInt(); setMeasuredDimension(s, s) }
    override fun onDetachedFromWindow() { spin?.cancel(); super.onDetachedFromWindow() }
    override fun onDraw(canvas: Canvas) {
        val c = width / 2f; val r = 9 * density
        paint.strokeCap = Paint.Cap.ROUND
        when (state) {
            State.WAIT -> { paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.5f * density; paint.color = muted; canvas.drawCircle(c, c, r, paint) }
            State.RUN -> { paint.style = Paint.Style.STROKE; paint.strokeWidth = 2f * density; paint.color = muted; canvas.drawCircle(c, c, r, paint)
                paint.color = ink; canvas.drawArc(RectF(c - r, c - r, c + r, c + r), angle - 90f, 100f, false, paint) }
            State.OK, State.ERR -> { paint.style = Paint.Style.FILL; paint.color = if (state == State.OK) accent else danger; canvas.drawCircle(c, c, r, paint)
                paint.style = Paint.Style.STROKE; paint.strokeWidth = 2f * density; paint.color = if (state == State.OK) accentInk else Color.WHITE
                if (state == State.OK) { val s = 4.5f * density; canvas.drawLine(c - s, c, c - s * .2f, c + s * .8f, paint); canvas.drawLine(c - s * .2f, c + s * .8f, c + s, c - s * .6f, paint) }
                else { val s = 3.6f * density; canvas.drawLine(c - s, c - s, c + s, c + s, paint); canvas.drawLine(c + s, c - s, c - s, c + s, paint) } }
        }
    }
}
