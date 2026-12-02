package com.skammessenger.history

import android.os.SystemClock
import com.skammessenger.ratchet.DmV2TransportFailure
import com.skammessenger.ratchet.GroupV2ReadRefused
import com.skammessenger.ratchet.GroupV2WriteRefused
import java.io.Closeable

/** Background lane of this device's group queue: one [NativeDmRuntime.receiveGroupMessages] pass at a time, woken by the
 * server's notice and by DM intake (a key share can make waiting messages readable). Scheduling only: the runtime pass
 * owns verification, history and acknowledgements. A network failure backs off; anything else blocks the lane until an
 * explicit retry; the borrowed runtime is never closed here. */
internal class NativeGroupIncomingWorker(
    private val poll:()->NativeDmRuntime.GroupReceivePass,
    scheduler:NativeDmWorkScheduler,
    private val tells:GroupTellSchedule?=null,
    private val profiles:GroupTellSchedule?=null,
    onResult:(Result)->Unit={},
    private val nativePass:Closeable?=null,
    private val nativeClose:NativeAccountEntryCloseCapture.Record?=null,
    private val nativeDomain:NativeAccountEntryScopeDrain.WorkerProducer?=null,
):Closeable {
    init {nativeDomain?.owned(this)}
    enum class Stop { IDLE, MORE, REST, RETRYABLE, BLOCKED }
    /** [problem]: the failure's class name only, never its message. */
    data class Result(val stop:Stop,val pass:NativeDmRuntime.GroupReceivePass?=null,val problem:String?=null)
    /** Until then (uptime) a resting pass looks again after 3 s, not 60 -
     * an add waiting for the invitee's acceptance lands within seconds even when the server's push did not wake the lane. */
    @Volatile private var fastUntil=0L
    private val loop=NativeDmWorkerLoop(nativePass ?: Closeable {},::run,{ result ->
        when(result.stop) {
            Stop.IDLE->NativeDmWorkerLoop.Decision.IDLE
            Stop.MORE->NativeDmWorkerLoop.Decision.CONTINUE
            Stop.REST->NativeDmWorkerLoop.Decision.REST
            Stop.RETRYABLE->NativeDmWorkerLoop.Decision.RETRY
            Stop.BLOCKED->NativeDmWorkerLoop.Decision.BLOCK
        }
    },{ Result(Stop.BLOCKED,problem="internal") },scheduler,onResult,
        restDelayMs={ if(SystemClock.elapsedRealtime()<fastUntil)3_000L else 60_000L },nativeCloseRecord=nativeClose,nativeDomain=nativeDomain)
    private fun run():Result = try {
        val pass=poll()
        Result(when { pass.more->Stop.MORE;pass.rest->Stop.REST;else->Stop.IDLE },pass)
    } catch(_:DmV2TransportFailure) { Result(Stop.RETRYABLE,problem="network") }
    catch(e:Exception) { Result(Stop.BLOCKED,problem=e.javaClass.simpleName) }
    fun snapshot()=loop.snapshot()
    fun wake():Boolean=loop.wake()
    /** An invitation just went out: the next 2 minutes rest 3 s at a time (about 2–3 server requests a pass, usually one or
     * two passes before the add lands). */
    fun wakeSoon():Boolean { fastUntil=SystemClock.elapsedRealtime()+120_000L;return loop.wake() }
    fun retry():Boolean=loop.retry()
    fun expedite():Boolean=loop.expedite() // The connection is back.
    /** This account's device list changed: the next pass tells its other devices the groups this one is in, however recently
     * it did. */
    fun tellOwnDevicesSoon():Boolean { tells?.soon();return loop.wake() }
    /** This account's profile card changed or a contact was added: the next pass tells the card. */
    fun tellProfilesSoon():Boolean { profiles?.soon();return loop.wake() }
    internal fun capturedBy(capture:NativeAccountEntryCloseCapture,runtime:NativeDmRuntime,drain:NativeAccountEntryScopeDrain):Boolean=
        nativeClose?.belongsTo(capture)==true && nativeDomain?.createdBy(runtime,drain)==true
    override fun close()=loop.close()
    companion object {
        /** How often the lane tells this account's other devices the groups this one is in (and at its first pass). */
        private const val TELL_MS=10L*60*1000
        /** How often the lane asks the runtime to tell this account's profile card (it looks again only when a look is due, or
         * for a new chat partner the photo is for: 2026-11-04, so 5 minutes, not the hour it was). */
        private const val PROFILE_MS=5L*60*1000
        /** The pace of an unfinished look: the next call a minute on, never at once (the account's server budget). */
        private const val PROFILE_PACE_MS=15L*1000
        /** The server's word that groups v2 are off (server/group-v2.js, group-v2-queue.js): no group work, nothing broken. */
        private const val GROUPS_OFF="Groups v2 are not enabled"
        /** The membership steps and the queue, or null while the server has groups v2 off. */
        private fun groupPass(runtime:NativeDmRuntime):NativeDmRuntime.GroupReceivePass? = try {
            val membership=runtime.maintainGroupMemberships()
            // A member this pass added (an invitee whose acceptance came) gets the space documents of this account's spaces now:
            // the one sent at «Добавить» went to the roster before the add (emulators 2026-11-19: the new member had the channel
            // as a plain group and no space). Only rosters that changed get it; the page did this before, nothing natively did.
            if(membership.added>0)runCatching { runtime.resendOwnSpaces() }
            // Someone joined, was added or left: the open screens read again now - a group's header counts its members.
            if(membership.joined+membership.added+membership.departed>0)NativeChange.bump()
            val pass=runtime.receiveGroupMessages()
            if(pass.stored>0)NativeChange.bump() // The open screens read again now.
            // No server push is required to complete a consented add/join. The existing paced REST
            // scheduler rechecks pending durable work; a hint may bring it forward, never authorize it.
            if(membership.pending)NativeDmRuntime.GroupReceivePass(pass.stored,pass.acked,pass.gone,pass.waiting,pass.more,true) else pass
        } catch(e:GroupV2ReadRefused) { if(e.error==GROUPS_OFF)null else throw e }
        catch(e:GroupV2WriteRefused) { if(e.error==GROUPS_OFF)null else throw e }
        /** One pass: when its [GroupTellSchedule] says so, this account's profile photo card ([NativeDmRuntime.tellProfiles]: on
         * the DM route, so first, and also while the server has groups v2 off); then the membership steps (a join makes the
         * group's waiting messages addressable), the queue and - when due - for this account's other devices the groups this one
         * is in ([NativeDmRuntime.tellOwnDevices]). */
        /** Captured scheduling shell. Original group poll/business bytes are retained. */
        internal fun forRuntimeCaptured(runtime:NativeDmRuntime,capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain?=null,
            onResult:(Result)->Unit={}):NativeGroupIncomingWorker {
            demand(runtime.capturedBy(capture),VaultError.UNAVAILABLE)
            return capture.producing {
                val receipt=capture.reserve()
                var pass:Closeable?=null;var scheduler:NativeDmWorkScheduler?=null
                var worker:NativeGroupIncomingWorker?=null
                try {
                    drain?.producer(receipt,runtime)?.borrowed(runtime) // Issuer before nested acquisition.
                    receipt.retain(runtime) // Borrowed; no Runtime close by an individual lane.
                    val tells=GroupTellSchedule(TELL_MS);receipt.retain(tells)
                    val profiles=GroupTellSchedule(PROFILE_MS);receipt.retain(profiles)
                    val poll:()->NativeDmRuntime.GroupReceivePass={
                // This account's profile photo card for its contacts' and its other devices: side work, never in the way of
                // receive (a network failure or a locked or damaged vault still ends the pass, as for the rest of it).
                val profilesLeft=profiles.due(SystemClock.elapsedRealtime()) && !profiles.done(try { runtime.tellProfiles().finished }
                    catch(e:Exception) { profiles.done(false,PROFILE_PACE_MS);DmMembershipFailure.of(e,waiting=null);true },PROFILE_PACE_MS)
                val pass=groupPass(runtime) ?: NativeDmRuntime.GroupReceivePass(0,0,0,0,false)
                // The server's signed outcomes of this account's sends (two ticks): side work, never in the way of receive.
                try { runtime.receiveGroupOutcomes() } catch(e:Exception) { DmMembershipFailure.of(e,waiting=null) }
                // The owner's payroll books to its other devices when one changed (money review H2): side work as well.
                try { runtime.tellOwnPayroll() } catch(e:Exception) { DmMembershipFailure.of(e,waiting=null) }
                // A newly linked phone's group keys (emulators 2026-11-04: its groups showed «…» until someone wrote): side work too.
                try { runtime.retryOwnDeviceShares() } catch(e:Exception) { DmMembershipFailure.of(e,waiting=null) }
                val after=if(profilesLeft || profiles.owed)NativeDmRuntime.GroupReceivePass(pass.stored,pass.acked,pass.gone,pass.waiting,pass.more,true) else pass
                when {
                    !tells.due(SystemClock.elapsedRealtime()) -> after
                    // Telling is the lane's side work: what it cannot do now never stops group receive (a network failure or a
                    // locked or damaged vault still does, as for the rest of the pass).
                    tells.done((try { runtime.tellOwnDevices() } catch(e:Exception) { DmMembershipFailure.of(e,waiting=null);0 })
                        <NativeDmRuntime.GROUP_MEMBER_TELLS) -> after
                    // The call used its whole budget: the lane goes on at once and tells the rest.
                    else -> NativeDmRuntime.GroupReceivePass(pass.stored,pass.acked,pass.gone,pass.waiting,true)
                }
            }
                    receipt.retain(poll)
                    val acquired=Closeable {};pass=acquired;receipt.retain(acquired)
                    val allocated=NativeAccountEntryObservedScheduler.singleThread("skam-group-incoming",acquired,runtime)
                    scheduler=allocated;receipt.retain(allocated)
                    val domain=drain?.workerProducer(receipt,runtime,acquired,allocated)
                    domain?.let {it.owned(acquired);it.owned(allocated);listOf(poll,tells,profiles).forEach(it::owned)}
                    val result=NativeGroupIncomingWorker(poll,allocated,tells,profiles,{value->allocated.observeCallback {onResult(value)}},nativePass=acquired,nativeClose=receipt,nativeDomain=domain)
                    worker=result;receipt.retain(result)
                    demand(runtime.capturedBy(capture),VaultError.UNAVAILABLE)
                    result
                } catch(failure:Throwable) {
                    nativeWorkerCapturedCompensate(failure,listOf({
                        val result=worker
                        if(result!=null)result.close()
                        else receipt.firstClose {nativeWorkerCapturedCloseAll(listOf({pass?.close()},{scheduler?.close()}))}
                    }))
                    throw failure
                }
            }
        }
        fun forRuntime(runtime:NativeDmRuntime,onResult:(Result)->Unit={}):NativeGroupIncomingWorker {
            val tells=GroupTellSchedule(TELL_MS)
            val profiles=GroupTellSchedule(PROFILE_MS)
            return NativeGroupIncomingWorker({
                // This account's profile photo card for its contacts' and its other devices: side work, never in the way of
                // receive (a network failure or a locked or damaged vault still ends the pass, as for the rest of it).
                val profilesLeft=profiles.due(SystemClock.elapsedRealtime()) && !profiles.done(try { runtime.tellProfiles().finished }
                    catch(e:Exception) { profiles.done(false,PROFILE_PACE_MS);DmMembershipFailure.of(e,waiting=null);true },PROFILE_PACE_MS)
                val pass=groupPass(runtime) ?: NativeDmRuntime.GroupReceivePass(0,0,0,0,false)
                // The server's signed outcomes of this account's sends (two ticks): side work, never in the way of receive.
                try { runtime.receiveGroupOutcomes() } catch(e:Exception) { DmMembershipFailure.of(e,waiting=null) }
                // The owner's payroll books to its other devices when one changed (money review H2): side work as well.
                try { runtime.tellOwnPayroll() } catch(e:Exception) { DmMembershipFailure.of(e,waiting=null) }
                // A newly linked phone's group keys (emulators 2026-11-04: its groups showed «…» until someone wrote): side work too.
                try { runtime.retryOwnDeviceShares() } catch(e:Exception) { DmMembershipFailure.of(e,waiting=null) }
                val after=if(profilesLeft || profiles.owed)NativeDmRuntime.GroupReceivePass(pass.stored,pass.acked,pass.gone,pass.waiting,pass.more,true) else pass
                when {
                    !tells.due(SystemClock.elapsedRealtime()) -> after
                    // Telling is the lane's side work: what it cannot do now never stops group receive (a network failure or a
                    // locked or damaged vault still does, as for the rest of the pass).
                    tells.done((try { runtime.tellOwnDevices() } catch(e:Exception) { DmMembershipFailure.of(e,waiting=null);0 })
                        <NativeDmRuntime.GROUP_MEMBER_TELLS) -> after
                    // The call used its whole budget: the lane goes on at once and tells the rest.
                    else -> NativeDmRuntime.GroupReceivePass(pass.stored,pass.acked,pass.gone,pass.waiting,true)
                }
            },NativeDmWorkSchedulers.singleThread("skam-group-incoming"),tells,profiles,onResult)
        }
    }
}

