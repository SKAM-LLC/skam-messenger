package com.skammessenger.history

import java.io.Closeable
import java.nio.ByteBuffer
import java.security.SecureRandom

/** Stable v1 family ids. These labels do not authenticate a legacy source or parse its payload. */
internal enum class WalletControlFamily(val code:Int) {
    CATALOG(1), PUBLIC_ACCOUNTS(2), EVM_MAIN_OUTBOX(3), EVM_TEST_OUTBOX(4),
    BITCOIN_OUTBOX(5), TRON_OUTBOX(6), GIFT_RECEIPTS(7), POT_JOURNAL(8)
}

/** Native-only owned candidate, not a collector/retirement/readiness proof. The future native
 * collector must validate every legacy source and associate global signed outboxes explicitly.
 * All eight families are declared; zero bytes declares an absent source, not a swallowed error.
 * Exact payload bytes are preserved, never parsed/re-serialized or exposed by a plugin here.
 * Creation, hashing, copying and close/wiping belong on the native worker, never a UI thread. */
internal class NativeWalletControlCandidate private constructor(val account:HistoryAccount,
    private val fingerprint:ByteArray,private val payloads:Map<WalletControlFamily,ByteArray>,
    private val access:()->Unit):Closeable {
    private var closed=false
    private fun ready() { demand(!closed,VaultError.LOCKED) }
    fun requireScope(expected:HistoryAccount) { access();synchronized(this){ready();demand(account==expected,VaultError.WRONG_SCOPE)} }
    fun manifestCore():ByteArray {
        access()
        val raw=synchronized(this) {
            ready();VaultFormat.pack {
                int(1);text(account.server);text(account.account);bytes(fingerprint)
                int(WalletControlFamily.entries.size)
                for(f in WalletControlFamily.entries) {
                    val value=payloads.getValue(f);val digest=VaultFormat.digest(value)
                    try { int(f.code);int(value.size);bytes(digest) } finally { digest.fill(0) }
                }
            }
        }
        try { access();synchronized(this){ready()};return raw }
        catch(e:Throwable){raw.fill(0);throw e}
    }
    fun <T> withFamily(family:WalletControlFamily,use:(ByteArray)->T):T {
        access();val copy=synchronized(this){ready();payloads.getValue(family).copyOf()}
        try { access();val result=use(copy);access();synchronized(this){ready()};return result }
        finally { copy.fill(0) }
    }
    @Synchronized override fun close() { closed=true;fingerprint.fill(0);payloads.values.forEach{it.fill(0)} }
    companion object {
        const val FAMILY_BYTES=16*1024*1024
        const val TOTAL_BYTES=32*1024*1024
        fun fromNative(account:HistoryAccount,vaultDigest:ByteArray,
            payloads:Map<WalletControlFamily,ByteArray>,access:()->Unit={}):NativeWalletControlCandidate {
            demand(vaultDigest.size==32,VaultError.INVALID)
            demand(payloads.keys==WalletControlFamily.entries.toSet(),VaultError.INVALID)
            val owned=linkedMapOf<WalletControlFamily,ByteArray>();val fingerprint=vaultDigest.copyOf()
            try {
                var total=0L
                for(f in WalletControlFamily.entries) {
                    val value=payloads[f] ?: throw VaultException(VaultError.INVALID)
                    demand(value.size<=FAMILY_BYTES,VaultError.FULL);total+=value.size
                    demand(total<=TOTAL_BYTES,VaultError.FULL);owned[f]=value.copyOf()
                }
                access();return NativeWalletControlCandidate(account,fingerprint,owned,access)
            } catch(e:Throwable) { fingerprint.fill(0);owned.values.forEach{it.fill(0)};throw e }
        }
    }
}

/** Encrypted kind-10/subtype-9 frames, separate wallet-root domain, outside chat/Olm namespaces.
 * Fixed manifest and part sizes; original wallet ciphertext remains subtype 8 in the SAME tx.
 * Descriptor hashes commit exact native payloads, not claims of successful chain submission. */
