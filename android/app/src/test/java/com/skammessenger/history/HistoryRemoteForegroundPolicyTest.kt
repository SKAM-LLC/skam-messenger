package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test

/** No Android locks/keys or configurable global delay exemptions. Native handoff watchdog. */
class HistoryRemoteForegroundPolicyTest {
    private var time=0L
    private val policy=HistoryLockPolicy { time }
    private val main=Any()
    private val marker=HistoryRemoteMarker()
    @Test fun missingReceiverExpiresAtThreeSecondsWithoutTimerDelivery() {
        policy.started(main);assertTrue(policy.beginRemote(marker){true});policy.stopped(main,false)
        time=2_999;assertFalse(policy.expired());assertEquals(1L,policy.remaining())
        time=3_000;assertTrue(policy.expired());assertFalse(policy.remoteCurrent(marker));assertFalse(policy.pulseRemote(marker))
    }
    @Test fun lastRemoteStopUsesUserDelayAndNeverChangesIt() {
        for(delay in HistoryAutoLock.values()) {
            val p=HistoryLockPolicy { time };p.configure(delay);p.started(main)
            val m=HistoryRemoteMarker();assertTrue(p.beginRemote(m){true});p.stopped(main,false);assertTrue(p.pulseRemote(m))
            p.endRemote(m)
            if(delay.milliseconds>0){time+=delay.milliseconds-1;assertFalse(p.expired());time++}
            assertTrue(p.expired())
        }
    }
    /** 2026-11-26: main's own PIN check for a visit holds its window (pulses wait behind it); the next pulse brings back the
     * three seconds; a hold never revives an expired window and never exceeds its bound. */
    @Test fun aPinCheckHoldsTheWindowThenPulsesRuleAgain() {
        policy.started(main);assertTrue(policy.beginRemote(marker,capped=false){true});policy.stopped(main,false)
        time=1_000;assertTrue(policy.holdRemote(marker,HistoryLockPolicy.REMOTE_HOLD_MAX_MS))
        time=5_600;assertFalse(policy.expired());assertTrue(policy.pulseRemote(marker))
        time=8_599;assertFalse(policy.expired());time=8_600;assertTrue(policy.expired());assertFalse(policy.holdRemote(marker,1_000))
        val fresh=HistoryLockPolicy { time };val other=HistoryRemoteMarker()
        fresh.started(main);assertTrue(fresh.beginRemote(other,capped=false){true});fresh.stopped(main,false)
        assertFalse(fresh.holdRemote(other,HistoryLockPolicy.REMOTE_HOLD_MAX_MS+1))
    }
    @Test fun deadRemoteUsesItsExpiryTimeEvenWhenHandlerIsLate() {
        policy.configure(HistoryAutoLock.THIRTY_SECONDS);policy.started(main)
        assertTrue(policy.beginRemote(marker){true});policy.stopped(main,false)
        time=33_000;assertTrue(policy.expired());assertEquals(0L,policy.remaining())
    }
    @Test fun backgroundOrLateCallbackCannotMintOrReviveHandoff() {
        assertFalse(policy.beginRemote(marker){true})
        policy.started(main);policy.stopped(main,false)
        assertFalse(policy.beginRemote(marker){true});assertFalse(policy.pulseRemote(marker))
    }
    /** The wallet's window, pulsing, lasts past two minutes, up to
     * WALLET_MAX_MS; a missed pulse still ends it within three seconds, and then the user's own delay runs. */
    @Test fun aWalletWindowLastsWhilePulsedOnly() {
        policy.configure(HistoryAutoLock.FIVE_MINUTES);policy.started(main)
        assertTrue(policy.beginRemote(marker,capped=false){true});policy.stopped(main,false)
        for(i in 1..600){time=i*2_000L;assertTrue(policy.pulseRemote(marker));assertFalse(policy.expired())}
        assertEquals(3_000L,policy.remaining())
        time+=3_000;assertFalse(policy.pulseRemote(marker));assertFalse(policy.remoteCurrent(marker))
        assertFalse(policy.expired());time+=300_000;assertTrue(policy.expired())
    }
    @Test fun aWalletWindowEndsAtItsBoundEvenWhilePulsed() {
        policy.started(main);assertTrue(policy.beginRemote(marker,capped=false){true});policy.stopped(main,false)
        var t=0L;while(t+2_000<HistoryLockPolicy.WALLET_MAX_MS){t+=2_000;time=t;assertTrue(policy.pulseRemote(marker))}
        time=HistoryLockPolicy.WALLET_MAX_MS;assertFalse(policy.pulseRemote(marker));assertTrue(policy.expired())
    }
    @Test fun pulsesDoNotExtendOriginalTwoMinuteLifetime() {
        policy.started(main);assertTrue(policy.beginRemote(marker){true});policy.stopped(main,false)
        for(i in 1..119){time=i*1_000L;assertTrue(policy.pulseRemote(marker));assertFalse(policy.expired())}
        assertEquals(1_000L,policy.remaining());time=120_000
        assertFalse(policy.pulseRemote(marker));assertTrue(policy.expired())
    }
    @Test fun duplicateBeginNeverRenewsAndClockReversalIsTerminal() {
        policy.started(main);assertTrue(policy.beginRemote(marker){true})
        time=1_000;assertFalse(policy.beginRemote(marker){true});assertTrue(policy.pulseRemote(marker))
        time=999;assertFalse(policy.remoteCurrent(marker));time=1_000
        assertFalse(policy.pulseRemote(marker));assertFalse(policy.beginRemote(marker){true})
    }
    @Test fun admissionRevocationRemovesOnlyItsOwnVisibilityMarker() {
        var alive=true
        policy.started(main);assertTrue(policy.beginRemote(marker){alive})
        val other=HistoryRemoteMarker();assertTrue(policy.beginRemote(other){true});policy.stopped(main,false)
        alive=false;assertFalse(policy.remoteCurrent(marker));assertFalse(policy.expired())
        assertTrue(policy.remoteCurrent(other));policy.endRemote(marker);assertFalse(policy.expired())
        policy.endRemote(other);assertTrue(policy.expired())
    }
    @Test fun localWindowAndRemoteForegroundAreBothRequiredUntilLastStops() {
        policy.started(main);assertTrue(policy.beginRemote(marker){true});policy.endRemote(marker)
        assertFalse(policy.expired());assertNull(policy.remaining());policy.stopped(main,false);assertTrue(policy.expired())
    }
    @Test fun oldMarkerCannotClearNewMarkersAndClearRevokesAll() {
        policy.started(main);assertTrue(policy.beginRemote(marker){true});policy.endRemote(marker)
        val fresh=HistoryRemoteMarker();assertTrue(policy.beginRemote(fresh){true});policy.endRemote(marker)
        assertTrue(policy.remoteCurrent(fresh));policy.clear();assertFalse(policy.remoteCurrent(fresh));assertFalse(policy.pulseRemote(fresh))
        policy.started(main);assertFalse(policy.beginRemote(fresh){true})
    }
    @Test fun expiredReturnStillRevokesBeforeClearingDeadline() {
        policy.started(main);assertTrue(policy.beginRemote(marker){true});policy.stopped(main,false);time=3_000
        var revoked=false
        assertTrue(policy.started(main){assertTrue(policy.expired());revoked=true})
        assertTrue(revoked);assertFalse(policy.remoteCurrent(marker));assertFalse(policy.expired())
    }
    @Test fun brokenNativeLivenessCannotKeepHistoryOpenOrLeakAnException() {
        policy.started(main);assertFalse(policy.beginRemote(marker){error("private native detail")})
        var broken=false
        assertTrue(policy.beginRemote(marker){if(broken)error("private native detail") else true})
        policy.stopped(main,false);broken=true
        assertFalse(policy.remoteCurrent(marker));assertTrue(policy.expired());assertFalse(policy.pulseRemote(marker))
    }

