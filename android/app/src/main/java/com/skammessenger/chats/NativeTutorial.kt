package com.skammessenger.chats

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import com.skammessenger.R
import com.skammessenger.history.EntryDoneScreen
import com.skammessenger.history.EntryLook
import com.skammessenger.history.EntryPicView
import com.skammessenger.history.EntrySegments
import com.skammessenger.history.EntryStage
import com.skammessenger.history.NativeSecureWindow
import java.io.Closeable
import kotlin.math.abs

/**
 * 2026-11-07 (a short tutorial right after a new account), redrawn 2026-11-10 to the entry: three pages over
 * the water - «Приватный» (a message sealed, carried as cipher and opened), «Автономный» (two phones with no internet between
 * them) and «Только ваш» (the key and the phrase). «Далее» or a swipe goes on; on the last page «Записать фразу» goes to the
 * recovery phrase. «Пропустить» on the first two goes to the last; on the last it passes the phrase and the tutorial ends on
 * «Добро пожаловать!». Back steps back. Main thread.
 * With [show]'s protect (an account without a code) both ways off the last page
 * lead to «Защитите вход» first - «Задать ПИН-код», «ПИН-код и отпечаток» (only with a strong fingerprint enrolled) or
 * «Позже», which ends on «Добро пожаловать!»; Back returns to the last page.
 */
