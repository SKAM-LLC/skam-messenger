package com.skammessenger.history

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** The cards of the phone's VISIBLE accounts for the
 * start page - name, @handle, whether its owner signed out («Вы вышли из аккаунта»: coming back asks the SKAM password) and
 * whether it is the phone's account opened without a code. The cards are the one thing kept outside the vault, by the owner's
 * model: a visible account is shown; a hidden account never gets a card. Each card is keyed by a tag of its account key (a
 * visible account's name is shown anyway). A card is written when its account opens, changed on «Выйти»/sign-in, removed when
 * its account is erased; all go once no account is left. At most [MAX]. */
internal object NativeSignedOut {
    private const val FILE = "skam-visible-accounts"
    private const val LEGACY = "skam-signed-out" // the single card of ecf57fc0, taken over by the first account that opens
    const val MAX = 3
    data class Card(val tag: String, val name: String, val handle: String, val signedOut: Boolean, val device: Boolean)
    private val HANDLE = Regex("[a-z0-9_]{0,32}")
    private val TAG = Regex("[0-9a-f]{16}")
    fun validName(name: String) = name.length in 1..64 && name.none { it.isISOControl() }
    fun validHandle(handle: String) = HANDLE.matches(handle)
    /** The card key of an account (its public key, base64url). */
    fun tag(account: String): String = com.skammessenger.ratchet.DeviceIdentity.sha256Hex(("skam-card-v1:" + account).toByteArray(Charsets.UTF_8)).take(16)

    fun cards(context: Context): List<Card> = try {
        val raw = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("cards", null) ?: return emptyList()
        val array = JSONArray(raw)
        (0 until minOf(array.length(), MAX)).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            val c = Card(o.optString("tag"), o.optString("name"), o.optString("handle"), o.optBoolean("signedOut"), o.optBoolean("device"))
            c.takeIf { TAG.matches(it.tag) && validName(it.name) && validHandle(it.handle) }
        }
    } catch (_: Exception) { emptyList() }
    private fun save(context: Context, cards: List<Card>) {
        val array = JSONArray()
        cards.take(MAX).forEach { c -> array.put(JSONObject().put("tag", c.tag).put("name", c.name).put("handle", c.handle)
            .put("signedOut", c.signedOut).put("device", c.device)) }
        demand(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString("cards", array.toString()).commit(), VaultError.UNAVAILABLE)
    }
    /** The open account's card, written or refreshed (its sign-out state kept; the legacy single card's taken over). */
    @Synchronized fun remember(context: Context, account: String, name: String, handle: String, device: Boolean) {
        demand(validName(name) && validHandle(handle), VaultError.INVALID)
        val tag = tag(account)
        val cards = cards(context).toMutableList()
        val legacy = context.getSharedPreferences(LEGACY, Context.MODE_PRIVATE)
        val legacyOut = legacy.contains("name")
        val old = cards.indexOfFirst { it.tag == tag }
        // No sign-out any more - a card made now never takes the old single card's «вышел» mark.
        val card = Card(tag, name, handle, old >= 0 && cards[old].signedOut, device)
        if (old >= 0) cards[old] = card else { if (cards.size >= MAX) cards.removeAt(0); cards += card }
        save(context, cards)
        if (legacyOut) legacy.edit().clear().commit()
    }
    /** «Выйти» (true) or a sign-in by the SKAM password (false) of [account]; a missing card is made from [name]/[handle]. */
    @Synchronized fun setSignedOut(context: Context, account: String, out: Boolean, name: String? = null, handle: String? = null, device: Boolean = false) {
        val tag = tag(account)
        val cards = cards(context).toMutableList()
        val i = cards.indexOfFirst { it.tag == tag }
        if (i >= 0) cards[i] = cards[i].copy(signedOut = out)
        else if (name != null && handle != null && validName(name) && validHandle(handle)) { if (cards.size >= MAX) cards.removeAt(0); cards += Card(tag, name, handle, out, device) }
        else return
        save(context, cards)
    }
    fun card(context: Context, account: String): Card? = tag(account).let { t -> cards(context).firstOrNull { it.tag == t } }
    @Synchronized fun remove(context: Context, account: String) { val t = tag(account); save(context, cards(context).filterNot { it.tag == t }) }
    @Synchronized fun clear(context: Context) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(LEGACY, Context.MODE_PRIVATE).edit().clear().commit()
    }
    /** The legacy single card of ecf57fc0 while no account has opened since. */
    fun legacyCard(context: Context): Card? {
        val p = context.getSharedPreferences(LEGACY, Context.MODE_PRIVATE)
        val name = p.getString("name", null) ?: return null
        val handle = p.getString("handle", null) ?: return null
        return Card("0000000000000000", name, handle, true, false).takeIf { validName(name) && validHandle(handle) }
    }
}
