package com.skammessenger.spaces

/** Who this phone is connected to in a voice channel. Every
 * pair of participants has one connection; of the two, the account that sorts first makes the offer, so both never offer
 * at once. Joining when [MAX] are in is refused. Pure: given who is in now, what to open and what to close. */
internal object VoiceMesh {
    const val MAX=8
    private val ACCOUNT=Regex("^[A-Za-z0-9_-]{43}$")

    data class Plan(
        /** Peers this phone offers to (it sorts first). */
        val offer:List<String>,
        /** Peers this phone waits for an offer from. */
        val await:List<String>,
        /** Connections to close: peers no longer in the channel. */
        val close:List<String>,
    )

    /** Whether [me] makes the offer to [peer]. */
    fun offers(me:String,peer:String)=me<peer

    /** Whether [me] may join a channel holding [present] (itself not counted). */
    fun mayJoin(me:String,present:Collection<String>)=me in present || present.filter { it!=me }.toSet().size<MAX

    /** With [participants] in the channel now (as the channel's signed join notices say) and [connected] the peers this
     * phone has a connection with: what to change. Malformed accounts are ignored; [me] never connects to itself. */
    fun plan(me:String,participants:Collection<String>,connected:Collection<String>):Plan {
        require(ACCOUNT.matches(me))
        val want=participants.filter { ACCOUNT.matches(it) && it!=me }.toSortedSet().take(MAX-1).toSet()
        val missing=want.filter { it !in connected }.sorted()
        return Plan(missing.filter { offers(me,it) },missing.filter { !offers(me,it) },connected.filter { it !in want }.sorted())
    }
}
