package com.skammessenger.wallet

import org.json.JSONArray
import org.json.JSONObject
import wallet.core.jni.proto.Bitcoin
import wallet.core.jni.proto.Tron
import java.math.BigInteger

/** The operations of a v2 account's outboxes between SKAM's main process, which keeps them in the slot's custody, and the wallet process, which signs and
 * sends. Field names are the outboxes' own row fields. An add carries the signed operation and only the draft's fields the
 * outbox keeps; the main process rebuilds the draft from them (its own checks run again), never anything else. */
internal object WalletOutboxWireV2 {
    const val EVM_MAIN = "evm-main"
    const val EVM_TEST = "evm-test"
    const val BITCOIN = "bitcoin"
    const val TRON = "tron"
    /** Payroll on the Nile testnet only (QA builds): its transfers are never kept in an outbox; the journal holds them. */
    const val TRON_NILE = "tron-nile"
    val families = setOf(EVM_MAIN, EVM_TEST, BITCOIN, TRON)
    /** A history page: the newest rows only (a Binder reply is bounded); an unfinished one is always among them. */
    const val PAGE = 30

    fun evmFamily(network: WalletEvmNetwork) = if (network == WalletEvmNetwork.ETHEREUM) EVM_MAIN else EVM_TEST
    fun network(family: String) = when (family) {
        EVM_MAIN -> WalletEvmNetwork.ETHEREUM
        EVM_TEST -> WalletEvmNetwork.SEPOLIA
        else -> throw IllegalArgumentException("Not an EVM outbox")
    }

    fun evm(e: WalletOutbox.Entry): JSONObject = JSONObject().put("hash", e.hash).put("raw", e.raw).put("from", e.from).put("to", e.to)
        .put("amount", e.amount).put("maximumFee", e.maximumFee).put("nonce", e.nonce).put("ts", e.ts).put("status", e.status).put("asset", e.asset.name)
    fun evm(o: JSONObject) = WalletOutbox.Entry(o.getString("hash"), o.getString("raw"), o.getString("from"), o.getString("to"), o.getString("amount"),
        o.getString("maximumFee"), o.getString("nonce"), o.getLong("ts"), o.getString("status"), WalletEvmAsset.valueOf(o.getString("asset")))
        .also { WalletSignedEvm(it.raw, it.hash).requireValid() }
    fun bitcoin(e: WalletBitcoinOutbox.Entry): JSONObject = JSONObject().put("hash", e.signed.hash).put("raw", e.signed.raw).put("to", e.to)
        .put("amount", e.amount).put("fee", e.fee).put("status", e.status)
    fun bitcoin(o: JSONObject) = WalletBitcoinOutbox.Entry(WalletSignedBitcoin(o.getString("raw"), o.getString("hash")), o.getString("to"),
        o.getString("amount"), o.getString("fee"), o.getString("status")).also { it.signed.validate() }
    fun tron(e: WalletTronOutbox.Entry): JSONObject = JSONObject().put("hash", e.signed.hash).put("json", e.signed.json).put("to", e.to)
        .put("amount", e.amount).put("token", e.token).put("fee", e.fee).put("status", e.status)
    fun tron(o: JSONObject) = WalletTronOutbox.Entry(WalletSignedTron(o.getString("hash"), o.getString("json")), o.getString("to"),
        o.getString("amount"), o.getBoolean("token"), o.getString("fee"), o.getString("status")).also { it.signed.validate() }
    fun <T> rows(array: JSONArray, parse: (JSONObject) -> T): List<T> = (0 until array.length()).map { parse(array.getJSONObject(it)) }
    /** The newest [PAGE] rows, in their stored order. */
    fun <T> page(rows: List<T>): List<T> = rows.takeLast(PAGE)

    fun evmAdd(signed: WalletSignedEvm, d: WalletEvmDraft): JSONObject = JSONObject().put("raw", signed.raw).put("hash", signed.hash)
        .put("from", d.from).put("to", d.to).put("amount", d.amount.toString()).put("nonce", d.nonce.toString()).put("gasLimit", d.gasLimit.toString())
        .put("maxFeePerGas", d.maxFeePerGas.toString()).put("priorityFeePerGas", d.priorityFeePerGas.toString()).put("asset", d.asset.name)
    fun bitcoinAdd(signed: WalletSignedBitcoin, d: WalletBitcoinDraft): JSONObject = JSONObject().put("raw", signed.raw).put("hash", signed.hash)
        .put("to", d.to).put("amount", d.amount).put("fee", d.fee)
    fun tronAdd(signed: WalletSignedTron, d: WalletTronDraft): JSONObject = JSONObject().put("hash", signed.hash).put("json", signed.json)
        .put("from", d.from).put("to", d.to).put("amount", d.amount.toString()).put("token", d.token).put("fee", d.fee.toString())

    /** Main process: the draft as the EVM outbox keeps it (its fee and amount checks run again in its constructor). */
    fun evmDraft(o: JSONObject) = WalletSignedEvm(o.getString("raw"), o.getString("hash")).also { it.requireValid() } to WalletEvmDraft(
        o.getString("from"), o.getString("to"), BigInteger(o.getString("amount")), BigInteger(o.getString("nonce")), BigInteger(o.getString("gasLimit")),
        BigInteger(o.getString("maxFeePerGas")), BigInteger(o.getString("priorityFeePerGas")), 0, WalletEvmAsset.valueOf(o.getString("asset")))
    /** Main process: the Bitcoin outbox keeps the recipient, amount and fee of a draft; the plan carries only that fee. */
    fun bitcoinDraft(o: JSONObject) = WalletSignedBitcoin(o.getString("raw"), o.getString("hash")).also { it.validate() } to WalletBitcoinDraft(
        "", o.getString("to"), o.getLong("amount"), "", 0, emptyList(), 0, Bitcoin.TransactionPlan.newBuilder().setFee(o.getLong("fee")).build(), 0)
    /** Main process: the Tron outbox keeps the recipient, amount, token flag and fee (the energy limit plus bandwidth). */
    fun tronDraft(o: JSONObject): Pair<WalletSignedTron, WalletTronDraft> {
        val fee = BigInteger(o.getString("fee")).longValueExact()
        require(fee in 0..550_000_000L)
        val energy = minOf(fee, 500_000_000L)
        return WalletSignedTron(o.getString("hash"), o.getString("json")).also { it.validate() } to WalletTronDraft(o.getString("from"), o.getString("to"),
            BigInteger(o.getString("amount")), o.getBoolean("token"), Tron.BlockHeader.newBuilder().setNumber(1).setTimestamp(1).build(), energy, fee - energy, 0)
    }
}
