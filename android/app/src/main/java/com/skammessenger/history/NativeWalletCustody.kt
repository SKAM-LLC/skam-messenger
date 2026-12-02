package com.skammessenger.history

import com.skammessenger.wallet.WalletEnvelope
import java.io.Closeable
import java.nio.ByteBuffer
import java.security.SecureRandom

/** Owned ciphertext only, never a seed/private key. The declared mode is system-authenticated
 * WalletVault v1; QA uses identical framing, so syntax CANNOT prove provenance/authentication.
 * The future trusted native adopter must prove original-file/key provenance and system
 * authorization, and reject the automatic QA source. This primitive does not adopt either.
 * No legacy file lookup, key creation, auth bypass, bridge or account selection lives here. */
internal class NativeWalletCiphertext private constructor(private val packed:ByteArray,private val access:()->Unit):Closeable {
    private var closed=false
    internal fun <T> loan(use:(ByteArray)->T):T {
        access()
        // Do not hold this object's monitor over a callback into the history store.
        val copy=synchronized(this) { demand(!closed,VaultError.LOCKED);packed.copyOf() }
        return try { access();val result=use(copy);access();result } finally { copy.fill(0) }
    }
    @Synchronized override fun close() { closed=true;packed.fill(0) }
    internal fun same(other:NativeWalletCiphertext):Boolean=loan { a -> other.loan { b -> VaultFormat.equal(a,b) } }
    companion object {
        fun systemAuthV1(packed:ByteArray,access:()->Unit={}):NativeWalletCiphertext {
            demand(packed.size in 37..WalletEnvelope.MAX_FILE_BYTES,VaultError.INVALID)
            // Private copy BEFORE validation; a caller cannot mutate accepted storage afterwards.
            val copy=packed.copyOf()
            try {
                WalletEnvelope.parse(copy) // Bounded framing, not authentication of ciphertext.
                return NativeWalletCiphertext(copy,access)
            } catch(_:IllegalArgumentException) { copy.fill(0);throw VaultException(VaultError.INVALID) }
        }
    }
}

/** Encrypted kind-10/subtype-8 control. Fixed length for minimum/maximum wallet ciphertext,
 * independent of Olm namespace/generation. Random padding is not part of immutable equality. */
internal object NativeWalletCustodyCodec {
    const val BYTES=6144
    fun encode(value:NativeWalletCiphertext):ByteArray=value.loan { ciphertext ->
        ByteArray(BYTES).also { raw ->
            SecureRandom().nextBytes(raw)
            ByteBuffer.wrap(raw).putInt(1).putInt(8).putInt(1).putInt(ciphertext.size).put(ciphertext)
        }
    }
    fun decode(raw:ByteArray,access:()->Unit={}):NativeWalletCiphertext {
        demand(raw.size==BYTES)
        val b=ByteBuffer.wrap(raw)
        demand(b.int==1 && b.int==8 && b.int==1) // Declared system-auth v1 only; this tag does not prove key provenance.
        val n=b.int;demand(n in 37..WalletEnvelope.MAX_FILE_BYTES && n<=b.remaining())
        val ciphertext=ByteArray(n);b.get(ciphertext)
        try { return NativeWalletCiphertext.systemAuthV1(ciphertext,access) }
        catch(e:VaultException) { if(e.code==VaultError.INVALID)throw VaultException(VaultError.CORRUPT);throw e }
        finally { ciphertext.fill(0) }
    }
}
