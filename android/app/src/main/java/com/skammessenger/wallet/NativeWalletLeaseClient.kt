package com.skammessenger.wallet

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.*
import com.skammessenger.history.NativeWalletLeaseBroker
import com.skammessenger.history.NativeWalletLeaseService
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import com.skammessenger.history.demand
import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Native transport only. No account/source chooser, local/global wallet lookup or key export.
 * Source/unknown/malformed replies permanently fence this channel. Only a strictly
 * decoded catalogue business refusal is nonterminal. It cannot reconnect itself
 * into a new slot admission. Caller must wipe an encrypted take result. */
internal interface NativeWalletLeaseChannel:Closeable {
    fun take():ByteArray
    fun check()
    /** Implementations MUST fence immediately without UI waits/crypto/recovery monitors.
     * Best-effort IPC release/secret cleanup is separate asynchronous work. */
    override fun close()
}

/** Public metadata on the same issued channel, never a recovery/expense grant. */
internal interface NativeWalletCatalogueChannel {
    fun catalogue(request:org.json.JSONObject):org.json.JSONObject
}

/** Only native lifecycle callers may pulse; the ordinary byte/recovery channel has no
 * implicit foreground renewal. Missing native UI pulses expire at the main store. */
internal interface NativeWalletForegroundChannel:NativeWalletLeaseChannel {
    fun pulse()
}

/** A sealed wallet's UNSEAL/FINGER refused without ending the visit - a wrong SKAM PIN or proof
 * (LOCKED), the pause after wrong PINs (BACKOFF), or no SKAM fingerprint for this account (UNAVAILABLE). */
internal class NativeWalletPresenceRefused(val code:VaultError):RuntimeException()

/** The SKAM-sealed wallet's exchanges on the same issued channel. */
internal interface NativeWalletSealedChannel {
    /** The creation lease's one CREATE. */
    fun create(envelope:ByteArray,seal:ByteArray,accounts:String)
    /** The sealed TAKE after the PIN's digits ([code]) or the opened fingerprint record ([proof]): packed (seal key, envelope). */
    fun unseal(code:ByteArray?,proof:ByteArray?):ByteArray
    /** This account's wallet fingerprint wrap: packed (alias, the seal key wrapped by that key). */
    fun finger():ByteArray
    /** A linked wallet's sealed copy after the visit's TAKE; any refusal is a [NativeWalletPresenceRefused]. */
    fun reseal(envelope:ByteArray,seal:ByteArray)
    /** A creation visit's account phrase, once (16 bytes; the caller wipes them). */
    fun phrase():ByteArray
}

/** Exact strict reply parser; kernel-provided sendingUid is checked before payload decoding.
 * Copies wallet ciphertext or bounded public catalogue data and wipes the received parcel's owned byte array on every path. */
