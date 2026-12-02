package com.skammessenger.wallet

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.NativeTextPlugin
import com.skammessenger.history.VaultError
import com.skammessenger.history.demand
import com.skammessenger.ratchet.DmV2Wire
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

/** Pots of a v2 account, main process side. The pot's journal is the open
 * slot's own POT_JOURNAL: nothing of a v2 pot goes to the phone's global wallet files.
 * An action that signs runs in SKAM's own wallet under a visit of the exact slot (WalletForegroundGrant); the journal rows it
 * keeps come here through GiftAuthorizationService and are accepted only for that action's one-time token while its visit
 * holds (the same slot, still open and its owner, the same live lease). */
object WalletPotsV2 {
    /** [current]: the visit holds and its operation took the key (an event it signed); [live]: the visit holds (a read, or a
     * row composed from signed events, such as a quorum's transaction to send again). */
    private class Armed(val owner: String, val token: String, val current: () -> Unit, val live: () -> Unit, val journal: () -> PotJournal)
    private val armed = AtomicReference<Armed?>(null)

    /** Worker. The open v2 account's journal; throws unless that account is [owner]. */
    internal fun journal(text: NativeTextPlugin, context: Context, owner: String): PotJournal = text.withWalletSlot { slot ->
        demand(slot.account.account == owner, VaultError.WRONG_SCOPE)
        PotJournal.forNativeSlot(context.applicationContext, slot)
    }
    /** Returns the opened action's token: for the pot activity only, never the page. */
    @JvmStatic fun arm(text: NativeTextPlugin, context: Context, owner: String, grant: WalletForegroundGrant): String =
        arm(owner, { grant.requireCurrent { text.withWalletSlot { it } } }, { grant.requireLive { text.withWalletSlot { it } } }, { journal(text, context, owner) })
    /** [current] holds while the visit does; [journal] is the open slot's. */
    internal fun arm(owner: String, current: () -> Unit, live: () -> Unit, journal: () -> PotJournal): String {
        val token = DmV2Wire.base64Url(ByteArray(32).also { SecureRandom().nextBytes(it) })
        armed.set(Armed(owner, token, current, live, journal)); return token
    }
    @JvmStatic fun disarm() { armed.set(null) }
    /** Failed launch cleanup has authority over its own token only, never a successor visit. */
    @JvmStatic fun disarm(token:String?) {
        if(token==null)return
        while(true) {
            val exact=armed.get() ?: return
            if(exact.token!=token)return
            if(armed.compareAndSet(exact,null))return
        }
    }

    /** Worker. The wallet process's journal request for the opened action, with its token: {op:"queue", payload} (this
     * account's own event), {op:"write", id, value} or {op:"read", id}. Returns the row read, or null. */
    @JvmStatic fun keep(owner: String, request: JSONObject): JSONObject? {
        val op = armed.get() ?: error("Откройте кассу заново")
        val kind = request.optString("op")
        val fields = when (kind) {
            "queue" -> setOf("op", "payload", "token")
            "write" -> setOf("op", "id", "value", "token")
            "read" -> setOf("op", "id", "token")
            else -> null
        }
        require(fields != null && request.keys().asSequence().toSet() == fields) { "Не удалось проверить запрос кассы" }
        require(MessageDigest.isEqual(request.getString("token").toByteArray(Charsets.UTF_8), op.token.toByteArray(Charsets.UTF_8))) {
            "Касса открыта не на этом экране. Откройте её заново"
        }
        require(op.owner == owner) { "Аккаунт сменился. Откройте кассу заново" }
        val holds = if (kind == "queue") op.current else op.live
        try { holds() } catch (_: Exception) { error("SKAM закрылся или открыт заново, пока была открыта касса. Откройте кассу заново") }
        val journal = op.journal()
        val row = when (kind) {
            "queue" -> { journal.queue(request.getString("payload")); null }
            "write" -> { journal.write(request.getString("id"), request.getJSONObject("value")); null }
            else -> journal.read(request.getString("id"))
        }
        // Checked again after the work: a visit that ended meanwhile may hold this row, never a later step of the action.
        try { holds() } catch (_: Exception) { error("SKAM закрылся, пока касса сохраняла запись: запись могла сохраниться. Откройте кассу заново") }
        return row
    }
    /** Worker. The events waiting for the group, from the open v2 account's journal. */
    @JvmStatic fun pending(text: NativeTextPlugin, context: Context, owner: String): JSONArray = journal(text, context, owner).pending()
    /** Optional automatic sync only. Null means a verified original absent manifest,
     * not an empty journal. Configured accounts use the unchanged native journal. */
    @JvmStatic fun pendingIfConfigured(text:NativeTextPlugin,context:Context,owner:String):JSONArray? = text.withWalletSlot {slot ->
        demand(slot.account.account==owner,VaultError.WRONG_SCOPE)
        slot.requireWalletOwner()
        val result=if(slot.walletControlsConfigured())PotJournal.forNativeSlot(context.applicationContext,slot).pending() else null
        slot.requireWalletOwner();result
    }
    @JvmStatic fun acknowledge(text: NativeTextPlugin, context: Context, owner: String, id: String) = journal(text, context, owner).acknowledge(id)
    /** Worker. Broadcast only an already-approved quorum; its signed transaction goes into the slot's journal first. */
    @JvmStatic fun finalize(text: NativeTextPlugin, context: Context, owner: String, payloads: JSONArray, id: String): JSONObject =
        PotBridgePolicy.finalize(journal(text, context, owner)::write, owner, payloads, id)
}
