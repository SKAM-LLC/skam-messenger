package com.skammessenger.history

/** Exact synchronous Session invocations and its actual first read closer.
 * Reuses LifecycleCompletion. No physical worker/Push/lifecycle/SDK join, new
 * owner/store/executor or foreign disposal authority follows from this port. */
internal class NativeAccountEntrySessionReads(
    private val owner:Any,private val creator:Any,private val slot:NativeAccountSlot,
) {
    private val completion=NativeAccountEntryLifecycleCompletion()
    private val binding=completion.bind(owner,creator,slot)

    /** Identity callbacks use this short fence only. No cleanup or evidence of
     * first-close return is manufactured while cleanup is still queued. */
    fun fence()=binding.fenceRequests()

    fun <T> read(body:()->T):T {
        val actor=binding.beginRequest() ?: throw VaultException(VaultError.LOCKED)
        try {return body()}
        catch(error:Throwable) {
            // Ordinary business/transport refusals are request outcomes, not
            // disposal failures. Attached native cleanup faults still matter.
            error.suppressed.forEach(actor::fault)
            throw error
        } finally {actor.returned()}
    }

    fun close(body:()->Unit) {
        val actor=binding.beginClose() ?: return
        try {body()}
        catch(error:Throwable) {actor.fault(error);throw error}
        finally {actor.returned()}
    }

    fun ports(drain:NativeAccountEntryScopeDrain,subject:Any,expectedCreator:Any):List<NativeAccountEntryScopeDrain.Port> {
        check(subject===owner && creator===expectedCreator && completion.boundTo(owner,creator,slot)) {
            "Requires exact Session read producer binding"
        }
        fun observed(value:NativeAccountEntryLifecycleCompletion.Snapshot)=
            NativeAccountEntryScopeDrain.Observation(
                value.state==NativeAccountEntryLifecycleCompletion.State.RETURNED ||
                    value.state==NativeAccountEntryLifecycleCompletion.State.FAULTED,value.failures.toList())
        return listOf(drain.port(subject,creator,NativeAccountEntryScopeDrain.Kind.READS,
            {_,ms->observed(completion.awaitReturns(ms))},{observed(completion.snapshot())}))
    }

    /** A native subscription whose WHOLE callback enters this exact read gate
     * before using its immutable lane. Registry removal alone is not a join.
     * The caller retains/describes the exact removal handle before registration;
     * no JS listener/options or arbitrary callback may use this projection. */
    fun callbackPort(drain:NativeAccountEntryScopeDrain,subscription:Any,
        expectedOwner:Any,expectedCreator:Any):NativeAccountEntryScopeDrain.Port {
        val reads=ports(drain,expectedOwner,expectedCreator).single()
        return drain.port(subscription,expectedOwner,NativeAccountEntryScopeDrain.Kind.READS,
            {_,ms->reads.await(ms)},{reads.read()})
    }
}