internal object NativeWalletControlsCodec {
    const val MANIFEST_BYTES=2048
    const val CHUNK_BYTES=32768
    const val PART_BYTES=CHUNK_BYTES+64
    data class Descriptor(val family:WalletControlFamily,val length:Int,val digest:ByteArray) {
        val parts:Int get()=(length+CHUNK_BYTES-1)/CHUNK_BYTES
    }
    class Manifest(val account:HistoryAccount,val fingerprint:ByteArray,val descriptors:List<Descriptor>,
                   private val core:ByteArray):Closeable {
        fun same(candidate:ByteArray)=VaultFormat.equal(core,candidate)
        fun descriptor(family:WalletControlFamily)=descriptors.single{it.family==family}
        override fun close(){fingerprint.fill(0);descriptors.forEach{it.digest.fill(0)};core.fill(0)}
    }
    fun manifest(core:ByteArray):ByteArray {
        demand(core.size in 1..MANIFEST_BYTES-16,VaultError.INVALID)
        // Validate the complete canonical core even for a trusted native caller.
        parseCore(core).close()
        return ByteArray(MANIFEST_BYTES).also {
            SecureRandom().nextBytes(it);ByteBuffer.wrap(it).putInt(1).putInt(9).putInt(0).putInt(core.size).put(core)
        }
    }
    fun parseManifest(raw:ByteArray):Manifest {
        demand(raw.size==MANIFEST_BYTES)
        val b=ByteBuffer.wrap(raw);demand(b.int==1 && b.int==9 && b.int==0)
        val n=b.int;demand(n in 1..b.remaining());val core=ByteArray(n);b.get(core)
        try { return parseCore(core) } finally { core.fill(0) }
    }
    private fun parseCore(raw:ByteArray):Manifest {
        val d=VaultFormat.Decoder(raw);demand(d.int()==1)
        val account=try { HistoryAccount(d.text(256),d.text(43)) }
            catch(_:Exception) { throw VaultException(VaultError.CORRUPT) }
        val fingerprint=d.bytes(32);val descriptors=mutableListOf<Descriptor>()
        try {
            demand(fingerprint.size==32 && d.int()==WalletControlFamily.entries.size)
            var total=0L
            for(f in WalletControlFamily.entries) {
                demand(d.int()==f.code);val n=d.int();demand(n in 0..NativeWalletControlCandidate.FAMILY_BYTES)
                total+=n;demand(total<=NativeWalletControlCandidate.TOTAL_BYTES)
                val digest=d.bytes(32)
                if(digest.size!=32){digest.fill(0);throw VaultException(VaultError.CORRUPT)}
                descriptors.add(Descriptor(f,n,digest))
            }
            d.end();return Manifest(account,fingerprint,descriptors,raw.copyOf())
        } catch(e:Throwable) { fingerprint.fill(0);descriptors.forEach{it.digest.fill(0)};throw e }
    }
    fun part(family:WalletControlFamily,index:Int,value:ByteArray):ByteArray {
        demand(index in 0 until NativeWalletControlCandidate.FAMILY_BYTES/CHUNK_BYTES,VaultError.INVALID)
        demand(value.size in 1..CHUNK_BYTES,VaultError.INVALID)
        return ByteArray(PART_BYTES).also {
            SecureRandom().nextBytes(it);ByteBuffer.wrap(it).putInt(1).putInt(9).putInt(1)
                .putInt(family.code).putInt(index).putInt(value.size).put(value)
        }
    }
    fun parsePart(raw:ByteArray,family:WalletControlFamily,index:Int,expectedBytes:Int):ByteArray {
        demand(raw.size==PART_BYTES && expectedBytes in 1..CHUNK_BYTES)
        val b=ByteBuffer.wrap(raw);demand(b.int==1 && b.int==9 && b.int==1)
        demand(b.int==family.code && b.int==index && b.int==expectedBytes)
        return ByteArray(expectedBytes).also{b.get(it)}
    }
}
