package com.skammessenger.history

import com.skammessenger.ratchet.*

/** Megolm rows and the accepted roster chain ([GroupRosterChain] decides what is accepted) in the SAME native FULL
 * transaction as Olm/history/receipts. No network, ACK, export or migration. Anchor changes isolate all old group state. */
internal class NativeGroupState(private val records:DmStateRecords):GroupTx, GroupRosterTx {
    companion object {
        /** Counts the writes a group's shown view reads (its roster head, info document, ended and closed marks), any account:
         * NativeDmRuntime keeps the views it read until this moves. A write rolled back only costs
         * a read again. */
        val viewWrites=java.util.concurrent.atomic.AtomicLong()
    }
    // Point 50: every Megolm session copy this transaction hands out (decoded rows) or is given (the
    // engine's advanced, new or retired copies) holds a pickle - and an outbound one its index-0 key - in plain bytes; the
    // stored rows are encrypted copies of their own. The store wipes them all when its transaction ends (wipeSessionCopies);
    // nothing of them leaves the transaction (a KeyShare's key is wiped by its user inside it).
    private val outboundCopies=ArrayList<OutboundGroupSession>()
    private val inboundCopies=ArrayList<InboundGroupSession>()
    internal fun wipeSessionCopies() {
        outboundCopies.forEach(NativeGroupCodec::wipe);outboundCopies.clear()
        inboundCopies.forEach { it.pickle.fill(0) };inboundCopies.clear()
    }
    private fun generation():String? {
        val raw=records.get(DmStateKey(DmStateFamily.ANCHOR))
        if(raw==null) {
            val stray=records.get(DmStateKey(DmStateFamily.ACCOUNT))
            try { demand(stray==null,VaultError.CORRUPT) } finally { stray?.fill(0) }
            return null
        }
        val anchor=try { DmStateCodec.anchor(raw) } finally { raw.fill(0) }
        val account=records.get(DmStateKey(DmStateFamily.ACCOUNT)) ?: throw VaultException(VaultError.CORRUPT)
        account.fill(0);return anchor.id
    }
    private fun group(g:Long) { demand(g in 1..GroupV2Wire.MAX_SAFE,VaultError.INVALID) }
    private fun sid(s:String) { demand(GroupV2Wire.isSessionId(s),VaultError.INVALID) }
    private fun sender(s:SenderDevice):String {
        // The shapes checked without compiling a regex at each call (IdShape).
        demand(IdShape.KEY_32.matches(s.account) && IdShape.ID_16.matches(s.device) && s.epoch in 1..GroupV2Wire.MAX_SAFE,VaultError.INVALID)
        val raw=VaultFormat.pack { text("SKAM-group-state-sender-v1:");text(s.account);text(s.device);long(s.epoch) }
        return try { DeviceIdentity.sha256Hex(raw) } finally { raw.fill(0) }
    }
    private fun key(f:DmStateFamily,g:Long,s:SenderDevice,id:String,index:Long?=null):DmStateKey? {
        group(g);sid(id);val author=sender(s)
        index?.let { demand(it in 0..RatchetNative.U32_MAX,VaultError.INVALID) }
        val gen=generation() ?: return null
        return DmStateKey(f,listOf(gen,g.toString(),author,id)+if(index==null)emptyList() else listOf(index.toString()))
    }
    private fun <T> read(k:DmStateKey?,decode:(ByteArray)->T):T? {
        if(k==null)return null
        val raw=records.get(k) ?: return null
        return try { decode(raw) } finally { raw.fill(0) }
    }
    private fun put(k:DmStateKey,raw:ByteArray,immutable:Boolean=false,collection:List<String>?=null) {
        try {
            if(immutable) {
                val old=records.get(k)
                if(old!=null)try { demand(VaultFormat.equal(old,raw),VaultError.CONFLICT);return } finally { old.fill(0) }
            }
            records.put(k,raw,collection)
        } finally { raw.fill(0) }
    }
    override fun outboundSessions(group:Long):List<OutboundGroupSession> {
        group(group);val gen=generation() ?: return emptyList()
        val rows=records.groupOutboundRows(listOf(gen,group.toString()))
        val result=ArrayList<OutboundGroupSession>()
        try {
            for((id,raw) in rows) {
                val value=NativeGroupCodec.outbound(raw)
                if(value.sessionId!=id) { NativeGroupCodec.wipe(value);throw VaultException(VaultError.CORRUPT) }
                result.add(value)
            }
            outboundCopies.addAll(result)
            return result.sortedWith(compareByDescending<OutboundGroupSession> { it.createdAt }.thenBy { it.sessionId })
        } catch(e:Throwable) { result.forEach(NativeGroupCodec::wipe);throw e }
        finally { rows.forEach { it.second.fill(0) } }
    }
    override fun putOutbound(group:Long,session:OutboundGroupSession) {
        outboundCopies.add(session)
        group(group);sid(session.sessionId);val gen=generation() ?: throw VaultException(VaultError.UNAVAILABLE)
        val k=DmStateKey(DmStateFamily.GROUP_OUTBOUND,listOf(gen,group.toString(),session.sessionId))
        val raw=NativeGroupCodec.outbound(session)
        try {
            val old=records.get(k)
            if(old==null) {
                val rows=records.groupOutboundRows(listOf(gen,group.toString()))
                try { demand(rows.size<64,VaultError.FULL) } finally { rows.forEach { it.second.fill(0) } }
            } else try {
                val previous=NativeGroupCodec.outbound(old)
                try {
                    demand(previous.sessionId==session.sessionId,VaultError.CORRUPT)
                    demand(session.rosterRevision==previous.rosterRevision && session.createdAt==previous.createdAt &&
                        session.expiresAt==previous.expiresAt && session.grantDeadline==previous.grantDeadline &&
                        session.bootToken==previous.bootToken && session.createdElapsed==previous.createdElapsed &&
                        session.messages>=previous.messages && session.lastObservedAt>=previous.lastObservedAt,VaultError.CONFLICT)
                    demand(previous.retiredAt==null || (session.retiredAt==previous.retiredAt && session.pickle.isEmpty()),VaultError.CONFLICT)
                    demand(previous.shareAtCreation.isNotEmpty() || session.shareAtCreation.isEmpty(),VaultError.CONFLICT)
                    demand(session.shareAtCreation.isEmpty() || VaultFormat.equal(previous.shareAtCreation,session.shareAtCreation),VaultError.CONFLICT)
                } finally { NativeGroupCodec.wipe(previous) }
            } finally { old.fill(0) }
            records.put(k,raw,listOf(gen,group.toString()))
        } finally { raw.fill(0) }
    }
    override fun deleteOutbound(group:Long,sessionId:String) {
        group(group);sid(sessionId);val gen=generation() ?: return
        records.delete(DmStateKey(DmStateFamily.GROUP_OUTBOUND,listOf(gen,group.toString(),sessionId)))
    }
    override fun inbound(group:Long,sender:SenderDevice,sessionId:String):InboundGroupSession? =
        read(key(DmStateFamily.GROUP_INBOUND,group,sender,sessionId),NativeGroupCodec::inbound)?.also { inboundCopies.add(it) }
    override fun putInbound(group:Long,sender:SenderDevice,sessionId:String,session:InboundGroupSession) {
        inboundCopies.add(session)
        val k=key(DmStateFamily.GROUP_INBOUND,group,sender,sessionId) ?: throw VaultException(VaultError.UNAVAILABLE)
        val raw=NativeGroupCodec.inbound(session)
        try {
            val old=records.get(k)
            if(old!=null)try {
                val previous=NativeGroupCodec.inbound(old)
                try {
                    demand(session.rosterRevision==previous.rosterRevision && session.receivedAt==previous.receivedAt &&
                        session.floor>=previous.floor,VaultError.CONFLICT)
                    demand(!previous.retired || session.retired,VaultError.CONFLICT)
                } finally { previous.pickle.fill(0) }
            } finally { old.fill(0) }
            records.put(k,raw)
        } finally { raw.fill(0) }
    }
    override fun deleteInbound(group:Long,sender:SenderDevice,sessionId:String) {
        // Dropping a floor permits an old grant to recreate earlier decryptability. Erase via
        // namespace/slot destruction, never via a per-session deletion (including tombstones).
        val k=key(DmStateFamily.GROUP_INBOUND,group,sender,sessionId) ?: return
        val old=records.get(k) ?: return
        old.fill(0);throw VaultException(VaultError.UNAVAILABLE)
    }
    override fun journal(group:Long,sender:SenderDevice,sessionId:String,index:Long):JournalEntry? =
        read(key(DmStateFamily.GROUP_JOURNAL,group,sender,sessionId,index),NativeGroupCodec::journal)
    override fun putJournal(group:Long,sender:SenderDevice,sessionId:String,index:Long,entry:JournalEntry) {
        val k=key(DmStateFamily.GROUP_JOURNAL,group,sender,sessionId,index) ?: throw VaultException(VaultError.UNAVAILABLE)
        put(k,NativeGroupCodec.journal(entry),immutable=true)
    }
    private fun rosterKey(f:DmStateFamily,g:Long,revision:Long?=null):DmStateKey? {
        group(g);revision?.let { demand(it in 1..GroupRosterV2Wire.MAX_REVISION,VaultError.INVALID) }
        val gen=generation() ?: return null
        return DmStateKey(f,listOf(gen,g.toString())+listOfNotNull(revision?.toString()))
    }
    override fun rosterHead(group:Long):AcceptedRosterHead? =
        read(rosterKey(DmStateFamily.GROUP_ROSTER_HEAD,group)) { NativeGroupCodec.rosterHead(it,group) }
    override fun putRosterHead(head:AcceptedRosterHead) { putRosterHeadIfChanged(head) }
    /** [head] kept, unless the kept one is the same (2026-11-24, emulator: each group's roster read again every few minutes
     * wrote the same head again, the list read the group and folded its line again); whether it changed. The group list's
     * check below runs either way. */
    fun putRosterHeadIfChanged(head:AcceptedRosterHead):Boolean {
        val k=rosterKey(DmStateFamily.GROUP_ROSTER_HEAD,head.group) ?: throw VaultException(VaultError.UNAVAILABLE)
        val raw=NativeGroupCodec.rosterHead(head)
        val same=try { records.get(k)?.let { old -> try { VaultFormat.equal(old,raw) } finally { old.fill(0) } }==true }
            catch(error:Throwable) { raw.fill(0);throw error }
        if(same)raw.fill(0) else { viewWrites.incrementAndGet();ChatTouches.touch("group:"+head.group);put(k,raw) }
        // The group list shows a pinned group before its first message; a chain pinned before this list existed is listed once
        // its head moves.
        val listed=directory()
        if(listed.entries.none { it.group==head.group }) {
            val dk=directoryKey() ?: throw VaultException(VaultError.UNAVAILABLE)
            put(dk,DmGroupDirectoryCodec.encode(DmGroupDirectory(listed.entries+DmGroupDirectoryEntry(head.group,System.currentTimeMillis()))))
        }
        return !same
    }
    private fun directoryKey():DmStateKey? = generation()?.let { DmStateKey(DmStateFamily.GROUP_DIRECTORY,listOf(it)) }
    /** When the server last said this account no longer reads [group]'s chain ("Not a member"), or null: display only, the
     * pinned chain stays as it was (format: int version 1, long at). */
    /** This account's exit statement for [group] and its signature, kept before it is submitted (DmGroupExit), or null. */
    fun exit(group:Long):DmGroupExit? = read(rosterKey(DmStateFamily.GROUP_EXIT,group),DmGroupExitCodec::decode)
    /** Written once per membership: the same exit again is a repeat, another one a conflict until [removeExit]. */
    fun putExit(group:Long,value:DmGroupExit) {
        val k=rosterKey(DmStateFamily.GROUP_EXIT,group) ?: throw VaultException(VaultError.UNAVAILABLE)
        exit(group)?.let { old -> demand(old==value,VaultError.CONFLICT);return }
        put(k,DmGroupExitCodec.encode(value))
    }
    /** The kept exit no longer fits this account's membership (it was removed and added again): the next one is new. */
    fun removeExit(group:Long) { rosterKey(DmStateFamily.GROUP_EXIT,group)?.let { records.delete(it) } }
    private fun outcomeKey(group:Long,envelopeId:String):DmStateKey? {
        demand(IdShape.ID_16.matches(envelopeId),VaultError.INVALID)
        return rosterKey(DmStateFamily.GROUP_OUTCOME,group)?.let { DmStateKey(it.family,it.fields+envelopeId) }
    }
    /** The server's verified terminal outcome of a group envelope this device sent (DmGroupOutcome), or null. */
    fun outcome(group:Long,envelopeId:String):DmGroupOutcome? = read(outcomeKey(group,envelopeId),DmGroupOutcomeCodec::decode)
    /** Written once: a terminal outcome does not change. */
    fun putOutcome(group:Long,envelopeId:String,value:DmGroupOutcome) {
        val k=outcomeKey(group,envelopeId) ?: throw VaultException(VaultError.UNAVAILABLE)
        if(outcome(group,envelopeId)!=null)return
        put(k,DmGroupOutcomeCodec.encode(value))
    }
    private fun outcomeCursorKey():DmStateKey? = generation()?.let { DmStateKey(DmStateFamily.GROUP_OUTCOME_CURSOR,listOf(it)) }
    /** How far this device has read the server's signed outcomes of this account's group envelopes (an envelope id), 0 at first
     * (format: int version 1, long after). */
    fun outcomeCursor():Long = read(outcomeCursorKey()) { raw ->
        val d=VaultFormat.Decoder(raw);demand(d.int()==1);val after=d.long();d.end();demand(after in 0..GroupV2Wire.MAX_SAFE);after
    } ?: 0L
    fun putOutcomeCursor(after:Long) {
        val k=outcomeCursorKey() ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(after in 0..GroupV2Wire.MAX_SAFE,VaultError.INVALID)
        put(k,VaultFormat.pack { int(1);long(after) })
    }
    /** The decrypted photo of [group] this device keeps and the id of the
     * photo it is, or null (format: int version 1, text id, bytes JPEG). One per group: a newer one replaces it. */
    fun photo(group:Long):Pair<String,ByteArray>? = read(rosterKey(DmStateFamily.GROUP_PHOTO,group)) { raw ->
        val d=VaultFormat.Decoder(raw);demand(d.int()==1)
        val id=d.text(43);val bytes=d.bytes(GroupRosterV2Wire.MAX_PHOTO_BYTES.toInt())
        try { d.end();demand(KEY_32.matches(id) && bytes.isNotEmpty());id to bytes } catch(e:Throwable) { bytes.fill(0);throw e }
    }
    fun putPhoto(group:Long,id:String,bytes:ByteArray) {
        val k=rosterKey(DmStateFamily.GROUP_PHOTO,group) ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(KEY_32.matches(id) && bytes.size.toLong() in 1..GroupRosterV2Wire.MAX_PHOTO_BYTES,VaultError.INVALID)
        put(k,VaultFormat.pack { int(1);text(id);bytes(bytes) })
    }
    /** The kept photo is no longer the group's (the document removed it or names another one). */
    fun removePhoto(group:Long) { rosterKey(DmStateFamily.GROUP_PHOTO,group)?.let { records.delete(it) } }
    private val KEY_32=DmIdPatterns.KEY_32
    fun ended(group:Long):Long? = mark(DmStateFamily.GROUP_ENDED,group)
    fun putEnded(group:Long,at:Long?) { viewWrites.incrementAndGet();ChatTouches.touch("group:$group");putMark(DmStateFamily.GROUP_ENDED,group,at) }
    /** When the server closed [group] without a signed revision (its owner's account was deleted), as the server last said, or
     * null: display only, the pinned chain stays as it was (format: int version 1, long at). */
    fun closed(group:Long):Long? = mark(DmStateFamily.GROUP_CLOSED,group)
    fun putClosed(group:Long,at:Long?) { viewWrites.incrementAndGet();ChatTouches.touch("group:$group");putMark(DmStateFamily.GROUP_CLOSED,group,at) }
    private fun mark(family:DmStateFamily,group:Long):Long? = read(rosterKey(family,group)) { raw ->
        val d=VaultFormat.Decoder(raw);demand(d.int()==1);val at=d.long();d.end();demand(at in 0..GroupV2Wire.MAX_SAFE);at
    }
    private fun putMark(family:DmStateFamily,group:Long,at:Long?) {
        val k=rosterKey(family,group) ?: throw VaultException(VaultError.UNAVAILABLE)
        if(at==null) { records.delete(k);return }
        demand(at in 0..GroupV2Wire.MAX_SAFE,VaultError.INVALID)
        put(k,VaultFormat.pack { int(1);long(at) })
    }
    /** This device's marks of one group chat (DmGroupChatMarks); a group never marked has zeros. */
    fun chatMarks(group:Long):DmGroupChatMarks = read(rosterKey(DmStateFamily.GROUP_CHAT_MARKS,group),DmGroupChatMarksCodec::decode) ?: DmGroupChatMarks()
    fun putChatMarks(group:Long,value:DmGroupChatMarks) {
        val k=rosterKey(DmStateFamily.GROUP_CHAT_MARKS,group) ?: throw VaultException(VaultError.UNAVAILABLE)
        put(k,DmGroupChatMarksCodec.encode(value))
    }
    /** The groups this device pins, oldest pin first (DmGroupDirectory). */
    fun directory():DmGroupDirectory = read(directoryKey(),DmGroupDirectoryCodec::decode) ?: DmGroupDirectory(emptyList())
    override fun rosterRevision(group:Long,revision:Long):StoredRosterRevision? =
        read(rosterKey(DmStateFamily.GROUP_ROSTER,group,revision)) { NativeGroupCodec.rosterRevision(it,revision) }
    override fun putRosterRevision(group:Long,revision:StoredRosterRevision) {
        val k=rosterKey(DmStateFamily.GROUP_ROSTER,group,revision.revision) ?: throw VaultException(VaultError.UNAVAILABLE)
        put(k,NativeGroupCodec.rosterRevision(revision),immutable=true)
    }
    private fun invitationKey(group:Long,invitationId:String):DmStateKey? {
        demand(IdShape.ID_16.matches(invitationId),VaultError.INVALID)
        return rosterKey(DmStateFamily.GROUP_INVITATION,group)?.let { DmStateKey(it.family,it.fields+invitationId) }
    }
    private fun creationKey(requestId:String):DmStateKey? {
        demand(IdShape.ID_16.matches(requestId),VaultError.INVALID)
        val gen=generation() ?: return null
        return DmStateKey(DmStateFamily.GROUP_CREATION,listOf(gen,requestId))
    }
    fun creation(requestId:String):DmGroupCreation? = read(creationKey(requestId),DmGroupCreationCodec::decode)
    /** Written once per request: the exact genesis that request will ever submit. */
    fun putCreation(requestId:String,value:DmGroupCreation) {
        val k=creationKey(requestId) ?: throw VaultException(VaultError.UNAVAILABLE)
        creation(requestId)?.let { old -> demand(old==value,VaultError.CONFLICT);return }
        put(k,DmGroupCreationCodec.encode(value))
    }
    private fun keyShareKey(group:Long,session:String):DmStateKey? {
        sid(session)
        return rosterKey(DmStateFamily.GROUP_KEY_SHARE,group)?.let { DmStateKey(it.family,it.fields+session) }
    }
    fun keyShare(group:Long,session:String):DmGroupKeyShare? = read(keyShareKey(group,session),DmGroupKeyShareCodec::decode)
    /** Written once per session: the distribution prepared in the transaction that dropped the session's raw key. */
    fun putKeyShare(value:DmGroupKeyShare) {
        val k=keyShareKey(value.group,value.session) ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(keyShare(value.group,value.session)==null,VaultError.CONFLICT)
        put(k,DmGroupKeyShareCodec.encode(value),immutable=true)
    }
    private fun sentInviteKey(group:Long,invitee:String):DmStateKey? {
        demand(Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]").matches(invitee),VaultError.INVALID)
        return rosterKey(DmStateFamily.GROUP_SENT_INVITE,group)?.let { DmStateKey(it.family,it.fields+invitee) }
    }
    fun sentInvite(group:Long,invitee:String):DmGroupSentInvite? = read(sentInviteKey(group,invitee),DmGroupSentInviteCodec::decode)
    /** Written once per (group, invitee): the one invitation this owner sends that account for that group until an add uses
     * it ([removeSentInvite]). */
    fun putSentInvite(group:Long,invitee:String,value:DmGroupSentInvite) {
        val k=sentInviteKey(group,invitee) ?: throw VaultException(VaultError.UNAVAILABLE)
        val invite=value.invite()
        try { demand(invite.group==group && invite.toAccount==invitee,VaultError.INVALID) } finally { invite.bytes.fill(0) }
        sentInvite(group,invitee)?.let { old -> demand(old==value,VaultError.CONFLICT);return }
        put(k,DmGroupSentInviteCodec.encode(value))
    }
    /** The invitation was used by the invitee's add (the server consumed it): the next invitation to that account is a new one. */
    fun removeSentInvite(group:Long,invitee:String) { sentInviteKey(group,invitee)?.let { records.delete(it) } }
    fun invitation(group:Long,invitationId:String):DmGroupInvitation? =
        read(invitationKey(group,invitationId),DmGroupInvitationCodec::decode)
    /** The kept acceptance of one invitation: written again only for the same exact control (a renewed server receipt). */
    fun putInvitation(group:Long,invitationId:String,value:DmGroupInvitation) {
        val k=invitationKey(group,invitationId) ?: throw VaultException(VaultError.UNAVAILABLE)
        val invite=value.invite()
        try { demand(invite.group==group && invite.invitationId==invitationId,VaultError.INVALID) } finally { invite.bytes.fill(0) }
        invitation(group,invitationId)?.let { old -> demand(old.control==value.control,VaultError.CONFLICT) }
        put(k,DmGroupInvitationCodec.encode(value))
    }
    private fun sendKey(group:Long,logicalId:String,revision:Long):DmStateKey? {
        demand(Regex("[A-Za-z0-9_-]{21}[AQgw]").matches(logicalId) && revision in 0..1_000_000_000L,VaultError.INVALID)
        return rosterKey(DmStateFamily.GROUP_SEND,group)?.let { DmStateKey(it.family,it.fields+listOf(logicalId,revision.toString())) }
    }
    fun send(group:Long,logicalId:String,revision:Long):DmGroupSend? = read(sendKey(group,logicalId,revision),DmGroupSendCodec::decode)
    /** The next state of one message's send: its first attempt; the receipt or refusal of the current attempt (final); or
     * the next attempt while the current one is pending. The same value again is a repeat; anything else a conflict. */
    fun putSend(value:DmGroupSend) {
        val k=sendKey(value.group,value.logicalId,value.revision) ?: throw VaultException(VaultError.UNAVAILABLE)
        val old=send(value.group,value.logicalId,value.revision)
        if(old==value)return
        when {
            old==null -> demand(value.attempt==1 && value.pending,VaultError.CONFLICT)
            !old.pending -> throw VaultException(VaultError.CONFLICT)
            value.attempt==old.attempt -> demand(value.envelope==old.envelope && !value.pending,VaultError.CONFLICT)
            else -> demand(value.attempt==old.attempt+1 && value.pending && value.envelope!=old.envelope,VaultError.CONFLICT)
        }
        put(k,DmGroupSendCodec.encode(value))
    }
    private fun infoKey(group:Long,digest:String):DmStateKey? {
        demand(Regex("[0-9a-f]{64}").matches(digest),VaultError.INVALID)
        return rosterKey(DmStateFamily.GROUP_INFO,group)?.let { DmStateKey(it.family,it.fields+digest) }
    }
    /** The exact group-info document (name and photo) with this SHA-256, as this device made or received it. */
    fun info(group:Long,digest:String):ByteArray? = read(infoKey(group,digest)) { raw ->
        demand(DeviceIdentity.sha256Hex(raw)==digest)
        val doc=try { GroupRosterV2Wire.parseGroupInfo(raw) } catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) }
        demand(doc.group==group);raw.copyOf()
    }
    /** Written once per digest: the document's bytes are what the digest names. */
    fun putInfo(group:Long,document:ByteArray) {
        // Review 2026-11-24: a name or photo arriving after the roster head names the group to the chat list too.
        viewWrites.incrementAndGet();ChatTouches.touch("group:$group")
        val digest=DeviceIdentity.sha256Hex(document)
        val doc=try { GroupRosterV2Wire.parseGroupInfo(document) } catch(_:DeviceIdentityException) { throw VaultException(VaultError.INVALID) }
        demand(doc.group==group,VaultError.INVALID)
        val k=infoKey(group,digest) ?: throw VaultException(VaultError.UNAVAILABLE)
        put(k,document.copyOf(),immutable=true)
    }
    private fun membershipKey():DmStateKey? = generation()?.let { DmStateKey(DmStateFamily.GROUP_MEMBERSHIP_WORK,listOf(it)) }
    fun membershipWork():DmGroupMembershipWork =
        read(membershipKey(),DmGroupMembershipWorkCodec::decode) ?: DmGroupMembershipWork(emptyList(),emptyList())
    fun putMembershipWork(value:DmGroupMembershipWork) {
        val k=membershipKey() ?: throw VaultException(VaultError.UNAVAILABLE)
        put(k,DmGroupMembershipWorkCodec.encode(value))
    }
    private fun rootWorkKey():DmStateKey? = generation()?.let { DmStateKey(DmStateFamily.GROUP_ROOT_WORK,listOf(it)) }
    /** Groups another device of this account told this one about and this one has not pinned yet (DmGroupRootWork). */
    fun rootWork():DmGroupRootWork = read(rootWorkKey(),DmGroupRootWorkCodec::decode) ?: DmGroupRootWork(emptyList())
    fun putRootWork(value:DmGroupRootWork) {
        val k=rootWorkKey() ?: throw VaultException(VaultError.UNAVAILABLE)
        put(k,DmGroupRootWorkCodec.encode(value))
    }
    private fun toldKey(group:Long,device:String,epoch:Long):DmStateKey? {
        demand(Regex("[A-Za-z0-9_-]{21}[AQgw]").matches(device) && epoch in 1..GroupV2Wire.MAX_SAFE,VaultError.INVALID)
        return rosterKey(DmStateFamily.GROUP_MEMBER_TOLD,group)?.let { DmStateKey(it.family,it.fields+device+epoch.toString()) }
    }
    /** What this device last told another device of this account (device, epoch) about [group] (DmMemberTold), or null
     * (format: int version 2, long since, long at; version 1 has no time). */
    fun memberTold(group:Long,device:String,epoch:Long):DmMemberTold? = read(toldKey(group,device,epoch)) { raw ->
        val d=VaultFormat.Decoder(raw);val version=d.int();demand(version in 1..2)
        val since=d.long();val at=if(version==2)d.long() else 0L;d.end()
        demand(since in 1..GroupV2Wire.MAX_SAFE && at in 0..GroupV2Wire.MAX_SAFE);DmMemberTold(since,at)
    }
    fun putMemberTold(group:Long,device:String,epoch:Long,told:DmMemberTold) {
        val k=toldKey(group,device,epoch) ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(told.since in 1..GroupV2Wire.MAX_SAFE && told.at in 0..GroupV2Wire.MAX_SAFE,VaultError.INVALID)
        put(k,VaultFormat.pack { int(2);long(told.since);long(told.at) })
    }
    private fun sendQueueKey():DmStateKey? = generation()?.let { DmStateKey(DmStateFamily.GROUP_SEND_QUEUE,listOf(it)) }
    fun sendQueue():DmGroupSendQueue = read(sendQueueKey(),DmGroupSendQueueCodec::decode) ?: DmGroupSendQueue(emptyList())
    fun putSendQueue(value:DmGroupSendQueue) {
        val k=sendQueueKey() ?: throw VaultException(VaultError.UNAVAILABLE)
        put(k,DmGroupSendQueueCodec.encode(value))
    }
    private fun keyShareSentKey(group:Long,session:String):DmStateKey? {
        sid(session)
        return rosterKey(DmStateFamily.GROUP_KEY_SHARE_SENT,group)?.let { DmStateKey(it.family,it.fields+session) }
    }
    fun keyShareSent(group:Long,session:String):DmGroupKeyShareSent? = read(keyShareSentKey(group,session),DmGroupKeyShareSentCodec::decode)
    /** Once per session, after every prepared packet of its distribution was answered; a later mark changes nothing. */
    fun putKeyShareSent(value:DmGroupKeyShareSent) {
        val k=keyShareSentKey(value.group,value.session) ?: throw VaultException(VaultError.UNAVAILABLE)
        if(keyShareSent(value.group,value.session)!=null)return
        demand(keyShare(value.group,value.session)!=null,VaultError.INVALID)
        put(k,DmGroupKeyShareSentCodec.encode(value))
    }
    private fun ackKey(group:Long,from:SenderDevice,envelopeId:String):DmStateKey? {
        demand(IdShape.ID_16.matches(envelopeId),VaultError.INVALID)
        val author=sender(from)
        return rosterKey(DmStateFamily.GROUP_ACK,group)?.let { DmStateKey(it.family,it.fields+listOf(author,envelopeId)) }
    }
    fun ack(group:Long,from:SenderDevice,envelopeId:String):DmGroupAck? = read(ackKey(group,from,envelopeId),DmGroupAckCodec::decode)
    /** Written once PENDING with its exact bytes, then CONFIRMED or GONE for good; the same value again is a repeat. One kept
     * over the direct link (msgId 0) takes its server row's id once, still PENDING, before that. */
    fun putAck(value:DmGroupAck) {
        val k=ackKey(value.group,value.from,value.envelopeId) ?: throw VaultException(VaultError.UNAVAILABLE)
        val old=ack(value.group,value.from,value.envelopeId)
        if(old==value)return
        if(old==null)demand(value.status==DmAckStatus.PENDING,VaultError.CONFLICT)
        else if(old.msgId==0L)demand(value.msgId!=0L && value.status==DmAckStatus.PENDING && value.copy(msgId=0L)==old,VaultError.CONFLICT)
        else demand(old.status==DmAckStatus.PENDING && value.status!=DmAckStatus.PENDING && value.copy(status=old.status)==old,VaultError.CONFLICT)
        put(k,DmGroupAckCodec.encode(value))
    }
    override fun groupOutbox(envelopeId:String):GroupOutboxRecord? {
        VaultFormat.textBound(envelopeId,256);val gen=generation() ?: return null
        return read(DmStateKey(DmStateFamily.GROUP_OUTBOX,listOf(gen,envelopeId)),NativeGroupCodec::outbox)
    }
    override fun putGroupOutbox(envelopeId:String,record:GroupOutboxRecord) {
        VaultFormat.textBound(envelopeId,256);val gen=generation() ?: throw VaultException(VaultError.UNAVAILABLE)
        put(DmStateKey(DmStateFamily.GROUP_OUTBOX,listOf(gen,envelopeId)),NativeGroupCodec.outbox(record),immutable=true)
    }
}

