package com.skammessenger.ratchet

import com.skammessenger.SodiumRuntime
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * Kotlin counterpart of public/js/device-identity.js: byte-exact verification first,
 * strict parsing second, authorization by the account's device list third.
 * Error codes match the JavaScript module so vectors and tests line up.
 * Spec: docs/security/DEVICE-IDENTITY-WIRE-FORMAT-2026-10-01.md
 */
internal class DeviceIdentityException(val code: String) : RuntimeException(code)

internal class DeviceCertificate(
    val server: String, val account: String, val device: String, val epoch: Long, val signingKey: String,
    val capabilities: List<String>, val olmEd25519: String?, val olmCurve25519: String?,
    val issued: Instant, val expires: Instant, val revision: Long, val bytes: ByteArray, val sha256: String,
)
internal class DeviceListEntry(val device: String, val epoch: Long, val revision: Long, val certSha256: String, val status: String)
internal class DeviceList(val server: String, val account: String, val revision: Long, val issued: Instant, val devices: List<DeviceListEntry>, val bytes: ByteArray)
/** A DM v2 envelope (public/js/dm-v2-protocol.js parseEnvelope); [ciphertext] is base64url of the Olm message. */
internal class DmEnvelope(
    val server: String, val fromAccount: String, val fromDevice: String, val fromEpoch: Long, val toAccount: String, val toDevice: String,
    val envelopeId: String, val type: Int, val ciphertext: String, val bytes: ByteArray,
)
internal class StorageAck(
    val server: String, val account: String, val device: String, val epoch: Long, val peer: String, val peerDevice: String,
    val envelopeId: String, val logicalId: String, val revision: Long, val digest: String, val kind: String, val issued: Instant, val bytes: ByteArray,
)

internal object DeviceIdentity {
    const val MAX_BYTES = 4096 // Certificates and storage ACKs retain their wire bound.
    const val MAX_LIST_BYTES = 8192 // Up to 32 signed device-list entries.
    const val MAX_DEVICES = 32
    const val MAX_ENVELOPE_BYTES = 131072
    // The fixed shapes without a regex (history.IdShape), the free-form ones still regexes.
    private val CIPHERTEXT = com.skammessenger.history.IdShape.b64(1, Int.MAX_VALUE)
    private const val MAX_CERTIFICATE_SECONDS = 400L * 86400
    val CAPABILITIES = listOf("storage-ack-v1", "olm-v1")
    private val KEY_32 = com.skammessenger.history.IdShape.KEY_32
    private val ID_16 = com.skammessenger.history.IdShape.ID_16
    private val HEX_32 = com.skammessenger.history.IdShape.HEX_32
    private val ISO_UTC = com.skammessenger.history.IdShape.ISO
    private val ORIGIN = Regex("https://[a-z0-9][a-z0-9.-]{0,252}(:[1-9][0-9]{1,4})?")
    private val LOGICAL_ID = Regex("[A-Za-z0-9_.:-]{1,128}")
    private val ACK_KINDS = listOf("stored", "stored-locked")
    private val sodium by lazy { SodiumRuntime.instance }
    /** Shared wire-origin qualification for native first-start, before any slot is occupied. */
    fun isServerOrigin(server:String):Boolean=ORIGIN.matches(server)

    private fun fail(code: String): Nothing = throw DeviceIdentityException(code)
    private fun need(ok: Boolean, code: String) { if (!ok) fail(code) }
    private fun b64(s: String): ByteArray = android.util.Base64.decode(s, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)

    /** Ed25519 over domain + exact bytes. Never throws on malformed inputs: a bad signature is just false. */
    fun verify(domain: String, bytes: ByteArray, signatureB64: String, publicKeyB64: String): Boolean =
        verifyExact(DmV2Wire.signedInput(domain, bytes), signatureB64, publicKeyB64)

