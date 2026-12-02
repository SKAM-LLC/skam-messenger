package com.skammessenger.history

/** Producer-side handoff: downstream cannot abandon an object never returned.
 * Owns only a successful producer result before validation/transformation. Caller
 * supplies exact creator-bound cleanup and performs resource work off Main.
 * A producer that throws owns its own partial acquisition; no blind cleanup of
 * a conflicting existing alias. Cleanup faults do not become success proof.
 * No new store, account, key provider, executor, prompt or admission. Uninstalled. */
internal object NativeAccountEntryProducedResource {
    fun <T:Any,R> handoff(produce:()->T,finish:(T)->R,abandon:(T)->Unit):R {
        val owned=produce()
        try {return finish(owned)} catch(failure:Throwable) {
            try {abandon(owned)} catch(cleanup:Throwable) {
                if(cleanup!==failure)failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }
}
