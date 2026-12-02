package com.skammessenger.history

import org.json.JSONObject
import org.json.JSONArray
import com.skammessenger.ratchet.DmChatContent
import com.skammessenger.ratchet.DmChatBody
import com.skammessenger.ratchet.DmChatMedia
import com.skammessenger.ratchet.DmChatMediaItem
import com.skammessenger.ratchet.DmChatReply
import com.skammessenger.ratchet.DmChatTarget
import com.skammessenger.ratchet.DeviceIdentityException
import com.skammessenger.ratchet.GroupRosterV2Wire
import com.skammessenger.ratchet.AcceptedRosterHead
import com.skammessenger.ratchet.GroupInfo
import com.skammessenger.ratchet.GroupPhoto
import java.net.URI

/** A group as the interface shows it: the pinned head and, when this device holds it, its name document. */
internal data class NativeGroupView(val head:AcceptedRosterHead,val info:GroupInfo?)
/** A new name document asked by the page: [name] null keeps the name the current document names; [keepPhoto] keeps its photo,
 * otherwise [photo] (null: none). */
internal data class NativeGroupInfoChange(val group:Long,val name:String?,val photo:GroupPhoto?,val keepPhoto:Boolean)

internal object NativeDmBridgeWire {
    // Product switch only; the native slot's independent qualified cutover gate still authorizes entry.
    const val ORDINARY_AVAILABLE=false
    private val ID=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private const val SAFE=9007199254740991L
    fun trusted(url:String?):Boolean=try {
        val uri=URI(url ?: "")
        uri.scheme=="https" && uri.host=="localhost" && uri.userInfo==null && uri.port in listOf(-1,443)
    } catch(_:Exception) { false }
    fun exact(o:JSONObject,vararg fields:String) {
        demand(o.keys().asSequence().toSet()==fields.toSet(),VaultError.INVALID)
    }
    fun string(o:JSONObject,key:String):String = o.opt(key) as? String ?: throw VaultException(VaultError.INVALID)
    fun ticket(o:JSONObject):String=string(o,"ticket").also { demand(ID.matches(it),VaultError.INVALID) }
    /** A ticket handed over in Kotlin (docs/json-wire-plan-2026-11-24.md), held to the same rule as one in a request. */
    fun ticketOf(ticket:String):String=ticket.also { demand(ID.matches(it),VaultError.INVALID) }
    fun requestId(o:JSONObject):String=string(o,"requestId").also { demand(ID.matches(it),VaultError.INVALID) }
    /** A request id handed over in Kotlin (docs/json-wire-plan-2026-11-24.md), held to the same rule as one in a request. */
    fun requestIdOf(requestId:String):String=requestId.also { demand(ID.matches(it),VaultError.INVALID) }
    fun integer(o:JSONObject,key:String,min:Long,max:Long):Long {
        val v=when(val raw=o.opt(key)) {
            is Int->raw.toLong();is Long->raw
            is Double->{ demand(raw.isFinite() && raw==Math.floor(raw) && Math.abs(raw)<=SAFE,VaultError.INVALID);raw.toLong() }
            else->throw VaultException(VaultError.INVALID)
        }
        demand(v in min..max,VaultError.INVALID);return v
    }
    fun boolean(o:JSONObject,key:String):Boolean=o.opt(key) as? Boolean ?: throw VaultException(VaultError.INVALID)
    fun directoryCursor(o:JSONObject):String? {
        val raw=o.opt("afterRecordId")
        if(raw===JSONObject.NULL)return null
        return (raw as? String ?: throw VaultException(VaultError.INVALID)).also(VaultFormat::id)
    }
    /** Summaries only, not contacts, history receipts or delivery authority. */
    fun chats(ticket:String,page:HistoryChatPage):JSONObject {
        demand(page.chats.size<=100 && (page.nextRecordId==null || page.chats.isNotEmpty()))
        page.nextRecordId?.let(VaultFormat::id)
        val rows=JSONArray();val peers=HashSet<String>()
        for(row in page.chats) {
            try { com.skammessenger.ratchet.DmProtocolPolicy.requirePeer(row.peer) }
            catch(_:IllegalArgumentException) { throw VaultException(VaultError.CORRUPT) }
            demand(peers.add(row.peer) && row.messageCount in 1..SAFE && row.lastTimestamp in 0..SAFE)
            rows.put(JSONObject().put("peer",row.peer).put("messageCount",row.messageCount).put("lastTimestamp",row.lastTimestamp))
        }
        return JSONObject().put("ticket",ticket).put("chats",rows).put("nextRecordId",page.nextRecordId ?: JSONObject.NULL)
    }
    private fun contactRow(scope:HistoryAccount,row:NativeContact):JSONObject {
        NativeContactCodec.validate(row,VaultError.CORRUPT);demand(row.peer!=scope.account)
        return JSONObject().put("peer",row.peer).put("name",row.name).put("handle",row.handle)
            .put("nickname",row.nickname).put("added",row.added).put("revision",row.revision)
    }
    fun contact(ticket:String,scope:HistoryAccount,peer:String,row:NativeContact?):JSONObject {
        NativeContactCodec.peer(peer);demand(peer!=scope.account,VaultError.INVALID)
        row?.let { demand(it.peer==peer,VaultError.CORRUPT) }
        return JSONObject().put("ticket",ticket).put("contact",row?.let { contactRow(scope,it) } ?: JSONObject.NULL)
    }
    fun contacts(ticket:String,scope:HistoryAccount,page:NativeContactPage):JSONObject {
        demand(page.contacts.size<=100 && (page.nextRecordId==null || page.contacts.isNotEmpty()))
        page.nextRecordId?.let(VaultFormat::id)
        val rows=JSONArray();val peers=HashSet<String>()
        for(row in page.contacts) { demand(peers.add(row.peer));rows.put(contactRow(scope,row)) }
        return JSONObject().put("ticket",ticket).put("contacts",rows).put("nextRecordId",page.nextRecordId ?: JSONObject.NULL)
    }
    private fun permissionRow(scope:HistoryAccount,peer:String,view:NativeContactPermissionView):JSONObject {
        NativeContactCodec.peer(peer);demand(peer!=scope.account,VaultError.INVALID)
        val contact=view.contact
        contact?.let { demand(it.peer==peer);contactRow(scope,it) }
        val work=view.work
        val projected=if(work==null)JSONObject.NULL else {
            NativeContactPermissionCodec.validate(scope.account,work,VaultError.CORRUPT)
            demand(contact!=null && work.choice.peer==peer)
            demand(work.stage!="APPLIED" || contact!!.added==work.choice.allowed)
            JSONObject().put("peer",peer).put("requestId",work.choice.requestId)
                .put("desired",work.choice.allowed).put("phase",work.stage.lowercase(java.util.Locale.ROOT))
        }
        return JSONObject().put("contact",contact?.let { contactRow(scope,it) } ?: JSONObject.NULL).put("work",projected)
    }
    fun contactPermission(ticket:String,scope:HistoryAccount,peer:String,view:NativeContactPermissionView):JSONObject =
        permissionRow(scope,peer,view).put("ticket",ticket)
    fun contactPermissions(ticket:String,scope:HistoryAccount,page:NativeContactPermissionPage):JSONObject {
        demand(page.entries.size<=100 && (page.nextRecordId==null || page.entries.isNotEmpty()))
        page.nextRecordId?.let(VaultFormat::id)
        val peers=HashSet<String>();val rows=JSONArray()
        for(view in page.entries) {
            val peer=view.contact?.peer ?: throw VaultException(VaultError.CORRUPT)
            demand(peers.add(peer));rows.put(permissionRow(scope,peer,view))
        }
        return JSONObject().put("ticket",ticket).put("entries",rows).put("nextRecordId",page.nextRecordId ?: JSONObject.NULL)
    }
    fun code(o:JSONObject):CharArray {
        exact(o,"code","requestId")
        requestId(o)
        val text=string(o,"code")
        NativeTypedCode.resolve(text)?.let { return it } // A code typed on the native pad (secrets review 2026-10-20).
        demand(text.isNotEmpty() && text.length<=VaultFormat.MAX_CODE_BYTES,VaultError.INVALID)
        VaultFormat.textBound(text,VaultFormat.MAX_CODE_BYTES) // Strict UTF-8; temporary bytes are wiped.
        return text.toCharArray()
    }
    /** The open account's own code change: {ticket, oldCode, newCode}, each strict UTF-8 within the code bound. */
    fun codeChange(o:JSONObject):Pair<CharArray,CharArray> {
        exact(o,"ticket","oldCode","newCode");ticket(o)
        val old=codeOf(string(o,"oldCode"))
        return try { old to codeOf(string(o,"newCode")) } catch(e:Throwable) { old.fill('\u0000');throw e }
    }
    /** A code handed over as a typed code's handle (NativeTypedCode) or as its text - in a request or in Kotlin
     * (docs/json-wire-plan-2026-11-24.md): strict UTF-8 within the code bound. The caller wipes what it gets. */
    fun codeOf(text:String):CharArray {
        NativeTypedCode.resolve(text)?.let { return it }
        demand(text.isNotEmpty() && text.length<=VaultFormat.MAX_CODE_BYTES,VaultError.INVALID)
        VaultFormat.textBound(text,VaultFormat.MAX_CODE_BYTES);return text.toCharArray()
    }
    /** {ticket, enabled, code} - the opening PIN on (the new PIN) or off (the
     * current one), strict UTF-8 within the code bound. */
    fun pinChange(o:JSONObject):Pair<Boolean,CharArray> {
        exact(o,"ticket","enabled","code");ticket(o)
        val enabled=boolean(o,"enabled")
        val text=string(o,"code")
        NativeTypedCode.resolve(text)?.let { return enabled to it }
        demand(text.isNotEmpty() && text.length<=VaultFormat.MAX_CODE_BYTES,VaultError.INVALID)
        VaultFormat.textBound(text,VaultFormat.MAX_CODE_BYTES)
        return enabled to text.toCharArray()
    }
    /** The auto-lock choices an account may save: 0, 30, 60 or 300 seconds after leaving the app. */
    fun autoLock(o:JSONObject):HistoryAutoLock {
        exact(o,"ticket","seconds");ticket(o)
        return autoLockOf(integer(o,"seconds",0,300))
    }
    /** An auto-lock delay handed over in Kotlin (docs/json-wire-plan-2026-11-24.md), held to the same rule as one in a request. */
    fun autoLockOf(seconds:Long):HistoryAutoLock {
        demand(seconds in 0..300,VaultError.INVALID)
        return HistoryAutoLock.entries.firstOrNull { it.milliseconds==seconds*1000 } ?: throw VaultException(VaultError.INVALID)
    }
    fun draft(o:JSONObject):NativeDmTextDraft {
        exact(o,"ticket","peer","logicalId","createdAt","text");ticket(o)
        return NativeDmTextDraft(string(o,"peer"),string(o,"logicalId"),
            integer(o,"createdAt",0,SAFE),string(o,"text"))
    }
    private val MEDIA_FIELDS=setOf("kind","id","key","bytes","mime","name","width","height","durationMs","waveform")
    /** A media descriptor in the inner format 2 shape: types and shape here, every bound in the codec. */
    private fun mediaDraft(value:Any?):DmChatMedia {
        val m=value as? JSONObject ?: throw VaultException(VaultError.INVALID)
        fun item(o:JSONObject,kind:String?):DmChatMediaItem {
            // A photo's blurred preview: a draft may carry the received one (a forward copies it). It goes
            // only once every app reads it (DmChatContent.SEND_THUMBS); until then it is dropped here, never a refusal (review).
            val has=o.has("thumb")
            if(kind==null) { if(has)exact(o,"id","key","bytes","mime","width","height","thumb") else exact(o,"id","key","bytes","mime","width","height") }
            else demand(o.keys().asSequence().all { it in MEDIA_FIELDS || it=="thumb" },VaultError.INVALID)
            val thumb=if(has)string(o,"thumb").takeIf { DmChatContent.SEND_THUMBS } else null
            fun size(key:String)=if(o.has(key))integer(o,key,0,Int.MAX_VALUE.toLong()).toInt() else null
            val waveform=if(o.has("waveform")) (o.opt("waveform") as? JSONArray ?: throw VaultException(VaultError.INVALID)).let { a ->
                demand(a.length()<=48,VaultError.INVALID)
                List(a.length()) { n -> (a.opt(n) as? Int ?: throw VaultException(VaultError.INVALID)).also { demand(it in 0..255,VaultError.INVALID) } }
            } else null
            return DmChatMediaItem(string(o,"id"),string(o,"key"),integer(o,"bytes",0,SAFE),string(o,"mime"),
                if(o.has("name"))string(o,"name") else null,size("width"),size("height"),
                if(o.has("durationMs"))integer(o,"durationMs",0,SAFE) else null,waveform,thumb)
        }
        val kind=string(m,"kind")
        if(kind!="album")return DmChatMedia(kind,listOf(item(m,kind)))
        exact(m,"kind","items")
        val items=m.opt("items") as? JSONArray ?: throw VaultException(VaultError.INVALID)
        demand(items.length()<=10,VaultError.INVALID)
        return DmChatMedia(kind,List(items.length()) { n -> item(items.opt(n) as? JSONObject ?: throw VaultException(VaultError.INVALID),null) })
    }
    /** The page shows a media row with the same descriptor (file id and key) the v1 attachment carried. */
    private fun mediaRow(m:DmChatMedia):JSONObject {
        fun item(i:DmChatMediaItem,kind:String?):JSONObject {
            val o=JSONObject()
            kind?.let { o.put("kind",it) }
            o.put("id",i.id).put("key",i.key).put("bytes",i.bytes).put("mime",i.mime)
            i.name?.let { o.put("name",it) }
            if(i.width!=null && i.height!=null)o.put("width",i.width).put("height",i.height)
            i.durationMs?.let { o.put("durationMs",it) }
            i.waveform?.let { o.put("waveform",JSONArray(it)) }
            // A photo's blurred preview: shown until the photo comes. Drafts never carry one yet
            // (mediaDraft: stage 1 only reads them).
            i.thumb?.let { o.put("thumb",it) }
            return o
        }
        if(m.kind!="album")return item(m.items.single(),m.kind)
        val items=JSONArray();m.items.forEach { items.put(item(it,null)) }
        return JSONObject().put("kind","album").put("items",items)
    }
    /** {ticket, peer, logicalId, revision, createdAt, content}: a text (an optional reply/forward at revision 0, an edit
     * later), a tombstone, a reaction or a media message. Shape only; the canonical codec validates every field (which
     * kinds a revision may carry, participants, bounds) when the flow encodes it. */
    fun messageDraft(o:JSONObject):NativeDmMessageDraft {
        exact(o,"ticket","peer","logicalId","revision","createdAt","content");ticket(o)
        val c=o.opt("content") as? JSONObject ?: throw VaultException(VaultError.INVALID)
        return NativeDmMessageDraft(string(o,"peer"),string(o,"logicalId"),integer(o,"revision",0,1_000_000_000),
            integer(o,"createdAt",0,SAFE),messageBody(c,false))
    }
    /** {ticket, group, logicalId, revision, createdAt, content}: the same contents as [messageDraft] without read markers or
     * call records, a text may carry `mentions`; the group codec validates every field when the message is prepared. */
    fun groupMessageDraft(o:JSONObject):NativeGroupMessageDraft {
        exact(o,"ticket","group","logicalId","revision","createdAt","content");ticket(o)
        val c=o.opt("content") as? JSONObject ?: throw VaultException(VaultError.INVALID)
        demand(c.opt("type")!="read" && c.opt("type")!="call",VaultError.INVALID)
        return NativeGroupMessageDraft(integer(o,"group",1,SAFE),string(o,"logicalId"),integer(o,"revision",0,1_000_000_000),
            integer(o,"createdAt",0,SAFE),messageBody(c,true))
    }
    private fun messageBody(c:JSONObject,group:Boolean):DmChatBody {
        fun part(key:String,vararg fields:String):JSONObject {
            val value=c.opt(key) as? JSONObject ?: throw VaultException(VaultError.INVALID)
            exact(value,*fields);return value
        }
        val body=when(c.opt("type")) {
            "text" -> {
                val keys=mutableListOf("type","text")
                if(c.has("reply"))keys.add("reply")
                if(c.has("forward"))keys.add("forward")
                if(group && c.has("mentions"))keys.add("mentions")
                exact(c,*keys.toTypedArray())
                val reply=if(c.has("reply")) part("reply","author","logicalId","quote").let {
                    DmChatReply(string(it,"author"),string(it,"logicalId"),string(it,"quote")) } else null
                val forward=if(c.has("forward")) string(part("forward","author"),"author") else null
                val mentions=if(c.has("mentions")) (c.opt("mentions") as? JSONArray ?: throw VaultException(VaultError.INVALID)).let { a ->
                    demand(a.length() in 1..DmChatContent.MAX_MENTIONS,VaultError.INVALID)
                    List(a.length()) { n -> a.opt(n) as? String ?: throw VaultException(VaultError.INVALID) } } else null
                DmChatBody.Text(string(c,"text"),reply,forward,mentions)
            }
            "deleted" -> { exact(c,"type");DmChatBody.Deleted }
            "read" -> { exact(c,"type","upTo");DmChatBody.Read(integer(c,"upTo",0,SAFE)) }
            // A shared pot's signed event: a group only (the codec checks its signature's shape and size).
            "pot" -> { demand(group,VaultError.INVALID);exact(c,"type","payload","sig");DmChatBody.Pot(string(c,"payload"),string(c,"sig")) }
            "call" -> {
                val answered=c.has("durationMs")
                if(answered)exact(c,"type","callId","outcome","durationMs") else exact(c,"type","callId","outcome")
                DmChatBody.Call(string(c,"callId"),string(c,"outcome"),if(answered)integer(c,"durationMs",0,DmChatContent.MAX_CALL_MS) else null)
            }
            "media" -> {
                val keys=mutableListOf("type","media")
                if(c.has("caption"))keys.add("caption")
                if(c.has("forward"))keys.add("forward")
                exact(c,*keys.toTypedArray())
                DmChatBody.Media(mediaDraft(c.opt("media")),if(c.has("caption"))string(c,"caption") else null,
                    if(c.has("forward"))string(part("forward","author"),"author") else null)
            }
            "reaction" -> {
                exact(c,"type","target","emoji")
                val target=part("target","author","logicalId")
                DmChatBody.Reaction(DmChatTarget(string(target,"author"),string(target,"logicalId")),string(c,"emoji"))
            }
            "pin" -> {
                exact(c,"type","target","pinned")
                val target=part("target","author","logicalId")
                val pinned=c.opt("pinned") as? Boolean ?: throw VaultException(VaultError.INVALID)
                DmChatBody.Pin(DmChatTarget(string(target,"author"),string(target,"logicalId")),pinned)
            }
            "ttl" -> {
                exact(c,"type","seconds")
                val seconds=(c.opt("seconds") as? Number)?.toLong()?.takeIf { (c.opt("seconds") as? Number)?.toDouble()==it.toDouble() }
                    ?: throw VaultException(VaultError.INVALID)
                DmChatBody.Ttl(seconds)
            }
            "remove" -> {
                exact(c,"type","target")
                val target=part("target","author","logicalId")
                DmChatBody.Remove(DmChatTarget(string(target,"author"),string(target,"logicalId")))
            }
            "clear" -> { demand(group,VaultError.INVALID);exact(c,"type","before");DmChatBody.Clear(integer(c,"before",0,SAFE)) }
            else -> throw VaultException(VaultError.INVALID)
        }
        return body
    }
    // ---------- Groups (2026-10-07) ----------
    /** {ticket, group, …extra}: one group by its server id. */
    fun group(o:JSONObject,vararg extra:String):Long { exact(o,"ticket","group",*extra);ticket(o);return integer(o,"group",1,SAFE) }
    /** {ticket, group, peer}: a member to invite or add. */
    fun groupPeer(o:JSONObject):Pair<Long,String> {
        val group=group(o,"peer");val peer=string(o,"peer");NativeContactCodec.peer(peer);return group to peer
    }
    /** {ticket, requestId, name}: a new group of this account alone, named at once. */
    fun groupCreation(o:JSONObject):Pair<String,String> { exact(o,"ticket","requestId","name");ticket(o);return requestId(o) to string(o,"name") }
    /** {ticket, group, invitationId}: the group of a kept invitation. */
    fun groupJoin(o:JSONObject):Pair<Long,String> {
        val group=group(o,"invitationId");val id=string(o,"invitationId");demand(ID.matches(id),VaultError.INVALID);return group to id
    }
    fun groupView(view:NativeGroupView):JSONObject {
        val h=view.head
        val out=JSONObject().put("group",h.group).put("revision",h.revision).put("owner",h.owner)
            .put("members",JSONArray(h.members)).put("admins",JSONArray(h.admins)).put("closed",h.closed)
            .put("name",view.info?.name ?: JSONObject.NULL)
        val photo=view.info?.photo
        out.put("photo",if(photo==null)JSONObject.NULL else JSONObject().put("id",photo.id).put("key",photo.key).put("mime",photo.mime)
            .put("width",photo.width).put("height",photo.height).put("bytes",photo.bytes))
        return out
    }
    fun groupRoster(ticket:String,view:NativeGroupView?):JSONObject=JSONObject().put("ticket",ticket).put("group",view?.let(::groupView) ?: JSONObject.NULL)
    /** «Устройства»: {ticket, device} - the phone of this account to remove. */
    fun ownDevice(o:JSONObject):String { exact(o,"ticket","device");ticket(o);return string(o,"device").also { demand(ID.matches(it),VaultError.INVALID) } }
    /** {ticket, devices: [{device, epoch, active, thisDevice, issued, expires}]}: issued/expires are ms (null when the certificate
     * could not be verified). The device id is the list's own opaque id; nothing names the phone. */
    fun ownDevices(ticket:String,devices:List<com.skammessenger.ratchet.OwnDevice>):JSONObject=JSONObject().put("ticket",ticket)
        .put("devices",JSONArray(devices.map { d ->
            JSONObject().put("device",d.device).put("epoch",d.epoch).put("active",d.active).put("thisDevice",d.thisDevice)
                .put("issued",d.issued?.toEpochMilli() ?: JSONObject.NULL).put("expires",d.expires?.toEpochMilli() ?: JSONObject.NULL)
        }))
    private val KEY_32=Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    /** {ticket, group, name?, photo?} (at least one): a new name document by the owner or an administrator. No name field keeps
     * the current name; no photo field keeps the current photo, null removes it, {id, key, mime, width, height, bytes} names a
     * new one (a 512 x 512 JPEG the page uploaded). */
    fun groupInfoChange(o:JSONObject):NativeGroupInfoChange {
        val keep=!o.has("photo");val named=o.has("name")
        demand(named || !keep,VaultError.INVALID)
        val group=group(o,*listOfNotNull("name".takeIf { named },"photo".takeIf { !keep }).toTypedArray())
        val name=if(named)string(o,"name") else null
        val p=o.opt("photo")
        val photo=if(keep || p==JSONObject.NULL)null else photoObject(p)
        return NativeGroupInfoChange(group,name,photo,keep)
    }
    /** {id, key, mime, width, height, bytes}: a 512 x 512 JPEG the page uploaded sealed. */
    private fun photoObject(p:Any?):GroupPhoto {
        val j=p as? JSONObject ?: throw VaultException(VaultError.INVALID)
        exact(j,"id","key","mime","width","height","bytes")
        val id=string(j,"id");val key=string(j,"key")
        demand(KEY_32.matches(id) && KEY_32.matches(key) && j.opt("mime")=="image/jpeg" && j.opt("width")==512 && j.opt("height")==512,VaultError.INVALID)
        return GroupPhoto(id,key,"image/jpeg",512,512,integer(j,"bytes",1,GroupRosterV2Wire.MAX_PHOTO_BYTES))
    }
    private fun photoJson(p:GroupPhoto?):Any = if(p==null)JSONObject.NULL else JSONObject().put("id",p.id).put("key",p.key)
        .put("mime",p.mime).put("width",p.width).put("height",p.height).put("bytes",p.bytes)
    /** {ticket, photo: null | {id, key, mime, width, height, bytes}}: this account's new profile photo. */
    fun ownProfileChange(o:JSONObject):GroupPhoto? {
        exact(o,"ticket","photo");ticket(o)
        val p=o.opt("photo")
        return if(p==null || p==JSONObject.NULL)null else photoObject(p)
    }
    /** {ticket, gift: {payload, sig}}: this account's new gift profile (gifts off: one without addresses); its shape here, its
     * owner, signature and time are the runtime's check against this account's key. */
    fun ownGiftChange(o:JSONObject):com.skammessenger.ratchet.GiftProfile {
        exact(o,"ticket","gift");ticket(o)
        val gift=o.opt("gift") as? JSONObject ?: throw VaultException(VaultError.INVALID);exact(gift,"payload","sig")
        val payload=string(gift,"payload");val sig=string(gift,"sig")
        demand(payload.isNotEmpty() && payload.length<=com.skammessenger.ratchet.GiftProfiles.MAX_PAYLOAD && Regex("[A-Za-z0-9_-]{86}").matches(sig),VaultError.INVALID)
        return com.skammessenger.ratchet.GiftProfile(payload,sig)
    }
    /** {ticket, gifts: {account: null | {payload, sig}}}: an account without a card on this phone is absent. */
    fun giftProfiles(ticket:String,gifts:Map<String,com.skammessenger.ratchet.GiftProfile?>):JSONObject {
        val out=JSONObject()
        for((peer,gift) in gifts)out.put(peer,gift?.let { JSONObject().put("payload",it.payload).put("sig",it.sig) } ?: JSONObject.NULL)
        return JSONObject().put("ticket",ticket).put("gifts",out)
    }
    /** {ticket, peers: [account...]} (at most 200). */
    fun profilePeers(o:JSONObject):List<String> {
        exact(o,"ticket","peers");ticket(o)
        val a=o.opt("peers") as? JSONArray ?: throw VaultException(VaultError.INVALID)
        demand(a.length()<=200,VaultError.INVALID)
        return (0 until a.length()).map { i -> (a.opt(i) as? String)?.takeIf { KEY_32.matches(it) } ?: throw VaultException(VaultError.INVALID) }
    }
    /** {ticket, photos: {account: null | photo}}: an account without a card on this phone is absent. */
    fun profilePhotos(ticket:String,photos:Map<String,GroupPhoto?>):JSONObject {
        val out=JSONObject();for((peer,photo) in photos)out.put(peer,photoJson(photo))
        return JSONObject().put("ticket",ticket).put("photos",out)
    }
    /** {ticket, frame: null | one of the design's frames}. */
    fun ownFrameChange(o:JSONObject):String? {
        exact(o,"ticket","frame");ticket(o)
        val v=o.opt("frame");if(v==null || v==JSONObject.NULL)return null
        return (v as? String)?.takeIf { com.skammessenger.ratchet.GroupRosterV2Wire.FRAME.matches(it) } ?: throw VaultException(VaultError.INVALID)
    }
    /** {ticket, frames: {account: null | frame}}: an account without a card on this phone is absent. */
    fun profileFrames(ticket:String,frames:Map<String,String?>):JSONObject {
        val out=JSONObject();for((peer,frame) in frames)out.put(peer,frame ?: JSONObject.NULL)
        return JSONObject().put("ticket",ticket).put("frames",out)
    }
    /** {ticket, peer}. */
    fun profilePeer(o:JSONObject):String {
        exact(o,"ticket","peer");ticket(o);return string(o,"peer").also { demand(KEY_32.matches(it),VaultError.INVALID) }
    }
    /** {ticket, peer, id, bytes (base64)}: the decrypted current profile photo of an account, to keep. */
    fun profilePhotoKeep(o:JSONObject):Triple<String,String,ByteArray> {
        exact(o,"ticket","peer","id","bytes");ticket(o)
        val peer=string(o,"peer");val id=string(o,"id");demand(KEY_32.matches(peer) && KEY_32.matches(id),VaultError.INVALID)
        val text=string(o,"bytes");demand(text.length<=140_000,VaultError.INVALID)
        val bytes=try { android.util.Base64.decode(text,android.util.Base64.NO_WRAP) } catch(_:IllegalArgumentException) { throw VaultException(VaultError.INVALID) }
        if(bytes.isEmpty() || bytes.size>GroupRosterV2Wire.MAX_PHOTO_BYTES) { bytes.fill(0);throw VaultException(VaultError.INVALID) }
        return Triple(peer,id,bytes)
    }
    /** One chunk of an attachment's box to keep: {ticket, id, kind, size, offset, bytes (base64, at most 1 MiB), outbox} -
     * [outbox]: a part of a send waiting in the page's outbox. */
    class MediaChunk(val id:String,val kind:String,val size:Int,val offset:Int,val bytes:ByteArray,val outbox:Boolean)
    private fun flag(o:JSONObject,key:String):Boolean = o.opt(key) as? Boolean ?: throw VaultException(VaultError.INVALID)
    fun mediaKeepChunk(o:JSONObject):MediaChunk {
        exact(o,"ticket","id","kind","size","offset","bytes","outbox");ticket(o);val outbox=flag(o,"outbox")
        val id=string(o,"id");val kind=string(o,"kind")
        demand(NativeDmRuntime.MEDIA_ID.matches(id) && kind in NativeDmRuntime.MEDIA_KINDS,VaultError.INVALID)
        val size=integer(o,"size",41,NativeDmRuntime.MEDIA_MAX_BOX.toLong()).toInt();val offset=integer(o,"offset",0,size.toLong()-1).toInt()
        val text=string(o,"bytes");demand(text.length in 1..1_400_000,VaultError.INVALID)
        val bytes=try { android.util.Base64.decode(text,android.util.Base64.NO_WRAP) } catch(_:IllegalArgumentException) { throw VaultException(VaultError.INVALID) }
        if(bytes.isEmpty() || bytes.size>NativeDmTextAccountSession.MEDIA_CHUNK || offset+bytes.size>size) { bytes.fill(0);throw VaultException(VaultError.INVALID) }
        return MediaChunk(id,kind,size,offset,bytes,outbox)
    }
    /** {ticket, id, row}: one outbox row of the page (opaque JSON, at most 32 KiB). */
    fun outboxRow(o:JSONObject):Pair<String,String> {
        exact(o,"ticket","id","row");ticket(o)
        val id=string(o,"id");val row=string(o,"row")
        demand(NativeOutboxRows.ROW_ID.matches(id) && row.toByteArray(Charsets.UTF_8).size in 2..NativeOutboxRows.MAX_ROW,VaultError.INVALID)
        return id to row
    }
    /** {ticket, id}: one outbox row to remove. */
    fun outboxRowId(o:JSONObject):String {
        exact(o,"ticket","id");ticket(o)
        return string(o,"id").also { demand(NativeOutboxRows.ROW_ID.matches(it),VaultError.INVALID) }
    }
    /** {ticket, settings: JSON object text | null}: this account's interface settings replaced or removed. */
    fun uiSettingsChange(o:JSONObject):String? {
        exact(o,"ticket","settings");ticket(o)
        val raw=o.opt("settings");if(raw===JSONObject.NULL)return null
        val json=raw as? String ?: throw VaultException(VaultError.INVALID)
        demand(json.toByteArray(Charsets.UTF_8).size in 2..NativeUiSettings.MAX_SETTINGS && json.startsWith("{") && json.endsWith("}"),VaultError.INVALID)
        return json
    }
    /** {ticket, photo: base64 JPEG | null}: the chat background photo replaced or removed. */
    fun uiPhotoChange(o:JSONObject):ByteArray? {
        exact(o,"ticket","photo");ticket(o)
        val raw=o.opt("photo");if(raw===JSONObject.NULL)return null
        val text=raw as? String ?: throw VaultException(VaultError.INVALID)
        demand(text.length<=(NativeUiSettings.MAX_PHOTO+2)/3*4,VaultError.INVALID)
        val bytes=try { android.util.Base64.decode(text,android.util.Base64.NO_WRAP) } catch(_:IllegalArgumentException) { throw VaultException(VaultError.INVALID) }
        if(bytes.size !in 3..NativeUiSettings.MAX_PHOTO) { bytes.fill(0);throw VaultException(VaultError.INVALID) }
        return bytes
    }
    /** {ticket, settings: JSON text | null, photo: base64 | null}. */
    fun uiSettings(ticket:String,settings:String?,photo:ByteArray?):JSONObject = JSONObject().put("ticket",ticket)
        .put("settings",settings ?: JSONObject.NULL)
        .put("photo",photo?.let { android.util.Base64.encodeToString(it,android.util.Base64.NO_WRAP) } ?: JSONObject.NULL)
    fun outboxRows(ticket:String,rows:List<Pair<String,String>>):JSONObject =
        JSONObject().put("ticket",ticket).put("rows",JSONArray(rows.map { it.second }))
    /** {ticket, id}: one kept attachment asked about or forgotten. */
    fun mediaId(o:JSONObject):String {
        exact(o,"ticket","id");ticket(o)
        return string(o,"id").also { demand(NativeDmRuntime.MEDIA_ID.matches(it),VaultError.INVALID) }
    }
    /** {ticket, id, offset, outbox}: the next chunk of a kept attachment's box (or of a waiting send's part). */
    fun mediaReadChunk(o:JSONObject):Triple<String,Int,Boolean> {
        exact(o,"ticket","id","offset","outbox");ticket(o)
        val id=string(o,"id");demand(NativeDmRuntime.MEDIA_ID.matches(id),VaultError.INVALID)
        return Triple(id,integer(o,"offset",0,NativeDmRuntime.MEDIA_MAX_BOX.toLong()-1).toInt(),flag(o,"outbox"))
    }
    /** {ticket, id, size, offset, bytes}: a chunk of the kept box, or size and bytes null when none is kept. */
    fun mediaChunk(ticket:String,id:String,offset:Int,chunk:Pair<Int,ByteArray>?):JSONObject = JSONObject().put("ticket",ticket).put("id",id)
        .put("size",chunk?.first ?: JSONObject.NULL).put("offset",offset)
        .put("bytes",chunk?.second?.let { android.util.Base64.encodeToString(it,android.util.Base64.NO_WRAP) } ?: JSONObject.NULL)
    /** {ticket, peer, verified: boolean}: a security code mark set or taken away. */
    fun verifiedChange(o:JSONObject):Pair<String,Boolean> {
        exact(o,"ticket","peer","verified");ticket(o)
        val peer=string(o,"peer");demand(KEY_32.matches(peer),VaultError.INVALID)
        return peer to (o.opt("verified") as? Boolean ?: throw VaultException(VaultError.INVALID))
    }
    fun verifiedPeers(ticket:String,peers:List<String>):JSONObject = JSONObject().put("ticket",ticket).put("peers",JSONArray(peers))
    /** {ticket, ids}: the attachments this phone keeps (at most NativeKeptMediaIndex.MAX_ENTRIES). */
    fun keptMediaIds(ticket:String,ids:List<String>):JSONObject = JSONObject().put("ticket",ticket).put("ids",JSONArray(ids))
    /** {ticket, peer, bytes: base64 | null}: the kept profile photo of an account for its current photo. */
    fun profilePhotoBytes(ticket:String,peer:String,bytes:ByteArray?):JSONObject = JSONObject().put("ticket",ticket).put("peer",peer)
        .put("bytes",bytes?.let { android.util.Base64.encodeToString(it,android.util.Base64.NO_WRAP) } ?: JSONObject.NULL)
    /** {ticket, names: {account or "g:<group>": name}}: display names for the phone's notifications (at most 2000). */
    fun pushNames(o:JSONObject):Map<String,String> {
        exact(o,"ticket","names");ticket(o)
        val n=o.opt("names") as? JSONObject ?: throw VaultException(VaultError.INVALID)
        demand(n.length()<=com.skammessenger.NativePushNames.MAX_NAMES,VaultError.INVALID)
        val names=LinkedHashMap<String,String>()
        for(key in n.keys()) {
            val value=n.opt(key) as? String ?: throw VaultException(VaultError.INVALID)
            demand(com.skammessenger.NativePushNames.validName(key,value),VaultError.INVALID);names[key]=value
        }
        return names
    }
    /** {ticket, group, id, bytes (base64)}: the decrypted current photo of a group, to keep. */
    fun groupPhotoKeep(o:JSONObject):Triple<Long,String,ByteArray> {
        val group=group(o,"id","bytes");val id=string(o,"id");demand(KEY_32.matches(id),VaultError.INVALID)
        val text=string(o,"bytes");demand(text.length<=140_000,VaultError.INVALID)
        val bytes=try { android.util.Base64.decode(text,android.util.Base64.NO_WRAP) } catch(_:IllegalArgumentException) { throw VaultException(VaultError.INVALID) }
        if(bytes.isEmpty() || bytes.size>GroupRosterV2Wire.MAX_PHOTO_BYTES) { bytes.fill(0);throw VaultException(VaultError.INVALID) }
        return Triple(group,id,bytes)
    }
    /** {ticket, group, bytes: base64 | null}: the kept photo of a group for its current photo. */
    fun groupPhoto(ticket:String,group:Long,bytes:ByteArray?):JSONObject = JSONObject().put("ticket",ticket).put("group",group)
        .put("bytes",bytes?.let { android.util.Base64.encodeToString(it,android.util.Base64.NO_WRAP) } ?: JSONObject.NULL)
    /** {ticket, group, kind: admin|unadmin|remove|transfer, peer}: one change of the roster by its owner. */
    fun groupRosterChange(o:JSONObject):Triple<Long,String,String> {
        val group=group(o,"kind","peer");val kind=string(o,"kind")
        demand(kind in setOf("admin","unadmin","remove","transfer"),VaultError.INVALID)
        val peer=string(o,"peer");NativeContactCodec.peer(peer)
        return Triple(group,kind,peer)
    }
    /** {ticket, groups:[≤100 group ids]}: the group chats whose marks are asked. */
    /** {ticket, groups (1..16 distinct), limit (1..100)}: the groups whose tails one read returns. */
    fun groupTailsRequest(o:JSONObject):Pair<List<Long>,Int> {
        exact(o,"ticket","groups","limit");ticket(o)
        val groups=o.opt("groups") as? JSONArray ?: throw VaultException(VaultError.INVALID)
        demand(groups.length() in 1..16,VaultError.INVALID)
        val list=List(groups.length()) { n -> val value=groups.opt(n)
            demand((value is Int || value is Long) && (value as Number).toLong() in 1..SAFE,VaultError.INVALID);(value as Number).toLong() }
        demand(list.toSet().size==list.size,VaultError.INVALID)
        return list to integer(o,"limit",1,100).toInt()
    }
    /** {ticket, chats: [{group, messages}]} in the order asked; each group's rows exactly as groupPage() checks and shapes them. */
    fun groupTails(ticket:String,scope:HistoryAccount,groups:List<Long>,pages:List<HistoryPage>):JSONObject {
        demand(groups.size==pages.size,VaultError.INVALID)
        val chats=JSONArray()
        for((n,group) in groups.withIndex())chats.put(JSONObject().put("group",group).put("messages",groupPage(ticket,scope,group,pages[n]).getJSONArray("messages")))
        return JSONObject().put("ticket",ticket).put("chats",chats)
    }
    fun groupMarksRequest(o:JSONObject):List<Long> {
        exact(o,"ticket","groups");ticket(o)
        val groups=o.opt("groups") as? JSONArray ?: throw VaultException(VaultError.INVALID)
        demand(groups.length()<=100,VaultError.INVALID)
        return List(groups.length()) { n -> (groups.opt(n) as? Number)?.takeIf { it is Int || it is Long }?.toLong()?.takeIf { it in 1..SAFE }
            ?: throw VaultException(VaultError.INVALID) }
    }
    /** {ticket, marks:[{group, seen, cleared, muted, capture}]} in the order asked. */
    fun groupMarks(ticket:String,marks:Map<Long,DmGroupChatMarks>):JSONObject {
        val rows=JSONArray()
        for((group,m) in marks) {
            demand(group in 1..SAFE);try { DmGroupChatMarksCodec.validate(m) } catch(_:VaultException) { throw VaultException(VaultError.CORRUPT) }
            rows.put(JSONObject().put("group",group).put("seen",m.seen).put("cleared",m.cleared).put("muted",m.muted).put("capture",m.capture))
        }
        return JSONObject().put("ticket",ticket).put("marks",rows)
    }
    /** {ticket, group, mark: seen|cleared|muted|capture, at}: one mark of one group chat (each mark's own range is the store's). */
    fun setGroupMark(o:JSONObject):Triple<Long,NativeHistoryStore.ChatMark,Long> {
        val group=group(o,"mark","at");ticket(o)
        val mark=when(string(o,"mark")) { "seen"->NativeHistoryStore.ChatMark.SEEN;"cleared"->NativeHistoryStore.ChatMark.CLEARED
            "muted"->NativeHistoryStore.ChatMark.MUTED;"capture"->NativeHistoryStore.ChatMark.CAPTURE;else->throw VaultException(VaultError.INVALID) }
        return Triple(group,mark,integer(o,"at",-1,SAFE))
    }
    /** Every group this device pins with when it first pinned it: {ticket, groups:[{group, pinnedAt}]}, oldest first. */
    fun groupList(ticket:String,entries:List<DmGroupDirectoryEntry>):JSONObject {
        demand(entries.size<=DmGroupDirectoryCodec.MAX_GROUPS && entries.map { it.group }.toSet().size==entries.size &&
            entries.all { it.group in 1..SAFE && it.pinnedAt in 0..SAFE })
        return JSONObject().put("ticket",ticket).put("groups",JSONArray().also { a -> entries.forEach { a.put(JSONObject().put("group",it.group).put("pinnedAt",it.pinnedAt)) } })
    }
    /** The group list with each group's view (null when its head is gone, e.g. after leaving). */
    fun groupChats(ticket:String,page:HistoryGroupChatPage,views:Map<Long,NativeGroupView?>):JSONObject {
        demand(page.chats.size<=100 && (page.nextRecordId==null || page.chats.isNotEmpty()))
        page.nextRecordId?.let(VaultFormat::id)
        val rows=JSONArray();val seen=HashSet<Long>()
        for(row in page.chats) {
            demand(seen.add(row.group) && row.group in 1..SAFE && row.messageCount in 1..SAFE && row.lastTimestamp in 0..SAFE)
            rows.put(JSONObject().put("group",row.group).put("messageCount",row.messageCount).put("lastTimestamp",row.lastTimestamp)
                .put("view",views[row.group]?.let(::groupView) ?: JSONObject.NULL))
        }
        return JSONObject().put("ticket",ticket).put("chats",rows).put("nextRecordId",page.nextRecordId ?: JSONObject.NULL)
    }
    /** Where one group message stands: sent (the server took it), refused for good (with the server's reason) or queued
     * (the outgoing lane sends it when it can). */
    fun groupSent(ticket:String,logicalId:String,send:DmGroupSend):JSONObject {
        val out=JSONObject().put("ticket",ticket).put("logicalId",logicalId)
        when {
            send.receipt!=null -> out.put("status","sent")
            send.refusal!=null -> out.put("status","refused").put("refusal",send.refusal)
            else -> out.put("status","queued")
        }
        return out
    }
    /** The rows of chat `group:<id>`, one entry per row like [page] (the page folds revisions and reactions); a text may carry
     * mentions. Plaintext for rendering only, nothing else crosses. */
    fun groupPage(ticket:String,scope:HistoryAccount,group:Long,page:HistoryPage):JSONObject {
        try {
            val rows=JSONArray()
            for(message in page.messages) {
                val (header,body)=try {
                    DmChatContent.storedGroup(message.body,message.logicalId,message.revision,message.timestamp,scope.server,scope.account,group)
                } catch(_:com.skammessenger.ratchet.DmChatContentException) { throw VaultException(VaultError.CORRUPT) }
                demand(message.chat=="group:$group" && message.logicalId=="${header.from}:${header.logicalId}" &&
                    message.revision==header.revision && message.timestamp==header.createdAt && header.server==scope.server &&
                    header.group==group,VaultError.CORRUPT)
                val entry=JSONObject().put("id",message.logicalId).put("sender",header.from).put("ts",header.createdAt).put("revision",header.revision)
                when(val content=body?.body) {
                    null -> entry.put("kind",if(DmChatContent.isUnreadable(message.body))"unreadable" else "unsupported")
                    is DmChatBody.Text -> {
                        entry.put("kind","text").put("text",content.text)
                        content.reply?.let { entry.put("reply",JSONObject().put("author",it.author).put("logicalId",it.logicalId).put("quote",it.quote)) }
                        content.forward?.let { entry.put("forward",JSONObject().put("author",it)) }
                        content.mentions?.let { entry.put("mentions",JSONArray(it)) }
                    }
                    DmChatBody.Deleted -> entry.put("kind","deleted")
                    is DmChatBody.Reaction -> entry.put("kind","reaction")
                        .put("target",JSONObject().put("author",content.target.author).put("logicalId",content.target.logicalId))
                        .put("emoji",content.emoji)
                    is DmChatBody.Pin -> entry.put("kind","pin")
                        .put("target",JSONObject().put("author",content.target.author).put("logicalId",content.target.logicalId))
                        .put("pinned",content.pinned)
                    is DmChatBody.Ttl -> entry.put("kind","ttl").put("seconds",content.seconds)
                    is DmChatBody.Media -> {
                        entry.put("kind","media").put("media",mediaRow(content.media))
                        content.caption?.let { entry.put("caption",it) }
                        content.forward?.let { entry.put("forward",JSONObject().put("author",it)) }
                    }
                    is DmChatBody.Pot -> entry.put("kind","pot").put("payload",content.payload).put("sig",content.sig)
                    is DmChatBody.Remove -> entry.put("kind","remove")
                        .put("target",JSONObject().put("author",content.target.author).put("logicalId",content.target.logicalId))
                    is DmChatBody.Clear -> entry.put("kind","clear").put("before",content.before)
                    // A group never stores these (the codec refuses them); a row claiming one is not a group row.
                    is DmChatBody.Read, is DmChatBody.Call, is DmChatBody.Gift -> throw VaultException(VaultError.CORRUPT)
                }
                rows.put(entry)
            }
            return JSONObject().put("ticket",ticket).put("messages",rows).put("nextSequence",page.nextSequence ?: JSONObject.NULL)
        } finally { page.messages.forEach { it.wipe() } }
    }
    /** {ticket, peers:[≤100 accounts]}: the chats whose local marks (seen up to, cleared before) the chat list needs. */
    /** {ticket, peers (1..16 distinct), limit (1..100)}: the chats whose tails one read returns. */
    fun tailsRequest(o:JSONObject):Pair<List<String>,Int> {
        exact(o,"ticket","peers","limit");ticket(o)
        val peers=o.opt("peers") as? JSONArray ?: throw VaultException(VaultError.INVALID)
        demand(peers.length() in 1..16,VaultError.INVALID)
        val list=List(peers.length()) { n -> (peers.opt(n) as? String)?.also { NativeContactCodec.peer(it) } ?: throw VaultException(VaultError.INVALID) }
        demand(list.toSet().size==list.size,VaultError.INVALID)
        return list to integer(o,"limit",1,100).toInt()
    }
    /** {ticket, chats: [{peer, messages}]} in the order asked; each chat's rows exactly as page() checks and shapes them. */
    fun tails(ticket:String,scope:HistoryAccount,peers:List<String>,pages:List<HistoryPage>):JSONObject {
        demand(peers.size==pages.size,VaultError.INVALID)
        val chats=JSONArray()
        for((n,peer) in peers.withIndex())chats.put(JSONObject().put("peer",peer).put("messages",page(ticket,scope,peer,pages[n]).getJSONArray("messages")))
        return JSONObject().put("ticket",ticket).put("chats",chats)
    }
    fun marksRequest(o:JSONObject):List<String> {
        exact(o,"ticket","peers");ticket(o)
        val peers=o.opt("peers") as? JSONArray ?: throw VaultException(VaultError.INVALID)
        demand(peers.length()<=100,VaultError.INVALID)
        return List(peers.length()) { n -> (peers.opt(n) as? String)?.also { NativeContactCodec.peer(it) } ?: throw VaultException(VaultError.INVALID) }
    }
    /** {ticket, peer, id}: an invitation card of the chat with peer, by the page row id (`peer:envelopeId`). */
    fun invitationCard(o:JSONObject):Pair<String,String> {
        exact(o,"ticket","peer","id")
        val peer=string(o,"peer").also { NativeContactCodec.peer(it) };val id=string(o,"id")
        demand(id.startsWith("$peer:") && ID.matches(id.removePrefix("$peer:")),VaultError.INVALID)
        return peer to id
    }
    /** {ticket, group, invitationId}: one invitation by what its card names. */
    fun invitationKey(o:JSONObject):Pair<Long,String> {
        exact(o,"ticket","group","invitationId")
        val id=string(o,"invitationId");demand(ID.matches(id),VaultError.INVALID)
        return integer(o,"group",1,SAFE) to id
    }
    /** What a card shows: accepted, and until when the owner can add this account, or not accepted yet. */
    fun invitation(ticket:String,value:DmGroupInvitation?):JSONObject {
        val out=JSONObject().put("ticket",ticket).put("accepted",value!=null)
        if(value!=null)out.put("acceptedAt",value.acceptedAt).put("expiresAt",value.expiresAt)
        return out
    }
    /** The marks [marks] puts in its answer (gateway.chatMarks reads only these for it). */
    val MARK_KINDS=listOf(NativeHistoryStore.ChatMark.SEEN,NativeHistoryStore.ChatMark.CLEARED,NativeHistoryStore.ChatMark.MUTED,NativeHistoryStore.ChatMark.CAPTURE)
    fun marks(ticket:String,marks:Map<NativeHistoryStore.ChatMark,Map<String,Long>>):JSONObject {
        fun json(values:Map<String,Long>?)=JSONObject().also { out ->
            for((peer,at) in values ?: emptyMap()) { demand(at in -1..SAFE,VaultError.CORRUPT);out.put(peer,at) }
        }
        return JSONObject().put("ticket",ticket).put("seen",json(marks[NativeHistoryStore.ChatMark.SEEN]))
            .put("cleared",json(marks[NativeHistoryStore.ChatMark.CLEARED])).put("muted",json(marks[NativeHistoryStore.ChatMark.MUTED]))
            .put("capture",json(marks[NativeHistoryStore.ChatMark.CAPTURE]))
    }
    /** {ticket, peer, at}: seen up to / cleared before `at` (only forward), muted until `at` (-1 for good, 0 off) or the
     * screenshot choice (0 as in the app, 1 allowed, 2 refused); the store checks each mark's own range. */
    fun setMark(o:JSONObject):Pair<String,Long> {
        exact(o,"ticket","peer","at");ticket(o)
        val peer=string(o,"peer");NativeContactCodec.peer(peer)
        return peer to integer(o,"at",-1,SAFE)
    }
    /** {ticket, peer, logicalIds:[≤100 IDs]}: this account's own new messages in that chat. */
    fun deliveryRequest(o:JSONObject):Pair<String,List<String>> {
        exact(o,"ticket","peer","logicalIds");ticket(o)
        val peer=string(o,"peer");NativeContactCodec.peer(peer)
        val ids=o.opt("logicalIds") as? JSONArray ?: throw VaultException(VaultError.INVALID)
        demand(ids.length()<=100,VaultError.INVALID)
        return peer to List(ids.length()) { n -> (ids.opt(n) as? String)?.takeIf { ID.matches(it) } ?: throw VaultException(VaultError.INVALID) }
    }
    fun groupDeliveryRequest(o:JSONObject):Pair<Long,List<String>> {
        exact(o,"ticket","group","logicalIds");ticket(o)
        val group=integer(o,"group",1,SAFE)
        val ids=o.opt("logicalIds") as? JSONArray ?: throw VaultException(VaultError.INVALID)
        demand(ids.length()<=100,VaultError.INVALID)
        return group to List(ids.length()) { n -> (ids.opt(n) as? String)?.takeIf { ID.matches(it) } ?: throw VaultException(VaultError.INVALID) }
    }
    fun deliveryStates(ticket:String,states:Map<String,String>):JSONObject {
        val out=JSONObject()
        for((id,state) in states) { demand(ID.matches(id) && state in setOf("queued","sent","delivered","refused"),VaultError.CORRUPT);out.put(id,state) }
        return JSONObject().put("ticket",ticket).put("states",out)
    }
    fun opened(o:NativeDmTextGateway.Opened):JSONObject=JSONObject().put("protocol",2)
        .put("phase","pending").put("ticket",o.ticket).put("pubkey",o.account.account).put("server",o.account.server)
    fun ready(ticket:String)=JSONObject().put("protocol",2).put("phase","ready").put("ticket",ticket)
    /** Plaintext for rendering only, no signed envelopes, receipts, pickles or key material.
     * Projection is not an ACK. Raw history buffers are consumed/wiped even on corruption.
     */
    fun page(ticket:String,scope:HistoryAccount,peer:String,page:HistoryPage):JSONObject {
        try {
            val rows=JSONArray()
            for(message in page.messages) {
                val (header,body)=try {
                    DmChatContent.stored(message.body,message.logicalId,message.revision,message.timestamp,scope.server,scope.account)
                } catch(_:com.skammessenger.ratchet.DmChatContentException) { throw VaultException(VaultError.CORRUPT) }
                demand(message.chat=="dm:$peer" && message.logicalId=="${header.from}:${header.logicalId}" &&
                    message.revision==header.revision && message.timestamp==header.createdAt &&
                    header.server==scope.server &&
                    ((header.from==scope.account && header.to==peer) || (header.from==peer && header.to==scope.account)),VaultError.CORRUPT)
                // One entry per row, so the page's sequence count stays exact; the page folds revisions and reactions.
                val entry=JSONObject().put("id",message.logicalId).put("sender",header.from)
                    .put("ts",header.createdAt).put("revision",header.revision)
                when(val content=body?.body) {
                    null -> DmChatContent.invitationControl(message.body)?.let { control ->
                        // An invitation card: the group, the invitation and the genesis the invitee accepts (§9.1).
                        val invite=try { GroupRosterV2Wire.parseInviteControl(control) }
                            catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) } finally { control.fill(0) }
                        entry.put("kind","group-invite").put("group",invite.group).put("invitationId",invite.invitationId)
                            .put("genesis",invite.genesis)
                    } ?: entry.put("kind",if(DmChatContent.isUnreadable(message.body))"unreadable" else "unsupported")
                    is DmChatBody.Text -> {
                        entry.put("kind","text").put("text",content.text)
                        content.reply?.let { entry.put("reply",JSONObject().put("author",it.author).put("logicalId",it.logicalId).put("quote",it.quote)) }
                        content.forward?.let { entry.put("forward",JSONObject().put("author",it)) }
                    }
                    DmChatBody.Deleted -> entry.put("kind","deleted")
                    is DmChatBody.Reaction -> entry.put("kind","reaction")
                        .put("target",JSONObject().put("author",content.target.author).put("logicalId",content.target.logicalId))
                        .put("emoji",content.emoji)
                    is DmChatBody.Pin -> entry.put("kind","pin")
                        .put("target",JSONObject().put("author",content.target.author).put("logicalId",content.target.logicalId))
                        .put("pinned",content.pinned)
                    is DmChatBody.Ttl -> entry.put("kind","ttl").put("seconds",content.seconds)
                    is DmChatBody.Read -> entry.put("kind","read").put("upTo",content.upTo)
                    is DmChatBody.Call -> {
                        entry.put("kind","call").put("callId",content.callId).put("outcome",content.outcome)
                        content.durationMs?.let { entry.put("durationMs",it) }
                    }
                    is DmChatBody.Remove -> entry.put("kind","remove")
                        .put("target",JSONObject().put("author",content.target.author).put("logicalId",content.target.logicalId))
                    // A direct chat never stores a pot event or a clear (the codec refuses them there).
                    is DmChatBody.Pot, is DmChatBody.Clear -> throw VaultException(VaultError.CORRUPT)
                    // A gift record: written natively by the wallet's gift flow only (a page draft never names one).
                    is DmChatBody.Gift -> entry.put("kind","gift").put("asset",content.asset).put("hash",content.hash)
                        .put("address",content.address).put("amount",content.amount)
                    is DmChatBody.Media -> {
                        entry.put("kind","media").put("media",mediaRow(content.media))
                        content.caption?.let { entry.put("caption",it) }
                        content.forward?.let { entry.put("forward",JSONObject().put("author",it)) }
                    }
                }
                rows.put(entry)
            }
            return JSONObject().put("ticket",ticket).put("messages",rows).put("nextSequence",page.nextSequence ?: JSONObject.NULL)
        } finally { page.messages.forEach { it.wipe() } }
    }
}
