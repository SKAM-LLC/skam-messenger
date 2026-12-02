package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.ratchet.DmV2Refusal
import com.skammessenger.ratchet.DmV2TransportFailure
import com.skammessenger.ratchet.GroupRosterRefused
import com.skammessenger.ratchet.GroupV2ReadFailure
import com.skammessenger.ratchet.GroupV2ReadRefused
import com.skammessenger.ratchet.GroupV2WriteRefused

/** Pure JVM tests of how a group membership step goes on after a failure (NativeDmRuntime.maintainGroupMemberships). */
class DmMembershipFailureTest {
    private fun of(e: Exception, waiting: String? = null) = DmMembershipFailure.of(e, waiting)

    @Test fun theServersNotYetWaitsInEveryShapeItArrives() {
        for (e in listOf(GroupV2ReadRefused("Not a member"), DmV2Refusal("Not a member"), GroupV2WriteRefused("Not a member")))
            assertEquals(DmMembershipFailure.WAIT, of(e, waiting = "Not a member"))
        // Without a "not yet" for the step the same answer is final.
        assertEquals(DmMembershipFailure.DROP, of(GroupV2ReadRefused("Not a member")))
    }

    @Test fun transientServerAnswersAreTriedAgain() {
        for (error in DmMembershipFailure.TRANSIENT) {
            assertEquals(error, DmMembershipFailure.RETRY, of(GroupV2WriteRefused(error)))
            assertEquals(error, DmMembershipFailure.RETRY, of(DmV2Refusal(error)))
        }
    }

    @Test fun finalServerAnswersARefusedChainOrAMissingRecordDropTheStep() {
        for (e in listOf(GroupV2ReadRefused("Group not found"), GroupV2ReadRefused("Not the owner"), DmV2Refusal("Not the owner"),
            GroupV2WriteRefused("invite_missing"), GroupV2WriteRefused("invite_expired"), GroupV2WriteRefused("group_closed"),
            GroupRosterRefused("root"), VaultException(VaultError.UNAVAILABLE)))
            assertEquals(e.toString(), DmMembershipFailure.DROP, of(e, waiting = "Not a member"))
    }

    @Test fun anythingElseIsTriedAgainWithoutHoldingUpTheQueue() {
        for (e in listOf(GroupV2ReadFailure("reply"), GroupV2ReadFailure("wire:shape"), VaultException(VaultError.CONFLICT),
            VaultException(VaultError.STALE), VaultException(VaultError.FULL), IllegalStateException("x")))
            assertEquals(e.toString(), DmMembershipFailure.RETRY, of(e))
    }

    @Test fun aNetworkFailureOrALockedDamagedOrForeignVaultEndsTheRound() {
        for (e in listOf(DmV2TransportFailure("down"), VaultException(VaultError.LOCKED), VaultException(VaultError.CORRUPT),
            VaultException(VaultError.WRONG_SCOPE), VaultException(VaultError.PROTECTED))) {
            try { of(e); fail("$e did not end the round") } catch (thrown: Exception) { assertSame(e, thrown) }
        }
    }
}
