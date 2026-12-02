package com.skammessenger.history

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Main-process endpoint for native-issued wallet leases. Same UID is the trust
 * boundary; it does not prove that a caller runs in a particular app process.
 */
class NativeWalletLeaseService : Service() {
    internal companion object {
        const val TAKE = 1
        const val CHECK = 2
        const val RELEASE = 3
        const val PULSE = 4
        const val CATALOGUE = 6
        /** CREATE stores a creation lease's new wallet; UNSEAL is a sealed
         * wallet's TAKE after the SKAM PIN (CODE) or the opened fingerprint record (PROOF); FINGER gives that record. */
        const val CREATE = 8
        const val UNSEAL = 9
        const val FINGER = 10
        /** A linked wallet's sealed copy after its phone-confirmed TAKE (2026-10-18). */
        const val RESEAL = 11
        /** A creation visit's account phrase, once (NativeWalletPhraseHandoff). */
        const val PHRASE = 12
        const val ENVELOPE = "envelope"
        const val SEAL = "seal"
        const val ACCOUNTS = "accounts"
        const val CODE = "code"
        const val PROOF = "proof"
        const val MAX_PROOF = 16 * 1024
        private val SEALED_OPS = setOf(CREATE, UNSEAL, FINGER, RESEAL, PHRASE)
        const val REQUEST = "request"
        const val CATALOGUE_JSON = "catalogue"
        const val QUEUE_CAPACITY = 8
        const val TOKEN = "token"
        const val STATUS = "status"
        const val ERROR = "error"
        const val CIPHERTEXT = "ciphertext"

        private val TOKEN_PATTERN = Regex("[A-Za-z0-9_-]{43}")
        private const val TOKEN_FLAGS = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP

        private fun canonicalToken(token: String): Boolean {
            if (!TOKEN_PATTERN.matches(token)) return false
            val bytes = try {
                Base64.decode(token, TOKEN_FLAGS)
            } catch (_: IllegalArgumentException) {
                return false
            }
            return try {
                bytes.size == 32 && Base64.encodeToString(bytes, TOKEN_FLAGS) == token
            } finally {
                bytes.fill(0)
            }
        }

        private fun publicError(failure: Exception): VaultError = when (failure) {
            is VaultException -> when (failure.code) {
                VaultError.LOCKED, VaultError.INVALID, VaultError.UNAVAILABLE,
                VaultError.CORRUPT, VaultError.CONFLICT, VaultError.FULL -> failure.code
                else -> VaultError.UNAVAILABLE
            }
            else -> VaultError.UNAVAILABLE
        }

        private fun sendReply(reply: Messenger, what: Int, data: Bundle) {
            // A dead client must not terminate the handler or the worker.
            runCatching { reply.send(Message.obtain(null, what).apply { this.data = data }) }
        }

        private fun sendError(reply: Messenger, what: Int, error: VaultError) {
            sendReply(reply, what, Bundle().apply {
                putString(STATUS, "error")
                putString(ERROR, error.name)
            })
        }
    }

