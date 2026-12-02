package com.skammessenger.ratchet

/** Public unverified display data only; account/connection selection is owned by the native caller. */
internal data class DmContactDisplay(val peer:String,val name:String,val handle:String)
internal interface DmContactDirectoryTransport {
    fun lookupContact(peer:String):DmContactDisplay?
    /** Several cards in one round trip. Those the
     * server knows; a transport without a batch asks one by one. */
    fun lookupContacts(peers:List<String>):Map<String,DmContactDisplay> = peers.mapNotNull { p -> lookupContact(p)?.let { p to it } }.toMap()
}
/** The account's short-lived media token (server media_token: a Bearer credential and its lifetime in ms), for the native
 * chat's photos. Never a key: it only lets this account download encrypted boxes. */
internal interface DmMediaTokenTransport { fun mediaToken():Pair<String,Long> }
