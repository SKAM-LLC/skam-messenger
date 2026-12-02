package com.skammessenger.history

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** The background opener goes when its window ends and at every reboot. The
 * Keystore key itself stops working at the end (its validity), the record is checked at every use; this deletes both at the
 * end even if no push comes, and after a restart (a phone turned off and on again waits for the person's own opening). */
internal object VaultBackgroundExpiry {
    private const val ACTION="com.skammessenger.BACKGROUND_OPENER_END"
    private fun intent(context:Context)=PendingIntent.getBroadcast(context.applicationContext,7301,
        Intent(context.applicationContext,VaultBackgroundExpiryReceiver::class.java).setAction(ACTION),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    /** At [until] (wall clock), inexact: the record already refuses itself at its end; this only tidies it away. */
    fun schedule(context:Context,until:Long) {
        val alarms=context.getSystemService(AlarmManager::class.java) ?: return
        alarms.set(AlarmManager.RTC,until+1000,intent(context))
    }
    /** The store of this process when one is open, else a short-lived one (a receiver with no SKAM window). */
    internal fun drop(context:Context,force:Boolean) {
        // The boot broadcast came first,
        // built the new vault here and closed it, and the start opened it again and proved its four slots vacant once more. No
        // vault yet: no background record to drop - the start makes the vault.
        if(!VaultDatabase.exists(context.applicationContext))return
        VaultProcess.use(context) { it.dropExpiredBackground(force) }
    }
}

/** The end of a window, and BOOT_COMPLETED (the opener never survives a restart). */
class VaultBackgroundExpiryReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        val boot=intent.action==Intent.ACTION_BOOT_COMPLETED || intent.action==Intent.ACTION_LOCKED_BOOT_COMPLETED
        val pending=goAsync()
        Thread({
            try { runCatching { VaultBackgroundExpiry.drop(context,force=boot) } } finally { pending.finish() }
        },"skam-background-expiry").start()
    }
}
