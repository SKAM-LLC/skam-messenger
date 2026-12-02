package com.skammessenger

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Public synthetic shared fixture; no Keystore, account storage, Firebase or device access. */
class NativePushMetaV2Test {
    private val fixture=listOf(File("../../scripts/fixtures/push-meta-v2.json"),File("scripts/fixtures/push-meta-v2.json"))
        .first { it.isFile }.readText(Charsets.UTF_8)
    private fun value(name:String)=Regex("\"$name\"\\s*:\\s*\"([^\"]+)\"").find(fixture)!!.groupValues[1]
    private fun hex(value:String)=value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val key get()=hex(value("keyHex"))
    private val bytes get()=hex(value("canonicalHex"))
    private val scope=NativePushRouteScope("https://qa.invalid:8443","A".repeat(43),"B".repeat(21)+"A",7,"C".repeat(42)+"g",3)
    @Test fun realSharedServerFixtureIsOpenedAndBoundToEveryScopeField() {
        val hint=NativePushMetaV2.open(key,value("box"),scope,100000)!!
        assertEquals(scope,hint.scope);assertEquals("D".repeat(42)+"w",hint.from);assertNull(hint.group);assertEquals(86500000L,hint.expiresAt)
        assertEquals(hint,NativePushMetaV2.parse(bytes))
    }
    @Test fun noOtherAccountServerDeviceEpochRouteOrRevisionMayOpenIt() {
        for(other in listOf(scope.copy(server="https://other.invalid"),scope.copy(account="B".repeat(42)+"A"),
            scope.copy(device="C".repeat(21)+"A"),scope.copy(epoch=8),scope.copy(route="D".repeat(42)+"A"),scope.copy(revision=4)))
            assertNull(NativePushMetaV2.open(key,value("box"),other,100000))
    }
    @Test fun wrongDomainWrongKeyTamperingAndNoncanonicalBoxesRefuse() {
        assertNull(NativePushMetaV2.open(key,value("wrongDomainBox"),scope,100000))
        assertNull(NativePushMetaV2.open(ByteArray(32),value("box"),scope,100000))
        val box=value("box");val changed=box.substring(0,20)+(if(box[20]=='A')"B" else "A")+box.substring(21)
        for(bad in listOf(changed,box+"=",box+"\n","short",box+"+","A".repeat(1404)))
            assertNull(NativePushMetaV2.open(key,bad,scope,100000))
        assertNull(NativePushMetaV2.open(ByteArray(31),box,scope,100000))
    }
    @Test fun allSharedMalformedCanonicalMetadataIsRejected() {
        val bad=Regex("\"badHex\"\\s*:\\s*\"([^\"]+)\"").findAll(fixture).toList();assertEquals(16,bad.size)
        for(item in bad)assertThrows(Exception::class.java){NativePushMetaV2.parse(hex(item.groupValues[1]))}
        assertThrows(Exception::class.java){NativePushMetaV2.parse(byteArrayOf(0xc0.toByte(),0x80.toByte()))}
        assertThrows(Exception::class.java){NativePushMetaV2.parse(ByteArray(1025))}
    }
    @Test fun onlyLiveBoundedHintsAreAccepted() {
        val box=value("box");assertNotNull(NativePushMetaV2.open(key,box,scope,86499999))
        for(now in listOf(-1L,86500000L,86500001L))assertNull(NativePushMetaV2.open(key,box,scope,now))
        assertNotNull(NativePushMetaV2.open(key,box,scope,0))
    }
    @Test fun groupAndIntegerBoundsFollowTheSameFlatCanonicalFormat() {
        val plain=bytes.toString(Charsets.UTF_8)
        assertEquals(7L,NativePushMetaV2.parse(plain.replace("\"group\":null","\"group\":7").toByteArray()).group)
        for(edit in listOf(plain.replace("\"revision\":3","\"revision\":9007199254740992"),
            plain.replace("\"epoch\":7","\"epoch\":1000000001"),plain.replace("\"group\":null","\"group\":0")))
            assertThrows(Exception::class.java){NativePushMetaV2.parse(edit.toByteArray())}
    }
}
