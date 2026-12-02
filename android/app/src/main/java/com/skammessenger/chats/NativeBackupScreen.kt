package com.skammessenger.chats

import androidx.activity.ComponentActivity
import com.skammessenger.R

/** What «Резервная копия» does (NativeTextPlugin). Main thread. Both open the app's own secure windows (the recovery phrase,
 * the backup string) the way the page's rows did. */
internal interface BackupSource {
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    /** Whether this account opens without a code (the phrase is then opened by the SKAM password or the screen lock). */
    fun withoutCode(done:(Boolean?)->Unit)
    fun showPhrase()
    fun showBackupString()
}

/** Settings → «Резервная копия» of a V2 account natively (screens.js
 * renderAccountContent "backup", v2Phrase): «Фраза восстановления» and «Строка-копия», and the note. Main thread. */
internal class NativeBackupScreen private constructor(activity:ComponentActivity,private val source:BackupSource,onClosed:()->Unit):
    NativeSettingsCover(activity,R.string.settings_backup,onClosed) {
    companion object {
        fun show(activity:ComponentActivity,source:BackupSource,onClosed:()->Unit)=NativeBackupScreen(activity,source,onClosed).also { it.mount() }
    }
    private var withoutCode:Boolean?=null
    /** A window asked for a moment ago: a second tap does not ask for another. */
    private var openedAt=0L

    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    override fun start() { render();source.withoutCode { v -> if(isClosed)return@withoutCode;withoutCode=v;render() } }
    private fun once(open:()->Unit) {
        val now=android.os.SystemClock.elapsedRealtime();if(now-openedAt<1500)return;openedAt=now;open()
    }
    override fun render() {
        body.removeAllViews()
        val card=group(null)
        // Without a SKAM PIN the row says the
        // PIN comes first; with one, that the code opens the words.
        row(card,s(R.string.backup_phrase),null,null) { once(source::showPhrase) }
        // No SKAM password - the backup string (sealed by it) is no longer made; the phrase is the backup.
        // An old string still restores (the restore sheet asks its password).
    }
}
