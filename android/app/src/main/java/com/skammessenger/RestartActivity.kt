package com.skammessenger

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** SKAM again after an erase that went through, in a
 * fresh process. This activity runs in a process of its own (":restart", the ProcessPhoenix pattern): an activity started
 * from the process about to die would die with it. It ends the app's process ([PID]), opens SKAM's launch screen and ends
 * its own process. Nothing of the erased account stays in memory. */
open class RestartActivity:Activity() {
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        val pid=intent.getIntExtra(PID,-1)
        if(pid>0 && pid!=android.os.Process.myPid())android.os.Process.killProcess(pid)
        runCatching { packageManager.getLaunchIntentForPackage(packageName)?.let {
            startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) } }
        finish()
        Runtime.getRuntime().exit(0)
    }
    companion object {
        const val PID="pid"
        /** The restart window in the start colours of the theme SKAM comes back in:
         * one activity per theme, as a window's first colour comes from its manifest theme. */
        fun target(context:android.content.Context):Class<out RestartActivity> = when(com.skammessenger.chats.SkamTheme.chosen(context)) {
            "blue" -> RestartBlue::class.java;"violet" -> RestartViolet::class.java
            else -> RestartActivity::class.java
        }
    }
}
class RestartBlue:RestartActivity()
class RestartViolet:RestartActivity()
