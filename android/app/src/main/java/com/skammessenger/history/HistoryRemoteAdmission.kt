package com.skammessenger.history

import android.os.Looper
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** One captured native admission. No account selector, foreground boolean, new store or
 * identity listener. NativeAccountSlot's existing revocation binding fences the epoch.
 * close is an atomic fence; main-Handler cleanup never waits for SQLite on the UI thread. */
internal class HistoryRemoteAdmission internal constructor(
    internal val store:NativeHistoryStore,internal val session:HistorySession,
) : Closeable {
    internal val marker=HistoryRemoteMarker()
    internal val ended=AtomicBoolean(false)
    private fun worker() {
        check(Looper.myLooper()!=Looper.getMainLooper()) { "Remote history admission must run off UI" }
    }
    fun requireCurrent() { worker();store.requireRemoteAdmission(this) }
    fun pulse() { worker();store.pulseRemoteAdmission(this) }
    fun hold(ms:Long) { worker();store.holdRemoteAdmission(this,ms) }
    override fun close() {
        if(ended.compareAndSet(false,true))store.endRemoteAdmission(this)
    }
}
