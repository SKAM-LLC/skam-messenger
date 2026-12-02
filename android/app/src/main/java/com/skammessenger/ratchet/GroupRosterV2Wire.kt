package com.skammessenger.ratchet

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * Kotlin counterpart of public/js/group-roster-v2.js (GROUP-ROSTER-V2-FORMAT-PROPOSAL revision 3 as fixed by
 * review round 3): the signed membership revision, the voluntary-exit statement, the invitation control, the
 * structural transition rules and the departure-batch selection. Same rules as [GroupV2Wire]: canonical bytes
 * (builder key order, no whitespace, no escapes), exact bytes signed and verified BEFORE parsing
 * ([DeviceIdentity.verify] under [ROSTER_DOMAIN] with the author's DEVICE key, [EXIT_DOMAIN] with the departing
 * ACCOUNT key), error codes identical to the JavaScript module so the shared vectors line up. A structurally
 * parsed roster is NOT an accepted roster: authority, membership context, invitations and the server CAS are
 * checked separately; this object signs and hashes nothing.
 * Administrators (GROUP-V2-ADMINS-IMPLEMENTATION-2026-10-05): optional roster keys `admins` (absent iff empty) and
 * `info` (absent iff never set) after `members`; kinds `admin`/`unadmin` (owner only) and `info` (owner or
 * administrator of the parent); departures and transfer drop the subject's role in the same transition. The
 * name/photo document ([GroupInfo]) is bound by the roster's `info` digest and is not signed itself.
 */
internal data class RosterProof(val kind: String, val invitationId: String? = null, val statement: String? = null, val sig: String? = null,
    val account: String? = null, val lifecycle: String? = null, val eventId: String? = null, val seq: Long? = null)
internal data class RosterOp(val kind: String, val subject: List<String>, val proofs: List<RosterProof>)
internal data class RosterParent(val revision: Long, val digest: String)
internal class GroupRoster(
    val server: String, val group: Long, val revision: Long, val parent: RosterParent?, val from: SenderDevice, val op: RosterOp,
    val owner: String, val members: List<String>, val issued: String, val bytes: ByteArray, val sha256: String,
    val admins: List<String> = emptyList(), val info: String? = null,
)
internal class ExitStatement(val server: String, val group: Long, val account: String, val lifecycle: String, val since: Long, val notBefore: Long, val opId: String, val issued: String, val bytes: ByteArray)
internal class InviteControl(val server: String, val group: Long, val genesis: String, val from: SenderDevice, val toAccount: String, val invitationId: String, val issued: String, val bytes: ByteArray)
/** The root of a group (its genesis digest and first owner) and the cards [from]'s account joined it by, from one of that
 * account's devices to another ([GroupRosterV2Wire.parseMemberControl]). */
internal class MemberControl(val server: String, val group: Long, val from: SenderDevice, val genesis: String, val owner: String,
    val invitations: List<InviteControl>, val issued: String, val bytes: ByteArray) {
    fun wipe() { bytes.fill(0); invitations.forEach { it.bytes.fill(0) } }
}
internal data class ExitContext(val server: String, val group: Long, val account: String, val lifecycle: String, val since: Long, val parentRevision: Long, val owner: String)
internal data class Membership(val members: List<String>, val owner: String, val admins: List<String> = emptyList(), val info: String? = null)
internal data class GroupPhoto(val id: String, val key: String, val mime: String, val width: Int, val height: Int, val bytes: Long)
internal class GroupInfo(val server: String, val group: Long, val name: String, val photo: GroupPhoto?, val nonce: String, val bytes: ByteArray)
/** One effective pending departure of one membership (`lifecycle` + `since` identify the membership). */
internal data class Departure(val seq: Long, val account: String, val ground: String, val lifecycle: String = "", val since: Long = 0, val proof: RosterProof? = null)
internal data class DepartureBatch(val kind: String, val entries: List<Departure>)

internal object GroupRosterV2Wire {
    const val ROSTER_DOMAIN = "SKAM-group-roster-v2:"
    const val EXIT_DOMAIN = "SKAM-group-exit-v2:"
    const val INVITE_CONTROL = "group-invite"
    const val MAX_ROSTER_BYTES = 32768
    const val MAX_STATEMENT_BYTES = 768
    const val MAX_INVITE_BYTES = 4096
    const val MAX_MEMBERS = 200
    const val MAX_SUBJECT = 16
    const val BATCH = 16
    const val MAX_REVISION = 1_000_000_000L
    const val MAX_SAFE = 9007199254740991L
    const val MAX_INFO_BYTES = 1024
    const val MAX_NAME = 60
    const val MAX_PHOTO_BYTES = 102400L
    val KINDS = listOf("create", "add", "remove", "exit", "deletion", "transfer", "rekey", "close", "admin", "unadmin", "info")
    val PROOF_KINDS = mapOf("add" to "invite", "exit" to "exit", "deletion" to "deletion")

