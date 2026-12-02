package com.skammessenger

import java.io.Closeable
import java.util.concurrent.CopyOnWriteArraySet

/** In-process signal: the installation's push token changed, or a sealed hint was retained. The push lane of the open account
 * (history/NativePushLane.kt) looks again. Carries nothing: no token, hint, account or slot. */
internal object NativePushSignals {
    /** A new installation token, or a newly retained hint. */
    enum class Kind { TOKEN, HINT }
    private val listeners=CopyOnWriteArraySet<(Kind)->Unit>()
    fun listen(listener:(Kind)->Unit):Closeable { listeners.add(listener);return Closeable { listeners.remove(listener) } }
    /** Native entry retains the exact removal handle BEFORE registry mutation.
     * Callback admission/join belongs to its exact SessionReads, not removal. */
    internal fun listenCaptured(listener:(Kind)->Unit,beforeStart:(Closeable)->Unit):Closeable {
        val exact:(Kind)->Unit={kind->listener(kind)} // Fresh registration, even for a reused callback.
        val removal=Closeable {listeners.remove(exact)}
        beforeStart(removal) // Nothing registered if native retention refuses.
        try {check(listeners.add(exact)) {"Lost exact native signal registration"};return removal}
        catch(failure:Throwable) {
            try {removal.close()} catch(cleanup:Throwable) {
                if(cleanup!==failure && failure.suppressed.none {it===cleanup})failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }
    fun changed(kind:Kind) {
        for(listener in listeners) try { listener(kind) } catch(_:Exception) { /* A listener never fails the FCM callback. */ }
    }
}
