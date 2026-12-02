package com.skammessenger.link

/**
 * Links without the internet: what the message flow hands the direct link. Each chat
 * envelope signed for a contact's device is offered here just before it goes to the server; while LinkSession runs and that
 * device is identified nearby (and the contact's way is not «Только интернет»), the same signed bytes go over the link too and
 * the other phone keeps them at once - the server's copy, when it gets there, is then only acknowledged. No Android here: the
 * flow's own tests load this.
 */
internal object LinkCourier {
    fun interface Sink { fun offer(account:String,device:String,envelopeId:String,envelopeText:String,sig:String,quiet:Boolean):Boolean }
    @Volatile var sink:Sink?=null
    private const val KEEP=512
    private val delivered=LinkedHashSet<String>()
    /** Each envelope handed to the link: the device it was for (an ACK counts only from that device). */
    private val offered=LinkedHashMap<String,Pair<String,String>>()
    /** True when the envelope was handed to the link now (not yet that it arrived). Never throws. */
    /** When each envelope last went: the same one is not handed again while its ACK may still be on the way. */
    private val sentAt=HashMap<String,Long>()
    private const val AGAIN_MS=5_000L
    /** [quiet]: a send that wakes nobody (a read mark) - not handed to the server by a carrier (LinkSession.relayOwn). */
    fun offer(account:String,device:String,envelopeId:String,envelopeText:String,sig:String,quiet:Boolean=false):Boolean {
        val now=System.currentTimeMillis()
        if(synchronized(delivered) { envelopeId in delivered || sentAt[envelopeId]?.let { now-it<AGAIN_MS }==true })return false
        val s=sink ?: return false
        val went=try { s.offer(account,device,envelopeId,envelopeText,sig,quiet) } catch(_:Throwable) { false }
        if(went)synchronized(delivered) {
            offered[envelopeId]=account to device;while(offered.size>KEEP)offered.remove(offered.keys.first())
            sentAt[envelopeId]=now;if(sentAt.size>KEEP)sentAt.entries.removeIf { now-it.value>=AGAIN_MS }
        }
        return went
    }
    /** [account]'s device [device] kept [envelopeId] (its link ACK): not offered again, and delivered. False when that envelope
     * was not handed to that device. */
    fun delivered(envelopeId:String,account:String,device:String):Boolean = synchronized(delivered) {
        if(offered[envelopeId]!=(account to device))return@synchronized false
        delivered.add(envelopeId);while(delivered.size>KEEP)delivered.remove(delivered.first())
        true
    }
    fun wasDelivered(envelopeId:String)=synchronized(delivered) { envelopeId in delivered }
    /** Links without the internet (stage 1 step 4): an attachment's sealed box for [account]'s devices nearby. */
    fun interface BoxSink { fun offer(account:String,id:String,kind:String,box:ByteArray):Boolean }
    @Volatile var boxSink:BoxSink?=null
    fun offerBox(account:String,id:String,kind:String,box:ByteArray):Boolean =
        try { boxSink?.offer(account,id,kind,box) ?: false } catch(_:Throwable) { false }
    /** Offline stage 2b: a signed group envelope for the members' [devices] (account, device) nearby; how
     * many it was handed to. The same envelope is not handed again for [AGAIN_MS] (the group lane tries a send again). */
    fun interface GroupSink { fun offer(devices:Set<Pair<String,String>>,envelopeText:String,sig:String):Int }
    @Volatile var groupSink:GroupSink?=null
    private val groupSentAt=HashMap<String,Long>()
    /** Phones 2026-11-26 (Fold5 → S23 without the server: the group lane tried again every few seconds and each time the
     * envelope went over the link again): the devices that said they kept a group envelope, "id|account|device". */
    private val groupKept=LinkedHashSet<String>()
    fun groupDelivered(envelopeId:String,account:String,device:String) = synchronized(groupKept) {
        groupKept.add("$envelopeId|$account|$device");while(groupKept.size>4*KEEP)groupKept.remove(groupKept.first()) }
    fun offerGroup(devices:Set<Pair<String,String>>,envelopeId:String,envelopeText:String,sig:String):Int {
        val s=groupSink ?: return 0
        val left=synchronized(groupKept) { devices.filterTo(HashSet()) { "$envelopeId|${it.first}|${it.second}" !in groupKept } }
        if(near.none { it in left })return 0
        val now=System.currentTimeMillis()
        synchronized(groupSentAt) {
            if(groupSentAt[envelopeId]?.let { now-it<AGAIN_MS }==true)return 0
            groupSentAt[envelopeId]=now;if(groupSentAt.size>KEEP)groupSentAt.entries.removeIf { now-it.value>=AGAIN_MS }
        }
        return try { s.offer(left,envelopeText,sig) } catch(_:Throwable) { 0 }
    }
    /** The contact devices identified nearby now whose way allows the link (LinkSession keeps it). */
    @Volatile var near:Set<Pair<String,String>> = emptySet()
    /** How each contact nearby is reached now: "wifi" or "bluetooth" (the best of its devices), for the chat's header. */
    @Volatile var media:Map<String,String> = emptyMap()
    private val watchers=java.util.concurrent.CopyOnWriteArrayList<()->Unit>()
    /** [watch] hears every change of [near] / [media] on Main; the returned function stops it. */
    fun watch(w:()->Unit):()->Unit { watchers.add(w);return { watchers.remove(w) } }
    fun changed() { watchers.forEach { runCatching { it() } } }
    fun medium(account:String):String? = if(sink==null)null else media[account]
    fun reachable(account:String)=sink!=null && near.any { it.first==account }
    /** The gateway (phones 2026-11-27): this phone's envelopes already carried by the contacts met (LinkSession keeps it). */
    @Volatile var carried:Set<String> = emptySet()
    /** Whether a message for a contact not met is worth making now: some contact is met and this phone has no line to the
     * server ([offline], set by the link) - its packet goes with that contact, the box in it to the server. */
    fun relayNow()=sink!=null && near.isNotEmpty() && runCatching { offline() }.getOrDefault(false)
    @Volatile var offline:()->Boolean = { false }
    fun canReach(account:String,device:String)=sink!=null && (account to device) in near
}
