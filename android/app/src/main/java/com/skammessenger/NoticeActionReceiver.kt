package com.skammessenger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.app.RemoteInput

/** «Ответить» and «Прочитано» of a message notice shown while its account was unlocked (UnlockedNotices).
 * Off Main, through the account's own send and read paths. Locked meanwhile, or SKAM started again since: nothing is sent,
 * the notice stays and a toast says to open SKAM (a receiver may not start the app on Android 12+). */
class NoticeActionReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent?) {
        val action=intent?.action ?: return
        if(action!=UnlockedNotices.ACTION_REPLY && action!=UnlockedNotices.ACTION_READ)return
        val tag=intent.getStringExtra(UnlockedNotices.EXTRA_TAG) ?: return
        val text=if(action==UnlockedNotices.ACTION_REPLY)
            RemoteInput.getResultsFromIntent(intent)?.getCharSequence(UnlockedNotices.REPLY_KEY)?.toString()?.trim()?.take(4096) else null
        val app=context.applicationContext
        val pending=goAsync()
        Thread({
            try {
                val target=UnlockedNotices.target(tag)
                val account=target?.let { UnlockedNotices.forAccount(it.first) }
                var failure:Throwable?=null
                val done=when {
                    target==null || account==null -> false
                    action==UnlockedNotices.ACTION_REPLY -> !text.isNullOrEmpty() && runCatching { account.reply(target.second,text) }.onFailure { failure=it }.getOrDefault(false)
                    else -> runCatching { account.read(target.second) }.onFailure { failure=it }.getOrDefault(false)
                }
                // Which way it went, never what was written.
                runCatching { android.util.Log.w("SKAM","notice action ${if(action==UnlockedNotices.ACTION_REPLY)"reply" else "read"}: " +
                    when { target==null -> "no target";account==null -> "locked";done -> "done";else -> "failed "+(failure?.javaClass?.simpleName ?: "") }) }
                if(done)NativePushWake.settled(app,tag)
                else {
                    // Locked since (or SKAM started again): the notices become the locked kind, their buttons open SKAM. Else the
                    // reply's field stops waiting and the notice stays as it was.
                    if(target==null || account==null)NativePushWake.relock(app) else NativePushWake.repost(app,tag)
                    val words=if(target==null || account==null)R.string.notif_open_to_reply else R.string.chats_send_failed
                    Handler(Looper.getMainLooper()).post { runCatching { com.skammessenger.chats.AppNotice.show(app,words) } }
                }
            } finally { pending.finish() }
        },"skam-notice-action").apply { isDaemon=true }.start()
    }
}
