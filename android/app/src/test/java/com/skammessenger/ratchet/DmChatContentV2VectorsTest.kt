package com.skammessenger.ratchet

import java.io.File
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** The shared inner content format 2 vectors (scripts/generate-dm-chat-content-v2-vectors.mjs) on the JVM too: the same
 * canonical bytes and parsed values, and the same refusal code, as the JavaScript codec - so a codec change (2026-11-03:
 * the photo's blurred preview) is checked without a phone. DmChatContentV2Test adds the routes on a device. */
class DmChatContentV2VectorsTest {
    private val fixture=listOf(File("../../scripts/fixtures/dm-chat-content-v2.json"),File("scripts/fixtures/dm-chat-content-v2.json"))
        .first { it.isFile }.let { JSONObject(it.readText(Charsets.UTF_8)) }
    private fun item(o:JSONObject)=DmChatMediaItem(o.getString("id"),o.getString("key"),o.getLong("bytes"),o.getString("mime"),
        if(o.has("name"))o.getString("name") else null,if(o.has("width"))o.getInt("width") else null,
        if(o.has("height"))o.getInt("height") else null,if(o.has("durationMs"))o.getLong("durationMs") else null,
        o.optJSONArray("waveform")?.let { a -> List(a.length()) { a.getInt(it) } },if(o.has("thumb"))o.getString("thumb") else null)
    private fun media(o:JSONObject):DmChatMedia=if(o.getString("kind")=="album")
        DmChatMedia("album",o.getJSONArray("items").let { a -> List(a.length()) { item(a.getJSONObject(it)) } })
    else DmChatMedia(o.getString("kind"),listOf(item(o)))

    @Test fun mediaVectorsAgreeByteForByte() {
        val vectors=fixture.getJSONArray("vectors")
        assertEquals(25,vectors.length())
        var checked=0
        for(i in 0 until vectors.length()) {
            val vector=vectors.getJSONObject(i);val name=vector.getString("name")
            val bytes=Base64.getDecoder().decode(vector.getString("bytesBase64"))
            val parsed=DmChatContent.parseMessage(bytes)
            assertArrayEquals(name,bytes,DmChatContent.messageBytes(parsed))
            val content=vector.getJSONObject("input").getJSONObject("content")
            if(content.getString("type")=="media") {
                assertEquals(name,media(content.getJSONObject("media")),(parsed.body as DmChatBody.Media).media);checked++
            }
        }
        assertEquals(8,checked)
    }

    @Test fun everyRefusalMatchesTheJavaScriptCode() {
        val refusals=fixture.getJSONArray("refusals")
        for(i in 0 until refusals.length()) {
            val refusal=refusals.getJSONObject(i)
            // The desktop org.json reads «0.0» as a whole number; Android's does not (DmChatContentV2Test checks it on a phone).
            if(refusal.getString("name")=="fractional-revision")continue
            try { DmChatContent.parseMessage(refusal.getString("utf8").toByteArray(Charsets.UTF_8));fail("accepted "+refusal.getString("name")) }
            catch(e:DmChatContentException) { assertEquals(refusal.getString("name"),refusal.getString("code"),e.code) }
        }
    }
}
