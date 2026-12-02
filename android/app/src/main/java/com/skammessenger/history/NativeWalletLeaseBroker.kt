package com.skammessenger.history

import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import java.io.Closeable
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/** Main-process transport admission, NOT spending authorization. Issued only by a trusted
 * native caller holding the EXACT account-slot object. No mint/enumerate/select operation
 * exists on IPC/JS. Ciphertext can be copied once; system auth and remote material fencing
 * are separate mandatory steps. Process death loses every admission; nothing is persisted. */
internal class NativeWalletLeaseBroker(
    private val elapsed:()->Long=SystemClock::elapsedRealtime,
):Closeable {
    private val monitor=Any()
    private val leases=LinkedHashMap<String,Lease>()
    private val closed=AtomicBoolean(false)
    /** [sealed]: the account's own SKAM-sealed wallet (UNSEAL after its PIN/fingerprint, never TAKE). [creation]: no wallet
     * yet; the lease admits one CREATE only. */
    private class Lease(val slot:NativeAccountSlot,val born:Long,val digest:ByteArray,
                        val foreground:HistoryRemoteAdmission?,val sealed:Boolean=false,val creation:Boolean=false):Closeable {
        val ended=AtomicBoolean(false)
        val taken=AtomicBoolean(false)
        var subscription:Closeable?=null
        /** A visit's last good pulse: a lease with the wallet window's
         * admission lives [TTL_MS] after it, never past [VISIT_MAX_MS] from its birth; one without, [TTL_MS] from birth. */
        @Volatile var pulsedAt:Long=born
        fun expired(now:Long):Boolean=now<born ||
            (if(foreground!=null)now-maxOf(born,pulsedAt)>=TTL_MS || now-born>=VISIT_MAX_MS else now-born>=TTL_MS)
        override fun close() {
            ended.set(true);foreground?.close();subscription?.close()
            // No secret material is retained; digest is immutable while a concurrent check runs.
        }
    }
    private fun worker() {
        check(Looper.myLooper()!=Looper.getMainLooper()) { "Wallet lease work must run off UI" }
        demand(!closed.get(),VaultError.LOCKED)
    }
    private fun prune(now:Long) {
        val retired=synchronized(monitor) {
            val out=leases.values.filter { it.ended.get() || it.expired(now) }
            leases.entries.removeAll { it.value in out };out
        }
        // Never acquire identity/store monitors while holding the registry monitor.
        retired.forEach { it.close() }
    }
    private fun guard(lease:Lease) {
        demand(!closed.get() && !lease.ended.get() && !lease.expired(elapsed()),VaultError.LOCKED)
        lease.foreground?.requireCurrent()
        lease.slot.requireWalletOwner()
        lease.foreground?.requireCurrent()
        demand(!closed.get() && !lease.ended.get() && !lease.expired(elapsed()),VaultError.LOCKED)
    }
    private fun source(lease:Lease):ByteArray {
        guard(lease)
        var result:ByteArray?=null
        try {
            lease.slot.withWalletCiphertext { custody -> custody.loan { packed ->
                guard(lease)
                val hash=VaultFormat.digest(packed)
                try { demand(VaultFormat.equal(hash,lease.digest),VaultError.CONFLICT) }
                finally { hash.fill(0) }
                result=packed.copyOf()
            } }
            guard(lease);return result!!
        } catch(e:Throwable) { result?.fill(0);throw e }
    }
    private fun lookup(token:String):Lease {
        worker();validateToken(token);prune(elapsed())
        return synchronized(monitor) { leases[token] } ?: throw VaultException(VaultError.LOCKED)
    }
    private fun retire(token:String,lease:Lease) {
        lease.ended.set(true)
        synchronized(monitor) { if(leases[token]===lease)leases.remove(token) }
        lease.close()
    }
    /** The account/server/generation are captured from a native object, never caller strings.
     * Missing/corrupt custody cannot mint a capability or consult the global wallet. */
    fun issue(slot:NativeAccountSlot):String = issueCaptured(slot,null)
    /** Trusted native launcher only; remote TAKE must use this foreground-bound form. */
    fun issueForeground(slot:NativeAccountSlot):String {
        worker();val admission=slot.beginWalletForeground()
        return try { issueCaptured(slot,admission) }
        catch(error:Throwable) { admission.close();throw error }
    }
    private fun issueCaptured(slot:NativeAccountSlot,foreground:HistoryRemoteAdmission?):String {
        worker();slot.requireWalletOwner()
        val born=elapsed();demand(born>=0,VaultError.UNAVAILABLE)
        val digest=slot.withWalletCiphertext { custody -> custody.loan(VaultFormat::digest) }
        return publish(Lease(slot,born,digest,foreground,sealed=slot.walletSealed()))
    }
    /** The trusted native launcher's lease for creating THIS account's first wallet. No custody
     * exists, so no TAKE, UNSEAL, CHECK or catalogue; one CREATE, foreground pulses and release. */
    fun issueCreation(slot:NativeAccountSlot):String {
        worker();val admission=slot.beginWalletForeground()
        val lease=try {
            demand(!slot.walletPresent(),VaultError.CONFLICT)
            val born=elapsed();demand(born>=0,VaultError.UNAVAILABLE)
            Lease(slot,born,ByteArray(0),admission,sealed=true,creation=true)
        } catch(error:Throwable) { admission.close();throw error }
        return publish(lease) // A failed publish closes the lease and with it the admission.
    }
    private fun publish(lease:Lease):String {
        val slot=lease.slot
        var published:String?=null
        try {
            // Callback may run under identity monitor: ONLY atomic invalidation, no registry IO.
            lease.subscription=try { slot.identity.onRevoked { lease.ended.set(true) } }
                catch(_:IllegalStateException) { throw VaultException(VaultError.LOCKED) }
            guard(lease);prune(elapsed())
            val raw=ByteArray(32)
            val token=try { SecureRandom().nextBytes(raw);encodeToken(raw) } finally { raw.fill(0) }
            synchronized(monitor) {
                demand(!closed.get() && !lease.ended.get(),VaultError.LOCKED)
                demand(leases.size<MAX_LEASES,VaultError.FULL)
                demand(!leases.containsKey(token),VaultError.CONFLICT)
                leases[token]=lease;published=token
            }
            guard(lease);return token
        } catch(e:Throwable) {
            published?.let { retire(it,lease) } ?: lease.close();throw e
        }
    }
    /** Caller owns/wipes encrypted bytes. Successful or failed source access consumes take;
     * replay cannot loan a second copy. Replayed take alone does not revoke valid check/release. */
    fun take(token:String):ByteArray {
        val lease=lookup(token)
        // A sealed wallet's recovery leaves only through UNSEAL, after its PIN or fingerprint.
        if(lease.sealed){retire(token,lease);throw VaultException(VaultError.LOCKED)}
        demand(lease.taken.compareAndSet(false,true),VaultError.LOCKED)
        return try { source(lease) } catch(e:Throwable) { retire(token,lease);throw e }
    }
    /** IPC copying is available only with a live, native-issued foreground admission.
     * Local fixture take remains separate and cannot be used by the Binder endpoint. */
    fun takeRemote(token:String):ByteArray {
        val lease=lookup(token)
        demand(lease.foreground!=null,VaultError.LOCKED)
        return take(token)
    }
    /** Native remote lifecycle pulse. No begin, arbitrary timeout, revival or account selection. */
    fun pulse(token:String) {
        val lease=lookup(token)
        val foreground=lease.foreground ?: throw VaultException(VaultError.LOCKED)
        try { guard(lease);foreground.pulse();guard(lease);lease.pulsedAt=maxOf(lease.pulsedAt,elapsed()) }
        catch(error:Throwable) { retire(token,lease);throw error }
    }
    /** Public catalogue only. Uses the same native-issued exact foreground lease;
     * no TAKE/key bytes, account selector, implicit pulse, SDK or spend permission. */
    fun catalogueRemote(token:String,request:String):String {
        val lease=lookup(token)
        demand(lease.foreground!=null && !lease.creation,VaultError.LOCKED)
        source(lease).fill(0) // Original immutable ciphertext fingerprint; no TAKE or remote bytes.
        var refused:com.skammessenger.wallet.WalletCatalog.RequestRefusal?=null
        val result=try {com.skammessenger.wallet.NativeWalletCatalogPort.perform(lease.slot,request)}
            catch(expected:com.skammessenger.wallet.WalletCatalog.RequestRefusal){refused=expected;null}
        // A business refusal is reported only after the SAME original admission and
        // immutable custody fingerprint recheck. A source/cleanup fault still wins.
        try {source(lease).fill(0)}catch(error:Throwable){
            refused?.let{if(it!==error)error.addSuppressed(it)};throw error
        }
        refused?.let{throw it};return checkNotNull(result)
    }
    /** No success before take, no expiry refresh. Rechecks exact source/admission each time.
     * This does not remotely revoke bytes already delivered and is NOT a signing permission. */
    fun check(token:String) {
        val lease=lookup(token);demand(lease.taken.get() && !lease.creation,VaultError.LOCKED)
        try { source(lease).fill(0) } catch(e:Throwable) { retire(token,lease);throw e }
    }
    /** A wrong SKAM PIN or fingerprint proof (LOCKED), the pause after wrong PINs (BACKOFF), or
     * no SKAM fingerprint for this account (UNAVAILABLE): the visit and its lease stay, the person may try again. */
    internal class PresenceRefused(val code:VaultError):RuntimeException()
    private fun refusal(token:String,lease:Lease,error:VaultException,refused:Set<VaultError>):Throwable {
        if(error.code !in refused){retire(token,lease);return error}
        return try { guard(lease);PresenceRefused(error.code) } catch(lost:Throwable) { retire(token,lease);lost }
    }
    /** The creation lease's one CREATE: the wallet process's sealed new wallet goes into this exact slot
     * (WalletSealedCustody.store, one transaction). The lease stays for the visit's pulses until it is released. */
    fun createRemote(token:String,envelope:ByteArray,seal:ByteArray,accounts:String) {
        val lease=lookup(token)
        demand(lease.creation && lease.foreground!=null,VaultError.LOCKED)
        demand(lease.taken.compareAndSet(false,true),VaultError.LOCKED)
        // Committed means created: no lease check after the store's own transaction may turn that into a refusal (review).
        try { guard(lease);com.skammessenger.wallet.WalletSealedCustody.store(lease.slot,envelope,seal,accounts) }
        catch(error:Throwable) { retire(token,lease);throw error }
    }
    /** A creation visit's account phrase, once - put by the
     * main process right before this visit, after the account's own code or the phone's screen lock opened it
     * (NativeWalletPhraseHandoff). The wallet is made and sealed in the wallet process from it, as every new wallet is. */
    fun phraseRemote(token:String):ByteArray {
        val lease=lookup(token)
        demand(lease.creation && lease.foreground!=null && !lease.taken.get(),VaultError.LOCKED)
        try { guard(lease) } catch(error:Throwable) { retire(token,lease);throw error }
        return NativeWalletPhraseHandoff.take(lease.slot.account.account) ?: throw VaultException(VaultError.UNAVAILABLE)
    }
    /** A sealed wallet's fingerprint wrap for the wallet process's own prompt: (alias, the seal key wrapped by that key). */
    fun fingerRemote(token:String):Pair<String,ByteArray> {
        val lease=lookup(token)
        demand(lease.foreground!=null && lease.sealed && !lease.creation && !lease.taken.get(),VaultError.LOCKED)
        try { guard(lease) } catch(error:Throwable) { retire(token,lease);throw error }
        val record=try { lease.slot.walletFingerWrap() }
            catch(error:VaultException) { throw refusal(token,lease,error,setOf(VaultError.UNAVAILABLE)) }
            catch(error:Throwable) { retire(token,lease);throw error }
        try { guard(lease);return record } catch(error:Throwable) { record.second.fill(0);retire(token,lease);throw error }
    }
    /** A sealed wallet's TAKE: after this account's SKAM PIN ([code]) or its opened fingerprint record ([proof]), the visit's
     * one copy of the ciphertext and the seal key (both wiped by the caller). Consumes the lease's take like TAKE. */
    fun unsealRemote(token:String,code:CharArray?,proof:ByteArray?):Pair<ByteArray,ByteArray> {
        val lease=lookup(token)
        // Neither a code nor a proof is the PRESENT unseal - only within 60 s of this account's PIN or
        // fingerprint (WalletOpenGate.freshPresence); otherwise a refusal that keeps the visit, and the wallet asks as before.
        val present=code==null && proof==null
        demand(lease.foreground!=null && lease.sealed && !lease.creation && (present || (code==null)!=(proof==null)),VaultError.LOCKED)
        demand(!lease.taken.get(),VaultError.LOCKED)
        try { guard(lease) } catch(error:Throwable) { retire(token,lease);throw error }
        val owner=lease.slot.account.account
        if(present && !com.skammessenger.wallet.WalletOpenGate.freshPresence(owner))
            throw refusal(token,lease,VaultException(VaultError.LOCKED),setOf(VaultError.LOCKED))
        // The PIN (or fingerprint record) check runs under the store's monitor for seconds: the visit's window is held across it.
        if(!present)try { lease.foreground?.hold(HistoryLockPolicy.REMOTE_HOLD_MAX_MS) } catch(error:Throwable) { retire(token,lease);throw error }
        val started=elapsed()
        val seal=try {
                (if(code!=null)lease.slot.unsealWalletWithCode(code) else if(proof!=null)lease.slot.unsealWalletWithFinger(proof) else lease.slot.unsealWalletPresent())
                    .also { if(!present)com.skammessenger.wallet.WalletOpenGate.markPresent(owner) } }
            catch(error:VaultException) { throw refusal(token,lease,error,setOf(VaultError.LOCKED,VaultError.BACKOFF)) }
            catch(error:Throwable) { retire(token,lease);throw error }
            // The PIN check derives every slot's key under the store's monitor while the visit's pulses wait for it.
            finally { android.util.Log.w("SKAM","timing: wallet unseal "+(elapsed()-started)+" ms ("+(if(code!=null)"pin" else if(proof!=null)"finger" else "present")+")") }
        // Back to the ordinary window at once (a pulse), so the hold never outlasts the check.
        if(!present)try { lease.foreground?.pulse();lease.pulsedAt=maxOf(lease.pulsedAt,elapsed()) } catch(error:Throwable) { seal.fill(0);retire(token,lease);throw error }
        try {
            if(code!=null)makeFingerWrap(lease,seal)
            demand(lease.taken.compareAndSet(false,true),VaultError.LOCKED)
            source(lease).fill(0) // The custody this visit was issued for is still the account's.
            var envelope:ByteArray?=null
            lease.slot.withWalletSealedEnvelope { it.loan { packed -> envelope=packed.copyOf() } }
            try { guard(lease);return envelope!! to seal } catch(error:Throwable) { envelope?.fill(0);throw error }
        } catch(error:Throwable) { seal.fill(0);retire(token,lease);throw error }
    }
    /** After this account's PIN opened the seal (and only then): when its SKAM fingerprint is on and no usable wrap exists, a
     * fresh per-use biometric key wraps the seal key for the wallet's own fingerprint prompt. Best effort: the PIN operation
     * goes on whatever happens here. The key is made outside the store's monitor. */
    private fun makeFingerWrap(lease:Lease,seal:ByteArray) {
        try {
            if(!lease.slot.walletFingerWrapNeeded())return
            val (alias,public)=com.skammessenger.wallet.WalletFingerKey.create()
            val stored=try {
                val wrapped=com.skammessenger.wallet.WalletFingerKey.wrap(public,seal)
                // The wrap it replaced (an invalidated key, or one made under an earlier fingerprint record) leaves the Keystore.
                try { lease.slot.storeWalletFingerWrap(alias,wrapped)?.let { com.skammessenger.wallet.WalletFingerKey.delete(it) };true }
                finally { wrapped.fill(0) }
            } catch(_:Exception) { false }
            if(!stored)com.skammessenger.wallet.WalletFingerKey.delete(alias)
        } catch(_:Exception) { }
    }
    /** A linked wallet's move to the SKAM confirmation (2026-10-18): after this visit's phone-confirmed TAKE, the
     * wallet process's sealed copy of the same recovery and its seal key go beside the custody the lease was issued for. Any
     * refusal is the store's (no PIN, already moved, another custody) and leaves the visit as it is. */
    fun resealRemote(token:String,copy:ByteArray,seal:ByteArray) {
        val lease=lookup(token)
        demand(lease.foreground!=null && !lease.sealed && !lease.creation && lease.taken.get(),VaultError.LOCKED)
        guard(lease)
        try { lease.slot.storeWalletReseal(lease.digest,copy,seal) }
        catch(error:VaultException) { guard(lease);throw PresenceRefused(error.code) }
        guard(lease)
    }
    fun release(token:String) {
        worker();validateToken(token)
        val lease=synchronized(monitor) { leases.remove(token) }
        lease?.close() // Unknown canonical capabilities release idempotently.
    }
    override fun close() {
        closed.set(true)
        val retired=synchronized(monitor) { leases.values.toList().also { leases.clear() } }
        retired.forEach { it.close() } // Never closes the selected account slot.
    }
    companion object {
        const val TTL_MS=120_000L
        /** A pulsed wallet visit's whole life at most (the lock policy's wallet window has the same bound). */
        const val VISIT_MAX_MS=HistoryLockPolicy.WALLET_MAX_MS
        const val MAX_LEASES=4
        private fun encodeToken(raw:ByteArray):String=Base64.encodeToString(raw,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        internal fun validateToken(token:String) {
            demand(token.length==43 && token.matches(Regex("[A-Za-z0-9_-]{43}")),VaultError.INVALID)
            val raw=try { Base64.decode(token,Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING) }
                catch(_:IllegalArgumentException) { throw VaultException(VaultError.INVALID) }
            try { demand(raw.size==32 && encodeToken(raw)==token,VaultError.INVALID) }
            finally { raw.fill(0) }
        }
    }
}

/** Main service and future trusted native launcher only. Remote process has a DIFFERENT
 * process-local instance and cannot mint a main capability. No ordinary caller is wired yet. */
internal object NativeWalletLeaseEndpoint {
    val broker=NativeWalletLeaseBroker()
}