    @Test fun preemptionBetweenRetirementAndRenewalNeverRevivesExpiredMarker() {
        var at=0L;val samples=java.util.ArrayDeque<Long>()
        val p=HistoryLockPolicy { if(samples.isEmpty())at else samples.removeFirst() }
        p.configure(HistoryAutoLock.THIRTY_SECONDS);p.started(main)
        val key=HistoryRemoteMarker();assertTrue(p.beginRemote(key){true});p.stopped(main,false)
        samples.add(2_999);samples.add(10_000);at=10_000
        assertFalse(p.pulseRemote(key));assertFalse(p.remoteCurrent(key));assertEquals(23_000L,p.remaining())
        at=32_999;assertFalse(p.expired());at=33_000;assertTrue(p.expired())
    }
    @Test fun lateWatchdogCannotBackdateBackgroundWhileMainWasVisible() {
        policy.configure(HistoryAutoLock.THIRTY_SECONDS);policy.started(main)
        assertTrue(policy.beginRemote(marker){true});time=60_000
        policy.stopped(main,false)
        assertFalse(policy.expired());assertEquals(30_000L,policy.remaining())
        time=89_999;assertFalse(policy.expired());time=90_000;assertTrue(policy.expired())
    }
    @Test fun zeroWatchdogRemainderRequiresReevaluationNotImmediateHistoryLock() {
        var at=0L;val samples=java.util.ArrayDeque<Long>()
        val p=HistoryLockPolicy { if(samples.isEmpty())at else samples.removeFirst() }
        p.started(main);assertTrue(p.beginRemote(HistoryRemoteMarker()){true})
        samples.add(2_999);samples.add(3_000);at=3_000
        assertEquals(0L,p.remaining());assertFalse(p.expired());assertNull(p.remaining())
    }

