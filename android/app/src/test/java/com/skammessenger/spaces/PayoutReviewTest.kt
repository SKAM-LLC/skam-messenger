package com.skammessenger.spaces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.skammessenger.spaces.Payroll.MICRO

class PayoutReviewTest {
    private val ann="A".repeat(43);private val bob="B".repeat(43);private val cat="C".repeat(43)
    private val tA="TW1dU4L3eNm7Lw8WvieLKEHpXWAussRG9Z";private val tB="TJRyWwFs9wTFGZg3JbrVriFbNfCug5tDeC";private val own="TQrY8tryqsYVCYS3MFbtffiPp2ccyn4STm"
    private val plan=Payroll.Plan(listOf(Payroll.Line(ann,"r",800*MICRO,0,0,800*MICRO),Payroll.Line(bob,"r",500*MICRO,0,0,500*MICRO),
        Payroll.Line(cat,"r",100*MICRO,0,0,100*MICRO)),1_400*MICRO)

    @Test fun readyWhenAddressesAndFundsAreThere() {
        val r=PayoutReview.review(plan,mapOf(ann to tA,bob to tB),{ 13_000_000L },2_000*MICRO,100_000_000L,own)
        assertEquals(listOf(ann,bob),r.lines.map { it.member });assertEquals(listOf(cat),r.noAddress)
        assertEquals(1_300*MICRO,r.totalUsdt);assertEquals(26_000_000L,r.totalFeeSun)
        assertTrue(r.ready)
    }
    @Test fun shortOfUsdtOrFees() {
        val r=PayoutReview.review(plan,mapOf(ann to tA,bob to tB),{ 13_000_000L },1_000*MICRO,20_000_000L,own)
        assertEquals(300*MICRO,r.usdtShort);assertEquals(6_000_000L,r.feeShort);assertFalse(r.ready)
        assertFalse(PayoutReview.review(plan,emptyMap(),{ 0 },10_000*MICRO,10_000_000_000L,own).ready) // nobody can be paid
    }
    @Test fun refused() {
        assertThrows(Payroll.Invalid::class.java) { PayoutReview.review(plan,mapOf(ann to tA,bob to tA),{ 1 },0,0,own) }
        assertThrows(Payroll.Invalid::class.java) { PayoutReview.review(plan,mapOf(ann to own),{ 1 },0,0,own) }
        assertThrows(Payroll.Invalid::class.java) { PayoutReview.review(plan,mapOf(ann to tA),{ -1 },0,0,own) }
        // A malformed address is no address.
        assertEquals(listOf(ann,bob,cat),PayoutReview.review(plan,mapOf(ann to "0xabc"),{ 1 },0,0,own).noAddress)
    }
}
