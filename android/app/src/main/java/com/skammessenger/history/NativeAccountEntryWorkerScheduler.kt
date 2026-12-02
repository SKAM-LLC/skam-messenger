package com.skammessenger.history

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Physical Java executor observation only; no task/producer/first-close state
 * machine and no SDK, writer, session or account-drain proof. Those actors remain
 * the caller's existing LifecycleCompletion/CloseCapture responsibility. */
internal interface NativeAccountEntrySchedulerTermination:NativeDmWorkScheduler {
    fun isTerminated():Boolean

    /** Caller must be off Main and outside every queue/monitor required by the
     * observed actors. This JVM-only port checks its exact worker, not Android UI
     * identity. Timeout/interrupt never manufactures completion or retries work. */
    @Throws(InterruptedException::class)
    fun awaitTermination(timeoutMillis:Long):Boolean
}

internal object NativeAccountEntryWorkerSchedulers {
    /** Native producer must reserve CloseCapture BEFORE calling, then keep the
     * returned scheduler locally owned BEFORE retain/check or Worker construction.
     * If the Java executor factory throws before returning its executor, its
     * partial internal acquisitions remain a provider boundary. A returned Java
     * executor is compensated below if construction of this port fails.
     * Existing single scheduled executor/daemon/delay/cancel/shutdown policy only. */
    fun singleThread(name:String):NativeAccountEntrySchedulerTermination {
        // One marker per exact executor, covering the executor Worker Runnable's
        // entire lifetime, not just a scheduled action. Replacement workers enter
        // the same marker after an exceptional predecessor exits its finally.
        val workerThread=ThreadLocal<Boolean>()
        val executor=Executors.newSingleThreadScheduledExecutor { worker->
            Thread(Runnable {
                try {workerThread.set(true);worker.run()}
                finally {workerThread.remove()}
            },name).also {it.isDaemon=true}
        }
        return try {
            object:NativeAccountEntrySchedulerTermination {
                override fun schedule(delayMs:Long,action:()->Unit):Closeable {
                    require(delayMs in 0..60_000L)
                    val future=executor.schedule({action()},delayMs,TimeUnit.MILLISECONDS)
                    return Closeable {future.cancel(false)}
                }

                override fun close() {executor.shutdown()} // No await, interrupt or shutdownNow.

                override fun isTerminated():Boolean=executor.isTerminated

                @Throws(InterruptedException::class)
                override fun awaitTermination(timeoutMillis:Long):Boolean {
                    require(timeoutMillis in 0..60_000L)
                    check(workerThread.get()!=true) {"Cannot await this scheduler's own worker"}
                    val caller=Thread.currentThread()
                    // isInterrupted preserves an already-set flag, even when the
                    // executor is terminated or the requested timeout is zero.
                    if(caller.isInterrupted)throw InterruptedException("Scheduler termination wait interrupted")
                    return try {executor.awaitTermination(timeoutMillis,TimeUnit.MILLISECONDS)}
                    catch(error:InterruptedException) {caller.interrupt();throw error}
                }
            }
        } catch(failure:Throwable) {
            // The exact returned executor is still locally owned; shutdown is
            // compensation only, never evidence of physical or account completion.
            try {executor.shutdown()} catch(cleanup:Throwable) {
                if(cleanup!==failure && failure.suppressed.none {it===cleanup})failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }
}