    @Test fun lateCleanupCannotEvaluateScopeThenRaceReplacementPublication() {
        val old=Any();var active=old
        val entered=java.util.concurrent.CountDownLatch(1)
        val resume=java.util.concurrent.CountDownLatch(1)
        val publicationStarted=java.util.concurrent.CountDownLatch(1)
        val published=java.util.concurrent.CountDownLatch(1)
        val pool=java.util.concurrent.Executors.newFixedThreadPool(2)
        policy.started(main);assertTrue(policy.beginRemote(marker){true});policy.stopped(main,false)
        try {
            val cleanup=pool.submit { policy.endRemoteIf(marker) {
                entered.countDown();check(resume.await(3,java.util.concurrent.TimeUnit.SECONDS));active===old
            } }
            assertTrue(entered.await(3,java.util.concurrent.TimeUnit.SECONDS))
            val replacement=pool.submit {
                publicationStarted.countDown()
                synchronized(policy) { active=Any();published.countDown() }
            }
            assertTrue(publicationStarted.await(3,java.util.concurrent.TimeUnit.SECONDS))
            assertFalse("Scope changed while conditional retirement was incomplete",
                published.await(50,java.util.concurrent.TimeUnit.MILLISECONDS))
            resume.countDown();cleanup.get(3,java.util.concurrent.TimeUnit.SECONDS)
            replacement.get(3,java.util.concurrent.TimeUnit.SECONDS)
            policy.started(main);val fresh=HistoryRemoteMarker();assertTrue(policy.beginRemote(fresh){true})
            policy.endRemoteIf(marker){active===old}
            assertTrue(policy.remoteCurrent(fresh));assertFalse(policy.expired())
        } finally { resume.countDown();pool.shutdownNow();assertTrue(pool.awaitTermination(3,java.util.concurrent.TimeUnit.SECONDS)) }
    }

    @Test fun scopeReplacementDiscardsMarkersWithoutForgingOrResettingDeadlines() {
        var alive=true
        policy.started(main);assertTrue(policy.beginRemote(marker){alive});policy.stopped(main,false)
        alive=false;policy.discardRemoteAdmissions()
        assertFalse(policy.expired());assertNull(policy.remaining());assertFalse(policy.pulseRemote(marker))
        policy.started(main);assertFalse(policy.beginRemote(marker){true}) // Still single-use.
        policy.configure(HistoryAutoLock.THIRTY_SECONDS);policy.stopped(main,false);time=10_000
        policy.discardRemoteAdmissions()
        assertEquals(20_000L,policy.remaining());time=30_000;assertTrue(policy.expired())
        val recreation=HistoryLockPolicy { time };recreation.started(main);recreation.stopped(main,true)
        recreation.discardRemoteAdmissions();assertEquals(3_000L,recreation.remaining())
    }

}