internal object NativeWalletLeaseWire {
    private val errors=setOf(VaultError.LOCKED,VaultError.INVALID,VaultError.UNAVAILABLE,
        VaultError.CORRUPT,VaultError.CONFLICT,VaultError.FULL)
    fun decode(message:Message,what:Int):ByteArray? {
        var received:ByteArray?=null
        var copy:ByteArray?=null
        try {
            val sealedOp=what==NativeWalletLeaseService.CREATE || what==NativeWalletLeaseService.UNSEAL || what==NativeWalletLeaseService.FINGER ||
                what==NativeWalletLeaseService.RESEAL || what==NativeWalletLeaseService.PHRASE
            demand(what in 1..4 || what==NativeWalletLeaseService.CATALOGUE || sealedOp,VaultError.INVALID)
            demand(message.sendingUid==android.os.Process.myUid(),VaultError.INVALID)
            demand(message.what==what && message.obj==null && message.arg1==0 && message.arg2==0 &&
                message.replyTo==null,VaultError.INVALID)
            val data=message.peekData() ?: throw VaultException(VaultError.INVALID)
            received=data.get(NativeWalletLeaseService.CIPHERTEXT) as? ByteArray
            val status=data.get(NativeWalletLeaseService.STATUS) as? String
            if(status=="error" || status=="refused") {
                demand(data.keySet()==setOf(NativeWalletLeaseService.STATUS,NativeWalletLeaseService.ERROR),VaultError.INVALID)
                val raw=data.get(NativeWalletLeaseService.ERROR) as? String
                if(status=="refused" && (what==NativeWalletLeaseService.UNSEAL || what==NativeWalletLeaseService.FINGER || what==NativeWalletLeaseService.RESEAL)) {
                    val allowed=when(what) {
                        NativeWalletLeaseService.UNSEAL->setOf(VaultError.LOCKED,VaultError.BACKOFF)
                        NativeWalletLeaseService.FINGER->setOf(VaultError.UNAVAILABLE)
                        else->VaultError.entries.toSet()
                    }
                    throw NativeWalletPresenceRefused(allowed.firstOrNull { it.name==raw } ?: throw VaultException(VaultError.INVALID))
                }
                val error=errors.firstOrNull { it.name==raw } ?: throw VaultException(VaultError.INVALID)
                if(status=="refused") {
                    demand(what==NativeWalletLeaseService.CATALOGUE &&
                        error in setOf(VaultError.INVALID,VaultError.FULL,VaultError.CONFLICT),VaultError.INVALID)
                    throw WalletCatalog.RequestRefusal(error)
                }
                throw VaultException(error)
            }
            demand(status=="ok",VaultError.INVALID)
            val fields=if(what==NativeWalletLeaseService.TAKE || what==NativeWalletLeaseService.UNSEAL || what==NativeWalletLeaseService.FINGER ||
                what==NativeWalletLeaseService.PHRASE)
                setOf(NativeWalletLeaseService.STATUS,NativeWalletLeaseService.CIPHERTEXT)
                else if(what==NativeWalletLeaseService.CATALOGUE)setOf(NativeWalletLeaseService.STATUS,NativeWalletLeaseService.CATALOGUE_JSON)
                else setOf(NativeWalletLeaseService.STATUS)
            demand(data.keySet()==fields,VaultError.INVALID)
            if(what==NativeWalletLeaseService.TAKE) {
                val bytes=received ?: throw VaultException(VaultError.INVALID)
                demand(bytes.size in 37..WalletEnvelope.MAX_FILE_BYTES,VaultError.INVALID)
                copy=bytes.copyOf()
                WalletEnvelope.parse(copy) // Framing ONLY; no authentication or wallet ownership claim.
            }
            if(what==NativeWalletLeaseService.UNSEAL || what==NativeWalletLeaseService.FINGER) {
                val bytes=received ?: throw VaultException(VaultError.INVALID)
                demand(bytes.size in 1..NativeWalletLeaseClient.SEALED_REPLY_BYTES,VaultError.INVALID)
                copy=bytes.copyOf()
            }
            // A creation visit's account phrase - exactly its 16 bytes.
            if(what==NativeWalletLeaseService.PHRASE) {
                val bytes=received ?: throw VaultException(VaultError.INVALID)
                demand(bytes.size==com.skammessenger.history.NativePhraseSeed.ENTROPY,VaultError.INVALID)
                copy=bytes.copyOf()
            }
            if(what==NativeWalletLeaseService.CATALOGUE) {
                val json=data.get(NativeWalletLeaseService.CATALOGUE_JSON) as? String ?: throw VaultException(VaultError.INVALID)
                demand(json.length in 1..NativeWalletCatalogPort.REPLY_BYTES && Charsets.UTF_8.newEncoder().canEncode(json),VaultError.INVALID)
                copy=json.toByteArray(Charsets.UTF_8)
                demand(copy.size<=NativeWalletCatalogPort.REPLY_BYTES,VaultError.INVALID)
            }
            return copy
        } catch(refused:WalletCatalog.RequestRefusal) { copy?.fill(0);throw refused }
        catch(refused:NativeWalletPresenceRefused) { copy?.fill(0);throw refused }
        catch(error:VaultException) { copy?.fill(0);throw error }
        catch(_:Exception) { copy?.fill(0);throw VaultException(VaultError.INVALID) }
        finally {
            received?.fill(0)
            if(received==null)try { (message.peekData()?.get(NativeWalletLeaseService.CIPHERTEXT) as? ByteArray)?.fill(0) }
                catch(_:Exception) { /* Reject without raw parcel logs. */ }
        }
    }
}

