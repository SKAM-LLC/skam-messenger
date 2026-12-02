package com.skammessenger.spaces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.skammessenger.spaces.PayoutJournal.Entry
import com.skammessenger.spaces.PayoutJournal.State

class PayrollMergeTest {
    private val space="S".repeat(22)
    private val tx="a".repeat(64)
    private fun line(id:String,state:State,tx:String?=null,member:String="m1",dev:String?="d1",exp:Long?=null)=
        Entry(id,"2026-10",member,5,state,tx,false,exp,dev)
    private fun book(at:Long,salary:Long)=PayrollBook(space,mapOf("r" to PayrollBook.Terms(salary,0)),emptyMap(),at)

    @Test fun aPhoneLearnsWhatTheOtherPaid_andNeverOffersItAgain() {
        val here=book(1,10) to PayoutJournal()
        val there=book(2,20) to PayoutJournal(listOf(line("id-000001",State.SENT,tx)))
        val (b,j)=PayrollMerge.merge(here,there)
        assertEquals(20L,b.terms.getValue("r").salary) // set later there
        assertTrue(j.covered("2026-10","m1"))
    }
    @Test fun aLineKeepsItsLaterState_andWhatEitherKnows() {
        val here=book(5,10) to PayoutJournal(listOf(line("id-000001",State.UNKNOWN,tx,exp=99)))
        val there=book(1,20) to PayoutJournal(listOf(line("id-000001",State.CONFIRMED,tx)))
        val (b,j)=PayrollMerge.merge(here,there)
        assertEquals(10L,b.terms.getValue("r").salary) // set later here
        val e=j.entries.single()
        assertEquals(State.CONFIRMED,e.state);assertEquals(tx,e.tx);assertEquals(99L,e.exp)
        // Never backwards: an older word from the other phone changes nothing.
        assertEquals(State.CONFIRMED,PayrollMerge.merge(book(5,10) to j,book(1,20) to PayoutJournal(listOf(line("id-000001",State.PLANNED)))).second.entries.single().state)
    }
    @Test fun confirmedBeatsFailed_andADifferentLineUnderOneIdStaysOurs() {
        val ok=PayrollMerge.merge(book(1,1) to PayoutJournal(listOf(line("id-000001",State.FAILED,tx))),book(1,1) to PayoutJournal(listOf(line("id-000001",State.CONFIRMED,tx))))
        assertEquals(State.CONFIRMED,ok.second.entries.single().state)
        val other=PayrollMerge.merge(book(1,1) to PayoutJournal(listOf(line("id-000001",State.PLANNED))),book(1,1) to PayoutJournal(listOf(line("id-000001",State.SENT,tx,member="m2"))))
        assertEquals(State.PLANNED,other.second.entries.single().state)
        val otherTx=PayrollMerge.merge(book(1,1) to PayoutJournal(listOf(line("id-000001",State.UNKNOWN,tx))),book(1,1) to PayoutJournal(listOf(line("id-000001",State.CONFIRMED,"b".repeat(64)))))
        assertEquals(State.UNKNOWN,otherTx.second.entries.single().state)
    }
    @Test fun aFailedWordWithoutTransactionNeverUndoesOneInFlightHere() {
        val here=book(1,1) to PayoutJournal(listOf(line("id-000001",State.UNKNOWN,tx)))
        val there=book(1,1) to PayoutJournal(listOf(line("id-000001",State.FAILED)))
        assertEquals(State.UNKNOWN,PayrollMerge.merge(here,there).second.entries.single().state)
    }
    @Test fun nothingKeptHereLearnsAll_andTheOrderKeepsOursFirst() {
        val there=book(3,3) to PayoutJournal(listOf(line("id-000002",State.PLANNED,dev="d2")))
        assertEquals(there,PayrollMerge.merge(null,there))
        val both=PayrollMerge.merge(book(1,1) to PayoutJournal(listOf(line("id-000001",State.SENT,tx))),there)
        assertEquals(listOf("id-000001","id-000002"),both.second.entries.map { it.id })
        assertEquals("d2",both.second.entries[1].dev)
    }
}
