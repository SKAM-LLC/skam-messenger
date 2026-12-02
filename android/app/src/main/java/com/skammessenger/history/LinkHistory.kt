package com.skammessenger.history

import org.json.JSONObject

/** On a QR transfer the old phone writes its recent history rows - as its vault keeps them, files not included (the
 * new phone fetches an attachment while the server still has it) - one JSON line each, gzipped, sealed by a one-time key and
 * uploaded; the reference ({id, key, n}) goes to the new phone sealed for the link session (DeviceLink «hist»). The new phone
 * keeps that reference in memory only until the account's chats first show, then fetches the archive and writes each row
 * that is this account's own (NativeDmRuntime.importHistory). */
internal object LinkHistory {
    const val DAYS=90L
    /** At most this many rows go (the newest are kept when a chat has more). */
    const val MAX_ROWS=50_000
    private const val KEEP_MS=30*60_000L
    private var pending:Pair<String,Long>?=null
    @Synchronized fun keep(ref:String) { pending=ref to System.currentTimeMillis() }
    /** The reference once, within half an hour of the transfer. */
    @Synchronized fun take():String? { val p=pending;pending=null;return p?.takeIf { System.currentTimeMillis()-it.second<KEEP_MS }?.first }
    private fun b64(b:ByteArray)=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    /** One archive line for a kept row. */
    fun line(m:HistoryMessage):String=JSONObject().put("c",m.chat).put("l",m.logicalId).put("r",m.revision).put("t",m.timestamp)
        .put("b",b64(m.body)).toString()
    /** A group's name document as this phone holds it (the new phone keeps it only when its own pinned head names it). */
    fun infoLine(group:Long,document:ByteArray):String=JSONObject().put("gi",group).put("d",b64(document)).toString()
    /** A contact this account added, with the name it gave them (the new phone adds them again: the same permission). */
    fun contactLine(peer:String,nickname:String):String=JSONObject().put("ct",peer).put("nk",nickname.take(64)).toString()
    class Info(val group:Long,val document:ByteArray)
    class Contact(val peer:String,val nickname:String)
    /** Whatever else a line holds: a group's document or a contact (null: a row or nothing). */
    fun extra(line:String):Any? = runCatching {
        val o=JSONObject(line)
        when {
            o.has("gi") -> { val d=java.util.Base64.getUrlDecoder().decode(o.getString("d"))
                if(d.isEmpty() || d.size>16_384)null else Info(o.getLong("gi"),d) }
            o.has("ct") -> { val p=o.getString("ct");if(!Regex("^[A-Za-z0-9_-]{43}$").matches(p))null else Contact(p,o.optString("nk").take(64)) }
            else -> null
        }
    }.getOrNull()
    /** A line read back (null: not one); the body is the caller's to wipe. */
    fun row(line:String):HistoryImportRow? = runCatching {
        val o=JSONObject(line)
        if(!o.has("c"))return null
        val chat=o.getString("c");val logical=o.getString("l")
        if(!(chat.startsWith("dm:") || chat.startsWith("group:")) || chat.length>256 || logical.length>128)return null
        val body=java.util.Base64.getUrlDecoder().decode(o.getString("b"))
        if(body.isEmpty() || body.size>VaultFormat.MAX_BODY)return null
        HistoryImportRow(chat,logical,o.getLong("r"),o.getLong("t"),body)
    }.getOrNull()
}

/** One row of another phone's history to be written here (NativeDmRuntime.importHistory checks it is this account's own). */
internal class HistoryImportRow(val chat:String,val logical:String,val revision:Long,val timestamp:Long,val body:ByteArray) {
    fun wipe() { body.fill(0) }
}
