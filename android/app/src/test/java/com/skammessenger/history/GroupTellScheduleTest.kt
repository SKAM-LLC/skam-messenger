package com.skammessenger.history

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupTellScheduleTest {
    @Test fun tellsAtTheFirstPassThenEveryIntervalAndAtOnceWhenAskedOrUnfinished() {
        val s=GroupTellSchedule(600_000)
        assertTrue(s.due(1_000));assertTrue(s.done(true))
        assertFalse(s.due(2_000));assertFalse(s.due(600_999))
        assertTrue(s.due(601_000));s.done(true)
        // The account's device list changed: the next pass tells however recently it did, once.
        s.soon();assertTrue(s.due(601_001));s.done(true);assertFalse(s.due(601_002))
        // A call that used its whole budget: the next pass tells the rest.
        assertTrue(s.due(1_300_000));assertFalse(s.done(false));assertTrue(s.due(1_300_001));s.done(true);assertFalse(s.due(1_300_002))
        // Asked while a call runs: the pass after it tells again.
        assertTrue(s.due(2_000_000));s.soon();s.done(true);assertTrue(s.due(2_000_001));s.done(true);assertFalse(s.due(2_000_002))
    }

    @Test fun anUnfinishedPacedCallTellsAgainOnlyAfterItsPaceAndAskingStillWins() {
        val s=GroupTellSchedule(3_600_000)
        assertTrue(s.due(10_000));assertFalse(s.done(false,60_000))
        assertFalse(s.due(10_001));assertFalse(s.due(69_999));assertTrue(s.due(70_000));s.done(true)
        assertFalse(s.due(70_001))
        // An add while paced: the next pass tells at once.
        assertTrue(s.due(3_670_000));s.done(false,60_000);s.soon();assertTrue(s.due(3_670_001))
    }

    @Test fun anUnfinishedCallIsOwedUntilOneFinishes() {
        // Emulators 2026-11-04: the lane rests and comes back for it instead of waiting for an unrelated wake.
        val s=GroupTellSchedule(300_000)
        assertFalse(s.owed)
        assertTrue(s.due(1_000));s.done(false,15_000);assertTrue(s.owed)
        assertFalse(s.due(2_000));assertTrue(s.owed)
        assertTrue(s.due(16_000));s.done(true);assertFalse(s.owed)
    }
}
