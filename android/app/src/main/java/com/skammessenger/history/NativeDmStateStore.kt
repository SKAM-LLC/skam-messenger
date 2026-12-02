package com.skammessenger.history

import com.skammessenger.ratchet.*

/** One native transaction over Olm, device registry, enrollment, history and local receipts. No network/JS. */
internal interface NativeDmTx : VaultTx, DeviceRegistryTx, DmProtocolTx, GroupRosterTx {
    fun appendIncoming(message:HistoryMessage):LocalCommit
    fun prepareOutgoing(message:HistoryMessage):LocalCommit
    /** Logical history only. Caller authenticates incoming content or prepares all outgoing ratchets in this tx. */
    fun recordChatText(content:DmChatText):LocalCommit
    /** Format 1 or 2: a new message, an edit, a tombstone or a reaction (only new messages move the chat list). */
    fun recordChatMessage(message:DmChatMessage):LocalCommit
    /** Verified content this version cannot read (a later format, or a foreign unreadable wrapper). */
    fun recordChatOpaque(header:DmChatHeader,body:ByteArray,listed:Boolean):LocalCommit
    /** Received from the network: another body under an existing identity is kept as a variant, never a conflict. */
    fun receiveChatMessage(message:DmChatMessage):LocalCommit
    fun receiveChatOpaque(header:DmChatHeader,body:ByteArray,listed:Boolean):LocalCommit
    fun hasChatMessage(peer:String,author:String,logicalId:String,revision:Long):Boolean
    /** Group history: see [DmStateRecords.recordGroupMessage]. */
    fun recordGroupMessage(message:GroupChatMessage):LocalCommit
    fun receiveGroupMessage(message:GroupChatMessage):LocalCommit
    fun receiveGroupOpaque(header:GroupChatHeader,body:ByteArray,listed:Boolean):LocalCommit
    fun hasGroupMessage(group:Long,author:String,logicalId:String,revision:Long):Boolean
    /** A chat's kept list line (NativeChatLines), the journal of changed lines, the list's fold
     * put back over the version it read, and a line made stale by a change the vault cannot fold (a mark set outside). */
    fun chatLine(chat:String):NativeChatLines.Kept?
    fun chatLinesJournal():NativeChatLines.Journal
    fun putChatLine(chat:String,line:com.skammessenger.chats.ChatSummary.Line,seen:Long,cleared:Long,expected:Long,volatile:Boolean,policy:String):Long?
    fun staleChatLine(chat:String)
    fun groupBody(group:Long,author:String,logicalId:String,revision:Long):ByteArray?
    /** Fixed-size, authenticated version of the exact signed list; absent on older storage. */
    fun deviceListStamp(account:String):String?
    fun fanout(logicalId:String):DmFanoutManifest?
    fun putFanout(manifest:DmFanoutManifest)
    fun preparedPacket(id:String):PreparedDmPacket?
    fun putPreparedPacket(id:String,packet:PreparedDmPacket)
    /** Stored bytes only; the caller must verify/bind proof before using delivery metadata. */
    fun deliveryProof(envelopeId:String):DmDeliveryProof?
    fun putDeliveryProof(envelopeId:String,proof:DmDeliveryProof)
    /** Recovery scheduling record only, never delivery/expiry authority. */
    fun deliveryStop(envelopeId:String):DmDeliveryStop?
    fun putDeliveryStop(envelopeId:String,stop:DmDeliveryStop)
    fun acceptedPacket(id:String):AcceptedDmPacket?
    /** The one change an accepted packet allows (links without the internet): a chat envelope kept from the direct link (msgId
     * 0) takes its server copy's [msgId]; every other field stays byte for byte. */
    fun adoptAcceptedPacket(id:String,msgId:Long)
    fun putAcceptedPacket(id:String,packet:AcceptedDmPacket)
    fun textAcceptance(id:String):DmTextAcceptance?
    fun putTextAcceptance(id:String,binding:DmTextAcceptance)
    /** Group-control handling of one received DM envelope (never history; keys stay in Megolm). */
    fun chatBody(peer:String,author:String,logicalId:String,revision:Long):ByteArray?
    fun groupKeyShare(group:Long,session:String):DmGroupKeyShare?
    fun putGroupKeyShare(value:DmGroupKeyShare)
    fun groupKeyShareSent(group:Long,session:String):DmGroupKeyShareSent?
    fun putGroupKeyShareSent(value:DmGroupKeyShareSent)
    fun groupSend(group:Long,logicalId:String,revision:Long):DmGroupSend?
    fun putGroupSend(value:DmGroupSend)
    fun groupAck(group:Long,from:SenderDevice,envelopeId:String):DmGroupAck?
    fun putGroupAck(value:DmGroupAck)
    fun groupSendQueue():DmGroupSendQueue
    fun putGroupSendQueue(value:DmGroupSendQueue)
    fun groupInfo(group:Long,digest:String):ByteArray?
    fun putGroupInfo(group:Long,document:ByteArray)
    fun groupMembershipWork():DmGroupMembershipWork
    fun groupDirectory():DmGroupDirectory
    fun groupChatMarks(group:Long):DmGroupChatMarks
    fun groupEnded(group:Long):Long?
    fun putGroupEnded(group:Long,at:Long?)
    /** When the server said [group] is closed without a signed revision (its owner's account was deleted); display only. */
    fun groupClosed(group:Long):Long?
    fun putGroupClosed(group:Long,at:Long?)
    fun putGroupChatMarks(group:Long,value:DmGroupChatMarks)
    fun putGroupMembershipWork(value:DmGroupMembershipWork)
    fun groupRootWork():DmGroupRootWork
    fun putGroupRootWork(value:DmGroupRootWork)
    fun groupMemberTold(group:Long,device:String,epoch:Long):DmMemberTold?
    fun groupExit(group:Long):DmGroupExit?
    fun keptGroupPhoto(group:Long):Pair<String,ByteArray>?
    fun ownProfile():ProfileCard?
    fun putOwnProfile(card:ProfileCard)
    fun profileSwept():Pair<String,Long>?
    fun putProfileSwept(issued:String,at:Long)
    fun profileTold(peer:String,device:String,epoch:Long):ProfileTold?
    fun putProfileTold(peer:String,device:String,epoch:Long,told:ProfileTold)
    fun profileAsked():Boolean
    fun putProfileAsked(on:Boolean)
    fun photoAudience():PhotoAudience
    fun putPhotoAudience(a:PhotoAudience)
    fun profileShown(peer:String):String?
    fun putProfileShown(peer:String,issued:String)
    fun profileBare(peer:String):String?
    fun putProfileBare(peer:String,issued:String)
    fun ownProfileForeign():String?
    fun putOwnProfileForeign(issued:String)
    fun peerProfile(peer:String):ProfileCard?
    /** The link key halves of this device and each device of [peer] (links without the internet, NativeLinkPairs). */
    fun linkHalves(peer:String):List<LinkHalves>
    fun putLinkHalves(peer:String,halves:List<LinkHalves>)
    fun forgetLinkHalves(peer:String)
    /** The attachments sent over the direct link and not uploaded yet (NativeLinkUploads). */
    fun linkUploads():List<Pair<String,String>>
    fun putLinkUploads(list:List<Pair<String,String>>)
    /** What the server last said [peer] takes from this account (NativeLinkPermits), or null. */
    fun linkPermit(peer:String):Int?
    /** The way chosen for [peer] (LinkMode's code; 0 when none). */
    fun linkMode(peer:String):Long
    /** The accounts with a way chosen (NativeLinkModes.chosen), or null until the list was made. */
    fun linkChosen():List<String>?
    fun makeLinkChosen(peers:List<String>)
    /** When the way for [peer] was chosen (ms; 0 when none or not known). */
    fun linkModeSince(peer:String):Long
    fun putLinkMode(peer:String,code:Long,at:Long)
    /** [peer]'s proposed way waiting for this phone's person (NativeLinkInvites), or null. */
    fun linkInvite(peer:String):Long?
    fun putLinkInvite(peer:String,code:Long?)
    fun putLinkPermit(peer:String,bits:Int,at:Long)
    fun putPeerProfile(peer:String,card:ProfileCard):Boolean
    fun keptPeerPhoto(peer:String):Pair<String,ByteArray>?
    fun putKeptPeerPhoto(peer:String,id:String,bytes:ByteArray)
    fun removeKeptPeerPhoto(peer:String)
    fun verifiedMarks():List<String>
    fun keptMediaIndex():List<KeptMediaEntry>
    fun putKeptMediaIndex(entries:List<KeptMediaEntry>)
    fun outboxRows():List<Pair<String,String>>
    fun putOutboxRow(id:String,json:String)
    fun removeOutboxRow(id:String):Boolean
    /** This account's interface settings and chat background photo (NativeUiSettings). */
    fun uiSettings():String?
    fun putUiSettings(json:String?)
    /** The messages this account removed from its own view of [chat] (NativeHiddenMessages). */
    fun hiddenMessages(chat:String):Set<String>
    fun putHiddenMessages(chat:String,ids:Collection<String>)
    /** Review 2026-10-25: a group's removals and clears of others as first decided (NativeModerationDecisions). */
    fun moderationDecisions(chat:String):Map<String,Boolean>
    fun putModerationDecisions(chat:String,decided:Map<String,Boolean>)
    fun uiPhoto():ByteArray?
    fun putUiPhoto(bytes:ByteArray?)
    /** The chat list's kept lines (NativeUiSettings.lines). */
    fun listLines():ByteArray?
    fun putListLines(bytes:ByteArray?)
    fun putVerifiedMark(peer:String,on:Boolean):Boolean
    fun putKeptGroupPhoto(group:Long,id:String,bytes:ByteArray)
    /** «Пространства»: this account's spaces, their documents, parts, sends and payroll books. */
    fun spaces():NativeSpaceState
    fun removeKeptGroupPhoto(group:Long)
    fun groupOutcome(group:Long,envelopeId:String):DmGroupOutcome?
    fun putGroupOutcome(group:Long,envelopeId:String,value:DmGroupOutcome)
    fun groupOutcomeCursor():Long
    fun putGroupOutcomeCursor(after:Long)
    fun putGroupExit(group:Long,value:DmGroupExit)
    fun removeGroupExit(group:Long)
    fun putGroupMemberTold(group:Long,device:String,epoch:Long,told:DmMemberTold)
    /** A single-device packet the server admitted whose purpose is done (a group root told to another device of this account):
     * its exact bytes and staged ciphertext are not kept. */
    fun forgetPreparedPacket(id:String)
    fun groupSentInvite(group:Long,invitee:String):DmGroupSentInvite?
    fun removeGroupSentInvite(group:Long,invitee:String)
    fun putGroupSentInvite(group:Long,invitee:String,value:DmGroupSentInvite)
    fun groupCreation(requestId:String):DmGroupCreation?
    fun putGroupCreation(requestId:String,value:DmGroupCreation)
    fun groupInvitation(group:Long,invitationId:String):DmGroupInvitation?
    fun putGroupInvitation(group:Long,invitationId:String,value:DmGroupInvitation)
    fun controlAcceptance(id:String):DmControlAcceptance?
    fun putControlAcceptance(id:String,binding:DmControlAcceptance)
    fun checkTextHistory(binding:DmTextAcceptance)
    fun consumeInbox(item:NativeDmInboxItem)
    override fun receipt(id:String):DurableReceipt?
    override fun putReceipt(id:String,receipt:DurableReceipt)
    /** Journal metadata only, not source authorization, history proof or permission to send an ACK. */
    fun textAckQueue(device:String,epoch:Long):DmAckQueue
    /** The journal's index alone (ready and readable), without reading each entry's record (a receive's quick check). */
    fun textAckIndex(device:String,epoch:Long):DmAckQueue
    fun textAckWork(key:String,device:String,epoch:Long):DmAckWork?
    fun queueTextAck(work:DmAckWork):DmAckWork
    fun confirmTextAck(work:DmAckWork):DmAckWork
    /** [confirmTextAck] for several works of one device and epoch, the journal's index written once (NativeDmAckLedger.confirmAll). */
    fun confirmTextAcks(works:List<DmAckWork>):List<DmAckWork>
    /** A run's deferred journal index written (NativeDmAckLedger.flushDeferred): the run's last transaction, inside its commit. */
    fun flushTextAckIndex()
    fun goneTextAck(work:DmAckWork):DmAckWork
    fun fanoutSendQueue(device:String,epoch:Long):DmSendQueue
    fun fanoutSendWork(logicalId:String,device:String,epoch:Long):DmSendWork?
    fun queueFanoutSend(manifest:DmFanoutManifest):DmSendWork
    fun confirmFanoutSend(manifest:DmFanoutManifest,index:Int,receipt:SentReceipt):DmSendWork
    /** The server's final refusal of one fanout target ([NativeDmSendLedger.refuse]); no delivery work for it. */
    fun refuseFanoutSend(manifest:DmFanoutManifest,index:Int,reason:String):DmSendWork
    /** Recovery index only; neither presence nor removal grants delivery authority. */
    fun deliveryQueue(device:String,epoch:Long):DmDeliveryQueue
    fun removeDelivery(logicalId:String,device:String,epoch:Long)
}

