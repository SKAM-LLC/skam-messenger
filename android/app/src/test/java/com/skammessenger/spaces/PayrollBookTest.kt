package com.skammessenger.spaces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.skammessenger.spaces.Payroll.MICRO
import com.skammessenger.spaces.SpaceManifest.Channel
import com.skammessenger.spaces.SpaceManifest.Kind
import com.skammessenger.spaces.SpaceManifest.Role

class PayrollBookTest {
    private fun acct(c:Char)=c.toString().repeat(43)
    private val boss=acct('O');private val ann=acct('A');private val bob=acct('B')
    private val space="S".repeat(22)
    private val manifest=SpaceManifest(1,"https://app.skammessenger.com:8443",space,boss,1,null,"Магазин",
        listOf(Role("sales","Продавцы",0),Role("mgr","Менеджеры",0)),listOf(Channel("general",101,"Общий",Kind.TEXT,emptyList())),
        mapOf(ann to "sales",bob to "mgr"),1).validate()
    private val book=PayrollBook.empty(space).withTerms("sales",PayrollBook.Terms(500*MICRO,1_000)).withTerms("mgr",PayrollBook.Terms(1_200*MICRO,0))

    @Test fun oneClickForTheMonth() {
        val b=book.withSales("2026-10",ann,3_000*MICRO)
        val p=b.plan(manifest,"2026-10",listOf(ann,bob),PayoutJournal())
        assertEquals(listOf(800*MICRO,1_200*MICRO),p.lines.map { it.total })
        assertEquals(2_000*MICRO,p.total)
    }
    @Test fun alreadyPaidAreLeftOut() {
        val j=PayoutJournal()
        val first=book.plan(manifest,"2026-10",listOf(ann),j)
        j.plan("2026-10",first.lines,listOf("id-000001"))
        val again=book.plan(manifest,"2026-10",listOf(ann,bob),j)
        assertEquals(listOf(bob),again.lines.map { it.member })
        assertEquals(listOf(ann,bob),book.plan(manifest,"2026-10",listOf(ann,bob),j,extra=setOf(ann)).lines.map { it.member })
    }
    @Test fun aRoleWithoutTermsIsPaidNothing() {
        val p=PayrollBook.empty(space).plan(manifest,"2026-10",listOf(ann,bob),PayoutJournal())
        assertTrue(p.lines.isEmpty())
    }
    @Test fun salesKeptForTwoYears() {
        var b=book
        for(i in 0 until 30) b=b.withSales("%04d-%02d".format(2024+i/12,i%12+1),ann,MICRO)
        assertEquals(PayrollBook.MAX_PERIODS,b.sales.size)
        assertEquals("2024-07",b.sales.keys.min())
        assertTrue(b.withSales("2026-06",ann,0).sales["2026-06"]==null)
    }
    @Test fun theWindowOfThreeMonths() {
        assertEquals("2025-12",PayrollBook.shift("2026-01",-1));assertEquals("2026-01",PayrollBook.shift("2025-12",1))
        assertEquals("2026-08",PayrollBook.windowStart("2026-10"))
        book.plan(manifest,"2026-08",listOf(ann),PayoutJournal(),current="2026-10")
        assertThrows(Payroll.Invalid::class.java) { book.plan(manifest,"2026-07",listOf(ann),PayoutJournal(),current="2026-10") } // too old
        assertThrows(Payroll.Invalid::class.java) { book.plan(manifest,"2026-11",listOf(ann),PayoutJournal(),current="2026-10") } // ahead
    }
    @Test fun refused() {
        assertThrows(Payroll.Invalid::class.java) { book.plan(manifest,"2026-10",listOf(boss),PayoutJournal()) }        // the owner itself
        assertThrows(Payroll.Invalid::class.java) { book.plan(manifest,"2026-10",listOf(acct('X')),PayoutJournal()) }   // not a member
        assertThrows(Payroll.Invalid::class.java) { book.plan(manifest.copy(space="T".repeat(22)),"2026-10",listOf(ann),PayoutJournal()) }
        assertThrows(Payroll.Invalid::class.java) { book.plan(manifest,"2026-13",listOf(ann),PayoutJournal()) }
        assertThrows(Payroll.Invalid::class.java) { book.withTerms("sales",PayrollBook.Terms(-1,0)) }
        assertThrows(Payroll.Invalid::class.java) { book.withSales("2026-10",ann,Payroll.MAX_SALES+1) }
        assertThrows(Payroll.Invalid::class.java) { book.withSales("10-2026",ann,1) }
    }
}