    @Volatile private var destroyed = false
    private val worker = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(QUEUE_CAPACITY),
        ThreadPoolExecutor.AbortPolicy()
    )
    private val endpoint = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) {
            if (message.sendingUid != Process.myUid()) return
            val reply = message.replyTo ?: return
            val what = message.what
            if (what != TAKE && what != CHECK && what != RELEASE && what != PULSE && what != CATALOGUE &&
                what !in SEALED_OPS) {
                sendError(reply, what, VaultError.INVALID)
                return
            }
            if (destroyed) {
                sendError(reply, what, VaultError.UNAVAILABLE)
                return
            }
            var catalogueRequest:String?=null
            var sealed:SealedPayload?=null
            val token = try {
                // TAKE needs Binder's remote serialization/copy boundary before we
                // wipe owned bytes. This is not caller PID/process authentication.
                // CHECK/RELEASE have no byte payload and permit local replies.
                if ((what == TAKE || what in SEALED_OPS) && (reply.binder is Binder ||
                    reply.binder.queryLocalInterface("android.os.IMessenger") != null)) {
                    sendError(reply, what, VaultError.INVALID)
                    return
                }
                val data = message.peekData()
                val fields = when (what) {
                    CATALOGUE -> setOf(TOKEN, REQUEST)
                    CREATE -> setOf(TOKEN, ENVELOPE, SEAL, ACCOUNTS)
                    RESEAL -> setOf(TOKEN, ENVELOPE, SEAL)
                    // Neither a code nor a proof: the PRESENT unseal, allowed by the broker only within 60 s
                    // of this account's PIN or fingerprint.
                    UNSEAL -> if (data?.containsKey(CODE) == true) setOf(TOKEN, CODE) else if (data?.containsKey(PROOF) == true) setOf(TOKEN, PROOF) else setOf(TOKEN)
                    else -> setOf(TOKEN)
                }
                if (message.obj != null || message.arg1 != 0 || message.arg2 != 0 ||
                    data == null || data.keySet() != fields) {
                    SealedPayload.wipe(data)
                    sendError(reply, what, VaultError.INVALID)
                    return
                }
                val value = data.get(TOKEN) as? String
                if (value == null || !canonicalToken(value)) {
                    sendError(reply, what, VaultError.INVALID)
                    return
                }
                if(what==CATALOGUE) {
                    val raw=data.get(REQUEST) as? String ?: throw IllegalArgumentException()
                    require(raw.length in 1..com.skammessenger.wallet.NativeWalletCatalogPort.REQUEST_CHARS)
                    catalogueRequest=raw
                }
                if (what == CREATE || what == UNSEAL || what == RESEAL) sealed = SealedPayload.copy(data)
                value
            } catch (_: Exception) {
                SealedPayload.wipe(message.peekData())
                sealed?.close()
                sendError(reply, what, VaultError.INVALID)
                return
            }
            val request=try{LeaseRequest(what, token, reply, catalogueRequest, sealed)}
                catch(failure:Throwable){sealed?.close();throw failure}
            try {
                // Do not retain the recycled incoming Message or its Bundle.
                worker.execute(request)
            } catch (_: RejectedExecutionException) {
                request.unavailable()
            } catch(failure:Throwable){sealed?.close();throw failure}
        }
    })

    /** Queued requests retain bounded input/reply only. They never contain ciphertext. */
    private inner class LeaseRequest(
        private val what: Int,
        private val token: String,
        private val reply: Messenger,
        private val catalogueRequest:String?=null,
        private val sealed:SealedPayload?=null
    ) : Runnable {
        fun unavailable(){try{sendError(reply, what, VaultError.UNAVAILABLE)}finally{sealed?.close()}}

        override fun run() {
            if (destroyed || Thread.currentThread().isInterrupted) {
                unavailable()
                return
            }
            var ciphertext: ByteArray? = null
            var catalogue:String?=null
            try {
                // Resolving the global endpoint and all broker calls stay off main.
                val broker = NativeWalletLeaseEndpoint.broker
                when (what) {
                    TAKE -> ciphertext = broker.takeRemote(token)
                    CHECK -> broker.check(token)
                    RELEASE -> broker.release(token)
                    PULSE -> broker.pulse(token)
                    CATALOGUE -> catalogue=broker.catalogueRemote(token,checkNotNull(catalogueRequest))
                    CREATE -> checkNotNull(sealed).let { broker.createRemote(token,it.envelope!!,it.seal!!,checkNotNull(it.accounts)) }
                    RESEAL -> checkNotNull(sealed).let { broker.resealRemote(token,it.envelope!!,it.seal!!) }
                    UNSEAL -> {
                        val (packed,seal)=checkNotNull(sealed).let { broker.unsealRemote(token,it.code,it.proof) }
                        try { ciphertext=VaultFormat.pack { bytes(seal);bytes(packed) } } finally { seal.fill(0);packed.fill(0) }
                    }
                    PHRASE -> ciphertext=broker.phraseRemote(token)
                    FINGER -> {
                        val (alias,wrapped)=broker.fingerRemote(token)
                        try { ciphertext=VaultFormat.pack { text(alias);bytes(wrapped) } } finally { wrapped.fill(0) }
                    }
                }
                if (destroyed || Thread.currentThread().isInterrupted) {
                    unavailable()
                    return
                }
                sendReply(reply, what, Bundle().apply {
                    putString(STATUS, "ok")
                    if (what == TAKE || what == UNSEAL || what == FINGER || what == PHRASE) putByteArray(CIPHERTEXT, ciphertext)
                    if (what == CATALOGUE) putString(CATALOGUE_JSON,catalogue)
                })
            } catch (refused: NativeWalletLeaseBroker.PresenceRefused) {
                // A wrong PIN/proof, a pause, or no fingerprint: the broker rechecked the visit; it stays.
                if (!destroyed && !Thread.currentThread().isInterrupted && (what == UNSEAL || what == FINGER || what == RESEAL))
                    sendReply(reply, what, Bundle().apply { putString(STATUS, "refused"); putString(ERROR, refused.code.name) })
                else sendError(reply, what, VaultError.UNAVAILABLE)
            } catch (failure: Exception) {
                // Only an explicit catalogue business refusal that survived the
                // broker's exact source postcheck is nonterminal. No raw exception,
                // source error or other opcode can acquire this disposition.
                if(!destroyed && !Thread.currentThread().isInterrupted && what==CATALOGUE &&
                    failure is com.skammessenger.wallet.WalletCatalog.RequestRefusal &&
                    failure.code in setOf(VaultError.INVALID,VaultError.FULL,VaultError.CONFLICT) &&
                    failure.cause==null && failure.suppressed.isEmpty()) {
                    sendReply(reply,what,Bundle().apply{putString(STATUS,"refused");putString(ERROR,failure.code.name)})
                } else sendError(reply, what, if (destroyed || Thread.currentThread().isInterrupted)
                    VaultError.UNAVAILABLE else publicError(failure))
            } finally {
                // TAKE admits only remote replies. Messenger.send serializes before
                // returning (or failing), so these owned bytes can now be wiped.
                ciphertext?.fill(0)
                sealed?.close()
            }
        }
    }

    /** CREATE/UNSEAL inputs copied off the incoming Bundle before the async boundary (its arrays are wiped), bounded and
     * strictly typed: the envelope, the 32-byte seal key and public addresses; or the PIN's digits, or the opened record. */
    private class SealedPayload private constructor(val envelope:ByteArray?,val seal:ByteArray?,val accounts:String?,
                                                    val code:CharArray?,val proof:ByteArray?):java.io.Closeable {
        override fun close() { envelope?.fill(0);seal?.fill(0);code?.fill('\u0000');proof?.fill(0) }
        companion object {
            fun wipe(data:Bundle?) {
                for (key in listOf(ENVELOPE, SEAL, CODE, PROOF)) try { (data?.get(key) as? ByteArray)?.fill(0) } catch (_: Exception) {}
            }
            fun copy(data:Bundle):SealedPayload {
                var envelope:ByteArray?=null;var seal:ByteArray?=null;var code:CharArray?=null;var proof:ByteArray?=null
                try {
                    if (data.containsKey(ENVELOPE)) {
                        val e = data.get(ENVELOPE) as ByteArray
                        require(e.size in 37..com.skammessenger.wallet.WalletEnvelope.MAX_FILE_BYTES); envelope = e.copyOf()
                        val k = data.get(SEAL) as ByteArray
                        require(k.size == NativeHistoryStore.WALLET_SEAL_BYTES); seal = k.copyOf()
                        val accounts = data.get(ACCOUNTS) as String? // CREATE only; RESEAL has none.
                        require(accounts == null || accounts.length in 1..4096)
                        return SealedPayload(envelope, seal, accounts, null, null).also { wipe(data) }
                    }
                    if (data.containsKey(CODE)) {
                        val c = data.get(CODE) as ByteArray
                        require(c.size in 4..64 && c.all { it in '0'.code.toByte()..'9'.code.toByte() || it == '-'.code.toByte() })
                        code = CharArray(c.size) { c[it].toInt().toChar() }
                        return SealedPayload(null, null, null, code, null).also { wipe(data) }
                    }
                    if (!data.containsKey(PROOF)) return SealedPayload(null, null, null, null, null) // UNSEAL PRESENT.
                    val p = data.get(PROOF) as ByteArray
                    require(p.size in 1..MAX_PROOF); proof = p.copyOf()
                    return SealedPayload(null, null, null, null, proof).also { wipe(data) }
                } catch (e: Exception) {
                    envelope?.fill(0);seal?.fill(0);code?.fill('\u0000');proof?.fill(0);wipe(data);throw e
                }
            }
        }
    }

    override fun onBind(intent: Intent): IBinder = endpoint.binder

    override fun onDestroy() {
        destroyed = true
        // No queued task has obtained bytes. Give each a terminal response without
        // accessing or closing the global broker (other leases may still use it).
        worker.shutdownNow().forEach { (it as? LeaseRequest)?.unavailable() }
        super.onDestroy()
    }
}
