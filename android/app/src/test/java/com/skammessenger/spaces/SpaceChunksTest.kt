package com.skammessenger.spaces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SpaceChunksTest {
    private val space="S".repeat(22)
    private val doc=buildString { for(i in 0 until 3_000) append("member-$i;") } // ~29 KB, with Cyrillic below
        .plus("Продавцы «Ромашка»")

    @Test fun anyOrderRepeatsHarmless() {
        val parts=SpaceChunks.split(space,3,doc)
        assertEquals(true,parts.all { it.text.toByteArray(Charsets.UTF_8).size<=SpaceChunks.PART })
        assertEquals(doc,parts.joinToString("") { it.text })
        val a=SpaceChunks.Assembly(parts.last())
        for(p in parts.reversed())a.add(p)
        a.add(parts[0])
        assertEquals(doc,a.complete())
    }
    @Test fun waitsForEveryPart() {
        val parts=SpaceChunks.split(space,3,doc)
        val a=SpaceChunks.Assembly(parts[0])
        assertNull(a.complete());assertEquals((1 until parts.size).toList(),a.missing)
    }
    @Test fun foreignOrForgedPartsRefused() {
        val parts=SpaceChunks.split(space,3,doc)
        val a=SpaceChunks.Assembly(parts[0])
        assertThrows(SpaceChunks.Invalid::class.java) { a.add(parts[1].copy(revision=4)) }
        assertThrows(SpaceChunks.Invalid::class.java) { a.add(parts[1].copy(count=parts.size+1)) }
        assertThrows(SpaceChunks.Invalid::class.java) { a.add(parts[0].copy(text="x")) }          // the same index, other text
        assertThrows(SpaceChunks.Invalid::class.java) { a.add(parts[1].copy(index=99)) }
        // Every part in, but one altered on the way (its own index never seen before): the hash refuses the whole.
        val b=SpaceChunks.Assembly(parts[0])
        for(p in parts.drop(1))b.add(if(p.index==1)p.copy(text=p.text.reversed()) else p)
        assertThrows(SpaceChunks.Invalid::class.java) { b.complete() }
    }
    @Test fun neverCutInsideACharacter() {
        val cyr="Ж".repeat(10_000)  // 2 bytes each
        val parts=SpaceChunks.split(space,1,cyr)
        assertEquals(8,parts.size);assertEquals(true,parts.all { it.text.all { c -> c=='Ж' } && it.text.toByteArray(Charsets.UTF_8).size<=SpaceChunks.PART })
        val emoji="😀".repeat(3_000) // 4 bytes, two chars each
        assertEquals(emoji,SpaceChunks.split(space,1,emoji).joinToString("") { it.text })
    }
    @Test fun limits() {
        assertThrows(SpaceChunks.Invalid::class.java) { SpaceChunks.split(space,1,"") }
        assertThrows(SpaceChunks.Invalid::class.java) { SpaceChunks.split(space,1,"x".repeat(SpaceChunks.PART*SpaceChunks.MAX_PARTS+1)) }
        assertEquals(SpaceChunks.MAX_PARTS,SpaceChunks.split(space,1,"x".repeat(SpaceChunks.PART*SpaceChunks.MAX_PARTS)).size)
        // A whole manifest of the largest size plus its signature fits.
        assertEquals(true,SpaceManifestWire.MAX_PAYLOAD+100<=SpaceChunks.PART*SpaceChunks.MAX_PARTS)
    }
}
