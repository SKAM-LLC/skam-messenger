package com.skammessenger

import com.goterl.lazysodium.interfaces.PwHash
import com.sun.jna.NativeLong
import java.nio.CharBuffer

/** Versioned, fixed-cost profiles. Untrusted backup headers cannot choose cost.
 * v1: legacy account backups. v2: Argon2id 1.3, 3 passes, 256 MiB.
 */
internal object PasswordKdf {
    const val CURRENT = 2
    private val sodium by lazy { SodiumRuntime.instance }
    @Synchronized fun derive(password:CharArray,salt:ByteArray,version:Int):ByteArray {
        require(salt.size==16 && version in 1..2 && password.size<=4096)
        // Point 50 (audit 2026-10-13): a pre-sized output that is wiped, so no outgrown encoder buffer keeps the password.
        val encoded=java.nio.ByteBuffer.allocate(password.size*3)
        val bytes=try {
            val encoder=Charsets.UTF_8.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
            // Review 2026-10-13 (P3-3): an output that did not fit would key the vault to a truncated password.
            check(encoder.encode(CharBuffer.wrap(password),encoded,true).isUnderflow && encoder.flush(encoded).isUnderflow) { "password encoding" }
            encoded.flip();ByteArray(encoded.remaining()).also { encoded.get(it) }
        } finally { encoded.array().fill(0) }
        val key=ByteArray(32)
        try {
            check(sodium.cryptoPwHash(key,key.size,bytes,bytes.size,salt,
                if(version==1)2L else 3L,NativeLong(if(version==1)67108864L else 268435456L),
                PwHash.Alg.PWHASH_ALG_ARGON2ID13)) { "Недостаточно памяти для защиты копии" }
            return key
        } catch(e:Throwable) { key.fill(0);throw e }
        finally {bytes.fill(0)}
    }
}
