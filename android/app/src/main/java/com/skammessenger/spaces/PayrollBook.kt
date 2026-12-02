package com.skammessenger.spaces

/** The employer's own payroll book of a space - what each role is paid (salary and share of sales) and the
 * sales entered per member per month. It is the owner's alone (its vault, its own phones); members never see it. Together
 * with the space's roles and members ([SpaceManifest]) and what was already paid ([PayoutJournal]) it says what one click
 * pays now. Pure. */
internal data class PayrollBook(
    val space:String,
    /** role id -> its pay. A role without terms is paid nothing. */
    val terms:Map<String,Terms>,
    /** "YYYY-MM" -> member -> sales entered (micro-USDT). */
    val sales:Map<String,Map<String,Long>>,
    /** When the owner last set [terms] and [sales] (ms since 1970; 0: unknown): of two phones' books the later one's are kept
     * (PayrollMerge). */
    val at:Long=0,
) {
    data class Terms(val salary:Long,val shareBp:Int)

    companion object {
        private val PERIOD=Regex("^[0-9]{4}-(0[1-9]|1[0-2])$")
        private val SPACE=Regex("^[A-Za-z0-9_-]{22}$")
        /** Months of sales kept (older ones go when a new month is entered). */
        const val MAX_PERIODS=24
        /** A payout is for this month or one of the [WINDOW]-1 before it, and nothing of those months is ever dropped from
         * the book or its journal (review M4: a pruned "paid" line must never let a month be paid again). */
        const val WINDOW=3
        /** [period] moved by [months] ("2026-01" - 1 -> "2025-12"). */
        fun shift(period:String,months:Int):String {
            require(PERIOD.matches(period))
            val y=period.take(4).toInt();val m=period.drop(5).toInt()
            val total=y*12+(m-1)+months
            return String.format(java.util.Locale.ROOT,"%04d-%02d",total/12,total%12+1)
        }
        /** The first month of the payout window ending at [current]. */
        fun windowStart(current:String)=shift(current,-(WINDOW-1))
        fun empty(space:String)=PayrollBook(space,emptyMap(),emptyMap()).validate()
    }

    fun validate():PayrollBook {
        fun need(ok:Boolean,why:String) { if(!ok)throw Payroll.Invalid(why) }
        need(SPACE.matches(space),"space");need(at>=0,"at")
        need(terms.size<=SpaceManifest.MAX_ROLES,"terms")
        for((role,t) in terms) {
            need(role.isNotEmpty() && role.length<=32,"term role")
            need(t.salary in 0..Payroll.MAX_SALARY,"salary");need(t.shareBp in 0..Payroll.MAX_SHARE_BP,"share")
        }
        need(sales.size<=MAX_PERIODS,"periods")
        for((p,m) in sales) {
            need(PERIOD.matches(p),"period");need(m.size<=SpaceManifest.MAX_MEMBERS,"sales members")
            for((who,v) in m) { need(who.length in 1..128,"sales member");need(v in 0..Payroll.MAX_SALES,"sales") }
        }
        return this
    }

    fun withTerms(role:String,t:Terms?)=copy(terms=if(t==null) terms-role else terms+(role to t)).validate()

    /** [member]'s sales for [period] set (0 or null clears it); the oldest months beyond [MAX_PERIODS] go. */
    fun withSales(period:String,member:String,amount:Long?):PayrollBook {
        val month=(sales[period] ?: emptyMap()).let { if(amount==null || amount==0L) it-member else it+(member to amount) }
        var all=if(month.isEmpty()) sales-period else sales+(period to month)
        while(all.size>MAX_PERIODS)all=all-all.keys.min()
        return copy(sales=all).validate()
    }

    /** What paying [chosen] for [period] means now: each must be a member of [manifest] (the owner never pays itself here),
     * already paid lines of the period are left out (unless in [extra]); refused as a whole on anything wrong. */
    fun plan(manifest:SpaceManifest,period:String,chosen:List<String>,journal:PayoutJournal,extra:Set<String> = emptySet(),current:String=period):Payroll.Plan {
        if(manifest.space!=space)throw Payroll.Invalid("other space")
        if(!PERIOD.matches(period) || !PERIOD.matches(current))throw Payroll.Invalid("period")
        if(period>current || period<windowStart(current))throw Payroll.Invalid("outside the payout window")
        if(chosen.any { it !in manifest.members })throw Payroll.Invalid("not a member")
        val roles=manifest.roles.map { r -> terms[r.id].let { t -> Payroll.Role(r.id,r.name,t?.salary ?: 0,t?.shareBp ?: 0) } }
        val full=Payroll.plan(roles,manifest.members,sales[period] ?: emptyMap(),chosen)
        val lines=journal.eligible(period,full,extra)
        return Payroll.Plan(lines,lines.sumOf { it.total })
    }
}
