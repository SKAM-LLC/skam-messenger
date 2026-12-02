package com.skammessenger.spaces

import com.skammessenger.spaces.PayoutJournal.Entry
import com.skammessenger.spaces.PayoutJournal.State

/** The payroll book of a space as two phones of its owner know it, made one. Every phone
 * sends its book to the account's other phones (PayrollSyncWire); each keeps what both know:
 *  - terms and sales: the ones set later ([PayrollBook.at]);
 *  - the journal: every line of either; a line both know (the same id) at its later state - PLANNED, UNKNOWN, SENT, then
 *  FAILED or CONFIRMED (a confirmed payment beats a failed word: paying someone twice is the harm to avoid) - with the
 *  transaction and expiration either knows. Two lines under one id that differ in who, what or which transaction are
 *  not the same line: this phone's stays as it is.
 * So a phone never offers again someone another phone of the account paid. Pure. */
internal object PayrollMerge {
    private fun rank(s:State)=when(s) { State.PLANNED -> 0;State.UNKNOWN -> 1;State.SENT -> 2;State.FAILED -> 3;State.CONFIRMED -> 4 }

    fun merge(local:Pair<PayrollBook,PayoutJournal>?,remote:Pair<PayrollBook,PayoutJournal>):Pair<PayrollBook,PayoutJournal> {
        if(local==null)return remote
        if(local.first.space!=remote.first.space)throw Payroll.Invalid("space")
        val book=if(remote.first.at>local.first.at)remote.first else local.first
        val theirs=remote.second.entries.associateBy { it.id }
        val out=ArrayList<Entry>()
        for(l in local.second.entries)out.add(theirs[l.id]?.let { line(l,it) } ?: l)
        val mine=local.second.entries.mapTo(HashSet()) { it.id }
        for(r in remote.second.entries)if(r.id !in mine)out.add(r)
        return book to try { PayoutJournal(out) } catch(r:PayoutJournal.Refused) { throw Payroll.Invalid("journal: "+r.reason) }
    }

    private fun line(l:Entry,r:Entry):Entry {
        if(l.period!=r.period || l.member!=r.member || l.amount!=r.amount || l.extra!=r.extra)return l
        if(l.tx!=null && r.tx!=null && l.tx!=r.tx)return l
        // A word that it failed, with no transaction, never undoes a transaction this phone holds for the line.
        if(r.state==State.FAILED && r.tx==null && l.tx!=null && l.state!=State.FAILED)return l
        val later=if(rank(r.state)>rank(l.state))r else l
        return later.copy(tx=later.tx ?: l.tx ?: r.tx,exp=later.exp ?: l.exp ?: r.exp,dev=l.dev ?: r.dev)
    }
}
