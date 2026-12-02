package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test

class HistoryLockPolicyTest {
    private var clock=0L
    private val policy=HistoryLockPolicy { clock }
    private val first=Any()
    // Picker handoff review 2026-10-12: a window noted from a callback never revives a stopped one or cancels a deadline.
    @Test fun noteForegroundRefusedWhileBackgroundDeadlineRuns() {
        policy.configure(HistoryAutoLock.FIVE_MINUTES);policy.started(first);policy.stopped(first,false)
        assertFalse(policy.noteForeground(first));clock+=300_000;assertTrue(policy.expired())
    }
    @Test fun noteForegroundBootstrapsAStoreOpenedAfterStartAndStopStillLocks() {
        assertTrue(policy.noteForeground(first));val m=HistoryRemoteMarker()
        assertTrue(policy.beginRemote(m){true});policy.endRemoteIf(m){true}
        policy.stopped(first,false);assertTrue(policy.expired())
    }
    // Only «Сразу» locks at the screen going off; another delay waits for its stopped window's deadline.
    @Test fun onlyTheImmediateDelayLocksAtTheScreenGoingOff() {
        assertTrue(policy.immediate())
        policy.configure(HistoryAutoLock.FIVE_MINUTES);assertFalse(policy.immediate())
        policy.started(first);policy.stopped(first,false);clock+=299_999;assertFalse(policy.expired());clock+=1;assertTrue(policy.expired())
        policy.configure(HistoryAutoLock.IMMEDIATE);assertTrue(policy.immediate())
    }
    @Test fun withoutAVisibleWindowARemoteHandoffIsRefused() {
        assertFalse(policy.beginRemote(HistoryRemoteMarker()){true})
    }
    @Test fun permissionDialogAndMultiWindowPauseDoNotLock() {
        policy.started(first);policy.paused(first);clock=900_000
        assertFalse(policy.expired());assertNull(policy.remaining())
    }
    @Test fun onlyLastStoppedActivityStartsDeadline() {
        val second=Any();policy.started(first);policy.started(second)
        policy.stopped(first,false);assertFalse(policy.expired())
        policy.stopped(second,false);assertTrue(policy.expired())
    }
    @Test fun immediateBackgroundReturnCannotUndoExpiredLock() {
        policy.started(first);policy.stopped(first,false)
        assertTrue(policy.started(first));assertFalse(policy.expired())
    }
    @Test fun allConfiguredDeadlinesHaveExactBoundaries() {
        for(delay in HistoryAutoLock.values()) {
            val p=HistoryLockPolicy { clock };p.configure(delay);p.started(first);p.stopped(first,false)
            if(delay.milliseconds>0) { clock+=delay.milliseconds-1;assertFalse(p.expired());clock++ }
            assertTrue(p.expired());assertEquals(0L,p.remaining())
        }
    }
    @Test fun cameraReturnWithinGraceKeepsSession() {
        policy.configure(HistoryAutoLock.THIRTY_SECONDS);policy.started(first);policy.stopped(first,false)
        clock=29_999;assertFalse(policy.started(first));clock=300_000;assertFalse(policy.expired())
    }
    @Test fun overdueReturnRevokesEvenIfTimerWasSuspended() {
        policy.configure(HistoryAutoLock.ONE_MINUTE);policy.started(first);policy.stopped(first,false)
        clock=60_001;assertTrue(policy.started(first))
    }
    @Test fun configRecreationPreservesSessionButCannotExemptBackgroundForever() {
        policy.started(first);policy.stopped(first,true);clock=2_500
        assertFalse(policy.started(Any()))
        val p=HistoryLockPolicy { clock };p.stopped(first,true);clock+=2_999;assertFalse(p.expired());clock++;assertTrue(p.expired())
    }
    @Test fun duplicateStopsDoNotRenewDeadline() {
        policy.configure(HistoryAutoLock.THIRTY_SECONDS);policy.started(first);policy.stopped(first,false)
        clock=20_000;policy.stopped(first,false);clock=30_000;assertTrue(policy.expired())
    }
    @Test fun shorteningDelayUsesOriginalBackgroundTime() {
        policy.configure(HistoryAutoLock.FIVE_MINUTES);policy.stopped(first,false);clock=60_000
        policy.configure(HistoryAutoLock.THIRTY_SECONDS);assertTrue(policy.expired())
    }
    @Test fun overdueForegroundRevokesEpochBeforeClearingDeadline() {
        policy.started(first);policy.stopped(first,false)
        var revoked=false
        assertTrue(policy.started(first) { assertTrue(policy.expired());revoked=true })
        assertTrue(revoked);assertFalse(policy.expired())
    }
    @Test fun storeOpenedDuringResumedActivityStillTracksItsStop() {
        policy.paused(first);assertFalse(policy.expired());policy.stopped(first,false);assertTrue(policy.expired())
    }
}