/** Bound service requests run only off UI. Each exchange has a distinct reply Messenger and
 * bounded deadline; late replies cannot satisfy another exchange or restore a closed channel.
 * Default process is the authoritative slot owner; this class never opens its SQLite store. */
internal class NativeWalletLeaseClient(context:Context,private val token:String,private val releaseOnClose:Boolean=true):NativeWalletForegroundChannel,NativeWalletCatalogueChannel,NativeWalletSealedChannel {
    private val app=context.applicationContext
    private val ended=AtomicBoolean(false)
    private val taken=AtomicBoolean(false)
    private val exchangeMonitor=Any()
    private val pending=AtomicReference<CompletableFuture<ByteArray?>?>(null)
    /** Constructed only after this exchange's strict wire decoder admitted a refusal.
     * A binding/transport exception with the same public business type is still a fault. */
    private class CatalogueReplyRefused(val refusal:WalletCatalog.RequestRefusal):RuntimeException()
    /** Likewise for a sealed wallet's presence refusal: the visit stays. */
    private class PresenceReplyRefused(val refusal:NativeWalletPresenceRefused):RuntimeException()
    init { NativeWalletLeaseBroker.validateToken(token) }
    private fun worker() {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        demand(!ended.get(),VaultError.LOCKED)
    }
    override fun take():ByteArray {
        worker();demand(taken.compareAndSet(false,true),VaultError.LOCKED)
        return request(NativeWalletLeaseService.TAKE) ?: throw VaultException(VaultError.INVALID)
    }
    override fun check() {
        worker();demand(taken.get(),VaultError.LOCKED);request(NativeWalletLeaseService.CHECK)
    }
    override fun pulse() {
        worker();request(NativeWalletLeaseService.PULSE)
    }
    /** Same strict service/channel, no TAKE or automatic foreground renewal. */
    override fun catalogue(request:org.json.JSONObject):org.json.JSONObject {
        worker();val body=request.toString();NativeWalletCatalogPort.parseRequest(body)
        val bytes=this.request(NativeWalletLeaseService.CATALOGUE,body) ?: throw VaultException(VaultError.INVALID)
        try {return NativeWalletCatalogPort.parseReply(bytes)}
        catch(error:Exception){close();throw error}
        finally{bytes.fill(0)}
    }
    override fun create(envelope:ByteArray,seal:ByteArray,accounts:String) {
        worker();demand(taken.compareAndSet(false,true),VaultError.LOCKED)
        request(NativeWalletLeaseService.CREATE,null,android.os.Bundle().apply {
            putByteArray(NativeWalletLeaseService.ENVELOPE,envelope);putByteArray(NativeWalletLeaseService.SEAL,seal)
            putString(NativeWalletLeaseService.ACCOUNTS,accounts)
        })
    }
    override fun unseal(code:ByteArray?,proof:ByteArray?):ByteArray {
        // Neither: the PRESENT unseal - main allows it only within 60 s of this account's PIN or fingerprint.
        worker();demand(!taken.get() && (code==null || proof==null),VaultError.LOCKED)
        val bytes=request(NativeWalletLeaseService.UNSEAL,null,android.os.Bundle().apply {
            if(code!=null)putByteArray(NativeWalletLeaseService.CODE,code) else if(proof!=null)putByteArray(NativeWalletLeaseService.PROOF,proof)
        }) ?: throw VaultException(VaultError.INVALID)
        if(!taken.compareAndSet(false,true)){bytes.fill(0);throw VaultException(VaultError.LOCKED)}
        return bytes
    }
    override fun finger():ByteArray {
        worker();demand(!taken.get(),VaultError.LOCKED)
        return request(NativeWalletLeaseService.FINGER) ?: throw VaultException(VaultError.INVALID)
    }
    override fun phrase():ByteArray {
        worker();demand(!taken.get(),VaultError.LOCKED)
        return request(NativeWalletLeaseService.PHRASE) ?: throw VaultException(VaultError.INVALID)
    }
    override fun reseal(envelope:ByteArray,seal:ByteArray) {
        worker();demand(taken.get(),VaultError.LOCKED)
        // Best effort (independent review 2026-10-18): a timeout or fault here must not end the operation it follows.
        try { exchange(NativeWalletLeaseService.RESEAL,false,null,android.os.Bundle().apply {
            putByteArray(NativeWalletLeaseService.ENVELOPE,envelope);putByteArray(NativeWalletLeaseService.SEAL,seal)
        }) }
        catch(decoded:PresenceReplyRefused) { throw decoded.refusal }
        catch(error:VaultException) { throw NativeWalletPresenceRefused(error.code) }
        catch(_:Exception) { throw NativeWalletPresenceRefused(VaultError.UNAVAILABLE) }
    }
    private fun request(what:Int,catalogue:String?=null,extra:android.os.Bundle?=null):ByteArray? {
        worker()
        val began=android.os.SystemClock.elapsedRealtime()
        return try { exchange(what,false,catalogue,extra) }
        catch(decoded:CatalogueReplyRefused) {
            // Only this private receipt, created by the reply handler after strict
            // decoding, is nonterminal. Concurrent close still wins.
            worker();throw decoded.refusal
        }
        catch(decoded:PresenceReplyRefused) { worker();throw decoded.refusal }
        catch(error:VaultException) { ended(what,began,error.code.name);close();throw error }
        catch(_:Exception) { ended(what,began,"LOCKED");close();throw VaultException(VaultError.LOCKED) }
    }
    /** 2026-11-26 (bots: «Кошелёк аккаунта закрылся» at the first «Join pot»): which exchange ended a visit, after how long, and
     * its code - no token, request or reply. */
    private fun ended(what:Int,began:Long,code:String) {
        if(!ended.get())android.util.Log.w("SKAM","wallet visit: exchange "+what+" ended it after "+(android.os.SystemClock.elapsedRealtime()-began)+" ms: "+code)
    }
    private fun exchange(what:Int,cleanup:Boolean,catalogue:String?=null,extra:android.os.Bundle?=null):ByteArray?=synchronized(exchangeMonitor) {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        if(!cleanup)demand(!ended.get(),VaultError.LOCKED)
        val result=CompletableFuture<ByteArray?>()
        demand(pending.compareAndSet(null,result),VaultError.CONFLICT)
        var bound=false
        var output:ByteArray?=null
        val reply=Messenger(object:Handler(Looper.getMainLooper()) {
            override fun handleMessage(message:Message) {
                // Parser wipes ciphertext even on stale/dead replies. Never log raw parcel values.
                var decoded:ByteArray?=null
                try {
                    decoded=NativeWalletLeaseWire.decode(message,what)
                    if((!cleanup && ended.get()) || !result.complete(decoded))decoded?.fill(0)
                    else decoded=null // Ownership transferred to the waiting native worker.
                } catch(refused:WalletCatalog.RequestRefusal) { result.completeExceptionally(CatalogueReplyRefused(refused)) }
                catch(refused:NativeWalletPresenceRefused) { result.completeExceptionally(PresenceReplyRefused(refused)) }
                catch(error:VaultException) { result.completeExceptionally(error) }
                finally { decoded?.fill(0) }
            }
        })
        val connection=object:ServiceConnection {
            override fun onServiceConnected(name:ComponentName,binder:IBinder) {
                if(result.isDone || (!cleanup && ended.get()))return
                try { Messenger(binder).send(Message.obtain(null,what).apply {
                    data=Bundle().apply { putString(NativeWalletLeaseService.TOKEN,token);if(what==NativeWalletLeaseService.CATALOGUE)putString(NativeWalletLeaseService.REQUEST,catalogue);if(extra!=null)putAll(extra) };replyTo=reply
                }) } catch(_:Exception) { result.completeExceptionally(VaultException(VaultError.LOCKED)) }
            }
            private fun lost() { result.completeExceptionally(VaultException(VaultError.LOCKED)) }
            override fun onServiceDisconnected(name:ComponentName)=lost()
            override fun onBindingDied(name:ComponentName)=lost()
            override fun onNullBinding(name:ComponentName)=lost()
        }
        try {
            bound=app.bindService(Intent(app,NativeWalletLeaseService::class.java),connection,Context.BIND_AUTO_CREATE)
            demand(bound,VaultError.UNAVAILABLE)
            // Metadata is a bounded native Store exchange, not a foreground
            // pulse/TAKE. Its queue may legitimately outlast the short channel
            // deadline; this changes no owner/grant/expense authority or retry.
            // A PIN check derives keys and a new wallet is one store transaction: the sealed exchanges get the longer deadline.
            val deadline=if(what==NativeWalletLeaseService.CREATE ||
                what==NativeWalletLeaseService.UNSEAL || what==NativeWalletLeaseService.FINGER ||
                what==NativeWalletLeaseService.RESEAL)SEALED_DEADLINE_MS
                // 2026-11-26 (bots, «Кошелёк аккаунта закрылся» at the first PIN-confirmed «Join pot»/«Create pot»: «exchange 4
                // ended it after 2006 ms»): main's lease service answers on one worker, so a pulse waits there behind the PIN
                // check (4.5 s on an emulator, ~2 s on the phones). A pulse opens nothing; it may wait that long.
                else if(what==NativeWalletLeaseService.PULSE)PULSE_DEADLINE_MS else DEADLINE_MS
            output=try { result.get(deadline,TimeUnit.MILLISECONDS) }
                catch(error:ExecutionException) { throw when(val cause=error.cause) {
                    is CatalogueReplyRefused->cause
                    is PresenceReplyRefused->cause
                    is VaultException->cause
                    else->VaultException(VaultError.LOCKED)
                } }
                catch(error:InterruptedException) { Thread.currentThread().interrupt();throw VaultException(VaultError.LOCKED) }
                catch(_:Exception) { throw VaultException(VaultError.LOCKED) }
            if(!cleanup)demand(!ended.get(),VaultError.LOCKED)
            output
        } catch(error:Throwable) { output?.fill(0);throw error }
        finally {
            // A completed parcel may race timeout/close. Wipe any unclaimed owned result.
            pending.compareAndSet(result,null)
            if(!result.isDone)result.completeExceptionally(VaultException(VaultError.LOCKED))
            if(output==null && !result.isCompletedExceptionally)result.getNow(null)?.fill(0)
            if(bound)try { app.unbindService(connection) } catch(_:Exception) { /* No raw logs. */ }
        }
    }
    /** Atomic, nonblocking fence usable from UI/cancellation. Secret cleanup belongs to the
     * operation, not Binder. Best-effort release is bounded and never restores an admission. */
    override fun close() {
        if(!ended.compareAndSet(false,true))return
        pending.get()?.completeExceptionally(VaultException(VaultError.LOCKED))
        if(!releaseOnClose)return // Metadata client cannot finish/release an SDK Visit.
        try { cleanupWorker.execute {
            try { exchange(NativeWalletLeaseService.RELEASE,true) } catch(_:Exception) { /* TTL is the final fallback. */ }
        } } catch(_:java.util.concurrent.RejectedExecutionException) { /* No admission revival; server lease expires. */ }
    }
    companion object {
        const val DEADLINE_MS=2_000L
        const val PULSE_DEADLINE_MS=10_000L
        const val SEALED_DEADLINE_MS=20_000L
        /** A packed UNSEAL (seal key + envelope) or FINGER (alias + record + AAD) reply. */
        const val SEALED_REPLY_BYTES=32*1024
        private val cleanupWorker=ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,
            ArrayBlockingQueue<Runnable>(8),ThreadPoolExecutor.AbortPolicy())
    }
}
