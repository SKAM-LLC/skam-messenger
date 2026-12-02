package com.skammessenger.chats

import androidx.activity.ComponentActivity
import com.skammessenger.R

/** What «О приложении» reads and does (NativeTextPlugin). Main thread. */
internal interface AboutSource {
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    /** "2.0.267-v2-test (402) · stamp". */
    fun version():String
    /** A QA build's switch for the native call logic (calls.js nativeCallLogic): its state, or null when it is not offered. */
    fun nativeCalls(done:(Boolean?)->Unit)
    /** False: refused (a call or the voice channel is on; the page tells why). */
    fun setNativeCalls(on:Boolean,done:(Boolean)->Unit)
    /** A QA build's switch for the native start (StartOwner HYBRID, the WebView plan's S1 on): its state, or null. */
    /** The in-app updater (direct distribution only), or null. */
    val updates:Updates?
    interface Updates {
        /** Called on Main with every change until [unwatch]. */
        fun watch(changed:(UpdateView)->Unit)
        fun unwatch()
        fun check()
        fun install()
    }
}
/** The updater's state as «О приложении» shows it (app-updates.js drawSettings). */
internal data class UpdateView(val phase:String,val installed:String,val version:String?,val size:Long,val downloaded:Long,val error:String?)

/** Settings → «О приложении» natively, the page section's rows (screens.js
 * "about", app-updates.js drawSettings): the version, the QA switch for native calls, and the updater. Main thread. */
internal class NativeAboutScreen private constructor(activity:ComponentActivity,private val source:AboutSource,onClosed:()->Unit):
    NativeSettingsCover(activity,R.string.settings_about,onClosed) {
    companion object {
        fun show(activity:ComponentActivity,source:AboutSource,onClosed:()->Unit)=NativeAboutScreen(activity,source,onClosed).also { it.mount() }
        private val BUSY=setOf("checking","downloading","verifying","installing","confirmation")
    }
    private var calls:Boolean?=null
    private var update:UpdateView?=null
    /** «Лицензии открытого ПО» - every third-party component and its licence (assets/licenses,
     * scripts/make-third-party-notices.mjs). */
    private var licenses=false
    override fun back():Boolean { if(!licenses)return false;licenses=false;retitle(s(R.string.settings_about));render();return true }

    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    override fun start() {
        render()
        source.nativeCalls { on -> if(isClosed)return@nativeCalls;calls=on;render() }
        source.updates?.watch { v -> if(isClosed)return@watch;update=v;render() }
    }
    override fun close() { runCatching { source.updates?.unwatch() };super.close() }
    /** The notices in parts (one long text would be slow to lay out), small and monospaced as licence texts are set. */
    private fun licenses() {
        load({ activity.assets.open("licenses/THIRD-PARTY-NOTICES.txt").bufferedReader().use { it.readText() } }) { text ->
            if(!licenses || isClosed)return@load
            body.removeAllViews()
            if(text==null) { note(s(R.string.about_licenses_failed));return@load }
            for(part in text.split("\n\n").chunked(8))body.addView(ui.text(part.joinToString("\n\n"),11f,secondary=true).apply {
                typeface=android.graphics.Typeface.MONOSPACE;setPadding(ui.dp(4),ui.dp(6),ui.dp(4),ui.dp(6)) })
        }
    }
    private fun mb(bytes:Long)=s(R.string.about_mb,((bytes+1048575)/1048576).toInt())
    private fun problem(code:String?)=s(when(code) { "NETWORK" -> R.string.about_update_network;"SPACE" -> R.string.about_update_space;else -> R.string.about_update_failed })
    override fun render() {
        body.removeAllViews()
        if(licenses)return licenses()
        val about=group(null)
        // Plain text, not a greyed (disabled-looking) row (UI audit 2026-10-31).
        row(about,s(R.string.about_version),source.version(),null) {}
        row(about,s(R.string.about_licenses),null,null) { licenses=true;retitle(s(R.string.about_licenses));render() }
        // Google Play: the privacy policy is linked inside the app as well as on the store listing; owner
        // 2026-11-07: the documents open inside the app (NativeDocumentViewer), in every build.
        row(about,s(R.string.about_privacy),null,null) { NativeDocumentViewer.open(activity,"https://app.skammessenger.com/privacy.html") }
        row(about,s(R.string.doc_terms),null,null) { NativeDocumentViewer.open(activity,"https://app.skammessenger.com/terms.html") }
        // What is not allowed and what follows.
        row(about,s(R.string.doc_rules),null,null) { NativeDocumentViewer.open(activity,"https://app.skammessenger.com/rules.html") }
        calls?.let { on ->
            row(about,s(R.string.about_native_calls),null,on) { v ->
                source.setNativeCalls(v==true) { ok -> if(isClosed)return@setNativeCalls;if(ok) { calls=v==true;render() } } }
        }
        val updates=source.updates ?: return
        val u=update
        val box=group(R.string.about_app_version)
        val busy=u!=null && u.phase in BUSY
        row(box,if(u?.phase=="checking")s(R.string.about_checking) else s(R.string.about_check),u?.installed?.let { "SKAM $it" },null,enabled=!busy) { updates.check() }
        note(when {
            u==null -> s(R.string.about_auto)
            u.phase=="current" -> s(R.string.about_current)
            u.phase=="error" -> problem(u.error)
            u.phase=="downloading" && u.size>0 -> s(R.string.about_downloading,(100*u.downloaded/u.size).toInt())
            u.version!=null -> s(R.string.about_available,u.version,mb(u.size))
            else -> s(R.string.about_auto)
        })
        if(u?.version!=null && u.phase!="current") {
            val go=group(null)
            row(go,s(R.string.about_update),null,null,enabled=!busy) { updates.install() }
        }
    }
}
