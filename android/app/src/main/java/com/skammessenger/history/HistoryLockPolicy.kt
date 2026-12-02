package com.skammessenger.history

import java.util.Collections
import java.util.IdentityHashMap

/** Native object identity only, never a caller account/token string. Admission is single-use
 * even after watchdog retirement, clear(), another policy or a new main window. */
internal class HistoryRemoteMarker {
    internal val consumed=java.util.concurrent.atomic.AtomicBoolean(false)
}

internal enum class HistoryAutoLock(val milliseconds: Long) {
    IMMEDIATE(0), THIRTY_SECONDS(30_000), ONE_MINUTE(60_000), FIVE_MINUTES(300_000)
}

/** Monotonic deadline, independent of Handler delays and wall-clock changes. An optional expiry hook must only revoke an atomic epoch, never acquire a store monitor. */
internal class HistoryLockPolicy(private val now: () -> Long) {
    private val visible = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    private var backgroundAt: Long? = null
    private var configurationGrace = 0L
    private var delay = HistoryAutoLock.IMMEDIATE
    // Native handoff only: not a caller-selected timeout or an Android pause exemption.
    // Each marker is unique to one captured admission; alive MUST be atomic-only.
    /** [max]: how long from its birth it may be renewed - [REMOTE_MAX_MS] for a system picker, [WALLET_MAX_MS] for the wallet's
     * own window, which stays only while it pulses every [REMOTE_PULSE_MS]
     * from its STARTED lifecycle and ends at its STOP or the screen going off, as the main window counts while started. */
    private class Remote(val born:Long,var observed:Long,var until:Long,val alive:()->Boolean,val max:Long)
    private val remote=IdentityHashMap<HistoryRemoteMarker,Remote>()
    private fun isAlive(action:()->Boolean):Boolean=try { action() } catch(_:Exception) { false }
    private fun retireRemote() {
        if(remote.isEmpty())return
        val at=now()
        val removed=remote.entries.filter { at<it.value.observed || at>=it.value.until || !isAlive(it.value.alive) }
        val lastDeadline=removed.maxOfOrNull { minOf(at,it.value.until) }
        removed.forEach { remote.remove(it.key) }
        if(visible.isEmpty() && remote.isEmpty() && backgroundAt==null && lastDeadline!=null) {
            backgroundAt=lastDeadline;configurationGrace=0
        }
    }
    private fun backgroundIfInvisible(at:Long) {
        if(visible.isEmpty() && remote.isEmpty() && backgroundAt==null) {
            backgroundAt=at;configurationGrace=0
        }
    }
    /** Native launcher must still be visibly STARTED; expired background cannot be reopened.
     * A missing remote receiver expires in three seconds, independent of Handler delivery.
     * No duplicate begin can renew its original lifetime. */
    @Synchronized fun beginRemote(marker:HistoryRemoteMarker,capped:Boolean=true,alive:()->Boolean):Boolean {
        retireRemote()
        if(visible.isEmpty() || expired() || remote.containsKey(marker) || !isAlive(alive))return false
        val at=now()
        val max=if(capped)REMOTE_MAX_MS else WALLET_MAX_MS
        if(at<0 || at>Long.MAX_VALUE-max || !marker.consumed.compareAndSet(false,true))return false
        remote[marker]=Remote(at,at,at+REMOTE_PULSE_MS,alive,max)
        backgroundAt=null;configurationGrace=0
        return true
    }
    /** Only a still-current marker may confirm/renew remote visibility. No late revival,
     * reverse-clock extension or renewal beyond the captured operation's two minutes. */
    @Synchronized fun pulseRemote(marker:HistoryRemoteMarker):Boolean {
        retireRemote()
        val entry=remote[marker] ?: return false
        val at=now()
        if(at<entry.observed || at>=entry.until || at-entry.born>=entry.max || !isAlive(entry.alive)) {
            remote.remove(marker);backgroundIfInvisible(minOf(at,entry.until));return false
        }
        entry.observed=at;entry.until=at+minOf(entry.max-(at-entry.born),REMOTE_PULSE_MS)
        return true
    }
    /** 2026-11-26 (bots: the first PIN-confirmed pot step closed the wallet - «exchange 4 ended it after 4279 ms: LOCKED»): main's
     * own PIN check for this visit (4.5 s on an emulator) keeps its pulses waiting, so before that check the window is [ms]
     * (never past the visit's cap) instead of [REMOTE_PULSE_MS]; the next pulse brings it back to the ordinary one. Only a
     * still-current, alive marker. */
    @Synchronized fun holdRemote(marker:HistoryRemoteMarker,ms:Long):Boolean {
        retireRemote()
        val entry=remote[marker] ?: return false
        val at=now()
        if(ms !in 1..REMOTE_HOLD_MAX_MS || at<entry.observed || at>=entry.until || at-entry.born>=entry.max || !isAlive(entry.alive)) {
            remote.remove(marker);backgroundIfInvisible(minOf(at,entry.until));return false
        }
        entry.observed=at;entry.until=at+minOf(entry.max-(at-entry.born),ms)
        return true
    }
    /** Authenticated replacement discards old scope's remote registrations only. Preserve
     * existing user deadlines/local visibility/configuration grace; markers stay consumed.
     * No liveness callbacks or expiry/stop events run against the new admission. */
    @Synchronized fun discardRemoteAdmissions() { remote.clear() }
    /** Scope test and retirement share the policy monitor with active-session publication.
     * current is atomic-only. A late owner cannot mutate a replacement's background timer. */
    @Synchronized fun endRemoteIf(marker:HistoryRemoteMarker,current:()->Boolean) {
        if(isAlive(current))endRemote(marker)
    }
    @Synchronized fun endRemote(marker:HistoryRemoteMarker) {
        marker.consumed.set(true);retireRemote();remote.remove(marker);backgroundIfInvisible(now())
    }
    @Synchronized fun remoteCurrent(marker:HistoryRemoteMarker):Boolean { retireRemote();return remote.containsKey(marker) }
    @Synchronized fun expired(): Boolean {
        retireRemote()
        return backgroundAt?.let {
        now() - it >= maxOf(delay.milliseconds, configurationGrace)
        } ?: false
    }
    @Synchronized fun remaining(): Long? {
        retireRemote()
        val at=now()
        val background=backgroundAt?.let { maxOf(0,maxOf(delay.milliseconds,configurationGrace)-(at-it)) }
        // Even while a main window is visible, the Handler must retire dead remote markers.
        val watchdog=remote.values.minOfOrNull { maxOf(0,it.until-at) }
        return listOfNotNull(background,watchdog).minOrNull()
    }
    @Synchronized fun started(activity: Any, revokeEpoch: () -> Unit = {}): Boolean {
        val wasExpired = expired()
        if(wasExpired)revokeEpoch() // Before clearing the deadline; a worker must not see a revived old session.
        visible.add(activity); backgroundAt = null; configurationGrace = 0
        return wasExpired
    }
    /** A started main window noted from a callback (WebChromeClient.onShowFileChooser) when this store was opened after its
     * onStart. Refused while a background deadline runs: that deadline proves a stop after the store opened, and a stopped
     * window must never be counted visible again (its onStop already ran). Never clears or shortens a deadline. */
    @Synchronized fun noteForeground(activity: Any): Boolean {
        if (backgroundAt != null) return false
        visible.add(activity); return true
    }
    /** Bootstrap if a store was opened after this activity's onStart. Pause never locks. */
    @Synchronized fun paused(activity: Any) { visible.add(activity) }
    @Synchronized fun stopped(activity: Any, changingConfiguration: Boolean) {
        // Retire while existing local visibility is still recorded. A late watchdog must
        // not count visible main-window time as background time.
        retireRemote()
        visible.remove(activity)
        if (visible.isEmpty() && remote.isEmpty() && backgroundAt == null) {
            backgroundAt = now()
            // A bounded recreation allowance; a missing replacement must not keep the vault open forever.
            configurationGrace = if (changingConfiguration) 3_000 else 0
        }
    }
    @Synchronized fun configure(value: HistoryAutoLock) { delay = value }
    /** «Автоблокировка: сразу» - the screen going off locks at once (NativeHistoryStore's receiver). */
    @Synchronized fun immediate(): Boolean = delay == HistoryAutoLock.IMMEDIATE
    @Synchronized fun clear() { visible.clear();remote.clear();backgroundAt=null;configurationGrace=0 }
    companion object {
        const val REMOTE_PULSE_MS=3_000L
        /** The longest a PIN or fingerprint check of a visit may hold its window (holdRemote). */
        const val REMOTE_HOLD_MAX_MS=20_000L
        const val REMOTE_MAX_MS=120_000L
        /** The wallet's own window at most (a bound even while it pulses). */
        const val WALLET_MAX_MS=30*60_000L
    }
}
