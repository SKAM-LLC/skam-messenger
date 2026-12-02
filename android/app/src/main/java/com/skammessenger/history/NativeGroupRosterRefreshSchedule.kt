package com.skammessenger.history

import java.util.concurrent.atomic.AtomicBoolean

/** request is socket-safe; take and pending are read on the runtime's guarded lane only.
 * Repeated hints append missing groups without reordering pending ones. No authority from hints. */
internal class NativeGroupRosterRefreshSchedule(private val interval:Long,private val budget:Int=10) {
    private val requested=AtomicBoolean(false)
    private val queue=LinkedHashSet<Long>()
    private val checked=HashMap<Long,Long>()
    fun request() { requested.set(true) }
    fun retry(group:Long) { queue.remove(group);queue.add(group) }
    fun complete(group:Long) { queue.remove(group) }
    val pending:Boolean get()=requested.get() || queue.isNotEmpty()
    fun take(active:List<Long>,at:Long):List<Long> {
        val live=active.toHashSet()
        queue.retainAll(live);checked.keys.retainAll(live)
        if(requested.getAndSet(false))queue.addAll(active)
        val due=LinkedHashSet<Long>()
        val iterator=queue.iterator()
        while(iterator.hasNext() && due.size<budget)due.add(iterator.next())
        for(group in active) {
            if(due.size>=budget)break
            if(group !in due && at-(checked[group] ?: 0L)>=interval)due.add(group)
        }
        // Reserve until successful original read or authoritative DROP. A throwing network
        // classification leaves current and unprocessed tail pending for the original retry.
        queue.addAll(due)
        due.forEach { checked[it]=at }
        return due.toList()
    }
}