    private val KEY_32 = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID_16 = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val HEX_32 = Regex("[0-9a-f]{64}")
    // ASCII digits only, as the vault stores them (IdShape.ISO) - ICU's \d let other digits
    // through, and a signed card with them then failed at storage and stopped the intake at it on every pass.
    private val ISO_UTC = com.skammessenger.history.IdShape.ISO
    private val ORIGIN = Regex("https://[a-z0-9][a-z0-9.-]{0,252}(:[1-9][0-9]{1,4})?")
    private val B64URL_64 = Regex("[A-Za-z0-9_-]{85}[AQgw]")
    private val STATEMENT_B64 = Regex("[A-Za-z0-9_-]{1,1024}")
    /** A group name needs no JSON escaping (identical bytes in JS and Kotlin): no C0/DEL/C1 controls, no '"' or '\'. */
    private val NAME_FORBIDDEN = Regex("[\\u0000-\\u001f\\u007f-\\u009f\"\\\\]")
    private const val B64_FLAGS = android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP

    private fun fail(code: String): Nothing = throw DeviceIdentityException(code)
    private fun need(ok: Boolean, code: String) { if (!ok) fail(code) }
    private fun b64(s: String): ByteArray = android.util.Base64.decode(s, B64_FLAGS)
    private fun toB64(b: ByteArray): String = android.util.Base64.encodeToString(b, B64_FLAGS)
    private fun q(s: String) = "\"" + s + "\""
    private fun arr(items: List<String>) = items.joinToString(",", "[", "]") { q(it) }

    /** Unsigned lexicographic order of the DECODED 32-byte keys (never base64 string order). */
    fun compareKeyBytes(a: String, b: String): Int {
        val x = b64(a); val y = b64(b)
        for (i in 0 until 32) { val d = (x[i].toInt() and 255) - (y[i].toInt() and 255); if (d != 0) return if (d < 0) -1 else 1 }
        return 0
    }
    fun sortKeys(keys: List<String>): List<String> = keys.sortedWith { a, b -> compareKeyBytes(a, b) }
    private fun isSortedUniqueKeys(keys: List<String>) = keys.withIndex().all { (i, k) -> KEY_32.matches(k) && (i == 0 || compareKeyBytes(keys[i - 1], k) < 0) }

