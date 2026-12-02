package com.skammessenger.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The ack journal over in-memory records: [NativeDmAckLedger.confirmAll] leaves exactly
 * what one [NativeDmAckLedger.confirm] after another leaves, and refuses what each of them refuses. */
class NativeDmAckLedgerTest {
    private val device="B".repeat(21)+"A"
    private fun key(n:Int)="dm:${"A".repeat(43)}:${"D".repeat(21)}A:1:${"E".repeat(17)}${n.toString().padStart(4,'0')}Q"
    private fun work(n:Int,status:DmAckStatus=DmAckStatus.PENDING)=DmAckWork(n.toLong(),key(n),device,1,status)

    /** get/put/delete only - all the ledger uses; anything else fails the test. */
    private fun records(map:HashMap<String,ByteArray>):DmStateRecords {
        fun name(k:DmStateKey)=k.family.name+"|"+k.fields.joinToString("|")
        return java.lang.reflect.Proxy.newProxyInstance(DmStateRecords::class.java.classLoader,arrayOf(DmStateRecords::class.java)) { _,m,args ->
            when(m.name) {
                "get" -> map[name(args[0] as DmStateKey)]?.copyOf()
                "put" -> { map[name(args[0] as DmStateKey)]=(args[1] as ByteArray).copyOf();null }
                "delete" -> { map.remove(name(args[0] as DmStateKey));null }
                else -> throw UnsupportedOperationException(m.name)
            }
        } as DmStateRecords
    }
    private fun ledger(map:HashMap<String,ByteArray> = HashMap()):Pair<NativeDmAckLedger,HashMap<String,ByteArray>> {
        val l=NativeDmAckLedger(records(map));if(map.isEmpty())l.seed(device,1);return l to map
    }
    private fun HashMap<String,ByteArray>.snapshot()=entries.associate { it.key to it.value.toList() }
    private fun refuses(code:VaultError,block:()->Unit) {
        try { block();fail("expected $code") } catch(e:VaultException) { assertEquals(code,e.code) }
    }

    @Test fun confirmAllLeavesWhatConfirmOneByOneLeaves() {
        val (a,ma)=ledger();val (b,mb)=ledger()
        for(n in 1..5) { a.enqueue(work(n));b.enqueue(work(n)) }
        val chosen=listOf(work(2),work(4),work(5))
        chosen.forEach { a.confirm(it) }
        val settled=b.confirmAll(chosen)
        assertEquals(chosen.map { it.copy(status=DmAckStatus.CONFIRMED) },settled)
        assertEquals(ma.snapshot(),mb.snapshot())
        assertEquals(listOf(1L,3L),b.queue(device,1).entries.map { it.msgId })
    }

    @Test fun settledWorkStaysAsItIs() {
        val (l,_)=ledger()
        for(n in 1..3)l.enqueue(work(n))
        l.confirm(work(1))
        // Already confirmed, and the same key twice: each answered with its current state, the index written once.
        assertEquals(listOf(DmAckStatus.CONFIRMED,DmAckStatus.CONFIRMED,DmAckStatus.CONFIRMED),
            l.confirmAll(listOf(work(1),work(2),work(2))).map { it.status })
        assertEquals(listOf(3L),l.queue(device,1).entries.map { it.msgId })
        l.gone(work(3))
        assertEquals(DmAckStatus.GONE,l.confirmAll(listOf(work(3))).single().status)
        assertTrue(l.queue(device,1).entries.isEmpty())
    }

    @Test fun deferredIndexIsWrittenOnceAndLeavesWhatEnqueueLeaves() {
        val (plain,mp)=ledger();val (run,mr)=ledger()
        for(n in 1..4)plain.enqueue(work(n))
        val index=NativeDmAckLedger.Deferred();NativeDmAckLedger.deferred.set(index)
        val stored=try {
            for(n in 1..2)run.enqueue(work(n))
            // A receive undone after its enqueue: its savepoint rolls its work record back, the run restores its mark.
            val mark=index.snapshot();val beforeWork=HashMap(mr)
            run.enqueue(work(9));mr.clear();mr.putAll(beforeWork);index.restore(mark)
            for(n in 3..4)run.enqueue(work(n))
            // The index read here is the deferred one; the stored one is still the empty seed until the flush.
            assertEquals(listOf(1L,2L,3L,4L),run.index(device,1).entries.map { it.msgId })
            NativeDmAckLedger.deferred.set(null)
            val untouched=run.index(device,1).entries.size
            NativeDmAckLedger.deferred.set(index);run.flushDeferred();untouched
        } finally { NativeDmAckLedger.deferred.remove() }
        assertEquals(0,stored)
        assertEquals(mp.snapshot(),mr.snapshot())
        assertEquals(listOf(1L,2L,3L,4L),run.queue(device,1).entries.map { it.msgId })
    }

    @Test fun refusesWhatConfirmRefuses() {
        // Each on a fresh journal: a refusal mid-way leaves the earlier works written and the index not, as confirm calls in
        // one failed transaction would - the caller's transaction undoes them.
        fun fresh()=ledger().first.also { l -> for(n in 1..2)l.enqueue(work(n)) }
        refuses(VaultError.CONFLICT) { fresh().confirmAll(listOf(work(1),DmAckWork(9,key(2),device,1,DmAckStatus.PENDING))) }
        refuses(VaultError.CONFLICT) { fresh().confirm(DmAckWork(9,key(2),device,1,DmAckStatus.PENDING)) }
        refuses(VaultError.CORRUPT) { fresh().confirmAll(listOf(work(7))) }
        refuses(VaultError.CORRUPT) { fresh().confirm(work(7)) }
        refuses(VaultError.INVALID) { fresh().confirmAll(listOf(work(1),DmAckWork(2,key(2),"C".repeat(21)+"A",1,DmAckStatus.PENDING))) }
        assertEquals(emptyList<DmAckWork>(),fresh().confirmAll(emptyList()))
    }
}
