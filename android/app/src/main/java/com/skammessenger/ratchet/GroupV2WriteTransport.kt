package com.skammessenger.ratchet

import org.json.JSONArray
import org.json.JSONObject

/**
 * Write side of the native groups v2 transport: `reserve_group_v2`, `submit_group_roster_v2`, `submit_group_exit_v2`,
 * `accept_group_invite_v2` (server/group-v2.js), `send_group_v2`, `send_group_control_v2` and `ack_group_v2`
 * (server/group-v2-queue.js), with the exact request and reply shapes of those handlers, over the captured authenticated
 * native request closure. No JavaScript, no private key: the caller signs; the dispatcher may add `id` to a reply.
 *
 * TRUST BOUNDARY. A reply is the server's RECEIPT for one call, checked for shape and bound to the request (group, roster
 * revision and digest, invitation, device); it proves nothing about other members and authorizes nothing locally. Roster
 * acceptance stays with [GroupRosterChain] (the chain is read back and verified), delivery with signed ACKs. A refusal is
 * [GroupV2WriteRefused] with the server's text and the typed fields the caller can act on (stale head, departure
 * revision, subject); a malformed reply is [GroupV2WriteFailure]. Nothing here retries, signs, encrypts or stores.
 */
/** The group transports over one authenticated native request closure (the production socket, or a fixture's). */
internal interface GroupV2Requests {
    fun groupReads(server: String): GroupV2ReadTransport
    fun groupOutcomes(server: String): GroupV2OutcomeReadTransport
    fun groupWrites(server: String): GroupV2WriteTransport
}
internal open class GroupV2WriteFailure(val code: String) : RuntimeException(code)
/** `{t:"error", error, ...}`: [revision]/[digest] for `roster_stale`, [departureRevision] for the departure refusals, [subject]
 * for the per-member ones (`invite_missing`, `proof_replay`, `invite_expired`, `proof_mismatch`, ...). Other extras are ignored.
 * Through the production socket only [error] arrives (see `call`). */
internal class GroupV2WriteRefused(val error: String, val revision: Long? = null, val digest: String? = null,
    val departureRevision: Long? = null, val subject: String? = null) : GroupV2WriteFailure("refused")

internal class GroupReservation(val group: Long, val requestId: String, val expiresAt: Long, val repeated: Boolean)
internal class GroupRosterReceipt(val group: Long, val revision: Long, val digest: String, val acceptedAt: Long,
    val departureRevision: Long, val status: String, val repeated: Boolean)
internal class GroupExitReceipt(val group: Long, val opId: String, val seq: Long, val acceptedAt: Long, val consumedBy: String?,
    val departureRevision: Long, val repeated: Boolean)
internal class GroupInviteAcceptance(val group: Long, val invitationId: String, val acceptedAt: Long, val expiresAt: Long, val repeated: Boolean)
/** A member the server could not reach for one envelope: no durable device at all (`none`, device "" epoch 0) or a full queue. */
internal class GroupNotReady(val account: String, val device: String, val epoch: Long, val reason: String)
internal class GroupSendReceipt(val msgId: Long, val acceptedAt: Long, val expiresAt: Long, val recipients: Long, val repeated: Boolean,
    val notReady: List<GroupNotReady>)
internal class GroupControlReceipt(val msgId: Long, val ts: Long, val group: Long, val roster: Long, val repeated: Boolean)
internal class GroupAckReceipt(val msgId: Long, val state: String, val ackedAt: Long, val repeated: Boolean)
/** One answer of [GroupV2WriteTransport.ackBatch]: the receipt, or the server's refusal of that one acknowledgement. */
internal class GroupAckOutcome(val receipt: GroupAckReceipt?, val refusal: String?)

