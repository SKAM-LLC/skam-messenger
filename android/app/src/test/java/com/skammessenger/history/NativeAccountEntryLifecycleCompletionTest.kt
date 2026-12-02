package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test

/** What a lifecycle records when a lock stops its work - a producer's own
 * original LOCKED is a stop, a cleanup's LOCKED or any compensation failure is a fault. No Android, store or worker. */
class NativeAccountEntryLifecycleCompletionTest {
    private fun closedAfter(work:(NativeAccountEntryLifecycleCompletion.Binding)->Unit):NativeAccountEntryLifecycleCompletion.Snapshot {
        val completion=NativeAccountEntryLifecycleCompletion()
        val binding=completion.bind(Any(),Any(),Any())
        work(binding)
        val close=checkNotNull(binding.beginClose());close.returned()
        return completion.snapshot()
    }
    private fun locked()=VaultException(VaultError.LOCKED)

    @Test fun aProducersBareLockIsAStopNotAFault() {
        val s=closedAfter { b -> val a=b.beginCleanup();a.producerFault(locked());a.returned() }
        assertEquals(NativeAccountEntryLifecycleCompletion.State.RETURNED,s.state)
        assertTrue(s.failures.isEmpty())
    }
    @Test fun aCleanupLockStaysAFault() {
        val s=closedAfter { b -> val a=b.beginCleanup();a.fault(locked());a.returned() }
        assertEquals(NativeAccountEntryLifecycleCompletion.State.FAULTED,s.state)
        assertEquals(VaultError.LOCKED,(s.failures.single() as VaultException).code)
    }
    @Test fun aProducersLockWithACompensationFailureCauseOrAnotherCodeIsAFault() {
        val withSuppressed=locked().also { it.addSuppressed(IllegalStateException("close failed")) }
        val withCause=locked().also { it.initCause(IllegalStateException("store")) }
        for(error in listOf(withSuppressed,withCause,VaultException(VaultError.UNAVAILABLE),IllegalStateException("x"))) {
            val s=closedAfter { b -> val a=b.beginCleanup();a.producerFault(error);a.returned() }
            assertEquals(error.toString(),NativeAccountEntryLifecycleCompletion.State.FAULTED,s.state)
            assertSame(error,s.failures.single())
        }
    }
    /** Fold5 2026-10-19: a code tried during the pause after wrong codes is refused, not a fault; a cleanup's stays one. */
    @Test fun aProducersBarePauseIsARefusalNotAFault() {
        val s=closedAfter { b -> val a=b.beginCleanup();a.producerFault(VaultException(VaultError.BACKOFF));a.returned() }
        assertEquals(NativeAccountEntryLifecycleCompletion.State.RETURNED,s.state)
        assertTrue(s.failures.isEmpty())
        val c=closedAfter { b -> val a=b.beginCleanup();a.fault(VaultException(VaultError.BACKOFF));a.returned() }
        assertEquals(NativeAccountEntryLifecycleCompletion.State.FAULTED,c.state)
    }
    @Test fun aStoppedProducerStillHasToReturn() {
        val completion=NativeAccountEntryLifecycleCompletion()
        val b=completion.bind(Any(),Any(),Any())
        val a=b.beginCleanup();a.producerFault(locked())
        checkNotNull(b.beginClose()).returned()
        assertEquals(NativeAccountEntryLifecycleCompletion.State.PENDING,completion.snapshot().state)
        a.returned()
        assertEquals(NativeAccountEntryLifecycleCompletion.State.RETURNED,completion.snapshot().state)
    }
}
