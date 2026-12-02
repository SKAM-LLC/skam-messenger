package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** GroupRights against server/group-permissions-v2.js adminMay (the same bits). */
class GroupRightsTest {
    @Test fun theOwnerMayEverythingAndAPlainMemberNothing() {
        assertTrue(GroupRights.may("o","o",listOf("a"),mapOf("o" to 0),GroupRights.REMOVE))
        assertFalse(GroupRights.may("m","o",listOf("a"),null,GroupRights.DELETE))
    }
    @Test fun anAdministratorWithoutTheOwnersChoiceMayEverything() =
        assertTrue(GroupRights.LIST.all { (bit,_) -> GroupRights.may("a","o",listOf("a"),emptyMap(),bit) })
    @Test fun anAdministratorMayOnlyWhatTheOwnerLeft() {
        val rights=mapOf("a" to (GroupRights.ALL and GroupRights.REMOVE.inv()))
        assertFalse(GroupRights.may("a","o",listOf("a"),rights,GroupRights.REMOVE))
        assertTrue(GroupRights.may("a","o",listOf("a"),rights,GroupRights.CLEAR))
    }
    @Test fun theBitsAreTheServers() {
        assertEquals(listOf(1,2,4,8,16,32),GroupRights.LIST.map { it.first });assertEquals(63,GroupRights.ALL)
    }
}