/** A session-bound view; holds no root or pickle key, and every call is checked by NativeHistoryStore. */
internal class NativeDmStateStore internal constructor(
    private val history:NativeHistoryStore, private val session:HistorySession, private val scope:HistoryAccount,
    private val namespace:HistoryNamespace?=null,
) {
    val accountScope:HistoryAccount get()=scope
    fun <T> serializedSend(block:()->T):T=synchronized(history.dmSendDispatchMonitor) { block() }
    fun <T> transaction(block:NativeDmTx.()->T):T { val called=System.nanoTime();return try { history.dmTransaction(session,scope,namespace) { records ->
        IntakeClock.spot("enter",called) // the store's monitor, the slot's secrets and the namespace (diagnostics)
        val tx=Tx(SourceVersioned(records))
        try { tx.block().also { tx.flushChatLines() } } finally { tx.wipeGroupSessionCopies() } // Point 50: the Megolm copies of this transaction.
    } } catch(e:Throwable) { sourceVersion.incrementAndGet();throw e } } // undone writes move it too
    companion object {
        /** Moves with every write of a record the source check reads
         * (NativeDmMessageFlow.requireSource: the enrollment, own list and its stamp, certificates, burns, the Olm account and
         * its anchor) in any store of this process, and with every transaction that failed (its writes undone). While it
         * stays, an answer found from those records still holds. */
        val sourceVersion=java.util.concurrent.atomic.AtomicLong()
        private val SOURCE_FAMILIES=setOf(DmStateFamily.ACCOUNT,DmStateFamily.LIST,DmStateFamily.CERTIFICATE,DmStateFamily.BURN,
            DmStateFamily.ENROLLMENT,DmStateFamily.ANCHOR,DmStateFamily.LIST_STAMP)
    }
    /** The records of one transaction, moving [sourceVersion] before each write of a source family. */
    private class SourceVersioned(private val inner:DmStateRecords):DmStateRecords by inner {
        private fun bump(key:DmStateKey) { if(key.family in SOURCE_FAMILIES)sourceVersion.incrementAndGet() }
        override fun put(key:DmStateKey,payload:ByteArray,collection:List<String>?) { bump(key);inner.put(key,payload,collection) }
        override fun delete(key:DmStateKey) { bump(key);inner.delete(key) }
    }
    /** [block]'s transactions in one commit, each a savepoint of it (NativeHistoryStore.dmBatch); null: not on this Android,
     * nothing ran. Its namespace (the ordinary runtime's) is opened by each transaction inside, as alone. */
    /** The kept list lines' journal of the batch under way (NativeChatLines.Journals; null: none).. */
    @Volatile private var batchLines:NativeChatLines.Journals?=null
    fun <T> batch(block:()->T):T? = try { history.dmBatch(session,scope) {
        val outer=batchLines==null
        if(outer)batchLines=NativeChatLines.Journals()
        try { block().also { if(outer)transaction { (this as Tx).flushChatLines(batchEnd=true) } } } finally { if(outer)batchLines=null }
    } } catch(e:Throwable) { sourceVersion.incrementAndGet();throw e }
    fun ratchetView():RatchetStore=object:RatchetStore {
        override fun <T> transaction(block:RatchetTx.()->T):T=this@NativeDmStateStore.transaction { block() }
    }
    fun registryView():DeviceRegistryStore=object:DeviceRegistryStore {
        override fun <T> transaction(block:DeviceRegistryTx.()->T):T=this@NativeDmStateStore.transaction { block() }
    }
    fun enrollmentView():EnrollmentStore=object:EnrollmentStore {
        override val publicationMonitor:Any get()=history.dmEnrollmentDispatchMonitor
        override fun <T> transaction(block:EnrollmentStateTx.()->T):T=this@NativeDmStateStore.transaction { block() }
    }
    fun engine():DmSessionEngine=DmSessionEngine(ratchetView(),object:RatchetKeySource {
        override fun <T> use(tx:RatchetTx,block:(ByteArray)->T):T {
            val native=tx as? Tx ?: throw VaultException(VaultError.WRONG_SCOPE)
            demand(native.owner===this@NativeDmStateStore,VaultError.WRONG_SCOPE)
            return native.records.withPickleKey(block)
        }
    })
    /** Native-only key scope; no long-lived engine owns the slot pickle key. Use *In methods
     * with this exact tx. GroupStore short forms are deliberately forbidden here. */
    fun <T> withGroupEngine(tx:NativeDmTx,block:(GroupSessionEngine)->T):T {
        val native=tx as? Tx ?: throw VaultException(VaultError.WRONG_SCOPE)
        demand(native.owner===this,VaultError.WRONG_SCOPE)
        return native.records.withPickleKey { key ->
            val noNested=object:GroupStore {
                override fun <R> transaction(block:GroupTx.()->R):R = throw VaultException(VaultError.INVALID)
            }
            block(GroupSessionEngine(noNested,key))
        }
    }
    private inner class Tx(val records:DmStateRecords,private val groups:NativeGroupState=NativeGroupState(records)):NativeDmTx,
        GroupTx by groups, GroupRosterTx by groups {
        val owner get()=this@NativeDmStateStore
        fun wipeGroupSessionCopies()=groups.wipeSessionCopies()
        private val ackLedger=NativeDmAckLedger(records)
        private val sendLedger=NativeDmSendLedger(records)
        private val deliveryLedger=NativeDmDeliveryLedger(records)
        private fun key(f:DmStateFamily,vararg fields:String)=DmStateKey(f,fields.toList())
        private fun <T> read(k:DmStateKey,decode:(ByteArray)->T):T? {
            val bytes=records.get(k) ?: return null
            return try { decode(bytes) } finally { bytes.fill(0) }
        }
        private fun put(k:DmStateKey,raw:ByteArray,collection:List<String>?=null) {
            try { records.put(k,raw,collection) } finally { raw.fill(0) }
        }
        private fun anchor():OlmAnchor?=read(key(DmStateFamily.ANCHOR),DmStateCodec::anchor)
        private fun current():String? {
            val a=anchor()
            if(a==null) {
                demand(!records.has(key(DmStateFamily.ACCOUNT)))
                return null
            }
            // A published incarnation with missing account state is corruption, never permission to initialize anew.
            demand(records.has(key(DmStateFamily.ACCOUNT)),VaultError.CORRUPT)
            return a.id
        }
        override fun account():ByteArray? {
            current() ?: return null
            return records.get(key(DmStateFamily.ACCOUNT)) ?: throw VaultException(VaultError.CORRUPT)
        }
        override fun putAccount(pickle:ByteArray) {
            demand(pickle.isNotEmpty(),VaultError.INVALID)
            val old=anchor()
            if(old!=null) current() else demand(records.get(key(DmStateFamily.ACCOUNT))==null)
            val identity=records.withPickleKey { k -> RatchetNative.frames(RatchetNative.accountIdentityKeys(pickle,k)) }
            demand(identity.size==2 && identity[0].size==32 && identity[1].size==32)
            // An explicit account reset gets a new encrypted namespace; old sessions/retry packets cannot be reused.
            val fresh=old==null || !old.ed25519.contentEquals(identity[0]) || !old.curve25519.contentEquals(identity[1])
            if(fresh) put(key(DmStateFamily.ANCHOR),DmStateCodec.anchor(OlmAnchor(records.randomId(),identity[0],identity[1])))
            put(key(DmStateFamily.ACCOUNT),pickle.copyOf())
        }
        private fun sessionKey(peer:String,device:String,id:String):DmStateKey? = current()?.let { key(DmStateFamily.SESSION,it,peer,device,id) }
        override fun session(peer:String,device:String,sessionId:String):ByteArray? {
            val k=sessionKey(peer,device,sessionId) ?: return null
            val value=read(k,DmStateCodec::session) ?: return null
            demand(value.sessionId==sessionId);return value.pickle
        }
        override fun sessions(peer:String,device:String):List<StoredSession> {
            val generation=current() ?: return emptyList()
            val out=ArrayList<StoredSession>()
            val rows=records.sessions(listOf(generation,peer,device))
            try {
                for((id,body) in rows) {
                    val value=DmStateCodec.session(body)
                    if(value.sessionId!=id) { value.pickle.fill(0);throw VaultException(VaultError.CORRUPT) }
                    out.add(value)
                }
                return out.sortedWith(compareByDescending<StoredSession> { it.lastUsed }.thenBy { it.sessionId })
            } catch(e:Throwable) { out.forEach { it.pickle.fill(0) };throw e }
            finally { rows.forEach { it.second.fill(0) } }
        }
        override fun putSession(peer:String,device:String,sessionId:String,pickle:ByteArray,lastUsed:Long) {
            val generation=current() ?: throw VaultException(VaultError.UNAVAILABLE)
            put(key(DmStateFamily.SESSION,generation,peer,device,sessionId),DmStateCodec.session(StoredSession(sessionId,pickle,lastUsed)),listOf(generation,peer,device))
        }
        override fun deleteSession(peer:String,device:String,sessionId:String) {
            val k=sessionKey(peer,device,sessionId) ?: return
            records.delete(k)
        }
        override fun outbox(envelopeId:String):OutboxRecord? {
            val generation=current() ?: return null
            return read(key(DmStateFamily.OUTBOX,generation,envelopeId),DmStateCodec::outbox)
        }
        override fun putOutbox(envelopeId:String,record:OutboxRecord) {
            val generation=current() ?: throw VaultException(VaultError.UNAVAILABLE)
            val k=key(DmStateFamily.OUTBOX,generation,envelopeId);val raw=DmStateCodec.outbox(record)
            try {
                val old=records.get(k)
                try { if(old!=null) { demand(VaultFormat.equal(old,raw),VaultError.CONFLICT);return } }
                finally { old?.fill(0) }
                records.put(k,raw)
            } finally { raw.fill(0) }
        }
        override fun pinnedList(account:String):PinnedList?=read(key(DmStateFamily.LIST,account)) { raw ->
            val (kept,sig)=PinChecks.kept("list",account,raw) {
                val (bytes,sig)=DmStateCodec.signed(raw,DeviceIdentity.MAX_LIST_BYTES)
                demand(DeviceIdentity.verify(DmV2Wire.DEVICE_LIST_DOMAIN,bytes,sig,account))
                DeviceIdentity.parseDeviceList(bytes) to sig
            }
            val list=PinChecks.copy(kept)
            demand(list.account==account && list.server==scope.server,VaultError.WRONG_SCOPE);PinnedList(list,sig)
        }
        override fun learnedOwnList(account:String):PinnedList?=pinnedList(account)
        override fun deviceListStamp(account:String):String?=read(key(DmStateFamily.LIST_STAMP,account)) { raw ->
            demand(raw.size==32);VaultFormat.hex(raw)
        }
        override fun putPinnedList(account:String,list:DeviceList,signature:String) {
            demand(list.account==account && list.server==scope.server,VaultError.WRONG_SCOPE)
            demand(DeviceIdentity.verify(DmV2Wire.DEVICE_LIST_DOMAIN,list.bytes,signature,account),VaultError.INVALID)
            val parsed=DeviceIdentity.parseDeviceList(list.bytes)
            demand(parsed.account==account && parsed.server==scope.server,VaultError.WRONG_SCOPE)
            val encoded=DmStateCodec.signed(list.bytes,signature,DeviceIdentity.MAX_LIST_BYTES)
            val stamp=java.security.MessageDigest.getInstance("SHA-256").digest(encoded)
            put(key(DmStateFamily.LIST,account),encoded)
            put(key(DmStateFamily.LIST_STAMP,account),stamp)
        }
        override fun isBurned(account:String,device:String,epoch:Long):Boolean {
            demand(epoch>0,VaultError.INVALID)
            return read(key(DmStateFamily.BURN,account,device,epoch.toString())) { demand(it.contentEquals(byteArrayOf(1)));true } ?: false
        }
        override fun burn(account:String,device:String,epoch:Long) {
            demand(epoch>0,VaultError.INVALID);put(key(DmStateFamily.BURN,account,device,epoch.toString()),byteArrayOf(1))
        }
        override fun certificate(account:String,device:String):PinnedCertificate?=read(key(DmStateFamily.CERTIFICATE,account,device)) { raw ->
            val (kept,sig)=PinChecks.kept("certificate",account,raw) {
                val (bytes,sig)=DmStateCodec.signed(raw)
                demand(DeviceIdentity.verify(DmV2Wire.DEVICE_DOMAIN,bytes,sig,account))
                DeviceIdentity.parseCertificate(bytes) to sig
            }
            val cert=PinChecks.copy(kept)
            demand(cert.account==account && cert.server==scope.server && cert.device==device,VaultError.WRONG_SCOPE);PinnedCertificate(cert,sig)
        }
        override fun putCertificate(account:String,cert:DeviceCertificate,signature:String) {
            demand(cert.account==account && cert.server==scope.server,VaultError.WRONG_SCOPE)
            demand(DeviceIdentity.verify(DmV2Wire.DEVICE_DOMAIN,cert.bytes,signature,account),VaultError.INVALID)
            val parsed=DeviceIdentity.parseCertificate(cert.bytes)
            demand(parsed.account==account && parsed.server==scope.server && parsed.device==cert.device,VaultError.WRONG_SCOPE)
            put(key(DmStateFamily.CERTIFICATE,account,cert.device),DmStateCodec.signed(cert.bytes,signature))
        }
        override fun enrollment():EnrollmentRecord?=read(key(DmStateFamily.ENROLLMENT)) { DmStateCodec.enrollment(it,scope) }
        override fun putEnrollment(record:EnrollmentRecord) {
            // Validate all signed enrollment material before creating any journal witness.
            val raw=DmStateCodec.enrollment(record,scope)
            var previous:EnrollmentRecord?=null
            try {
                previous=enrollment()
                if(record.stage==DeviceEnrollment.STAGE_CREATED &&
                    (previous==null || previous.deviceId!=record.deviceId || previous.epoch!=record.epoch)) {
                    ackLedger.seed(record.deviceId,record.epoch)
                    sendLedger.seed(record.deviceId,record.epoch)
                    deliveryLedger.seed(record.deviceId,record.epoch)
                }
                records.put(key(DmStateFamily.ENROLLMENT),raw)
            } finally { previous?.deviceSigningSecret?.fill(0);raw.fill(0) }
        }
        override fun textAckQueue(device:String,epoch:Long)=ackLedger.queue(device,epoch)
        override fun textAckIndex(device:String,epoch:Long)=ackLedger.index(device,epoch)
        override fun textAckWork(key:String,device:String,epoch:Long)=ackLedger.work(key,device,epoch)
        override fun queueTextAck(work:DmAckWork)=ackLedger.enqueue(work)
        override fun confirmTextAck(work:DmAckWork)=ackLedger.confirm(work)
        override fun confirmTextAcks(works:List<DmAckWork>)=ackLedger.confirmAll(works)
        override fun flushTextAckIndex()=ackLedger.flushDeferred()
        override fun goneTextAck(work:DmAckWork)=ackLedger.gone(work)
        override fun fanoutSendQueue(device:String,epoch:Long)=sendLedger.queue(device,epoch)
        override fun fanoutSendWork(logicalId:String,device:String,epoch:Long)=sendLedger.work(logicalId,device,epoch)
        override fun queueFanoutSend(manifest:DmFanoutManifest):DmSendWork {
            checkFanoutScope(manifest);return sendLedger.enqueue(manifest)
        }
        override fun confirmFanoutSend(manifest:DmFanoutManifest,index:Int,receipt:SentReceipt):DmSendWork {
            checkFanoutScope(manifest)
            demand(index in manifest.targets.indices,VaultError.INVALID)
            val previous=sendLedger.work(manifest.key,manifest.fromDevice,manifest.fromEpoch)
                ?: throw VaultException(VaultError.CORRUPT)
            val changed=previous.admissions[index]==null
            val updated=sendLedger.confirm(manifest,index,receipt)
            if(changed)NativeChange.deliveryMoved() // the open chat's tick: "sent"
            // The same FULL transaction publishes admission AND its discoverable recovery work.
            // Capacity/failure rolls both back; an exact repeated admission cannot requeue a
            // completed delivery or fabricate a missing journal witness.
            deliveryLedger.queue(manifest.fromDevice,manifest.fromEpoch)
            if(changed)deliveryLedger.enqueue(manifest.key,manifest.fromDevice,manifest.fromEpoch)
            return updated
        }
        override fun refuseFanoutSend(manifest:DmFanoutManifest,index:Int,reason:String):DmSendWork {
            checkFanoutScope(manifest)
            demand(index in manifest.targets.indices,VaultError.INVALID)
            return sendLedger.refuse(manifest,index,reason).also { NativeChange.deliveryMoved() }
        }
        override fun deliveryQueue(device:String,epoch:Long)=deliveryLedger.queue(device,epoch)
        override fun removeDelivery(logicalId:String,device:String,epoch:Long)=deliveryLedger.remove(logicalId,device,epoch)
        override fun pendingPrekeyBatch():PrekeyBatchRecord?=read(key(DmStateFamily.PREKEY_BATCH),DmStateCodec::batch)
        override fun putPendingPrekeyBatch(record:PrekeyBatchRecord?) {
            val k=key(DmStateFamily.PREKEY_BATCH)
            if(record==null)records.delete(k) else {
                val current=enrollment() ?: throw VaultException(VaultError.UNAVAILABLE)
                try { demand(current.epoch==record.epoch,VaultError.WRONG_SCOPE);put(k,DmStateCodec.batch(record)) }
                finally { current.deviceSigningSecret.fill(0) }
            }
        }
        override fun peerProtocolFloor(peer:String):Int {
            DmProtocolPolicy.requirePeer(peer)
            return read(key(DmStateFamily.PEER_FLOOR,peer)) { demand(it.contentEquals(byteArrayOf(2)));2 } ?: 1
        }
        override fun rememberV2(peer:String) {
            // Written once, not again with every message (the same byte each time).
            DmProtocolPolicy.requirePeer(peer);if(peerProtocolFloor(peer)==2)return
            put(key(DmStateFamily.PEER_FLOOR,peer),byteArrayOf(2))
        }
        override fun fanout(logicalId:String):DmFanoutManifest? {
            val generation=current() ?: return null
            val plan=read(key(DmStateFamily.FANOUT,generation,logicalId),DmFanoutCodec::decode) ?: return null
            demand(plan.key==logicalId,VaultError.CORRUPT) // "logicalId" here is the fanout key.
            checkFanoutScope(plan)
            return plan
        }
        private fun checkFanoutScope(plan:DmFanoutManifest) {
            val expected=setOf(scope.account,plan.peer)
            demand(plan.snapshots.map { it.account }.toSet()==expected,VaultError.WRONG_SCOPE)
            demand(plan.targets.all { it.account in expected && (it.account!=scope.account || it.device!=plan.fromDevice) },VaultError.WRONG_SCOPE)
        }
        override fun putFanout(manifest:DmFanoutManifest) {
            val generation=current() ?: throw VaultException(VaultError.UNAVAILABLE)
            checkFanoutScope(manifest)
            val k=key(DmStateFamily.FANOUT,generation,manifest.key);val raw=DmFanoutCodec.encode(manifest)
            try {
                val old=records.get(k)
                try { demand(old==null || VaultFormat.equal(old,raw),VaultError.CONFLICT) } finally { old?.fill(0) }
                records.put(k,raw)
            } finally { raw.fill(0) }
        }
        override fun preparedPacket(id:String):PreparedDmPacket? {
            val generation=current() ?: return null
            return read(key(DmStateFamily.PREPARED,generation,id),DmStateCodec::prepared)
        }
        override fun putPreparedPacket(id:String,packet:PreparedDmPacket) {
            val generation=current() ?: throw VaultException(VaultError.UNAVAILABLE)
            val k=key(DmStateFamily.PREPARED,generation,id);val raw=DmStateCodec.prepared(packet)
            try { val old=records.get(k);try { demand(old==null || VaultFormat.equal(old,raw),VaultError.CONFLICT) } finally { old?.fill(0) };records.put(k,raw) }
            finally { raw.fill(0) }
        }
        override fun deliveryProof(envelopeId:String):DmDeliveryProof? {
            demand(envelopeId.matches(PinChecks.ENVELOPE_ID),VaultError.INVALID)
            val generation=current() ?: return null
            return read(key(DmStateFamily.DELIVERY_PROOF,generation,envelopeId),DmDeliveryProofCodec::decode)
        }
        override fun putDeliveryProof(envelopeId:String,proof:DmDeliveryProof) {
            demand(envelopeId.matches(PinChecks.ENVELOPE_ID),VaultError.INVALID)
            NativeChange.deliveryMoved() // the open chat's tick: "delivered"
            val generation=current() ?: throw VaultException(VaultError.UNAVAILABLE)
            val k=key(DmStateFamily.DELIVERY_PROOF,generation,envelopeId);val raw=DmDeliveryProofCodec.encode(proof)
            try {
                val old=records.get(k)
                if(old!=null)try {
                    demand(VaultFormat.equal(old,raw),VaultError.CONFLICT)
                    return // Exact duplicate preserves the original record/nonce/first acceptance time.
                } finally { old.fill(0) }
                records.put(k,raw)
            } finally { raw.fill(0) }
        }
        override fun deliveryStop(envelopeId:String):DmDeliveryStop? {
            demand(envelopeId.matches(PinChecks.ENVELOPE_ID),VaultError.INVALID)
            val generation=current() ?: return null
            return read(key(DmStateFamily.DELIVERY_STOP,generation,envelopeId),DmDeliveryStopCodec::decode)?.also {
                demand(it.envelopeId==envelopeId,VaultError.CORRUPT)
            }
        }
        override fun putDeliveryStop(envelopeId:String,stop:DmDeliveryStop) {
            demand(envelopeId==stop.envelopeId,VaultError.WRONG_SCOPE)
            val generation=current() ?: throw VaultException(VaultError.UNAVAILABLE)
            val k=key(DmStateFamily.DELIVERY_STOP,generation,envelopeId);val raw=DmDeliveryStopCodec.encode(stop)
            try {
                val old=records.get(k)
                if(old!=null)try { demand(VaultFormat.equal(old,raw),VaultError.CONFLICT);return }
                finally { old.fill(0) }
                records.put(k,raw)
            } finally { raw.fill(0) }
        }
        override fun acceptedPacket(id:String):AcceptedDmPacket?=read(key(DmStateFamily.ACCEPTED,id),DmStateCodec::accepted)
        override fun adoptAcceptedPacket(id:String,msgId:Long) {
            val k=key(DmStateFamily.ACCEPTED,id);val old=records.get(k) ?: throw VaultException(VaultError.CORRUPT)
            try {
                val prior=DmStateCodec.accepted(old)
                try {
                    demand(prior.msgId==0L && prior.canonicalText && msgId in 1..9007199254740991L,VaultError.CONFLICT)
                    val raw=DmStateCodec.accepted(prior.copy(msgId=msgId))
                    try { records.put(k,raw) } finally { raw.fill(0) }
                } finally { prior.envelope.fill(0) }
            } finally { old.fill(0) }
        }
        override fun putAcceptedPacket(id:String,packet:AcceptedDmPacket) {
            val k=key(DmStateFamily.ACCEPTED,id);val raw=DmStateCodec.accepted(packet)
            try { val old=records.get(k);try { demand(old==null || VaultFormat.equal(old,raw),VaultError.CONFLICT) } finally { old?.fill(0) };records.put(k,raw) }
            finally { raw.fill(0) }
        }
        override fun controlAcceptance(id:String):DmControlAcceptance?=read(key(DmStateFamily.GROUP_CONTROL_ACCEPTANCE,id),DmControlAcceptanceCodec::decode)
        override fun putControlAcceptance(id:String,binding:DmControlAcceptance) {
            val k=key(DmStateFamily.GROUP_CONTROL_ACCEPTANCE,id);val raw=DmControlAcceptanceCodec.encode(binding)
            try {
                val old=records.get(k)
                try { demand(old==null || VaultFormat.equal(old,raw),VaultError.CONFLICT) } finally { old?.fill(0) }
                records.put(k,raw)
            } finally { raw.fill(0) }
        }
        override fun textAcceptance(id:String):DmTextAcceptance?=read(key(DmStateFamily.TEXT_ACCEPTANCE,id),DmTextAcceptanceCodec::decode)
        override fun putTextAcceptance(id:String,binding:DmTextAcceptance) {
            records.checkTextHistory(binding)
            val k=key(DmStateFamily.TEXT_ACCEPTANCE,id);val raw=DmTextAcceptanceCodec.encode(binding)
            try {
                val old=records.get(k)
                try { demand(old==null || VaultFormat.equal(old,raw),VaultError.CONFLICT) } finally { old?.fill(0) }
                records.put(k,raw)
            } finally { raw.fill(0) }
        }
        override fun checkTextHistory(binding:DmTextAcceptance)=records.checkTextHistory(binding)
        override fun consumeInbox(item:NativeDmInboxItem)=records.consumeInbox(item)
        override fun appendIncoming(message:HistoryMessage):LocalCommit=records.append(message,false).also { lineStale(message.chat) }
        override fun prepareOutgoing(message:HistoryMessage):LocalCommit=records.append(message,true).also { lineStale(message.chat) }
        override fun recordChatText(content:DmChatText):LocalCommit=records.recordChatText(content).also { c ->
            dmStored(c,DmChatMessage(content.server,content.from,content.to,content.logicalId,content.revision,content.createdAt,
                DmChatBody.Text(content.text),1)) }
        override fun recordChatMessage(message:DmChatMessage):LocalCommit=records.recordChatMessage(message).also { dmStored(it,message) }
        override fun recordChatOpaque(header:DmChatHeader,body:ByteArray,listed:Boolean):LocalCommit=
            records.recordChatOpaque(header,body,listed).also { if(!it.duplicate && !it.variant)lineStale(dmChat(header.from,header.to)) }
        override fun receiveChatMessage(message:DmChatMessage):LocalCommit=records.receiveChatMessage(message).also { dmStored(it,message) }
        override fun receiveChatOpaque(header:DmChatHeader,body:ByteArray,listed:Boolean):LocalCommit=
            records.receiveChatOpaque(header,body,listed).also { if(!it.duplicate && !it.variant)lineStale(dmChat(header.from,header.to)) }
        override fun hasChatMessage(peer:String,author:String,logicalId:String,revision:Long)=records.hasChatMessage(peer,author,logicalId,revision)
        override fun chatBody(peer:String,author:String,logicalId:String,revision:Long)=records.chatBody(peer,author,logicalId,revision)
        override fun recordGroupMessage(message:GroupChatMessage):LocalCommit=records.recordGroupMessage(message).also { groupStored(it,message) }
        override fun receiveGroupMessage(message:GroupChatMessage):LocalCommit=records.receiveGroupMessage(message).also { groupStored(it,message) }
        override fun receiveGroupOpaque(header:GroupChatHeader,body:ByteArray,listed:Boolean):LocalCommit=
            records.receiveGroupOpaque(header,body,listed).also { if(!it.duplicate && !it.variant)lineStale("group:${header.group}") }
        override fun hasGroupMessage(group:Long,author:String,logicalId:String,revision:Long)=records.hasGroupMessage(group,author,logicalId,revision)
        override fun groupBody(group:Long,author:String,logicalId:String,revision:Long)=records.groupBody(group,author,logicalId,revision)
        override fun groupKeyShare(group:Long,session:String)=groups.keyShare(group,session)
        override fun putGroupKeyShare(value:DmGroupKeyShare)=groups.putKeyShare(value)
        override fun groupKeyShareSent(group:Long,session:String)=groups.keyShareSent(group,session)
        override fun putGroupKeyShareSent(value:DmGroupKeyShareSent)=groups.putKeyShareSent(value)
        override fun groupSend(group:Long,logicalId:String,revision:Long)=groups.send(group,logicalId,revision)
        override fun putGroupSend(value:DmGroupSend)=groups.putSend(value)
        override fun groupAck(group:Long,from:SenderDevice,envelopeId:String)=groups.ack(group,from,envelopeId)
        override fun putGroupAck(value:DmGroupAck) { groups.putAck(value);NativeChange.deliveryMoved() }
        override fun groupSendQueue()=groups.sendQueue()
        override fun putGroupSendQueue(value:DmGroupSendQueue)=groups.putSendQueue(value)
        override fun groupInfo(group:Long,digest:String)=groups.info(group,digest)
        override fun putGroupInfo(group:Long,document:ByteArray)=groups.putInfo(group,document)
        override fun groupMembershipWork()=groups.membershipWork()
        override fun groupDirectory()=groups.directory()
        override fun groupChatMarks(group:Long)=groups.chatMarks(group)
        override fun groupEnded(group:Long)=groups.ended(group)
        override fun putGroupEnded(group:Long,at:Long?)=groups.putEnded(group,at)
        override fun groupClosed(group:Long)=groups.closed(group)
        override fun putGroupClosed(group:Long,at:Long?)=groups.putClosed(group,at)
        override fun putGroupMembershipWork(value:DmGroupMembershipWork)=groups.putMembershipWork(value)
        override fun groupRootWork()=groups.rootWork()
        override fun putGroupRootWork(value:DmGroupRootWork)=groups.putRootWork(value)
        override fun groupMemberTold(group:Long,device:String,epoch:Long)=groups.memberTold(group,device,epoch)
        override fun groupExit(group:Long)=groups.exit(group)
        override fun keptGroupPhoto(group:Long)=groups.photo(group)
        private val profiles=NativeProfileState(records)
        private val links=NativeLinkPairs(records)
        override fun linkHalves(peer:String)=links.get(peer)
        override fun putLinkHalves(peer:String,halves:List<LinkHalves>)=links.put(peer,halves)
        override fun forgetLinkHalves(peer:String)=links.forget(peer)
        private val uploads=NativeLinkUploads(records)
        override fun linkUploads()=uploads.get()
        override fun putLinkUploads(list:List<Pair<String,String>>)=uploads.put(list)
        private val permits=NativeLinkPermits(records)
        override fun linkPermit(peer:String)=permits.get(peer)
        private val modes=NativeLinkModes(records)
        override fun linkMode(peer:String)=modes.get(peer)
        override fun linkChosen()=modes.chosen()
        override fun makeLinkChosen(peers:List<String>)=modes.makeChosen(peers)
        override fun linkModeSince(peer:String)=modes.since(peer)
        override fun putLinkMode(peer:String,code:Long,at:Long)=modes.put(peer,code,at)
        private val invites=NativeLinkInvites(records)
        override fun linkInvite(peer:String)=invites.get(peer)
        override fun putLinkInvite(peer:String,code:Long?)=invites.put(peer,code,System.currentTimeMillis())
        override fun putLinkPermit(peer:String,bits:Int,at:Long)=permits.put(peer,bits,at)
        override fun ownProfile()=profiles.own()
        override fun putOwnProfile(card:ProfileCard)=profiles.putOwn(card)
        override fun profileSwept()=profiles.swept()
        override fun putProfileSwept(issued:String,at:Long)=profiles.putSwept(issued,at)
        override fun profileTold(peer:String,device:String,epoch:Long)=profiles.told(peer,device,epoch)
        override fun putProfileTold(peer:String,device:String,epoch:Long,told:ProfileTold)=profiles.putTold(peer,device,epoch,told)
        override fun profileAsked()=profiles.asked()
        override fun putProfileAsked(on:Boolean)=profiles.putAsked(on)
        override fun photoAudience()=profiles.audience()
        override fun putPhotoAudience(a:PhotoAudience)=profiles.putAudience(a)
        override fun profileShown(peer:String)=profiles.shown(peer)
        override fun putProfileShown(peer:String,issued:String)=profiles.putShown(peer,issued)
        override fun profileBare(peer:String)=profiles.bare(peer)
        override fun putProfileBare(peer:String,issued:String)=profiles.putBare(peer,issued)
        override fun ownProfileForeign()=profiles.foreign()
        override fun putOwnProfileForeign(issued:String)=profiles.putForeign(issued)
        override fun peerProfile(peer:String)=profiles.peerCard(peer)
        override fun putPeerProfile(peer:String,card:ProfileCard)=profiles.putPeerCard(peer,card)
        override fun keptPeerPhoto(peer:String)=profiles.photo(peer)
        override fun putKeptPeerPhoto(peer:String,id:String,bytes:ByteArray)=profiles.putPhoto(peer,id,bytes)
        override fun removeKeptPeerPhoto(peer:String)=profiles.removePhoto(peer)
        override fun verifiedMarks()=profiles.verified()
        private val keptMedia=NativeKeptMediaIndex(records)
        override fun keptMediaIndex()=keptMedia.entries()
        override fun putKeptMediaIndex(entries:List<KeptMediaEntry>)=keptMedia.put(entries)
        private val outbox=NativeOutboxRows(records)
        override fun outboxRows()=outbox.rows()
        override fun putOutboxRow(id:String,json:String)=outbox.put(id,json)
        override fun removeOutboxRow(id:String)=outbox.remove(id)
        private val ui=NativeUiSettings(records)
        private val hidden=NativeHiddenMessages(records)
        override fun hiddenMessages(chat:String)=hidden.ids(chat)
        override fun putHiddenMessages(chat:String,ids:Collection<String>) { hidden.add(chat,ids);lineStale(chat) }
        private val moderation=NativeModerationDecisions(records)
        override fun moderationDecisions(chat:String)=moderation.decisions(chat)
        override fun putModerationDecisions(chat:String,decided:Map<String,Boolean>) { moderation.add(chat,decided);lineStale(chat) }
        // Each chat's list line, moved on or made stale
        // in this same transaction (NativeChatLines); line upkeep never stops a message from being kept.
        private val lines=NativeChatLines(records,batchLines)
        fun flushChatLines(batchEnd:Boolean=false)=IntakeClock.spot("lines") { lines.flush(batchEnd) }
        override fun chatLine(chat:String)=lines.kept(chat)
        override fun chatLinesJournal()=lines.journal()
        override fun putChatLine(chat:String,line:com.skammessenger.chats.ChatSummary.Line,seen:Long,cleared:Long,expected:Long,volatile:Boolean,policy:String)=
            lines.put(chat,line,seen,cleared,expected,volatile,policy)
        override fun staleChatLine(chat:String)=lineStale(chat)
        override fun putRosterHead(head:com.skammessenger.ratchet.AcceptedRosterHead) { if(groups.putRosterHeadIfChanged(head))lineStale("group:${head.group}") }
        override fun putGroupChatMarks(group:Long,value:DmGroupChatMarks) { groups.putChatMarks(group,value);lineStale("group:$group") }
        private fun dmChat(from:String,to:String)="dm:"+(if(from==scope.account)to else from)
        /** A line the vault cannot read or move on is replaced, never a reason to refuse the message it is kept with
         * (review 2026-11-23: any failure, not only the vault's own). */
        private fun lineSafely(chat:String,change:()->Unit)=IntakeClock.spot("lines") {
            try { change() } catch(_:Exception) { try { lines.reset(chat) } catch(_:Exception) {} }
        }
        private fun lineStale(chat:String)=lineSafely(chat) { lines.stale(chat) }
        /** The row the list would read for [message] (NativeDmBridgeWire + RowParse, its own path), null when it reads none. */
        private fun rowOf(chat:String,logical:String,revision:Long,createdAt:Long,body:ByteArray,page:(HistoryPage)->org.json.JSONObject):com.skammessenger.chats.NativeRow? {
            return try {
                val m=HistoryMessage(chat,logical,revision,createdAt,body,byteArrayOf())
                com.skammessenger.chats.RowParse.rows(page(HistoryPage(listOf(m),null)).optJSONArray("messages")).singleOrNull()
            } catch(_:Exception) { null } finally { body.fill(0) }
        }
        /** A variant of a new message is folded away by its id; any other variant (an edit, a tombstone, a removal, a
         * reaction from another device) can change what the chat shows (review 2026-11-23). */
        private fun ignoredVariant(revision:Long,body:DmChatBody)=revision==0L &&
            (body is DmChatBody.Text || body is DmChatBody.Media || body is DmChatBody.Gift || body is DmChatBody.Call)
        private fun split(id:String)=id.indexOf(':').let { i -> if(i<=0)null else id.substring(0,i) to id.substring(i+1) }
        private fun dmStored(c:LocalCommit,message:DmChatMessage) {
            if(c.duplicate)return
            val me=scope.account;val peer=if(message.from==me)message.to else message.from;val chat="dm:$peer"
            if(c.variant) { if(!ignoredVariant(message.revision,message.body))lineStale(chat);return }
            lineSafely(chat) {
                val row=rowOf(chat,"${message.from}:${message.logicalId}",message.revision,message.createdAt,DmChatContent.messageBytes(message)) {
                    NativeDmBridgeWire.page("",scope,peer,it) }
                if(row==null)lines.stale(chat) else lines.stored(chat,row,me,peer) { id ->
                    split(id)?.let { (a,l) -> hasChatMessage(peer,a,l,0L) } ?: true }
            }
        }
        private fun groupStored(c:LocalCommit,message:GroupChatMessage) {
            if(c.duplicate)return
            val chat="group:${message.group}"
            if(c.variant) { if(!ignoredVariant(message.revision,message.body))lineStale(chat);return }
            lineSafely(chat) {
                val row=rowOf(chat,"${message.from}:${message.logicalId}",message.revision,message.createdAt,DmChatContent.groupMessageBytes(message)) {
                    NativeDmBridgeWire.groupPage("",scope,message.group,it) }
                if(row==null)lines.stale(chat) else lines.stored(chat,row,scope.account,null) { id ->
                    split(id)?.let { (a,l) -> hasGroupMessage(message.group,a,l,0L) } ?: true }
            }
        }
        override fun uiSettings()=ui.settings()
        override fun putUiSettings(json:String?)=ui.putSettings(json)
        override fun uiPhoto()=ui.photo()
        override fun putUiPhoto(bytes:ByteArray?)=ui.putPhoto(bytes)
        override fun listLines()=ui.lines()
        override fun putListLines(bytes:ByteArray?)=ui.putLines(bytes)
        override fun putVerifiedMark(peer:String,on:Boolean)=profiles.putVerified(peer,on)
        override fun putKeptGroupPhoto(group:Long,id:String,bytes:ByteArray)=groups.putPhoto(group,id,bytes)
        private val spaceState=NativeSpaceState(records)
        override fun spaces()=spaceState
        override fun removeKeptGroupPhoto(group:Long)=groups.removePhoto(group)
        override fun groupOutcome(group:Long,envelopeId:String)=groups.outcome(group,envelopeId)
        override fun putGroupOutcome(group:Long,envelopeId:String,value:DmGroupOutcome) { groups.putOutcome(group,envelopeId,value);NativeChange.deliveryMoved() }
        override fun groupOutcomeCursor()=groups.outcomeCursor()
        override fun putGroupOutcomeCursor(after:Long)=groups.putOutcomeCursor(after)
        override fun putGroupExit(group:Long,value:DmGroupExit)=groups.putExit(group,value)
        override fun removeGroupExit(group:Long)=groups.removeExit(group)
        override fun putGroupMemberTold(group:Long,device:String,epoch:Long,told:DmMemberTold)=groups.putMemberTold(group,device,epoch,told)
        override fun forgetPreparedPacket(id:String) {
            val generation=current() ?: return
            records.delete(key(DmStateFamily.PREPARED,generation,id));records.delete(key(DmStateFamily.OUTBOX,generation,id))
        }
        override fun groupSentInvite(group:Long,invitee:String)=groups.sentInvite(group,invitee)
        override fun removeGroupSentInvite(group:Long,invitee:String)=groups.removeSentInvite(group,invitee)
        override fun putGroupSentInvite(group:Long,invitee:String,value:DmGroupSentInvite)=groups.putSentInvite(group,invitee,value)
        override fun groupCreation(requestId:String)=groups.creation(requestId)
        override fun putGroupCreation(requestId:String,value:DmGroupCreation)=groups.putCreation(requestId,value)
        override fun groupInvitation(group:Long,invitationId:String)=groups.invitation(group,invitationId)
        override fun putGroupInvitation(group:Long,invitationId:String,value:DmGroupInvitation)=groups.putInvitation(group,invitationId,value)
        override fun receipt(id:String):DurableReceipt?=read(key(DmStateFamily.RECEIPT,id),DmStateCodec::receipt)
        override fun putReceipt(id:String,receipt:DurableReceipt) {
            val k=key(DmStateFamily.RECEIPT,id);val raw=DmStateCodec.receipt(receipt)
            try { val old=records.get(k);try { demand(old==null || VaultFormat.equal(old,raw),VaultError.CONFLICT) } finally { old?.fill(0) };records.put(k,raw) }
            finally { raw.fill(0) }
        }
    }
}

