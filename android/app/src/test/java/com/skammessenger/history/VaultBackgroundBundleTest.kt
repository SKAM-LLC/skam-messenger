package com.skammessenger.history

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** What the background opener's record holds. Its bundle
 * carries the record keys and only the derivations intake needs - never the slot root - so a background session derives
 * exactly those, and the wallet's or the account identity's keys refuse (LOCKED). */
class VaultBackgroundBundleTest {
    private val account=HistoryAccount("https://127.0.0.1:18152","A".repeat(43))
    private fun bytes(n:Int)=ByteArray(32) { (it+n).toByte() }
    private fun full()=SlotSecrets(1,account,bytes(1),bytes(2),bytes(3),bytes(4),bytes(5))
    private val pickle=VaultFormat.context("dm-v2-pickle-key",bytes(9),bytes(10))
    private val media=VaultFormat.context("media-domain")
    private val wallet=VaultFormat.context("wallet-seal-v1",bytes(11))
    private fun locked(block:()->Unit) { try { block();fail("expected LOCKED") } catch(e:VaultException) { assertEquals(VaultError.LOCKED,e.code) } }

    @Test fun aRestrictedSetDerivesExactlyWhatWasSealed() {
        val k=full()
        val derived=listOf(pickle,media).map { it to k.derive(it) }
        val raw=VaultBackgroundBundle.encode(k,derived,bytes(7))
        VaultBackgroundBundle.decode(raw).use { d ->
            assertEquals(account,d.secrets.account)
            assertEquals(1,d.secrets.kind)
            assertArrayEquals(ByteArray(32),d.secrets.root) // no root in a background session
            assertArrayEquals(k.history,d.secrets.history);assertArrayEquals(k.index,d.secrets.index)
            assertArrayEquals(k.inboxPublic,d.secrets.inboxPublic);assertArrayEquals(k.inboxSecret,d.secrets.inboxSecret)
            assertArrayEquals(k.derive(pickle),d.secrets.derive(pickle))
            assertArrayEquals(k.derive(media),d.secrets.derive(media))
            assertArrayEquals(bytes(7),d.intakeSeed)
            locked { d.secrets.derive(wallet) }
            locked { d.secrets.derive(VaultFormat.context("dm-v2-pickle-key",bytes(9),bytes(99))) } // another generation
        }
        // The raw bundle never contains the root.
        val root=k.root
        assertTrue((0..raw.size-32).none { i -> (0 until 32).all { raw[i+it]==root[it] } })
    }

    @Test fun aCopyKeepsTheRestriction() {
        val k=full()
        VaultBackgroundBundle.decode(VaultBackgroundBundle.encode(k,listOf(media to k.derive(media)),bytes(7))).use { d ->
            val s=d.secrets
            val copy=SlotSecrets(s.kind,s.account,s.root.copyOf(),s.history.copyOf(),s.index.copyOf(),s.inboxPublic.copyOf(),s.inboxSecret.copyOf(),
                s.restricted?.mapValues { it.value.copyOf() })
            assertArrayEquals(k.derive(media),copy.derive(media))
            locked { copy.derive(wallet) }
            copy.close()
            assertTrue(copy.restricted!!.values.all { v -> v.all { it==0.toByte() } })
        }
    }

    @Test fun refusesBadInput() {
        val k=full()
        try { VaultBackgroundBundle.encode(k,emptyList(),bytes(7));fail() } catch(e:VaultException) { assertEquals(VaultError.INVALID,e.code) }
        val restricted=VaultBackgroundBundle.decode(VaultBackgroundBundle.encode(k,listOf(media to k.derive(media)),bytes(7)))
        try { VaultBackgroundBundle.encode(restricted.secrets,listOf(media to ByteArray(32)),bytes(7));fail("a restricted set is never re-sealed") }
        catch(e:VaultException) { assertEquals(VaultError.INVALID,e.code) } finally { restricted.close() }
        val raw=VaultBackgroundBundle.encode(k,listOf(media to k.derive(media)),bytes(7))
        try { VaultBackgroundBundle.decode(raw.copyOf(raw.size-1));fail() } catch(_:VaultException) { }
        try { VaultBackgroundBundle.decode(raw+byteArrayOf(0));fail() } catch(_:VaultException) { }
    }

    @Test fun theRecordAndBodyRoundTrip() {
        val sealed=ByteArray(64) { it.toByte() }
        val alias="a".repeat(64)
        val r=VaultBackgroundRecord.decode(VaultBackgroundRecord.encode(alias,1_800_000_000_000L,sealed,7,123_456L))
        assertEquals(alias,r.alias);assertEquals(1_800_000_000_000L,r.until);assertArrayEquals(sealed,r.sealed)
        assertEquals(7,r.boot);assertEquals(123_456L,r.sealedAt)
        val body=VaultBackgroundRecord.decodeBody(VaultBackgroundRecord.body(bytes(1),2,bytes(3),bytes(4)))
        assertEquals(2,body.index);assertArrayEquals(bytes(3),body.generation);assertArrayEquals(bytes(4),body.bundle)
        try { VaultBackgroundRecord.encode("not-hex",1L,sealed,1,1L);fail() } catch(_:VaultException) { }
        try { VaultBackgroundRecord.body(bytes(1),9,bytes(3),bytes(4));fail("no such position") } catch(_:VaultException) { }
    }
}
