package com.skammessenger.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Links without the internet (stage 1 step 2b): two phones holding the same halves prove the same key to each other, and
 * nothing else matches. */
class LinkProofTest {
    private fun bytes(seed:Int,n:Int)=ByteArray(n) { (seed*31+it*7).toByte() }

    @Test fun pairKeyIsTheSameOnBothPhones() {
        val a=bytes(1,32);val b=bytes(2,32)
        assertArrayEquals(LinkProof.pairKey(a,b),LinkProof.pairKey(b,a))
        assertEquals(32,LinkProof.pairKey(a,b).size)
        assertFalse(LinkProof.pairKey(a,b).contentEquals(LinkProof.pairKey(a,bytes(3,32))))
    }

    @Test fun eachSideFindsTheOtherByItsTag() {
        val key=LinkProof.pairKey(bytes(1,32),bytes(2,32));val token=bytes(9,4)
        val n1=bytes(4,LinkProof.NONCE);val n2=bytes(5,LinkProof.NONCE)
        // Both sides build the same transcript; their roles differ.
        assertArrayEquals(LinkProof.transcript(n1,n2,token),LinkProof.transcript(n2,n1,token))
        val r1=LinkProof.role(n1,n2);val r2=LinkProof.role(n2,n1)
        assertEquals(3,r1+r2)
        val t=LinkProof.transcript(n1,n2,token)
        val sent1=LinkProof.tag(key,r1,t);val sent2=LinkProof.tag(key,r2,t)
        assertEquals(LinkProof.TAG,sent1.size)
        // Side 2 expects side 1's tag in role 3-r2 = r1: the same bytes.
        assertArrayEquals(sent1,LinkProof.tag(key,3-r2,t))
        assertArrayEquals(sent2,LinkProof.tag(key,3-r1,t))
        // A tag of one role is not the other's (a reflected PROOF identifies nobody).
        assertFalse(sent1.contentEquals(sent2))
    }

    @Test fun anAnswerOpensOnlyForTheHalfItWasSealedFor() {
        val mine=bytes(1,32);val theirs=bytes(2,32);val token=bytes(9,4)
        val n1=bytes(4,LinkProof.NONCE);val n2=bytes(5,LinkProof.NONCE)
        val t=LinkProof.transcript(n1,n2,token);val r1=LinkProof.role(n1,n2);val r2=LinkProof.role(n2,n1)
        // Side 1 (it has side 2's half) seals its own; side 2 opens it with its own half in side 1's role.
        val entry=LinkProof.answer(mine,theirs,r1,t)
        assertEquals(LinkProof.ANSWER,entry.size)
        assertFalse(entry.copyOf(32).contentEquals(mine))
        assertArrayEquals(mine,LinkProof.openAnswer(entry,theirs,3-r2,t))
        // Both phones then hold the same pair key.
        assertArrayEquals(LinkProof.pairKey(mine,theirs),LinkProof.pairKey(theirs,LinkProof.openAnswer(entry,theirs,r1,t)!!))
        // Another half, another connection, a reflected role or a changed byte open nothing.
        assertEquals(null,LinkProof.openAnswer(entry,bytes(3,32),r1,t))
        assertEquals(null,LinkProof.openAnswer(entry,theirs,r1,LinkProof.transcript(n1,n2,bytes(10,4))))
        assertEquals(null,LinkProof.openAnswer(entry,theirs,r2,t))
        assertEquals(null,LinkProof.openAnswer(entry.copyOf().also { it[0]=(it[0]+1).toByte() },theirs,r1,t))
    }

    @Test fun anInPersonCodeOpensOnlyWithItsSecretAndRole() {
        val secret=bytes(7,32);val half=bytes(8,32);val token=bytes(9,4)
        val account="A".repeat(42)+"E";val device="B".repeat(21)+"Q"
        val n1=bytes(4,LinkProof.NONCE);val n2=bytes(5,LinkProof.NONCE)
        val t=LinkProof.transcript(n1,n2,token);val r1=LinkProof.role(n1,n2);val r2=LinkProof.role(n2,n1)
        val sealed=LinkProof.sealPair(secret,r1,t,account,device,half)
        assertEquals(LinkProof.PAIRED,sealed.size)
        val o=LinkProof.openPair(secret,3-r2,t,sealed)!!
        assertEquals(account,o.account);assertEquals(device,o.device);assertArrayEquals(half,o.half)
        assertEquals(null,LinkProof.openPair(bytes(6,32),r1,t,sealed))
        assertEquals(null,LinkProof.openPair(secret,r2,t,sealed))
        assertEquals(null,LinkProof.openPair(secret,r1,LinkProof.transcript(n1,n2,bytes(10,4)),sealed))
        assertEquals(null,LinkProof.openPair(secret,r1,t,sealed.copyOf().also { it[5]=(it[5]+1).toByte() }))
    }

    @Test fun aTagIsBoundToItsConnectionAndKey() {
        val key=LinkProof.pairKey(bytes(1,32),bytes(2,32))
        val n1=bytes(4,LinkProof.NONCE);val n2=bytes(5,LinkProof.NONCE)
        val t=LinkProof.transcript(n1,n2,bytes(9,4))
        val tag=LinkProof.tag(key,1,t)
        assertFalse(tag.contentEquals(LinkProof.tag(key,1,LinkProof.transcript(n1,n2,bytes(10,4)))))
        assertFalse(tag.contentEquals(LinkProof.tag(key,1,LinkProof.transcript(n1,bytes(6,LinkProof.NONCE),bytes(9,4)))))
        assertFalse(tag.contentEquals(LinkProof.tag(LinkProof.pairKey(bytes(1,32),bytes(3,32)),1,t)))
        assertNotEquals(LinkProof.role(n1,n2),LinkProof.role(n2,n1))
    }
}
