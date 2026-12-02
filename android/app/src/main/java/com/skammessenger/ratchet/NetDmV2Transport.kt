package com.skammessenger.ratchet

import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.NetPlugin

/**
 * [DmV2Transport] and [DmV2MessageTransport] over the app's authenticated socket ([NetPlugin.requestNative]). Strings travel
 * inside JSON and come back byte-identical after the server's JSON.parse; the signed bytes themselves
 * are never rebuilt here. A reply whose `t` is not the expected one is an unknown outcome, never a
 * success. Runs off the UI thread only (the plugin enforces it).
 */
internal class NetDmV2Transport(
    private val owner: String,
    /** One request/reply on the signed-in socket; device tests pass their own socket, the app passes NetPlugin. */
    private val request: (JSONObject) -> JSONObject = { payload -> (NetPlugin.active ?: throw DmV2TransportFailure("нет соединения")).requestNative(owner, payload) },
) : DmV2Transport, DmV2MessageTransport, DmV2RecipientTransport, DmV2DeliveryTransport, DmContactDirectoryTransport, DmMediaTokenTransport, DmContactPermissionTransport, NativePushRouteTransport,
    GroupV2Requests, PushPreviewTransport {
    /** Native-only group transports reuse this EXACT captured closure, without enrollment's protocol field.
     * Their outputs are structurally parsed UNTRUSTED data; storage/chain authority is separate. */
    override fun groupReads(server:String)=GroupV2ReadTransport(owner,server,request)
    override fun groupOutcomes(server:String)=GroupV2OutcomeReadTransport(owner,server,request)
    override fun groupWrites(server:String)=GroupV2WriteTransport(owner,server,request)
    private fun call(payload: JSONObject, expect: String): JSONObject {
        val reply = request(payload.put("protocol", 2))
        if (reply.optString("t") != expect) throw DmV2TransportFailure("неожиданный ответ сервера: " + reply.optString("t"))
        return reply
    }
    /** Bound signed list text in UTF-8 bytes before returning an untrusted transport shape. */
    private fun listText(o: JSONObject): String {
        val value = o.get("list")
        if (value !is String || value.isEmpty() ||
            value.toByteArray(Charsets.UTF_8).size > DeviceIdentity.MAX_LIST_BYTES)
            throw DmV2TransportFailure("неверное поле списка устройств")
        return value
    }
    override fun mediaToken():Pair<String,Long> {
        val reply=call(JSONObject().put("t","media_token"),"media_token")
        val token=reply.opt("token") as? String ?: throw DmV2TransportFailure("invalid media token")
        if(token.isEmpty() || token.length>256 || reply.opt("authorization")!="bearer")throw DmV2TransportFailure("invalid media token")
        return token to ((reply.opt("ttlMs") as? Number)?.toLong() ?: 0L)
    }
    override fun lookupContact(peer:String):DmContactDisplay? = lookupContacts(listOf(peer))[peer]
    /** The server's lookup_users takes up to 500 keys; the rows come back for the known ones only, each checked exactly. */
    override fun lookupContacts(peers:List<String>):Map<String,DmContactDisplay> {
        val asked=peers.toSet()
        if(asked.isEmpty() || asked.size>LOOKUP_BATCH)throw DmV2TransportFailure("invalid display request")
        asked.forEach(DmProtocolPolicy::requirePeer)
        val reply=call(JSONObject().put("t","lookup_users").put("pubkeys",JSONArray(asked.toList())),"lookup_users")
        val rows=reply.opt("users") as? JSONArray ?: throw DmV2TransportFailure("invalid display response")
        if(rows.length()>asked.size)throw DmV2TransportFailure("invalid display response")
        val out=LinkedHashMap<String,DmContactDisplay>()
        for(i in 0 until rows.length()) {
            val row=rows.opt(i) as? JSONObject ?: throw DmV2TransportFailure("invalid display response")
            val peer=row.opt("pubkey") as? String
            if(row.keys().asSequence().toSet()!=setOf("pubkey","name","handle") || peer==null || peer !in asked || peer in out)
                throw DmV2TransportFailure("invalid display response")
            val name=row.opt("name") as? String ?: throw DmV2TransportFailure("invalid display response")
            val handle=when(val value=row.opt("handle")) {
                JSONObject.NULL->""
                is String->value
                else->throw DmV2TransportFailure("invalid display response")
            }
            out[peer]=DmContactDisplay(peer,name,handle) // Bounds/CAS checked by the namespace contact store.
        }
        return out
    }
    override fun contactPermission(peer:String):DmContactPermission =
        DmContactPermissionWire.reply(owner,peer,call(DmContactPermissionWire.readRequest(owner,peer),"contact_permission_v2"))
    override fun setContactPermission(choice:DmContactPermissionChoice):DmContactPermission =
        DmContactPermissionWire.reply(owner,choice.peer,call(DmContactPermissionWire.choiceRequest(owner,choice),"contact_permission_v2"),choice)

    // These RPCs have their own exact shape: do not add the enrollment protocol field.
    // request is the same captured authenticated native socket closure; keys never cross JS.
    override fun pushRoute(device:String,epoch:Long):NativePushRouteState =
        NativePushRouteWire.reply(owner,device,epoch,request(NativePushRouteWire.readRequest(owner,device,epoch)))
    override fun deletePushRoute(device:String,epoch:Long):NativePushRouteState =
        NativePushRouteWire.reply(owner,device,epoch,request(NativePushRouteWire.deleteRequest(owner,device,epoch)))
    override fun registerPushRoute(choice:NativePushRouteChoice):NativePushRouteState =
        NativePushRouteWire.reply(owner,choice.device,choice.epoch,
            request(NativePushRouteWire.choiceRequest(owner,choice)),choice)

    private fun item(k: PrekeyBatchItem) = JSONObject().put("id", k.id).put("curve25519", k.curve25519).put("sig", k.sig)
    private fun counters(r: JSONObject): PrekeyCounters {
        fun number(o:JSONObject,name:String,max:Long):Long {
            val raw=o.opt(name)
            if(raw !is Int && raw !is Long)throw DmV2TransportFailure("неверные счётчики ключей")
            return (raw as Number).toLong().also {
                if(it !in 0..max)throw DmV2TransportFailure("неверные счётчики ключей")
            }
        }
        val fb=r.opt("fallback")
        val key=when(fb) {
            JSONObject.NULL -> null
            is JSONObject -> (fb.opt("keyId") as? String)?.also {
                if(!Regex("[A-Za-z0-9+/_-]{1,32}").matches(it))throw DmV2TransportFailure("неверные счётчики ключей")
            } ?: throw DmV2TransportFailure("неверные счётчики ключей")
            else -> throw DmV2TransportFailure("неверные счётчики ключей")
        }
        return PrekeyCounters(number(r,"oneTimeKeys",100),number(r,"consumedRetained",9007199254740991L),key)
    }

    override fun publishDevice(certText: String, certSig: String, listText: String, listSig: String): Long =
        call(JSONObject().put("t", "publish_dm_device").put("cert", certText).put("certSig", certSig).put("list", listText).put("listSig", listSig), "dm_device_published").getLong("revision")

    override fun publishPrekeys(device: String, epoch: Long, keys: List<PrekeyBatchItem>, fallback: PrekeyBatchItem?): PrekeyCounters {
        val payload = JSONObject().put("t", "publish_dm_prekeys").put("device", device).put("epoch", epoch).put("keys", JSONArray().also { a -> keys.forEach { a.put(item(it)) } })
        if (fallback != null) payload.put("fallback", item(fallback))
        return counters(call(payload, "dm_prekeys_published"))
    }

    override fun prekeyCount(device: String, epoch: Long): PrekeyCounters =
        counters(call(JSONObject().put("t", "get_dm_prekey_count").put("device", device).put("epoch", epoch), "dm_prekey_count"))

    override fun ownDeviceList(): OwnDeviceList? {
        val r = call(JSONObject().put("t", "get_own_dm_device_list"), "dm_own_device_list")
        if (r.optBoolean("none", false)) return null
        val devices = r.optJSONArray("devices")?.let { arr -> (0 until arr.length()).map { i -> val d = arr.getJSONObject(i); OwnDeviceRecord(d.getString("device"), d.getLong("epoch"), d.getString("status"), d.getString("cert"), d.getString("certSig")) } } ?: emptyList()
        return shape { OwnDeviceList(r.getLong("revision"), listText(r), r.getString("listSig"), devices) }
    }

    /** Authorization reads only bounded signed list metadata, never certificate-array contents. */
    override fun ownAuthorizationList(): OwnDeviceList? =
        DmV2OwnAuthorization.decodeReply(call(JSONObject().put("t", "get_own_dm_device_list"), "dm_own_device_list"))

    // ---- messages (DmV2MessageTransport): shapes as server/dm-v2.js replies; anything else is an unknown outcome ----
    private inline fun <T> shape(block: () -> T): T = try { block() } catch (_: org.json.JSONException) { throw DmV2TransportFailure("неожиданный ответ сервера") }

    override fun bundle(account: String, device: String?): RawPeerBundle {
        val payload = JSONObject().put("t", "get_dm_bundle").put("account", account)
        if (device != null) payload.put("device", device)
        val r = call(payload, "dm_bundle")
        return shape {
            if (r.getString("account") != account) throw DmV2TransportFailure("ответ для другого аккаунта")
            val arr = r.getJSONArray("devices")
            RawPeerBundle(account, listText(r), r.getString("listSig"), (0 until arr.length()).map { i ->
                val d = arr.getJSONObject(i)
                val k = d.optJSONObject("oneTimeKey")
                RawBundleDevice(d.getString("device"), d.getLong("epoch"), d.getString("cert"), d.getString("certSig"),
                    k?.let { RawOneTimeKey(it.getString("id"), it.getString("curve25519"), it.getString("sig"), it.optBoolean("fallback", false)) })
            })
        }
    }

    override fun recipientDevices(account: String): RawRecipientDevices {
        val r = call(JSONObject().put("t", "get_dm_recipient_devices").put("account", account), "dm_recipient_devices")
        return shape {
            fun exact(o: JSONObject, required: Set<String>, optional: Set<String> = emptySet()) {
                val keys = o.keys().asSequence().toSet()
                if (!keys.containsAll(required) || keys.any { it !in required && it !in optional })
                    throw DmV2TransportFailure("неожиданные поля списка устройств")
            }
            fun text(o: JSONObject, field: String, max: Int): String {
                val value = o.get(field)
                if (value !is String || value.isEmpty() || value.toByteArray(Charsets.UTF_8).size > max)
                    throw DmV2TransportFailure("неверное поле списка устройств")
                return value
            }
            fun number(o: JSONObject, field: String): Long {
                val value = o.get(field)
                if (value !is Int && value !is Long) throw DmV2TransportFailure("неверное число списка устройств")
                return (value as Number).toLong().also {
                    if (it !in 1..1000000000L) throw DmV2TransportFailure("неверное число списка устройств")
                }
            }
            exact(r, setOf("t", "account", "revision", "list", "listSig", "devices"), setOf("id"))
            if (text(r, "account", 43) != account) throw DmV2TransportFailure("ответ для другого аккаунта")
            val rows = r.getJSONArray("devices")
            if (rows.length() !in 1..DeviceIdentity.MAX_DEVICES) throw DmV2TransportFailure("неверное число устройств")
            val devices = (0 until rows.length()).map { i ->
                val d = rows.getJSONObject(i)
                exact(d, setOf("device", "epoch", "cert", "certSig"))
                RawRecipientDevice(text(d, "device", 22), number(d, "epoch"), text(d, "cert", 4096), text(d, "certSig", 86))
            }
            RawRecipientDevices(account, number(r, "revision"), text(r, "list", DeviceIdentity.MAX_LIST_BYTES), text(r, "listSig", 86), devices)
        }
    }

    override fun senderIdentity(device: String, epoch: Long, msgId: Long): RawSenderIdentity {
        if (epoch !in 1..9007199254740991L || msgId !in 1..9007199254740991L) throw DmV2TransportFailure("неверный запрос идентичности")
        val r = call(JSONObject().put("t", "get_dm_sender_identity").put("device", device).put("epoch", epoch).put("msgId", msgId), "dm_sender_identity")
        return shape {
            val fields = setOf("t", "id", "msgId", "account", "device", "epoch", "list", "listSig", "cert", "certSig")
            if (r.keys().asSequence().any { it !in fields }) throw DmV2TransportFailure("неожиданные поля ответа")
            fun number(name: String): Long {
                val value = r.get(name)
                if (value !is Int && value !is Long) throw DmV2TransportFailure("неверное число в ответе")
                val n = (value as Number).toLong()
                if (n !in 1..9007199254740991L) throw DmV2TransportFailure("неверное число в ответе")
                return n
            }
            fun text(name: String, max: Int): String {
                val value = r.get(name)
                if (value !is String || value.isEmpty() || value.toByteArray(Charsets.UTF_8).size > max) throw DmV2TransportFailure("неверное поле ответа")
                return value
            }
            val receivedId = number("msgId")
            if (receivedId != msgId) throw DmV2TransportFailure("ответ для другого сообщения")
            RawSenderIdentity(receivedId, text("account", 43), text("device", 22), number("epoch"),
                text("list", DeviceIdentity.MAX_LIST_BYTES), text("listSig", 86), text("cert", 4096), text("certSig", 86))
        }
    }

    override fun storageAck(device:String,epoch:Long,msgId:Long):RawStorageAck? {
        if(!com.skammessenger.history.IdShape.ID_16.matches(device) || epoch !in 1..1000000000L ||
            msgId !in 1..9007199254740991L)throw DmV2TransportFailure("неверный запрос квитанции")
        val r=call(JSONObject().put("t","get_dm_storage_ack").put("device",device).put("epoch",epoch).put("msgId",msgId),"dm_storage_ack")
        return shape {
            fun exact(fields:Set<String>) {
                val present=r.keys().asSequence().toSet()
                if(!present.containsAll(fields) || present.any { it !in fields && it!="id" })
                    throw DmV2TransportFailure("неверные поля квитанции")
            }
            fun number(field:String,max:Long):Long {
                val raw=r.get(field)
                if(raw !is Int && raw !is Long)throw DmV2TransportFailure("неверное число квитанции")
                return (raw as Number).toLong().also {
                    if(it !in 1..max)throw DmV2TransportFailure("неверное число квитанции")
                }
            }
            fun text(field:String,max:Int):String {
                val raw=r.get(field)
                if(raw !is String || raw.isEmpty() || raw.length>max || raw.toByteArray(Charsets.UTF_8).size>max)
                    throw DmV2TransportFailure("неверное поле квитанции")
                return raw
            }
            if(number("msgId",9007199254740991L)!=msgId)throw DmV2TransportFailure("квитанция другого сообщения")
            if(r.has("ack") && r.get("ack")===JSONObject.NULL) {
                exact(setOf("t","msgId","ack"));null
            } else {
                exact(setOf("t","msgId","account","device","epoch","ack","sig","list","listSig","cert","certSig"))
                RawStorageAck(msgId,text("account",43),text("device",22),number("epoch",1000000000L),
                    text("ack",DeviceIdentity.MAX_BYTES),text("sig",86),text("list",DeviceIdentity.MAX_LIST_BYTES),
                    text("listSig",86),text("cert",DeviceIdentity.MAX_BYTES),text("certSig",86))
            }
        }
    }

    override fun send(device: String, epoch: Long, envelopeText: String, sig: String): SentReceipt {
        val r = call(JSONObject().put("t", "send_dm_v2").put("device", device).put("epoch", epoch).put("envelope", envelopeText).put("sig", sig), "dm_v2_sent")
        return shape { SentReceipt(r.getLong("msgId"), r.getLong("ts"), r.optBoolean("duplicate", false)) }
    }

    override fun sendWithPreview(device: String, epoch: Long, envelopeText: String, sig: String, preview: String): SentReceipt {
        val r = call(JSONObject().put("t", "send_dm_v2").put("device", device).put("epoch", epoch).put("envelope", envelopeText).put("sig", sig)
            .put("preview", preview), "dm_v2_sent")
        return shape { SentReceipt(r.getLong("msgId"), r.getLong("ts"), r.optBoolean("duplicate", false)) }
    }
    /** A device's keys as the server lists them (untrusted: the caller checks each signature). */
    private fun parseKeys(list: JSONArray?): List<RawPreviewKey> = if (list == null) emptyList() else (0 until minOf(list.length(), 32)).mapNotNull { i ->
        val k = list.optJSONObject(i) ?: return@mapNotNull null
        val device = k.opt("device") as? String; val epoch = (k.opt("epoch") as? Number)?.toLong()
        val statement = k.opt("statement") as? String; val sig = k.opt("sig") as? String
        if (device == null || epoch == null || statement == null || statement.length > 600 || sig == null) null
        else RawPreviewKey(device, epoch, statement, sig)
    }
    /** Keys read: kept 30 minutes (they change only when a phone takes or leaves the notifications). A refusal or no answer is
     * not kept per account (review 2026-10-25: a group's read must never turn a direct chat's previews off): a server that
     * refuses the reads is asked again after 10 minutes, one that did not answer after one. */
    private val previewKeyCache = HashMap<String, Pair<Long, List<RawPreviewKey>>>()
    @Volatile private var singleUnavailableUntil = 0L
    @Volatile private var batchUnavailableUntil = 0L
    /** The reads run here and a send waits for one at most [PREVIEW_WAIT_MS] (review 2026-10-25): a slow read never holds a
     * message back - it goes without a preview and the read, when it ends, serves the next one. */
    private val previewReader = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "skam-preview-keys").apply { isDaemon = true } }
    /** One read of a kind at a time ([what]: an account, or the batch): while it runs, a send asks no second one. */
    private val inFlight = java.util.Collections.synchronizedSet(HashSet<String>())
    private fun <T> waitShort(what: String, body: () -> T): T? {
        if (!inFlight.add(what)) return null
        return try {
            previewReader.submit(java.util.concurrent.Callable { try { body() } finally { inFlight.remove(what) } })
                .get(PREVIEW_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) { inFlight.remove(what);null } catch (_: Exception) { null }
    }
    private fun keep(account: String, keys: List<RawPreviewKey>, now: Long) = synchronized(previewKeyCache) {
        previewKeyCache[account] = now + 30 * 60_000L to keys
        if (previewKeyCache.size > 512) { val i = previewKeyCache.entries.iterator(); while (i.hasNext()) if (i.next().value.first <= now) i.remove() }
    }
    private fun kept(account: String, now: Long): List<RawPreviewKey>? = synchronized(previewKeyCache) { previewKeyCache[account]?.takeIf { now < it.first }?.second }
    override fun previewKeys(account: String): List<RawPreviewKey> {
        val now = android.os.SystemClock.elapsedRealtime()
        kept(account, now)?.let { return it }
        if (now < singleUnavailableUntil) return emptyList()
        return waitShort(account) {
            try {
                // Its own exact shape (server/push-preview-v2.js): no protocol field.
                val r = request(JSONObject().put("t", "get_push_preview_keys_v2").put("account", account))
                if (r.optString("t") != "push_preview_keys_v2" || r.optString("account") != account) emptyList()
                else parseKeys(r.optJSONArray("keys")).also { keep(account, it, now) }
            } catch (e: DmV2Refusal) {
                // This account takes no previews from this one (DM rules): kept as none; the server refusing reads: later.
                if (e.message == "Recipient restricted incoming messages" || e.message == "Interaction unavailable" || e.message == "Account not found")
                    keep(account, emptyList(), now)
                else singleUnavailableUntil = now + 10 * 60_000L
                emptyList()
            } catch (_: Exception) { singleUnavailableUntil = now + 60_000L; emptyList() }
        } ?: emptyList()
    }
    override fun previewKeysFor(accounts: List<String>): Map<String, List<RawPreviewKey>> {
        val now = android.os.SystemClock.elapsedRealtime()
        val out = HashMap<String, List<RawPreviewKey>>()
        val missing = ArrayList<String>()
        for (a in accounts) { val c = kept(a, now); if (c != null) out[a] = c else missing.add(a) }
        if (missing.isEmpty() || now < batchUnavailableUntil) return out
        val read = waitShort("batch") {
            val got = HashMap<String, List<RawPreviewKey>>()
            for (batch in missing.take(64).chunked(64)) {
                try {
                    // A group's members in one read (server/push-preview-v2.js): an account the server leaves out has none.
                    val r = request(JSONObject().put("t", "get_push_preview_keys_v2").put("accounts", JSONArray(batch)))
                    val keys = if (r.optString("t") == "push_preview_keys_v2") r.optJSONObject("keys") else null
                    if (keys == null) { batchUnavailableUntil = now + 10 * 60_000L; break }
                    for (a in batch) { val parsed = parseKeys(keys.optJSONArray(a));got[a] = parsed;keep(a, parsed, now) }
                } catch (_: DmV2Refusal) { batchUnavailableUntil = now + 10 * 60_000L;break }
                catch (_: Exception) { batchUnavailableUntil = now + 60_000L;break }
            }
            got
        }
        if (read != null) out.putAll(read)
        return out
    }
    override fun setPreviewKey(device: String, epoch: Long, statement: String, sig: String) {
        val r = request(JSONObject().put("t", "set_push_preview_key_v2").put("device", device).put("epoch", epoch).put("statement", statement).put("sig", sig))
        if (r.optString("t") != "push_preview_key_v2" || r.optString("device") != device || r.optString("outcome") != "applied")
            throw DmV2TransportFailure("неожиданный ответ сервера")
    }
    override fun deletePreviewKey(device: String, epoch: Long) {
        val r = request(JSONObject().put("t", "delete_push_preview_key_v2").put("device", device).put("epoch", epoch))
        if (r.optString("t") != "push_preview_key_v2" || r.optString("device") != device) throw DmV2TransportFailure("неожиданный ответ сервера")
    }

    override fun sendQuiet(device: String, epoch: Long, envelopeText: String, sig: String): SentReceipt {
        val r = call(JSONObject().put("t", "send_dm_v2").put("device", device).put("epoch", epoch).put("envelope", envelopeText).put("sig", sig)
            .put("quiet", true), "dm_v2_sent")
        return shape { SentReceipt(r.getLong("msgId"), r.getLong("ts"), r.optBoolean("duplicate", false)) }
    }

    override fun fetchFrom(device: String, epoch: Long, sender: String, limit: Int): List<IncomingEnvelope> {
        val r = call(JSONObject().put("t", "fetch_dm_v2").put("device", device).put("epoch", epoch).put("after", 0).put("limit", limit)
            .put("sender", sender), "dm_v2_batch")
        return shape {
            val arr = r.getJSONArray("envelopes")
            (0 until arr.length()).map { i -> incoming(arr.getJSONObject(i)) }
        }
    }
    override fun fetch(device: String, epoch: Long, after: Long, limit: Int): List<IncomingEnvelope> {
        val r = call(JSONObject().put("t", "fetch_dm_v2").put("device", device).put("epoch", epoch).put("after", after).put("limit", limit), "dm_v2_batch")
        return shape {
            val arr = r.getJSONArray("envelopes")
            (0 until arr.length()).map { i -> incoming(arr.getJSONObject(i)) }
        }
    }

    override fun ack(device: String, epoch: Long, ackText: String, sig: String): Long {
        val r = call(JSONObject().put("t", "ack_dm_v2").put("device", device).put("epoch", epoch).put("ack", ackText).put("sig", sig), "dm_v2_acked")
        return shape { r.getLong("msgId") }
    }
    @Volatile private var noSummary = false
    override fun queueSummary(device: String, epoch: Long): QueueSummary? {
        if (noSummary) return null
        val dm = try { call(JSONObject().put("t", "dm_queue_summary_v2").put("device", device).put("epoch", epoch), "dm_queue_summary_v2") }
            catch (refused: DmV2Refusal) { if (refused.message == "неизвестная команда") noSummary = true; return null }
        val senders = HashMap<String, QueuedCount>(); val names = HashMap<String, String>()
        shape {
            val a = dm.getJSONArray("senders")
            for (i in 0 until minOf(a.length(), 500)) { val o = a.getJSONObject(i); val account = o.getString("account")
                senders[account] = QueuedCount(o.getInt("count").coerceIn(0, 1_000_000), o.optLong("last"))
                o.optString("name").takeIf { it.isNotEmpty() && it.length <= 200 }?.let { names[account] = it } }
        }
        // Groups: the same request shape on the group queue (no protocol field there, as every group request).
        val groups = HashMap<Long, QueuedCount>()
        runCatching { request(JSONObject().put("t", "group_queue_summary_v2").put("device", device).put("epoch", epoch)) }.getOrNull()?.let { g ->
            if (g.optString("t") == "group_queue_summary_v2") g.optJSONArray("groups")?.let { a ->
                for (i in 0 until minOf(a.length(), 500)) a.optJSONObject(i)?.let { o -> val id = o.optLong("group")
                    if (id > 0) groups[id] = QueuedCount(o.optInt("count").coerceIn(0, 1_000_000), o.optLong("last")) } } }
        return QueueSummary(senders, names, groups)
    }
    /** A server without ack_dm_v2_batch (older than 2026-11-20) said so once: later batches go one by one. */
    @Volatile private var noBatchAck = false
    override fun ackBatch(device: String, epoch: Long, items: List<Pair<String, String>>): List<AckOutcome> {
        if (items.isEmpty()) return emptyList()
        if (noBatchAck) return super.ackBatch(device, epoch, items)
        // A page of up to 200 goes in requests of 100 (what a server older than today takes).
        if (items.size > 100) return items.chunked(100).flatMap { ackBatch(device, epoch, it) }
        val acks = org.json.JSONArray()
        for ((text, sig) in items) acks.put(JSONObject().put("ack", text).put("sig", sig))
        val r = try { call(JSONObject().put("t", "ack_dm_v2_batch").put("device", device).put("epoch", epoch).put("acks", acks), "dm_v2_acked_batch") }
            catch (refused: DmV2Refusal) {
                try { android.util.Log.w("SKAM", "acks: batch refused (${refused.message?.take(60)})") } catch (_: Throwable) { }
                if (refused.message != "неизвестная команда") throw refused
                noBatchAck = true; return super.ackBatch(device, epoch, items)
            }
        return shape {
            val results = r.getJSONArray("results")
            if (results.length() != items.size) throw DmV2TransportFailure("неверный ответ на подтверждения")
            (0 until results.length()).map { i ->
                val o = results.getJSONObject(i)
                if (o.has("msgId")) AckOutcome(o.getLong("msgId"), null) else AckOutcome(null, o.optString("error"))
            }
        }
    }

    companion object {
        /** How long a send waits for a preview key read. */
        const val PREVIEW_WAIT_MS = 2500L
        /** Keys in one lookup_users (the server takes up to 500). */
        const val LOOKUP_BATCH = 100
        /** One envelope as fetch_dm_v2 lists it and as the live `dm_v2` push carries it in `msg`. */
        fun incoming(e: JSONObject): IncomingEnvelope {
            val p = e.optJSONObject("purpose")
            return IncomingEnvelope(e.getLong("msgId"), e.getString("envelope"), e.getString("sig"), e.getLong("ts"),
                p?.let { EnvelopePurpose(it.getString("kind"), it.getLong("group"), it.getLong("roster")) })
        }
    }
}
