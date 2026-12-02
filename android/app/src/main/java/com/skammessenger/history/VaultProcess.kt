package com.skammessenger.history

import android.content.Context

/** The vault opens once per process (VaultDatabase holds a file lock), and the
 * background intake needs it while SKAM's window may hold it too. Both borrow the one store here; it closes when the last
 * borrower returns it. Made with the application context: no window is kept alive by it. */
internal object VaultProcess {
    private var store:NativeHistoryStore?=null
    private var users=0
    @Synchronized fun acquire(context:Context):NativeHistoryStore {
        val open=store ?: NativeHistoryStore.open(context.applicationContext).also { store=it;users=0
            if(com.skammessenger.BuildConfig.QA_BUILD)android.util.Log.w("SKAM","vault: opened on ${Thread.currentThread().name}") }
        users++
        return open
    }
    /** Returns a borrowed store; a store that is not this process's current one (closed meanwhile) is closed at once. */
    @Synchronized fun release(borrowed:NativeHistoryStore) {
        if(borrowed!==store) { runCatching { borrowed.close() };return }
        users--
        if(users<=0) { store=null;users=0;borrowed.close()
            if(com.skammessenger.BuildConfig.QA_BUILD)android.util.Log.w("SKAM","vault: closed on ${Thread.currentThread().name}") }
    }
    fun <T> use(context:Context,block:(NativeHistoryStore)->T):T {
        val open=acquire(context)
        try { return block(open) } finally { release(open) }
    }
}
