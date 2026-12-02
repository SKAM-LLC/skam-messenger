package com.skammessenger

import java.io.Closeable

/** [OWN_DEVICES]: this account's device list changed (a phone enrolled, replaced or revoked). */
internal enum class NativeDmHint { INCOMING, STORAGE_ACK, PREKEYS_LOW, OWN_DEVICES, GROUP_ROSTER }

/** Coalesces advisory hints only; the owner pins the exact connection/runtime in alive.
 * execute must enqueue asynchronously and is externally owned. No external call holds lock.
 * close revokes admission immediately. An admitted onHint may finish; its existing drain then
 * delivers onDetached, so closing never waits for that callback or queues a second drain.
 * Each drain admits at most as many hints as there are kinds before yielding to other owners on a shared executor.
 * Executor rejection propagates with terminal state. Without an accepted task, asynchronous
 * detachment cannot be guaranteed: the owner must release its resources on submission failure.
 */
internal class NativeDmHintPump(
    private val alive:()->Boolean,
    private val execute:((()->Unit)->Unit),
    private val onHint:(NativeDmHint)->Unit,
    private val onDetached:()->Unit,
):Closeable {
    private val lock=Any()
    private val hints=NativeDmHint.values()
    private var pending=0
    private var cursor=0
    private var closed=false
    private var detached=false
    private var dispatchFailed=false
    private var active=false
    private var running=false
    private var generation=0L

    fun offer(hint:NativeDmHint):Boolean {
        synchronized(lock) { if(closed)return false }
        val live=try { alive() } catch(failure:Throwable) {
            try { close() } catch(cleanup:Throwable) { suppress(failure,cleanup) }
            throw failure
        }
        var accepted=false
        val token=synchronized(lock) {
            if(closed)return false
            if(live) { pending=pending or (1 shl hint.ordinal);accepted=true }
            else revokeLocked()
            armLocked()
        }
        token?.let(::dispatch)
        return accepted
    }
    override fun close() {
        val token=synchronized(lock) { revokeLocked();armLocked() }
        token?.let(::dispatch)
    }
    private fun revokeLocked() { closed=true;pending=0 }
    private fun armLocked():Long? {
        if(active || dispatchFailed || detached || (!closed && pending==0))return null
        active=true
        return ++generation
    }
    private fun dispatch(token:Long) {
        try { execute { drain(token) } } catch(failure:Throwable) {
            synchronized(lock) {
                revokeLocked();dispatchFailed=true
                // A task may already have started on another thread. Let only that admitted
                // drain finish/detach; an unstarted or ambiguously queued action is invalidated.
                if(generation==token && !running) { ++generation;active=false }
            }
            throw failure
        }
    }
    private fun takeHintLocked():NativeDmHint {
        for(offset in hints.indices) {
            val index=(cursor+offset)%hints.size
            val bit=1 shl index
            if((pending and bit)!=0) {
                pending=pending and bit.inv();cursor=(index+1)%hints.size
                return hints[index]
            }
        }
        error("Missing pending native hint")
    }
    private fun drain(token:Long) {
        val admitted=synchronized(lock) {
            if(!active || running || generation!=token)false else { running=true;true }
        }
        if(!admitted)return
        try {
            repeat(hints.size) {
                val hint=synchronized(lock) {
                    if(closed)null
                    else {
                        if(pending==0) { active=false;running=false;return }
                        takeHintLocked()
                    }
                }
                if(hint==null) { detach(token);return }
                val live=alive()
                val deliver=synchronized(lock) {
                    if(!live)revokeLocked()
                    !closed && generation==token
                }
                if(deliver)onHint(hint)
            }
            val next=synchronized(lock) {
                if(closed)null else { active=false;running=false;armLocked() }
            }
            if(next==null)detach(token) else dispatch(next)
        } catch(failure:Throwable) {
            synchronized(lock) { revokeLocked() }
            try { detach(token) } catch(cleanup:Throwable) { suppress(failure,cleanup) }
            throw failure
        } finally {
            synchronized(lock) { if(generation==token) { active=false;running=false } }
        }
    }
    private fun detach(token:Long) {
        val admitted=synchronized(lock) {
            if(!closed || detached || generation!=token)false else { detached=true;true }
        }
        if(admitted)onDetached()
    }
    private fun suppress(first:Throwable,next:Throwable) {
        if(first!==next)first.addSuppressed(next)
    }
}
