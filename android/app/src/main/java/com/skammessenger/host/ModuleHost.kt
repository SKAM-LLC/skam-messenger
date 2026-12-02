package com.skammessenger.host

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

/** A module of the app - what was a Capacitor plugin. It gets its activity and
 * context, the screen's lifecycle, the results of the system windows it opens and the permissions it asks from [ModuleHost],
 * never from a page: there is no page and no bridge any more. */
abstract class SkamModule {
    lateinit var host:ModuleHost
        internal set
    val activity:AppCompatActivity get()=host.activity
    val context:Context get()=host.activity
    /** Main thread, once, after every module is made (as Capacitor's Plugin.load). */
    open fun load() {}
    // The activity's lifecycle, as Capacitor's Plugin hooks (protected: the Java modules override them so).
    protected open fun handleOnStart() {}
    protected open fun handleOnResume() {}
    protected open fun handleOnPause() {}
    protected open fun handleOnStop() {}
    protected open fun handleOnDestroy() {}
    protected open fun handleOnNewIntent(intent:Intent) {}
    protected open fun handleOnConfigurationChanged(config:Configuration) {}
    internal fun started()=handleOnStart()
    internal fun resumed()=handleOnResume()
    internal fun paused()=handleOnPause()
    internal fun stopped()=handleOnStop()
    internal fun destroyed()=handleOnDestroy()
    internal fun newIntent(intent:Intent)=handleOnNewIntent(intent)
    internal fun configurationChanged(config:Configuration)=handleOnConfigurationChanged(config)
    /** A system window for its result (Capacitor's startActivityForResult with an @ActivityCallback). Main thread. */
    protected fun startForResult(intent:Intent,done:(ActivityResult)->Unit)=host.startForResult(intent,done)
    /** The [permissions] asked of the person; [done] gets each one's answer. Main thread. */
    protected fun askPermissions(permissions:Array<String>,done:(Map<String,Boolean>)->Unit)=host.askPermissions(permissions,done)
    /** Another module of this activity (Capacitor's bridge.getPlugin(id).instance). */
    fun <T:SkamModule> module(type:Class<T>):T?=host.module(type)
    /** Off Main, on the modules' one shared thread (Capacitor's bridge.execute: every plugin's work in one queue, in order). */
    fun execute(task:Runnable):Boolean=host.execute(task)
}

/** The modules of [activity], made in its onCreate (the result and permission launchers must be registered before the
 * activity starts) and driven by its lifecycle. Main thread. */
class ModuleHost(val activity:AppCompatActivity) {
    private val modules=LinkedHashMap<Class<out SkamModule>,SkamModule>()
    private var pendingResult:((ActivityResult)->Unit)?=null
    private var pendingPermissions:((Map<String,Boolean>)->Unit)?=null
    private val results=activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val done=pendingResult;pendingResult=null;done?.invoke(r) }
    private val permissions=activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { m ->
        val done=pendingPermissions;pendingPermissions=null;done?.invoke(m) }

    private val worker=android.os.HandlerThread("skam-modules").apply { start() }
    private val workerHandler=android.os.Handler(worker.looper)
    private val main=android.os.Handler(android.os.Looper.getMainLooper())
    private var destroyed=false
    /** False when the worker is gone (the activity was destroyed): the caller answers [task]'s call itself. */
    internal fun execute(task:Runnable):Boolean=workerHandler.post(task)

    /** [module] joins; its [SkamModule.load] runs in [loadAll]. */
    fun <T:SkamModule> add(module:T):T { module.host=this;modules[module.javaClass]=module;return module }
    @Suppress("UNCHECKED_CAST")
    fun <T:SkamModule> module(type:Class<T>):T?=modules[type] as T?
    fun loadAll() { for(m in modules.values.toList())m.load() }

    /** One system window at a time, from any thread (it is launched on Main). Review 2026-11-13: a second one while the first
     * is open is refused - answered as cancelled - and the first keeps its own answer (cancelling the first while its window
     * was still in front ended a wallet visit under it). [done] runs on Main, once. */
    internal fun startForResult(intent:Intent,done:(ActivityResult)->Unit) {
        if(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper()) { main.post { startForResult(intent,done) };return }
        if(destroyed || pendingResult!=null) { done(CANCELLED);return }
        pendingResult=done
        try { results.launch(intent) } catch(e:Exception) { pendingResult=null;done(CANCELLED) }
    }
    /** The same for a permission request: one at a time, launched on Main, [done] on Main once (empty: refused). */
    internal fun askPermissions(asked:Array<String>,done:(Map<String,Boolean>)->Unit) {
        if(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper()) { main.post { askPermissions(asked,done) };return }
        if(destroyed || pendingPermissions!=null) { done(emptyMap());return }
        pendingPermissions=done
        try { permissions.launch(asked) } catch(e:Exception) { pendingPermissions=null;done(emptyMap()) }
    }

    fun onStart() { for(m in modules.values.toList())m.started() }
    fun onResume() { for(m in modules.values.toList())m.resumed() }
    fun onPause() { for(m in modules.values.toList())m.paused() }
    fun onStop() { for(m in modules.values.toList())m.stopped() }
    /** A window still open when the activity goes answers as cancelled: its result comes to the next activity, which never
     * asked for it (review 2026-11-13). */
    fun onDestroy() {
        destroyed=true
        pendingResult?.let { pendingResult=null;runCatching { it(CANCELLED) } }
        pendingPermissions?.let { pendingPermissions=null;runCatching { it(emptyMap()) } }
        for(m in modules.values.toList())m.destroyed()
        worker.quitSafely()
    }
    fun onNewIntent(intent:Intent) { for(m in modules.values.toList())m.newIntent(intent) }
    fun onConfigurationChanged(config:Configuration) { for(m in modules.values.toList())m.configurationChanged(config) }
    private companion object { val CANCELLED=ActivityResult(AppCompatActivity.RESULT_CANCELED,null) }
}
