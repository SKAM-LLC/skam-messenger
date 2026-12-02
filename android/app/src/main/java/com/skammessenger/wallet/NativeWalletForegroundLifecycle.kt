package com.skammessenger.wallet

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import com.skammessenger.history.demand
import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher

/** Native system-only prompt boundary; production implementation cannot select QA auto-auth. */
internal interface NativeWalletSystemPrompt {
    fun request(title:String,cipher:Cipher,authorized:(Cipher)->Unit,cancelled:()->Unit)
    fun cancel()
}

/** One prepared operation from THIS lifecycle/channel. No seed/key or account choice. */
internal class NativeWalletPrepared internal constructor(
    internal val operation:NativeRemoteWalletUnlock,internal val cipher:Cipher,
)

/** Real native lifecycle consumer for an already issued main-process foreground lease.
 * Production attaches the exact ComponentActivity, observes START/STOP/DESTROY and listens
 * for SCREEN_OFF. No second SQLite store, global wallet source, QA flag, Intent-selected
 * crypto provider or JS visibility assertion. Host must still implement slot public/control
 * custody and explicit native launch; attaching this adapter does not authorize spending.
 * Fixture lifecycle/prompt/provider injection is native-only and never reachable by bridge. */
internal class NativeWalletForegroundLifecycle private constructor(
    context:Context,private val lifecycle:Lifecycle,
    private val channel:NativeWalletForegroundChannel,private val prompt:NativeWalletSystemPrompt,
    private val opener:(NativeWalletLeaseChannel)->NativeRemoteWalletUnlock,
    elapsed:()->Long,
):Closeable {
    private val app=context.applicationContext
    private val main=Handler(Looper.getMainLooper())
    private val delivery=NativeWalletDeliveryFence()
    private val preparing=AtomicBoolean(false)
    private val prepared=AtomicReference<NativeWalletPrepared?>(null)
    private val operation=AtomicReference<NativeRemoteWalletUnlock?>(null)
    private val pulsing=AtomicInteger(0)
    private val delivering=AtomicBoolean(false)
    private val policy=WalletForegroundPolicy(elapsed)
    private val worker=ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(1),ThreadPoolExecutor.AbortPolicy())
    private val pulseWorker=ThreadPoolExecutor(2,2,0L,TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(1),ThreadPoolExecutor.AbortPolicy())
    // UI-owned references contain no recovery/plaintext and are cleared on every terminal path.
    private var cancelled:(()->Unit)?=null
    private var authorized:Cipher?=null
    private var onAuthorized:((NativeRemoteWalletUnlock,Cipher)->Unit)?=null
    private var promptRequested=false
    private var registered=false
    private val observer=LifecycleEventObserver { _,event ->
        when(event) {
            Lifecycle.Event.ON_START -> {
                if(!policy.started())close() else { startTick();deliverIfVisible() }
            }
            Lifecycle.Event.ON_STOP -> if(!policy.stopped())close()
            Lifecycle.Event.ON_DESTROY -> close()
            else -> Unit // Pause is NOT background; no caller-supplied exemption.
        }
    }
    private val screen=object:BroadcastReceiver() {
        override fun onReceive(context:Context?,intent:Intent?) {
            if(intent?.action==Intent.ACTION_SCREEN_OFF)close()
        }
    }
    private val tick=object:Runnable {
        override fun run() {
            if(delivery.isClosed())return
            if(!policy.eligible()){android.util.Log.w("SKAM","wallet visit: its policy ended it (deadline or not in front)");close();return}
            // At most two pulse exchanges; CHECK/auth delivery never occupies these lanes.
            if(pulsing.get()<2) {
                pulsing.incrementAndGet()
                try { pulseWorker.execute {
                    try {
                        if(current())channel.pulse()
                        if(!current())close()
                    } catch(_:Exception) { close() }
                    finally { pulsing.decrementAndGet() }
                } } catch(_:RejectedExecutionException) { pulsing.decrementAndGet();close() }
            }
            if(!delivery.isClosed())main.postDelayed(this,PULSE_INTERVAL_MS)
        }
    }
    init {
        ui();demand(lifecycle.currentState!=Lifecycle.State.DESTROYED,VaultError.LOCKED)
        try {
            ContextCompat.registerReceiver(app,screen,IntentFilter(Intent.ACTION_SCREEN_OFF),ContextCompat.RECEIVER_NOT_EXPORTED)
            registered=true;lifecycle.addObserver(observer) // Replays genuine current state if already STARTED.
        } catch(error:Exception) { close();throw VaultException(VaultError.UNAVAILABLE) }
    }
    private fun ui() { demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE) }
    private fun current():Boolean=!delivery.isClosed() && policy.eligible()
    /** Read-only, for the host's screen: false once this visit ended (STOP outside the prompt, screen off, deadline, close). */
    internal fun isOpen():Boolean=current()
    private fun requireCurrent() { demand(current(),VaultError.LOCKED) }
    private fun startTick() { main.removeCallbacks(tick);main.post(tick) }
    private fun submit(action:()->Unit) {
        try { worker.execute(action) } catch(_:RejectedExecutionException) { close() }
    }
    /** Worker public metadata request on THIS channel. UI admission only narrows
     * original visible/lease guards; no renewal, prompt exemption, TAKE or recovery. */
    fun catalogue(request:org.json.JSONObject,admitted:()->Boolean):org.json.JSONObject {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        requireCurrent();demand(policy.visible()&&admitted(),VaultError.LOCKED)
        val metadata=channel as? NativeWalletCatalogueChannel ?: throw VaultException(VaultError.UNAVAILABLE)
        val result=metadata.catalogue(request)
        requireCurrent();demand(policy.visible()&&admitted(),VaultError.LOCKED)
        return result
    }
    /** Worker prepares exactly one operation; no key/provider work happens on UI. Caller
     * passes this capsule to authorize on UI; another capsule/cipher is never accepted. */
    fun prepare():NativeWalletPrepared {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        requireCurrent();demand(policy.visible(),VaultError.LOCKED)
        demand(preparing.compareAndSet(false,true),VaultError.LOCKED)
        var owned:NativeRemoteWalletUnlock?=null
        var handedOff=false
        try {
            requireCurrent()
            owned=opener(channel);operation.set(owned)
            requireCurrent();demand(policy.visible(),VaultError.LOCKED)
            val ready=NativeWalletPrepared(owned,owned.cipher)
            prepared.set(ready);requireCurrent();handedOff=true;return ready
        } catch(error:Exception) { throw VaultException((error as? VaultException)?.code ?: VaultError.UNAVAILABLE) }
        finally { if(!handedOff) {
            prepared.set(null)
            if(owned!=null)operation.compareAndSet(owned,null)
            try { owned?.close() } finally { close() }
        } }
    }
    /** A creation visit's account phrase, once (16 bytes; the caller wipes them).
     * Worker. */
    fun phrase():ByteArray {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        requireCurrent();demand(policy.visible(),VaultError.LOCKED)
        val sealed=channel as? NativeWalletSealedChannel ?: throw VaultException(VaultError.UNAVAILABLE)
        val bytes=sealed.phrase()
        try { requireCurrent();demand(bytes.size==com.skammessenger.history.NativePhraseSeed.ENTROPY,VaultError.INVALID);return bytes }
        catch(error:Throwable) { bytes.fill(0);throw error }
    }
    /** This account's fingerprint record (alias, sealed record, AAD) for the
     * wallet's own prompt, or null when its SKAM fingerprint is off (the SKAM PIN is asked). Worker. */
    fun fingerRecord():Pair<String,ByteArray>? {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        requireCurrent();demand(policy.visible(),VaultError.LOCKED)
        val sealed=channel as? NativeWalletSealedChannel ?: throw VaultException(VaultError.UNAVAILABLE)
        val raw=try { sealed.finger() } catch(_:NativeWalletPresenceRefused) { return null }
        try {
            val d=com.skammessenger.history.VaultFormat.Decoder(raw)
            val alias=d.text(64);val wrapped=d.bytes(1024)
            try { d.end();return alias to wrapped } catch(e:Exception) { wrapped.fill(0);throw e }
        } catch(error:VaultException) { close();throw error }
        catch(_:Exception) { close();throw VaultException(VaultError.CORRUPT) }
        finally { raw.fill(0) }
    }
    /** The sealed wallet's one operation after the SKAM PIN's digits [code] or the opened fingerprint record [proof] (the
     * caller wipes both). A wrong one or the pause after wrong PINs throws [NativeWalletPresenceRefused] and the visit stays;
     * anything else ends it. Worker; [deliverSealed] on UI then hands it over. */
    fun prepareSealed(code:ByteArray?,proof:ByteArray?):NativeWalletPrepared {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        requireCurrent();demand(policy.visible(),VaultError.LOCKED)
        val sealed=channel as? NativeWalletSealedChannel ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(preparing.compareAndSet(false,true),VaultError.LOCKED)
        var owned:NativeRemoteWalletUnlock?=null
        var handedOff=false
        var refused=false
        try {
            val unsealed=try { sealed.unseal(code,proof) } catch(e:NativeWalletPresenceRefused) { refused=true;throw e }
            owned=NativeRemoteWalletUnlock.sealed(channel,unsealed);operation.set(owned)
            requireCurrent();demand(policy.visible(),VaultError.LOCKED)
            val ready=NativeWalletPrepared(owned,owned.cipher)
            prepared.set(ready);requireCurrent();handedOff=true;return ready
        } catch(e:NativeWalletPresenceRefused) { throw e }
        catch(error:Exception) { throw VaultException((error as? VaultException)?.code ?: VaultError.UNAVAILABLE) }
        finally {
            if(refused)preparing.set(false)
            else if(!handedOff) {
                prepared.set(null)
                if(owned!=null)operation.compareAndSet(owned,null)
                try { owned?.close() } finally { close() }
            }
        }
    }
    /** UI: the sealed operation prepared by [prepareSealed]; the SKAM check was its authorization (no system prompt). */
    fun deliverSealed(ready:NativeWalletPrepared,success:(NativeRemoteWalletUnlock,Cipher)->Unit):Boolean {
        ui()
        if(!current() || prepared.get()!==ready || promptRequested || !policy.visible() || !delivery.accept()){close();return false}
        promptRequested=true
        return try { success(ready.operation,ready.cipher);true } catch(_:Exception) { close();false }
    }
    /** UI: the wallet's own fingerprint prompt may cover this screen, once per visit and within the phone prompt's 90 s. */
    fun beginOwnPrompt():Boolean { ui();return current() && policy.beginPrompt() }
    fun endOwnPrompt():Boolean { ui();if(!policy.endPrompt()){close();return false};return true }
    /** Worker, inside a linked wallet's phone-confirmed operation: its sealed copy goes beside the custody (2026-10-18).
     * False when the store refused it (no PIN, already moved); the operation itself is unaffected. */
    fun reseal(envelope:ByteArray,seal:ByteArray):Boolean {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        requireCurrent()
        val sealed=channel as? NativeWalletSealedChannel ?: return false
        return try { sealed.reseal(envelope,seal);true } catch(_:Exception) { false }
    }
    /** Worker: a creation lease's one CREATE (WalletSealedCustody.Sealed's parts). */
    fun create(envelope:ByteArray,seal:ByteArray,accounts:String) {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        requireCurrent();demand(policy.visible(),VaultError.LOCKED)
        val sealed=channel as? NativeWalletSealedChannel ?: throw VaultException(VaultError.UNAVAILABLE)
        sealed.create(envelope,seal,accounts);requireCurrent()
    }
    /** Native host requests genuine system authorization of the exact prepared Cipher.
     * Success while the credential Activity covers us is held as a Cipher only; recovery
     * cannot run until this same Activity is STARTED again and the main lease rechecks. */
    fun authorize(title:String,ready:NativeWalletPrepared,
                  success:(NativeRemoteWalletUnlock,Cipher)->Unit,cancelled:()->Unit) {
        ui()
        if(!current() || prepared.get()!==ready || promptRequested || !policy.beginPrompt()) {
            close();try { cancelled() } catch(_:Exception) {};return
        }
        promptRequested=true;this.cancelled=cancelled;onAuthorized=success
        try { prompt.request(title,ready.cipher,{ cipher ->
            ui()
            if(!current() || prepared.get()!==ready || cipher!==ready.cipher){close();return@request}
            authorized=cipher;deliverIfVisible()
        },{ close() }) } catch(_:Exception) { close() }
    }
    private fun deliverIfVisible() {
        ui()
        val cipher=authorized ?: return
        val ready=prepared.get() ?: return
        if(!current()){close();return}
        if(!policy.visible() || !delivering.compareAndSet(false,true))return
        submit {
            try {
                // Foreground lanes keep pulsing while this exact-source CHECK awaits a reply.
                requireCurrent();demand(ready.operation.cipher===cipher,VaultError.INVALID)
                requireCurrent()
                main.post {
                    delivering.set(false)
                    if(!current()){close();return@post}
                    if(!policy.visible())return@post // Keep only Cipher until START, within original deadline.
                    if(authorized!==cipher || prepared.get()!==ready){close();return@post}
                    if(!policy.endPrompt()){close();return@post}
                    val callback=onAuthorized ?: run { close();return@post }
                    // A close that wins this same atomic state forbids success, even if
                    // its policy/transport cleanup has not run yet. Acceptance first
                    // does not protect recovery from any subsequent close/owner guard.
                    if(!delivery.accept()){close();return@post}
                    authorized=null;onAuthorized=null;cancelled=null
                    try { callback(ready.operation,cipher) } catch(_:Exception) { close() }
                }
            } catch(_:Exception) { delivering.set(false);close() }
        }
    }
    /** Atomic/local fences first. Main cleanup/cancellation and release never acquire
     * a recovery/store monitor or wait for Binder. Late replies cannot reopen this host. */
    override fun close() {
        if(!delivery.close())return
        policy.close()
        try { channel.close() } catch(_:Exception) { /* Continue local secret/callback cleanup. */ }
        try { operation.getAndSet(null)?.close() } catch(_:Exception) { /* Exact operation is fenced by channel/policy. */ }
        prepared.set(null)
        worker.shutdownNow();pulseWorker.shutdownNow()
        main.post {
            main.removeCallbacks(tick);lifecycle.removeObserver(observer)
            if(registered){registered=false;try { app.unregisterReceiver(screen) } catch(_:Exception) {}}
            authorized=null;onAuthorized=null
            val callback=cancelled;cancelled=null
            try { prompt.cancel() } catch(_:Exception) { /* Do not leak system/provider exceptions. */ }
            try { callback?.invoke() } catch(_:Exception) { /* Trusted host cannot obstruct cancellation. */ }
        }
    }
    companion object {
        const val PULSE_INTERVAL_MS=500L // Strictly inside main store's 3-second watchdog.
        /** Call on UI with the actual wallet host. A token alone cannot select a slot or
         * mint main admission. Existing rich/global WalletActivity is NOT wired here yet. */
        fun attach(activity:ComponentActivity,token:String):NativeWalletForegroundLifecycle {
            demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
            if(Build.VERSION.SDK_INT<30)throw VaultException(VaultError.UNAVAILABLE)
            val channel=NativeWalletForegroundTransport(activity,token)
            val auth=WalletAuthorization(activity)
            val prompt=object:NativeWalletSystemPrompt {
                override fun request(title:String,cipher:Cipher,authorized:(Cipher)->Unit,cancelled:()->Unit) =
                    auth.requestSystem(title,cipher,authorized,cancelled)
                override fun cancel()=auth.cancel()
            }
            return try { NativeWalletForegroundLifecycle(activity,activity.lifecycle,channel,prompt,
                NativeRemoteWalletUnlock::open,SystemClock::elapsedRealtime) }
            catch(error:Exception) { channel.close();throw VaultException((error as? VaultException)?.code ?: VaultError.UNAVAILABLE) }
        }
        internal fun isolated(context:Context,lifecycle:Lifecycle,channel:NativeWalletForegroundChannel,
                              prompt:NativeWalletSystemPrompt,
                              opener:(NativeWalletLeaseChannel)->NativeRemoteWalletUnlock,
                              elapsed:()->Long=SystemClock::elapsedRealtime):NativeWalletForegroundLifecycle =
            NativeWalletForegroundLifecycle(context,lifecycle,channel,prompt,opener,elapsed)
    }
}
