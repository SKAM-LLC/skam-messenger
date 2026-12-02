package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test

/** An account's interface settings and chat background photo in its vault, kept in parts. */
class NativeUiSettingsTest {
    /** The records of one account: a map keyed like the store (family and fields); each payload goes through the real record
     * codec, so a part that would not fit a vault record fails here as it would in the store. */
    private class Records(anchorId:String?="a".repeat(64)) {
        val rows=LinkedHashMap<String,ByteArray>()
        private fun name(k:DmStateKey)=k.family.tag.toString()+"/"+k.fields.joinToString("/")
        val records:DmStateRecords=java.lang.reflect.Proxy.newProxyInstance(DmStateRecords::class.java.classLoader,arrayOf(DmStateRecords::class.java)) { _,method,args ->
            when(method.name) {
                "get"->{val k=args[0] as DmStateKey;rows[name(k)]?.let { DmStateCodec.payload(it,k) }}
                "put"->{val k=args[0] as DmStateKey;rows[name(k)]=DmStateCodec.record(k,(args[1] as ByteArray).copyOf());Unit}
                "delete"->{rows.remove(name(args[0] as DmStateKey));Unit}
                else->throw UnsupportedOperationException(method.name)
            }
        } as DmStateRecords
        init {
            if(anchorId!=null) {
                records.put(DmStateKey(DmStateFamily.ANCHOR),DmStateCodec.anchor(OlmAnchor(anchorId,ByteArray(32){1},ByteArray(32){2})))
                records.put(DmStateKey(DmStateFamily.ACCOUNT),byteArrayOf(9))
            }
        }
        fun count(family:DmStateFamily)=rows.keys.count { it.startsWith(family.tag.toString()+"/") }
    }
    private fun jpeg(size:Int)=ByteArray(size) { (it*31).toByte() }.also { it[0]=0xFF.toByte();it[1]=0xD8.toByte();it[2]=0xFF.toByte() }
    private fun reject(block:()->Unit) { try { block();fail("accepted") } catch(_:VaultException) {} }

    @Test fun settingsRoundTripInPartsAndAreReplacedOrRemoved() {
        val r=Records();val ui=NativeUiSettings(r.records)
        assertNull(ui.settings())
        val small="{\"sm_text_scale\":\"1.2\"}";ui.putSettings(small);assertEquals(small,ui.settings())
        // Handwriting fonts make the JSON larger than one vault record: it is kept in several parts.
        val large="{\"sm_fonts\":\""+"й".repeat(150_000)+"\"}";ui.putSettings(large);assertEquals(large,ui.settings())
        assertTrue(r.count(DmStateFamily.UI_SETTINGS)>2)
        ui.putSettings(small);assertEquals(small,ui.settings());assertEquals(2,r.count(DmStateFamily.UI_SETTINGS))
        ui.putSettings(null);assertNull(ui.settings());assertEquals(0,r.count(DmStateFamily.UI_SETTINGS))
    }
    @Test fun photoRoundTripsAndEveryOldPartGoesWhenItShrinksOrIsRemoved() {
        val r=Records();val ui=NativeUiSettings(r.records)
        val big=jpeg(1_000_000);ui.putPhoto(big);assertArrayEquals(big,ui.photo())
        assertEquals(1+(big.size+NativeUiSettings.PART-1)/NativeUiSettings.PART,r.count(DmStateFamily.UI_PHOTO))
        val small=jpeg(500);ui.putPhoto(small);assertArrayEquals(small,ui.photo());assertEquals(2,r.count(DmStateFamily.UI_PHOTO))
        ui.putPhoto(null);assertNull(ui.photo());assertEquals(0,r.count(DmStateFamily.UI_PHOTO))
    }
    @Test fun refusesWhatIsNotAJpegOrJsonObjectOrTooLarge() {
        val ui=NativeUiSettings(Records().records)
        reject { ui.putPhoto(ByteArray(100)) }
        reject { ui.putPhoto(jpeg(NativeUiSettings.MAX_PHOTO+1)) }
        reject { ui.putSettings("[]") };reject { ui.putSettings("x") }
        reject { ui.putSettings("{\""+"a".repeat(NativeUiSettings.MAX_SETTINGS)+"\"}") }
        assertNull(ui.settings());assertNull(ui.photo())
    }
    @Test fun anotherAccountGenerationNeverReadsThePreviousOnes() {
        val r=Records();NativeUiSettings(r.records).putSettings("{\"a\":\"1\"}")
        // The account's anchor generation changes (erase and a new account): the old parts are not this account's.
        r.records.put(DmStateKey(DmStateFamily.ANCHOR),DmStateCodec.anchor(OlmAnchor("b".repeat(64),ByteArray(32){1},ByteArray(32){2})))
        assertNull(NativeUiSettings(r.records).settings())
    }
    @Test fun withoutAnAccountNothingIsReadAndWritingIsRefused() {
        val ui=NativeUiSettings(Records(null).records)
        assertNull(ui.settings());assertNull(ui.photo())
        reject { ui.putSettings("{}") };reject { ui.putPhoto(null) }
    }
    @Test fun aMissingPartIsCorruptNotAShorterPhoto() {
        val r=Records();val ui=NativeUiSettings(r.records)
        ui.putPhoto(jpeg(300_000))
        r.rows.remove(r.rows.keys.first { it.startsWith(DmStateFamily.UI_PHOTO.tag.toString()+"/") && it.endsWith("/2") })
        try { ui.photo();fail("a missing part was accepted") } catch(e:VaultException) { assertEquals(VaultError.CORRUPT,e.code) }
    }
}
