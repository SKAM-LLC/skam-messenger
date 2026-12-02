package com.skammessenger.history

import java.io.Closeable
import java.security.MessageDigest

/** An owned copy of a 12-word account's phrase - its 16 bytes of
 * entropy, kept apart in the account's vault ("account-phrase-v1") and opened only as the recovery phrase is (the code, or the
 * phone's screen lock). The account's key comes from it one way (NativePhraseSeed). Never a String; callers close it. */
internal class NativeAccountPhrase private constructor(private val entropy: ByteArray) : Closeable {
    private var closed = false
    @Synchronized fun <T> useEntropy(block: (ByteArray) -> T): T { demand(!closed, VaultError.LOCKED); return block(entropy) }
    @Synchronized override fun close() { closed = true; entropy.fill(0) }
    /** The key this phrase makes is [identity]'s (INVALID otherwise): a phrase is never kept beside another account's key. */
    fun requireIdentity(identity: NativeAccountIdentity) = useEntropy { e ->
        val seed = NativePhraseSeed.seed(e)
        try {
            identity.useKeys { _, sk ->
                val own = sk.copyOfRange(0, 32)
                try { demand(MessageDigest.isEqual(seed, own), VaultError.INVALID) } finally { own.fill(0) }
            }
        } finally { seed.fill(0) }
    }
    companion object {
        fun copy(entropy: ByteArray): NativeAccountPhrase {
            demand(entropy.size == NativePhraseSeed.ENTROPY, VaultError.INVALID)
            return NativeAccountPhrase(entropy.copyOf())
        }
    }
}

/** Kind 10 subtype 10, as the identity's custody row (NativeAccountIdentityCodec): version 1, subtype 10, scheme 1 (BIP-39 over
 * 16 bytes; the key = HMAC-SHA512("SKAM account key v2", entropy)[0,32)), then the entropy. */
internal object NativeAccountPhraseCodec {
    private const val SCHEME = 1
    fun encode(phrase: NativeAccountPhrase): ByteArray = phrase.useEntropy { e ->
        VaultFormat.pack { int(1); int(10); int(SCHEME); bytes(e) }
    }
    fun decode(raw: ByteArray): NativeAccountPhrase {
        val d = VaultFormat.Decoder(raw)
        try { demand(d.int() == 1 && d.int() == 10 && d.int() == SCHEME) } catch (e: VaultException) { throw VaultException(VaultError.CORRUPT) }
        val e = try { d.bytes(NativePhraseSeed.ENTROPY) } catch (_: VaultException) { throw VaultException(VaultError.CORRUPT) }
        try {
            try { d.end() } catch (_: VaultException) { throw VaultException(VaultError.CORRUPT) }
            if (e.size != NativePhraseSeed.ENTROPY) throw VaultException(VaultError.CORRUPT)
            return NativeAccountPhrase.copy(e)
        } finally { e.fill(0) }
    }
}

/** What the recovery phrase screens open: a newer account's 12 words, or an older one's key (its 24 words). Closed by the
 * caller on every path. */
internal sealed class NativeAccountRecovery : Closeable {
    class Twelve(val phrase: NativeAccountPhrase) : NativeAccountRecovery() { override fun close() = phrase.close() }
    class TwentyFour(val identity: NativeAccountIdentity) : NativeAccountRecovery() { override fun close() = identity.close() }
}
