package com.skammessenger.history

import com.skammessenger.ratchet.*

/** Kind-10 subtype 3 is native DM state; 11/12/13 retain the reserved Olm kinds. All tags are encrypted. */
internal enum class DmStateFamily(val tag: Int, val kind: Int) {
    ACCOUNT(1,11), SESSION(2,12), OUTBOX(3,13), LIST(4,10), CERTIFICATE(5,10), BURN(6,10),
    ENROLLMENT(7,10), PREKEY_BATCH(8,10), ANCHOR(9,10), RECEIPT(10,10), PEER_FLOOR(11,10), PREPARED(12,10), ACCEPTED(13,10), FANOUT(14,10), LIST_STAMP(15,10), TEXT_ACCEPTANCE(16,10),
    ACK_WORK(17,10), ACK_QUEUE(18,10), ACK_READY(19,10), SEND_WORK(20,10), SEND_QUEUE(21,10), SEND_READY(22,10), DELIVERY_PROOF(23,10), DELIVERY_QUEUE(24,10), DELIVERY_READY(25,10), DELIVERY_STOP(26,10), CONTACT(27,10), CONTACT_PERMISSION(28,10), PUSH_ROUTE(29,10), GROUP_OUTBOUND(30,10), GROUP_INBOUND(31,10), GROUP_JOURNAL(32,10), GROUP_OUTBOX(33,10),
    GROUP_ROSTER(34,10), GROUP_ROSTER_HEAD(35,10), GROUP_CONTROL_ACCEPTANCE(36,10), GROUP_INVITATION(37,10), GROUP_CREATION(38,10), GROUP_SENT_INVITE(39,10), GROUP_KEY_SHARE(40,10),
    GROUP_SEND(41,10), GROUP_KEY_SHARE_SENT(42,10), GROUP_ACK(43,10), GROUP_SEND_QUEUE(44,10), GROUP_INFO(45,10), GROUP_MEMBERSHIP_WORK(46,10), GROUP_DIRECTORY(47,10), GROUP_CHAT_MARKS(48,10), GROUP_ENDED(49,10), GROUP_CLOSED(50,10),
    GROUP_ROOT_WORK(51,10), GROUP_MEMBER_TOLD(52,10), GROUP_EXIT(53,10), GROUP_OUTCOME(54,10), GROUP_OUTCOME_CURSOR(55,10),
    GROUP_PHOTO(56,10), PUSH_ASKED(57,10), OWN_PROFILE(58,10), PROFILE_TOLD(59,10), PEER_PROFILE(60,10), PEER_PHOTO(61,10), CONTACT_VERIFIED(62,10), KEPT_MEDIA(63,10), OUTBOX_ROWS(64,10),
    UI_SETTINGS(65,10), UI_PHOTO(66,10),
    // «Пространства»: NativeSpaceState.
    SPACE_INDEX(67,10), SPACE_DOC(68,10), SPACE_PART(69,10), SPACE_SHARE(70,10), PAYROLL_BOOK(71,10),
    // NativeHiddenMessages.
    HIDDEN_MESSAGES(72,10),
    // Review 2026-10-25: NativeModerationDecisions.
    MODERATION_DECISIONS(73,10),
    // NativeLinkPairs.
    LINK_PAIR(74,10), LINK_UPLOADS(75,10), LINK_PERMITS(76,10), LINK_MODE(77,10), LINK_INVITE(78,10),
    // NativeUiSettings.lines - the chat list's kept lines.
    LIST_LINES(79,10),
    // NativeChatLines - each chat's line, kept with what changes it.
    CHAT_LINE(80,10), CHAT_LINES_JOURNAL(81,10);
    val rowName get() = "dm-state-v1:$tag"
}
internal class DmStateKey(val family: DmStateFamily, fields: List<String> = emptyList()) {
    val fields = fields.toList()
    init { demand(fields.size<=5,VaultError.INVALID); fields.forEach { VaultFormat.textBound(it,256) } }
}
/** Restricted native interface, valid only inside the owning FULL transaction. */
internal interface DmStateRecords {
    fun get(key: DmStateKey): ByteArray?
    /** Whether [key] has a record, without reading it. Its content is authenticated wherever it is read. */
    fun has(key: DmStateKey): Boolean = get(key)?.let { it.fill(0); true } ?: false
    fun put(key: DmStateKey, payload: ByteArray, collection: List<String>? = null)
    fun delete(key: DmStateKey)
    fun contacts(afterRecordId: String?, limit: Int): NativeContactRows
    fun sessions(collection: List<String>): List<Pair<String,ByteArray>>
    fun groupOutboundRows(collection: List<String>): List<Pair<String,ByteArray>>
    fun randomId(): String
    fun <T> withPickleKey(block: (ByteArray)->T): T
    fun append(message: HistoryMessage, outgoing: Boolean): LocalCommit
    fun recordChatText(content: DmChatText): LocalCommit
    /** Any readable inner format (1 or 2); the caller authenticated or prepared it in this transaction. */
    fun recordChatMessage(message: DmChatMessage): LocalCommit
    /** Verified content this version cannot read, kept exactly as received under its routing header. */
    fun recordChatOpaque(header: DmChatHeader, body: ByteArray, listed: Boolean): LocalCommit
    /** Authenticated content received from the network: like [recordChatMessage], but another body under an existing
     * (author, logicalId, revision) is kept beside the first as a variant instead of a conflict, so two of the author's
     * devices revising at once, or a reused logicalId, never stop receiving. Variants never move the chat list. */
    fun receiveChatMessage(message: DmChatMessage): LocalCommit
    /** [recordChatOpaque] with the same variant rule as [receiveChatMessage]. */
    fun receiveChatOpaque(header: DmChatHeader, body: ByteArray, listed: Boolean): LocalCommit
    /** Whether the chat with peer holds author's message at this revision (its first body). */
    fun hasChatMessage(peer: String, author: String, logicalId: String, revision: Long): Boolean
    /** A copy of the first stored body of that chat row (the caller wipes it), or null when there is none. */
    fun chatBody(peer: String, author: String, logicalId: String, revision: Long): ByteArray?
    fun checkTextHistory(binding: DmTextAcceptance)
    /** Group history (2026-10-07), the counterpart of the chat methods above: rows of chat `group:<id>` keyed by
     * (group, author, logicalId, revision). A locally prepared message; only a new text or media moves the group list. */
    fun recordGroupMessage(message: GroupChatMessage): LocalCommit
    /** Authenticated group content from the network, with the variant rule of [receiveChatMessage]. */
    fun receiveGroupMessage(message: GroupChatMessage): LocalCommit
    /** Verified group content this version cannot read: a later format under its own header, or a foreign
     * unreadable wrapper under the envelope's identity. */
    fun receiveGroupOpaque(header: GroupChatHeader, body: ByteArray, listed: Boolean): LocalCommit
    fun hasGroupMessage(group: Long, author: String, logicalId: String, revision: Long): Boolean
    /** A copy of the first stored body of that group row (the caller wipes it), or null when there is none. */
    fun groupBody(group: Long, author: String, logicalId: String, revision: Long): ByteArray?
    /** Consume only a native-authenticated inbox ticket inside this SAME FULL transaction. */
    fun consumeInbox(item: NativeDmInboxItem)
}
internal data class OlmAnchor(val id: String, val ed25519: ByteArray, val curve25519: ByteArray)

