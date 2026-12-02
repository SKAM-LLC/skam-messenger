package com.skammessenger.history

import java.net.HttpURLConnection
import java.net.URL

/** The duress code's deletion requests for the hidden accounts it erased - each
 * account's candidate set (its active token and a pending one) in ONE POST /duress-delete body, as the server expects
 * (public/js/kill-token-protocol.js redemptionBytes). Built natively from the accounts' own sealed pool cells, sent once on a
 * thread of its own, never logged or kept: a lost network loses the deletion (DURESS-LOCK-AND-VAULTS-SPEC §5.2, no queue). */
internal class KillTokenRedemption private constructor(val origin:String, private val body:ByteArray) {
    fun wipe() { body.fill(0) }
    internal fun bytes():ByteArray=body.copyOf() // Tests only.
    companion object {
        private val encoder=java.util.Base64.getUrlEncoder().withoutPadding()
        /** One account's redemption from its cell's candidates (the same origin and account), or null when there are none. */
        fun of(candidates:List<KillPoolCandidate>):KillTokenRedemption? {
            if(candidates.isEmpty())return null
            val origin=candidates.first().origin();val account=candidates.first().accountKey()
            try {
                demand(candidates.size<=2 && candidates.all { c -> c.origin()==origin && c.accountKey().let { k -> try { VaultFormat.equal(k,account) } finally { k.fill(0) } } },VaultError.CORRUPT)
                val tokens=candidates.map { c -> c.token().let { t -> try { encoder.encodeToString(t) } finally { t.fill(0) } } }.distinct()
                val json="{\"v\":1,\"account\":\""+encoder.encodeToString(account)+"\",\"tokens\":["+tokens.joinToString(",") { "\"$it\"" }+"]}"
                return KillTokenRedemption(origin,json.toByteArray(Charsets.US_ASCII))
            } finally { account.fill(0) }
        }
        /** Sends each redemption in the background (a few tries while the network comes up), then wipes it. */
        fun send(list:List<KillTokenRedemption>) {
            if(list.isEmpty())return
            Thread({
                // Point 34 (audit 2026-10-20): not at the moment the decoy signs in from the same address - a random
                // 10-60 s first, so the server cannot pair the deletion with the visible account's sign-in by time.
                try { Thread.sleep(10_000L+java.security.SecureRandom().nextInt(50_000)) } catch(_:InterruptedException) { }
                for(r in list) {
                    try {
                        for(attempt in 0 until 4) {
                            if(post(r))break
                            Thread.sleep(5000L*(attempt+1))
                        }
                    } catch(_:Throwable) { } finally { r.wipe() }
                }
            },"skam-duress-delete").apply { isDaemon=true }.start()
        }
        /** True once the server answered (whatever it said: an unknown token answers the same as a used one). */
        private fun post(r:KillTokenRedemption):Boolean {
            val connection=try { URL(r.origin+"/duress-delete").openConnection() as HttpURLConnection } catch(_:Exception) { return false }
            return try {
                connection.requestMethod="POST";connection.doOutput=true;connection.connectTimeout=15000;connection.readTimeout=15000
                connection.instanceFollowRedirects=false;connection.useCaches=false
                connection.setRequestProperty("Content-Type","application/json")
                connection.setFixedLengthStreamingMode(r.body.size)
                connection.outputStream.use { it.write(r.body) }
                val status=connection.responseCode
                // The server's own answer only (2026-11-30 review: the proxy's redirect, 302, counted as answered and the
                // hidden accounts were never deleted): a 2xx, or one of its JSON refusals that a retry would not change.
                val json=(connection.contentType ?: "").lowercase().startsWith("application/json")
                status in 200..299 || (json && status in 400..499 && status!=429 && status!=408)
            } catch(_:Exception) { false } finally { connection.disconnect() }
        }
    }
}
