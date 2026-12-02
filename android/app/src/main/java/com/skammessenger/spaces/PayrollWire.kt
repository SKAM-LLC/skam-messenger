package com.skammessenger.spaces

import org.json.JSONArray
import org.json.JSONObject

/** The employer's payroll book of a space with its payout journal, as kept in its vault and sent to its own phones:
 * `{"v":1,"space","terms":{role:{"salary","share"}},"sales":{period:{member:amount}},"journal":[{...}]}`. Strict: every
 * key known, every number an integer within its limits (all far below 2^53, so the page could read them too). */
internal object PayrollWire {
    const val VERSION=1
    /** The journal keeps at most this many lines (the book stays inside one vault record, NativeSpaceState.MAX_BOOK). */
    const val MAX_JOURNAL=2_000

    /** At most this many UTF-8 bytes (one vault record, NativeSpaceState.MAX_BOOK). */
    const val MAX_BYTES=120*1024

    /** The book as kept. When it would not fit [limit] (or the journal has more than [MAX_JOURNAL] lines), only what lies
     * before the payout window starting at [keepFrom] may go - the oldest month of sales first, then the oldest settled
     * line - and never a line still PLANNED, SENT or UNKNOWN. When that is not enough it is refused ("book full"), never
     * cut silently (review M4). [keepFrom] null: nothing is dropped. */
    fun encode(book:PayrollBook,journal:PayoutJournal,limit:Int=MAX_BYTES,keepFrom:String?=null):String {
        var b=book.validate()
        var lines=journal.entries
        val open=setOf(PayoutJournal.State.PLANNED,PayoutJournal.State.SENT,PayoutJournal.State.UNKNOWN)
        // The oldest settled line by (period, id), the same on every phone whatever the order its lines came in.
        fun droppableLine()=if(keepFrom==null) -1 else lines.withIndex().filter { it.value.state !in open && it.value.period<keepFrom }
            .minWithOrNull(compareBy({ it.value.period },{ it.value.id }))?.index ?: -1
        fun droppableMonth()=if(keepFrom==null) null else b.sales.keys.filter { it<keepFrom }.minOrNull()
        while(lines.size>MAX_JOURNAL) { val i=droppableLine();if(i<0)throw Payroll.Invalid("journal full");lines=lines.filterIndexed { n,_ -> n!=i } }
        while(true) {
            val text=encodeOnce(b,lines)
            if(text.toByteArray(Charsets.UTF_8).size<=limit)return text
            val month=droppableMonth();val i=droppableLine()
            when {
                month!=null -> b=b.copy(sales=b.sales-month)
                i>=0 -> lines=lines.filterIndexed { n,_ -> n!=i }
                else -> throw Payroll.Invalid("book full")
            }
        }
    }
    private fun encodeOnce(book:PayrollBook,entries:List<PayoutJournal.Entry>):String {
        val o=JSONObject().put("v",VERSION).put("space",book.space).also { if(book.at>0)it.put("at",book.at) }
        o.put("terms",JSONObject().also { t -> for((r,x) in book.terms.toSortedMap())t.put(r,JSONObject().put("salary",x.salary).put("share",x.shareBp)) })
        o.put("sales",JSONObject().also { s -> for((p,m) in book.sales.toSortedMap())s.put(p,JSONObject().also { mm -> for((who,v) in m.toSortedMap())mm.put(who,v) }) })
        o.put("journal",JSONArray().also { a -> for(e in entries) a.put(JSONObject().put("id",e.id).put("period",e.period)
            .put("member",e.member).put("amount",e.amount).put("state",e.state.name.lowercase()).put("extra",e.extra).also { j -> if(e.tx!=null)j.put("tx",e.tx);if(e.exp!=null)j.put("exp",e.exp);if(e.dev!=null)j.put("dev",e.dev) }) })
        return o.toString()
    }

    private fun keys(o:JSONObject)=o.keys().asSequence().toSet()
    private fun long(o:JSONObject,k:String):Long = when(val v=o.opt(k)) { is Int -> v.toLong(); is Long -> v; else -> throw Payroll.Invalid(k) }

    fun decode(text:String):Pair<PayrollBook,PayoutJournal> {
        val o=try { JSONObject(text) } catch(_:Exception) { throw Payroll.Invalid("json") }
        val top=setOf("v","space","terms","sales","journal")
        if((keys(o)!=top && keys(o)!=top+"at") || o.opt("v")!=VERSION)throw Payroll.Invalid("keys")
        val space=o.opt("space") as? String ?: throw Payroll.Invalid("space")
        val t=o.opt("terms") as? JSONObject ?: throw Payroll.Invalid("terms")
        val terms=t.keys().asSequence().associateWith { r ->
            val x=t.opt(r) as? JSONObject ?: throw Payroll.Invalid("term")
            if(keys(x)!=setOf("salary","share"))throw Payroll.Invalid("term keys")
            val share=long(x,"share");if(share !in 0..Payroll.MAX_SHARE_BP.toLong())throw Payroll.Invalid("share")
            PayrollBook.Terms(long(x,"salary"),share.toInt())
        }
        val s=o.opt("sales") as? JSONObject ?: throw Payroll.Invalid("sales")
        val sales=s.keys().asSequence().associateWith { p -> (s.opt(p) as? JSONObject ?: throw Payroll.Invalid("month")).let { m -> m.keys().asSequence().associateWith { long(m,it) } } }
        val a=o.opt("journal") as? JSONArray ?: throw Payroll.Invalid("journal")
        if(a.length()>MAX_JOURNAL)throw Payroll.Invalid("journal size")
        val lines=List(a.length()) { i ->
            val e=a.opt(i) as? JSONObject ?: throw Payroll.Invalid("line")
            val k=keys(e);val base=setOf("id","period","member","amount","state","extra")
            if(!k.containsAll(base) || !(k-base).all { it in setOf("tx","exp","dev") })throw Payroll.Invalid("line keys")
            val state=PayoutJournal.State.entries.firstOrNull { it.name.lowercase()==e.opt("state") } ?: throw Payroll.Invalid("state")
            PayoutJournal.Entry(e.opt("id") as? String ?: throw Payroll.Invalid("id"),e.opt("period") as? String ?: throw Payroll.Invalid("period"),
                e.opt("member") as? String ?: throw Payroll.Invalid("member"),long(e,"amount"),state,
                if(e.has("tx"))e.opt("tx") as? String ?: throw Payroll.Invalid("tx") else null,e.opt("extra") as? Boolean ?: throw Payroll.Invalid("extra"),
                if(e.has("exp"))long(e,"exp") else null,if(e.has("dev"))e.opt("dev") as? String ?: throw Payroll.Invalid("dev") else null)
        }
        val journal=try { PayoutJournal(lines) } catch(r:PayoutJournal.Refused) { throw Payroll.Invalid("journal: "+r.reason) }
        val at=if(o.has("at"))long(o,"at") else 0L
        return PayrollBook(space,terms,sales,at).validate() to journal
    }
}
