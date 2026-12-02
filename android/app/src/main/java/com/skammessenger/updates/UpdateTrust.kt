package com.skammessenger.updates

internal object UpdateTrust {
    // Public Ed25519 verification key. Private signer is protected offline, outside repo/server.
    const val KEY_BASE64="SldEU8GJQO4vj9+HzUSiIZp5vJ85tXFNV5kTEbDTgXk="
    fun publicKey():ByteArray=android.util.Base64.decode(KEY_BASE64,android.util.Base64.NO_WRAP)
}
