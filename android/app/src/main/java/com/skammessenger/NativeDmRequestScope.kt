package com.skammessenger

import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import com.skammessenger.ratchet.DmV2TransportFailure

/** Issued by native successful login. Object identity pins one socket, not just its account/origin.
 * Revocation callbacks may ONLY invalidate atomic storage epochs; no waits, network or UI work.
 */
internal class NativeDmConnection(val account:String,val origin:String,val identity:NativeIdentitySession) {
    private val active=AtomicBoolean(true)
    private class Revocation(val action:()->Unit) {
        private val finished=AtomicBoolean(false)
        fun fire() { if(finished.compareAndSet(false,true))action() }
        fun cancel() { finished.set(true) }
    }
    private val listeners=CopyOnWriteArrayList<Revocation>()
    fun requireCurrent() {
        check(active.get()) { "Connection revoked" }
        identity.requireCurrent()
        check(active.get()) { "Connection revoked" }
    }
    fun onRevoked(action:()->Unit):Closeable {
        val entry=Revocation(action);listeners.add(entry)
        // Registration racing revoke still observes the terminal state. Exactly once per entry.
        if(!active.get())entry.fire()
        return Closeable { entry.cancel();listeners.remove(entry);Unit }
    }
    fun revoke() {
        if(!active.compareAndSet(true,false))return
        val callbacks=listeners.toList();listeners.clear()
        // A broken observer cannot leave another runtime admitted or abort socket cleanup.
        callbacks.forEach { try { it.fire() } catch(_:Throwable) { /* admission is already closed */ } }
    }
}
/** One entry's stable server line. A lost socket (network, server restart) no longer
 * ends the entry: its runtime is pinned to this line instead of one socket. The line is fixed to the opened Slot's exact
 * identity session (new on every unlock), its account and origin, the exact Slot and capture, and the issuing NetPlugin's
 * private token; only that issuer attaches a socket it signed in and proved itself. A request still runs on exactly one
 * socket: the one current at its start, rechecked after its reply. Atomic only (no waits, network or UI work); a socket's
 * revocation clears only that socket, never a newer one. close is terminal: no socket can be attached afterwards. */
internal class NativeDmLine(private val issuer:Any,val account:String,val origin:String,
    val identity:NativeIdentitySession,private val slot:Any,private val capture:Any) {
    private val cur=AtomicReference<NativeDmConnection?>();private val shut=AtomicBoolean()
    private val sub=AtomicReference<Closeable?>()
    val closed get()=shut.get()
    fun belongsTo(s:Any,c:Any)=slot===s && capture===c
    fun issuedBy(token:Any)=issuer===token
    fun current():NativeDmConnection?=if(shut.get())null else cur.get()
    fun attach(token:Any,c:NativeDmConnection) {
        check(token===issuer && !shut.get()) {"Native line closed"}
        check(c.identity===identity && c.account==account && c.origin==origin) {"Native line scope changed"}
        c.requireCurrent()
        cur.set(c);sub.getAndSet(c.onRevoked {cur.compareAndSet(c,null)})?.close()
        if(shut.get()) {cur.set(null);sub.getAndSet(null)?.close()} // A close racing this attach still wins.
    }
    fun close() {shut.set(true);cur.set(null);sub.getAndSet(null)?.close()}
}
/** Whether a Net failure is an attempt's ordinary outcome, not a lifecycle fault. A lost
 * or timed-out socket and a server refusal of the sign-in always are; any other refusal is one only once the entry itself has
 * ended (lock, close, identity change; history's VaultException is an IllegalStateException). Everything else stays a fault: recorded
 * faults make the scope drain FAULTED, and a lock after a mere network drop then ended BLOCKED until a restart. */
internal fun isOrdinaryNetOutcome(error:Throwable,entryEnded:Boolean):Boolean = when(error) {
    is DmV2TransportFailure,is NetPlugin.NativeAuthenticationFailure,is java.util.concurrent.TimeoutException->true
    is IllegalStateException->entryEnded
    else->false
}
/** Whether a failed FIRST
 * connect met only the network - no socket, a lost one, no answer in time. Such an entry is kept and its session opens on its
 * empty line; the reconnect loop dials later. A server refusal of the sign-in (deleted, suspended, update required or any other
 * answer: [NetPlugin.NativeAuthenticationFailure]) and everything else still end the entry. Unlike [isOrdinaryNetOutcome], a
 * refusal is no network outcome here. */
internal fun isOfflineNetOutcome(error:Throwable):Boolean =
    error is DmV2TransportFailure || error is java.util.concurrent.TimeoutException
/** The server's refusal of a sign-in because this account was deleted there
 * (server/index.js "Account permanently deleted"; the page's handleNativeLoginRefusal reads the same words). Such an account is erased from this phone too, and the erasure core needs an open owner - so a first connect
 * refused this way keeps its code-checked entry like one without a network: it opens on its empty line (never signed in
 * again) for the erase screen only. */
/** A first connect met no network on an entry opened without a code (by the device
 * record): such an entry is not opened offline, it ends; the page says why and tries again when the network returns. */
internal class NativeOfflineCodeRequired(cause:Throwable):RuntimeException("Без сети аккаунт открывается только с кодом",cause)
/** Checklist point 25: another device of the account removed this phone (its enrolment says revoked).
 * The page hears DEVICE_REVOKED and says so; the entry ends as no lifecycle fault. */
internal fun isDeviceRevoked(error:Throwable):Boolean =
    error is com.skammessenger.ratchet.EnrollmentException && error.code=="revoked"
internal const val DEVICE_REVOKED_TEXT="Этот телефон отключён от аккаунта на другом устройстве"
/** Review 2026-10-15 (M2): the server refuses this device, but no signed own list proves the removal (or no network to read
 * it): DEVICE_REVOKED_UNCONFIRMED - said, never an erase offered, no lifecycle fault. */
internal const val REVOKED_UNCONFIRMED="revoked-unconfirmed"
internal fun isDeviceRevokedUnconfirmed(error:Throwable):Boolean =
    error is com.skammessenger.ratchet.EnrollmentException && error.code==REVOKED_UNCONFIRMED
internal const val DEVICE_REVOKED_UNCONFIRMED_TEXT="Сервер не принимает этот телефон, но подтвердить, что его отключили, не удалось"
internal fun isDeletedAccountRefusal(error:Throwable):Boolean =
    error is NetPlugin.NativeAuthenticationFailure && error.publicCode=="AUTH_REJECTED" &&
        error.message?.let {Regex("^Account (permanently )?deleted$").matches(it)}==true
internal class NativeDmRequestScope private constructor(private val connection:NativeDmConnection) {
    internal fun identity()=connection.identity
    fun check(current:NativeDmConnection?,identity:NativeIdentitySession?) {
        if(current!==connection || identity!==connection.identity) fail()
        try { connection.requireCurrent() } catch(_:IllegalStateException) { fail() }
    }
    companion object {
        private fun fail():Nothing=throw DmV2TransportFailure("аккаунт или соединение изменились")
        fun begin(current:NativeDmConnection?,identity:NativeIdentitySession?,owner:String,
                  expectedIdentity:NativeIdentitySession?=null,expectedOrigin:String?=null,
                  expectedConnection:NativeDmConnection?=null):NativeDmRequestScope {
            if(current==null || current.account!=owner || current.identity.account!=owner ||
                (expectedIdentity!=null && current.identity!==expectedIdentity) ||
                (expectedOrigin!=null && current.origin!=expectedOrigin) ||
                (expectedConnection!=null && current!==expectedConnection)) fail()
            return NativeDmRequestScope(current).also { it.check(current,identity) }
        }
    }
}
