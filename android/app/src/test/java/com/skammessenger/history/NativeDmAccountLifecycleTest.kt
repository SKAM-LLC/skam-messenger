package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.NativeIdentitySessions
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Real identity revocation with controlled cleanup delivery; no Android, storage or network. */
class NativeDmAccountLifecycleTest {
    private class ManualScheduler : NativeDmWorkScheduler {
        class Task(val delayMs: Long, val action: () -> Unit) {
            var cancelled = false
            var ran = false
        }
        val tasks = ArrayList<Task>()
        var scheduleCalls = 0
        var closed = false
        var refusal: RuntimeException? = null
        val pending get() = tasks.filter { !it.cancelled && !it.ran }

        override fun schedule(delayMs: Long, action: () -> Unit): Closeable {
            scheduleCalls++
            refusal?.let { throw it }
            check(!closed)
            val task = Task(delayMs, action)
            tasks.add(task)
            return Closeable { task.cancelled = true }
        }
        override fun close() { closed = true }
        fun runNext() {
            val task = pending.single()
            task.ran = true
            task.action()
        }
    }

    private fun testExecutor() = Executors.newSingleThreadExecutor { task ->
        // A regression involving intrinsic monitors must fail on timeout, not keep the JVM alive.
        Thread(task, "account-lifecycle-test").also { it.isDaemon = true }
    }

    @Test fun invalidateClosesAdmissionImmediatelyAndOnlyQueuesZeroDelayCleanup() {
        val source = NativeIdentitySessions()
        val identity = source.replace("A")
        val admission = AtomicBoolean(true)
        val signals = AtomicInteger()
        val cleanups = AtomicInteger()
        val scheduler = ManualScheduler()
        val lifecycle = NativeDmAccountLifecycle(identity, {
            signals.incrementAndGet()
            admission.compareAndSet(true, false)
        }, {
            assertFalse(admission.get())
            assertFalse("cleanup must run outside the source callback", Thread.holdsLock(source))
            cleanups.incrementAndGet()
        }, scheduler)
        lifecycle.use {
            lifecycle.start()
            identity.onRevoked {
                assertFalse(admission.get())
                assertEquals(0, cleanups.get())
            }
            source.invalidate()
            assertNull(source.snapshot())
            assertFalse(admission.get())
            assertEquals(1, signals.get())
            assertEquals(0, cleanups.get())
            assertEquals(0L, scheduler.pending.single().delayMs)
            assertFalse(scheduler.closed)
            assertFalse(lifecycle.failed)

            source.invalidate()
            assertEquals(1, signals.get())
            assertEquals(1, scheduler.scheduleCalls)
            scheduler.runNext()
            assertEquals(1, cleanups.get())
            assertTrue(scheduler.closed)
            assertFalse(lifecycle.failed)
        }
    }

    @Test fun oldCleanupAndClosePreserveReplacementIncludingSameAccountReload() {
        listOf("A", "B").forEach { account ->
            val source = NativeIdentitySessions()
            val old = source.replace("A")
            val oldAdmission = AtomicBoolean(true)
            val oldCleanups = AtomicInteger()
            val oldScheduler = ManualScheduler()
            val oldLifecycle = NativeDmAccountLifecycle(old,
                { oldAdmission.compareAndSet(true, false) }, { oldCleanups.incrementAndGet() }, oldScheduler)
            oldLifecycle.use {
                oldLifecycle.start()
                val replacement = source.replace(account)
                assertFalse(oldAdmission.get())
                assertEquals(0, oldCleanups.get())
                assertSame(replacement, source.snapshot())

                val newAdmission = AtomicBoolean(true)
                val newCleanups = AtomicInteger()
                val newScheduler = ManualScheduler()
                NativeDmAccountLifecycle(replacement,
                    { newAdmission.compareAndSet(true, false) }, { newCleanups.incrementAndGet() }, newScheduler).use { next ->
                    next.start()
                    oldScheduler.runNext()
                    oldLifecycle.close()
                    assertEquals(1, oldCleanups.get())
                    assertSame(replacement, source.snapshot())
                    replacement.requireCurrent()
                    assertTrue(newAdmission.get())
                    assertEquals(0, newScheduler.scheduleCalls)
                    assertFalse(next.failed)

                    source.invalidate()
                    assertFalse(newAdmission.get())
                    assertEquals(0, newCleanups.get())
                    newScheduler.runNext()
                    assertEquals(1, newCleanups.get())
                    assertTrue(newScheduler.closed)
                }
            }
        }
    }

