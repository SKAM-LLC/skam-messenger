package com.skammessenger.spaces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import com.skammessenger.spaces.Payroll.MICRO
import com.skammessenger.spaces.Payroll.Role

class PayrollTest {
    private val seller=Role("seller","Продавец",500*MICRO,1_000)   // 500 USDT + 10 %
    private val manager=Role("manager","Менеджер",1_200*MICRO,250) // 1 200 USDT + 2.5 %
    private val intern=Role("intern","Стажёр",0,0)

    @Test fun salaryPlusShareOfSales() {
        val p=Payroll.plan(listOf(seller,manager),mapOf("a" to "seller","b" to "manager"),mapOf("a" to 3_000*MICRO,"b" to 10_000*MICRO),listOf("a","b"))
        assertEquals(listOf(800*MICRO,1_450*MICRO),p.lines.map { it.total })
        assertEquals(300*MICRO,p.lines[0].bonus)
        assertEquals(2_250*MICRO,p.total)
    }
    @Test fun noSalesIsTheSalaryAlone_andNothingToPayIsLeftOut() {
        val p=Payroll.plan(listOf(seller,intern),mapOf("a" to "seller","c" to "intern"),emptyMap(),listOf("a","c"))
        assertEquals(listOf("a"),p.lines.map { it.member })
        assertEquals(500*MICRO,p.total)
    }
    @Test fun fractionsAreDroppedNeverRoundedUp() {
        // 0.000001 USDT of sales at 10 %: 0.0000001 -> 0.
        val p=Payroll.plan(listOf(seller),mapOf("a" to "seller"),mapOf("a" to 1L),listOf("a"))
        assertEquals(0L,p.lines[0].bonus)
        // 333.333333 * 2.5 % = 8.333333325 -> 8.333333
        val q=Payroll.plan(listOf(manager),mapOf("b" to "manager"),mapOf("b" to 333_333_333L),listOf("b"))
        assertEquals(8_333_333L,q.lines[0].bonus)
    }
    @Test fun theWholePlanIsRefusedNeverAPart() {
        val roles=listOf(seller)
        assertThrows(Payroll.Invalid::class.java) { Payroll.plan(roles,mapOf("a" to "seller"),emptyMap(),listOf("a","a")) }
        assertThrows(Payroll.Invalid::class.java) { Payroll.plan(roles,mapOf("a" to "seller"),emptyMap(),listOf("a","x")) }
        assertThrows(Payroll.Invalid::class.java) { Payroll.plan(roles,mapOf("a" to "boss"),emptyMap(),listOf("a")) }
        assertThrows(Payroll.Invalid::class.java) { Payroll.plan(roles,mapOf("a" to "seller"),mapOf("a" to -1L),listOf("a")) }
        assertThrows(Payroll.Invalid::class.java) { Payroll.plan(roles,mapOf("a" to "seller"),mapOf("a" to Payroll.MAX_SALES+1),listOf("a")) }
        assertThrows(Payroll.Invalid::class.java) { Payroll.plan(listOf(seller,seller),mapOf("a" to "seller"),emptyMap(),listOf("a")) }
        assertThrows(Payroll.Invalid::class.java) { Payroll.plan(listOf(seller.copy(shareBp=10_001)),mapOf("a" to "seller"),emptyMap(),listOf("a")) }
        assertThrows(Payroll.Invalid::class.java) { Payroll.plan(listOf(seller.copy(salary=Payroll.MAX_SALARY+1)),mapOf("a" to "seller"),emptyMap(),listOf("a")) }
        assertThrows(Payroll.Invalid::class.java) { Payroll.plan(roles,emptyMap(),emptyMap(),List(Payroll.MAX_PEOPLE+1) { "m$it" }) }
    }
    @Test fun limitsCannotOverflow() {
        val top=Role("top","Топ",Payroll.MAX_SALARY,Payroll.MAX_SHARE_BP)
        val people=List(Payroll.MAX_PEOPLE) { "m$it" }
        val p=Payroll.plan(listOf(top),people.associateWith { "top" },people.associateWith { Payroll.MAX_SALES },people)
        assertEquals(Payroll.MAX_PEOPLE*(Payroll.MAX_SALARY+Payroll.MAX_SALES),p.total)
    }
    @Test fun amountsAsPeopleTypeThem() {
        assertEquals(1_234_500_000L,Payroll.parse("1234.5"))
        assertEquals(1_234_500_000L,Payroll.parse("1 234,50"))
        assertEquals(1L,Payroll.parse("0.000001"))
        assertEquals(0L,Payroll.parse("0"))
        assertNull(Payroll.parse("0.0000001"))
        assertNull(Payroll.parse("-5"))
        assertNull(Payroll.parse("1e5"))
        assertNull(Payroll.parse(""))
        assertNull(Payroll.parse("12.3.4"))
        assertNull(Payroll.parse("2000000",Payroll.MAX_SALARY))
        assertEquals("1 234,5",Payroll.format(1_234_500_000L))
        assertEquals("0,000001",Payroll.format(1L))
        assertEquals("800",Payroll.format(800*MICRO))
    }
}
