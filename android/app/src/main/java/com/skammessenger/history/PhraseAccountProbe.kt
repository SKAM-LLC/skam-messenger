package com.skammessenger.history

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import com.skammessenger.BuildConfig
import com.skammessenger.SodiumRuntime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * 12 words carry a 4-bit checksum, so about one typo in 16 still makes a
 * valid phrase - of another key - and the restore signed in with it, which the server takes as a new account: an empty one,
 * silently. Before a typed phrase is restored, its key signs in once ([check]) without a name and asks for an existing
 * account only: the server answers ACCOUNT_NOT_FOUND (or, before that change, refuses the nameless registration) and nothing
 * is made, here or there. A key's owner alone can ask - the sign-in is proven by its signature, as any sign-in.
 */
internal object PhraseAccountProbe {
    enum class Outcome { FOUND, NOT_FOUND, UNREACHABLE }

    private const val DOMAIN = "SKAM-auth-v1:"
    private const val CHALLENGE_BYTES = 32
    private val client by lazy { OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build() }

    /** What a nameless sign-in of an unknown key gets from a server without ACCOUNT_NOT_FOUND (server/index.js handleAuth):
     * only the registration's own refusals - the account is not there. */
    private fun notFound(answer: JSONObject): Boolean {
        if (answer.optString("code") == "ACCOUNT_NOT_FOUND") return true
        val error = answer.optString("error")
        return error == "укажите имя" || error.startsWith("слишком много новых аккаунтов")
    }

    /** Off Main: whether [seed]'s account is on this build's server. The caller keeps and wipes [seed]. Any answer but the
     * not-found ones counts as found (deleted, suspended, an update needed: the restore itself says those). */
    fun check(seed: ByteArray): Outcome {
        demand(seed.size == 32, VaultError.INVALID)
        val url = if (BuildConfig.QA_BUILD) BuildConfig.QA_SERVER_URL else "wss://app.skammessenger.com"
        val pk = ByteArray(32); val sk = ByteArray(64)
        if (!SodiumRuntime.instance.cryptoSignSeedKeypair(pk, sk, seed)) { sk.fill(0); return Outcome.UNREACHABLE }
        val key = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(pk)
        val answer = CompletableFuture<JSONObject>()
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (m.optString("t") == "challenge" && !answer.isDone) {
                    val challenge = runCatching { java.util.Base64.getUrlDecoder().decode(m.optString("challenge")) }.getOrNull()
                    if (challenge == null || challenge.size != CHALLENGE_BYTES) { answer.completeExceptionally(IllegalStateException("challenge")); return }
                    val signed = DOMAIN.toByteArray(Charsets.UTF_8) + challenge
                    val sig = ByteArray(64)
                    val ok = synchronized(sk) { SodiumRuntime.instance.cryptoSignDetached(sig, signed, signed.size.toLong(), sk) }
                    if (!ok) { answer.completeExceptionally(IllegalStateException("sign")); return }
                    webSocket.send(JSONObject().put("id", 1).put("t", "auth").put("clientBuild", BuildConfig.VERSION_CODE).put("pubkey", key)
                        .put("sig", java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(sig)).put("existing", true).toString())
                    return
                }
                if (m.optInt("id", -1) == 1) answer.complete(m)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { answer.completeExceptionally(t) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { answer.completeExceptionally(IllegalStateException("closed $code")) }
        }
        val socket = try { client.newWebSocket(Request.Builder().url(url).build(), listener) } catch (_: Throwable) { sk.fill(0); return Outcome.UNREACHABLE }
        try {
            val m = answer.get(15, TimeUnit.SECONDS)
            return if (m.optString("t") == "error" && notFound(m)) Outcome.NOT_FOUND else Outcome.FOUND
        } catch (_: Throwable) {
            return Outcome.UNREACHABLE
        } finally {
            synchronized(sk) { sk.fill(0) }
            runCatching { socket.close(1000, "probe") }
        }
    }
}
