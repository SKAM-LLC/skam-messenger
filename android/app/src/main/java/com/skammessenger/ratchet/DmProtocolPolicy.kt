package com.skammessenger.ratchet

/** Authenticated discovery results only: an unavailable connection is never evidence of legacy support. */
internal enum class DmPeerSupport { V2, LEGACY, UNKNOWN }
internal interface DmProtocolTx {
    fun peerProtocolFloor(peer: String): Int
    fun rememberV2(peer: String)
}
internal class DmProtocolException(val code: String) : IllegalStateException(code)
internal object DmProtocolPolicy {
    private val ACCOUNT = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    fun requirePeer(peer: String) { require(ACCOUNT.matches(peer)) { "invalid peer identity" } }
    fun choose(tx: DmProtocolTx, peer: String, support: DmPeerSupport): Int {
        requirePeer(peer)
        val floor = tx.peerProtocolFloor(peer)
        check(floor == 1 || floor == 2) { "invalid protocol floor" }
        if (support == DmPeerSupport.UNKNOWN) throw DmProtocolException("identity_unavailable")
        if (support == DmPeerSupport.V2) return 2
        if (floor == 2) throw DmProtocolException("v2_required")
        return 1
    }
    /** For live legacy traffic; old local history is a separate read path. No setter to lower the floor. */
    fun requireLiveV1(tx: DmProtocolTx, peer: String) {
        choose(tx, peer, DmPeerSupport.LEGACY)
    }
}
