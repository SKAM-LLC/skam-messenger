package com.skammessenger;

import org.junit.Test;
import static org.junit.Assert.*;

public class IncomingCallStateTest {
    private final String a = "a".repeat(64), b = "b".repeat(64);
    private final long epoch = 1_800_000_000_000L;

    @Test public void actionRequiresExactPrivateTokenAndIsConsumedOnce() {
        IncomingCallState state = new IncomingCallState();
        assertNotNull(state.begin(a, epoch, 45_000, "local-secret", false, 100));
        assertNull(state.accept(a, "forged", 101));
        assertNull(state.accept(b, "local-secret", 101));
        assertNotNull(state.accept(a, "local-secret", 101));
        assertNull(state.accept(a, "local-secret", 102));
    }

    @Test public void duplicateAndLatePushCannotRefreshAcceptedOrFinishedCall() {
        IncomingCallState state = new IncomingCallState();
        var original = state.begin(a, epoch, 45_000, "token-a", false, 100);
        state.accept(a, "token-a", 101);
        var duplicate = state.begin(a, epoch, 45_000, "replacement", false, 1_000);
        assertSame(original, duplicate);
        assertTrue(duplicate.consumed);
        assertEquals("token-a", duplicate.token);
        assertEquals(45_100, duplicate.deadline);
        assertNull(state.begin(a, epoch + 1, 45_000, "replacement", false, 1_001));
        state.finish(a, 1_002);
        assertNull(state.begin(a, epoch, 45_000, "replacement", false, 1_003));
    }

    @Test public void oldActionAndOldFinishCannotAffectNewCall() {
        IncomingCallState state = new IncomingCallState();
        state.begin(a, epoch, 40_000, "token-a", false, 100);
        assertNotNull(state.begin(b, epoch + 1, 40_000, "token-b", true, 101));
        assertNull(state.accept(a, "token-a", 102));
        state.finish(a, 102);
        assertNotNull(state.match(b, "token-b", 102));
        assertNull(state.begin(a, epoch, 40_000, "token-a", false, 103));
    }

    @Test public void olderPushCannotReplaceNewerOrBoundIncoming() {
        IncomingCallState state = new IncomingCallState();
        state.begin(b, epoch + 2, 43_000, "token-b", false, 100);
        assertNull(state.begin(a, epoch + 1, 42_000, "token-a", false, 101));
        state.begin(b, epoch + 2, 43_000, "ignored", true, 102);
        assertNull(state.begin(a, epoch + 3, 44_000, "token-a", false, 103));
        assertNotNull(state.match(b, "token-b", 104));
    }

    @Test public void expiryIsMonotonicAndExpiredDuplicateCannotResurrect() {
        IncomingCallState state = new IncomingCallState();
        assertNull(state.begin(a, epoch, 45_001, "token", false, 100));
        assertNull(state.begin(a, epoch, 0, "token", false, 100));
        state.begin(a, epoch, 45_000, "token", false, 100);
        assertNull(state.accept(a, "token", 45_100));
        assertNull(state.begin(a, epoch, 45_000, "replacement", false, 45_101));
        state.begin(b, epoch + 1, 45_000, "token", false, 45_200);
        assertNull(state.accept(b, "token", -5_000));
    }

    @Test public void serverClockOffsetsDoNotChangeTheLocalLifetime() {
        for (long offset : new long[] {-120_000, -30_000, -17_000, 0, 17_000, 30_000, 120_000}) {
            IncomingCallState state = new IncomingCallState();
            var session = state.begin(a, epoch + offset, 45_000, "token", false, 100);
            assertNotNull(session);
            assertEquals(epoch + offset, session.expiresAt);
            assertEquals(44_000, IncomingCallState.remaining(session, 1_100));
            assertNotNull(state.accept(a, "token", 45_099));
            assertNull(state.match(a, "token", 45_100));
        }
    }

    @Test public void authoritativeBindCanOnlyShortenExistingDeadlineIncludingConsumedAction() {
        IncomingCallState state = new IncomingCallState();
        var session = state.begin(a, epoch, 45_000, "token", false, 100);
        state.accept(a, "token", 200);
        assertSame(session, state.begin(a, epoch, 4_000, "ignored", true, 1_100));
        assertEquals(5_100, session.deadline);
        assertTrue(session.bound && session.consumed);
        state.begin(a, epoch, 45_000, "ignored", false, 2_100);
        assertEquals(5_100, session.deadline);
        assertEquals(1_000, IncomingCallState.remaining(session, 4_100));
    }

    @Test public void serializedSessionRetainsRemainingLifetime() {
        IncomingCallState before = new IncomingCallState();
        var original = before.begin(a, epoch, 45_000, "token", true, 100);
        IncomingCallState restored = new IncomingCallState();
        restored.current = new IncomingCallState.Session(original.ref, original.expiresAt, original.deadline, original.token, original.bound, original.consumed);
        assertEquals(5_000, IncomingCallState.remaining(restored.match(a, "token", 40_100), 40_100));
        restored.begin(a, epoch, 45_000, "replacement", true, 40_100);
        assertEquals(45_100, restored.current.deadline);
        assertNull(restored.accept(a, "token", 45_100));
    }

    @Test public void malformedReferencesEpochsAndRetiredHistoryAreBounded() {
        IncomingCallState state = new IncomingCallState();
        assertNull(state.begin(null, epoch, 45_000, "token", false, 1));
        assertNull(state.begin("legacy-boolean", epoch, 45_000, "token", false, 1));
        assertNull(state.begin(a, 0, 45_000, "token", false, 1));
        assertNull(state.begin(a, Long.MAX_VALUE, 45_000, "token", false, 1));
        for (int index = 0; index < 80; index++) state.finish(String.format("%064x", index), 100);
        assertEquals(32, state.retired.size());
        state.prune(45_100);
        assertTrue(state.retired.isEmpty());
    }
}