    @Test fun cleanupCanReplaceAndInvalidateSourceAndCloseItsOwnLifecycle() {
        val source = NativeIdentitySessions()
        val identity = source.replace("A")
        val admission = AtomicBoolean(true)
        val cleanups = AtomicInteger()
        val scheduler = ManualScheduler()
        lateinit var lifecycle: NativeDmAccountLifecycle
        lifecycle = NativeDmAccountLifecycle(identity, { admission.compareAndSet(true, false) }, {
            val replacement = source.replace("cleanup-owned")
            lifecycle.close()
            assertSame(replacement, source.snapshot())
            replacement.requireCurrent()
            source.invalidate()
            cleanups.incrementAndGet()
        }, scheduler)
        val executor = testExecutor()
        try {
            lifecycle.start()
            source.invalidate()
            executor.submit { scheduler.runNext() }.get(5, TimeUnit.SECONDS)
            assertEquals(1, cleanups.get())
            assertNull(source.snapshot())
            assertTrue(scheduler.closed)
            assertFalse(lifecycle.failed)
            executor.submit { lifecycle.close() }.get(5, TimeUnit.SECONDS)
        } finally {
            scheduler.close()
            executor.shutdownNow()
        }
    }

    @Test fun repeatedStartIsRejectedWithoutDuplicatingRevocationWork() {
        val source = NativeIdentitySessions()
        val identity = source.replace("A")
        val signals = AtomicInteger()
        val cleanups = AtomicInteger()
        val scheduler = ManualScheduler()
        NativeDmAccountLifecycle(identity,
            { signals.incrementAndGet(); true }, { cleanups.incrementAndGet() }, scheduler).use { lifecycle ->
            lifecycle.start()
            assertThrows(IllegalStateException::class.java) { lifecycle.start() }
            source.invalidate()
            assertEquals(1, signals.get())
            assertEquals(1, scheduler.scheduleCalls)
            scheduler.runNext()
            assertEquals(1, cleanups.get())
            assertThrows(IllegalStateException::class.java) { lifecycle.start() }
            assertFalse(lifecycle.failed)
        }
    }

    @Test fun closeBeforeRevocationUnsubscribesWithoutSignallingOrCleaningUp() {
        val source = NativeIdentitySessions()
        val identity = source.replace("A")
        val signals = AtomicInteger()
        val cleanups = AtomicInteger()
        val scheduler = ManualScheduler()
        val lifecycle = NativeDmAccountLifecycle(identity,
            { signals.incrementAndGet(); true }, { cleanups.incrementAndGet() }, scheduler)
        lifecycle.start()
        lifecycle.close()
        lifecycle.close()
        val replacement = source.replace("B")
        replacement.requireCurrent()
        source.invalidate()
        assertEquals(0, signals.get())
        assertEquals(0, cleanups.get())
        assertEquals(0, scheduler.scheduleCalls)
        assertTrue(scheduler.closed)
        assertFalse(lifecycle.failed)
    }

    @Test fun closeAfterRevocationCancelsQueuedCleanupWithoutRunningIt() {
        val source = NativeIdentitySessions()
        val identity = source.replace("A")
        val admission = AtomicBoolean(true)
        val cleanups = AtomicInteger()
        val scheduler = ManualScheduler()
        val lifecycle = NativeDmAccountLifecycle(identity,
            { admission.compareAndSet(true, false) }, { cleanups.incrementAndGet() }, scheduler)
        lifecycle.start()
        source.invalidate()
        val task = scheduler.pending.single()
        lifecycle.close()
        assertFalse(admission.get())
        assertTrue(task.cancelled)
        assertTrue(scheduler.closed)
        assertTrue(scheduler.pending.isEmpty())
        lifecycle.close()
        assertEquals(0, cleanups.get())
        assertFalse(lifecycle.failed)
    }

    @Test fun schedulingRefusalStaysLocalWhileInvalidateNotifiesOtherObservers() {
        val source = NativeIdentitySessions()
        val identity = source.replace("A")
        val admission = AtomicBoolean(true)
        val cleanups = AtomicInteger()
        val otherObservers = AtomicInteger()
        val scheduler = ManualScheduler().also { it.refusal = RejectedExecutionException("test refusal") }
        NativeDmAccountLifecycle(identity,
            { admission.compareAndSet(true, false) }, { cleanups.incrementAndGet() }, scheduler).use { lifecycle ->
            lifecycle.start()
            identity.onRevoked { otherObservers.incrementAndGet() }
            source.invalidate() // Must not propagate schedule refusal.
            assertFalse(admission.get())
            assertTrue(lifecycle.failed)
            assertEquals(1, otherObservers.get())
            assertEquals(0, cleanups.get())
            assertEquals(1, scheduler.scheduleCalls)
            assertTrue(scheduler.tasks.isEmpty())
            source.invalidate()
            val replacement = source.replace("B")
            assertSame(replacement, source.snapshot())
            replacement.requireCurrent()
        }
        assertTrue(scheduler.closed)
    }

