package com.skammessenger.spaces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceMeshTest {
    private fun a(c:Char)=c.toString().repeat(43)

    @Test fun exactlyOneSideOffers() {
        val all=('A'..'H').map(::a)
        var offers=0
        for(x in all) for(y in all) if(x!=y && VoiceMesh.offers(x,y))offers++
        assertEquals(all.size*(all.size-1)/2,offers) // one offer per pair
    }
    @Test fun joiningConnectsToEveryone() {
        val me=a('C')
        val p=VoiceMesh.plan(me,listOf(a('A'),a('B'),me,a('D'),a('E')),emptyList())
        assertEquals(listOf(a('D'),a('E')),p.offer)   // C sorts before D and E
        assertEquals(listOf(a('A'),a('B')),p.await)   // A and B offer to C
        assertTrue(p.close.isEmpty())
    }
    @Test fun leavingCloses_andNothingTwice() {
        val me=a('C')
        val p=VoiceMesh.plan(me,listOf(a('A'),me),listOf(a('A'),a('B')))
        assertEquals(listOf(a('B')),p.close);assertTrue(p.offer.isEmpty() && p.await.isEmpty())
    }
    @Test fun eightAtMost() {
        val seven=('A'..'G').map(::a)
        assertTrue(VoiceMesh.mayJoin(a('H'),seven))
        assertFalse(VoiceMesh.mayJoin(a('I'),seven+a('H')))
        assertTrue(VoiceMesh.mayJoin(a('H'),seven+a('H'))) // already in
        // More announced than the limit: only seven peers are ever connected.
        val p=VoiceMesh.plan(a('A'),('A'..'Z').map(::a),emptyList())
        assertEquals(7,p.offer.size+p.await.size)
    }
    @Test fun malformedIgnored() {
        val p=VoiceMesh.plan(a('A'),listOf("x",a('B'),a('A')),emptyList())
        assertEquals(listOf(a('B')),p.offer)
    }
}