/** When the group lane tells this account's other devices the groups this device is in ([NativeDmRuntime.tellOwnDevices]): at
 * its first pass, then every [everyMs]; again at the next pass after [soon] (the account's device list changed) or after a
 * call that used its whole budget. Memory only. */
internal class GroupTellSchedule(private val everyMs:Long) {
    private var last:Long?=null
    private var asked=false
    /** The last call did not finish (its budget, or a failure such as no connection yet): the lane rests and comes back for
     * it, not only at its next wake (emulators 2026-11-04: a photo for a new chat partner waited for an unrelated wake). */
    @Volatile var owed=false
        private set
    @Synchronized fun soon() { asked=true }
    /** Whether a pass at [at] (a monotonic clock) tells; if it does, that time is taken. */
    @Synchronized fun due(at:Long):Boolean {
        val now=asked || last.let { it==null || at-it>=everyMs }
        if(now) { asked=false;last=at }
        return now
    }
    /** After a call: not [finished] (it used its whole budget) makes a pass tell again - the next one, or the first one [againMs]
     * after this call's turn. Returns [finished]. */
    @Synchronized fun done(finished:Boolean,againMs:Long=0):Boolean {
        owed=!finished
        if(!finished)last=if(againMs<=0)null else last?.let { it-everyMs+againMs }
        return finished
    }
}