    // ---- strict JSON helpers (as GroupV2Wire; org.json is lenient, so the canonical comparison is the real gate) ----
    private fun decode(bytes: ByteArray, max: Int): Pair<JSONObject, String> {
        need(bytes.isNotEmpty() && bytes.size <= max, "size")
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) { fail("utf8") }
        need(!text.startsWith('\uFEFF'), "json")                    // JSON.parse refuses a BOM; the fatal decoder keeps it in the text
        val tokener = JSONTokener(text)
        val o = try { tokener.nextValue() } catch (_: Exception) { fail("json") }
        need(tokener.nextClean() == '\u0000', "json")               // nothing but whitespace after the value
        need(o is JSONObject, "shape")
        return (o as JSONObject) to text
    }
    private fun keysExactly(o: Any?, keys: List<String>, optional: List<String> = emptyList()): JSONObject {
        need(o is JSONObject, "shape"); o as JSONObject
        val present = o.keys().asSequence().toList()
        need(keys.all { it in present } && present.all { it in keys || it in optional }, "shape")
        return o
    }
    private fun str(o: JSONObject, k: String, re: Regex, code: String): String { val v = o.opt(k); need(v is String && re.matches(v), code); return v as String }
    private fun str(o: JSONObject, k: String, iso: com.skammessenger.history.IdShape.IsoUtc, code: String): String { val v = o.opt(k); need(v is String && iso.matches(v), code); return v as String }
    private fun long(o: JSONObject, k: String, min: Long, max: Long, code: String): Long {
        val n = when (val v = o.opt(k)) {
            is Int -> v.toLong(); is Long -> v
            is Double -> if (v.isFinite() && v == Math.floor(v) && Math.abs(v) <= MAX_SAFE.toDouble()) v.toLong() else fail(code)
            else -> fail(code)
        }
        need(n in min..max, code); return n
    }
    /** Numeric equality as `===` in JavaScript (2.0 equals 2; the canonical comparison then refuses the spelling). */
    private fun isNum(v: Any?, n: Int) = v is Number && v.toDouble() == n.toDouble()
    private fun strings(a: JSONArray, code: String): List<String> = (0 until a.length()).map { val v = a.opt(it); need(v is String, code); v as String }
    private fun device(o: JSONObject): SenderDevice =
        SenderDevice(str(o, "account", KEY_32, "from"), str(o, "device", ID_16, "from"), long(o, "epoch", 1, MAX_REVISION, "from"))

    // ---- roster ----
    private fun proofText(p: RosterProof) = when (p.kind) {
        "invite" -> "{\"kind\":\"invite\",\"invitationId\":${q(p.invitationId!!)}}"
        "exit" -> "{\"kind\":\"exit\",\"statement\":${q(p.statement!!)},\"sig\":${q(p.sig!!)}}"
        "deletion" -> "{\"kind\":\"deletion\",\"account\":${q(p.account!!)},\"lifecycle\":${q(p.lifecycle!!)},\"eventId\":${q(p.eventId!!)},\"seq\":${p.seq!!}}"
        else -> "{\"kind\":${q(p.kind)}}"
    }
    private fun rosterText(server: String, group: Long, revision: Long, parent: RosterParent?, from: SenderDevice, op: RosterOp, owner: String, members: List<String>, issued: String,
                           admins: List<String>, info: String?) =
        "{\"v\":2,\"server\":${q(server)},\"group\":$group,\"revision\":$revision,\"parent\":" +
            (if (parent == null) "null" else "{\"revision\":${parent.revision},\"digest\":${q(parent.digest)}}") +
            ",\"from\":{\"account\":${q(from.account)},\"device\":${q(from.device)},\"epoch\":${from.epoch}}," +
            "\"op\":{\"kind\":${q(op.kind)},\"subject\":${arr(op.subject)},\"proofs\":${op.proofs.joinToString(",", "[", "]") { proofText(it) }}}," +
            "\"owner\":${q(owner)},\"members\":${arr(members)}" +
            (if (admins.isEmpty()) "" else ",\"admins\":${arr(admins)}") + (if (info == null) "" else ",\"info\":${q(info)}") +   // absent iff empty / never set
            ",\"issued\":${q(issued)}}"

    fun roster(server: String, group: Long, revision: Long, parent: RosterParent?, from: SenderDevice, op: RosterOp, owner: String, members: List<String>, issued: String,
               admins: List<String> = emptyList(), info: String? = null): ByteArray =
        rosterText(server, group, revision, parent, from, op, owner, members, issued, admins, info).toByteArray(Charsets.UTF_8).also { parseRoster(it) }

    private fun parseProof(v: Any?, kind: String): RosterProof {
        need(v is JSONObject && v.opt("kind") == PROOF_KINDS[kind], "proof"); val p = v as JSONObject
        return when (kind) {
            "add" -> { keysExactly(p, listOf("kind", "invitationId")); RosterProof("invite", invitationId = str(p, "invitationId", ID_16, "proof")) }
            "exit" -> {
                keysExactly(p, listOf("kind", "statement", "sig"))
                val statement = str(p, "statement", STATEMENT_B64, "proof"); val sig = str(p, "sig", B64URL_64, "proof")
                val decoded = try { b64(statement) } catch (_: IllegalArgumentException) { fail("proof") }
                need(decoded.size <= MAX_STATEMENT_BYTES && toB64(decoded) == statement, "proof")
                RosterProof("exit", statement = statement, sig = sig)
            }
            else -> {
                keysExactly(p, listOf("kind", "account", "lifecycle", "eventId", "seq"))
                RosterProof("deletion", account = str(p, "account", KEY_32, "proof"), lifecycle = str(p, "lifecycle", ID_16, "proof"), eventId = str(p, "eventId", ID_16, "proof"), seq = long(p, "seq", 1, MAX_SAFE, "proof"))
            }
        }
    }

    fun parseRoster(bytes: ByteArray): GroupRoster {
        val (o, text) = decode(bytes, MAX_ROSTER_BYTES)
        keysExactly(o, listOf("v", "server", "group", "revision", "parent", "from", "op", "owner", "members", "issued"), listOf("admins", "info"))
        val fromObj = keysExactly(o.opt("from"), listOf("account", "device", "epoch"))
        val opObj = keysExactly(o.opt("op"), listOf("kind", "subject", "proofs"))
        need(isNum(o.opt("v"), 2), "field")
        val server = str(o, "server", ORIGIN, "field")
        val group = long(o, "group", 1, MAX_SAFE, "field"); val revision = long(o, "revision", 1, MAX_REVISION, "field")
        val parent: RosterParent? = if (revision == 1L) { need(o.isNull("parent"), "parent"); null } else {
            val p = keysExactly(o.opt("parent"), listOf("revision", "digest"))
            need(long(p, "revision", 0, MAX_SAFE, "parent") == revision - 1, "parent")
            RosterParent(revision - 1, str(p, "digest", HEX_32, "parent"))
        }
        val from = device(fromObj)
        val kind = opObj.opt("kind"); need(kind is String && kind in KINDS, "kind"); kind as String
        need((kind == "create") == (revision == 1L), "kind")
        val subjectArr = opObj.opt("subject"); val proofsArr = opObj.opt("proofs")
        need(subjectArr is JSONArray && proofsArr is JSONArray, "subject")
        val subject = strings(subjectArr as JSONArray, "subject"); proofsArr as JSONArray
        need(subject.size <= MAX_SUBJECT && isSortedUniqueKeys(subject), "subject")
        when (kind) {
            "create", "rekey", "close", "info" -> need(subject.isEmpty() && proofsArr.length() == 0, "subject")
            "transfer" -> need(subject.size == 1 && proofsArr.length() == 0, "subject")
            "remove", "admin", "unadmin" -> need(subject.isNotEmpty() && proofsArr.length() == 0, "subject")
            else -> need(subject.isNotEmpty() && proofsArr.length() == subject.size, "subject")
        }
        val proofs = (0 until proofsArr.length()).map { parseProof(proofsArr.opt(it), kind) }
        if (kind == "deletion") proofs.forEachIndexed { i, p -> need(p.account == subject[i], "proof") }
        val owner = str(o, "owner", KEY_32, "owner")
        val membersArr = o.opt("members"); need(membersArr is JSONArray, "members")
        val members = strings(membersArr as JSONArray, "members")
        need(members.size in 1..MAX_MEMBERS && isSortedUniqueKeys(members) && owner in members, "members")
        // Administrators: a non-empty, byte-ordered set of members other than the owner (a role never outlives membership).
        val admins: List<String> = if (!o.has("admins")) emptyList() else {
            val a = o.opt("admins"); need(a is JSONArray, "admins")
            strings(a as JSONArray, "admins").also { list -> need(list.isNotEmpty() && isSortedUniqueKeys(list) && list.all { it != owner && it in members }, "admins") }
        }
        val info: String? = if (!o.has("info")) null else str(o, "info", HEX_32, "info")
        need(kind != "info" || info != null, "info")
        val issued = str(o, "issued", ISO_UTC, "field")
        val op = RosterOp(kind, subject, proofs)
        need(rosterText(server, group, revision, parent, from, op, owner, members, issued, admins, info) == text, "canonical")
        return GroupRoster(server, group, revision, parent, from, op, owner, members, issued, bytes.copyOf(), DeviceIdentity.sha256Hex(bytes), admins, info)
    }

    /** Accounts allowed to sign an `info` transition from this (parent) roster: the owner and the administrators of a group that is not closed. */
    fun canEditInfo(roster: GroupRoster, account: String): Boolean = roster.op.kind != "close" && (account == roster.owner || account in roster.admins)

    /**
     * Expected `{members, owner, admins, info}` after applying `op` to the parent; 'transition'/'authority' for anything the
     * operation does not permit. Roles are judged against the PARENT: an administrator demoted or removed at revision r cannot
     * sign an `info` whose parent is r or later.
     */
    fun expectedMembers(parent: GroupRoster?, roster: GroupRoster): Membership {
        val op = roster.op; val from = roster.from
        if (op.kind == "create") { need(parent == null && roster.owner == from.account, "transition"); return Membership(listOf(roster.owner), roster.owner, emptyList(), roster.info) }
        need(parent != null, "transition"); parent!!
        val members = parent.members; val owner = parent.owner; val admins = parent.admins; val info = parent.info
        need(from.account in members, "transition")   // the author is a member of the PARENT (survivors sign departures)
        return when (op.kind) {
            // inviting/adding is the owner's discretionary power (GROUP-V2-SERVER-DESIGN §12); membership or an admin role grants none of it
            "add" -> {
                need(from.account == owner, "authority")
                need(op.subject.none { it in members } && members.size + op.subject.size <= MAX_MEMBERS, "transition")
                Membership(sortKeys(members + op.subject), owner, admins, info)
            }
            // An administrator removes plain members too (never the owner or another administrator).
            "remove" -> { need(from.account == owner || (from.account in admins && op.subject.none { it in admins }), "authority"); need(op.subject.all { it in members && it != owner && it != from.account }, "transition"); Membership(members.filter { it !in op.subject }, owner, admins.filter { it !in op.subject }, info) }
            // a survivor signs; nobody signs their own departure; the role leaves with the member
            "exit", "deletion" -> { need(op.subject.all { it in members && it != owner && it != from.account }, "transition"); Membership(members.filter { it !in op.subject }, owner, admins.filter { it !in op.subject }, info) }
            // the new owner is no longer listed; the former owner becomes a plain member
            "transfer" -> { need(from.account == owner && op.subject[0] in members && op.subject[0] != owner, "transition"); Membership(members, op.subject[0], admins.filter { it != op.subject[0] }, info) }
            "rekey" -> Membership(members, owner, admins, info)
            "close" -> { need(from.account == owner, "authority"); Membership(members, owner, admins, info) }
            "admin" -> {
                need(from.account == owner, "authority")
                need(op.subject.all { it in members && it != owner && it !in admins }, "transition")
                Membership(members, owner, sortKeys(admins + op.subject), info)
            }
            "unadmin" -> { need(from.account == owner, "authority"); need(op.subject.all { it in admins }, "transition"); Membership(members, owner, admins.filter { it !in op.subject }, info) }
            "info" -> {
                need(from.account == owner || from.account in admins, "authority")
                need(roster.info != null && roster.info != info, "transition")
                Membership(members, owner, admins, roster.info)
            }
            else -> fail("kind")
        }
    }

    /** Structural transition check against the parsed parent (`null` for create) and its digest; proof contents are verified separately. */
    fun checkTransition(parent: GroupRoster?, parentDigest: String?, roster: GroupRoster): Membership {
        if (roster.revision == 1L) need(parent == null && parentDigest == null, "parent")
        else need(parent != null && parent.revision == roster.revision - 1 && roster.parent!!.digest == parentDigest && parent.group == roster.group && parent.server == roster.server, "parent")
        if (parent != null) need(parent.op.kind != "close", "closed")
        val expect = expectedMembers(parent, roster)
        need(roster.owner == expect.owner && roster.members == expect.members && roster.admins == expect.admins && roster.info == expect.info, "transition")
        return expect
    }

    // ---- group name and photo (NOT signed itself: bound by the `info` digest of an accepted signed roster) ----
    private fun photoText(p: GroupPhoto?) = if (p == null) "null" else
        "{\"id\":${q(p.id)},\"key\":${q(p.key)},\"mime\":${q(p.mime)},\"width\":${p.width},\"height\":${p.height},\"bytes\":${p.bytes}}"
    /** The `photo` field of [o]: null, or a 512 x 512 JPEG of at most [MAX_PHOTO_BYTES]. */
    private fun parsePhoto(o: JSONObject): GroupPhoto? = if (o.isNull("photo")) null else {
        val p = keysExactly(o.opt("photo"), listOf("id", "key", "mime", "width", "height", "bytes"))
        val id = str(p, "id", KEY_32, "photo"); val key = str(p, "key", KEY_32, "photo")
        need(p.opt("mime") == "image/jpeg" && isNum(p.opt("width"), 512) && isNum(p.opt("height"), 512), "photo")
        GroupPhoto(id, key, "image/jpeg", 512, 512, long(p, "bytes", 1, MAX_PHOTO_BYTES, "photo"))
    }
    private fun infoText(server: String, group: Long, name: String, photo: GroupPhoto?, nonce: String) =
        "{\"v\":2,\"server\":${q(server)},\"group\":$group,\"name\":${q(name)},\"photo\":${photoText(photo)},\"nonce\":${q(nonce)}}"
    /** True when every surrogate is paired (a lone one would be replaced on encoding, differently per platform). */
    private fun wellFormed(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) { if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) return false; i += 2; continue }
            if (Character.isLowSurrogate(c)) return false
            i++
        }
        return true
    }
    fun groupInfo(server: String, group: Long, name: String, photo: GroupPhoto?, nonce: String): ByteArray {
        need(wellFormed(name), "name")
        return infoText(server, group, name, photo, nonce).toByteArray(Charsets.UTF_8).also { parseGroupInfo(it) }
    }
    fun parseGroupInfo(bytes: ByteArray): GroupInfo {
        val (o, text) = decode(bytes, MAX_INFO_BYTES)
        keysExactly(o, listOf("v", "server", "group", "name", "photo", "nonce"))
        need(isNum(o.opt("v"), 2), "field")
        val server = str(o, "server", ORIGIN, "field"); val group = long(o, "group", 1, MAX_SAFE, "field"); val nonce = str(o, "nonce", ID_16, "field")
        val name = o.opt("name")
        // wellFormed: JSON-escaped unpaired surrogates decode to lone code units; refused like in the builder and in JS
        need(name is String && name.length in 1..MAX_NAME && !NAME_FORBIDDEN.containsMatchIn(name) && wellFormed(name) && !name.startsWith(' ') && !name.endsWith(' '), "name")
        name as String
        val photo = parsePhoto(o)
        need(infoText(server, group, name, photo, nonce) == text, "canonical")
        return GroupInfo(server, group, name, photo, nonce, bytes.copyOf())
    }
    /**
     * The name/photo document an ACCEPTED roster vouches for: `digest` is the caller's SHA-256 hex of `bytes` and must equal
     * the roster's `info`; the document must name the roster's server and group.
     */
    fun groupInfoFor(roster: GroupRoster, bytes: ByteArray, digest: String): GroupInfo {
        need(roster.info != null && digest == roster.info, "info")
        val info = parseGroupInfo(bytes)
        need(info.server == roster.server && info.group == roster.group, "info")
        return info
    }

    // ---- voluntary exit statement (signed by the departing ACCOUNT key) ----
    private fun statementText(server: String, group: Long, account: String, lifecycle: String, since: Long, notBefore: Long, opId: String, issued: String) =
        "{\"v\":2,\"server\":${q(server)},\"group\":$group,\"account\":${q(account)},\"lifecycle\":${q(lifecycle)},\"since\":$since,\"notBefore\":$notBefore,\"opId\":${q(opId)},\"issued\":${q(issued)}}"
    fun exitStatement(server: String, group: Long, account: String, lifecycle: String, since: Long, notBefore: Long, opId: String, issued: String): ByteArray =
        statementText(server, group, account, lifecycle, since, notBefore, opId, issued).toByteArray(Charsets.UTF_8).also { parseExitStatement(it) }
    fun parseExitStatement(bytes: ByteArray): ExitStatement {
        val (o, text) = decode(bytes, MAX_STATEMENT_BYTES)
        keysExactly(o, listOf("v", "server", "group", "account", "lifecycle", "since", "notBefore", "opId", "issued"))
        need(isNum(o.opt("v"), 2), "field")
        val server = str(o, "server", ORIGIN, "field"); val group = long(o, "group", 1, MAX_SAFE, "field")
        val account = str(o, "account", KEY_32, "field"); val lifecycle = str(o, "lifecycle", ID_16, "field")
        val opId = str(o, "opId", ID_16, "field"); val issued = str(o, "issued", ISO_UTC, "field")
        val since = long(o, "since", 1, MAX_REVISION, "revision"); val notBefore = long(o, "notBefore", 1, MAX_REVISION, "revision")
        need(since <= notBefore, "revision")
        need(statementText(server, group, account, lifecycle, since, notBefore, opId, issued) == text, "canonical")
        return ExitStatement(server, group, account, lifecycle, since, notBefore, opId, issued, bytes.copyOf())
    }
    /** Continued authority of an accepted statement for a transition from `parentRevision` (`since` comes from the chain, never from the statement alone). */
    fun exitStatementApplies(st: ExitStatement, ctx: ExitContext): Boolean =
        st.server == ctx.server && st.group == ctx.group && st.account == ctx.account && st.lifecycle == ctx.lifecycle &&
            st.since == ctx.since && st.notBefore <= ctx.parentRevision && st.account != ctx.owner

    // ---- invitation control (Olm plaintext inside a DM v2 envelope, like group-key) ----
    private fun inviteText(server: String, group: Long, genesis: String, from: SenderDevice, toAccount: String, invitationId: String, issued: String) =
        "{\"t\":\"$INVITE_CONTROL\",\"v\":2,\"server\":${q(server)},\"group\":$group,\"genesis\":${q(genesis)},\"from\":{\"account\":${q(from.account)},\"device\":${q(from.device)},\"epoch\":${from.epoch}}," +
            "\"to\":{\"account\":${q(toAccount)}},\"invitationId\":${q(invitationId)},\"issued\":${q(issued)}}"
    fun inviteControl(server: String, group: Long, genesis: String, from: SenderDevice, toAccount: String, invitationId: String, issued: String): ByteArray =
        inviteText(server, group, genesis, from, toAccount, invitationId, issued).toByteArray(Charsets.UTF_8).also { parseInviteControl(it) }
    fun parseInviteControl(bytes: ByteArray): InviteControl {
        val (o, text) = decode(bytes, MAX_INVITE_BYTES)
        keysExactly(o, listOf("t", "v", "server", "group", "genesis", "from", "to", "invitationId", "issued"))
        val fromObj = keysExactly(o.opt("from"), listOf("account", "device", "epoch")); val to = keysExactly(o.opt("to"), listOf("account"))
        need(o.opt("t") == INVITE_CONTROL && isNum(o.opt("v"), 2), "field")
        val server = str(o, "server", ORIGIN, "field"); val group = long(o, "group", 1, MAX_SAFE, "field"); val genesis = str(o, "genesis", HEX_32, "field")
        val from = device(fromObj)
        val toAccount = str(to, "account", KEY_32, "to"); need(toAccount != from.account, "to")
        val invitationId = str(o, "invitationId", ID_16, "field"); val issued = str(o, "issued", ISO_UTC, "field")
        need(inviteText(server, group, genesis, from, toAccount, invitationId, issued) == text, "canonical")
        return InviteControl(server, group, genesis, from, toAccount, invitationId, issued, bytes.copyOf())
    }

    // ---- membership control (2026-10-07): from one of this account's devices to another, inside a DM v2 envelope to its own
    // account, the root of a group it is in and the cards it joined that group by. Native only: nothing outside the native
    // client reads it, so it has no JavaScript twin and no server rule. ----
    // ---- profile card ----
    const val PROFILE_CONTROL = "profile"
    const val MAX_PROFILE_BYTES = 4096
    private val GIFT_B64 = Regex("[A-Za-z0-9_-]{1,2731}")
    /** One account's profile card for one of its contacts or for another device of its own: the photo its phone uploaded sealed
     * (or none) and its signed gift profile (or none), from this exact device, set at [issued] (a newer card replaces an older
     * one). Whether the sender may send it (the account it names, from the device it names) is the receiver's check on the
     * envelope; the gift profile must be that same account's, signed by its key. */
    data class ProfileControl(val server: String, val from: SenderDevice, val to: String, val photo: GroupPhoto?, val issued: String,
                              val gift: GiftProfile? = null, val frame: String? = null)
    /** The avatar frame a card names - one of the design's (design/avatar-frames), nothing else. */
    val FRAME = Regex("ring-(mint|blue|violet|pink|orange|gold|red|white)|wave-[0-3]|fire-(neon|sage)|corona|prism|radar|shield|pulse|halo")
    private fun frameText(frame: String?) = if (frame == null) "" else ",\"frame\":${q(frame)}"
    /** Nothing without a gift profile (the card keeps its 2026-10-07 shape); else its key, the payload base64url-encoded so
     * the text stays canonical without escaping. */
    private fun giftText(g: GiftProfile?) = if (g == null) "" else
        ",\"gift\":{\"payload\":${q(toB64(g.payload.toByteArray(Charsets.UTF_8)))},\"sig\":${q(g.sig)}}"
    private fun profileText(c: ProfileControl) =
        "{\"t\":\"$PROFILE_CONTROL\",\"v\":2,\"server\":${q(c.server)},\"from\":{\"account\":${q(c.from.account)},\"device\":${q(c.from.device)},\"epoch\":${c.from.epoch}}," +
            "\"to\":{\"account\":${q(c.to)}},\"photo\":${photoText(c.photo)}${giftText(c.gift)}${frameText(c.frame)},\"issued\":${q(c.issued)}}"
    fun profileControl(c: ProfileControl): ByteArray = profileText(c).toByteArray(Charsets.UTF_8).also { parseProfileControl(it) }
    /** Exact and canonical; a 512 x 512 JPEG or none; a gift profile of the sending account, signed by its key, or none. */
    fun parseProfileControl(bytes: ByteArray): ProfileControl {
        val (o, text) = decode(bytes, MAX_PROFILE_BYTES)
        keysExactly(o, listOf("t", "v", "server", "from", "to", "photo", "issued"), optional = listOf("gift", "frame"))
        need(o.opt("t") == PROFILE_CONTROL && isNum(o.opt("v"), 2), "field")
        val server = str(o, "server", ORIGIN, "field")
        val from = device(keysExactly(o.opt("from"), listOf("account", "device", "epoch")))
        val to = str(keysExactly(o.opt("to"), listOf("account")), "account", KEY_32, "to")
        val gift = if (!o.has("gift")) null else {
            val g = keysExactly(o.opt("gift"), listOf("payload", "sig"))
            val encoded = str(g, "payload", GIFT_B64, "gift")
            val raw = try { b64(encoded) } catch (_: IllegalArgumentException) { fail("gift") }
            val payload = try {
                Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(raw)).toString()
            } catch (_: Exception) { fail("gift") }
            val sig = g.opt("sig") as? String ?: fail("gift")
            GiftProfile(payload, sig).also { need(GiftProfiles.valid(it, from.account), "gift") }
        }
        val frame = if (!o.has("frame")) null else str(o, "frame", FRAME, "frame")
        val control = ProfileControl(server, from, to, parsePhoto(o), str(o, "issued", ISO_UTC, "field"), gift, frame)
        need(profileText(control) == text, "canonical")
        return control
    }
    const val MEMBER_CONTROL = "group-member"
    const val MAX_MEMBER_INVITATIONS = 4
    const val MAX_MEMBER_BYTES = 8192
    private val INVITE_B64 = Regex("[A-Za-z0-9_-]{1,5462}")
    private fun memberText(server: String, group: Long, from: SenderDevice, genesis: String, owner: String, invitations: List<String>, issued: String) =
        "{\"t\":\"$MEMBER_CONTROL\",\"v\":2,\"server\":${q(server)},\"group\":$group,\"from\":{\"account\":${q(from.account)},\"device\":${q(from.device)},\"epoch\":${from.epoch}}," +
            "\"to\":{\"account\":${q(from.account)}},\"root\":{\"genesis\":${q(genesis)},\"owner\":${q(owner)}},\"invitations\":[" +
            invitations.joinToString(",") { q(it) } + "],\"issued\":${q(issued)}}"
    fun memberControl(server: String, group: Long, from: SenderDevice, genesis: String, owner: String, invitations: List<ByteArray>, issued: String): ByteArray =
        memberText(server, group, from, genesis, owner, invitations.map { toB64(it) }, issued).toByteArray(Charsets.UTF_8).also { parseMemberControl(it) }
    /** Exact and canonical; to the sender's own account only; each card for this account, this group and this genesis, at most
     * four and distinct; anyone but the first owner came in by a card. Who may send it (only this account's own other
     * devices) is the receiver's check on the envelope. */
    fun parseMemberControl(bytes: ByteArray): MemberControl {
        val (o, text) = decode(bytes, MAX_MEMBER_BYTES)
        keysExactly(o, listOf("t", "v", "server", "group", "from", "to", "root", "invitations", "issued"))
        val fromObj = keysExactly(o.opt("from"), listOf("account", "device", "epoch")); val to = keysExactly(o.opt("to"), listOf("account"))
        val root = keysExactly(o.opt("root"), listOf("genesis", "owner"))
        need(o.opt("t") == MEMBER_CONTROL && isNum(o.opt("v"), 2), "field")
        val server = str(o, "server", ORIGIN, "field"); val group = long(o, "group", 1, MAX_SAFE, "field")
        val from = device(fromObj)
        need(str(to, "account", KEY_32, "to") == from.account, "to")
        val genesis = str(root, "genesis", HEX_32, "root"); val owner = str(root, "owner", KEY_32, "root")
        val list = o.opt("invitations"); need(list is JSONArray && list.length() <= MAX_MEMBER_INVITATIONS, "invitations"); list as JSONArray
        val encoded = strings(list, "invitations")
        val invitations = encoded.map { e ->
            need(INVITE_B64.matches(e), "invitations")
            val raw = try { b64(e) } catch (_: IllegalArgumentException) { fail("invitations") }
            try {
                need(toB64(raw) == e, "invitations")
                val invite = try { parseInviteControl(raw) } catch (_: DeviceIdentityException) { fail("invitations") }
                need(invite.server == server && invite.group == group && invite.genesis == genesis && invite.toAccount == from.account, "invitations")
                invite
            } finally { raw.fill(0) }
        }
        need(invitations.map { it.invitationId }.toSet().size == invitations.size, "invitations")
        need(owner == from.account || invitations.isNotEmpty(), "invitations")
        val issued = str(o, "issued", ISO_UTC, "field")
        need(memberText(server, group, from, genesis, owner, encoded, issued) == text, "canonical")
        return MemberControl(server, group, from, genesis, owner, invitations, issued, bytes.copyOf())
    }

    // ---- departure queue: the admissible homogeneous batch (review round 2/3) ----
    /** The ground of the OLDEST pending entry and up to [BATCH] oldest entries of that ground in acceptance order; null for an empty queue. */
    fun selectDepartureBatch(queue: List<Departure>): DepartureBatch? {
        val sorted = queue.sortedBy { it.seq }
        if (sorted.isEmpty()) return null
        val kind = sorted[0].ground
        return DepartureBatch(kind, sorted.filter { it.ground == kind }.take(BATCH))
    }
    /** Subject + proofs in wire order (key bytes) for a selected batch whose entries carry their proofs. */
    fun batchToOperation(batch: DepartureBatch): RosterOp {
        val ordered = batch.entries.sortedWith { a, b -> compareKeyBytes(a.account, b.account) }
        return RosterOp(batch.kind, ordered.map { it.account }, ordered.map { it.proof ?: RosterProof(batch.kind) })
    }
    /** Queue update on a newly accepted departure: a deletion REPLACES an accepted exit of the same membership in place (same seq); a second exit is 'pending_exists'. */
    fun enqueueDeparture(queue: List<Departure>, entry: Departure): List<Departure> {
        val i = queue.indexOfFirst { it.account == entry.account && it.lifecycle == entry.lifecycle && it.since == entry.since }
        if (i < 0) return queue + entry
        if (entry.ground == "deletion" && queue[i].ground == "exit") return queue.toMutableList().also { it[i] = entry.copy(seq = queue[i].seq) }
        fail("pending_exists")
    }
}
