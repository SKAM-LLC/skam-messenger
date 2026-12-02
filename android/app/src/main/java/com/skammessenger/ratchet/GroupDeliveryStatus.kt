package com.skammessenger.ratchet

import org.json.JSONException
import org.json.JSONObject

/** One delivery-status statement of the server's online Ed25519 key (GROUP-V2-SERVER-DESIGN §10, the Kotlin twin of
 * public/js/delivery-status-v2.js): the terminal outcome of one group envelope this account sent, counts only. */
internal class DeliveryStatement(val server: String, val keyId: String, val group: Long, val from: SenderDevice, val envelopeId: String,
    val digest: String, val roster: Long, val outcome: String, val stored: Long, val revoked: Long, val expired: Long, val noDevice: Long,
    val at: String)

/** The delivery-status keys this app trusts by server origin: keyId -> raw public key (base64url). A key the server merely
 * publishes (`get_server_keys_v2`) is distribution, not trust (§10.1): only a key pinned in the app counts. A server with no
 * pinned key yet shows sent group messages with one tick only. */
internal object DeliveryStatusPins {
    private val PINNED: Map<String, Map<String, String>> = mapOf(
        // The production server's key, created at its 2026-10-08 release (artifacts/release-20261008-1, step 6).
        "https://app.skammessenger.com" to mapOf("J0rYVEF-9tY" to "mbjgJoRFE9bKDLDGodUirKrDdFx7RqLG9sJxubIzq38"))
    fun keys(server: String): Map<String, String> = PINNED[server] ?: emptyMap()
}

internal object GroupDeliveryStatus {
    const val DOMAIN = "SKAM-delivery-status-v2:"
    const val MAX_BYTES = 4096
    val OUTCOMES = setOf("delivered", "delivered-partial", "closed-after-revocation", "expired-partial")
    private val KEYS = listOf("v", "server", "keyId", "group", "from", "envelopeId", "digest", "roster", "outcome", "stored", "revoked",
        "expired", "noDevice", "at")
    private val KEY_ID = Regex("[A-Za-z0-9_-]{10}[AEIMQUYcgkosw048]")
    private val KEY_32 = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID_16 = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val HEX_32 = Regex("[0-9a-f]{64}")
    // ASCII digits only, as the vault stores them (IdShape.ISO) - ICU's \d let other digits
    // through, and a signed card with them then failed at storage and stopped the intake at it on every pass.
    private val ISO_UTC = com.skammessenger.history.IdShape.ISO
    private const val MAX_SAFE = 9007199254740991L

    /** The statement [text] when [sig] verifies under the pinned key it names ([pins]: keyId -> public key), else null. The
     * key id is read from the bytes only to choose among pinned keys; the rest is parsed after the signature verified. */
    fun verified(text: String, sig: String, pins: Map<String, String>): DeliveryStatement? {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null
        val keyId = try { JSONObject(text).opt("keyId") as? String } catch (_: JSONException) { null } ?: return null
        val key = pins[keyId] ?: return null
        if (!DeviceIdentity.verify(DOMAIN, bytes, sig, key)) return null
        return try { parse(bytes).takeIf { it.keyId == keyId } } catch (_: DeviceIdentityException) { null }
    }

    /** Exact and canonical, the outcome consistent with its counts (as delivery-status-v2.js parseDeliveryStatus). */
    fun parse(bytes: ByteArray): DeliveryStatement {
        need(bytes.isNotEmpty() && bytes.size <= MAX_BYTES, "size")
        val text = try { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() } catch (_: Exception) { fail("json") }
        val o = try { JSONObject(text) } catch (_: JSONException) { fail("json") }
        exactly(o, KEYS)
        val fromObj = o.opt("from") as? JSONObject ?: fail("from")
        exactly(fromObj, listOf("account", "device", "epoch"))
        need(int(o, "v", 2, 2) == 2L, "field")
        val server = str(o, "server", null).also { need(DeviceIdentity.isServerOrigin(it) && it.none { c -> c == '"' || c == '\\' || c < ' ' }, "field") }
        val keyId = str(o, "keyId", KEY_ID)
        val group = int(o, "group", 1, MAX_SAFE); val roster = int(o, "roster", 1, MAX_SAFE)
        val from = SenderDevice(str(fromObj, "account", KEY_32), str(fromObj, "device", ID_16), int(fromObj, "epoch", 1, MAX_SAFE))
        val envelopeId = str(o, "envelopeId", ID_16); val digest = str(o, "digest", HEX_32)
        val outcome = str(o, "outcome", null).also { need(it in OUTCOMES, "outcome") }
        val stored = int(o, "stored", 0, 1000); val revoked = int(o, "revoked", 0, 1000)
        val expired = int(o, "expired", 0, 1000); val noDevice = int(o, "noDevice", 0, 1000)
        need((outcome == "delivered") == (revoked == 0L && expired == 0L && noDevice == 0L), "outcome")
        need((outcome == "expired-partial") == (expired > 0), "outcome")
        need(outcome != "closed-after-revocation" || (revoked > 0 && expired == 0L), "outcome")
        need(outcome != "delivered-partial" || (noDevice > 0 && revoked == 0L && expired == 0L), "outcome")
        val at = str(o, "at", ISO_UTC)
        need(try { java.time.Instant.parse(at).toString() == at } catch (_: Exception) { false }, "time")
        fun q(s: String) = "\"" + s + "\""
        val canonical = "{\"v\":2,\"server\":${q(server)},\"keyId\":${q(keyId)},\"group\":$group,\"from\":{\"account\":${q(from.account)}," +
            "\"device\":${q(from.device)},\"epoch\":${from.epoch}},\"envelopeId\":${q(envelopeId)},\"digest\":${q(digest)},\"roster\":$roster," +
            "\"outcome\":${q(outcome)},\"stored\":$stored,\"revoked\":$revoked,\"expired\":$expired,\"noDevice\":$noDevice,\"at\":${q(at)}}"
        need(canonical == text, "canonical")
        return DeliveryStatement(server, keyId, group, from, envelopeId, digest, roster, outcome, stored, revoked, expired, noDevice, at)
    }

    private fun exactly(o: JSONObject, keys: List<String>) {
        val present = o.keys().asSequence().toList()
        need(present.size == keys.size && present.toSet() == keys.toSet(), "shape")
    }
    private fun str(o: JSONObject, k: String, re: Regex?): String {
        val v = o.opt(k); need(v is String && (re == null || re.matches(v)), "field"); return v as String
    }
    private fun str(o: JSONObject, k: String, iso: com.skammessenger.history.IdShape.IsoUtc): String {
        val v = o.opt(k); need(v is String && iso.matches(v), "field"); return v as String
    }
    private fun int(o: JSONObject, k: String, min: Long, max: Long): Long {
        val v = o.opt(k); need(v is Int || v is Long, "field")
        val n = (v as Number).toLong(); need(n in min..max, "field"); return n
    }
    private fun fail(code: String): Nothing = throw DeviceIdentityException(code)
    private fun need(ok: Boolean, code: String) { if (!ok) fail(code) }
}
