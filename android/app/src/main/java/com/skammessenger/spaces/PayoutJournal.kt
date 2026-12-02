package com.skammessenger.spaces

/** The employer's record of what was paid to whom for which period, so that one
 * click never pays anyone twice. Every line of a payout gets its own id before anything is signed; a line is
 *  PLANNED - written, not yet signed or sent;
 *  SENT - broadcast, its transaction id known, not yet seen confirmed;
 *  UNKNOWN - the network's answer was lost (it may or may not have gone): never sent again until the chain says;
 *  CONFIRMED / FAILED - settled.
 * A member with a line in a period that is not FAILED is not offered again for that period, unless the employer asks
 * for an extra payment on purpose (a new line, its own id). Pure; the caller keeps it in the account's vault. */
internal class PayoutJournal(lines:List<Entry> = emptyList()) {
    enum class State { PLANNED, SENT, UNKNOWN, CONFIRMED, FAILED }
    /** [exp]: the signed transaction's expiration (ms since 1970), kept with it so that one never broadcast is known gone.
     * [dev]: the device of this account that planned the line (null: one planned before devices were named - this phone's);
     * only that device may ever release it unpaid (another phone does not know whether its wallet is still paying it). */
    data class Entry(val id:String,val period:String,val member:String,val amount:Long,val state:State,val tx:String?=null,val extra:Boolean=false,val exp:Long?=null,val dev:String?=null)
    class Refused(val reason:String):Exception(reason)

    private val byId=LinkedHashMap<String,Entry>()
    init { for(e in lines) { check(e);if(byId.put(e.id,e)!=null)throw Refused("id twice") } }
    val entries:List<Entry> get()=byId.values.toList()

    companion object {
        private val PERIOD=Regex("^[0-9]{4}-(0[1-9]|1[0-2])$")
        private val ID=Regex("^[A-Za-z0-9_-]{8,64}$")
        private val TX=Regex("^[0-9a-f]{64}$") // A TRON transaction id.
        private val DEV=Regex("^[A-Za-z0-9_-]{1,64}$")
        private fun check(e:Entry) {
            if(!ID.matches(e.id))throw Refused("id")
            if(!PERIOD.matches(e.period))throw Refused("period")
            if(e.member.isEmpty() || e.member.length>128)throw Refused("member")
            if(e.amount<=0 || e.amount>Payroll.MAX_SALARY+Payroll.MAX_SALES)throw Refused("amount")
            if(e.tx!=null && !TX.matches(e.tx))throw Refused("tx")
            if(e.exp!=null && (e.exp<=0 || e.tx==null))throw Refused("exp")
            if(e.dev!=null && !DEV.matches(e.dev))throw Refused("dev")
            if((e.state==State.SENT || e.state==State.CONFIRMED) && e.tx==null)throw Refused("no tx")
        }
    }

    /** Whether [member] already has a line for [period] that may have paid or may still pay (anything but FAILED). */
    fun covered(period:String,member:String)=byId.values.any { it.period==period && it.member==member && it.state!=State.FAILED }

    /** Which of [plan]'s lines may be written for [period]: the ones not covered yet ([extra]: the employer pays them again
     * on purpose). */
    fun eligible(period:String,plan:Payroll.Plan,extra:Set<String> = emptySet())=plan.lines.filter { !covered(period,it.member) || it.member in extra }

    /** Writes PLANNED lines (ids made by the caller, one per line) before anything is signed. */
    fun plan(period:String,lines:List<Payroll.Line>,ids:List<String>,extra:Set<String> = emptySet(),dev:String?=null):List<Entry> {
        if(ids.size!=lines.size || ids.toSet().size!=ids.size)throw Refused("ids")
        if(lines.map { it.member }.toSet().size!=lines.size)throw Refused("member twice")
        val made=lines.zip(ids).map { (l,id) ->
            if(byId.containsKey(id))throw Refused("id used")
            val again=covered(period,l.member)
            if(again && l.member !in extra)throw Refused("already paid")
            Entry(id,period,l.member,l.total,State.PLANNED,extra=again,dev=dev).also(::check)
        }
        for(e in made)byId[e.id]=e
        return made
    }

    /** A line moves only forward: PLANNED -> SENT | UNKNOWN | FAILED; SENT/UNKNOWN -> CONFIRMED | FAILED; UNKNOWN -> SENT
     * when its transaction is found. A settled line never changes. */
    fun move(id:String,to:State,tx:String?=null,exp:Long?=null):Entry {
        val e=byId[id] ?: throw Refused("no line")
        val ok=when(e.state) {
            State.PLANNED -> to==State.SENT || to==State.UNKNOWN || to==State.FAILED
            State.SENT -> to==State.CONFIRMED || to==State.FAILED
            State.UNKNOWN -> to==State.SENT || to==State.CONFIRMED || to==State.FAILED
            State.CONFIRMED,State.FAILED -> false
        }
        if(!ok)throw Refused("${e.state} -> $to")
        if(e.tx!=null && tx!=null && tx!=e.tx)throw Refused("other tx")
        val next=e.copy(state=to,tx=tx ?: e.tx,exp=e.exp ?: exp).also(::check)
        byId[id]=next
        return next
    }

    /** The lines that may be signed and sent now: PLANNED only (an UNKNOWN one is looked up on the chain, never resent). */
    fun toSend()=byId.values.filter { it.state==State.PLANNED }
    /** The lines to look up on the chain. */
    fun toCheck()=byId.values.filter { it.state==State.SENT || it.state==State.UNKNOWN }
}
