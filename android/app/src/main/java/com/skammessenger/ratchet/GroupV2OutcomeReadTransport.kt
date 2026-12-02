package com.skammessenger.ratchet

import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only native transport for `fetch_group_outcomes_v2` (server/group-v2-queue.js): terminal `expired`/`revoked`
 * outcomes of THIS device's recipient rows, on a cursor separate from [GroupV2ReadTransport.fetch]. Exact request and
 * reply shapes of that handler over the captured authenticated native request closure; the dispatcher may add `id`.
 *
 * TRUST BOUNDARY. A row is an unsigned server assertion "the recipient row of envelope [UntrustedGroupOutcomeRow.id] of
 * this device ended as `outcome` at `at`". The reply carries NO signed envelope bytes, signature, digest, Megolm
 * session/index, recipient epoch or expiry/revocation proof, and none of them is inferred here. A row is therefore no
 * ground for an ACK, markExpired, history acceptance or rejection, sender or signature assurance, device authority or a
 * floor move; a raw `envelopeId` equal to a local one does not authorize touching a Megolm session. That binding is the
 * store's policy, not this class's. A refusal or a malformed reply is an exception, never an empty page or a fallback.
 *
 * EPOCHS. The server selects rows with `r.epoch <= epoch`: after a re-enrollment the device also learns what its older
 * epochs missed. The reply does not say which epoch a row belonged to, so a row has no recipient epoch; the page keeps
 * only [UntrustedGroupOutcomePage.requestEpoch], an upper bound.
 */
internal class UntrustedGroupOutcomeRow(val id: Long, val group: Long, val envelopeId: String, val fromAccount: String, val fromDevice: String,
    val fromEpoch: Long, val outcome: String, val at: Long)
internal class UntrustedGroupOutcomePage(val device: String, val requestEpoch: Long, val after: Long, val limit: Int, val rows: List<UntrustedGroupOutcomeRow>) {
    /** The last row id, or [after] for an empty page. Moving a persisted cursor is the caller's decision. */
    val nextAfter: Long get() = rows.lastOrNull()?.id ?: after
}

internal class GroupV2OutcomeReadTransport(
    /** The authenticated account of the captured socket and the pinned server origin; supplied natively, never from JS. */
    private val ownerAccount: String,
    /** Validated as in [GroupV2ReadTransport]; no field of this reply names the server, so nothing is bound to it. */
    private val server: String,
    private val request: (JSONObject) -> JSONObject,
) {
    init { if (!KEY_32.matches(ownerAccount) || !DeviceIdentity.isServerOrigin(server)) throw GroupV2ReadFailure("identity") }

    /** `{device, epoch, after, limit}` → terminal outcomes of this device by envelope id. Reading changes no state. */
    fun fetch(device: String, epoch: Long, after: Long = 0, limit: Int = LIMIT): UntrustedGroupOutcomePage {
        // The server silently replaces a malformed after/limit by 0/100, so the bounds are enforced here, before the call.
        need(ID_16.matches(device) && epoch in 1..MAX_EPOCH && after in 0..MAX_SAFE && limit in 1..LIMIT, "request")
        val payload = JSONObject().put("t", "fetch_group_outcomes_v2").put("device", device).put("epoch", epoch).put("after", after).put("limit", limit)
        val r = request(payload)
        val t = r.opt("t")
        if (t == "error") { val e = r.opt("error"); throw if (e is String && ERROR_TEXT.matches(e)) GroupV2ReadRefused(e) else GroupV2ReadFailure("reply") }
        need(t == "group_outcomes_v2", "reply")
        exact(r, setOf("t", "outcomes"), "reply", dispatcher = true)
        val arr = r.opt("outcomes"); need(arr is JSONArray && arr.length() <= limit, "outcomes"); arr as JSONArray
        var last = after
        val routes = HashSet<String>()
        val rows = (0 until arr.length()).map { i ->
            val row = row(arr.opt(i), device)
            // ORDER BY e.id; one recipient row per (envelope, device): the send snapshot holds each device at one epoch only.
            need(row.id > last, "order"); last = row.id
            need(routes.add(row.fromAccount + "/" + row.fromDevice + "/" + row.envelopeId), "duplicate")   // UNIQUE(sender, sender_device, envelope_id)
            row
        }
        return UntrustedGroupOutcomePage(device, epoch, after, limit, rows)
    }

    private fun row(v: Any?, device: String): UntrustedGroupOutcomeRow {
        val o = exact(v, setOf("id", "group", "envelopeId", "from", "outcome", "at"), "outcome")
        val id = int(o, "id", 1, MAX_SAFE, "outcome"); val group = int(o, "group", 1, MAX_SAFE, "outcome")
        val envelopeId = str(o, "envelopeId", ID_16, "outcome")
        val outcome = o.opt("outcome"); need(outcome == "expired" || outcome == "revoked", "outcome")
        // expired_at / revoked_at: nullable columns, but every writer of these states sets them; null is malformed, not "unknown".
        val at = int(o, "at", 1, MAX_SAFE, "outcome")
        val f = exact(o.opt("from"), setOf("account", "device", "epoch"), "from")
        val account = str(f, "account", KEY_32, "from"); val fromDevice = str(f, "device", ID_16, "from"); val fromEpoch = int(f, "epoch", 1, MAX_EPOCH, "from")
        need(!(account == ownerAccount && fromDevice == device), "from")   // the sending device is never its own recipient
        return UntrustedGroupOutcomeRow(id, group, envelopeId, account, fromDevice, fromEpoch, outcome as String, at)
    }

    // ---- strict helpers: integers are Int/Long only, strings are matched whole, objects carry exactly their keys ----
    private fun need(ok: Boolean, code: String) { if (!ok) throw GroupV2ReadFailure(code) }
    private fun exact(v: Any?, keys: Set<String>, code: String, dispatcher: Boolean = false): JSONObject {
        need(v is JSONObject, code); v as JSONObject
        val present = v.keys().asSequence().toSet()
        need(present.containsAll(keys) && present.all { it in keys || (dispatcher && it == "id") }, code)
        return v
    }
    private fun int(o: JSONObject, k: String, min: Long, max: Long, code: String): Long {
        val v = o.opt(k); need(v is Int || v is Long, code)
        return (v as Number).toLong().also { need(it in min..max, code) }
    }
    private fun str(o: JSONObject, k: String, re: Regex, code: String): String { val v = o.opt(k); need(v is String && re.matches(v), code); return v as String }

    companion object {
        const val LIMIT = GroupV2ReadTransport.FETCH_LIMIT   // server/group-v2-queue.js PAGE_LIMIT
        private const val MAX_SAFE = 9007199254740991L
        private const val MAX_EPOCH = 1_000_000_000L
        private val KEY_32 = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
        private val ID_16 = Regex("[A-Za-z0-9_-]{21}[AQgw]")
        private val ERROR_TEXT = Regex("[\\x20-\\x7e]{1,200}")
    }
}
