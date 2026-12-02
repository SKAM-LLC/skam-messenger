package com.skammessenger.ratchet

import org.json.JSONObject
import org.json.JSONTokener
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * Kotlin counterpart of public/js/group-v2-protocol.js (DEVICE-IDENTITY-WIRE-FORMAT section 7,
 * draft until jointly frozen): the signed group envelope, the key-share control carried as Olm
 * plaintext, and the group storage ACK. Bytes MUST equal the canonical form - builder key
 * order, no whitespace, no escapes - so the builders assemble the text by hand (org.json would
 * escape '/') and the parsers re-serialize what they parsed and compare. Error codes match the
 * JavaScript module so the shared vectors line up. Signatures are verified with
 * [DeviceIdentity.verify] under [ENVELOPE_DOMAIN] / [ACK_DOMAIN] BEFORE parsing.
 */
internal class GroupEnvelope(
    val server: String, val group: Long, val from: SenderDevice, val rosterRevision: Long, val rosterDigest: String,
    val session: String, val index: Long, val envelopeId: String, val logicalId: String, val revision: Long,
    val ciphertext: String, val bytes: ByteArray, val sha256: String,
)
/** [info]: base64url of the group-info document of [rosterRevision], when the sender carries it (see the JS twin). */
internal class GroupKeyControl(
    val server: String, val group: Long, val from: SenderDevice, val toAccount: String, val toDevice: String,
    val rosterRevision: Long, val rosterDigest: String, val session: String, val kind: String, val key: String,
    val fromIndex: Long, val issued: Instant, val bytes: ByteArray, val info: String? = null,
)
internal class GroupAck(
    val server: String, val account: String, val device: String, val epoch: Long, val group: Long,
    val peer: String, val peerDevice: String, val peerEpoch: Long, val envelopeId: String, val logicalId: String,
    val revision: Long, val roster: Long, val digest: String, val kind: String, val issued: Instant, val bytes: ByteArray,
)

internal object GroupV2Wire {
    const val ENVELOPE_DOMAIN = "SKAM-group-v2:"
    const val ACK_DOMAIN = "SKAM-group-ack-v2:"
    const val KEY_CONTROL = "group-key"
    const val MAX_ENVELOPE_BYTES = 131072      // the one explicit exception to the 4096-byte rule
    const val MAX_CONTROL_BYTES = 4096
    /** The decoded group-info document a key share may carry. */
    const val MAX_INFO_DOCUMENT_BYTES = 1024
    const val MAX_ACK_BYTES = 4096
    const val MAX_CIPHERTEXT_BYTES = 65536     // decoded Megolm frame handed to the adapter
    const val MIN_FRAME_BYTES = 100
    const val SESSION_KEY_BYTES = 229
    const val MEGOLM_VERSION = 0x04
    const val SESSION_KEY_VERSION = 0x02
    const val MAX_SAFE = 9007199254740991L
    val KEY_KINDS = listOf("direct")
    val ACK_KINDS = listOf("stored", "stored-locked")

    private val KEY_32 = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID_16 = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val HEX_32 = Regex("[0-9a-f]{64}")
    // ASCII digits only, as the vault stores them (IdShape.ISO) - ICU's \d let other digits
    // through, and a signed card with them then failed at storage and stopped the intake at it on every pass.
    private val ISO_UTC = com.skammessenger.history.IdShape.ISO
    private val ORIGIN = Regex("https://[a-z0-9][a-z0-9.-]{0,252}(:[1-9][0-9]{1,4})?")
    private val LOGICAL_ID = Regex("[A-Za-z0-9_.:-]{1,128}")
    private val CONTROL_TYPE = Regex("[a-z][a-z-]{0,31}")
    private val URL_RE = Regex("[A-Za-z0-9_-]+")
    private val STD_RE = Regex("[A-Za-z0-9+/]+")
    private const val URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private const val TAIL2 = "AQgw"
    private const val TAIL4 = "AEIMQUYcgkosw048"
    private const val B64_FLAGS = android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP

    private fun fail(code: String): Nothing = throw DeviceIdentityException(code)
    private fun need(ok: Boolean, code: String) { if (!ok) fail(code) }

    // ---- canonical base64 (unpadded): length % 4 != 1 and the unused trailing bits are zero ----
    private fun canonicalB64(s: String, url: Boolean): Boolean {
        if (!(if (url) URL_RE else STD_RE).matches(s)) return false
        return when (s.length % 4) { 1 -> false; 2 -> s.last() in TAIL2; 3 -> s.last() in TAIL4; else -> true }
    }
    private fun decodedLength(s: String) = s.length * 3 / 4
    private fun firstByteUrl(s: String) = ((URL_ALPHABET.indexOf(s[0]) shl 2) or (URL_ALPHABET.indexOf(s[1]) shr 4)) and 0xff

