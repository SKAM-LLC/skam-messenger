package com.skammessenger.chats

/** The code one phone shows for a pair made in person - its account and a fresh secret
 * (32 bytes) - as the other phone's camera reads it: skam-pair:1:<account>:<secret>. Nothing else is in it. */
internal object PairCode {
    private val TEXT=Regex("skam-pair:1:([A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]):([A-Za-z0-9_-]{42}[AEIMQUYcgkosw048])")
    private const val FLAGS=android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
    fun text(account:String,secret:ByteArray):String {
        require(secret.size==32)
        return "skam-pair:1:"+account+":"+android.util.Base64.encodeToString(secret,FLAGS)
    }
    /** The account and the secret, or null for any other text. */
    fun parse(text:String):Pair<String,ByteArray>? {
        val m=TEXT.matchEntire(text.trim()) ?: return null
        val secret=runCatching { android.util.Base64.decode(m.groupValues[2],FLAGS) }.getOrNull()?.takeIf { it.size==32 } ?: return null
        return m.groupValues[1] to secret
    }
}
