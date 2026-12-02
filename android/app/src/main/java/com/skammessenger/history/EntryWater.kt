package com.skammessenger.history

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import com.skammessenger.chats.SkamTheme
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** The entry's ground is water, and a touch sends
 * rings across it. The mock-up's own model, step for step: the height of a coarse grid's points; each step a point goes on
 * the way it was moving and is pulled toward the mean of its neighbours (a wave), losing a little speed and height. Past the
 * screen the water is slowed more and more, so a ring leaves instead of coming back; a touch pushes the water aside into a
 * raised rim; the steps go by the clock (240 a second), so a ring moves 300 dp a second on any screen. What is drawn is that
 * surface's light, matt: the side toward the light a soft band, nothing glints, and a slow swell keeps it alive.
 * One surface for the whole entry: every entry window draws the same water ([WaterView]), so going from one screen to the
 * next keeps its rings. It is worked out on a thread of its own while a view shows it, and stops a moment after the last
 * one goes. */
internal object EntryWater {
    private const val M = 36
    private const val STEP = 1f / 240f
    private const val SPEED_DP = 300f
    private const val REST = 0.998f
    private const val DRAG = 0.003f
    private const val EASE = 20
    /** The cell (in dp) the sizes and strengths were set at: the mock-up's 390-point phone over 128 cells. */
    private const val REF_DP = 390f / 128f
    // The mark in the water: how far the surface's tilt throws the eye, along and across the screen; the
    // room round the mark its light may be thrown into; when the letter is whole and sends its wave, and that wave.
    private const val KX = 100f
    private const val KY = 160f
    private const val PAD_DP = 44f
    private const val WAVE = (380 + 14 * 55 + 400) / 1000f
    private const val INTRO = WAVE + 0.5f
    private const val PUSH = 3.2f
    private const val WIDE = 9f
    private const val SLOW = 36

    private class Soon(val cx: Float, val cy: Float, val r: Float, val amp: Float, var n: Int)

    private val lock = Any()
    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private val views = LinkedHashSet<WaterView>()
    private var running = false
    private var stopAt = 0L

    // The surface (worker thread, under [lock] where the views read it).
    private var n = 128
    private var widthPx = 0; private var heightPx = 0; private var density = 1f
    private var vw = 0; private var vh = 0; private var w = 0; private var h = 0; private var cell = 4f
    private var a = FloatArray(0); private var b = FloatArray(0); private var keep = FloatArray(0)
    private var c2 = 0.17f
    /** REF cells to a cell of this grid (the sizes and slopes are the mock-up's on any screen). */
    private var per = 1f
    private var bed = FloatArray(0)
    private var light = floatArrayOf(143f, 245f, 200f)
    private var pixels = IntArray(0)
    /** The last picture handed to the views (under [lock]); the bitmap it is put into is the main thread's own. */
    private var shown = IntArray(0); private var shownW = 0; private var shownH = 0; private var shownCell = 4f
    private var bitmap: Bitmap? = null
    private val soon = ArrayList<Soon>()
    private var t = 0f; private var owed = 0f; private var last = 0L; private var load = 0f
    private var swell = true
    private var palette: SkamTheme.Palette? = null
    private var cx1 = FloatArray(0); private var sx1 = FloatArray(0); private var cx2 = FloatArray(0); private var sx2 = FloatArray(0)
    private var cy1 = FloatArray(0); private var sy1 = FloatArray(0); private var cy2 = FloatArray(0); private var sy2 = FloatArray(0)

    /** The theme's own light on the water: the mark's colour. */
    fun markColor(p: SkamTheme.Palette): Int = if (p.gradient) p.accent else Color.parseColor("#8FF5C8")

    /** Main: a view showing the water came or went. */
    fun attach(view: WaterView) {
        synchronized(lock) { views.add(view) }
        start(view.context)
    }
    fun detach(view: WaterView) {
        synchronized(lock) { views.remove(view); if (views.isEmpty()) stopAt = SystemClock.uptimeMillis() + 600 }
    }

