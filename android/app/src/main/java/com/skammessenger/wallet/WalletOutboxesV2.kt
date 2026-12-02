package com.skammessenger.wallet

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.NativeTextPlugin
import com.skammessenger.history.NativeAccountSlot
import com.skammessenger.history.VaultError
import com.skammessenger.history.demand
import com.skammessenger.ratchet.DmV2Wire
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** A v2 account's outgoing transfers (core integration handoff 2026-10-08), main process side: the signed transfers its
 * wallet makes are kept in the open slot's own outboxes, never in the phone's global
 * wallet files. The wallet process signs under a visit of the exact slot (WalletForegroundGrant) and asks here, with that
 * visit's one-time token, to keep a signed transfer before it is sent, to mark what the network said, or to read the
 * history; a request is served only while the visit holds (the same slot, still open and its owner, the same live lease). */
object WalletOutboxesV2 {
    /** [current]: the visit holds and its operation took the key (keeping a signed transfer); [live]: the visit holds (reads
     * and status marks, before or without an operation). */
    private class Armed(val owner: String, val current: () -> Unit, val live: () -> Unit, val slot: () -> NativeAccountSlot, val context: Context,
                        val text: NativeTextPlugin? = null)
    private val armed = ConcurrentHashMap<String, Armed>()

    /** Returns the visit's token: for the wallet activity only, never the page. */
    @JvmStatic fun arm(text: NativeTextPlugin, context: Context, owner: String, grant: WalletForegroundGrant): String =
        arm(owner, { grant.requireCurrent { text.withWalletSlot { it } } }, { grant.requireLive { text.withWalletSlot { it } } },
            { text.withWalletSlot { slot -> demand(slot.account.account == owner, VaultError.WRONG_SCOPE); slot } }, context, text)
    /** [current] holds while the visit does; [slot] is the open slot, which must be [owner]'s. */
    internal fun arm(owner: String, current: () -> Unit, live: () -> Unit, slot: () -> NativeAccountSlot, context: Context, text: NativeTextPlugin? = null): String {
        val token = DmV2Wire.base64Url(ByteArray(32).also { SecureRandom().nextBytes(it) })
        armed[token] = Armed(owner, current, live, slot, context.applicationContext, text); return token
    }
    @JvmStatic fun disarm(token: String?) { if (token != null) armed.remove(token) }