internal object NativeTutorial {
    /** Shows the pages; [done] once when they are left: phrase true - on to the phrase, false - skipped past it (or the screen
     * gone); pin - the code chosen at «Защитите вход»: 0 none, 1 the PIN, 2 the PIN and the fingerprint. */
    fun show(activity: Activity, protect: Boolean = false, done: (phrase: Boolean, pin: Int) -> Unit) {
        var ended = false
        val finish = { phrase: Boolean, pin: Int -> if (!ended) { ended = true; done(phrase, pin) } }
        val owner = activity as? ComponentActivity
        if (activity.isFinishing || owner == null) { finish(false, 0); return }
        val look = EntryLook(activity)
        val stage = EntryStage(activity, look)
        var shown: Closeable? = null
        val leave = { phrase: Boolean, pin: Int -> runCatching { shown?.close() }; finish(phrase, pin) }
        var page = 0
        val segs = EntrySegments(activity, look, 3)
        val skip = look.skip(activity.getString(R.string.entry2_skip)) { }
        val next = look.primary(activity.getString(R.string.entry2_next)) { }
        val pages = FrameLayout(activity)
        val demo = E2eDemo(activity, look)
        val made = listOf(
            pageOf(activity, look, demo, R.string.entry2_tut1_t, R.string.entry2_tut1_x),
            pageOf(activity, look, EntryPicView(activity, look, "near"), R.string.entry2_tut2_t, R.string.entry2_tut2_x),
            pageOf(activity, look, EntryPicView(activity, look, "key"), R.string.entry2_tut3_t, R.string.entry2_tut3_x))
        fun set(i: Int, forward: Boolean) {
            val old = made[page]; page = i.coerceIn(0, made.lastIndex); val now = made[page]
            segs.at = page
            next.text = activity.getString(if (page == made.lastIndex) R.string.entry2_write else R.string.entry2_next)
            if (old !== now) {
                if (Motion.enabled()) {
                    old.animate().alpha(0f).translationX(look.dp(if (forward) -34f else 34f)).setDuration(280).withEndAction { old.visibility = View.INVISIBLE }.start()
                    now.visibility = View.VISIBLE; now.alpha = 0f; now.translationX = look.dp(if (forward) 34f else -34f)
                    now.animate().alpha(1f).translationX(0f).setStartDelay(50).setDuration(500).setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
                } else { old.visibility = View.INVISIBLE; now.visibility = View.VISIBLE; now.alpha = 1f }
            }
            demo.running = page == 0
        }
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val bar = FrameLayout(activity).apply {
            addView(segs, FrameLayout.LayoutParams(-1, look.dp(12), Gravity.CENTER_VERTICAL).apply { rightMargin = look.dp(110) })
            addView(skip, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))
        }
        root.addView(bar, LinearLayout.LayoutParams(-1, look.dp(44)))
        made.forEachIndexed { i, v -> v.visibility = if (i == 0) View.VISIBLE else View.INVISIBLE; pages.addView(v, FrameLayout.LayoutParams(-1, -1)) }
        root.addView(pages, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(next, LinearLayout.LayoutParams(-1, -2))
        // A swipe across the pages turns them, as the button does.
        var x0 = -1f
        pages.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x0 = e.x; true }
                MotionEvent.ACTION_UP -> { val dx = e.x - x0; x0 = -1f
                    if (dx < -look.dp(56f) && page < made.lastIndex) set(page + 1, true) else if (dx > look.dp(56f) && page > 0) set(page - 1, false); true }
                else -> x0 >= 0
            }
        }
        val goDone = {
            demo.running = false
            stage.show(EntryDoneScreen.page(owner, look, stage, back = false) { leave(false, 0) })
        }
        var pinPage: View? = null
        val offer = { phrase: Boolean ->
            demo.running = false
            val offered = protectPage(activity, look, fingerReady(activity), { pin -> leave(phrase, pin) }) { pinPage = null; goDone() }
            pinPage = offered; stage.show(offered)
        }
        next.setOnClickListener { if (page < made.lastIndex) set(page + 1, true) else if (protect) offer(true) else { demo.running = false; leave(true, 0) } }
        skip.setOnClickListener { if (page < made.lastIndex) set(made.lastIndex, true) else if (protect) offer(false) else goDone() }
        stage.show(root)
        set(0, true); segs.at = 0
        // Back: the page before; on the first page the tutorial is left past the phrase, as «Пропустить» twice. The window's
        // back has closed it, so it is shown again at once with the same pages.
        fun mount(animations: Int) {
            shown = runCatching { NativeSecureWindow.of(owner, animations).show(stage) {
                if (ended) return@show
                if (stage.page === root) {
                    (stage.parent as? android.view.ViewGroup)?.removeView(stage); mount(0)
                    // Review 2026-11-24: the first page's Back leaves past the phrase - to «Защитите вход» first, as «Пропустить».
                    if (page > 0) set(page - 1, false) else if (protect) offer(false) else goDone()
                } else if (pinPage != null && stage.page === pinPage) {
                    (stage.parent as? android.view.ViewGroup)?.removeView(stage); mount(0)
                    pinPage = null; stage.show(root, false); demo.running = page == 0
                } else leave(false, 0)
            } }.getOrNull()
        }
        mount(R.style.SkamScreenWindow)
        if (shown == null) finish(false, 0)
    }
    /** «Защитите вход»: the lock over the water, why a code, and the ways on - [choose] 1 the PIN, 2 the PIN and the
     * fingerprint ([finger]: one is enrolled); [later] for «Позже». */
    private fun protectPage(activity: Activity, look: EntryLook, finger: Boolean, choose: (Int) -> Unit, later: () -> Unit): View =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(look.top(null, look.skip(activity.getString(R.string.entry2_pin_later)) { later() }, showMark = false), LinearLayout.LayoutParams(-1, look.dp(44)))
            addView(pageOf(activity, look, EntryPicView(activity, look, "lock"), R.string.entry2_pin_t, R.string.entry2_pin_x),
                LinearLayout.LayoutParams(-1, 0, 1f))
            addView(look.primary(activity.getString(R.string.entry2_pin_go)) { choose(1) }, LinearLayout.LayoutParams(-1, -2))
            if (finger) addView(look.link(activity.getString(R.string.entry2_pin_finger)) { choose(2) }, LinearLayout.LayoutParams(-1, -2))
        }
    /** A strong fingerprint the system prompt can ask (the PIN's fingerprint needs one; API 30, as its prompt). */
    private fun fingerReady(activity: Activity): Boolean = android.os.Build.VERSION.SDK_INT >= 30 && runCatching {
        val manager = activity.getSystemService(android.hardware.biometrics.BiometricManager::class.java)
        manager?.canAuthenticate(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
            android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS
    }.getOrDefault(false)
    private fun pageOf(activity: Activity, look: EntryLook, pic: View, title: Int, text: Int): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        val wide = pic is EntryPicView && pic.kind == "near"
        addView(pic, LinearLayout.LayoutParams(if (pic is E2eDemo) -1 else look.dp(if (wide) 198 else 168), if (pic is E2eDemo) -2 else look.dp(if (wide) 198 else 168)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        addView(look.title(activity.getString(title), 30f, center = true), LinearLayout.LayoutParams(-1, -2).apply { topMargin = look.dp(26) })
        addView(look.sub(activity.getString(text), center = true, size = 16.5f), LinearLayout.LayoutParams(-1, -2).apply { topMargin = look.dp(12) })
    }

    /** «Приватный»: a message typed on this phone, the cipher the server sees, and the same message opened on the other one. */
    @SuppressLint("ViewConstructor")
    private class E2eDemo(activity: Activity, private val look: EntryLook) : LinearLayout(activity) {
        private val mine = bubble(true); private val theirs = bubble(false)
        private val cipher = look.text("", 12.5f, look.mark).apply { typeface = android.graphics.Typeface.MONOSPACE; letterSpacing = 0.03f; maxLines = 1 }
        private val msgs = activity.resources.getStringArray(R.array.entry2_tut_msgs).toList().ifEmpty { listOf("…") }
        private val main = Handler(Looper.getMainLooper())
        private var since = SystemClock.uptimeMillis(); private var lastJunk = 0L; private var junkA = ""; private var junkB = ""
        var running = false; set(v) { if (v && !field) { since = SystemClock.uptimeMillis(); main.post(tick) }; field = v }
        init {
            orientation = VERTICAL; setPadding(look.dp(6), look.dp(8), look.dp(6), look.dp(8))
            addView(mine, LayoutParams(-2, -2).apply { gravity = Gravity.END })
            addView(LinearLayout(activity).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply { cornerRadius = look.dp(13f); setColor(Color.TRANSPARENT)
                    setStroke(look.dp(1f).toInt().coerceAtLeast(1), EntryLook.withAlpha(look.muted, 0.45f), look.dp(4f), look.dp(3f)) }
                setPadding(look.dp(11), look.dp(9), look.dp(14), look.dp(9))
                addView(ImageView(activity).apply { setImageDrawable(look.ui.icon("lock", look.muted)) }, LayoutParams(look.dp(18), look.dp(18)).apply { rightMargin = look.dp(10) })
                addView(cipher, LayoutParams(look.dp(118), -2).apply { rightMargin = look.dp(10) })
                addView(look.text(activity.getString(R.string.entry2_tut_server), 12.5f, look.muted))
            }, LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = look.dp(10); bottomMargin = look.dp(10) })
            addView(theirs, LayoutParams(-2, -2).apply { gravity = Gravity.START })
        }
        private fun bubble(me: Boolean): TextView = look.text(" ", 16f).apply {
            minHeight = look.dp(43); gravity = Gravity.CENTER_VERTICAL; setPadding(look.dp(15), look.dp(11), look.dp(15), look.dp(11)); maxLines = 1
            val r = look.dp(19f); val s = look.dp(6f)
            background = if (me) GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(EntryLook.mix(look.accent, Color.BLACK, 0.54f), EntryLook.mix(look.accentB, Color.BLACK, 0.66f))).apply { cornerRadii = floatArrayOf(r, r, r, r, s, s, r, r) }
            else GradientDrawable().apply { setColor(look.surface2); cornerRadii = floatArrayOf(r, r, r, r, r, r, s, s) }
        }
        private val abc = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghkmnpqrstuvwxyz23456789+/="
        private fun junk(n: Int) = buildString { repeat(n) { append(abc[(Math.random() * abc.length).toInt()]) } }
        private val tick = object : Runnable {
            override fun run() {
                if (!running || !isAttachedToWindow) return
                val now = SystemClock.uptimeMillis(); val el = (now - since) / 1000f
                val cyc = 5.4f; val t = (el - 0.5f).coerceAtLeast(0f); val ph = t % cyc; val msg = msgs[(t / cyc).toInt() % msgs.size]; val n = msg.length
                if (now - lastJunk > 70) { lastJunk = now; junkA = junk(15); junkB = junk(n) }
                val a = msg.take((ph / 0.7f).coerceIn(0f, 1f).times(n).toInt())
                val c = if (ph > 0.85f) junkA else ""
                val k = ((ph - 1.7f) / 0.8f).coerceIn(0f, 1f).times(n).toInt()
                val b = if (ph < 1.7f) "" else msg.take(k) + junkB.drop(k)
                mine.text = a.ifEmpty { " " }; cipher.text = c; theirs.text = b.ifEmpty { "…" }; theirs.alpha = if (ph < 1.7f) 0.4f else 1f
                main.postDelayed(this, if (Motion.enabled()) 40 else 400)
            }
        }
        override fun onDetachedFromWindow() { running = false; super.onDetachedFromWindow() }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); if (running) main.post(tick) }
    }
}
