package com.skammessenger.wallet

import android.content.Context
import android.os.Looper
import com.skammessenger.history.VaultError
import com.skammessenger.history.demand
import java.util.concurrent.atomic.AtomicBoolean

/** Same opaque main lease, separate native exchanges. TAKE/CHECK can never hold the
 * foreground clients' exchange monitor. Two bounded pulse lanes permit overlap while
 * a prior reply is delayed; neither can mint/renew an expired main capability. */
internal class NativeWalletForegroundTransport(context:Context,token:String):NativeWalletForegroundChannel,NativeWalletCatalogueChannel,NativeWalletSealedChannel {
    private val source=NativeWalletLeaseClient(context,token)
    private val pulses=Array(2) { NativeWalletLeaseClient(context,token) }
    private val busy=Array(2) { AtomicBoolean(false) }
    private val ended=AtomicBoolean(false)
    private fun guard() {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        demand(!ended.get(),VaultError.LOCKED)
    }
    override fun take():ByteArray {
        guard();var bytes:ByteArray?=null
        try { bytes=source.take();guard();return bytes }
        catch(error:Exception) { bytes?.fill(0);close();throw error }
    }
    override fun check() {
        guard()
        try { source.check();guard() } catch(error:Exception) { close();throw error }
    }
    /** Public metadata uses the original source lane and exact token. Foreground
     * pulses stay on their original independent clients; no TAKE or renewal here. */
    override fun catalogue(request:org.json.JSONObject):org.json.JSONObject {
        guard()
        // Caller syntax is checked before the source lane. No IPC/admission/write
        // was attempted, so a rejected local DTO cannot destroy the live visit.
        val copied=NativeWalletCatalogPort.parseRequest(request.toString())
        try {val result=source.catalogue(copied);guard();return result}
        catch(refused:WalletCatalog.RequestRefusal){guard();throw refused}
        catch(error:Exception){close();throw error}
    }
    /** The SKAM-sealed wallet's exchanges on the original source lane. A presence refusal keeps
     * the visit; anything else ends it, as TAKE's failures do. */
    override fun create(envelope:ByteArray,seal:ByteArray,accounts:String) {
        guard()
        try { source.create(envelope,seal,accounts);guard() } catch(error:Exception) { close();throw error }
    }
    override fun unseal(code:ByteArray?,proof:ByteArray?):ByteArray {
        guard();var bytes:ByteArray?=null
        try { bytes=source.unseal(code,proof);guard();return bytes }
        catch(refused:NativeWalletPresenceRefused) { guard();throw refused }
        catch(error:Exception) { bytes?.fill(0);close();throw error }
    }
    override fun phrase():ByteArray {
        guard();var bytes:ByteArray?=null
        try { bytes=source.phrase();guard();return bytes }
        catch(error:Exception) { bytes?.fill(0);close();throw error }
    }
    override fun finger():ByteArray {
        guard();var bytes:ByteArray?=null
        try { bytes=source.finger();guard();return bytes }
        catch(refused:NativeWalletPresenceRefused) { guard();throw refused }
        catch(error:Exception) { bytes?.fill(0);close();throw error }
    }
    override fun reseal(envelope:ByteArray,seal:ByteArray) {
        guard()
        try { source.reseal(envelope,seal) }
        catch(refused:NativeWalletPresenceRefused) { throw refused }
        catch(error:Exception) { throw NativeWalletPresenceRefused(VaultError.UNAVAILABLE) }
    }
    override fun pulse() {
        guard()
        val index=busy.indices.firstOrNull { busy[it].compareAndSet(false,true) }
            ?: throw com.skammessenger.history.VaultException(VaultError.FULL)
        try { pulses[index].pulse();guard() }
        catch(error:Exception) { close();throw error }
        finally { busy[index].set(false) }
    }
    override fun close() {
        if(!ended.compareAndSet(false,true))return
        // All are immediate local fences; each independently wakes pending replies and
        // queues idempotent best-effort RELEASE of this same main capability.
        listOf(source,*pulses).forEach { try { it.close() } catch(_:Exception) {} }
    }
}
