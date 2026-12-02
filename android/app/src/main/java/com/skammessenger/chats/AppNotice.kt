package com.skammessenger.chats

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference

/** SKAM's own short notice instead of Android's toast - a pill in the theme's colours at the
 * bottom of the app's own screen, gone after a moment, never over other apps. With no screen of SKAM's in front nothing is
 * shown. Any thread. */
internal object AppNotice {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var resumed: WeakReference<Activity>? = null
    @Volatile private var watching = false
    private var shown: WeakReference<View>? = null
    /** A full-screen window over the app's own (the photo viewer, 2026-11-19: «Сохранено в галерею» stood under it, unseen):
     * notices go onto it while it is up. Main thread. */
    private var over: WeakReference<android.view.Window>? = null
    fun overWindow(window: android.view.Window) { over = WeakReference(window) }
    fun leftWindow(window: android.view.Window) { if (over?.get() === window) over = null }

    /** The app's screens in front, followed from here on (the plugin's load). */
    fun watch(app: Application) {
        if (watching) return
        watching = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) { resumed = WeakReference(a) }
            override fun onActivityPaused(a: Activity) { if (resumed?.get() === a) resumed = null }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) { if (resumed?.get() === a) resumed = null }
        })
    }
    private fun activityOf(c: Context?): Activity? {
        var x = c
        while (x != null) { if (x is Activity) return x; x = (x as? ContextWrapper)?.baseContext }
        return null
    }
    fun show(context: Context, text: Int, long: Boolean = false) = show(context, context.getString(text), long)
    fun show(context: Context, text: CharSequence?, long: Boolean = false) {
        val words = text?.toString()?.trim().orEmpty()
        if (words.isEmpty()) return
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { show(context, words, long) }; return }
        val a = activityOf(context)?.takeIf { !it.isFinishing && !it.isDestroyed } ?: resumed?.get()?.takeIf { !it.isFinishing } ?: return
        runCatching { put(a, words, if (long) 3200L else 2200L) }
    }
    private fun put(a: Activity, words: String, ms: Long) {
        val decor = (over?.get()?.decorView as? ViewGroup)?.takeIf { it.isAttachedToWindow } ?: a.window?.decorView as? ViewGroup ?: return
        shown?.get()?.let { old -> (old.parent as? ViewGroup)?.removeView(old) }
        val d = a.resources.displayMetrics.density
        fun dp(v: Float) = (v * d).toInt()
        val theme = SkamTheme.current(a)
        val pill = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(22f).toFloat(); setColor(theme.surface2); setStroke(maxOf(1, dp(1f)), theme.line) }
            setPadding(dp(12f), dp(10f), dp(18f), dp(10f)); elevation = dp(12f).toFloat()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES; contentDescription = words
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            addView(ImageView(a).apply { setImageResource(com.skammessenger.R.drawable.skam_launch_mark)
                if (theme.gradient) imageTintList = android.content.res.ColorStateList.valueOf(theme.accent) },
                LinearLayout.LayoutParams(dp(20f), dp(20f)).apply { rightMargin = dp(10f) })
            addView(TextView(a).apply { text = words; setTextColor(theme.ink); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f); maxLines = 3
                runCatching { typeface = com.skammessenger.wallet.AppFonts.get(a, com.skammessenger.R.font.tone_golos_medium) } })
        }
        val holder = FrameLayout(a).apply { isClickable = false; isFocusable = false; translationZ = 1000f
            addView(pill, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(110f); leftMargin = dp(24f); rightMargin = dp(24f) }) }
        decor.addView(holder, ViewGroup.LayoutParams(-1, -1))
        shown = WeakReference(holder)
        val motion = Motion.enabled()
        if (motion) { pill.alpha = 0f; pill.translationY = dp(12f).toFloat(); pill.animate().alpha(1f).translationY(0f).setDuration(200).start() }
        holder.postDelayed({
            val gone = { (holder.parent as? ViewGroup)?.removeView(holder) }
            if (motion && holder.isAttachedToWindow) pill.animate().alpha(0f).translationY(dp(8f).toFloat()).setDuration(220).withEndAction { gone() }.start() else gone()
        }, ms)
    }
}