    /** Ed25519 over [message] exactly as given (it already carries its domain, e.g. [DmV2Wire.prekeyInput]). */
    fun verifyExact(message: ByteArray, signatureB64: String, publicKeyB64: String): Boolean {
        if (!SIG_64.matches(signatureB64) || !KEY_32.matches(publicKeyB64)) return false
        // A verification is a pure function of
        // its three inputs - the answer for the same bytes, signature and key is remembered (a digest of all three).
        val key = memoKey(message, signatureB64, publicKeyB64)
        synchronized(verified) { verified[key]?.let { return it } }
        val ok = try { sodium.cryptoSignVerifyDetached(b64(signatureB64), message, message.size, b64(publicKeyB64)) } catch (_: Exception) { false }
        synchronized(verified) { verified[key] = ok }
        return ok
    }
    private val SIG_64 = com.skammessenger.history.IdShape.SIG_86
    private fun <K, V> lru(size: Int) = object : LinkedHashMap<K, V>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = this.size > size
    }
    private val verified = lru<String, Boolean>(4096)
    private val certificates = lru<String, DeviceCertificate>(512)
    private val lists = lru<String, DeviceList>(512)
    private fun memoKey(message: ByteArray, vararg parts: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(message); for (p in parts) { md.update(0.toByte()); md.update(p.toByteArray(Charsets.UTF_8)) }
        return hex(md.digest())
    }
    private val HEX = "0123456789abcdef".toCharArray()
    private fun hex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) { val v = bytes[i].toInt() and 255; out[2 * i] = HEX[v ushr 4]; out[2 * i + 1] = HEX[v and 15] }
        return String(out)
    }

    fun sha256Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    /** base64url (no padding) to raw key bytes; callers pass values the parsers already validated. */
    fun decodeKey(encoded: String): ByteArray = b64(encoded)

    private fun decode(bytes: ByteArray, maxBytes: Int = MAX_BYTES): JSONObject {
        need(bytes.isNotEmpty() && bytes.size <= maxBytes, "size")
        // ASCII bytes (most signed records) are their own text; the rest strictly decoded.
        val text = try {
            com.skammessenger.history.VaultFormat.asciiText(bytes)
                ?: Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) { fail("utf8") }
        return try {
            val tokener = JSONTokener(text)
            val value = tokener.nextValue()
            need(tokener.nextClean() == '\u0000', "json") // nothing but whitespace after the single value
            value as? JSONObject ?: fail("shape")
        } catch (e: DeviceIdentityException) { throw e } catch (_: Exception) { fail("json") }
    }
    private fun keysExactly(o: JSONObject, required: List<String>, optional: List<String> = emptyList()) {
        val present = o.keys().asSequence().toSet()
        need(required.all { it in present } && present.all { it in required || it in optional }, "shape")
    }
    private fun str(o: JSONObject, key: String, re: Regex, code: String): String {
        val v = o.opt(key); need(v is String && re.matches(v), code); return v as String
    }
    private fun str(o: JSONObject, key: String, shape: com.skammessenger.history.IdShape, code: String): String {
        val v = o.opt(key); need(v is String && shape.matches(v), code); return v as String
    }
    private fun int(o: JSONObject, key: String, min: Long, max: Long, code: String): Long {
        val v = o.opt(key); need(v is Int || v is Long, code); val n = (v as Number).toLong(); need(n in min..max, code); return n
    }
    private fun time(o: JSONObject, key: String): Instant {
        val v = o.opt(key); need(v is String && ISO_UTC.matches(v), "time")
        return try { Instant.parse(v as String).also { need(it.toString() == v, "time") } } catch (_: DateTimeParseException) { fail("time") }
    }

    /** A pure function of [bytes] - the parse of the same bytes is remembered (by their digest) and handed
     * out as a copy (its own bytes array: a caller may wipe it). */
    fun parseCertificate(bytes: ByteArray): DeviceCertificate {
        val key = sha256Hex(bytes)
        val kept = synchronized(certificates) { certificates[key] } ?: parseCertificateOwned(bytes).also { synchronized(certificates) { certificates[key] = it } }
        return DeviceCertificate(kept.server, kept.account, kept.device, kept.epoch, kept.signingKey, kept.capabilities, kept.olmEd25519,
            kept.olmCurve25519, kept.issued, kept.expires, kept.revision, kept.bytes.copyOf(), kept.sha256)
    }
    private fun parseCertificateOwned(bytes: ByteArray): DeviceCertificate {
        val o = decode(bytes)
        keysExactly(o, listOf("v", "server", "account", "device", "epoch", "signingKey", "capabilities", "issued", "expires", "revision"), listOf("olm"))
        need(o.opt("v") == 2, "version")
        val server = str(o, "server", ORIGIN, "field"); val account = str(o, "account", KEY_32, "field")
        val device = str(o, "device", ID_16, "field"); val signingKey = str(o, "signingKey", KEY_32, "field")
        val epoch = int(o, "epoch", 1, 1_000_000_000, "field"); val revision = int(o, "revision", 1, 1_000_000_000, "field")
        val caps = o.opt("capabilities") as? JSONArray ?: fail("capabilities")
        need(caps.length() in 1..CAPABILITIES.size, "capabilities")
        val capabilities = (0 until caps.length()).map { caps.opt(it) as? String ?: fail("capabilities") }
        need(capabilities.all { it in CAPABILITIES } && capabilities.toSet().size == capabilities.size, "capabilities")
        need(capabilities.zipWithNext().all { (a, b) -> a < b }, "capabilities")
        val wantsOlm = "olm-v1" in capabilities
        need(o.has("olm") == wantsOlm, "olm")
        var olmEd: String? = null; var olmCurve: String? = null
        if (wantsOlm) {
            val olm = o.opt("olm") as? JSONObject ?: fail("olm")
            keysExactly(olm, listOf("ed25519", "curve25519"))
            olmEd = str(olm, "ed25519", KEY_32, "olm"); olmCurve = str(olm, "curve25519", KEY_32, "olm")
            need(olmEd != signingKey && olmEd != account, "olm")
        }
        need(signingKey != account, "field")
        val issued = time(o, "issued"); val expires = time(o, "expires")
        need(expires.isAfter(issued) && expires.epochSecond - issued.epochSecond <= MAX_CERTIFICATE_SECONDS, "validity")
        return DeviceCertificate(server, account, device, epoch, signingKey, capabilities, olmEd, olmCurve, issued, expires, revision, bytes.copyOf(), sha256Hex(bytes))
    }

    /** Like [parseCertificate], remembered by the bytes' digest and handed out with its own bytes copy. */
    fun parseDeviceList(bytes: ByteArray): DeviceList {
        val key = sha256Hex(bytes)
        val kept = synchronized(lists) { lists[key] } ?: parseDeviceListOwned(bytes).also { synchronized(lists) { lists[key] = it } }
        return DeviceList(kept.server, kept.account, kept.revision, kept.issued, kept.devices, kept.bytes.copyOf())
    }
    private fun parseDeviceListOwned(bytes: ByteArray): DeviceList {
        val o = decode(bytes, MAX_LIST_BYTES)
        keysExactly(o, listOf("v", "server", "account", "revision", "issued", "devices"))
        need(o.opt("v") == 2, "field")
        val server = str(o, "server", ORIGIN, "field"); val account = str(o, "account", KEY_32, "field")
        val revision = int(o, "revision", 1, 1_000_000_000, "field"); val issued = time(o, "issued")
        val arr = o.opt("devices") as? JSONArray ?: fail("devices")
        need(arr.length() in 1..MAX_DEVICES, "devices")
        var previous = ""
        val devices = (0 until arr.length()).map { i ->
            val d = arr.opt(i) as? JSONObject ?: fail("entry")
            keysExactly(d, listOf("device", "epoch", "revision", "certSha256", "status"))
            val device = str(d, "device", ID_16, "entry"); val epoch = int(d, "epoch", 1, 1_000_000_000, "entry")
            val rev = int(d, "revision", 1, 1_000_000_000, "entry"); val sha = str(d, "certSha256", HEX_32, "entry")
            val status = d.opt("status"); need(status == "active" || status == "revoked", "entry")
            need(device > previous, "order"); previous = device
            DeviceListEntry(device, epoch, rev, sha, status as String)
        }
        return DeviceList(server, account, revision, issued, devices, bytes.copyOf())
    }

    /** Both inputs must already be signature-verified; the caller also rejects lists below its pinned revision. */
    fun authorizeDevice(cert: DeviceCertificate, list: DeviceList) {
        need(cert.server == list.server && cert.account == list.account, "scope")
        val entry = list.devices.firstOrNull { it.device == cert.device } ?: fail("unknown-device")
        need(entry.status == "active", "revoked")
        need(entry.epoch == cert.epoch && entry.revision == cert.revision && entry.certSha256 == cert.sha256, "stale-certificate")
    }

    /**
     * Strict parse of a DM v2 envelope, same rules and codes as the JavaScript parser. Only call it
     * after the sender device's signature over these exact bytes verified.
     */
    fun parseEnvelope(bytes: ByteArray, maxCiphertext: Int = 65536): DmEnvelope =
        com.skammessenger.history.IntakeClock.spot("env") { parseEnvelopeOwned(bytes, maxCiphertext) }
    private fun parseEnvelopeOwned(bytes: ByteArray, maxCiphertext: Int): DmEnvelope {
        val o = decode(bytes, MAX_ENVELOPE_BYTES)
        keysExactly(o, listOf("v", "server", "from", "to", "envelopeId", "type", "ciphertext"))
        need(o.opt("v") == 2, "field")
        val server = str(o, "server", ORIGIN, "field")
        val from = o.opt("from") as? JSONObject ?: fail("shape"); keysExactly(from, listOf("account", "device", "epoch"))
        val to = o.opt("to") as? JSONObject ?: fail("shape"); keysExactly(to, listOf("account", "device"))
        val fromAccount = str(from, "account", KEY_32, "from"); val fromDevice = str(from, "device", ID_16, "from")
        val fromEpoch = int(from, "epoch", 1, 1_000_000_000, "from")
        val toAccount = str(to, "account", KEY_32, "to"); val toDevice = str(to, "device", ID_16, "to")
        need(!(fromAccount == toAccount && fromDevice == toDevice), "self")
        val envelopeId = str(o, "envelopeId", ID_16, "field")
        val type = o.opt("type"); need(type == 0 || type == 1, "type")
        val ciphertext = o.opt("ciphertext")
        need(ciphertext is String && CIPHERTEXT.matches(ciphertext) && ciphertext.length <= maxCiphertext, "ciphertext")
        return DmEnvelope(server, fromAccount, fromDevice, fromEpoch, toAccount, toDevice, envelopeId, type as Int, ciphertext as String, bytes.copyOf())
    }

    fun parseStorageAck(bytes: ByteArray): StorageAck {
        val o = decode(bytes)
        keysExactly(o, listOf("v", "server", "account", "device", "epoch", "peer", "peerDevice", "envelopeId", "logicalId", "revision", "digest", "kind", "issued"))
        need(o.opt("v") == 2, "field")
        val ack = StorageAck(
            str(o, "server", ORIGIN, "field"), str(o, "account", KEY_32, "field"), str(o, "device", ID_16, "field"), int(o, "epoch", 1, 1_000_000_000, "field"),
            str(o, "peer", KEY_32, "field"), str(o, "peerDevice", ID_16, "field"), str(o, "envelopeId", ID_16, "field"), str(o, "logicalId", LOGICAL_ID, "field"),
            int(o, "revision", 0, 1_000_000_000, "field"), str(o, "digest", HEX_32, "field"),
            (o.opt("kind") as? String)?.takeIf { it in ACK_KINDS } ?: fail("field"), time(o, "issued"), bytes.copyOf(),
        )
        need(!(ack.account == ack.peer && ack.device == ack.peerDevice), "self")
        return ack
    }
}
