package com.skammessenger.spaces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.skammessenger.spaces.PayoutJournal.State
import com.skammessenger.spaces.Payroll.MICRO

class PayoutJournalTest {
    private val roles=listOf(Payroll.Role("r","Продавец",100*MICRO,1_000))
    private fun plan(vararg m:String)=Payroll.plan(roles,m.associateWith { "r" },emptyMap(),m.toList())
    private val tx1="a".repeat(64);private val tx2="b".repeat(64)

    @Test fun oneClickNeverPaysTwice() {
        val j=PayoutJournal()
        val made=j.plan("2026-10",plan("a","b").lines,listOf("id-000001","id-000002"))
        assertEquals(2,j.toSend().size)
        j.move(made[0].id,State.SENT,tx1);j.move(made[1].id,State.UNKNOWN)
        // The next click for the same month offers nobody: one went, the other may have.
        assertTrue(j.eligible("2026-10",plan("a","b")).isEmpty())
        assertThrows(PayoutJournal.Refused::class.java) { j.plan("2026-10",plan("a").lines,listOf("id-000003")) }
        // The unknown one is looked up, never resent.
        assertEquals(listOf(made[1].id,made[0].id).toSet(),j.toCheck().map { it.id }.toSet())
        assertTrue(j.toSend().isEmpty())
        // Next month is a new period.
        assertEquals(2,j.eligible("2026-11",plan("a","b")).size)
    }
    @Test fun theExpirationStaysWithItsTransaction() {
        val j=PayoutJournal()
        val (line)=j.plan("2026-10",plan("a").lines,listOf("id-000001"))
        assertThrows(PayoutJournal.Refused::class.java) { PayoutJournal(listOf(line.copy(exp=5))) } // no transaction, no expiration
        j.move(line.id,State.UNKNOWN,tx1,exp=1_000L)
        // Found later as sent: it keeps the expiration it was signed with (a later one never replaces it).
        assertEquals(1_000L,j.move(line.id,State.SENT,tx1,exp=9_000L).exp)
    }
    @Test fun aFailedLineMayBePaidAgain_andAnExtraOnlyOnPurpose() {
        val j=PayoutJournal()
        val (a)=j.plan("2026-10",plan("a").lines,listOf("id-000001"))
        j.move(a.id,State.FAILED)
        assertFalse(j.covered("2026-10","a"))
        val (again)=j.plan("2026-10",plan("a").lines,listOf("id-000002"))
        j.move(again.id,State.SENT,tx1);j.move(again.id,State.CONFIRMED)
        assertTrue(j.covered("2026-10","a"))
        val (extra)=j.plan("2026-10",plan("a").lines,listOf("id-000003"),extra=setOf("a"))
        assertTrue(extra.extra)
    }
    @Test fun linesOnlyMoveForward() {
        val j=PayoutJournal()
        val (a)=j.plan("2026-10",plan("a").lines,listOf("id-000001"))
        assertThrows(PayoutJournal.Refused::class.java) { j.move(a.id,State.CONFIRMED) } // never confirmed unsent
        assertThrows(PayoutJournal.Refused::class.java) { j.move(a.id,State.SENT) }      // sent needs its tx
        j.move(a.id,State.UNKNOWN)
        j.move(a.id,State.SENT,tx1)                                                    // found on the chain
        assertThrows(PayoutJournal.Refused::class.java) { j.move(a.id,State.CONFIRMED,tx2) } // another tx: refused
        j.move(a.id,State.CONFIRMED)
        assertThrows(PayoutJournal.Refused::class.java) { j.move(a.id,State.FAILED) }   // settled never changes
        assertEquals(tx1,j.entries.single().tx)
    }
    @Test fun badRecordsAreRefused() {
        val ok=PayoutJournal.Entry("id-000001","2026-10","a",1,State.PLANNED)
        PayoutJournal(listOf(ok))
        for(bad in listOf(ok.copy(id="x"),ok.copy(period="2026-13"),ok.copy(period="26-10"),ok.copy(amount=0),ok.copy(member=""),
                ok.copy(state=State.SENT),ok.copy(tx="zz")))
            assertThrows(PayoutJournal.Refused::class.java) { PayoutJournal(listOf(bad)) }
        assertThrows(PayoutJournal.Refused::class.java) { PayoutJournal(listOf(ok,ok)) }
        val j=PayoutJournal(listOf(ok))
        assertThrows(PayoutJournal.Refused::class.java) { j.plan("2026-11",plan("b").lines,listOf("id-000001")) } // id used
        assertThrows(PayoutJournal.Refused::class.java) { j.plan("2026-11",plan("b","c").lines,listOf("id-000009","id-000009")) }
        val twice=plan("b").lines.single()
        assertThrows(PayoutJournal.Refused::class.java) { j.plan("2026-11",listOf(twice,twice),listOf("id-000010","id-000011")) }
    }
}
