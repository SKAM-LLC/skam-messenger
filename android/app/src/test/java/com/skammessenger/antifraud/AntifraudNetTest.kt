package com.skammessenger.antifraud

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** The phone's network gives the trainer's answers: the same feature ids and the same probability for the same text
 * (vectors written by the trainer's export_vectors.py from the shipped model). */
class AntifraudNetTest {
    private val model=File("src/main/assets/antifraud.bin")
    private val vectors=JSONObject(File("src/test/resources/antifraud-vectors.json").readText(Charsets.UTF_8))

    @Test fun featuresAndScoresMatchTheTrainer() {
        val net=model.inputStream().use { AntifraudNet.read(it) }
        assertEquals(vectors.getInt("buckets"),net.buckets)
        assertEquals(vectors.getDouble("threshold").toFloat(),net.threshold,1e-6f)
        val list=vectors.getJSONArray("vectors")
        for(i in 0 until list.length()) {
            val v=list.getJSONObject(i);val text=v.getString("t")
            val want=v.getJSONArray("ids").let { a -> IntArray(a.length()) { a.getInt(it) } }
            assertArrayEquals("ids of «$text»",want,AntifraudFeatures.ids(text,net.buckets))
            assertEquals("score of «$text»",v.getDouble("p").toFloat(),net.score(text),2e-4f)
        }
    }

    @Test fun wordsAreCutAndDigitsFolded() {
        assertEquals(listOf("код","0000","елка"),AntifraudFeatures.words("Код: 4512! Ёлка"))
        assertEquals(AntifraudFeatures.MAX_WORDS,AntifraudFeatures.words(List(300) { "а" }.joinToString(" ")).size)
        assertEquals(AntifraudFeatures.MAX_WORD,AntifraudFeatures.words("б".repeat(50)).single().length)
        assertEquals(listOf("e:"),AntifraudFeatures.strings("🙂 !!!"))
    }
}