    /** vodozemac session_id: canonical standard base64 that decodes to exactly 32 bytes and re-encodes identically. */
    fun isSessionId(s: String): Boolean {
        if (s.length != 43 || !canonicalB64(s, url = false)) return false
        return try {
            val raw = android.util.Base64.decode(s, B64_FLAGS)
            raw.size == 32 && android.util.Base64.encodeToString(raw, B64_FLAGS) == s
        } catch (_: IllegalArgumentException) { false }
    }
    private fun isMegolmFrame(s: String) = canonicalB64(s, true) && decodedLength(s) in MIN_FRAME_BYTES..MAX_CIPHERTEXT_BYTES && firstByteUrl(s) == MEGOLM_VERSION
    private fun isSessionKey(s: String) = canonicalB64(s, true) && decodedLength(s) == SESSION_KEY_BYTES && firstByteUrl(s) == SESSION_KEY_VERSION
    private fun isInfoDocument(s: String) = canonicalB64(s, true) && decodedLength(s) in 1..MAX_INFO_DOCUMENT_BYTES

    // ---- strict JSON helpers ----
    private fun decode(bytes: ByteArray, max: Int): Pair<JSONObject, String> {
        need(bytes.isNotEmpty() && bytes.size <= max, "size")
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) { fail("json") }
        // A BOM is extra bytes, never whitespace (review b2a0f67); same code as the JavaScript parser.
        need(!text.startsWith('\uFEFF'), "json")
        val o = try { JSONTokener(text).nextValue() } catch (_: Exception) { fail("json") }
        need(o is JSONObject, "shape")
        return (o as JSONObject) to text
    }
    private fun keysExactly(o: JSONObject, keys: List<String>) {
        val present = o.keys().asSequence().toList()
        need(present.size == keys.size && keys.all { it in present }, "shape")
    }
    private fun str(o: JSONObject, k: String, re: Regex, code: String): String { val v = o.opt(k); need(v is String && re.matches(v), code); return v as String }
    /** Same acceptance as JavaScript's Number.isInteger: 4.2e1 is the integer 42 here and is then refused as non-canonical. */
    private fun long(o: JSONObject, k: String, min: Long, max: Long, code: String): Long {
        val n = when (val v = o.opt(k)) {
            is Int -> v.toLong()
            is Long -> v
            is Double -> if (v.isFinite() && v == Math.floor(v) && Math.abs(v) <= MAX_SAFE.toDouble()) v.toLong() else fail(code)
            else -> fail(code)
        }
        need(n in min..max, code)
        return n
    }
    private fun obj(o: JSONObject, k: String): JSONObject { val v = o.opt(k); need(v is JSONObject, "shape"); return v as JSONObject }
    private fun time(s: String): Instant {
        need(ISO_UTC.matches(s), "time")
        val t = try { Instant.parse(s) } catch (_: DateTimeParseException) { fail("time") }
        // The same cut of a fraction, without compiling a regex at each check.
        need(DeviceIdentityBuilder.time(t.toEpochMilli()) == s, "time")
        return t
    }
    /** Every string field has a restricted alphabet: nothing to escape, nothing escaped. */
    private fun q(s: String) = "\"" + s + "\""
    private fun sender(o: JSONObject): SenderDevice {
        keysExactly(o, listOf("account", "device", "epoch"))
        return SenderDevice(str(o, "account", KEY_32, "from"), str(o, "device", ID_16, "from"), long(o, "epoch", 1, MAX_SAFE, "from"))
    }

    // ---- 7.1 group envelope: signed by the SENDER DEVICE key under ENVELOPE_DOMAIN ----
    private fun envelopeText(server: String, group: Long, from: SenderDevice, rosterRevision: Long, rosterDigest: String, session: String, index: Long, envelopeId: String, logicalId: String, revision: Long, ciphertext: String) =
        "{\"v\":2,\"server\":${q(server)},\"group\":$group,\"from\":{\"account\":${q(from.account)},\"device\":${q(from.device)},\"epoch\":${from.epoch}}," +
            "\"roster\":{\"revision\":$rosterRevision,\"digest\":${q(rosterDigest)}},\"session\":${q(session)},\"index\":$index," +
            "\"envelopeId\":${q(envelopeId)},\"logicalId\":${q(logicalId)},\"revision\":$revision,\"ciphertext\":${q(ciphertext)}}"

    fun envelope(server: String, group: Long, from: SenderDevice, rosterRevision: Long, rosterDigest: String, session: String, index: Long, envelopeId: String, logicalId: String, revision: Long, ciphertext: String): ByteArray =
        envelopeText(server, group, from, rosterRevision, rosterDigest, session, index, envelopeId, logicalId, revision, ciphertext).toByteArray(Charsets.UTF_8).also { parseEnvelope(it) }

    fun parseEnvelope(bytes: ByteArray): GroupEnvelope {
        val (o, text) = decode(bytes, MAX_ENVELOPE_BYTES)
        keysExactly(o, listOf("v", "server", "group", "from", "roster", "session", "index", "envelopeId", "logicalId", "revision", "ciphertext"))
        need(o.opt("v") == 2, "field")
        val server = str(o, "server", ORIGIN, "field")
        val group = long(o, "group", 1, MAX_SAFE, "group")
        val from = sender(obj(o, "from"))
        val roster = obj(o, "roster"); keysExactly(roster, listOf("revision", "digest"))
        val rosterRevision = long(roster, "revision", 1, MAX_SAFE, "roster"); val rosterDigest = str(roster, "digest", HEX_32, "roster")
        val session = o.opt("session"); need(session is String && isSessionId(session), "session")
        val index = long(o, "index", 0, RatchetNative.U32_MAX, "index")
        val envelopeId = str(o, "envelopeId", ID_16, "field")
        val logicalId = str(o, "logicalId", LOGICAL_ID, "field"); val revision = long(o, "revision", 0, MAX_SAFE, "field")
        val ciphertext = o.opt("ciphertext"); need(ciphertext is String && isMegolmFrame(ciphertext), "ciphertext")
        need(envelopeText(server, group, from, rosterRevision, rosterDigest, session as String, index, envelopeId, logicalId, revision, ciphertext as String) == text, "canonical")
        return GroupEnvelope(server, group, from, rosterRevision, rosterDigest, session, index, envelopeId, logicalId, revision, ciphertext, bytes.copyOf(), DeviceIdentity.sha256Hex(bytes))
    }

    // ---- 7.2 key-share control: Olm PLAINTEXT inside a DM v2 envelope ----
    private fun controlText(server: String, group: Long, from: SenderDevice, toAccount: String, toDevice: String, rosterRevision: Long, rosterDigest: String, session: String, kind: String, key: String, fromIndex: Long, issued: String, info: String?) =
        "{\"t\":\"$KEY_CONTROL\",\"v\":2,\"server\":${q(server)},\"group\":$group,\"from\":{\"account\":${q(from.account)},\"device\":${q(from.device)},\"epoch\":${from.epoch}}," +
            "\"to\":{\"account\":${q(toAccount)},\"device\":${q(toDevice)}},\"roster\":{\"revision\":$rosterRevision,\"digest\":${q(rosterDigest)}}," +
            "\"session\":${q(session)},\"kind\":${q(kind)},\"key\":${q(key)},\"fromIndex\":$fromIndex,\"issued\":${q(issued)}" +
            (if (info == null) "" else ",\"info\":${q(info)}") + "}"

    fun keyControl(server: String, group: Long, from: SenderDevice, toAccount: String, toDevice: String, rosterRevision: Long, rosterDigest: String, session: String, kind: String, key: String, fromIndex: Long, issued: String, info: String? = null): ByteArray =
        controlText(server, group, from, toAccount, toDevice, rosterRevision, rosterDigest, session, kind, key, fromIndex, issued, info).toByteArray(Charsets.UTF_8).also { parseKeyControl(it) }

    /** The discriminator of a v2 Olm plaintext. Unknown values are neither a chat message nor a handled control. */
    fun controlType(bytes: ByteArray): String {
        val (o, _) = decode(bytes, MAX_ENVELOPE_BYTES)
        return str(o, "t", CONTROL_TYPE, "type")
    }

    fun parseKeyControl(bytes: ByteArray): GroupKeyControl {
        val (o, text) = decode(bytes, MAX_CONTROL_BYTES)
        val keys = listOf("t", "v", "server", "group", "from", "to", "roster", "session", "kind", "key", "fromIndex", "issued")
        keysExactly(o, if (o.has("info")) keys + "info" else keys)
        need(o.opt("t") == KEY_CONTROL, "type")
        need(o.opt("v") == 2, "field")
        val server = str(o, "server", ORIGIN, "field")
        val group = long(o, "group", 1, MAX_SAFE, "group")
        val from = sender(obj(o, "from"))
        val to = obj(o, "to"); keysExactly(to, listOf("account", "device"))
        val toAccount = str(to, "account", KEY_32, "to"); val toDevice = str(to, "device", ID_16, "to")
        need(!(from.account == toAccount && from.device == toDevice), "self")
        val roster = obj(o, "roster"); keysExactly(roster, listOf("revision", "digest"))
        val rosterRevision = long(roster, "revision", 1, MAX_SAFE, "roster"); val rosterDigest = str(roster, "digest", HEX_32, "roster")
        val session = o.opt("session"); need(session is String && isSessionId(session), "session")
        val kind = o.opt("kind"); need(kind is String && kind in KEY_KINDS, "kind")
        val key = o.opt("key"); need(key is String && isSessionKey(key), "key")
        val fromIndex = long(o, "fromIndex", 0, RatchetNative.U32_MAX, "index")
        val issuedText = o.opt("issued"); need(issuedText is String, "time"); val issued = time(issuedText as String)
        val info = if (!o.has("info")) null else (o.opt("info") as? String).also { need(it != null && isInfoDocument(it), "info") }
        need(controlText(server, group, from, toAccount, toDevice, rosterRevision, rosterDigest, session as String, kind as String, key as String, fromIndex, issuedText, info) == text, "canonical")
        return GroupKeyControl(server, group, from, toAccount, toDevice, rosterRevision, rosterDigest, session, kind, key, fromIndex, issued, bytes.copyOf(), info)
    }

    // ---- 7.3 group storage ACK: signed by the RECEIVER DEVICE key under ACK_DOMAIN ----
    private fun ackText(server: String, account: String, device: String, epoch: Long, group: Long, peer: String, peerDevice: String, peerEpoch: Long, envelopeId: String, logicalId: String, revision: Long, roster: Long, digest: String, kind: String, issued: String) =
        "{\"v\":2,\"server\":${q(server)},\"account\":${q(account)},\"device\":${q(device)},\"epoch\":$epoch,\"group\":$group,\"peer\":${q(peer)},\"peerDevice\":${q(peerDevice)},\"peerEpoch\":$peerEpoch," +
            "\"envelopeId\":${q(envelopeId)},\"logicalId\":${q(logicalId)},\"revision\":$revision,\"roster\":$roster,\"digest\":${q(digest)},\"kind\":${q(kind)},\"issued\":${q(issued)}}"

    fun ack(server: String, account: String, device: String, epoch: Long, group: Long, peer: String, peerDevice: String, peerEpoch: Long, envelopeId: String, logicalId: String, revision: Long, roster: Long, digest: String, kind: String, issued: String): ByteArray =
        ackText(server, account, device, epoch, group, peer, peerDevice, peerEpoch, envelopeId, logicalId, revision, roster, digest, kind, issued).toByteArray(Charsets.UTF_8).also { parseAck(it) }

    fun parseAck(bytes: ByteArray): GroupAck {
        val (o, text) = decode(bytes, MAX_ACK_BYTES)
        keysExactly(o, listOf("v", "server", "account", "device", "epoch", "group", "peer", "peerDevice", "peerEpoch", "envelopeId", "logicalId", "revision", "roster", "digest", "kind", "issued"))
        need(o.opt("v") == 2, "field")
        val server = str(o, "server", ORIGIN, "field")
        val account = str(o, "account", KEY_32, "field"); val device = str(o, "device", ID_16, "field"); val epoch = long(o, "epoch", 1, MAX_SAFE, "field")
        val group = long(o, "group", 1, MAX_SAFE, "group")
        val peer = str(o, "peer", KEY_32, "peer"); val peerDevice = str(o, "peerDevice", ID_16, "peer"); val peerEpoch = long(o, "peerEpoch", 1, MAX_SAFE, "peer")
        need(!(account == peer && device == peerDevice), "self")
        val envelopeId = str(o, "envelopeId", ID_16, "field"); val logicalId = str(o, "logicalId", LOGICAL_ID, "field"); val revision = long(o, "revision", 0, MAX_SAFE, "field")
        val roster = long(o, "roster", 1, MAX_SAFE, "field"); val digest = str(o, "digest", HEX_32, "field")
        val kind = o.opt("kind"); need(kind is String && kind in ACK_KINDS, "kind")
        val issuedText = o.opt("issued"); need(issuedText is String, "time"); val issued = time(issuedText as String)
        need(ackText(server, account, device, epoch, group, peer, peerDevice, peerEpoch, envelopeId, logicalId, revision, roster, digest, kind as String, issuedText) == text, "canonical")
        return GroupAck(server, account, device, epoch, group, peer, peerDevice, peerEpoch, envelopeId, logicalId, revision, roster, digest, kind, issued, bytes.copyOf())
    }

    /** What the receiver checks an ACK against once the envelope is resolved by its primary key. */
    fun ackMatchesEnvelope(ack: GroupAck, envelope: GroupEnvelope): Boolean =
        ack.server == envelope.server && ack.group == envelope.group && ack.peer == envelope.from.account && ack.peerDevice == envelope.from.device &&
            ack.peerEpoch == envelope.from.epoch && ack.envelopeId == envelope.envelopeId && ack.logicalId == envelope.logicalId &&
            ack.revision == envelope.revision && ack.roster == envelope.rosterRevision && ack.digest == envelope.sha256
}
