package com.skammessenger.ratchet

import org.json.JSONArray
import org.json.JSONObject

/**
 * Builders for the objects a device signs itself. Key order follows the frozen
 * document; every result is re-parsed by [DeviceIdentity] so a builder can never
 * emit what a verifier would refuse. The returned bytes are what gets signed and
 * stored: callers never re-serialize them.
 */
internal object DeviceIdentityBuilder {
    private fun utf8(o: JSONObject) = o.toString().toByteArray(Charsets.UTF_8)

    fun certificate(
        server: String, account: String, device: String, epoch: Long, signingKey: String, capabilities: List<String>,
        olmEd25519: String?, olmCurve25519: String?, issued: String, expires: String, revision: Long,
    ): ByteArray {
        val caps = capabilities.sorted()
        val o = JSONObject()
        o.put("v", 2); o.put("server", server); o.put("account", account); o.put("device", device); o.put("epoch", epoch)
        o.put("signingKey", signingKey); o.put("capabilities", JSONArray(caps))
        if ("olm-v1" in caps) o.put("olm", JSONObject().put("ed25519", olmEd25519).put("curve25519", olmCurve25519))
        o.put("issued", issued); o.put("expires", expires); o.put("revision", revision)
        return utf8(o).also { DeviceIdentity.parseCertificate(it) }
    }

    fun deviceList(server: String, account: String, revision: Long, issued: String, devices: List<DeviceListEntry>): ByteArray {
        val o = JSONObject()
        o.put("v", 2); o.put("server", server); o.put("account", account); o.put("revision", revision); o.put("issued", issued)
        val arr = JSONArray()
        for (d in devices.sortedBy { it.device }) arr.put(JSONObject().put("device", d.device).put("epoch", d.epoch).put("revision", d.revision).put("certSha256", d.certSha256).put("status", d.status))
        o.put("devices", arr)
        return utf8(o).also { DeviceIdentity.parseDeviceList(it) }
    }

    fun storageAck(
        server: String, account: String, device: String, epoch: Long, peer: String, peerDevice: String, envelopeId: String,
        logicalId: String, revision: Long, digest: String, kind: String, issued: String,
    ): ByteArray {
        val o = JSONObject()
        o.put("v", 2); o.put("server", server); o.put("account", account); o.put("device", device); o.put("epoch", epoch)
        o.put("peer", peer); o.put("peerDevice", peerDevice); o.put("envelopeId", envelopeId); o.put("logicalId", logicalId)
        o.put("revision", revision); o.put("digest", digest); o.put("kind", kind); o.put("issued", issued)
        return utf8(o).also { DeviceIdentity.parseStorageAck(it) }
    }

    /** Envelope = routing + Olm message (type exactly as sessionEncrypt reported it). */
    fun envelope(server: String, fromAccount: String, fromDevice: String, fromEpoch: Long, toAccount: String, toDevice: String, envelopeId: String, type: Int, ciphertextB64: String): ByteArray {
        require(type == 0 || type == 1) { "olm message type" }
        val o = JSONObject()
        o.put("v", 2); o.put("server", server)
        o.put("from", JSONObject().put("account", fromAccount).put("device", fromDevice).put("epoch", fromEpoch))
        o.put("to", JSONObject().put("account", toAccount).put("device", toDevice))
        o.put("envelopeId", envelopeId); o.put("type", type); o.put("ciphertext", ciphertextB64)
        return utf8(o).also { DeviceIdentity.parseEnvelope(it, ciphertextB64.length) }
    }

    /** ISO-8601 UTC seconds, the only time format the parsers accept. */
    fun time(epochMillis: Long): String {
        // What replace(Regex("\\.\\d+Z$"), "Z") did, without compiling a regex a message.
        val s = java.time.Instant.ofEpochMilli(epochMillis).toString()
        val dot = s.lastIndexOf('.')
        return if (dot >= 0 && s.endsWith("Z") && dot < s.length - 2 && (dot + 1 until s.length - 1).all { s[it] in '0'..'9' }) s.substring(0, dot) + "Z" else s
    }
}
