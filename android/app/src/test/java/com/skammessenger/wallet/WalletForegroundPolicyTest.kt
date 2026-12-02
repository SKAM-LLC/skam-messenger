package com.skammessenger.wallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletForegroundPolicyTest {
    private class FakeClock(var time: Long = 0L) {
        fun policy() = WalletForegroundPolicy { time }
    }

    private fun assertTerminal(policy: WalletForegroundPolicy) {
        assertFalse(policy.eligible())
        assertFalse(policy.visible())
        assertFalse(policy.started())
        assertFalse(policy.beginPrompt())
        assertFalse(policy.endPrompt())
        assertFalse(policy.stopped())
    }

    @Test fun foregroundRequiresStartAndHasNoImplicitPromptDeadline() {
        val clock = FakeClock()
        val policy = clock.policy()
        assertFalse(policy.eligible())
        assertFalse(policy.visible())
        assertTrue(policy.started())
        clock.time = 180_000L
        assertTrue(policy.eligible())
        assertTrue(policy.visible())
    }

    @Test fun ordinaryStopIsTerminalEvenBeforeStartOrAfterDuplicateStarts() {
        for (startCount in 0..2) {
            val policy = FakeClock().policy()
            repeat(startCount) { assertTrue(policy.started()) }
            assertFalse(policy.stopped())
            assertTerminal(policy)
        }
    }

    @Test fun explicitPromptSurvivesStopOnlyUntilNinetySecondsFromBegin() {
        val clock = FakeClock(1_000L)
        val policy = clock.policy()
        assertTrue(policy.started())
        assertTrue(policy.beginPrompt())
        clock.time = 31_000L
        assertTrue(policy.stopped())
        assertFalse(policy.visible())
        clock.time = 90_999L
        assertTrue(policy.eligible())
        clock.time = 91_000L
        assertFalse(policy.eligible())
        assertTerminal(policy)
    }

    @Test fun exactPromptDeadlineTerminatesEvenWhileVisibleOnEveryEntryPoint() {
        val observations: List<(WalletForegroundPolicy) -> Boolean> = listOf(
            { it.started() }, { it.stopped() }, { it.beginPrompt() },
            { it.endPrompt() }, { it.eligible() }, { it.visible() },
        )
        for (observe in observations) {
            val clock = FakeClock(10L)
            val policy = clock.policy()
            assertTrue(policy.started())
            assertTrue(policy.beginPrompt())
            clock.time = 90_009L
            assertTrue(policy.eligible())
            assertTrue(policy.visible())
            clock.time = 90_010L
            assertFalse(observe(policy))
            assertTerminal(policy)
        }
    }

    @Test fun duplicatePromptAndForegroundCallbacksCannotRenewOriginalDeadline() {
        val clock = FakeClock()
        val policy = clock.policy()
        assertTrue(policy.started())
        assertTrue(policy.beginPrompt())
        clock.time = 60_000L
        assertTrue(policy.started())
        assertFalse(policy.beginPrompt())
        clock.time = 90_000L
        assertFalse(policy.started())
        assertTerminal(policy)
    }

    @Test fun promptCompletionAfterForegroundReturnClearsDeadlineButCannotBeRepeated() {
        val clock = FakeClock()
        val policy = clock.policy()
        assertTrue(policy.started())
        assertTrue(policy.beginPrompt())
        assertTrue(policy.stopped())
        clock.time = 89_999L
        assertTrue(policy.started())
        assertTrue(policy.endPrompt())
        clock.time = 180_000L
        assertTrue(policy.eligible())
        assertTrue(policy.visible())
        assertFalse(policy.beginPrompt())
        assertFalse(policy.stopped())
        assertTerminal(policy)
    }

    @Test fun endWithoutActivePromptTerminatesBeforeStartWhileVisibleAndAfterCompletion() {
        for (phase in 0..2) {
            val policy = FakeClock().policy()
            if (phase == 0) assertFalse(policy.beginPrompt())
            if (phase > 0) assertTrue(policy.started())
            if (phase == 2) {
                assertTrue(policy.beginPrompt())
                assertTrue(policy.endPrompt())
            }
            assertFalse(policy.endPrompt())
            assertTerminal(policy)
        }
    }

    @Test fun promptResultBeforeForegroundReturnTerminatesInsteadOfClearingDeadline() {
        val clock = FakeClock()
        val policy = clock.policy()
        assertTrue(policy.started())
        assertTrue(policy.beginPrompt())
        assertTrue(policy.stopped())
        clock.time = 1L
        assertFalse(policy.endPrompt())
        assertTerminal(policy)
    }

    @Test fun negativeClockAtAdmissionOrDuringPromptTerminatesPermanently() {
        for (initialTime in listOf(-1L, Long.MIN_VALUE, 0L)) {
            val clock = FakeClock(initialTime)
            val policy = clock.policy()
            if (initialTime < 0L) {
                assertFalse(policy.started())
            } else {
                assertTrue(policy.started())
                assertTrue(policy.beginPrompt())
                clock.time = -1L
                assertFalse(policy.eligible())
            }
            clock.time = 1L
            assertTerminal(policy)
        }
    }

    @Test fun reversedPositiveClockTerminatesOnEveryEntryPointAndCannotRecover() {
        val observations: List<(WalletForegroundPolicy) -> Boolean> = listOf(
            { it.started() }, { it.stopped() }, { it.beginPrompt() },
            { it.endPrompt() }, { it.eligible() }, { it.visible() },
        )
        for (observe in observations) {
            val clock = FakeClock(1_000L)
            val policy = clock.policy()
            assertTrue(policy.started())
            assertTrue(policy.beginPrompt())
            clock.time = 2_000L
            assertTrue(policy.eligible())
            clock.time = 1_999L
            assertFalse(observe(policy))
            clock.time = 2_001L
            assertTerminal(policy)
        }
    }

    @Test fun promptDeadlineAcceptsLargestSafeTimestampAndRejectsOverflow() {
        val clock = FakeClock(Long.MAX_VALUE - 90_000L)
        val policy = clock.policy()
        assertTrue(policy.started())
        assertTrue(policy.beginPrompt())
        clock.time = Long.MAX_VALUE - 1L
        assertTrue(policy.eligible())
        clock.time = Long.MAX_VALUE
        assertFalse(policy.eligible())
        assertTerminal(policy)

        for (time in listOf(Long.MAX_VALUE - 89_999L, Long.MAX_VALUE)) {
            val overflowPolicy = FakeClock(time).policy()
            assertTrue(overflowPolicy.started())
            assertFalse(overflowPolicy.beginPrompt())
            assertTerminal(overflowPolicy)
        }
    }

    @Test fun closeRevokesUnstartedForegroundAndBackgroundPromptSessionsPermanently() {
        for (phase in 0..3) {
            val clock = FakeClock()
            val policy = clock.policy()
            if (phase > 0) assertTrue(policy.started())
            if (phase > 1) assertTrue(policy.beginPrompt())
            if (phase > 2) assertTrue(policy.stopped())
            policy.close()
            policy.close()
            clock.time = 1L
            assertTerminal(policy)
        }
    }
}
