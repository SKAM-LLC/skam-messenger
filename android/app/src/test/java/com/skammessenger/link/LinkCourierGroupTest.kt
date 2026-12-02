package com.skammessenger.link

import org.junit.Assert.*
import org.junit.Test

/** Phones 2026-11-26: a group envelope a member's device said it kept is not handed to that device again (the group lane
 * tries a send again every few seconds while the server is away). */
class LinkCourierGroupTest {
    @Test fun aKeptGroupEnvelopeIsNotHandedAgain() {
        val handed=ArrayList<Set<Pair<String,String>>>()
        val a="A".repeat(42)+"E" to "d".repeat(21)+"A";val b="B".repeat(42)+"E" to "e".repeat(21)+"A"
        LinkCourier.near=setOf(a,b)
        LinkCourier.groupSink=LinkCourier.GroupSink { devices,_,_ -> handed.add(devices);devices.size }
        try {
            val id="g".repeat(21)+"A"
            assertEquals(2,LinkCourier.offerGroup(setOf(a,b),id,"{}","sig"))
            LinkCourier.groupDelivered(id,a.first,a.second)
            // Within the 5 s of the first hand-over nothing goes; the device that kept it is left out after that.
            assertEquals(0,LinkCourier.offerGroup(setOf(a,b),id,"{}","sig"))
            val other="h".repeat(21)+"A"
            LinkCourier.groupDelivered(other,a.first,a.second);LinkCourier.groupDelivered(other,b.first,b.second)
            assertEquals("both kept it: nothing to hand",0,LinkCourier.offerGroup(setOf(a,b),other,"{}","sig"))
            assertEquals(listOf(setOf(a,b)),handed)
        } finally { LinkCourier.groupSink=null;LinkCourier.near=emptySet() }
    }
}
