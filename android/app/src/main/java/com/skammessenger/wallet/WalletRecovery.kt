package com.skammessenger.wallet

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.Normalizer

/** Private material: deliberately NOT a data class (no generated secret toString).
 * The owned entropy and passphrase buffers are cleared by close. The BIP39 passphrase
 * is kept as its UTF-8 bytes, which close wipes, never as a String; only the short-lived String Wallet Core's
 * HDWallet(entropy, passphrase) requires is made, by its caller (WalletNativeCore.withWallet). Keep this object inside the
 * short-lived native wallet flow.
 */
internal class WalletRecovery private constructor(entropy:ByteArray,
    /** Owned (never a caller's array): the NFKD-normalized passphrase in UTF-8. */
    private val passphrase:ByteArray,
    private val access:()->Unit,
    /** The BIP44 account its keys are taken from - 0 is the
     * account's own wallet, 1.. the further SKAM wallets of the same phrase (WalletNativeCore.AccountWallet). Never encoded. */
    val account:Int=0):AutoCloseable {
    constructor(entropy:ByteArray,passphrase:String):this(entropy,WalletRecoveryInput.passphraseBytes(passphrase),{})
    private val entropy = entropy.copyOf()
    private var closed = false
    init { require(entropy.size in setOf(16,20,24,28,32) && passphrase.size <= 1024 && account in 0..MAX_ACCOUNT) }
    /** The same material for wallet [n] of the phrase: a new owned copy the caller closes (this one stays as it is). */
    fun forAccount(n:Int):WalletRecovery {
        require(n in 0..MAX_ACCOUNT)
        // Review 2026-11-26: a copy made while the loan's closing check then throws (the visit ended) is closed, not left unwiped.
        var made:WalletRecovery?=null
        try { return useMaterial { e,p -> val own=p.copyOf();try { WalletRecovery(e,own,access,n).also { made=it } } catch(t:Throwable) { own.fill(0);throw t } } }
        catch(t:Throwable) { made?.close();throw t }
    }
    /** [block] gets copies of the entropy and of the passphrase's UTF-8 bytes, both wiped when it returns. */
    fun <T> useMaterial(block:(ByteArray,ByteArray)->T):T {
        access()
        val (copy,phrase)=synchronized(this) {
            check(!closed) { "Wallet material is closed" }
            entropy.copyOf() to passphrase.copyOf()
        }
        // Never retain the recovery monitor over a callback into the main slot owner.
        return try {
            access();synchronized(this) { check(!closed) { "Wallet material is closed" } }
            val result=block(copy,phrase)
            access();synchronized(this) { check(!closed) { "Wallet material is closed" } };result
        } finally { copy.fill(0);phrase.fill(0) }
    }
    fun encode(): ByteArray = useMaterial { bytes, password ->
        ByteBuffer.allocate(4 + bytes.size + password.size).put(1).put(bytes.size.toByte())
            .putShort(password.size.toShort()).put(bytes).put(password).array()
    }
    @Synchronized override fun close() { entropy.fill(0); passphrase.fill(0); closed = true }
    companion object {
        /** The further SKAM wallets of one phrase: 1..19 (account 0 is the account's own). */
        const val MAX_ACCOUNT=19
        fun decode(bytes:ByteArray):WalletRecovery=decodeBound(bytes) {}
        /** Native slot-authorized loan only; no JS/Intent serialization or unguarded reopening. */
        internal fun decodeBound(bytes:ByteArray,access:()->Unit):WalletRecovery {
            access()
            require(bytes.size in 20..1060) { "Invalid wallet payload" }
            val buffer = ByteBuffer.wrap(bytes)
            require(buffer.get().toInt() == 1) { "Unsupported wallet payload" }
            val entropySize = buffer.get().toInt() and 255
            val passwordSize = buffer.short.toInt() and 65535
            require(entropySize in setOf(16,20,24,28,32) && passwordSize <= 1024 && buffer.remaining() == entropySize + passwordSize) { "Invalid wallet payload lengths" }
            val entropy = ByteArray(entropySize).also(buffer::get)
            val password = ByteArray(passwordSize).also(buffer::get)
            return try {
                // Strict UTF-8 without a String: the decoded characters are checked in place and wiped.
                val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                val chars = decoder.decode(ByteBuffer.wrap(password))
                val normalized = try { chars.none { it == '\u0000' } && Normalizer.isNormalized(chars, Normalizer.Form.NFKD) }
                    finally { if(chars.hasArray())chars.array().fill('\u0000') }
                // Every payload this class encodes holds a normalized passphrase; another one keeps its old meaning through the
                // String path (validation and NFKD), as before.
                if(normalized) WalletRecovery(entropy,password.copyOf(),access)
                else WalletRecovery(entropy,WalletRecoveryInput.passphraseBytes(String(password,Charsets.UTF_8)),access)
            } finally { entropy.fill(0); password.fill(0) }
        }
    }
}