/** Every received message read its sender's pinned device list and
 * certificate, and each read checked the account's signature and parsed the record again (~1.2 ms a message on the emulator).
 * That check is a pure function of the stored bytes and the account they are read for: its result is kept by the record's
 * digest and that account (the 128 used last; public data only) and handed out as a copy. A record that fails is never kept. */
private object PinChecks {
    /** An envelope id (compiled once). */
    val ENVELOPE_ID=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val kept=object:LinkedHashMap<String,Pair<Any,String>>(64,0.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,Pair<Any,String>>?)=size>128
    }
    @Suppress("UNCHECKED_CAST")
    fun <T:Any> kept(kind:String,account:String,raw:ByteArray,check:()->Pair<T,String>):Pair<T,String> {
        val digest=VaultFormat.hex(java.security.MessageDigest.getInstance("SHA-256").digest(raw))
        val at="$kind|$account|$digest"
        synchronized(kept) { kept[at] }?.let { return it as Pair<T,String> }
        return check().also { synchronized(kept) { kept[at]=it } }
    }
    fun copy(l:DeviceList)=DeviceList(l.server,l.account,l.revision,l.issued,l.devices,l.bytes.copyOf())
    fun copy(c:DeviceCertificate)=DeviceCertificate(c.server,c.account,c.device,c.epoch,c.signingKey,c.capabilities,c.olmEd25519,
        c.olmCurve25519,c.issued,c.expires,c.revision,c.bytes.copyOf(),c.sha256)
}
