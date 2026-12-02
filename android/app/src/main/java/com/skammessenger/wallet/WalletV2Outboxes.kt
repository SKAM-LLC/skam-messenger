package com.skammessenger.wallet

import android.content.Context
import org.json.JSONObject

/** A v2 account's outboxes, wallet process side: the slot's own *_OUTBOX families, kept by SKAM's main process for this
 * visit's token (WalletOutboxesV2). Off the UI thread only: every call is a request to that process. */
internal class WalletV2Outboxes(private val context: Context, private val owner: String, private val token: String) {
    private fun ask(request: JSONObject): JSONObject =
        com.skammessenger.GiftAuthorization.walletOutbox(context, owner, request.put("token", token)) ?: JSONObject()
    private fun entries(family: String) = ask(JSONObject().put("op", "entries").put("family", family)).getJSONArray("entries")
    private fun add(family: String, operation: JSONObject) = ask(JSONObject().put("op", "add").put("family", family).put("operation", operation)).getJSONObject("entry")
    private fun update(family: String, hash: String, status: String) { ask(JSONObject().put("op", "update").put("family", family).put("hash", hash).put("status", status)) }

    fun evmEntries(network: WalletEvmNetwork) = WalletOutboxWireV2.rows(entries(WalletOutboxWireV2.evmFamily(network)), WalletOutboxWireV2::evm)
    fun evmAdd(signed: WalletSignedEvm, draft: WalletEvmDraft) = WalletOutboxWireV2.evm(add(WalletOutboxWireV2.evmFamily(draft.asset.network), WalletOutboxWireV2.evmAdd(signed, draft)))
    fun evmUpdate(network: WalletEvmNetwork, hash: String, status: String) = update(WalletOutboxWireV2.evmFamily(network), hash, status)
    fun bitcoinEntries() = WalletOutboxWireV2.rows(entries(WalletOutboxWireV2.BITCOIN), WalletOutboxWireV2::bitcoin)
    fun bitcoinAdd(signed: WalletSignedBitcoin, draft: WalletBitcoinDraft) = WalletOutboxWireV2.bitcoin(add(WalletOutboxWireV2.BITCOIN, WalletOutboxWireV2.bitcoinAdd(signed, draft)))
    fun bitcoinUpdate(hash: String, status: String) = update(WalletOutboxWireV2.BITCOIN, hash, status)
    fun tronEntries() = WalletOutboxWireV2.rows(entries(WalletOutboxWireV2.TRON), WalletOutboxWireV2::tron)
    fun tronAdd(signed: WalletSignedTron, draft: WalletTronDraft) = WalletOutboxWireV2.tron(add(WalletOutboxWireV2.TRON, WalletOutboxWireV2.tronAdd(signed, draft)))
    fun tronUpdate(hash: String, status: String) = update(WalletOutboxWireV2.TRON, hash, status)
    /** A Nile payout's signed transfers recorded in SKAM's journal (no outbox: WalletOutboxesV2.keepNilePayout). */
    fun tronKeepNilePayout(items: List<Pair<WalletSignedTron, WalletTronDraft>>, payoutToken: String, ids: List<String>) {
        val ops = org.json.JSONArray(); for ((s, d) in items) ops.put(WalletOutboxWireV2.tronAdd(s, d))
        val payout = JSONObject().put("token", payoutToken).put("ids", org.json.JSONArray(ids))
        ask(JSONObject().put("op", "keepPayout").put("family", WalletOutboxWireV2.TRON_NILE).put("operations", ops).put("payout", payout))
    }
    /** One payout's signed transfers kept together (WalletTronOutbox.addBatch). */
    fun tronAddBatch(items: List<Pair<WalletSignedTron, WalletTronDraft>>, payoutToken: String, ids: List<String>): List<WalletTronOutbox.Entry> {
        val ops = org.json.JSONArray(); for ((s, d) in items) ops.put(WalletOutboxWireV2.tronAdd(s, d))
        val payout = JSONObject().put("token", payoutToken).put("ids", org.json.JSONArray(ids))
        val got = ask(JSONObject().put("op", "addBatch").put("family", WalletOutboxWireV2.TRON).put("operations", ops).put("payout", payout)).getJSONArray("entries")
        return List(got.length()) { WalletOutboxWireV2.tron(got.getJSONObject(it)) }
    }
}