    /** A touch at a point of [view] (its pixels): it sinks in over a moment ([ease] steps) and becomes a ring. */
    fun drop(view: WaterView, x: Float, y: Float, strength: Float = 1f, radius: Float = 2.6f, ease: Int = EASE) {
        val at = view.toSurface(x, y) ?: return
        post { soon.add(Soon(at.first / cell + M, at.second / cell + M, radius * per, strength / ease, ease)) }
    }
    /** A finger drawn through the water: one unbroken furrow with raised banks that closes into a wake. */
    fun stroke(view: WaterView, x0: Float, y0: Float, x1: Float, y1: Float, strength: Float) {
        val p = view.toSurface(x0, y0) ?: return; val q = view.toSurface(x1, y1) ?: return
        post {
            val ax = p.first / cell + M; val ay = p.second / cell + M; val bx = q.first / cell + M; val by = q.second / cell + M
            val len = hypot(bx - ax, by - ay); if (len < 0.01f) return@post
            val r = 2.5f * per; val steps = max(1, ceil(len / 0.6f).toInt()); val amp = strength * (len / steps) / r
            for (k in 1..steps) { val u = k.toFloat() / steps; poke(ax + (bx - ax) * u, ay + (by - ay) * u, amp, r) }
        }
    }

    private fun post(run: () -> Unit) { worker?.post { if (vw > 0) run() } }

