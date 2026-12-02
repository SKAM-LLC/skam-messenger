package com.skammessenger.spaces

/** What the employer sees before the one PIN of a payout - each person's address (from their signed gift
 * profile: USDT TRC-20, checked as every gift is), amount and network fee, the totals in USDT and in TRX, and whether the
 * wallet has both. A person with no USDT TRC-20 address in their profile is listed apart and never in the payout. Pure:
 * the wallet supplies the addresses it verified, the fee per transfer and the balances. */
internal object PayoutReview {
    private val TRON=Regex("^T[1-9A-HJ-NP-Za-km-z]{33}$")

    data class Line(val member:String,val address:String,val amount:Long,val feeSun:Long)
    data class Review(
        val lines:List<Line>,
        /** Chosen but without a USDT TRC-20 address (they must turn on «Получать подарки» with USDT TRC-20). */
        val noAddress:List<String>,
        val totalUsdt:Long,
        val totalFeeSun:Long,
        /** USDT missing for the whole payout (0: enough). */
        val usdtShort:Long,
        /** TRX (sun) missing for the fees (0: enough). */
        val feeShort:Long,
    ) { val ready get()=lines.isNotEmpty() && usdtShort==0L && feeShort==0L }

    /** [addresses]: member -> USDT TRC-20 address from their verified profile (absent: none); [feeSun]: the fee one transfer
     * to that address costs now (a new address costs more energy on Tron); [own]: the employer's own Tron address (never paid). */
    fun review(plan:Payroll.Plan,addresses:Map<String,String>,feeSun:(String)->Long,usdtBalance:Long,trxBalanceSun:Long,own:String):Review {
        val lines=ArrayList<Line>();val missing=ArrayList<String>()
        val seen=HashSet<String>()
        for(l in plan.lines) {
            val a=addresses[l.member]
            if(a==null || !TRON.matches(a)) { missing.add(l.member);continue }
            if(a==own)throw Payroll.Invalid("own address")
            // Two people naming one address would be paid twice to the same wallet: refused, the employer looks first.
            if(!seen.add(a))throw Payroll.Invalid("address twice")
            val fee=feeSun(a);if(fee<0 || fee>1_000_000_000L)throw Payroll.Invalid("fee")
            lines.add(Line(l.member,a,l.total,fee))
        }
        val usdt=lines.sumOf { it.amount };val fees=lines.sumOf { it.feeSun }
        return Review(lines,missing,usdt,fees,maxOf(0,usdt-usdtBalance),maxOf(0,fees-trxBalanceSun))
    }
}
