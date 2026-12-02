package com.skammessenger.ratchet

import org.json.JSONObject
import org.json.JSONTokener
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * One device's half of a pair key for the direct link, sent to
 * one device of a contact inside the encrypted v2 envelope, like the profile card. Both halves make the key two phones use to
 * know each other nearby without telling a stranger who they are (link/LinkProof). A control of its own top-level "t": an
 * older app handles and drops it (NativeDmMessageFlow: a control it does not know is never a chat row).
 * {"t":"link-key","v":1,"server":…,"from":{"account","device","epoch"},"to":{"account","device"},"half":<32 bytes, base64url>}
 * in exactly that order; the parse refuses any other spelling. Version 2 (2026-11-06, owner: the other side is asked first)
 * adds "mode" last - the way the sender chose ("bluetooth", "wifi" or "auto"), which the other phone offers to its person.
 */
internal object LinkKeyWire {
    const val TYPE = "link-key"
    const val MAX_BYTES = 1024
    private val ORIGIN = Regex("https://[a-z0-9][a-z0-9.-]{0,252}(:[1-9][0-9]{1,4})?")
    private val KEY_32 = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID_16 = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private const val MAX_EPOCH = 9007199254740991L

    class Control(val server: String, val from: SenderDevice, val toAccount: String, val toDevice: String, val half: String,
                  val mode: String? = null)
    val MODES = setOf("bluetooth", "wifi", "auto")
    class Invalid(code: String) : RuntimeException(code)
    private fun fail(code: String): Nothing = throw Invalid(code)
    private fun need(ok: Boolean, code: String) { if (!ok) fail(code) }
    private fun q(s: String) = "\"" + s + "\""

    private fun text(c: Control) =
        "{\"t\":\"$TYPE\",\"v\":${if (c.mode == null) 1 else 2},\"server\":${q(c.server)},\"from\":{\"account\":${q(c.from.account)},\"device\":${q(c.from.device)},\"epoch\":${c.from.epoch}}," +
            "\"to\":{\"account\":${q(c.toAccount)},\"device\":${q(c.toDevice)}},\"half\":${q(c.half)}" + (c.mode?.let { ",\"mode\":${q(it)}" } ?: "") + "}"

    fun control(c: Control): ByteArray = text(c).toByteArray(Charsets.UTF_8).also { parse(it) }

    fun parse(bytes: ByteArray): Control {
        need(bytes.isNotEmpty() && bytes.size <= MAX_BYTES, "size")
        val raw = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) { fail("utf8") }
        val tokener = JSONTokener(raw)
        val o = try { tokener.nextValue() } catch (_: Exception) { fail("json") }
        need(tokener.nextClean() == '\u0000' && o is JSONObject, "json"); o as JSONObject
        val v = (o.opt("v") as? Number)?.toDouble()
        need(v == 1.0 || v == 2.0, "field")
        exactly(o, if (v == 2.0) setOf("t", "v", "server", "from", "to", "half", "mode") else setOf("t", "v", "server", "from", "to", "half"))
        need(o.opt("t") == TYPE, "field")
        val mode = if (v == 2.0) (o.opt("mode") as? String)?.takeIf { it in MODES } ?: fail("mode") else null
        val server = str(o, "server", ORIGIN)
        val from = o.opt("from") as? JSONObject ?: fail("shape")
        exactly(from, setOf("account", "device", "epoch"))
        val epoch = (from.opt("epoch") as? Number)?.toLong() ?: fail("from")
        need(epoch in 1..MAX_EPOCH, "from")
        val to = o.opt("to") as? JSONObject ?: fail("shape")
        exactly(to, setOf("account", "device"))
        val c = Control(server, SenderDevice(str(from, "account", KEY_32), str(from, "device", ID_16), epoch),
            str(to, "account", KEY_32), str(to, "device", ID_16), str(o, "half", KEY_32), mode)
        need(c.from.account != c.toAccount, "to")
        need(text(c) == raw, "canonical")
        return c
    }
    private fun exactly(o: JSONObject, keys: Set<String>) = need(o.keys().asSequence().toSet() == keys, "shape")
    private fun str(o: JSONObject, k: String, re: Regex): String { val v = o.opt(k); need(v is String && re.matches(v), k); return v as String }
}
