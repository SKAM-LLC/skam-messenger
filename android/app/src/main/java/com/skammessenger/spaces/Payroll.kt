package com.skammessenger.spaces

/** What each chosen employee is paid for a period - the fixed salary of their
 * role plus the role's share of the sales the employer entered for them. Pure and exact: amounts are USDT TRC-20 in its
 * own smallest unit (6 decimals, "micro"), shares in basis points (1 % = 100); nothing is rounded up, a fraction of a
 * micro-USDT is dropped, and every limit is checked before anything is summed, so an overflow cannot happen. */
internal object Payroll {
    /** USDT has 6 decimals. */
    const val MICRO=1_000_000L
    /** One role's salary at most: 1 000 000 USDT a period. */
    const val MAX_SALARY=1_000_000L*MICRO
    /** Sales entered for one person at most: 100 000 000 USDT a period. */
    const val MAX_SALES=100_000_000L*MICRO
    /** A share of sales at most 100 % (10 000 basis points). */
    const val MAX_SHARE_BP=10_000
    /** At most this many people in one payout (one PIN). */
    const val MAX_PEOPLE=200

    data class Role(val id:String,val name:String,val salary:Long,val shareBp:Int)
    /** One line of a payout: who, by which role, the parts and the sum. */
    data class Line(val member:String,val role:String,val salary:Long,val sales:Long,val bonus:Long,val total:Long)
    data class Plan(val lines:List<Line>,val total:Long)
    class Invalid(val reason:String):Exception(reason)

    fun checkRole(r:Role) {
        if(r.id.isEmpty() || r.id.length>64)throw Invalid("role id")
        if(r.name.isBlank() || r.name.length>60)throw Invalid("role name")
        if(r.salary<0 || r.salary>MAX_SALARY)throw Invalid("salary")
        if(r.shareBp<0 || r.shareBp>MAX_SHARE_BP)throw Invalid("share")
    }

    /** The payout for [chosen] members: each must have a role in [roleOf] that is in [roles]; [sales] are the amounts the
     * employer entered (missing: 0). A member named twice, an unknown role or a value out of its limits refuses the
     * whole plan (never a part of it). Members with nothing to pay are left out. */
    fun plan(roles:List<Role>,roleOf:Map<String,String>,sales:Map<String,Long>,chosen:List<String>):Plan {
        if(chosen.size>MAX_PEOPLE)throw Invalid("too many")
        if(chosen.toSet().size!=chosen.size)throw Invalid("twice")
        val byId=HashMap<String,Role>()
        for(r in roles) { checkRole(r);if(byId.put(r.id,r)!=null)throw Invalid("role twice") }
        val lines=ArrayList<Line>()
        var total=0L
        for(member in chosen) {
            val role=byId[roleOf[member] ?: throw Invalid("no role")] ?: throw Invalid("unknown role")
            val sold=sales[member] ?: 0L
            if(sold<0 || sold>MAX_SALES)throw Invalid("sales")
            // sales*share/10000 within Long: MAX_SALES (1e14) * 10 000 = 1e18 < 9.2e18.
            val bonus=sold*role.shareBp/MAX_SHARE_BP
            val sum=role.salary+bonus
            if(sum<=0)continue
            lines.add(Line(member,role.id,role.salary,sold,bonus,sum))
            total+=sum // At most 200 * (1e12 + 1e14): far inside Long.
        }
        return Plan(lines,total)
    }

    /** "1234.5" / "1234,50" / "1 234.5" (as people type money) to micro-USDT; null when it is not an amount within limits. */
    fun parse(text:String,max:Long=MAX_SALES):Long? {
        val s=text.trim().replace(" ","").replace(" ","").replace(',','.')
        if(!Regex("^[0-9]{1,9}(\\.[0-9]{0,6})?$").matches(s))return null
        val whole=s.substringBefore('.').toLong()
        val frac=s.substringAfter('.',"").padEnd(6,'0').toLong()
        val v=whole*MICRO+frac
        return v.takeIf { it in 0..max }
    }

    /** micro-USDT as people read it: "1 234,5" (Russian grouping, no trailing zeros). */
    fun format(micro:Long):String {
        val neg=micro<0;val v=kotlin.math.abs(micro)
        val whole=(v/MICRO).toString().reversed().chunked(3).joinToString(" ").reversed()
        val frac=(v%MICRO).toString().padStart(6,'0').trimEnd('0')
        return (if(neg)"-" else "")+whole+(if(frac.isEmpty())"" else ",$frac")
    }
}