    private fun start(context: Context) {
        synchronized(lock) {
            if (thread == null) {
                val t = HandlerThread("skam-water", android.os.Process.THREAD_PRIORITY_DISPLAY).also { it.start() }
                thread = t; worker = Handler(t.looper)
            }
        }
        val p = SkamTheme.current(context)
        val d = context.resources.displayMetrics.density
        val motion = com.skammessenger.chats.Motion.enabled()
        worker?.post {
            if (palette?.id != p.id) { palette = p; light = rgb(markColor(p)); if (vw > 0) paint() }
            density = d; swell = motion
            stopAt = 0L
            if (!running) { running = true; last = 0L; Choreographer.getInstance().postFrameCallback(frameCallback) }
        }
    }
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val now = SystemClock.uptimeMillis()
            val list = synchronized(lock) { views.toList() }
            if (list.isEmpty() && stopAt != 0L && now >= stopAt) { running = false; return }
            Choreographer.getInstance().postFrameCallback(this)
            val target = list.firstOrNull { it.width > 0 && it.height > 0 } ?: return
            // At most 60 pictures a second: a 120 Hz screen gets the same water at half the work.
            if (last != 0L && now - last < 15) return
            val dt = if (last == 0L) 1f / 60f else min(0.05f, (now - last) / 1000f); last = now
            if (target.surfaceWidth != widthPx || target.surfaceHeight != heightPx) size(target.surfaceWidth, target.surfaceHeight)
            if (vw == 0) return
            val t0 = SystemClock.elapsedRealtimeNanos()
            frame(dt)
            load += ((SystemClock.elapsedRealtimeNanos() - t0) / 1e6f - load) * 0.08f
            moonFrame(dt)
            // A slow phone gets a coarser grid (as the mock-up does at 7 ms a frame).
            if (load > 7f && n > 80) { n = if (n > 100) 100 else 80; load = 3f; size(widthPx, heightPx) }
            for (v in list) v.postInvalidateOnAnimation()
        }
    }

    private fun rgb(c: Int) = floatArrayOf(Color.red(c).toFloat(), Color.green(c).toFloat(), Color.blue(c).toFloat())
    private fun mix(x: Float, y: Float, k: Float) = x + (y - x) * k

    private fun size(width: Int, height: Int) {
        widthPx = width; heightPx = height
        if (width <= 0 || height <= 0) { vw = 0; return }
        cell = width.toFloat() / n; vw = n; vh = ceil(height / cell).toInt(); w = vw + 2 * M; h = vh + 2 * M
        a = FloatArray(w * h); b = FloatArray(w * h); keep = FloatArray(w * h); soon.clear()
        val cellDp = cell / density
        val c = min(0.62f, SPEED_DP / cellDp * STEP); val still = 0.4f * c; c2 = c * c; per = REF_DP / cellDp
        for (y in 0 until h) for (x in 0 until w) {
            val e = min(min(x, y), min(w - 1 - x, h - 1 - y)); val k = if (e >= M) 0f else (M - e).toFloat() / M
            keep[y * w + x] = 1 - DRAG - still * k * k * k
        }
        pixels = IntArray(vw * vh)
        cx1 = FloatArray(vw); sx1 = FloatArray(vw); cx2 = FloatArray(vw); sx2 = FloatArray(vw)
        cy1 = FloatArray(vh); sy1 = FloatArray(vh); cy2 = FloatArray(vh); sy2 = FloatArray(vh)
        paint()
    }
    /** The ground under the water: the theme's own gradient, its two glows and a breath of the mark's light. */
    private fun paint() {
        val p = palette ?: return
        val top = rgb(p.top); val mid = rgb(p.mid); val ground = rgb(p.ground); val g1 = rgb(p.glow); val g2 = rgb(p.glow2)
        bed = FloatArray(vw * vh * 3)
        for (y in 0 until vh) for (x in 0 until vw) {
            val v = y.toFloat() / vh; val k = if (v < 0.45f) v / 0.45f else (v - 0.45f) / 0.55f
            val ca = if (v < 0.45f) top else mid; val cb = if (v < 0.45f) mid else ground
            val l1 = max(0f, 1 - hypot(x.toFloat() / vw, y.toFloat() / vh * 1.5f) / 0.95f).let { it * it } * 0.05f
            val l2 = max(0f, 1 - hypot(1 - x.toFloat() / vw, (1 - y.toFloat() / vh) * 1.5f) / 0.85f).let { it * it } * 0.032f
            val o = (y * vw + x) * 3
            for (c in 0..2) bed[o + c] = mix(ca[c], cb[c], k) + g1[c] * l1 + g2[c] * l2 + light[c] * 0.012f
        }
    }
    private fun poke(cx: Float, cy: Float, amp: Float, r: Float) {
        val big = ceil(r * 3); val r2 = r * r
        val j0 = max(1, floor(cy - big).toInt()); val j1 = min(h - 2, ceil(cy + big).toInt())
        val i0 = max(1, floor(cx - big).toInt()); val i1 = min(w - 2, ceil(cx + big).toInt())
        for (j in j0..j1) for (i in i0..i1) {
            val q = ((i - cx) * (i - cx) + (j - cy) * (j - cy)) / r2
            a[j * w + i] -= amp * exp(-q) * (1 - q)
        }
    }
    private fun frame(dt: Float) {
        t += dt
        owed = min(owed + dt, 9 * STEP)
        while (owed >= STEP) {
            owed -= STEP
            var k = soon.size - 1
            while (k >= 0) { val s = soon[k]; poke(s.cx, s.cy, s.amp, s.r); if (--s.n <= 0) soon.removeAt(k); k-- }
            val aa = a; val bb = b; val kk = keep; val cc = c2
            for (y in 1 until h - 1) {
                var i = y * w + 1
                for (x in 1 until w - 1) {
                    val v = aa[i]
                    bb[i] = (v + (v - bb[i]) * kk[i] + (aa[i - 1] + aa[i + 1] + aa[i - w] + aa[i + w] - 4 * v) * cc) * REST
                    i++
                }
            }
            a = bb; b = aa
        }
        val k0 = if (swell) 1f else 0f
        for (x in 0 until vw) { val p1 = x * 0.06f + t * 0.34f; val p2 = -x * 0.036f + t * 0.25f + 1.3f
            cx1[x] = cos(p1); sx1[x] = sin(p1); cx2[x] = cos(p2); sx2[x] = sin(p2) }
        for (y in 0 until vh) { val p1 = y * 0.04f; val p2 = y * 0.068f
            cy1[y] = cos(p1); sy1[y] = sin(p1); cy2[y] = cos(p2); sy2[y] = sin(p2) }
        val aa = a; val lr = light[0]; val lg = light[1]; val lb = light[2]; val w2 = w * 2; val w3 = w * 3
        for (y in 0 until vh) {
            val qy1 = cy1[y]; val ry1 = sy1[y]; val qy2 = cy2[y]; val ry2 = sy2[y]
            var i = (y + M) * w + M; var p = y * vw; var o = y * vw * 3
            for (x in 0 until vw) {
                val s1 = (cx1[x] * qy1 - sx1[x] * ry1) * k0; val s2 = (cx2[x] * qy2 - sx2[x] * ry2) * k0
                val sx = ((aa[i + 1] - aa[i - 1]) * 0.4f + (aa[i + 2] - aa[i - 2]) * 0.3f + (aa[i + 3] - aa[i - 3]) * 0.12f) * per + 0.03f * s1 - 0.016f * s2
                val sy = ((aa[i + w] - aa[i - w]) * 0.4f + (aa[i + w2] - aa[i - w2]) * 0.3f + (aa[i + w3] - aa[i - w3]) * 0.12f) * per + 0.02f * s1 + 0.031f * s2
                val lit = -(sx + sy); val m2 = sx * sx + sy * sy
                val add = (if (lit > 0) lit * 0.62f / (1 + lit * 2.2f) else lit * 0.1f) + m2 * 0.6f / (1 + m2 * 9)
                val r = (bed[o] + lr * add).toInt().coerceIn(0, 255); val g = (bed[o + 1] + lg * add).toInt().coerceIn(0, 255)
                val bl = (bed[o + 2] + lb * add).toInt().coerceIn(0, 255)
                pixels[p] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
                i++; p++; o += 3
            }
        }
        synchronized(lock) {
            if (shown.size != pixels.size) shown = IntArray(pixels.size)
            System.arraycopy(pixels, 0, shown, 0, pixels.size); shownW = vw; shownH = vh; shownCell = cell
        }
    }

    // ---- the mark in the water ----
    /** The welcome's mark is not laid over the water, it is seen in it. Each
     * point of it is looked for where the surface there throws the eye: aside by as much as the water is tilted (more along
     * the screen than across). A ring passing under the mark bends it, a touch tears it to glints, and the more the water
     * under it is shaken the less of it is left - it comes back as the water stills, and still water shows the drawn mark
     * itself ([EntryMarkView]). As the welcome first opens the letter appears square by square and, once whole, sends ONE
     * wide, slow, round wave from its middle. The mock-up's own
     * Moon, worked out here on the water's thread. */
    class MarkLife { val born = SystemClock.uptimeMillis(); @Volatile var sent = false }
    /** Where the mark stands in [view]'s pixels: its 78 x 110 box at [mx], [my], [k] pixels a unit. */
    class MoonPlace(val owner: Any, val view: WaterView, val mx: Float, val my: Float, val k: Float, val life: MarkLife)
    private var moonAt: MoonPlace? = null
    private var mScd = 1.5f; private var mBuf = 1f; private var mLeft = 0f; private var mTop = 0f; private var mBw = 0; private var mBh = 0
    private var mSrc = IntArray(0); private var mPx = IntArray(0); private var mOut = IntArray(0)
    private var mStamp: Bitmap? = null; private var mCanvas: Canvas? = null
    private val mPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val mRect = RectF()
    private var mTx = FloatArray(0); private var mTy = FloatArray(0)
    private var mWhole = false; private var mOwn = 0f; private var mLevel = 0f; private var mCalm: Boolean? = null
    // Handed to the views (under [lock]).
    private var moonShown = IntArray(0); private var moonW = 0; private var moonH = 0; private var moonView: WaterView? = null
    private val moonDst = RectF(); private var moonBitmap: Bitmap? = null
    private var calm = false; private var calmSince = 0L

    /** Main: the mark of [owner] stands at [place] (null: it is gone). */
    fun moon(owner: Any, place: MoonPlace?) {
        worker?.post {
            if (place == null) { if (moonAt?.owner === owner) { moonAt = null; synchronized(lock) { moonW = 0; moonView = null; calm = false } } }
            else { moonAt = place; mBw = 0 }
        }
    }
    /** Main: how much of the drawn mark shows now - none while the water under it is stirred, coming up as it stills. */
    fun markShown(): Float = synchronized(lock) { if (!calm) 0f else min(1f, (SystemClock.uptimeMillis() - calmSince) / 180f) }

    private fun placeMoon(m: MoonPlace) {
        mScd = min(1.5f, density); mBuf = mScd / density
        val pad = PAD_DP * density; mLeft = Math.round(m.mx - pad).toFloat(); mTop = Math.round(m.my - pad).toFloat()
        val bw = Math.round((78 * m.k + 2 * pad) * mBuf); val bh = Math.round((110 * m.k + 2 * pad) * mBuf)
        if (bw <= 0 || bh <= 0) return
        if (bw != mBw || bh != mBh || mStamp == null) {
            mStamp?.recycle(); val bm = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            mStamp = bm; mCanvas = Canvas(bm); mSrc = IntArray(bw * bh); mPx = IntArray(bw * bh); mOut = IntArray(bw * bh)
        }
        mBw = bw; mBh = bh; mWhole = false; mCalm = null
    }
    /** The mark as it stands [t] seconds after it began to appear (square by square, in the order the letter is written). */
    private fun stamp(m: MoonPlace, t: Float) {
        val bm = mStamp ?: return; val c = mCanvas ?: return; bm.eraseColor(0)
        val ox = (m.mx - mLeft) * mBuf; val oy = (m.my - mTop) * mBuf; val u = m.k * mBuf
        // The beat: the whole mark swells for a moment as it sends its wave.
        val b = ((t - WAVE + 0.06f) / 0.34f).coerceIn(0f, 1f); val beat = sin(Math.PI.toFloat() * b) * 0.075f
        for ((n, cr) in EntryMarkView.MARK.withIndex()) {
            val q = ((t - 0.38f - n * 0.055f) / 0.5f).coerceIn(0f, 1f); if (q <= 0f) continue
            val e = q - 1; val s = (1 + 2.7f * e * e * e + 1.7f * e * e) * (1 + beat); val half = 7 * u * s
            val cx = ox + ((cr.first - 1) * 16 + 7) * u; val cy = oy + (cr.second * 16 + 7) * u
            mPaint.alpha = (min(1f, q * 4) * 255).toInt()
            mRect.set(cx - half, cy - half, cx + half, cy + half); c.drawRoundRect(mRect, 3.5f * u * s, 3.5f * u * s, mPaint)
        }
        bm.getPixels(mPx, 0, mBw, 0, 0, mBw, mBh)
        for (i in mSrc.indices) mSrc[i] = mPx[i] ushr 24
    }
    /** The surface's tilt at the grid's points from ([gx], [gy]), [nw] by [nh] of them; the steepest there (squared). */
    private fun tilt(gx: Int, gy: Int, nw: Int, nh: Int): Float {
        var steep = 0f; val aa = a
        for (y in 0 until nh) { val yy = (gy + y).coerceIn(0, vh - 1)
            for (x in 0 until nw) { val i = (yy + M) * w + (gx + x).coerceIn(0, vw - 1) + M; val k = y * nw + x
                val sx = ((aa[i + 1] - aa[i - 1]) * 0.5f + (aa[i + 2] - aa[i - 2]) * 0.25f) * per
                val sy = ((aa[i + w] - aa[i - w]) * 0.5f + (aa[i + 2 * w] - aa[i - 2 * w]) * 0.25f) * per
                mTx[k] = sx; mTy[k] = sy; val e = sx * sx + sy * sy; if (e > steep) steep = e } }
        return steep
    }
    private fun setCalm(still: Boolean) {
        if (mCalm == still) return
        mCalm = still; synchronized(lock) { calm = still; calmSince = SystemClock.uptimeMillis() }
    }
    private fun smooth(lo: Float, hi: Float, v: Float): Float { val q = ((v - lo) / (hi - lo)).coerceIn(0f, 1f); return q * q * (3 - 2 * q) }
    private fun moonFrame(dt: Float) {
        val m = moonAt ?: return
        if (vw == 0) return
        if (mBw == 0) placeMoon(m)
        if (mBw == 0) return
        val t = (SystemClock.uptimeMillis() - m.life.born) / 1000f; val intro = t < INTRO
        if (intro) stamp(m, t) else if (!mWhole) { stamp(m, 99f); mWhole = true }
        // Only as the welcome first opens: not when it is come back to, nor if it was left before the letter was done.
        if (!m.life.sent && t >= WAVE) { m.life.sent = true
            if (t < WAVE + 0.5f) { mOwn = 1f; soon.add(Soon((m.mx + 39 * m.k) / cell + M, (m.my + 55 * m.k) / cell + M, WIDE * per, PUSH / SLOW, SLOW)) } }
        val gx = floor(mLeft / cell).toInt() - 1; val gy = floor(mTop / cell).toInt() - 1
        val nw = ceil(mBw / mBuf / cell).toInt() + 4; val nh = ceil(mBh / mBuf / cell).toInt() + 4; val n = nw * nh
        if (mTx.size < n) { mTx = FloatArray(n); mTy = FloatArray(n) }
        val steep = tilt(gx, gy, nw, nh)
        var sum = 0f; for (i in 0 until n) sum += mTx[i] * mTx[i] + mTy[i] * mTy[i]
        // How shaken the water under the mark is: up at once, down as it stills.
        val mean = sum / n; mLevel = if (mean > mLevel) mean else mLevel + (mean - mLevel) * min(1f, dt * 3.2f)
        // Its own wave starts right under it: while that wave is under the letter the letter only shivers (it sends it).
        if (mOwn > 0) { mLevel = mean; if (t > WAVE + 0.3f && (mean < 0.001f || t > WAVE + 1.1f)) mOwn = max(0f, mOwn - dt * 2.5f) }
        val give = 1 - mOwn; val gone = smooth(0.0008f, 0.009f, mLevel) * give; val hard = 26 * give
        if (!intro && gone < 0.004f && sqrt(steep) * KY < 0.4f) { setCalm(true); return }
        setCalm(false)
        val inv = 1f / (mBuf * cell); val fx0 = mLeft / cell - gx; val fy0 = mTop / cell - gy; val keepA = 1 - gone
        val kx = KX * mScd * (0.012f + 0.988f * give); val ky = KY * mScd * (0.012f + 0.988f * give)
        val xmax = mBw - 1.001f; val ymax = mBh - 1.001f; val bw = mBw
        val rgb = ((light[0].toInt() and 255) shl 16) or ((light[1].toInt() and 255) shl 8) or (light[2].toInt() and 255)
        val tx = mTx; val ty = mTy; val src = mSrc; val out = mOut
        for (py in 0 until mBh) {
            val v = fy0 + py * inv; val vy = v.toInt(); val fv = v - vy; val r0 = vy * nw; val r1 = r0 + nw; var o = py * bw
            for (px in 0 until bw) {
                val uu = fx0 + px * inv; val ux = uu.toInt(); val fu = uu - ux; val i0 = r0 + ux; val i1 = r1 + ux
                val sx = (tx[i0] + (tx[i0 + 1] - tx[i0]) * fu) * (1 - fv) + (tx[i1] + (tx[i1 + 1] - tx[i1]) * fu) * fv
                val sy = (ty[i0] + (ty[i0 + 1] - ty[i0]) * fu) * (1 - fv) + (ty[i1] + (ty[i1 + 1] - ty[i1]) * fu) * fv
                val x = px + sx * kx; val y = py + sy * ky
                if (x < 0 || y < 0 || x > xmax || y > ymax) { out[o++] = 0; continue }
                val xi = x.toInt(); val yi = y.toInt(); val fx = x - xi; val fy = y - yi; val j = yi * bw + xi
                val cov = (src[j] + (src[j + 1] - src[j]) * fx) * (1 - fy) + (src[j + bw] + (src[j + bw + 1] - src[j + bw]) * fx) * fy
                // Where the water is steepest the light is thrown widest: least is left there.
                val al = (cov * keepA / (1 + (sx * sx + sy * sy) * hard)).toInt().coerceIn(0, 255)
                out[o++] = (al shl 24) or rgb
            }
        }
        synchronized(lock) {
            if (moonShown.size != out.size) moonShown = IntArray(out.size)
            System.arraycopy(out, 0, moonShown, 0, out.size); moonW = mBw; moonH = mBh; moonView = m.view
            moonDst.set(mLeft, mTop, mLeft + mBw / mBuf, mTop + mBh / mBuf)
        }
    }
    /** Main: the mark in the water over [view]'s water - while it is stirred, and a moment after it stills (the drawn mark
     * comes up over it meanwhile). */
    internal fun drawMoon(view: WaterView, canvas: Canvas, paint: Paint) {
        synchronized(lock) {
            if (moonView !== view || moonW == 0 || moonShown.size != moonW * moonH) return
            if (calm && SystemClock.uptimeMillis() - calmSince > 200) return
            val bm = moonBitmap?.takeIf { it.width == moonW && it.height == moonH }
                ?: Bitmap.createBitmap(moonW, moonH, Bitmap.Config.ARGB_8888).also { moonBitmap?.recycle(); moonBitmap = it }
            bm.setPixels(moonShown, 0, moonW, 0, 0, moonW, moonH)
            canvas.drawBitmap(bm, null, moonDst, paint)
        }
    }

    /** Main: the latest picture drawn over [dst]. */
    internal fun draw(canvas: Canvas, dst: Rect, paint: Paint): Boolean {
        synchronized(lock) {
            if (shownW == 0 || shown.size != shownW * shownH) return false
            val bm = bitmap?.takeIf { it.width == shownW && it.height == shownH }
                ?: Bitmap.createBitmap(shownW, shownH, Bitmap.Config.ARGB_8888).also { bitmap = it }
            bm.setPixels(shown, 0, shownW, 0, 0, shownW, shownH)
            canvas.drawBitmap(bm, Rect(0, 0, shownW, shownH),
                Rect(dst.left, dst.top, dst.left + (shownW * shownCell).toInt(), dst.top + (shownH * shownCell).toInt()), paint)
            return true
        }
    }
}

