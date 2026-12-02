package com.skammessenger.history

import com.skammessenger.SodiumRuntime
import com.skammessenger.NativeCryptoInputs
import java.io.Closeable
import java.security.MessageDigest

/** Owned native-only identity copy. Never a PluginMethod/JSON/String; callers close it on every path. */
internal class NativeAccountIdentity private constructor(private val publicKey:ByteArray,private val secretKey:ByteArray):Closeable {
    private var closed=false
    @Synchronized fun <T> useKeys(block:(ByteArray,ByteArray)->T):T {
        demand(!closed,VaultError.LOCKED);return block(publicKey,secretKey)
    }
    @Synchronized override fun close() { closed=true;publicKey.fill(0);secretKey.fill(0) }
    fun requireAccount(account:String) = useKeys { pk,_ ->
        val expected=NativeCryptoInputs.decodeBase64Url(account)
        try { demand(expected.size==32 && MessageDigest.isEqual(pk,expected),VaultError.WRONG_SCOPE) }
        finally { expected.fill(0) }
    }
    fun same(other:NativeAccountIdentity):Boolean {
        val copy=useKeys { pk,sk -> pk.copyOf() to sk.copyOf() }
        try { return other.useKeys { pk,sk -> MessageDigest.isEqual(copy.first,pk) && MessageDigest.isEqual(copy.second,sk) } }
        finally { copy.first.fill(0);copy.second.fill(0) }
    }
    companion object {
        private val sodium by lazy { SodiumRuntime.instance }
        fun copy(pk:ByteArray,sk:ByteArray):NativeAccountIdentity {
            demand(pk.size==32 && sk.size==64,VaultError.INVALID)
            val public=pk.copyOf();val secret=sk.copyOf();val seed=secret.copyOfRange(0,32)
            val derivedPublic=ByteArray(32);val derivedSecret=ByteArray(64)
            try {
                demand(sodium.cryptoSignSeedKeypair(derivedPublic,derivedSecret,seed),VaultError.UNAVAILABLE)
                // Checking only the trailing public bytes of an Ed25519 secret would accept a forged seed.
                demand(MessageDigest.isEqual(public,derivedPublic) && MessageDigest.isEqual(secret,derivedSecret),VaultError.INVALID)
                return NativeAccountIdentity(public,secret)
            } catch(e:Throwable) { public.fill(0);secret.fill(0);throw e }
            finally { seed.fill(0);derivedPublic.fill(0);derivedSecret.fill(0) }
        }
    }
}

/** Kind 10 subtype 4; double-wrapped under an identity-specific slot-root domain. */
internal object NativeAccountIdentityCodec {
    fun encode(identity:NativeAccountIdentity):ByteArray=identity.useKeys { pk,sk ->
        VaultFormat.pack { int(1);int(4);bytes(pk);bytes(sk) }
    }
    fun decode(raw:ByteArray):NativeAccountIdentity {
        val d=VaultFormat.Decoder(raw);demand(d.int()==1 && d.int()==4)
        val pk=d.bytes(32);var sk:ByteArray?=null
        try {
            sk=d.bytes(64);d.end();demand(pk.size==32 && sk.size==64)
            try { return NativeAccountIdentity.copy(pk,sk) }
            catch(e:VaultException) { if(e.code==VaultError.INVALID)throw VaultException(VaultError.CORRUPT);throw e }
        } finally { pk.fill(0);sk?.fill(0) }
    }
}
