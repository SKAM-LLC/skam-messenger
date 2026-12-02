package com.skammessenger.ratchet

import org.json.JSONArray
import org.json.JSONObject

/** Bounded untrusted transport shape only. The flow verifies the exact signed list, its account,
 * origin, revision and source authorization in its native transaction. No certificate expansion,
 * JSON-body parsing, signature verification or authority is performed here.
 */
internal object DmV2OwnAuthorization {
    private const val MAX_REVISION = 1000000000L
    private val SIGNATURE = Regex("[A-Za-z0-9_-]{85}[AQgw]")
    private val NORMAL = setOf("t", "revision", "list", "listSig", "devices")
    private val ABSENT = setOf("t", "none")

    private fun invalid(): Nothing = throw DmV2TransportFailure("неверный ответ авторизации устройства")

    private fun exact(reply: JSONObject, required: Set<String>) {
        val keys = reply.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key != "id" && key !in required) invalid()
        }
        if (required.any { !reply.has(it) }) invalid()
    }

    /** Count strict UTF-8 bytes without allocating an encoding buffer; reject lone surrogates. */
    private fun listText(value: Any?): String {
        if (value !is String || value.length !in 1..DeviceIdentity.MAX_LIST_BYTES) invalid()
        var bytes = 0
        var index = 0
        while (index < value.length) {
            val ch = value[index++].code
            bytes += when {
                ch < 0x80 -> 1
                ch < 0x800 -> 2
                ch in 0xd800..0xdbff -> {
                    if (index >= value.length || value[index++].code !in 0xdc00..0xdfff) invalid()
                    4
                }
                ch in 0xdc00..0xdfff -> invalid()
                else -> 3
            }
            if (bytes > DeviceIdentity.MAX_LIST_BYTES) invalid()
        }
        return value
    }

    fun decodeReply(reply: JSONObject): OwnDeviceList? {
        if (reply.opt("t") != "dm_own_device_list") invalid()
        if (reply.has("none")) {
            exact(reply, ABSENT)
            val none = reply.opt("none")
            if (none !is Boolean || !none) invalid()
            return null
        }
        exact(reply, NORMAL)
        val rawRevision = reply.opt("revision")
        if (rawRevision !is Int && rawRevision !is Long) invalid()
        val revision = (rawRevision as Number).toLong()
        if (revision !in 1..MAX_REVISION) invalid()
        val list = listText(reply.opt("list"))
        val signature = reply.opt("listSig")
        if (signature !is String || signature.length != 86 || !SIGNATURE.matches(signature)) invalid()
        // The actual server returns an array, but its size, entries and cert strings are irrelevant.
        if (reply.opt("devices") !is JSONArray) invalid()
        return OwnDeviceList(revision, list, signature)
    }
}
