package com.skammessenger.link

/**
 * The server's gateway key. A packet carried for a contact holds, beside the envelope
 * sealed for the receiving device, the same envelope sealed for this key (crypto_box_seal); a carrier with the internet hands
 * that box to the server (relay_dm_v2), which alone opens it. The secret half is on the server only; this is the public one of
 * the server this build talks to.
 */
internal object RelayGate {
    private const val PROD="MSniVXQGKEDoxXhQ3sNfZbAlDOMwQ8VEKa3DrepSDUE"
    private const val QA="UbuCiLz4gjSkgZ80VETk0pIML6O7AoHWUzh7yz3En0U"
    private fun key():ByteArray=java.util.Base64.getUrlDecoder().decode(if(com.skammessenger.BuildConfig.QA_BUILD)QA else PROD)
    /** [plain] sealed for the server (48 bytes more); null when it could not be. */
    fun seal(plain:ByteArray):ByteArray? {
        val pub=key();if(pub.size!=32)return null
        val out=ByteArray(plain.size+48)
        return if(com.skammessenger.SodiumRuntime.instance.cryptoBoxSeal(out,plain,plain.size.toLong(),pub))out else null
    }
}