    @Test fun schedulingRefusalDoesNotAbortSourceReplacement() {
        val source = NativeIdentitySessions()
        val identity = source.replace("A")
        val admission = AtomicBoolean(true)
        val scheduler = ManualScheduler().also { it.refusal = RejectedExecutionException("test refusal") }
        NativeDmAccountLifecycle(identity, { admission.compareAndSet(true, false) },
            { fail("refused task must not run cleanup") }, scheduler).use { lifecycle ->
            lifecycle.start()
            val replacement = source.replace("B")
            assertFalse(admission.get())
            assertTrue(lifecycle.failed)
            assertSame(replacement, source.snapshot())
            replacement.requireCurrent()
        }
    }

    @Test fun cleanupFailureIsRecordedAndStillClosesSchedulerWithoutTouchingNewIdentity() {
        val source = NativeIdentitySessions()
        val identity = source.replace("A")
        val admission = AtomicBoolean(true)
        val cleanups = AtomicInteger()
        val scheduler = ManualScheduler()
        NativeDmAccountLifecycle(identity, { admission.compareAndSet(true, false) }, {
            cleanups.incrementAndGet()
            throw IllegalStateException("test cleanup failure")
        }, scheduler).use { lifecycle ->
            lifecycle.start()
            val replacement = source.replace("B")
            assertFalse(admission.get())
            assertFalse(lifecycle.failed)
            scheduler.runNext() // Must not propagate the cleanup exception to its executor.
            assertEquals(1, cleanups.get())
            assertTrue(lifecycle.failed)
            assertTrue(scheduler.closed)
            assertSame(replacement, source.snapshot())
            replacement.requireCurrent()
            source.invalidate()
            assertEquals(1, scheduler.scheduleCalls)
            assertEquals(1, cleanups.get())
        }
    }

    @Test fun fastRealSchedulerDoesNotMakeSourceCallbackWaitForCleanupOnAnotherThread() {
        val source = NativeIdentitySessions()
        val identity = source.replace("A")
        val admission = AtomicBoolean(true)
        val cleanupEntered = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        val cleanupFinished = CountDownLatch(1)
        val callbackObserved = CountDownLatch(1)
        val schedulerClosed = CountDownLatch(1)
        val delegate = NativeDmWorkSchedulers.singleThread("account-lifecycle-cleanup-test")
        val scheduler = object : NativeDmWorkScheduler {
            override fun schedule(delayMs: Long, action: () -> Unit): Closeable {
                assertTrue("schedule originates in the real source callback", Thread.holdsLock(source))
                assertEquals(0L, delayMs)
                return delegate.schedule(delayMs, action)
            }
            override fun close() {
                delegate.close()
                schedulerClosed.countDown()
            }
        }
        val lifecycle = NativeDmAccountLifecycle(identity, { admission.compareAndSet(true, false) }, {
            try {
                assertFalse(Thread.holdsLock(source))
                cleanupEntered.countDown()
                check(releaseCleanup.await(5, TimeUnit.SECONDS))
                source.invalidate() // Would deadlock if the source callback waited for cleanup.
            } finally {
                cleanupFinished.countDown()
            }
        }, scheduler)
        val executor = testExecutor()
        try {
            lifecycle.start()
            identity.onRevoked {
                assertTrue(Thread.holdsLock(source))
                assertFalse(admission.get())
                assertTrue("cleanup must be able to start while source monitor is held",
                    cleanupEntered.await(5, TimeUnit.SECONDS))
                assertEquals(1L, cleanupFinished.count)
                callbackObserved.countDown()
            }
            val invalidation = executor.submit { source.invalidate() }
            invalidation.get(5, TimeUnit.SECONDS) // Cleanup is still gated on a different thread.
            assertEquals(0L, callbackObserved.count)
            assertFalse(admission.get())
            assertEquals(1L, cleanupFinished.count)
            assertEquals(1L, schedulerClosed.count)
            releaseCleanup.countDown()
            assertTrue(cleanupFinished.await(5, TimeUnit.SECONDS))
            assertTrue("task finally must close scheduler", schedulerClosed.await(5, TimeUnit.SECONDS))
            assertFalse(lifecycle.failed)
            executor.submit { lifecycle.close() }.get(5, TimeUnit.SECONDS)
        } finally {
            releaseCleanup.countDown()
            delegate.close()
            executor.shutdownNow()
        }
    }
}
