package com.skammessenger.history

import java.io.Closeable

/** Only exists inside a code+READ-key protected header. Never a record, backup or bridge value.
 *  Decoy keys are present only as a capsule wrapped by the decoy's own READ key, so erasing that key ends them. */
internal class DuressHeader private constructor(
    val decoyIndex:Int, internal val decoyGeneration:ByteArray, internal val descriptor:ByteArray,
    internal val poolSecret:ByteArray, internal val encryptedDecoyCapsule:ByteArray
):Closeable {
    private var closed=false
    private fun live()=demand(!closed,VaultError.STALE)
    fun encode(binding:ByteArray):ByteArray {
        live();demand(binding.size in 1..1024,VaultError.INVALID)
        return VaultFormat.pack {
            bytes(binding);int(KIND);int(VERSION);int(decoyIndex);bytes(decoyGeneration)
            bytes(descriptor);bytes(poolSecret);bytes(encryptedDecoyCapsule)
        }.also { if(it.size>MAX_BYTES) { it.fill(0);throw VaultException(VaultError.INVALID) } }
    }
    override fun close() {
        listOf(decoyGeneration,descriptor,poolSecret,encryptedDecoyCapsule).forEach { it.fill(0) };closed=true
    }
    companion object {
        const val KIND=2
        /** Version 1 carried raw decoy keys. It is rejected, never migrated or read as a fallback. */
        const val VERSION=2
        const val MAX_BYTES=3072
        /** Keystore AES-GCM IV 12 + tag 16 + a non-empty wrapped body. */
        const val MIN_CAPSULE=29
        const val MAX_CAPSULE=1536
        fun create(index:Int,generation:ByteArray,descriptor:ByteArray,secret:ByteArray,capsule:ByteArray):DuressHeader {
            demand(index in 0 until VaultFormat.SLOTS && generation.size==32 && descriptor.size==64 &&
                secret.size==32 && capsule.size in MIN_CAPSULE..MAX_CAPSULE,VaultError.INVALID)
            return DuressHeader(index,generation.copyOf(),descriptor.copyOf(),secret.copyOf(),capsule.copyOf())
        }
        fun decode(raw:ByteArray,expectedBinding:ByteArray):DuressHeader {
            demand(raw.size in 1..MAX_BYTES && expectedBinding.size in 1..1024)
            val d=VaultFormat.Decoder(raw)
            demand(VaultFormat.equal(d.bytes(1024),expectedBinding))
            demand(d.int()==KIND && d.int()==VERSION)
            val index=d.int();val owned=mutableListOf<ByteArray>()
            try {
                fun field(max:Int)=d.bytes(max).also { owned.add(it) }
                val generation=field(32);val descriptor=field(64);val secret=field(32);val capsule=field(MAX_CAPSULE);d.end()
                demand(index in 0 until VaultFormat.SLOTS && generation.size==32 && descriptor.size==64 &&
                    secret.size==32 && capsule.size>=MIN_CAPSULE)
                return DuressHeader(index,generation,descriptor,secret,capsule).also { owned.clear() }
            } finally { owned.forEach { it.fill(0) } }
        }
    }
}
