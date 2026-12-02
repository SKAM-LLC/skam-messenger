package com.skammessenger

import java.io.Closeable

/** Native-only revocable identity admission. No private key, persistent identifier or JS bridge. */
internal class NativeIdentitySessions {
    @Volatile private var current:NativeIdentitySession?=null
    private val listeners=LinkedHashMap<Any,()->Unit>()
    @Synchronized fun replace(account:String):NativeIdentitySession {
        invalidate()
        return NativeIdentitySession(this,account).also { current=it }
    }
    @Synchronized fun invalidate() {
        current=null // All previous leases fail BEFORE callbacks, including same-account reloads (ABA).
        val callbacks=listeners.values.toList();listeners.clear()
        var failure:Throwable?=null
        callbacks.forEach { try { it() } catch(e:Throwable) { if(failure==null)failure=e } }
        failure?.let { throw it }
    }
    fun snapshot():NativeIdentitySession?=current
    fun isCurrent(session:NativeIdentitySession)=current===session
    /** Callbacks MUST fence atomic admission first. Optional cleanup may only be enqueued on
     * a guaranteed non-inline private queue: never execute cleanup or wait for a vault, network,
     * worker or UI monitor here. Existing runtime/storage callbacks remain atomic-only. */
    @Synchronized fun subscribe(session:NativeIdentitySession,revoke:()->Unit):Closeable {
        session.requireCurrent()
        val key=Any();listeners[key]=revoke
        return Closeable { synchronized(this) { listeners.remove(key) };Unit }
    }
    /** Native retention is short, synchronous and non-destructive. It must not
     * wait, run cleanup or enter account/store/SDK callbacks under this monitor. */
    @Synchronized internal fun subscribeCaptured(session:NativeIdentitySession,
        revoke:()->Unit,beforeStart:(Closeable)->Unit):Closeable {
        session.requireCurrent()
        val key=Any()
        val removal=Closeable {synchronized(this) {listeners.remove(key)};Unit}
        beforeStart(removal) // Exact registration cleanup owned BEFORE registry mutation.
        // A native retention callback can reenter/revoke; never register an old identity.
        session.requireCurrent()
        try {listeners[key]=revoke;return removal}
        catch(failure:Throwable) {
            try {removal.close()} catch(cleanup:Throwable) {
                if(cleanup!==failure && failure.suppressed.none {it===cleanup})failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }
}
internal class NativeIdentitySession internal constructor(private val source:NativeIdentitySessions,val account:String) {
    fun requireCurrent() { check(source.isCurrent(this)) { "Account session revoked" } }
    internal fun onRevokedCaptured(revoke:()->Unit,beforeStart:(Closeable)->Unit):Closeable=
        source.subscribeCaptured(this,revoke,beforeStart)
    fun onRevoked(revoke:()->Unit):Closeable=source.subscribe(this,revoke)
}
