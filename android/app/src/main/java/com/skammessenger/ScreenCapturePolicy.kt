package com.skammessenger

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.Window
import android.view.WindowManager

/** Screenshots and screen recording are allowed everywhere unless the user turns them off (Settings → Security);
 * a chat can be set apart from that. Only the windows that show a secret - a recovery phrase being shown or typed, a backup
 * string or its password, a private key - are always protected ([NativeSecureWindow] secret windows, the wallet's secret
 * pages, the page's sensitive state). The choice is kept under a new name ("protect"): an earlier build stored «not allowed»
 * by default, and that must not stay with the phones that ran it. */
object ScreenCapturePolicy {
    /** Native screens mounted over the page (the account code, its preparation, the erase; handoff 2026-10-08): while any hold
     * is open the window follows the app-wide choice only - a chat's own choice never applies to it. */
    private val holds=java.util.concurrent.atomic.AtomicInteger(0)
    /** A group whose managers forbade screenshots - its chat protects the window for every member, whatever
     * the app-wide or the chat's own choice ([force]); the last page settings come back when it goes. */
    private val forced=java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var lastSensitive=false
    @Volatile private var lastOverride:Boolean?=null
    private fun prefs(context:Context)=context.getSharedPreferences("screen-capture",0)
    fun allowed(context:Context)=!prefs(context).getBoolean("protect",false)
    fun setAllowed(context:Context,allow:Boolean){prefs(context).edit().putBoolean("protect",!allow).remove("allowed").apply()}
    fun shouldProtect(globalAllowed:Boolean,override:Boolean?,sensitive:Boolean)=sensitive||!(override?:globalAllowed)
    fun apply(activity:Activity,sensitive:Boolean=false,override:Boolean?=null){
        lastSensitive=sensitive;lastOverride=override
        if(forced.get()==0 && !shouldProtect(allowed(activity),if(holds.get()==0)override else null,sensitive))activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    /** Main: the window again as the last [apply] left it, at the activity's resume and pause (the page's ScreenCapture plugin
     * did it with its own copy; review 2026-11-13: an apply with no chat here cleared an open chat's «Запретить»). Pausing
     * with no way to keep the app out of the recents' pictures ([hideFromRecents] false, before Android 13) protects the
     * window, as before. The last choice itself is kept. */
    @JvmStatic fun reapply(activity:Activity,pausing:Boolean,recentsHidden:Boolean){
        val sensitive=lastSensitive;val override=lastOverride
        apply(activity,sensitive||(pausing && !recentsHidden),override)
        lastSensitive=sensitive;lastOverride=override
    }
    /** [activity]'s window as the user's choice asks: FLAG_SECURE whenever screenshots are turned off. */
    @JvmStatic fun asChosen(activity:Activity)=allowed(activity)||activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE!=0
    /** A dialog is a window of its own and never inherits the activity's FLAG_SECURE: [window] is protected exactly when the
     * activity's window is now (the app-wide choice, the chat's, a secret on the page). */
    @JvmStatic fun follow(context:Context,window:Window?){
        window ?: return
        var c:Context?=context
        while(c is ContextWrapper && c !is Activity)c=c.baseContext
        val protect=(c as? Activity)?.window?.let { it.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE!=0 } ?: !allowed(context)
        if(protect)window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    /** The app's last screen is kept out of the recent apps (as before, when the window was protected at every pause) without
     * protecting the window itself, so a recording goes on undisturbed; before Android 13 only a pause's FLAG_SECURE can. */
    fun hideFromRecents(activity:Activity):Boolean{
        if(Build.VERSION.SDK_INT<33)return false
        runCatching{activity.setRecentsScreenshotEnabled(false)};return true
    }
    /** Main thread. While the returned hold is open (idempotent) [activity]'s window follows the app-wide choice only (a
     * chat's choice never lifts it); the page's next settings apply in full after the last hold closes. */
    @JvmStatic fun hold(activity:Activity):java.io.Closeable{
        check(android.os.Looper.myLooper()==android.os.Looper.getMainLooper())
        holds.incrementAndGet()
        if(!allowed(activity))activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val open=java.util.concurrent.atomic.AtomicBoolean(true)
        return java.io.Closeable{if(open.compareAndSet(true,false))holds.decrementAndGet()}
    }
    internal fun held():Boolean=holds.get()>0
    /** Main thread. While the returned hold is open (idempotent) [activity]'s window is protected, nothing lifts it. */
    @JvmStatic fun force(activity:Activity):java.io.Closeable{
        check(android.os.Looper.myLooper()==android.os.Looper.getMainLooper())
        forced.incrementAndGet();activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val open=java.util.concurrent.atomic.AtomicBoolean(true)
        return java.io.Closeable{if(open.compareAndSet(true,false)){forced.decrementAndGet()
            activity.runOnUiThread{if(forced.get()==0)apply(activity,lastSensitive,lastOverride)}}}
    }
}