internal class GroupV2WriteTransport(
    /** The authenticated account of the captured socket and the pinned server origin; supplied natively, never from JS. */
    private val ownerAccount: String,
    private val server: String,
    private val request: (JSONObject) -> JSONObject,
) {
    init { if (!KEY_32.matches(ownerAccount) || !DeviceIdentity.isServerOrigin(server)) throw GroupV2WriteFailure("identity") }

    /** `{requestId}` → the reserved group id; idempotent per (creator, requestId), a reservation expires after 10 minutes. */
    fun reserve(requestId: String): GroupReservation {
        need(ID_16.matches(requestId), "request")
        val r = reply(call(JSONObject().put("t", "reserve_group_v2").put("requestId", requestId)), "group_reserved_v2")
        exact(r, setOf("t", "group", "requestId", "expiresAt", "repeated"), "reply", dispatcher = true)
        need(str(r, "requestId", ID_16, "reply") == requestId, "reply")
        return GroupReservation(int(r, "group", 1, MAX_SAFE, "reply"), requestId, int(r, "expiresAt", 1, MAX_SAFE, "reply"), bool(r, "repeated"))
    }

    /** One signed roster revision by compare-and-swap. [departureRevision] is the server's current one (0 for the genesis). */
    fun submitRoster(device: String, epoch: Long, roster: String, sig: String, departureRevision: Long): GroupRosterReceipt {
        need(ID_16.matches(device) && epoch in 1..MAX_SAFE && SIG_64.matches(sig) && departureRevision in 0..MAX_SAFE, "request")
        val parsed = wire { GroupRosterV2Wire.parseRoster(utf8(roster, GroupRosterV2Wire.MAX_ROSTER_BYTES)) }
        need(parsed.server == server && parsed.from.account == ownerAccount && parsed.from.device == device && parsed.from.epoch == epoch, "request")
        val payload = JSONObject().put("t", "submit_group_roster_v2").put("device", device).put("epoch", epoch).put("roster", roster)
            .put("sig", sig).put("departureRevision", departureRevision)
        val r = reply(call(payload), "group_roster_accepted_v2")
        exact(r, setOf("t", "group", "revision", "digest", "acceptedAt", "departureRevision", "status", "repeated"), "reply", dispatcher = true)
        need(int(r, "group", 1, MAX_SAFE, "reply") == parsed.group && int(r, "revision", 1, GroupRosterV2Wire.MAX_REVISION, "reply") == parsed.revision &&
            str(r, "digest", HEX_32, "reply") == parsed.sha256, "receipt")
        val status = r.opt("status"); need(status == "open" || status == "closed", "reply")
        // A close is the one transition after which the group is closed; any other accepted revision leaves it open.
        need((status == "closed") == (parsed.op.kind == "close") || bool(r, "repeated"), "receipt")
        return GroupRosterReceipt(parsed.group, parsed.revision, parsed.sha256, int(r, "acceptedAt", 0, MAX_SAFE, "reply"),
            int(r, "departureRevision", 0, MAX_SAFE, "reply"), status as String, bool(r, "repeated"))
    }

    /** A voluntary-exit statement signed by the departing ACCOUNT key ([statement] = its exact canonical bytes). */
    fun submitExit(group: Long, statement: ByteArray, sig: String): GroupExitReceipt {
        need(group in 1..MAX_SAFE && statement.size in 1..GroupRosterV2Wire.MAX_STATEMENT_BYTES && SIG_64.matches(sig), "request")
        val st = wire { GroupRosterV2Wire.parseExitStatement(statement) }
        need(st.server == server && st.group == group, "request")
        val payload = JSONObject().put("t", "submit_group_exit_v2").put("group", group).put("statement", DmV2Wire.base64Url(statement)).put("sig", sig)
        val r = reply(call(payload), "group_exit_accepted_v2")
        exact(r, setOf("t", "group", "opId", "seq", "acceptedAt", "consumedBy", "departureRevision", "repeated"), "reply", dispatcher = true)
        need(int(r, "group", 1, MAX_SAFE, "reply") == group && str(r, "opId", ID_16, "reply") == st.opId, "receipt")
        val consumed = r.opt("consumedBy")
        need(consumed === JSONObject.NULL || (consumed is String && CONSUMED.matches(consumed)), "reply")
        return GroupExitReceipt(group, st.opId, int(r, "seq", 1, MAX_SAFE, "reply"), int(r, "acceptedAt", 0, MAX_SAFE, "reply"),
            consumed as? String, int(r, "departureRevision", 0, MAX_SAFE, "reply"), bool(r, "repeated"))
    }

    /** The invitee's authenticated acceptance of a decrypted `group-invite` control (GROUP-V2-SERVER-DESIGN §9.1). */
    fun acceptInvite(group: Long, genesis: String, inviter: String, invitationId: String): GroupInviteAcceptance {
        need(group in 1..MAX_SAFE && HEX_32.matches(genesis) && KEY_32.matches(inviter) && inviter != ownerAccount && ID_16.matches(invitationId), "request")
        val payload = JSONObject().put("t", "accept_group_invite_v2").put("group", group).put("genesis", genesis).put("inviter", inviter)
            .put("invitationId", invitationId)
        val r = reply(call(payload), "group_invite_accepted_v2")
        exact(r, setOf("t", "group", "invitationId", "acceptedAt", "expiresAt", "repeated"), "reply", dispatcher = true)
        need(int(r, "group", 1, MAX_SAFE, "reply") == group && str(r, "invitationId", ID_16, "reply") == invitationId, "receipt")
        val acceptedAt = int(r, "acceptedAt", 0, MAX_SAFE, "reply"); val expiresAt = int(r, "expiresAt", 1, MAX_SAFE, "reply")
        need(expiresAt > acceptedAt, "reply")
        return GroupInviteAcceptance(group, invitationId, acceptedAt, expiresAt, bool(r, "repeated"))
    }

    /** One signed group envelope ([envelope] exact text, signed under [GroupV2Wire.ENVELOPE_DOMAIN] by this device), with the
     * members' phones' sealed notification previews ([previews], PushPreviewWire) when there are any; a server without previews
     * ignores them. */
    fun send(device: String, epoch: Long, envelope: String, sig: String, previews: JSONObject? = null): GroupSendReceipt {
        need(ID_16.matches(device) && epoch in 1..MAX_SAFE && SIG_64.matches(sig), "request")
        val env = wire { GroupV2Wire.parseEnvelope(utf8(envelope, GroupV2Wire.MAX_ENVELOPE_BYTES)) }
        need(env.server == server && env.from.account == ownerAccount && env.from.device == device && env.from.epoch == epoch, "request")
        val payload = JSONObject().put("t", "send_group_v2").put("device", device).put("epoch", epoch).put("envelope", envelope).put("sig", sig)
        if (previews != null) payload.put("previews", previews)
        val r = reply(call(payload), "group_sent_v2")
        exact(r, setOf("t", "msgId", "acceptedAt", "expiresAt", "recipients", "repeated"), "reply", dispatcher = true, optional = setOf("notReady"))
        val acceptedAt = int(r, "acceptedAt", 0, MAX_SAFE, "reply"); val expiresAt = int(r, "expiresAt", 1, MAX_SAFE, "reply")
        need(expiresAt > acceptedAt, "reply")
        val notReady = if (!r.has("notReady")) emptyList() else {
            val arr = r.opt("notReady"); need(arr is JSONArray && arr.length() in 1..MAX_NOT_READY, "reply"); arr as JSONArray
            (0 until arr.length()).map { i ->
                val n = exact(arr.opt(i), setOf("account", "device", "epoch", "reason"), "reply")
                val reason = n.opt("reason"); need(reason == "none" || reason == "queue_full", "reply")
                if (reason == "none") GroupNotReady(str(n, "account", KEY_32, "reply"), constant(n, "device", ""), int(n, "epoch", 0, 0, "reply"), "none")
                else GroupNotReady(str(n, "account", KEY_32, "reply"), str(n, "device", ID_16, "reply"), int(n, "epoch", 1, MAX_SAFE, "reply"), "queue_full")
            }
        }
        return GroupSendReceipt(int(r, "msgId", 1, MAX_SAFE, "reply"), acceptedAt, expiresAt, int(r, "recipients", 0, MAX_SAFE, "reply"),
            bool(r, "repeated"), notReady)
    }

    /** A session key share: a signed DM v2 envelope ([envelope] exact text) to one member device, admitted on the group route. */
    fun sendControl(device: String, epoch: Long, group: Long, envelope: String, sig: String): GroupControlReceipt {
        need(ID_16.matches(device) && epoch in 1..MAX_SAFE && group in 1..MAX_SAFE && SIG_64.matches(sig), "request")
        val env = wire { DeviceIdentity.parseEnvelope(utf8(envelope, DeviceIdentity.MAX_ENVELOPE_BYTES)) }
        // The parse already refuses an envelope to its own sending device.
        need(env.server == server && env.fromAccount == ownerAccount && env.fromDevice == device && env.fromEpoch == epoch, "request")
        val payload = JSONObject().put("t", "send_group_control_v2").put("device", device).put("epoch", epoch).put("group", group)
            .put("envelope", envelope).put("sig", sig)
        val r = reply(call(payload), "group_control_sent_v2")
        exact(r, setOf("t", "msgId", "ts", "group", "roster", "repeated"), "reply", dispatcher = true)
        need(int(r, "group", 1, MAX_SAFE, "reply") == group, "receipt")
        return GroupControlReceipt(int(r, "msgId", 1, MAX_SAFE, "reply"), int(r, "ts", 0, MAX_SAFE, "reply"), group,
            int(r, "roster", 1, GroupRosterV2Wire.MAX_REVISION, "reply"), bool(r, "repeated"))
    }

    /** A signed group storage ACK ([ack] exact text under [GroupV2Wire.ACK_DOMAIN]) for an envelope addressed to this device. */
    fun ack(device: String, epoch: Long, ack: String, sig: String): GroupAckReceipt {
        need(ID_16.matches(device) && epoch in 1..MAX_SAFE && SIG_64.matches(sig), "request")
        val a = wire { GroupV2Wire.parseAck(utf8(ack, GroupV2Wire.MAX_ACK_BYTES)) }
        need(a.server == server && a.account == ownerAccount && a.device == device && a.epoch == epoch, "request")
        val payload = JSONObject().put("t", "ack_group_v2").put("device", device).put("epoch", epoch).put("ack", ack).put("sig", sig)
        val r = reply(call(payload), "group_acked_v2")
        exact(r, setOf("t", "msgId", "state", "ackedAt", "repeated"), "reply", dispatcher = true)
        need(r.opt("state") == "stored", "reply")
        return GroupAckReceipt(int(r, "msgId", 1, MAX_SAFE, "reply"), "stored", int(r, "ackedAt", 0, MAX_SAFE, "reply"), bool(r, "repeated"))
    }

    /** Up to 100 signed ACKs of this device in one
     * request and one commit (`ack_group_v2_batch`), each answered on its own as [ack] would be. Null from a server without the
     * command (asked again only after a restart): the caller acknowledges one by one. */
    fun ackBatch(device: String, epoch: Long, items: List<Pair<String, String>>): List<GroupAckOutcome>? {
        need(items.size in 1..100 && ID_16.matches(device) && epoch in 1..MAX_SAFE, "request")
        if (noBatch) return null
        val acks = JSONArray()
        for ((ack, sig) in items) {
            need(SIG_64.matches(sig), "request")
            val a = wire { GroupV2Wire.parseAck(utf8(ack, GroupV2Wire.MAX_ACK_BYTES)) }
            need(a.server == server && a.account == ownerAccount && a.device == device && a.epoch == epoch, "request")
            acks.put(JSONObject().put("ack", ack).put("sig", sig))
        }
        val payload = JSONObject().put("t", "ack_group_v2_batch").put("device", device).put("epoch", epoch).put("acks", acks)
        val r = try { reply(call(payload), "group_acked_v2_batch") }
            catch (e: GroupV2WriteRefused) { if (e.error == "неизвестная команда") { noBatch = true; return null }; throw e }
        exact(r, setOf("t", "results"), "reply", dispatcher = true)
        val results = r.opt("results"); need(results is JSONArray && results.length() == items.size, "reply")
        results as JSONArray
        return (0 until results.length()).map { i ->
            val o = exact(results.opt(i), setOf(), "reply", optional = setOf("msgId", "state", "ackedAt", "repeated", "error"))
            if (o.has("error")) {
                need(o.length() == 1, "reply")
                GroupAckOutcome(null, str(o, "error", ERROR_TEXT, "reply"))
            } else {
                exact(o, setOf("msgId", "state", "ackedAt", "repeated"), "reply")
                need(o.opt("state") == "stored", "reply")
                GroupAckOutcome(GroupAckReceipt(int(o, "msgId", 1, MAX_SAFE, "reply"), "stored", int(o, "ackedAt", 0, MAX_SAFE, "reply"), bool(o, "repeated")), null)
            }
        }
    }

    // ---- replies ----
    /** The production socket closure turns `{t:"error"}` into [DmV2Refusal] with the text alone before this class sees the
     * reply, so the typed fields of a refusal are present only when a closure passes the server's object through: callers
     * treat them as hints and re-read the chain (`get_group_roster_v2`) for the authoritative state. */
    private fun call(payload: JSONObject): JSONObject =
        try { request(payload) } catch (e: DmV2Refusal) { throw GroupV2WriteRefused(e.message ?: "") }
    private fun reply(o: JSONObject, expect: String): JSONObject {
        val t = o.opt("t")
        if (t == "error") refused(o)
        need(t == expect, "reply")
        return o
    }
    /** Throws the refusal. Typed extras are checked when present; an extra the client does not use is left alone. */
    private fun refused(o: JSONObject): Nothing {
        val e = o.opt("error"); need(e is String && ERROR_TEXT.matches(e), "reply")
        fun long(k: String, max: Long): Long? = if (!o.has(k)) null else int(o, k, 0, max, "reply")
        fun text(k: String, re: Regex): String? = if (!o.has(k)) null else str(o, k, re, "reply")
        val revision = long("revision", GroupRosterV2Wire.MAX_REVISION); val digest = text("digest", HEX_32)
        if (e == "roster_stale") need(revision != null && revision >= 1 && digest != null, "reply")
        throw GroupV2WriteRefused(e as String, revision, digest, long("departureRevision", MAX_SAFE), text("subject", KEY_32))
    }
    private inline fun <T> wire(block: () -> T): T =
        try { block() } catch (e: DeviceIdentityException) { throw GroupV2WriteFailure("request") }

    // ---- strict helpers: integers are Int/Long only, strings are matched whole, objects carry exactly their keys ----
    private fun fail(code: String): Nothing = throw GroupV2WriteFailure(code)
    private fun need(ok: Boolean, code: String) { if (!ok) fail(code) }
    private fun exact(v: Any?, keys: Set<String>, code: String, dispatcher: Boolean = false, optional: Set<String> = emptySet()): JSONObject {
        need(v is JSONObject, code); v as JSONObject
        val present = v.keys().asSequence().toSet()
        need(present.containsAll(keys) && present.all { it in keys || it in optional || (dispatcher && it == "id") }, code)
        return v
    }
    private fun int(o: JSONObject, k: String, min: Long, max: Long, code: String): Long {
        val v = o.opt(k); need(v is Int || v is Long, code)
        return (v as Number).toLong().also { need(it in min..max, code) }
    }
    private fun bool(o: JSONObject, k: String): Boolean { val v = o.opt(k); need(v is Boolean, "reply"); return v as Boolean }
    private fun str(o: JSONObject, k: String, re: Regex, code: String): String { val v = o.opt(k); need(v is String && re.matches(v), code); return v as String }
    private fun constant(o: JSONObject, k: String, value: String): String { need(o.opt(k) == value, "reply"); return value }
    /** Exact UTF-8 of a caller string; an unpaired surrogate is refused, never replaced by '?'. */
    private fun utf8(s: String, max: Int): ByteArray {
        need(s.isNotEmpty() && s.length <= max, "request")
        val buf = try {
            Charsets.UTF_8.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(s))
        } catch (_: java.nio.charset.CharacterCodingException) { fail("request") }
        val b = ByteArray(buf.remaining()).also { buf.get(it) }
        need(b.size <= max, "request")
        return b
    }

    private companion object {
        const val MAX_SAFE = 9007199254740991L
        /** The server answered `ack_group_v2_batch` with «неизвестная команда» (an older server): ACKs go one by one. */
        @Volatile private var noBatch = false
        /** One row per durable device of each member: 200 members × a few phones is far below this bound. */
        const val MAX_NOT_READY = 2000
        val KEY_32 = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
        val ID_16 = Regex("[A-Za-z0-9_-]{21}[AQgw]")
        val HEX_32 = Regex("[0-9a-f]{64}")
        val SIG_64 = Regex("[A-Za-z0-9_-]{85}[AQgw]")
        /** A refusal text: printable ASCII, bounded (the handlers' own messages and codes). */
        val ERROR_TEXT = Regex("[ -~]{1,200}")
        /** `consumed_by` of a departure: the committing revision, or `remove`. */
        val CONSUMED = Regex("remove|[1-9][0-9]{0,15}")
    }
}
