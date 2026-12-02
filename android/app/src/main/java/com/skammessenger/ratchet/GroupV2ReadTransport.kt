package com.skammessenger.ratchet

import org.json.JSONArray
import org.json.JSONObject
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Read-only native transport for groups v2: `get_group_roster_v2` (server/group-v2.js) and `fetch_group_v2`
 * (server/group-v2-queue.js), with the exact request and reply shapes of those handlers, over the captured
 * authenticated native request closure (the one [NetDmV2Transport] uses). No JavaScript, no private key, no
 * enrollment `protocol` field (these handlers do not read one); the dispatcher may add `id` to a reply.
 *
 * TRUST BOUNDARY. Everything returned is UNTRUSTED server data that merely has the right shape. Signed bytes are
 * kept exactly as received, structurally parsed by [GroupRosterV2Wire] / [GroupV2Wire] and bound to the routing
 * fields of the same reply and to the request (group, cursor, pin, device); NOTHING is verified. Roster and
 * envelope signatures, evidence signatures and registry (sticky revocation) checks, chain authority from a pinned
 * roster, exit/deletion proof validity, Megolm decryption and durable acceptance belong to the store/engine. A
 * routing `from`/`signer` is not sender authenticity. This class never ACKs, sends, joins, shares keys, ratchets or
 * moves a floor. A refusal or a malformed reply is an exception, never an empty page and never a v1 fallback.
 */
internal open class GroupV2ReadFailure(val code: String) : RuntimeException(code)
/** The server answered `{t:"error"}` (e.g. `pinned_mismatch`, `Not a member`, `Device is not registered or not active`). */
internal class GroupV2ReadRefused(val error: String) : GroupV2ReadFailure("refused")

internal data class GroupRosterPin(val revision: Long, val digest: String)

/** `state` of `group_roster_v2`: the server's word about the head, not a verified roster. */
internal class UntrustedGroupState(val revision: Long, val digest: String, val genesis: String, val owner: String,
    val status: String, val departureRevision: Long, val closedAt: Long?)
/** §4в evidence as stored at acceptance: exact certificate/list texts, parsed and bound to the signer, signatures unchecked. */
internal class UntrustedSignerEvidence(val certText: String, val certSig: String, val listText: String, val listSig: String,
    val listRevision: Long, val cert: DeviceCertificate, val list: DeviceList)
/** One chain revision: [text] is the exact signed roster text, [roster] its structural parse ([GroupRoster.bytes] = UTF-8 of [text]). */
internal class UntrustedRosterRevision(val revision: Long, val text: String, val sig: String, val roster: GroupRoster,
    val evidence: UntrustedSignerEvidence, val acceptedAt: Long)
/** The server's selected departure batch: [subject]/[proofs] in wire (key-byte) order, [seqs] in acceptance order. */
internal class UntrustedDepartureBatch(val kind: String, val subject: List<String>, val proofs: List<RosterProof>, val seqs: List<Long>)
/** A server-side membership context (format round 3: a server assertion, not covered by any roster signature). */
internal class UntrustedMembershipContext(val account: String, val since: Long, val lifecycle: String)
internal class UntrustedGroupRosterPage(val group: Long, val afterRevision: Long, val state: UntrustedGroupState,
    val revisions: List<UntrustedRosterRevision>, val nextAfterRevision: Long?, val departures: UntrustedDepartureBatch?,
    val contexts: List<UntrustedMembershipContext>?) {
    /** The page ends at `state.revision`; only then does the server send contexts (and its batch, if any). */
    val reachedHead: Boolean get() = contexts != null
}
/** `account_deletion_event_v2`: the server's word about the account deletion behind a `deletion` proof (format §4б): the
 * deleted account, its lifecycle, the membership start the deletion ended and the departure seq. No server signature. */
internal class UntrustedDeletionEvent(val group: Long, val eventId: String, val account: String, val lifecycle: String, val since: Long, val seq: Long)
/** One pending envelope: [text] is the exact signed envelope text, [envelope] its structural parse; `from*` is routing only. */
internal class UntrustedGroupEnvelopeRow(val id: Long, val group: Long, val fromAccount: String, val fromDevice: String, val fromEpoch: Long,
    val text: String, val sig: String, val envelope: GroupEnvelope, val created: Long, val expiresAt: Long)