/** Strict local binary records; family/index/scope are authenticated by DmStateCodec +
 * NativeHistoryStore. Account/server/slot/namespace are NOT exposed as SQLite columns. */
internal object NativeGroupCodec {
    private const val V=1
    private val KEY_32=Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID_16=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val HEX_32=Regex("[0-9a-f]{64}")
    private val SIG_64=Regex("[A-Za-z0-9_-]{85}[AQgw]")
    private fun validate(r:StoredRosterRevision) {
        demand(r.revision in 1..GroupRosterV2Wire.MAX_REVISION && r.listRevision>=1 && HEX_32.matches(r.digest) &&
            SIG_64.matches(r.sig) && SIG_64.matches(r.certSig) && SIG_64.matches(r.listSig) &&
            r.text.isNotEmpty() && r.certText.isNotEmpty() && r.listText.isNotEmpty(),VaultError.INVALID)
        demand(DeviceIdentity.sha256Hex(r.text.toByteArray(Charsets.UTF_8))==r.digest,VaultError.INVALID)
    }
    fun rosterRevision(r:StoredRosterRevision):ByteArray {
        validate(r)
        return VaultFormat.pack { int(V);long(r.revision);text(r.text);text(r.sig);text(r.certText);text(r.certSig)
            text(r.listText);text(r.listSig);long(r.listRevision);text(r.digest) }
    }
    fun rosterRevision(raw:ByteArray,revision:Long):StoredRosterRevision {
        val d=VaultFormat.Decoder(raw);demand(d.int()==V)
        val r=StoredRosterRevision(d.long(),d.text(GroupRosterV2Wire.MAX_ROSTER_BYTES),d.text(86),d.text(DeviceIdentity.MAX_BYTES),d.text(86),
            d.text(DeviceIdentity.MAX_LIST_BYTES),d.text(86),d.long(),d.text(64))
        d.end();demand(r.revision==revision)
        try { validate(r) } catch(_:VaultException) { throw VaultException(VaultError.CORRUPT) }
        return r
    }
    /** Members in the roster's own order (decoded key bytes), the owner and administrators among them, each member's start. */
    private fun validate(h:AcceptedRosterHead) {
        demand(h.group in 1..GroupV2Wire.MAX_SAFE && h.revision in 1..GroupRosterV2Wire.MAX_REVISION && HEX_32.matches(h.digest) &&
            HEX_32.matches(h.root.digest) && KEY_32.matches(h.root.owner),VaultError.INVALID)
        demand(h.members.size in 1..GroupRosterV2Wire.MAX_MEMBERS && h.members.all { KEY_32.matches(it) } &&
            h.members.toSet().size==h.members.size && GroupRosterV2Wire.sortKeys(h.members)==h.members && h.owner in h.members,VaultError.INVALID)
        demand(h.admins.all { it in h.members && it!=h.owner } && h.admins.toSet().size==h.admins.size &&
            GroupRosterV2Wire.sortKeys(h.admins)==h.admins,VaultError.INVALID)
        demand(h.info==null || HEX_32.matches(h.info),VaultError.INVALID)
        demand(h.since.keys==h.members.toSet() && h.since.values.all { it in 1..h.revision },VaultError.INVALID)
        demand(h.lifecycles.keys.all { it in h.members } && h.lifecycles.values.all { ID_16.matches(it) },VaultError.INVALID)
    }
    fun rosterHead(h:AcceptedRosterHead):ByteArray {
        validate(h)
        return VaultFormat.pack {
            int(V);long(h.group);long(h.revision);text(h.digest);text(h.root.digest);text(h.root.owner);text(h.owner)
            int(h.members.size);h.members.forEach { text(it);long(h.since.getValue(it)) }
            int(h.admins.size);h.admins.forEach { text(it) }
            text(h.info ?: "");int(if(h.closed)1 else 0)
            val lifecycles=h.members.filter { it in h.lifecycles }
            int(lifecycles.size);lifecycles.forEach { text(it);text(h.lifecycles.getValue(it)) }
        }
    }
    fun rosterHead(raw:ByteArray,group:Long):AcceptedRosterHead {
        val d=VaultFormat.Decoder(raw);demand(d.int()==V)
        val g=d.long();val revision=d.long();val digest=d.text(64);val root=GroupRosterRoot(d.text(64),d.text(43));val owner=d.text(43)
        val count=d.int();demand(count in 1..GroupRosterV2Wire.MAX_MEMBERS)
        val members=ArrayList<String>(count);val since=LinkedHashMap<String,Long>()
        repeat(count) { val m=d.text(43);members+=m;since[m]=d.long() }
        val adminCount=d.int();demand(adminCount in 0..GroupRosterV2Wire.MAX_MEMBERS)
        val admins=List(adminCount) { d.text(43) }
        val info=d.text(64).ifEmpty { null };val closed=d.int();demand(closed in 0..1)
        val lifecycleCount=d.int();demand(lifecycleCount in 0..count)
        val lifecycles=LinkedHashMap<String,String>();repeat(lifecycleCount) { lifecycles[d.text(43)]=d.text(22) }
        d.end();demand(g==group)
        val h=AcceptedRosterHead(g,revision,digest,root,owner,members,admins,info,closed==1,since,lifecycles)
        try { validate(h) } catch(_:VaultException) { throw VaultException(VaultError.CORRUPT) }
        return h
    }
    private const val MAX_PICKLE=16384 // Real adapter pickles ~1 KiB. Never arbitrary library JSON.
    fun wipe(s:OutboundGroupSession) { s.pickle.fill(0);s.shareAtCreation.fill(0) }
    private fun revision(n:Long) { demand(n in 1..GroupV2Wire.MAX_SAFE,VaultError.INVALID) }
    private fun index(n:Long) { demand(n in 0..RatchetNative.U32_MAX,VaultError.INVALID) }
    private fun time(n:Long) { demand(n>=0,VaultError.INVALID) }
    private fun validate(s:OutboundGroupSession) {
        demand(GroupV2Wire.isSessionId(s.sessionId),VaultError.INVALID);revision(s.rosterRevision)
        listOf(s.createdAt,s.expiresAt,s.grantDeadline,s.lastObservedAt,s.createdElapsed).forEach(::time)
        demand(s.expiresAt>s.createdAt && s.grantDeadline>=s.expiresAt,VaultError.INVALID)
        demand(s.messages in 0..RatchetNative.U32_MAX && s.shareAtCreation.size in listOf(0,229),VaultError.INVALID)
        VaultFormat.textBound(s.bootToken,256)
        if(s.retiredAt==null)demand(s.pickle.size in 1..MAX_PICKLE,VaultError.INVALID)
        else { time(s.retiredAt);demand(s.pickle.isEmpty(),VaultError.INVALID) }
    }
    fun outbound(s:OutboundGroupSession):ByteArray {
        validate(s)
        return VaultFormat.pack { int(V);text(s.sessionId);bytes(s.pickle);long(s.rosterRevision);long(s.createdAt)
            long(s.expiresAt);long(s.grantDeadline);long(s.lastObservedAt);text(s.bootToken);long(s.createdElapsed)
            long(s.messages);bytes(s.shareAtCreation);int(if(s.retiredAt==null)0 else 1);s.retiredAt?.let { long(it) } }
    }
    fun outbound(raw:ByteArray):OutboundGroupSession {
        val d=VaultFormat.Decoder(raw);demand(d.int()==V)
        val id=d.text(43);val pickle=d.bytes(MAX_PICKLE);var share:ByteArray?=null
        try {
            val rev=d.long();val created=d.long();val expires=d.long();val deadline=d.long();val observed=d.long()
            val boot=d.text(256);val elapsed=d.long();val messages=d.long();share=d.bytes(229)
            val mode=d.int();demand(mode in 0..1)
            val value=OutboundGroupSession(id,pickle,rev,created,expires,deadline,observed,boot,elapsed,messages,share,if(mode==1)d.long() else null)
            d.end();validate(value);return value
        } catch(e:Throwable) { pickle.fill(0);share?.fill(0);throw e }
    }
    private fun validate(s:InboundGroupSession) {
        revision(s.rosterRevision);time(s.receivedAt)
        if(s.retired)demand(s.floor==GroupSessionEngine.TERMINAL && s.pickle.isEmpty(),VaultError.INVALID)
        else { demand(s.provenance==InboundGroupSession.DIRECT && s.pickle.size in 1..MAX_PICKLE,VaultError.INVALID);index(s.floor) }
    }
    fun inbound(s:InboundGroupSession):ByteArray {
        validate(s);return VaultFormat.pack { int(V);bytes(s.pickle);long(s.rosterRevision);long(s.floor);text(s.provenance);long(s.receivedAt) }
    }
    fun inbound(raw:ByteArray):InboundGroupSession {
        val d=VaultFormat.Decoder(raw);demand(d.int()==V);val p=d.bytes(MAX_PICKLE)
        try { val s=InboundGroupSession(p,d.long(),d.long(),d.text(16),d.long());d.end();validate(s);return s }
        catch(e:Throwable) { p.fill(0);throw e }
    }
    private fun validate(j:JournalEntry) {
        time(j.at)
        when(j.kind) { JournalEntry.STORED -> VaultFormat.id(j.digestHex ?: throw VaultException(VaultError.INVALID))
            JournalEntry.EXPIRED -> demand(j.digestHex==null,VaultError.INVALID)
            else -> throw VaultException(VaultError.INVALID) }
    }
    fun journal(j:JournalEntry):ByteArray {
        validate(j);return VaultFormat.pack { int(V);text(j.kind);int(if(j.digestHex==null)0 else 1);j.digestHex?.let { text(it) };long(j.at) }
    }
    fun journal(raw:ByteArray):JournalEntry {
        val d=VaultFormat.Decoder(raw);demand(d.int()==V);val kind=d.text(16);val mode=d.int();demand(mode in 0..1)
        val j=JournalEntry(kind,if(mode==1)d.text(64) else null,d.long());d.end();validate(j);return j
    }
    private fun validate(r:GroupOutboxRecord) {
        revision(r.group);demand(GroupV2Wire.isSessionId(r.sessionId),VaultError.INVALID);index(r.index);time(r.createdAt)
        demand(r.ciphertext.size in 1..GroupV2Wire.MAX_CIPHERTEXT_BYTES,VaultError.INVALID)
    }
    fun outbox(r:GroupOutboxRecord):ByteArray {
        validate(r);return VaultFormat.pack { int(V);long(r.group);text(r.sessionId);long(r.index);bytes(r.ciphertext);long(r.createdAt) }
    }
    fun outbox(raw:ByteArray):GroupOutboxRecord {
        val d=VaultFormat.Decoder(raw);demand(d.int()==V);val group=d.long();val id=d.text(43);val index=d.long();val c=d.bytes(GroupV2Wire.MAX_CIPHERTEXT_BYTES)
        try { val r=GroupOutboxRecord(group,id,index,c,d.long());d.end();validate(r);return r }
        catch(e:Throwable) { c.fill(0);throw e }
    }
}
