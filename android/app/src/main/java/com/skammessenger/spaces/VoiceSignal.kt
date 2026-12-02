package com.skammessenger.spaces

/** The signals of a voice channel, sent pairwise and sealed like 1:1 call signals. Each
 * names its channel (the V2 group of the voice channel), the channel's current session (a random id the first one in
 * makes; a signal of an old session never reaches a new one) and, for the pair's own signals, which pair it is. Pure model
 * and limits; the wire is the sealed call signal of the 1:1 calls with these fields. */
internal data class VoiceSignal(
    val kind:Kind,
    val group:Long,
    val session:String,
    /** For join: when it was sent (the receiver refuses one older than [MAX_AGE_MS]). */
    val sentAt:Long,
    /** offer/answer: the SDP; ice: the candidate; otherwise empty. */
    val body:String = "",
) {
    enum class Kind { JOIN, LEAVE, OFFER, ANSWER, ICE, RESTART }
    class Invalid(val reason:String):Exception(reason)

    companion object {
        const val MAX_AGE_MS=45_000L
        const val MAX_BODY=16*1024
        private val SESSION=Regex("^[A-Za-z0-9_-]{16,32}$")
        private const val MAX_SAFE=9_007_199_254_740_991L
    }

    fun validate():VoiceSignal {
        fun need(ok:Boolean,why:String) { if(!ok)throw Invalid(why) }
        need(group in 1..MAX_SAFE,"group");need(SESSION.matches(session),"session");need(sentAt in 1..MAX_SAFE,"sentAt")
        need(body.length<=MAX_BODY && body.none { it=='\u0000' },"body")
        when(kind) {
            Kind.JOIN,Kind.LEAVE -> need(body.isEmpty(),"no body")
            Kind.OFFER,Kind.ANSWER,Kind.RESTART -> need(body.startsWith("v=0"),"sdp")
            Kind.ICE -> need(body.startsWith("candidate:") || body.isEmpty(),"candidate")
        }
        return this
    }

    /** Whether this signal from [from] counts for a phone in [session] of [group] at [now], with [members] the channel's
     * audience (SpaceManifest.audience): the right channel and session, a member, and a join not older than [MAX_AGE_MS]
     * nor from the future beyond the same margin. */
    fun accepted(from:String,group:Long,session:String,members:Collection<String>,now:Long)=
        this.group==group && this.session==session && from in members &&
            (kind!=Kind.JOIN || (now-sentAt in -MAX_AGE_MS..MAX_AGE_MS))
}