/** Background lane of this device's pending group sends: one [NativeDmRuntime.resumeGroupSends] pass at a time, woken at attach
 * and when a send could not finish. A network failure or a transient server refusal backs off; anything else blocks. */
internal class NativeGroupOutgoingWorker(
    private val poll:()->NativeDmRuntime.GroupSendPass,
    scheduler:NativeDmWorkScheduler,
    onResult:(Result)->Unit={},
    private val nativePass:Closeable?=null,
    private val nativeClose:NativeAccountEntryCloseCapture.Record?=null,
    private val nativeDomain:NativeAccountEntryScopeDrain.WorkerProducer?=null,
):Closeable {
    init {nativeDomain?.owned(this)}
    enum class Stop { IDLE, MORE, RETRYABLE, BLOCKED }
    data class Result(val stop:Stop,val pass:NativeDmRuntime.GroupSendPass?=null,val problem:String?=null)
    private val loop=NativeDmWorkerLoop(nativePass ?: Closeable {},::run,{ result ->
        when(result.stop) {
            Stop.IDLE->NativeDmWorkerLoop.Decision.IDLE
            Stop.MORE->NativeDmWorkerLoop.Decision.CONTINUE
            Stop.RETRYABLE->NativeDmWorkerLoop.Decision.RETRY
            Stop.BLOCKED->NativeDmWorkerLoop.Decision.BLOCK
        }
    },{ Result(Stop.BLOCKED,problem="internal") },scheduler,onResult,nativeCloseRecord=nativeClose,nativeDomain=nativeDomain)
    private fun run():Result = try {
        val pass=poll()
        Result(when { pass.transient->Stop.RETRYABLE;pass.more->Stop.MORE;else->Stop.IDLE },pass,if(pass.transient)"transient" else null)
    } catch(_:DmV2TransportFailure) { Result(Stop.RETRYABLE,problem="network") }
    catch(e:Exception) { Result(Stop.BLOCKED,problem=e.javaClass.simpleName) }
    fun snapshot()=loop.snapshot()
    fun wake():Boolean=loop.wake()
    fun retry():Boolean=loop.retry()
    fun expedite():Boolean=loop.expedite() // The connection is back.
    internal fun capturedBy(capture:NativeAccountEntryCloseCapture,runtime:NativeDmRuntime,drain:NativeAccountEntryScopeDrain):Boolean=
        nativeClose?.belongsTo(capture)==true && nativeDomain?.createdBy(runtime,drain)==true
    override fun close()=loop.close()
    companion object {
        /** Captured scheduling shell. Original group poll/business bytes are retained. */
        internal fun forRuntimeCaptured(runtime:NativeDmRuntime,capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain?=null,
            onResult:(Result)->Unit={}):NativeGroupOutgoingWorker {
            demand(runtime.capturedBy(capture),VaultError.UNAVAILABLE)
            return capture.producing {
                val receipt=capture.reserve()
                var pass:Closeable?=null;var scheduler:NativeDmWorkScheduler?=null
                var worker:NativeGroupOutgoingWorker?=null
                try {
                    drain?.producer(receipt,runtime)?.borrowed(runtime) // Issuer before nested acquisition.
                    receipt.retain(runtime) // Borrowed; no Runtime close by an individual lane.
                    val poll:()->NativeDmRuntime.GroupSendPass={ runtime.resumeGroupSends() }
                    receipt.retain(poll)
                    val acquired=Closeable {};pass=acquired;receipt.retain(acquired)
                    val allocated=NativeAccountEntryObservedScheduler.singleThread("skam-group-outgoing",acquired,runtime)
                    scheduler=allocated;receipt.retain(allocated)
                    val domain=drain?.workerProducer(receipt,runtime,acquired,allocated)
                    domain?.let {it.owned(acquired);it.owned(allocated);listOf(poll).forEach(it::owned)}
                    val result=NativeGroupOutgoingWorker(poll,allocated,{value->allocated.observeCallback {onResult(value)}},nativePass=acquired,nativeClose=receipt,nativeDomain=domain)
                    worker=result;receipt.retain(result)
                    demand(runtime.capturedBy(capture),VaultError.UNAVAILABLE)
                    result
                } catch(failure:Throwable) {
                    nativeWorkerCapturedCompensate(failure,listOf({
                        val result=worker
                        if(result!=null)result.close()
                        else receipt.firstClose {nativeWorkerCapturedCloseAll(listOf({pass?.close()},{scheduler?.close()}))}
                    }))
                    throw failure
                }
            }
        }
        fun forRuntime(runtime:NativeDmRuntime,onResult:(Result)->Unit={}):NativeGroupOutgoingWorker =
            NativeGroupOutgoingWorker({ runtime.resumeGroupSends() },NativeDmWorkSchedulers.singleThread("skam-group-outgoing"),onResult)
    }
}