/** The entry's water behind a screen's content. It fills its parent; a finger on the screen moves it ([feed]). */
internal class WaterView(context: Context) : View(context) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val dst = Rect()
    private val palette = SkamTheme.current(context)
    private var down = false
    private var lx = 0f; private var ly = 0f; private var lt = 0L; private var has = false
    val surfaceWidth get() = width
    val surfaceHeight get() = height
    /** The welcome mark's life on this water (EntryWater.MarkLife): it appears and sends its wave once per window. */
    var markLife: EntryWater.MarkLife? = null
    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; setBackgroundColor(palette.ground) }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); EntryWater.attach(this) }
    override fun onDetachedFromWindow() { EntryWater.detach(this); super.onDetachedFromWindow() }
    /** The point of this view in the surface's own pixels (the surface is as large as this view). */
    fun toSurface(x: Float, y: Float): Pair<Float, Float>? = if (width == 0) null else x to y
    override fun onDraw(canvas: Canvas) {
        dst.set(0, 0, width, height)
        if (!EntryWater.draw(canvas, dst, paint)) canvas.drawColor(palette.ground)
        EntryWater.drawMoon(this, canvas, paint)
    }
    /** A touch on the screen above it ([x], [y] in this view's pixels): a tap is one ring, a finger drawn across a line. */
    fun feed(action: Int, x: Float, y: Float, time: Long) {
        val d = resources.displayMetrics.density
        when (action) {
            android.view.MotionEvent.ACTION_DOWN -> { down = true; has = true; lx = x; ly = y; lt = time; EntryWater.drop(this, x, y, 2.7f, 2.6f) }
            android.view.MotionEvent.ACTION_MOVE -> if (down && has) {
                val dist = hypot(x - lx, y - ly) / d; val speed = dist / max(0.004f, (time - lt) / 1000f)
                if (dist < 90) EntryWater.stroke(this, lx, ly, x, y, 0.46f * 260 / (260 + speed))
                lx = x; ly = y; lt = time
            }
            else -> { down = false; has = false }
        }
    }
    /** Something lands at [x], [y] (this view's pixels): a ring of its own. */
    fun drop(x: Float, y: Float, strength: Float, radius: Float) = EntryWater.drop(this, x, y, strength, radius)
}