/** One acceptance of this owner's invitation still waiting for an `add` (`get_group_acceptances_v2`): the server's word. */
internal class UntrustedGroupAcceptance(val invitationId: String, val invitee: String, val acceptedAt: Long, val expiresAt: Long)
internal class UntrustedGroupEnvelopePage(val device: String, val epoch: Long, val after: Long, val limit: Int, val rows: List<UntrustedGroupEnvelopeRow>)

/** One row of `fetch_group_sent_outcomes_v2`: the server's statement text and signature, unverified. */
internal class UntrustedSentOutcome(val id: Long, val statement: String, val sig: String, val at: Long)

internal class GroupV2ReadTransport(
    /** The authenticated account of the captured socket and the pinned server origin; supplied natively, never from JS. */
    private val ownerAccount: String,
    private val server: String,
    private val request: (JSONObject) -> JSONObject,
) {
    init { if (!KEY_32.matches(ownerAccount) || !DeviceIdentity.isServerOrigin(server)) throw GroupV2ReadFailure("identity") }

    /** `{group, pinned, cursor}` → one chain page (≤ 16 revisions, ≤ 256 KiB). `afterRevision` 0 asks from revision 1. */
    fun roster(group: Long, pinned: GroupRosterPin? = null, afterRevision: Long = 0): UntrustedGroupRosterPage {
        need(group in 1..MAX_SAFE && afterRevision in 0..GroupRosterV2Wire.MAX_REVISION, "request")
        if (pinned != null) need(pinned.revision in 1..GroupRosterV2Wire.MAX_REVISION && HEX_32.matches(pinned.digest), "request")
        val payload = JSONObject().put("t", "get_group_roster_v2").put("group", group)
            .put("pinned", if (pinned == null) JSONObject.NULL else JSONObject().put("revision", pinned.revision).put("digest", pinned.digest))
            .put("cursor", if (afterRevision == 0L) JSONObject.NULL else JSONObject().put("afterRevision", afterRevision))
        val r = reply(request(payload), "group_roster_v2")
        return wire { rosterPage(r, group, pinned, afterRevision) }
    }

    /** `{group, eventId}` → the deletion event behind a `deletion` proof of this group; the server refuses anything else
     * with the same `not_found` ([GroupV2ReadRefused]). */
    fun deletionEvent(group: Long, eventId: String): UntrustedDeletionEvent {
        need(group in 1..MAX_SAFE && ID_16.matches(eventId), "request")
        val r = reply(request(JSONObject().put("t", "get_account_deletion_event_v2").put("group", group).put("eventId", eventId)), "account_deletion_event_v2")
        return wire {
            exact(r, setOf("t", "group", "eventId", "account", "lifecycle", "since", "seq"), "reply", dispatcher = true)
            need(int(r, "group", 1, MAX_SAFE, "group") == group && str(r, "eventId", ID_16, "event") == eventId, "event")
            UntrustedDeletionEvent(group, eventId, str(r, "account", KEY_32, "event"), str(r, "lifecycle", ID_16, "event"),
                int(r, "since", 1, GroupRosterV2Wire.MAX_REVISION, "event"), int(r, "seq", 1, MAX_SAFE, "event"))
        }
    }

    /** `{device, epoch, after, limit}` → pending envelopes of this device by id. Delivery changes no state; no ACK here. */
    /** [group]: only that group's envelopes; a server without the filter answers the
     * whole queue's head - as good to receive. */
    fun fetch(device: String, epoch: Long, after: Long = 0, limit: Int = FETCH_LIMIT, group: Long? = null): UntrustedGroupEnvelopePage {
        // The server silently replaces a malformed after/limit by 0/100, so the bounds are enforced here, before the call.
        need(ID_16.matches(device) && epoch in 1..MAX_EPOCH && after in 0..MAX_SAFE && limit in 1..FETCH_LIMIT && (group == null || group > 0), "request")
        val payload = JSONObject().put("t", "fetch_group_v2").put("device", device).put("epoch", epoch).put("after", after).put("limit", limit)
        if (group != null) payload.put("group", group)
        val r = reply(request(payload), "group_envelopes_v2")
        return wire {
            exact(r, setOf("t", "envelopes"), "reply", dispatcher = true)
            val arr = r.opt("envelopes"); need(arr is JSONArray && arr.length() <= limit, "envelopes"); arr as JSONArray
            var last = after
            val routes = HashSet<String>(); val indexes = HashSet<String>()
            val rows = (0 until arr.length()).map { i ->
                val row = envelopeRow(arr.opt(i), device)
                need(row.id > last, "order"); last = row.id
                // UNIQUE(sender, sender_device, envelope_id) and the (group, sender, device, epoch, session, idx) fence of the queue.
                need(routes.add(row.fromAccount + "/" + row.fromDevice + "/" + row.envelope.envelopeId), "duplicate")
                need(indexes.add("${row.group}/${row.fromAccount}/${row.fromDevice}/${row.fromEpoch}/${row.envelope.session}/${row.envelope.index}"), "duplicate")
                row
            }
            UntrustedGroupEnvelopePage(device, epoch, after, limit, rows)
        }
    }

    /** `{group, account}` -> one member's complete signed active device set (`get_group_devices_v2`, §7а): the shape of DM
     * discovery, authorized by shared membership instead of DM privacy. Unverified here: [DmV2Recipients.verifyIn] checks the
     * list signature, the complete set and every certificate before anything uses it. */
    fun devices(group: Long, account: String): RawRecipientDevices {
        need(group in 1..MAX_SAFE && KEY_32.matches(account), "request")
        val payload = JSONObject().put("t", "get_group_devices_v2").put("group", group).put("account", account)
        val r = reply(typed(payload), "group_devices_v2")
        return wire {
            exact(r, setOf("t", "group", "account", "revision", "list", "listSig", "devices"), "reply", dispatcher = true)
            need(int(r, "group", 1, MAX_SAFE, "reply") == group && str(r, "account", KEY_32, "reply") == account, "reply")
            val arr = r.opt("devices"); need(arr is JSONArray && arr.length() in 1..DeviceIdentity.MAX_DEVICES, "devices"); arr as JSONArray
            val devices = (0 until arr.length()).map { i ->
                val d = exact(arr.opt(i), setOf("device", "epoch", "cert", "certSig"), "devices")
                RawRecipientDevice(str(d, "device", ID_16, "devices"), int(d, "epoch", 1, MAX_SAFE, "devices"),
                    text(d, "cert", DeviceIdentity.MAX_BYTES, "devices"), str(d, "certSig", SIG_64, "devices"))
            }
            RawRecipientDevices(account, int(r, "revision", 1, MAX_SAFE, "reply"), text(r, "list", DeviceIdentity.MAX_LIST_BYTES, "reply"),
                str(r, "listSig", SIG_64, "reply"), devices)
        }
    }

    /** `{group, account, device}` -> a prekey bundle of one member device for a session key share (`get_group_bundle_v2`,
     * §7а, 2026-10-07): the shape of get_dm_bundle, authorized by shared membership instead of DM privacy or blocks, spending
     * one of the device's one-time keys. Unverified here: [DmV2Bundles.verifyIn] checks the list, the certificate and the key
     * signature before anything uses it. */
    fun bundle(group: Long, account: String, device: String): RawPeerBundle {
        need(group in 1..MAX_SAFE && KEY_32.matches(account) && ID_16.matches(device), "request")
        val payload = JSONObject().put("t", "get_group_bundle_v2").put("group", group).put("account", account).put("device", device)
        val r = reply(typed(payload), "group_bundle_v2")
        return wire {
            exact(r, setOf("t", "group", "account", "list", "listSig", "devices"), "reply", dispatcher = true)
            need(int(r, "group", 1, MAX_SAFE, "reply") == group && str(r, "account", KEY_32, "reply") == account, "reply")
            val arr = r.opt("devices"); need(arr is JSONArray && arr.length() == 1, "devices"); arr as JSONArray
            val d = exact(arr.opt(0), setOf("device", "epoch", "cert", "certSig", "oneTimeKey"), "devices")
            need(str(d, "device", ID_16, "devices") == device, "devices")
            val k = d.opt("oneTimeKey")
            val key = if (k === JSONObject.NULL) null else {
                val o = exact(k, setOf("id", "curve25519", "sig", "fallback"), "devices")
                val fallback = o.opt("fallback"); need(fallback is Boolean, "devices")
                RawOneTimeKey(text(o, "id", 64, "devices"), str(o, "curve25519", KEY_32, "devices"), str(o, "sig", SIG_64, "devices"), fallback as Boolean)
            }
            RawPeerBundle(account, text(r, "list", DeviceIdentity.MAX_LIST_BYTES, "reply"), str(r, "listSig", SIG_64, "reply"),
                listOf(RawBundleDevice(device, int(d, "epoch", 1, MAX_SAFE, "devices"), text(d, "cert", DeviceIdentity.MAX_BYTES, "devices"),
                    str(d, "certSig", SIG_64, "devices"), key)))
        }
    }

    /** `{group}` -> the current owner's acceptances still waiting for an `add`, oldest first (at most 100). */
    fun acceptances(group: Long): List<UntrustedGroupAcceptance> {
        need(group in 1..MAX_SAFE, "request")
        val r = reply(typed(JSONObject().put("t", "get_group_acceptances_v2").put("group", group)), "group_acceptances_v2")
        return wire {
            exact(r, setOf("t", "group", "acceptances"), "reply", dispatcher = true)
            need(int(r, "group", 1, MAX_SAFE, "reply") == group, "reply")
            val arr = r.opt("acceptances"); need(arr is JSONArray && arr.length() <= 100, "acceptances"); arr as JSONArray
            (0 until arr.length()).map { i ->
                val a = exact(arr.opt(i), setOf("invitationId", "invitee", "acceptedAt", "expiresAt"), "acceptances")
                val acceptedAt = int(a, "acceptedAt", 0, MAX_SAFE, "acceptances"); val expiresAt = int(a, "expiresAt", 1, MAX_SAFE, "acceptances")
                need(expiresAt > acceptedAt, "acceptances")
                UntrustedGroupAcceptance(str(a, "invitationId", ID_16, "acceptances"), str(a, "invitee", KEY_32, "acceptances"), acceptedAt, expiresAt)
            }
        }
    }

    /** `{device, epoch, after, limit}` -> the signed terminal outcomes of group envelopes this ACCOUNT sent, by envelope id
     * (`fetch_group_sent_outcomes_v2`, GROUP-V2-SERVER-DESIGN §10): untrusted statement text and signature, which the caller
     * checks under a pinned delivery-status key ([GroupDeliveryStatus.verified]) before it believes anything in them. */
    fun sentOutcomes(device: String, epoch: Long, after: Long = 0, limit: Int = FETCH_LIMIT): List<UntrustedSentOutcome> {
        need(ID_16.matches(device) && epoch in 1..MAX_EPOCH && after in 0..MAX_SAFE && limit in 1..FETCH_LIMIT, "request")
        val r = reply(typed(JSONObject().put("t", "fetch_group_sent_outcomes_v2").put("device", device).put("epoch", epoch)
            .put("after", after).put("limit", limit)), "group_sent_outcomes_v2")
        return wire {
            exact(r, setOf("t", "outcomes"), "reply", dispatcher = true)
            val arr = r.opt("outcomes"); need(arr is JSONArray && arr.length() <= limit, "outcomes"); arr as JSONArray
            var last = after
            (0 until arr.length()).map { i ->
                val o = exact(arr.opt(i), setOf("id", "statement", "sig", "keyId", "at"), "outcomes")
                val id = int(o, "id", 1, MAX_SAFE, "outcomes"); need(id > last, "order"); last = id
                val statement = o.opt("statement"); need(statement is String && statement.length in 1..GroupDeliveryStatus.MAX_BYTES, "outcomes")
                UntrustedSentOutcome(id, statement as String, str(o, "sig", SIG_64, "outcomes"), int(o, "at", 0, MAX_SAFE, "outcomes"))
            }
        }
    }

    // ---- replies ----
    /** The app's socket turns `{t:"error"}` into [DmV2Refusal] text before this class sees the reply: keep it typed. */
    private fun typed(payload: JSONObject): JSONObject =
        try { request(payload) } catch (e: DmV2Refusal) { throw GroupV2ReadRefused(e.message ?: "") }
    private fun reply(o: JSONObject, expect: String): JSONObject {
        val t = o.opt("t")
        if (t == "error") { val e = o.opt("error"); throw if (e is String && ERROR_TEXT.matches(e)) GroupV2ReadRefused(e) else GroupV2ReadFailure("reply") }
        need(t == expect, "reply")
        return o
    }
    private inline fun <T> wire(block: () -> T): T =
        try { block() } catch (e: DeviceIdentityException) { throw GroupV2ReadFailure("wire:" + e.code) } catch (_: org.json.JSONException) { throw GroupV2ReadFailure("reply") }

    private fun rosterPage(r: JSONObject, group: Long, pinned: GroupRosterPin?, after: Long): UntrustedGroupRosterPage {
        exact(r, setOf("t", "group", "state", "revisions", "next", "departures", "contexts"), "reply", dispatcher = true)
        need(int(r, "group", 1, MAX_SAFE, "group") == group, "group")
        val state = state(r.opt("state"))
        if (pinned != null) need(pinned.revision <= state.revision, "pin")   // the server refuses a pin it does not hold
        val arr = r.opt("revisions"); need(arr is JSONArray && arr.length() <= PAGE_REVISIONS, "revisions"); arr as JSONArray
        val revisions = ArrayList<UntrustedRosterRevision>(arr.length()); var measured = 0L
        for (i in 0 until arr.length()) {
            val (item, size) = revision(arr.opt(i), group)
            need(item.revision == after + 1 + i && item.revision <= state.revision, "cursor")
            val previous = revisions.lastOrNull()
            if (previous != null) need(item.roster.parent!!.digest == previous.roster.sha256, "chain")
            else if (pinned != null && item.revision == pinned.revision + 1) need(item.roster.parent!!.digest == pinned.digest, "pin")
            if (pinned != null && item.revision == pinned.revision) need(item.roster.sha256 == pinned.digest, "pin")
            if (item.revision == 1L) need(item.roster.sha256 == state.genesis, "genesis")
            measured += size; need(measured <= PAGE_BYTES, "page"); revisions += item
        }
        // Same measure as server JSON.stringify(item): keys, routing fields, strings and JSON escaping.
        need(measured <= PAGE_BYTES, "page")
        val head = revisions.lastOrNull()
        val complete = head != null && head.revision == state.revision
        // An empty page is legitimate only when the cursor IS the head; a cursor past the head is a refusal, never "nothing new".
        if (head == null) need(after == state.revision, "cursor")
        val next = r.opt("next")
        if (complete || head == null) need(next === JSONObject.NULL, "next")
        else need(int(exact(next, setOf("afterRevision"), "next"), "afterRevision", 1, GroupRosterV2Wire.MAX_REVISION, "next") == head?.revision, "next")
        if (!complete) {
            need(r.opt("departures") === JSONObject.NULL && r.opt("contexts") === JSONObject.NULL, "tail")
            return UntrustedGroupRosterPage(group, after, state, revisions, if (head == null) null else head.revision, null, null)
        }
        head!!
        need(head.roster.sha256 == state.digest && head.roster.owner == state.owner, "state")
        // The server lets only active members read, or the members AT the close (status 'closed'): either way a head member.
        need(ownerAccount in head.roster.members, "reader")
        val contexts = contexts(r.opt("contexts"), state)
        val rawDepartures = r.opt("departures")
        val departures = if (rawDepartures === JSONObject.NULL) null else departures(rawDepartures, group, state, contexts)
        if (state.status == "closed") {
            // closeGroup marks every active membership 'closed' and consumes the whole queue in the same transaction.
            need(contexts.isEmpty() && departures == null, "closed")
        } else {
            need(head.roster.op.kind != "close", "closed")
            // Open group: the active memberships are exactly the head's members (pending departures stay active until their batch).
            need(contexts.map { it.account }.toSet() == head.roster.members.toSet(), "contexts")
            if (departures != null) need(state.departureRevision >= 1, "departures")
        }
        return UntrustedGroupRosterPage(group, after, state, revisions, null, departures, contexts)
    }

    private fun state(v: Any?): UntrustedGroupState {
        val o = exact(v, setOf("revision", "digest", "genesis", "owner", "status", "departureRevision", "closedAt"), "state")
        val status = o.opt("status"); need(status == "open" || status == "closed", "state")
        val closedAt = if (o.opt("closedAt") === JSONObject.NULL) null else int(o, "closedAt", 0, MAX_SAFE, "state")
        need((status == "closed") == (closedAt != null), "state")
        val s = UntrustedGroupState(int(o, "revision", 1, GroupRosterV2Wire.MAX_REVISION, "state"), str(o, "digest", HEX_32, "state"),
            str(o, "genesis", HEX_32, "state"), str(o, "owner", KEY_32, "state"), status as String, int(o, "departureRevision", 0, MAX_SAFE, "state"), closedAt)
        need(s.revision != 1L || s.digest == s.genesis, "state")
        return s
    }

    /** One revision and its complete JSON.stringify-equivalent UTF-8 count (server page bound). */
    private fun revision(v: Any?, group: Long): Pair<UntrustedRosterRevision, Long> {
        val o = exact(v, setOf("revision", "bytes", "sig", "signer", "evidence", "acceptedAt"), "revision")
        val revision = int(o, "revision", 1, GroupRosterV2Wire.MAX_REVISION, "revision")
        val text = o.opt("bytes"); need(text is String, "revision"); text as String
        val bytes = utf8(text, GroupRosterV2Wire.MAX_ROSTER_BYTES, "revision")
        val sig = str(o, "sig", SIG_64, "revision")
        val acceptedAt = int(o, "acceptedAt", 0, MAX_SAFE, "revision")
        val s = exact(o.opt("signer"), setOf("account", "device", "epoch"), "signer")
        val account = str(s, "account", KEY_32, "signer"); val device = str(s, "device", ID_16, "signer"); val epoch = int(s, "epoch", 1, MAX_EPOCH, "signer")
        val e = exact(o.opt("evidence"), setOf("cert", "certSig", "list", "listSig", "listRevision"), "evidence")
        val certText = e.opt("cert"); val listText = e.opt("list"); need(certText is String && listText is String, "evidence")
        val certBytes = utf8(certText as String, DeviceIdentity.MAX_BYTES, "evidence"); val listBytes = utf8(listText as String, DeviceIdentity.MAX_LIST_BYTES, "evidence")
        val certSig = str(e, "certSig", SIG_64, "evidence"); val listSig = str(e, "listSig", SIG_64, "evidence")
        val listRevision = int(e, "listRevision", 1, MAX_EPOCH, "evidence")
        // Structural parses of the exact received bytes; nothing is re-serialized and nothing is verified.
        val roster = GroupRosterV2Wire.parseRoster(bytes)
        need(roster.server == server && roster.group == group && roster.revision == revision, "scope")
        need(roster.from.account == account && roster.from.device == device && roster.from.epoch == epoch, "signer")
        val cert = DeviceIdentity.parseCertificate(certBytes); val list = DeviceIdentity.parseDeviceList(listBytes)
        need(cert.server == server && cert.account == account && cert.device == device && cert.epoch == epoch, "evidence")
        need(list.server == server && list.account == account && list.revision == listRevision, "evidence")
        val size = jsonByteSize(o)
        return UntrustedRosterRevision(revision, text, sig, roster, UntrustedSignerEvidence(certText, certSig, listText, listSig, listRevision, cert, list), acceptedAt) to size
    }

    private fun contexts(v: Any?, state: UntrustedGroupState): List<UntrustedMembershipContext> {
        need(v is JSONArray && v.length() <= GroupRosterV2Wire.MAX_MEMBERS, "contexts"); v as JSONArray
        val list = (0 until v.length()).map { i ->
            val c = exact(v.opt(i), setOf("account", "since", "lifecycle"), "contexts")
            UntrustedMembershipContext(str(c, "account", KEY_32, "contexts"), int(c, "since", 1, state.revision, "contexts"), str(c, "lifecycle", ID_16, "contexts"))
        }
        need(list.map { it.account }.toSet().size == list.size, "contexts")
        return list
    }

    /** selectedBatch() of server/group-v2.js: {kind, subject, proofs, seqs}; each proof is bound to its subject's context. */
    private fun departures(v: Any?, group: Long, state: UntrustedGroupState, contexts: List<UntrustedMembershipContext>): UntrustedDepartureBatch {
        val o = exact(v, setOf("kind", "subject", "proofs", "seqs"), "departures")
        val kind = o.opt("kind"); need(kind == "exit" || kind == "deletion", "departures"); kind as String
        val subjectArr = o.opt("subject"); val proofArr = o.opt("proofs"); val seqArr = o.opt("seqs")
        need(subjectArr is JSONArray && proofArr is JSONArray && seqArr is JSONArray, "departures")
        subjectArr as JSONArray; proofArr as JSONArray; seqArr as JSONArray
        val n = subjectArr.length()
        need(n in 1..GroupRosterV2Wire.MAX_SUBJECT && proofArr.length() == n && seqArr.length() == n, "departures")
        val subject = (0 until n).map { val a = subjectArr.opt(it); need(a is String && KEY_32.matches(a), "departures"); a as String }
        need(subject.zipWithNext().all { (a, b) -> GroupRosterV2Wire.compareKeyBytes(a, b) < 0 } && state.owner !in subject, "departures")
        val seqs = (0 until n).map { val x = seqArr.opt(it); need(x is Int || x is Long, "departures"); (x as Number).toLong().also { s -> need(s in 1..MAX_SAFE, "departures") } }
        need(seqs.zipWithNext().all { (a, b) -> a < b }, "departures")   // acceptance order, independent of the subject order
        val byAccount = contexts.associateBy { it.account }
        val proofs = subject.mapIndexed { i, account ->
            val ctx = byAccount[account] ?: fail("departures")
            if (kind == "exit") exitProof(proofArr.opt(i), group, account, ctx) else deletionProof(proofArr.opt(i), account, ctx)
        }
        if (kind == "deletion") need(proofs.map { it.seq }.toSet() == seqs.toSet(), "departures")
        return UntrustedDepartureBatch(kind, subject, proofs, seqs)
    }
    private fun exitProof(v: Any?, group: Long, account: String, ctx: UntrustedMembershipContext): RosterProof {
        val p = exact(v, setOf("kind", "statement", "sig"), "proof")
        need(p.opt("kind") == "exit", "proof")
        val statement = str(p, "statement", STATEMENT_B64, "proof"); val sig = str(p, "sig", SIG_64, "proof")
        val decoded = try { android.util.Base64.decode(statement, B64_URL) } catch (_: IllegalArgumentException) { fail("proof") }
        need(decoded.size <= GroupRosterV2Wire.MAX_STATEMENT_BYTES && android.util.Base64.encodeToString(decoded, B64_URL) == statement, "proof")
        val st = GroupRosterV2Wire.parseExitStatement(decoded)
        need(st.server == server && st.group == group && st.account == account && st.lifecycle == ctx.lifecycle && st.since == ctx.since, "proof")
        return RosterProof("exit", statement = statement, sig = sig)
    }
    private fun deletionProof(v: Any?, account: String, ctx: UntrustedMembershipContext): RosterProof {
        val p = exact(v, setOf("kind", "account", "lifecycle", "eventId", "seq"), "proof")
        need(p.opt("kind") == "deletion" && str(p, "account", KEY_32, "proof") == account, "proof")
        val lifecycle = str(p, "lifecycle", ID_16, "proof"); need(lifecycle == ctx.lifecycle, "proof")
        return RosterProof("deletion", account = account, lifecycle = lifecycle, eventId = str(p, "eventId", ID_16, "proof"), seq = int(p, "seq", 1, MAX_SAFE, "proof"))
    }

    private fun envelopeRow(v: Any?, device: String): UntrustedGroupEnvelopeRow {
        val o = exact(v, setOf("id", "group", "envelope", "sig", "from", "created", "expiresAt"), "envelope")
        val id = int(o, "id", 1, MAX_SAFE, "envelope"); val group = int(o, "group", 1, MAX_SAFE, "envelope")
        val text = o.opt("envelope"); need(text is String, "envelope"); text as String
        val bytes = utf8(text, GroupV2Wire.MAX_ENVELOPE_BYTES, "envelope")
        val sig = str(o, "sig", SIG_64, "envelope")
        val created = int(o, "created", 0, MAX_SAFE, "envelope"); val expiresAt = int(o, "expiresAt", 0, MAX_SAFE, "envelope")
        need(expiresAt > created, "envelope")
        val f = exact(o.opt("from"), setOf("account", "device", "epoch"), "from")
        val account = str(f, "account", KEY_32, "from"); val fromDevice = str(f, "device", ID_16, "from"); val epoch = int(f, "epoch", 1, MAX_SAFE, "from")
        need(!(account == ownerAccount && fromDevice == device), "from")   // the sending device is never its own recipient
        val env = GroupV2Wire.parseEnvelope(bytes)
        need(env.server == server && env.group == group && env.from.account == account && env.from.device == fromDevice && env.from.epoch == epoch, "route")
        return UntrustedGroupEnvelopeRow(id, group, account, fromDevice, epoch, text, sig, env, created, expiresAt)
    }

    // ---- strict helpers: integers are Int/Long only, strings are matched whole, objects carry exactly their keys ----
    private fun fail(code: String): Nothing = throw GroupV2ReadFailure(code)
    private fun need(ok: Boolean, code: String) { if (!ok) fail(code) }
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
    private fun text(o: JSONObject, k: String, max: Int, code: String): String {
        val v = o.opt(k); need(v is String, code); utf8(v as String, max, code).fill(0); return v
    }
    /** Exact UTF-8 of a received string; an unpaired surrogate is refused, never replaced by '?'. */
    private fun utf8(s: String, max: Int, code: String): ByteArray {
        need(s.isNotEmpty() && s.length <= max, code)   // UTF-8 never has fewer bytes than UTF-16 units
        val buf = try {
            Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(s))
        } catch (_: CharacterCodingException) { fail(code) }
        val b = ByteArray(buf.remaining()).also { buf.get(it) }
        need(b.size <= max, code)
        return b
    }

    companion object {
        /** Byte count of the supported JSON values, matching JS JSON.stringify without allocating
         * another serialized copy. '/' stays literal (Android JSONObject.toString escapes it).
         * Signed strings were strictly parsed first; reject unsupported/cyclic/deep shapes. */
        internal fun jsonByteSize(value:Any?,depth:Int=0):Long {
            if(depth>8)throw GroupV2ReadFailure("page")
            fun quoted(s:String):Long {
                var size=2L;var i=0
                while(i<s.length) {
                    val c=s[i].code
                    size+=when {
                        c==34 || c==92 -> 2
                        c==8 || c==9 || c==10 || c==12 || c==13 -> 2
                        c<32 -> 6
                        c<128 -> 1
                        c<2048 -> 2
                        c in 0xD800..0xDBFF -> {
                            if(i+1>=s.length || s[i+1].code !in 0xDC00..0xDFFF)throw GroupV2ReadFailure("page")
                            i++;4
                        }
                        c in 0xDC00..0xDFFF -> throw GroupV2ReadFailure("page")
                        else -> 3
                    }
                    i++
                }
                return size
            }
            return when(value) {
                null,JSONObject.NULL -> 4L
                is String -> quoted(value)
                is Int,is Long -> value.toString().length.toLong()
                is Boolean -> if(value)4L else 5L
                is JSONObject -> {
                    val keys=value.keys().asSequence().toList()
                    2L+maxOf(0,keys.size-1)+keys.sumOf { quoted(it)+1+jsonByteSize(value.opt(it),depth+1) }
                }
                is JSONArray -> 2L+maxOf(0,value.length()-1)+(0 until value.length()).sumOf { jsonByteSize(value.opt(it),depth+1) }
                else -> throw GroupV2ReadFailure("page")
            }
        }
        const val PAGE_REVISIONS = 16      // server/group-v2.js LIMITS.pageRevisions
        const val PAGE_BYTES = 262144      // server/group-v2.js LIMITS.pageBytes
        const val FETCH_LIMIT = 100        // server/group-v2-queue.js PAGE_LIMIT
        private const val MAX_SAFE = 9007199254740991L
        private const val MAX_EPOCH = 1_000_000_000L
        private val KEY_32 = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
        private val ID_16 = Regex("[A-Za-z0-9_-]{21}[AQgw]")
        private val HEX_32 = Regex("[0-9a-f]{64}")
        private val SIG_64 = Regex("[A-Za-z0-9_-]{85}[AQgw]")
        private val STATEMENT_B64 = Regex("[A-Za-z0-9_-]{1,1024}")
        private val ERROR_TEXT = Regex("[\\x20-\\x7e]{1,200}")
        private const val B64_URL = android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
    }
}
