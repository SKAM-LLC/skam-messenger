package com.skammessenger.ratchet

import org.json.JSONObject

/** An account's gift profile (v1: public/js/gift-protocol.js and server/gifts.js verifyGiftProfile): the receiving address it
 * chose for each currency, `{"v":1,"owner","updatedAt","assets":{ASSET:address}}`, signed by its account key under
 * [GiftProfiles.DOMAIN]. In v2 it travels only inside the encrypted profile card, to this account's added contacts and its own
 * devices — never to the server. */
data class GiftProfile(val payload: String, val sig: String)

object GiftProfiles {
    const val DOMAIN = "SKAM-gift-profile-v1:"
    const val MAX_PAYLOAD = 2048
    /** The currencies a profile may name, and the chain each address is on (gift-protocol.js GIFT_ASSETS). */
    val ASSETS = mapOf("BTC" to "bitcoin", "ETH" to "ethereum", "USDT_TRON" to "tron", "USDT_ETH" to "ethereum",
        "USDC_ETH" to "ethereum", "TRX" to "tron")
    private val KEY = Regex("[A-Za-z0-9_-]{43}")
    private val SIG = Regex("[A-Za-z0-9_-]{86}")
    private val ADDRESS = mapOf("ethereum" to Regex("0x[0-9a-fA-F]{40}"), "tron" to Regex("T[1-9A-HJ-NP-Za-km-z]{33}"),
        "bitcoin" to Regex("bc1[ac-hj-np-z02-9]{11,87}|[13][1-9A-HJ-NP-Za-km-z]{25,34}"))
    private const val MAX_SAFE = 9_007_199_254_740_991L

    /** The addresses of [payload] when it is a well-formed profile of [owner] (gift-protocol.js parseGiftProfile), else null. */
    fun addresses(payload: String, owner: String): Map<String, String>? {
        if (payload.isEmpty() || payload.length > MAX_PAYLOAD || payload.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD) return null
        val o = try { JSONObject(payload) } catch (_: Exception) { return null }
        if (o.keys().asSequence().toList().sorted() != listOf("assets", "owner", "updatedAt", "v")) return null
        if (o.opt("v") != 1) return null
        val who = o.opt("owner") as? String ?: return null
        if (!KEY.matches(who) || who != owner) return null
        val updated = when (val u = o.opt("updatedAt")) { is Int -> u.toLong(); is Long -> u; else -> return null }
        if (updated !in 1..MAX_SAFE) return null
        val assets = o.opt("assets") as? JSONObject ?: return null
        val out = LinkedHashMap<String, String>()
        for (asset in assets.keys()) {
            val chain = ASSETS[asset] ?: return null
            val address = assets.opt(asset) as? String ?: return null
            if (!ADDRESS.getValue(chain).matches(address)) return null
            out[asset] = address
        }
        if (out.size > ASSETS.size) return null
        return out
    }

    /** The time [payload] was set (its signed updatedAt), or null when it is no well-formed profile of [owner]. */
    fun updatedAt(payload: String, owner: String): Long? {
        if (addresses(payload, owner) == null) return null
        return when (val u = JSONObject(payload).opt("updatedAt")) { is Int -> u.toLong(); is Long -> u; else -> null }
    }
    /** Of two profiles of [owner], the one set later (its signed time); the first on a tie, the known one over none. A card
     * replaces a card by its own time, but the gift profile inside goes by the profile's: a phone of the account that has not
     * seen a newer profile never brings an older one back. */
    fun newer(a: GiftProfile?, b: GiftProfile?, owner: String): GiftProfile? {
        if (a == null) return b
        if (b == null) return a
        return if ((updatedAt(b.payload, owner) ?: Long.MIN_VALUE) > (updatedAt(a.payload, owner) ?: Long.MIN_VALUE)) b else a
    }

    /** Whether [profile] is [owner]'s, well-formed and signed by that account's key. */
    fun valid(profile: GiftProfile, owner: String): Boolean =
        SIG.matches(profile.sig) && addresses(profile.payload, owner) != null &&
            DeviceIdentity.verify(DOMAIN, profile.payload.toByteArray(Charsets.UTF_8), profile.sig, owner)
}