    /** A QA payout on the Nile testnet. Its signed transfers are not kept in the wallet's outbox (which is
     * Tron's own); the journal moves each line to its transaction here, in the main process, before anything is sent, as for
     * a kept batch (money review C1): one never sent expires and the line can be paid again; none is ever paid twice. Each
     * signed transfer must be the Nile USDT transfer it claims. */
    private fun keepNilePayout(op: Armed, owner: String, family: String, request: JSONObject): JSONObject {
        require(family == WalletOutboxWireV2.TRON_NILE && WalletTronNet.payouts() == WalletTronNet.NILE) { "Не удалось проверить запрос кошелька" }
        require(op.owner == owner) { "Аккаунт сменился. Откройте кошелёк заново" }
        try { op.current() } catch (_: Exception) { error("SKAM закрылся или открыт заново, пока был открыт кошелёк. Откройте кошелёк заново") }
        val ops = request.getJSONArray("operations"); require(ops.length() in 1..200) { "Не удалось проверить запрос кошелька" }
        val items = List(ops.length()) { WalletOutboxWireV2.tronDraft(ops.getJSONObject(it)) }
        val payout = request.getJSONObject("payout"); val ids = payout.getJSONArray("ids")
        require(ids.length() == items.size && items.all { it.second.token && it.first.isUsdtTransfer(WalletTronNet.NILE.usdt, it.second.to, it.second.amount) }) { "Не удалось проверить запрос кошелька" }
        val text = op.text ?: error("Выплата открыта не из SKAM")
        text.payoutKept(owner, payout.getString("token"), List(items.size) { i ->
            NativeTextPlugin.PayoutKept(ids.getString(i), items[i].first.hash, items[i].second.to, items[i].second.amount.longValueExact(), items[i].first.signedTransfer().expiration) })
        // As for every other request: SKAM closed or opened anew meanwhile - the wallet sends nothing.
        try { op.current() } catch (_: Exception) { error("SKAM закрылся или открыт заново, пока был открыт кошелёк. Откройте кошелёк заново") }
        return JSONObject()
    }
    /** Worker. {op:"entries", family} -> {entries:[newest rows]}; {op:"add", family, operation} -> {entry} (the signed
     * transfer kept; the same one again returns the kept row); {op:"update", family, hash, status} -> {}. */
    @JvmStatic fun keep(owner: String, request: JSONObject): JSONObject {
        val token = request.optString("token")
        val op = armed.entries.firstOrNull { MessageDigest.isEqual(it.key.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8)) }?.value
            ?: error("Кошелёк открыт не из SKAM или уже закрыт. Откройте его заново")
        val kind = request.optString("op")
        val fields = when (kind) {
            "entries" -> setOf("op", "family", "token")
            "add" -> setOf("op", "family", "operation", "token")
            "addBatch", "keepPayout" -> setOf("op", "family", "operations", "payout", "token")
            "update" -> setOf("op", "family", "hash", "status", "token")
            else -> null
        }
        require(fields != null && request.keys().asSequence().toSet() == fields) { "Не удалось проверить запрос кошелька" }
        val family = request.getString("family")
        if (kind == "keepPayout") return keepNilePayout(op, owner, family, request)
        require(family in WalletOutboxWireV2.families) { "Не удалось проверить запрос кошелька" }
        require(op.owner == owner) { "Аккаунт сменился. Откройте кошелёк заново" }
        require(kind != "addBatch" || family == WalletOutboxWireV2.TRON) { "Не удалось проверить запрос кошелька" }
        // A QA build pays salaries on the Nile testnet only: a mainnet payout batch is refused there (its lines would be
        // checked on Nile, found nowhere and released).
        require(kind != "addBatch" || WalletTronNet.payouts() == WalletTronNet.MAIN) { "Не удалось проверить запрос кошелька" }
        val holds = if (kind == "add" || kind == "addBatch") op.current else op.live
        try { holds() } catch (_: Exception) { error("SKAM закрылся или открыт заново, пока был открыт кошелёк. Откройте кошелёк заново") }
        val slot = op.slot()
        val result = JSONObject()
        when (family) {
            WalletOutboxWireV2.BITCOIN -> {
                val box = WalletBitcoinOutbox.forNativeSlot(op.context, slot)
                when (kind) {
                    "entries" -> result.put("entries", JSONArray(WalletOutboxWireV2.page(box.entries()).map(WalletOutboxWireV2::bitcoin)))
                    "add" -> { val (signed, draft) = WalletOutboxWireV2.bitcoinDraft(request.getJSONObject("operation")); result.put("entry", WalletOutboxWireV2.bitcoin(box.add(signed, draft))) }
                    else -> box.update(request.getString("hash"), request.getString("status"))
                }
            }
            WalletOutboxWireV2.TRON -> {
                val box = WalletTronOutbox.forNativeSlot(op.context, slot)
                when (kind) {
                    "entries" -> result.put("entries", JSONArray(WalletOutboxWireV2.page(box.entries()).map(WalletOutboxWireV2::tron)))
                    "add" -> { val (signed, draft) = WalletOutboxWireV2.tronDraft(request.getJSONObject("operation")); result.put("entry", WalletOutboxWireV2.tron(box.add(signed, draft))) }
                    "addBatch" -> {
                        val ops = request.getJSONArray("operations"); require(ops.length() in 1..200) { "Не удалось проверить запрос кошелька" }
                        val items = List(ops.length()) { WalletOutboxWireV2.tronDraft(ops.getJSONObject(it)) }
                        // A payroll batch only: the journal moves to these transactions first, here (money review C1).
                        val payout = request.getJSONObject("payout"); val ids = payout.getJSONArray("ids")
                        require(ids.length() == items.size && items.all { it.second.token && it.first.isUsdtTransfer(WalletTronNet.MAIN.usdt, it.second.to, it.second.amount) }) { "Не удалось проверить запрос кошелька" }
                        val text = op.text ?: error("Выплата открыта не из SKAM")
                        text.payoutKept(owner, payout.getString("token"), List(items.size) { i ->
                            NativeTextPlugin.PayoutKept(ids.getString(i), items[i].first.hash, items[i].second.to, items[i].second.amount.longValueExact(), items[i].first.signedTransfer().expiration) })
                        val kept = box.addBatch(items)
                        result.put("entries", JSONArray(kept.map(WalletOutboxWireV2::tron)))
                    }
                    else -> box.update(request.getString("hash"), request.getString("status"))
                }
            }
            else -> {
                val network = WalletOutboxWireV2.network(family)
                val box = WalletOutbox.forNativeSlot(op.context, slot, network)
                when (kind) {
                    "entries" -> result.put("entries", JSONArray(WalletOutboxWireV2.page(box.entries()).map(WalletOutboxWireV2::evm)))
                    "add" -> {
                        val (signed, draft) = WalletOutboxWireV2.evmDraft(request.getJSONObject("operation"))
                        require(draft.asset.network == network) { "Не удалось проверить запрос кошелька" }
                        result.put("entry", WalletOutboxWireV2.evm(box.add(signed, draft)))
                    }
                    else -> box.update(request.getString("hash"), request.getString("status"))
                }
            }
        }
        // Checked again after the work: a visit that ended meanwhile may have kept this transfer, never sent it.
        try { holds() } catch (_: Exception) { error("SKAM закрылся, пока кошелёк сохранял операцию: она могла сохраниться. Средства не отправлены") }
        return result
    }
}