internal object DmStateCodec {
    private const val VERSION=1
    private const val SUBTYPE=3
    private const val MAX=VaultFormat.MAX_ENVELOPE-2048
    private fun payloadMaximum(family:DmStateFamily)=if(family==DmStateFamily.ACCOUNT || family==DmStateFamily.SESSION)
        VaultFormat.MAX_DM_RECORD-2048 else MAX
    private const val SAFE=9007199254740991L
    private val signature=IdShape.SIG_86
    private val packetId=IdShape.ID_16
    fun record(key: DmStateKey,payload: ByteArray):ByteArray {
        demand(payload.size in 1..payloadMaximum(key.family),VaultError.INVALID)
        return VaultFormat.pack { int(VERSION);int(SUBTYPE);int(key.family.tag);int(key.fields.size)
            key.fields.forEach { text(it) };bytes(payload) }
    }
    fun payload(raw:ByteArray,key:DmStateKey):ByteArray {
        val d=VaultFormat.Decoder(raw)
        demand(d.int()==VERSION && d.int()==SUBTYPE && d.int()==key.family.tag)
        demand(d.int()==key.fields.size);key.fields.forEach { demand(d.text(256)==it,VaultError.WRONG_SCOPE) }
        val value=d.bytes(payloadMaximum(key.family))
        try { demand(value.isNotEmpty());d.end();return value } catch(e:Throwable) { value.fill(0);throw e }
    }
    fun collectionFields(raw:ByteArray,family:DmStateFamily,prefix:List<String>):List<String> {
        val d=VaultFormat.Decoder(raw)
        demand(d.int()==VERSION && d.int()==SUBTYPE && d.int()==family.tag)
        val count=d.int();demand(count in 0..5 && count==prefix.size+1)
        val fields=(0 until count).map { d.text(256) }
        demand(fields.take(prefix.size)==prefix,VaultError.WRONG_SCOPE)
        val value=d.bytes(payloadMaximum(family));try { demand(value.isNotEmpty());d.end() } finally { value.fill(0) }
        return fields
    }
    private inline fun <T> read(raw:ByteArray,block:(VaultFormat.Decoder)->T):T {
        val d=VaultFormat.Decoder(raw);demand(d.int()==VERSION);val result=block(d)
        try { d.end();return result } catch(e:Throwable) {
            when(result) { is EnrollmentRecord -> result.deviceSigningSecret.fill(0);is StoredSession -> result.pickle.fill(0) }
            throw e
        }
    }
    private fun positive(n:Long) { demand(n in 1..SAFE) }
    private fun nonnegative(n:Long) { demand(n>=0) }
    private fun sig(s:String) { demand(signature.matches(s)) }
    fun anchor(a:OlmAnchor):ByteArray {
        VaultFormat.id(a.id);demand(a.ed25519.size==32 && a.curve25519.size==32,VaultError.INVALID)
        return VaultFormat.pack { int(VERSION);text(a.id);bytes(a.ed25519);bytes(a.curve25519) }
    }
    fun anchor(raw:ByteArray):OlmAnchor=read(raw) { d ->
        val id=d.text(64);val ed=d.bytes(32);val curve=d.bytes(32)
        VaultFormat.id(id);demand(ed.size==32 && curve.size==32);OlmAnchor(id,ed,curve)
    }
    fun session(s:StoredSession):ByteArray {
        VaultFormat.textBound(s.sessionId,256);demand(s.pickle.size in 1..VaultFormat.MAX_DM_PICKLE,VaultError.INVALID);nonnegative(s.lastUsed)
        return VaultFormat.pack { int(VERSION);text(s.sessionId);long(s.lastUsed);bytes(s.pickle) }
    }
    fun session(raw:ByteArray):StoredSession=read(raw) { d ->
        val id=d.text(256);val at=d.long();val pickle=d.bytes(VaultFormat.MAX_DM_PICKLE)
        demand(id.isNotEmpty() && pickle.isNotEmpty());nonnegative(at);StoredSession(id,pickle,at)
    }
    fun outbox(r:OutboxRecord):ByteArray {
        listOf(r.peer,r.device,r.sessionId).forEach { VaultFormat.textBound(it,256) }
        demand(r.type in 0..1 && r.ciphertext.size in 1..VaultFormat.MAX_BODY,VaultError.INVALID);nonnegative(r.createdAt)
        return VaultFormat.pack { int(VERSION);text(r.peer);text(r.device);text(r.sessionId);int(r.type);long(r.createdAt);bytes(r.ciphertext) }
    }
    fun outbox(raw:ByteArray):OutboxRecord=read(raw) { d ->
        val peer=d.text(256);val device=d.text(256);val id=d.text(256);val type=d.int();val at=d.long();val ciphertext=d.bytes(VaultFormat.MAX_BODY)
        demand(peer.isNotEmpty() && device.isNotEmpty() && id.isNotEmpty() && type in 0..1 && ciphertext.isNotEmpty());nonnegative(at)
        OutboxRecord(peer,device,id,type,ciphertext,at)
    }
    /** The owner opts into the list bound; certificates keep the default 4096-byte bound.
     * Payload version and encoding stay unchanged.
     */
    private fun signedMaximum(maximum:Int):Int {
        demand(maximum==DeviceIdentity.MAX_BYTES || maximum==DeviceIdentity.MAX_LIST_BYTES,VaultError.INVALID)
        return maximum
    }
    fun signed(bytes:ByteArray,sig:String,maximum:Int=DeviceIdentity.MAX_BYTES):ByteArray {
        demand(bytes.size in 1..signedMaximum(maximum),VaultError.INVALID);sig(sig)
        return VaultFormat.pack { int(VERSION);bytes(bytes);text(sig) }
    }
    fun signed(raw:ByteArray,maximum:Int=DeviceIdentity.MAX_BYTES):Pair<ByteArray,String> = read(raw) { d ->
        val bytes=d.bytes(signedMaximum(maximum));val signature=d.text(86);demand(bytes.isNotEmpty());sig(signature);bytes to signature
    }
    private fun validate(r:EnrollmentRecord,scope:HistoryAccount) {
        demand(r.stage in listOf(DeviceEnrollment.STAGE_CREATED,DeviceEnrollment.STAGE_DEVICE_PUBLISHED,
            DeviceEnrollment.STAGE_KEYS_PUBLISHED,DeviceEnrollment.STAGE_REVOKED),VaultError.INVALID)
        positive(r.epoch);positive(r.listRevision)
        demand(r.deviceSigningSecret.size==64,VaultError.INVALID)
        demand(DeviceIdentity.verify(DmV2Wire.DEVICE_DOMAIN,r.certBytes,r.certSig,scope.account) &&
            DeviceIdentity.verify(DmV2Wire.DEVICE_LIST_DOMAIN,r.listBytes,r.listSig,scope.account),VaultError.INVALID)
        val cert=DeviceIdentity.parseCertificate(r.certBytes);val list=DeviceIdentity.parseDeviceList(r.listBytes)
        demand(cert.server==scope.server && cert.account==scope.account && list.server==scope.server && list.account==scope.account,VaultError.WRONG_SCOPE)
        demand(cert.device==r.deviceId && cert.epoch==r.epoch && cert.signingKey==r.deviceSigningKey &&
            cert.sha256==r.certSha256 && list.revision==r.listRevision,VaultError.INVALID)
        demand(r.deviceSigningSecret.copyOfRange(32,64).contentEquals(DeviceIdentity.decodeKey(r.deviceSigningKey)),VaultError.INVALID)
        val entry=list.devices.singleOrNull { it.device==r.deviceId } ?: throw VaultException(VaultError.INVALID)
        demand(entry.epoch==r.epoch && entry.revision==cert.revision && entry.certSha256==cert.sha256,VaultError.INVALID)
        if(r.stage!=DeviceEnrollment.STAGE_REVOKED) demand(entry.status=="active",VaultError.INVALID)
        r.error?.let { VaultFormat.textBound(it,1024,true) }
    }
    fun enrollment(r:EnrollmentRecord,scope:HistoryAccount):ByteArray {
        validate(r,scope)
        return VaultFormat.pack { int(VERSION);text(r.stage);text(r.deviceId);long(r.epoch);bytes(r.deviceSigningSecret)
            text(r.deviceSigningKey);bytes(r.certBytes);text(r.certSig);text(r.certSha256);bytes(r.listBytes);text(r.listSig)
            long(r.listRevision);int(if(r.error==null)0 else 1);r.error?.let { text(it) } }
    }
    fun enrollment(raw:ByteArray,scope:HistoryAccount):EnrollmentRecord=read(raw) { d ->
        val stage=d.text(32);val id=d.text(22);val epoch=d.long();val secret=d.bytes(64)
        try {
            val signing=d.text(43);val cert=d.bytes(DeviceIdentity.MAX_BYTES);val certSig=d.text(86);val sha=d.text(64)
            val list=d.bytes(DeviceIdentity.MAX_LIST_BYTES);val listSig=d.text(86);val revision=d.long();val flag=d.int();demand(flag in 0..1)
            EnrollmentRecord(stage,id,epoch,secret,signing,cert,certSig,sha,list,listSig,revision,if(flag==1)d.text(1024) else null)
                .also { validate(it,scope) }
        } catch(e:Throwable) { secret.fill(0);throw e }
    }
    private fun item(k:PrekeyBatchItem) {
        demand(IdShape.b64(11).matches(k.id) && IdShape.CHARS_43.matches(k.curve25519),VaultError.INVALID);sig(k.sig)
    }
    fun batch(r:PrekeyBatchRecord):ByteArray {
        positive(r.generation);positive(r.epoch);nonnegative(r.createdAt)
        demand(r.oneTime.size<=50 && (r.oneTime.isNotEmpty() || r.fallback!=null),VaultError.INVALID)
        demand(r.oneTime.map { it.id }.distinct().size==r.oneTime.size,VaultError.INVALID)
        r.oneTime.forEach(::item);r.fallback?.let(::item)
        return VaultFormat.pack { int(VERSION);long(r.generation);long(r.epoch);long(r.createdAt);int(r.oneTime.size)
            fun write(k:PrekeyBatchItem) { text(k.id);text(k.curve25519);text(k.sig) }
            r.oneTime.forEach(::write);int(if(r.fallback==null)0 else 1);r.fallback?.let(::write) }
    }
    fun batch(raw:ByteArray):PrekeyBatchRecord=read(raw) { d ->
        val gen=d.long();val epoch=d.long();val at=d.long();val count=d.int();demand(count in 0..50)
        fun get()=PrekeyBatchItem(d.text(11),d.text(43),d.text(86)).also(::item)
        val keys=(0 until count).map { get() };val flag=d.int();demand(flag in 0..1)
        val r=PrekeyBatchRecord(gen,epoch,keys,if(flag==1)get() else null,at)
        val checked=batch(r);checked.fill(0);r
    }
    fun prepared(r:PreparedDmPacket):ByteArray {
        demand(r.envelope.size in 1..DeviceIdentity.MAX_ENVELOPE_BYTES,VaultError.INVALID)
        VaultFormat.id(r.bodyDigest);nonnegative(r.at)
        demand(r.fanoutLogicalId==null || packetId.matches(r.fanoutLogicalId),VaultError.INVALID)
        DeviceIdentity.parseEnvelope(r.envelope)
        return VaultFormat.pack { int(2);bytes(r.envelope);text(r.bodyDigest);long(r.at)
            int(if(r.fanoutLogicalId==null)0 else 1);r.fanoutLogicalId?.let { text(it) } }
    }
    fun prepared(raw:ByteArray):PreparedDmPacket {
        val d=VaultFormat.Decoder(raw);demand(d.int()==2)
        val env=d.bytes(DeviceIdentity.MAX_ENVELOPE_BYTES)
        try {
            val digest=d.text(64);val at=d.long();val mode=d.int();demand(mode in 0..1)
            val logicalId=if(mode==1)d.text(22)else null;d.end()
            demand(logicalId==null || packetId.matches(logicalId))
            return PreparedDmPacket(env,digest,at,logicalId).also { val checked=prepared(it);checked.fill(0) }
        } catch(e:Throwable) { env.fill(0);throw e }
    }
    fun accepted(r:AcceptedDmPacket):ByteArray {
        demand(r.envelope.size in 1..DeviceIdentity.MAX_ENVELOPE_BYTES,VaultError.INVALID)
        // msgId 0: a chat envelope that came over the direct link (links without the internet), before its server copy.
        if(!(r.msgId==0L && r.canonicalText))positive(r.msgId)
        positive(r.receivingEpoch);nonnegative(r.at);sig(r.signature)
        DeviceIdentity.parseEnvelope(r.envelope)
        return VaultFormat.pack { int(2);bytes(r.envelope);text(r.signature);long(r.msgId);long(r.receivingEpoch);long(r.at)
            int(if(r.canonicalText)1 else 0) }
    }
    fun accepted(raw:ByteArray):AcceptedDmPacket {
        val d=VaultFormat.Decoder(raw)
        demand(d.int()==2) // Unissued shadow v1 lacks authenticated admission mode; never infer legacy.
        val env=d.bytes(DeviceIdentity.MAX_ENVELOPE_BYTES)
        try {
            val signature=d.text(86);val id=d.long();val epoch=d.long();val at=d.long();val mode=d.int()
            demand(mode in 0..1);d.end()
            return AcceptedDmPacket(env,signature,id,epoch,at,mode==1).also { val checked=accepted(it);checked.fill(0) }
        } catch(e:Throwable) { env.fill(0);throw e }
    }
    fun receipt(r:DurableReceipt):ByteArray {
        VaultFormat.id(r.digestHex);demand(r.kind=="stored" || r.kind=="stored-locked",VaultError.INVALID);nonnegative(r.at)
        return VaultFormat.pack { int(VERSION);text(r.digestHex);text(r.kind);long(r.at) }
    }
    fun receipt(raw:ByteArray):DurableReceipt=read(raw) { d ->
        val r=DurableReceipt(d.text(64),d.text(32),d.long());val checked=receipt(r);checked.fill(0);r
    }
}

/** Exact unsigned envelope fixed with the advanced ratchet. Signature is only produced AFTER its commit. */
internal data class PreparedDmPacket(val envelope:ByteArray, val bodyDigest:String, val at:Long, val fanoutLogicalId:String?=null)

internal data class AcceptedDmPacket(val envelope:ByteArray, val signature:String, val msgId:Long, val receivingEpoch:Long, val at:Long, val canonicalText:Boolean=false)
