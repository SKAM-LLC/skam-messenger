package com.skammessenger.history

/** Exact synchronous receiver/writer stacks. Reuses lifecycle completion; no
 * scheduler, store, executor, SDK authority or second completion state machine.
 * Admission precedes the receiver monitor. Return follows encode/FULL write,
 * byte wiping AND monitor exit. Only the exact first revoker closes admission. */
internal class NativeAccountEntryReceiverWork(
    private val receiver:Any,private val creator:Any,
    private val history:NativeHistoryStore,private val permit:InboxPermit,
) {
    init {demand(permit.owner===history,VaultError.INVALID)}
    private val completion=NativeAccountEntryLifecycleCompletion()
    private val binding=completion.bind(receiver,history,permit)

    fun <T> queue(body:()->T):T {
        val actor=binding.beginRequest() ?: throw VaultException(VaultError.LOCKED)
        try {return body()}
        catch(error:Throwable) {
            // Known native input/admission/capacity refusals propagate to the
            // caller without becoming cleanup faults. Never inspect error text.
            if(!expectedRefusal(error))actor.fault(error)
            else error.suppressed.forEach(actor::fault) // Expected primary never hides attached cleanup faults.
            throw error
        } finally {actor.returned()}
    }

    fun close(revoke:()->Unit) {
        val actor=binding.beginClose() ?: return // Duplicate is no first-close proof.
        try {revoke()}
        catch(error:Throwable) {actor.fault(error);throw error}
        finally {actor.returned()}
    }

    fun ports(drain:NativeAccountEntryScopeDrain,subject:Any,expectedCreator:Any):List<NativeAccountEntryScopeDrain.Port> {
        check(creator===expectedCreator && (subject===receiver || subject===permit) &&
            completion.boundTo(receiver,history,permit)) {"Requires exact receiver producer binding"}
        fun observation(value:NativeAccountEntryLifecycleCompletion.Snapshot)=
            NativeAccountEntryScopeDrain.Observation(
                value.state==NativeAccountEntryLifecycleCompletion.State.RETURNED ||
                    value.state==NativeAccountEntryLifecycleCompletion.State.FAULTED,value.failures.toList())
        val kinds=if(subject===receiver)listOf(NativeAccountEntryScopeDrain.Kind.RECEIVER,
            NativeAccountEntryScopeDrain.Kind.WRITER) else listOf(NativeAccountEntryScopeDrain.Kind.WRITER)
        return kinds.map {kind->drain.port(subject,creator,kind,
            {_,ms->observation(completion.awaitReturns(ms))},{observation(completion.snapshot())})}
    }

    private fun expectedRefusal(error:Throwable)=error is DmInboxMessageRejected ||
        error is VaultException && error.code in setOf(VaultError.LOCKED,VaultError.STALE,
            VaultError.FULL,VaultError.INVALID)
}
