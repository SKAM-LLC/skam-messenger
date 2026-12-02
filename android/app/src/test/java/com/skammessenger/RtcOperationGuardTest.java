package com.skammessenger;

import org.junit.Test;
import static org.junit.Assert.*;

/** Exercises the production callback gate with reordered SDK completions. */
public class RtcOperationGuardTest {
    @Test public void cancelledOfferAnswerAndRemoteDescriptionCannotTouchNewPeer() {
        var guard = new RtcOperationGuard<Object>();
        Object a = new Object(), b = new Object();
        int[] cancelled = {0};
        guard.attach(a);
        long generationA = guard.generation();
        var offer = guard.track(() -> cancelled[0]++);
        var answer = guard.track(() -> cancelled[0]++);
        var remote = guard.track(() -> cancelled[0]++);
        guard.clear(); guard.attach(b);
        assertEquals(3, cancelled[0]);
        for (var ticket : java.util.List.of(offer, answer, remote)) {
            assertFalse(guard.live(ticket));
            assertFalse(guard.complete(ticket));
        }
        assertFalse("Old ICE/connection observers must be ignored", guard.current(a, generationA));
        assertTrue(guard.current(b, guard.generation()));
        guard.clear(); assertEquals(3, cancelled[0]);
    }

    @Test public void localSdpContinuationRetainsOwnerUntilOneFinalCompletion() {
        var guard = new RtcOperationGuard<Object>();
        Object peer = new Object(); int[] cancelled = {0};
        guard.attach(peer);
        var ticket = guard.track(() -> cancelled[0]++);
        assertTrue(guard.live(ticket)); // createOffer callback starts setLocalDescription
        assertSame(peer, ticket.owner);
        assertTrue(guard.live(ticket)); // setLocal success is still the same operation
        assertTrue(guard.complete(ticket));
        assertFalse(guard.complete(ticket)); // duplicate or late failure cannot settle twice
        guard.clear(); assertEquals(0, cancelled[0]);
    }

    @Test public void hangupBetweenCreateAndSetLocalCancelsOnlyOnce() {
        var guard = new RtcOperationGuard<Object>();
        guard.attach(new Object()); int[] cancelled = {0};
        var ticket = guard.track(() -> cancelled[0]++);
        assertTrue(guard.live(ticket));
        guard.clear();
        assertFalse(guard.live(ticket));
        assertFalse(guard.complete(ticket));
        guard.clear(); assertEquals(1, cancelled[0]);
    }

    @Test public void ReusingSameObjectStillRejectsPreviousGeneration() {
        var guard = new RtcOperationGuard<Object>(); Object peer = new Object();
        guard.attach(peer); long oldGeneration = guard.generation();
        var old = guard.track(() -> {});
        guard.clear(); guard.attach(peer);
        assertFalse(guard.current(peer, oldGeneration));
        assertFalse(guard.live(old));
        assertTrue(guard.current(peer, guard.generation()));
    }

    @Test public void detachedBridgeCannotPreventOtherCancellationOrOwnerCleanup() {
        var guard = new RtcOperationGuard<Object>(); Object peer = new Object(); int[] cancelled = {0};
        guard.attach(peer); long generation = guard.generation();
        guard.track(() -> { throw new IllegalStateException("bridge detached"); });
        guard.track(() -> cancelled[0]++);
        guard.clear();
        assertEquals(1, cancelled[0]); assertFalse(guard.current(peer, generation));
        guard.attach(new Object());
    }
}
