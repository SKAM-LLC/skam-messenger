package com.skammessenger.history

import com.skammessenger.SodiumRuntime
import com.goterl.lazysodium.interfaces.PwHash
import com.sun.jna.NativeLong

/** A record's sealing buffers - its padded plaintext and its cipher - kept per thread
 * and per size between seals. Each was a new array of up to the record's bucket, ~8 of them a received message, and ART maps
 * every large one anew: the first write faulted each page in and the unmapping sent TLB shootdowns (11 % of the intake
 * thread on the emulator's profile). A plaintext goes back only wiped; sizes over 256 KiB are never kept. */
internal object SealScratch {
    private const val KEPT_MAX = 256 * 1024
    private val kept = object : ThreadLocal<HashMap<Int, ByteArray>>() { override fun initialValue() = HashMap<Int, ByteArray>() }
    /** A buffer of exactly [size] bytes: a kept one (its content is whatever its last use left), or a new one. */
    fun take(size: Int): ByteArray = (if (size <= KEPT_MAX) kept.get()!!.remove(size) else null) ?: ByteArray(size)
    /** Kept for the next take of its size on this thread (one a size); a buffer that held a plaintext comes through [wipe]. */
    fun give(buffer: ByteArray) { if (buffer.size <= KEPT_MAX) kept.get()!!.putIfAbsent(buffer.size, buffer) }
    fun wipe(buffer: ByteArray) { buffer.fill(0); give(buffer) }
}

/** Uses the APK's pinned sodium implementation. No primitives implemented in Kotlin. */
internal class VaultCrypto {
    private val sodium = SodiumRuntime.instance
    fun random(n: Int): ByteArray = sodium.randomBytesBuf(n)
    fun randomId(): String = VaultFormat.hex(random(32))
    fun derive(code: ByteArray, salt: ByteArray, pepper: ByteArray, context: ByteArray): ByteArray {
        demand(salt.size == 16 && code.size in 1..VaultFormat.MAX_CODE_BYTES, VaultError.INVALID)
        val argon = ByteArray(32)
        return try {
            demand(sodium.cryptoPwHash(argon, 32, code, code.size, salt, 3L, NativeLong(67108864L),
                PwHash.Alg.PWHASH_ALG_ARGON2ID13), VaultError.UNAVAILABLE)
            VaultFormat.hkdf(argon, pepper, context)
        } finally { argon.fill(0) }
    }
    fun encrypt(plain: ByteArray, aad: ByteArray, key: ByteArray): ByteArray = IntakeClock.spot("enc") { encryptOwned(plain, aad, key) }
    private fun encryptOwned(plain: ByteArray, aad: ByteArray, key: ByteArray): ByteArray {
        demand(key.size == 32, VaultError.INVALID)
        val nonce = random(24)
        val out = ByteArray(plain.size + 16)
        demand(sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(out, null, plain, plain.size.toLong(),
            aad, aad.size.toLong(), null, nonce, key), VaultError.UNAVAILABLE)
        return nonce + out
    }
    /** [padded] with no array of its own: a [SealScratch] buffer of [size] - the length,
     * [length] bytes [write] puts, random padding, as padded lays them out. Give it back wiped ([SealScratch.wipe]). */
    fun paddedScratch(length: Int, size: Int, write: (java.nio.ByteBuffer) -> Unit): ByteArray = IntakeClock.spot("pad") {
        demand(length in 0..size - 4 && size <= VaultFormat.MAX_MEDIA, VaultError.INVALID)
        val buffer = SealScratch.take(size)
        try {
            sodium.sodium.randombytes_buf(buffer, size)
            val b = java.nio.ByteBuffer.wrap(buffer)
            b.putInt(length); write(b)
            demand(b.position() == 4 + length, VaultError.INVALID)
            buffer
        } catch (e: Throwable) { SealScratch.wipe(buffer); throw e }
    }
    /** [encrypt] whose cipher is written into a [SealScratch] buffer: only the box itself is a new array.
     * The same box as encrypt's: nonce, then cipher and tag. */
    fun encryptScratch(plain: ByteArray, aad: ByteArray, key: ByteArray): ByteArray = IntakeClock.spot("enc") {
        demand(key.size == 32, VaultError.INVALID)
        val nonce = random(24)
        val out = SealScratch.take(plain.size + 16)
        try {
            demand(sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(out, null, plain, plain.size.toLong(),
                aad, aad.size.toLong(), null, nonce, key), VaultError.UNAVAILABLE)
            ByteArray(24 + out.size).also { System.arraycopy(nonce, 0, it, 0, 24); System.arraycopy(out, 0, it, 24, out.size) }
        } finally { SealScratch.give(out) }
    }
    fun decrypt(packed: ByteArray, aad: ByteArray, key: ByteArray): ByteArray? = IntakeClock.spot("dec") { decryptOwned(packed, aad, key) }
    private fun decryptOwned(packed: ByteArray, aad: ByteArray, key: ByteArray): ByteArray? {
        demand(key.size == 32 && packed.size in 40..VaultFormat.MAX_MEDIA)
        val out = ByteArray(packed.size - 40)
        val cipher = packed.copyOfRange(24, packed.size)
        val ok = sodium.cryptoAeadXChaCha20Poly1305IetfDecrypt(out, null, null, cipher, cipher.size.toLong(),
            aad, aad.size.toLong(), packed.copyOfRange(0, 24), key)
        if (!ok) { out.fill(0); return null }
        return out
    }
    fun boxKeys(): Pair<ByteArray, ByteArray> {
        val pk = ByteArray(32); val sk = ByteArray(32)
        demand(sodium.cryptoBoxKeypair(pk, sk), VaultError.UNAVAILABLE)
        return pk to sk
    }
    fun seal(plain: ByteArray, pk: ByteArray): ByteArray {
        demand(pk.size == 32)
        return ByteArray(plain.size + 48).also {
            demand(sodium.cryptoBoxSeal(it, plain, plain.size.toLong(), pk), VaultError.UNAVAILABLE)
        }
    }
    fun open(packed: ByteArray, pk: ByteArray, sk: ByteArray): ByteArray {
        demand(packed.size in 48..VaultFormat.MAX_RECORD && pk.size == 32 && sk.size == 32)
        val plain = ByteArray(packed.size - 48)
        if (!sodium.cryptoBoxSealOpen(plain, packed, packed.size.toLong(), pk, sk)) {
            plain.fill(0); throw VaultException(VaultError.CORRUPT)
        }
        return plain
    }
    fun verifyRegistration(request:KillTokenSigningRequest,signature:ByteArray):Boolean {
        if(signature.size!=64)return false
        val pk=KillTokenWire.accountBytes(request.scope.account);val input=request.signingInput()
        return try { sodium.cryptoSignVerifyDetached(signature,input,input.size,pk) }
        finally { pk.fill(0);input.fill(0) }
    }
    fun padded(body: ByteArray, size: Int): ByteArray = IntakeClock.spot("pad") { paddedOwned(body, size) }
    private fun paddedOwned(body: ByteArray, size: Int): ByteArray {
        demand(body.size <= size - 4 && size <= VaultFormat.MAX_MEDIA, VaultError.INVALID)
        return random(size).also { java.nio.ByteBuffer.wrap(it).putInt(body.size).put(body) }
    }
    fun unpad(padded: ByteArray, maximum:Int=VaultFormat.MAX_RECORD): ByteArray {
        val d = VaultFormat.Decoder(padded)
        return d.bytes(maximum) // Remaining bytes are authenticated random padding.
    }
}
