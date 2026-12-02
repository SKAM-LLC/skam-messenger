package com.skammessenger.history

import com.skammessenger.NativeDmLine
import com.skammessenger.NetPlugin
import com.skammessenger.CryptoPlugin
import com.skammessenger.ratchet.DmProtocolPolicy
import com.skammessenger.ratchet.DmChatText
import com.skammessenger.ratchet.IncomingEnvelope
import com.skammessenger.ratchet.AcceptedRosterHead
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Explicit native owner of one opened slot and its text workers. No provisioning, code UI,
 * FCM registration or ordinary cutover. A lost socket is not a lock: the
 * runtime is pinned to the entry's line, the page's reconnect puts a new socket on it and calls [reconnected]; this owner
 * never dials itself. lock closes read/network lanes and clears
 * that exact account's loaded keys; its public sealed writer remains usable until close.
 * The store and CryptoPlugin are borrowed: another admission must survive an old owner's close.
 * Identity/store lock and account replacement fence this owner synchronously, then close its
 * lanes/capsule on a private non-inline cleanup queue. status is admission state; cleanupComplete
 * reports that cleanup ran, cleanupFailed reports a fault without raw errors. No cleanup waits
 * inside identity callbacks. Calls already committed before lock recover via durable outbox/ACK.
 */
internal class NativeDmTextAccountSession private constructor(
    private val slot:NativeAccountSlot,
    private val runtime:NativeDmRuntime,
    private val workers:NativeDmTextWorkerSession,
    private val receiver:NativeDmLockedReceiver,
    private val nativeOwnerRecord:NativeAccountEntryCloseCapture.Record?=null,
    private val nativeReadsRecord:NativeAccountEntryCloseCapture.Record?=null,
    private val nativePushCapture:NativeAccountEntryCloseCapture?=null,
    private val nativePushDrain:NativeAccountEntryScopeDrain?=null,
    private val nativeAggregate:CapturedAccount?=null,
):Closeable {
    enum class State { OPEN, LOCKED, CLOSED }
    init {nativeOwnerRecord?.retain(this);nativeAggregate?.bindPartial(this)}
    private val nativeReads=nativeReadsRecord?.let {receipt->
        receipt.retain(this);receipt.retain(slot)
        NativeAccountEntrySessionReads(this,slot,slot)
    }
    init {
        if(nativeOwnerRecord!=null)demand(nativePushCapture!=null && nativeOwnerRecord.belongsTo(nativePushCapture),VaultError.INVALID)
        demand((nativePushCapture==null)==(nativePushDrain==null),VaultError.INVALID)
        if(nativePushCapture!=null)demand(nativeReadsRecord?.belongsTo(nativePushCapture)==true,VaultError.INVALID)
    }
    private val state=AtomicReference(State.OPEN)
    private val readsClosed=AtomicBoolean(false)
    private val writerClosed=AtomicBoolean(false)
    private val readsComplete=AtomicBoolean(false)
    private val readsFailed=AtomicBoolean(false)
    private val legacyLifecycle=if(nativePushCapture==null)NativeDmAccountLifecycle(slot.identity,
        signal={ nativeReads?.fence();state.compareAndSet(State.OPEN,State.LOCKED) },cleanup={ closeReads() }) else null
    private val lifecycle:NativeDmAccountLifecycle get()=nativeLifecycle ?: checkNotNull(legacyLifecycle)
    private fun createNativeLifecycle():NativeDmAccountLifecycle {
        val capture=nativePushCapture
        if(capture==null)return NativeDmAccountLifecycle(slot.identity,
            signal={ nativeReads?.fence();state.compareAndSet(State.OPEN,State.LOCKED) },cleanup={ closeReads() })
        val drain=nativePushDrain ?: throw VaultException(VaultError.UNAVAILABLE)
        val receipt=nativeReadsRecord ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(receipt.belongsTo(capture),VaultError.INVALID)
        val exact=NativeDmAccountLifecycle.createCaptured(slot.identity,
            signal={nativeReads?.fence();state.compareAndSet(State.OPEN,State.LOCKED)},
            cleanup={closeReads()},capture=capture,drain=drain)
        // The inner producer owns physical constructor compensation. Retain the
        // returned lifecycle before the outer Session can publish or postcheck.
        try {
            receipt.retain(exact)
            drain.producer(receipt,slot).borrowed(exact) // Owned by its separate exact lifecycle record.
            return exact
        } catch(failure:Throwable) {
            try {exact.close()} catch(cleanup:Throwable) {
                if(cleanup!==failure && failure.suppressed.none {it===cleanup})failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    internal fun capturedBy(capture:NativeAccountEntryCloseCapture)=nativeOwnerRecord?.belongsTo(capture)==true
    internal fun requireCapturedOwner(expectedSlot:NativeAccountSlot,capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain) {
        demand(slot===expectedSlot && capturedBy(capture) && nativePushCapture===capture && nativePushDrain===drain,VaultError.INVALID)
    }
    val cleanupComplete:Boolean get()=readsComplete.get()
    val cleanupFailed:Boolean get()=readsFailed.get() || lifecycle.failed
    val status:State get()=state.get().let { if(it==State.OPEN && runtime.accessRevoked)State.LOCKED else it }
    private fun requireOpen() { demand(status==State.OPEN,VaultError.LOCKED) }

    /** UI-facing text request: identity/origin and revision are native, never caller-selected.
     * logicalId and createdAt must be retained by the caller on retry: generating new values here
     * would turn a lost reply into a second message. The canonical flow validates the entire body.
     */
    fun prepareText(draft:NativeDmTextDraft):DmFanoutManifest = nativeRead { nativeReadBody_prepareText(draft) }
    private fun nativeReadBody_prepareText(draft:NativeDmTextDraft):DmFanoutManifest = prepareText(
        DmChatText(slot.account.server,slot.account.account,draft.peer,draft.logicalId,0,
            draft.createdAt,draft.text))

    fun textPage(peer:String,afterSequence:Long=0,limit:Int=50):HistoryPage = nativeRead { nativeReadBody_textPage(peer,afterSequence,limit) }
    private fun nativeReadBody_textPage(peer:String,afterSequence:Long=0,limit:Int=50):HistoryPage {
        requireOpen();DmProtocolPolicy.requirePeer(peer)
        return page("dm:$peer",afterSequence,limit)
    }

    fun textTail(peer:String,limit:Int):HistoryPage = nativeRead { nativeReadBody_textTail(peer,limit) }
    private fun nativeReadBody_textTail(peer:String,limit:Int):HistoryPage {
        requireOpen();DmProtocolPolicy.requirePeer(peer)
        val page=runtime.tail("dm:$peer",limit)
        try { requireOpen();return page } catch(error:Throwable) { page.messages.forEach { it.wipe() };throw error }
    }
    /** The tails of up to 16 direct chats in one read (chat list lines), in the order asked. */
    fun textTails(peers:List<String>,limit:Int):List<HistoryPage> = nativeRead {
        requireOpen();peers.forEach { DmProtocolPolicy.requirePeer(it) }
        val pages=runtime.tails(peers.map { "dm:$it" },limit)
        try { requireOpen();pages } catch(error:Throwable) { pages.forEach { p -> p.messages.forEach { it.wipe() } };throw error }
    }
    fun chatMarks(mark:NativeHistoryStore.ChatMark,peers:List<String>):Map<String,Long> = nativeRead { nativeReadBody_chatMarks(mark,peers) }
    /** What still waits on the server for this device (NativeDmRuntime.queueSummary), or null. */
    fun queueSummary(quick:Boolean=false):com.skammessenger.ratchet.QueueSummary? = nativeRead { requireOpen();val r=runtime.queueSummary(quick);requireOpen();r }
    private fun nativeReadBody_chatMarks(mark:NativeHistoryStore.ChatMark,peers:List<String>):Map<String,Long> {
        requireOpen();val marks=runtime.chatMarks(mark,peers);requireOpen();return marks
    }
    fun callMarks(limit:Int):Map<String,Long> = nativeRead { requireOpen();val marks=runtime.callMarks(limit);requireOpen();marks }
    fun setChatMark(mark:NativeHistoryStore.ChatMark,peer:String,at:Long) = nativeRead { nativeReadBody_setChatMark(mark,peer,at) }
    private fun nativeReadBody_setChatMark(mark:NativeHistoryStore.ChatMark,peer:String,at:Long) { requireOpen();runtime.setChatMark(mark,peer,at);requireOpen() }
    /** Accepts an invitation card of the chat with [peer] (GROUP-V2-SERVER-DESIGN §9.1). */
    fun acceptGroupInvitation(peer:String,logicalId:String,expected:Pair<Long,String>?=null):DmGroupInvitation = nativeRead { nativeReadBody_acceptGroupInvitation(peer,logicalId,expected) }
    private fun nativeReadBody_acceptGroupInvitation(peer:String,logicalId:String,expected:Pair<Long,String>?):DmGroupInvitation {
        requireOpen();DmProtocolPolicy.requirePeer(peer)
        val result=runtime.acceptGroupInvitation(peer,logicalId,expected);requireOpen();workers.wakeGroups();return result
    }
    fun groupInvitation(group:Long,invitationId:String):DmGroupInvitation? = nativeRead { nativeReadBody_groupInvitation(group,invitationId) }
    private fun nativeReadBody_groupInvitation(group:Long,invitationId:String):DmGroupInvitation? {
        requireOpen();val result=runtime.groupInvitation(group,invitationId);requireOpen();return result
    }
    // ---------- Groups v2 (2026-10-07) ----------
    fun groupChats(afterRecordId:String?,limit:Int):Pair<HistoryGroupChatPage,Map<Long,NativeGroupView?>> = nativeRead { nativeReadBody_groupChats(afterRecordId,limit) }
    private fun nativeReadBody_groupChats(afterRecordId:String?,limit:Int):Pair<HistoryGroupChatPage,Map<Long,NativeGroupView?>> {
        requireOpen()
        val page=runtime.groupChats(afterRecordId,limit)
        val views=runtime.groupViews(page.chats.map { it.group }) // one vault transaction for the whole page
        requireOpen();return page to views
    }
    fun groupView(group:Long):NativeGroupView? = nativeRead { nativeReadBody_groupView(group) }
    fun groupPendingInvitees(group:Long):List<String> = nativeRead { nativeReadBody_groupPendingInvitees(group) }
    private fun nativeReadBody_groupPendingInvitees(group:Long):List<String> { requireOpen();val result=runtime.groupPendingInvitees(group);requireOpen();return result }
    private fun nativeReadBody_groupView(group:Long):NativeGroupView? { requireOpen();val result=runtime.groupView(group);requireOpen();return result }
    fun signJoinApproval(group:Long,account:String,requestId:String,issued:String):org.json.JSONObject = nativeRead { nativeReadBody_signJoinApproval(group,account,requestId,issued) }
    private fun nativeReadBody_signJoinApproval(group:Long,account:String,requestId:String,issued:String):org.json.JSONObject {
        requireOpen();val result=runtime.signJoinApproval(group,account,requestId,issued);requireOpen();return result }
    fun deviceEvidenceCurrent(account:String,device:String,epoch:Long,listRevision:Long):Boolean = nativeRead { nativeReadBody_deviceEvidenceCurrent(account,device,epoch,listRevision) }
    private fun nativeReadBody_deviceEvidenceCurrent(account:String,device:String,epoch:Long,listRevision:Long):Boolean {
        requireOpen();val result=runtime.deviceEvidenceCurrent(account,device,epoch,listRevision);requireOpen();return result }
    fun groupList():List<DmGroupDirectoryEntry> = nativeRead { nativeReadBody_groupList() }
    private fun nativeReadBody_groupList():List<DmGroupDirectoryEntry> { requireOpen();val result=runtime.groupList();requireOpen();return result }
    fun groupChatMarks(groups:List<Long>):Map<Long,DmGroupChatMarks> = nativeRead { nativeReadBody_groupChatMarks(groups) }
    private fun nativeReadBody_groupChatMarks(groups:List<Long>):Map<Long,DmGroupChatMarks> { requireOpen();val result=runtime.groupChatMarks(groups);requireOpen();return result }
    fun setGroupChatMark(group:Long,mark:NativeHistoryStore.ChatMark,at:Long) = nativeRead { nativeReadBody_setGroupChatMark(group,mark,at) }
    private fun nativeReadBody_setGroupChatMark(group:Long,mark:NativeHistoryStore.ChatMark,at:Long) { requireOpen();runtime.setGroupChatMark(group,mark,at);requireOpen() }
    fun groupPage(group:Long,afterSequence:Long,limit:Int):HistoryPage = nativeRead { nativeReadBody_groupPage(group,afterSequence,limit) }
    private fun nativeReadBody_groupPage(group:Long,afterSequence:Long,limit:Int):HistoryPage { requireOpen();return page("group:$group",afterSequence,limit) }
    fun groupTail(group:Long,limit:Int):HistoryPage = nativeRead { nativeReadBody_groupTail(group,limit) }
    /** The tails of up to 16 groups in one read (group list lines), in the order asked. */
    fun groupTails(groups:List<Long>,limit:Int):List<HistoryPage> = nativeRead {
        requireOpen()
        val pages=runtime.tails(groups.map { "group:$it" },limit)
        try { requireOpen();pages } catch(error:Throwable) { pages.forEach { p -> p.messages.forEach { it.wipe() } };throw error }
    }
    private fun nativeReadBody_groupTail(group:Long,limit:Int):HistoryPage {
        requireOpen()
        val page=runtime.tail("group:$group",limit)
        try { requireOpen();return page } catch(error:Throwable) { page.messages.forEach { it.wipe() };throw error }
    }
    fun createGroup(requestId:String,name:String):AcceptedRosterHead = nativeRead { nativeReadBody_createGroup(requestId,name) }
    private fun nativeReadBody_createGroup(requestId:String,name:String):AcceptedRosterHead { requireOpen();val result=runtime.createGroup(requestId,name);requireOpen();return result }
    // «Пространства»
    fun spaceDocuments():List<Pair<String,String>> = nativeRead { requireOpen();val r=runtime.spaceDocuments();requireOpen();r }
    fun nextSpaceRevision(space:String):Pair<Long,String?> = nativeRead { requireOpen();val r=runtime.nextSpaceRevision(space);requireOpen();r }
    fun ownsGroup(group:Long):Boolean = nativeRead { requireOpen();val r=runtime.ownsGroup(group);requireOpen();r }
    fun keepOwnSpace(payload:String,sig:String) = nativeRead { requireOpen();runtime.keepOwnSpace(payload,sig);requireOpen() }
    fun shareSpaceDocument(group:Long,space:String,revision:Long,document:String):NativeDmRuntime.SpaceShareResult =
        nativeRead { requireOpen();val r=runtime.shareSpaceDocument(group,space,revision,document);requireOpen();r }
    fun preparePayout(space:String,period:String,members:List<String>,extra:Set<String>):NativeDmRuntime.PreparedPayout =
        nativeRead { requireOpen();val r=runtime.preparePayout(space,period,members,extra);requireOpen();r }
    /** Native only (the wallet's report): never a page route - the page could otherwise undo a payment's mark. */
    fun settlePayout(space:String,moves:List<Triple<String,com.skammessenger.spaces.PayoutJournal.State,String?>>,expires:Map<String,Long> = emptyMap()) =
        nativeRead { requireOpen();runtime.settlePayout(space,moves,expires);requireOpen();workers.wakeGroups() }
    /** Native only (NativeTextPlugin.releaseOrphans): this phone's PLANNED lines of [space] no live payout names go FAILED. */
    fun releaseOrphanPayouts(space:String,live:Set<String>):Int =
        nativeRead { requireOpen();val r=runtime.releaseOrphanPayouts(space,live);requireOpen();if(r>0)workers.wakeGroups();r }
    fun resendOwnSpaces():Int = nativeRead { requireOpen();val r=runtime.resendOwnSpaces();requireOpen();r }
    fun payrollBook(space:String):String? = nativeRead { requireOpen();val r=runtime.payrollBook(space);requireOpen();r }
    fun putPayrollTerms(space:String,terms:Map<String,com.skammessenger.spaces.PayrollBook.Terms>,sales:Map<String,Map<String,Long>>) =
        nativeRead { requireOpen();runtime.putPayrollTerms(space,terms,sales);requireOpen() }
    fun inviteToGroup(group:Long,peer:String):DmGroupSentInvite = nativeRead { nativeReadBody_inviteToGroup(group,peer) }
    private fun nativeReadBody_inviteToGroup(group:Long,peer:String):DmGroupSentInvite { requireOpen();val result=runtime.inviteToGroup(group,peer);requireOpen();workers.wakeGroupsSoon();return result }
    fun addGroupMember(group:Long,peer:String):AcceptedRosterHead = nativeRead { nativeReadBody_addGroupMember(group,peer) }
    private fun nativeReadBody_addGroupMember(group:Long,peer:String):AcceptedRosterHead { requireOpen();val result=runtime.addGroupMember(group,peer);requireOpen();return result }
    fun joinGroup(group:Long,invitationId:String):AcceptedRosterHead = nativeRead { nativeReadBody_joinGroup(group,invitationId) }
    private fun nativeReadBody_joinGroup(group:Long,invitationId:String):AcceptedRosterHead { requireOpen();val result=runtime.joinGroup(group,invitationId);requireOpen();return result }
    fun setGroupInfo(group:Long,name:String?,photo:com.skammessenger.ratchet.GroupPhoto?=null,keepPhoto:Boolean=false):AcceptedRosterHead = nativeRead { nativeReadBody_setGroupInfo(group,name,photo,keepPhoto) }
    private fun nativeReadBody_setGroupInfo(group:Long,name:String?,photo:com.skammessenger.ratchet.GroupPhoto?=null,keepPhoto:Boolean=false):AcceptedRosterHead {
        requireOpen();val result=runtime.setGroupInfo(group,name,photo,keepPhoto);requireOpen();return result
    }
    fun closeGroup(group:Long):AcceptedRosterHead = nativeRead { requireOpen();val result=runtime.closeGroup(group);requireOpen();result }
    /** «Устройства»: this account's phones, and another one removed. */
    fun ownDevices():List<com.skammessenger.ratchet.OwnDevice> = nativeRead { requireOpen();val result=runtime.ownDevices();requireOpen();result }
    fun revokeDevice(device:String) = nativeRead { requireOpen();runtime.revokeDevice(device);requireOpen() }
    fun changeGroupRoster(group:Long,kind:String,peer:String):AcceptedRosterHead = nativeRead { nativeReadBody_changeGroupRoster(group,kind,peer) }
    private fun nativeReadBody_changeGroupRoster(group:Long,kind:String,peer:String):AcceptedRosterHead { requireOpen();val result=runtime.changeGroupRoster(group,kind,peer);requireOpen();return result }
    fun leaveGroup(group:Long):DmGroupExit = nativeRead { nativeReadBody_leaveGroup(group) }
    private fun nativeReadBody_leaveGroup(group:Long):DmGroupExit { requireOpen();val result=runtime.leaveGroup(group);requireOpen();return result }
    fun groupPhoto(group:Long):ByteArray? = nativeRead { nativeReadBody_groupPhoto(group) }
    private fun nativeReadBody_groupPhoto(group:Long):ByteArray? { requireOpen();val result=runtime.groupPhoto(group);requireOpen();return result }
    /** This account's new profile photo (null: none); the group lane tells it right away. */
    fun setOwnProfile(photo:com.skammessenger.ratchet.GroupPhoto?):ProfileCard = nativeRead { nativeReadBody_setOwnProfile(photo) }
    private fun nativeReadBody_setOwnProfile(photo:com.skammessenger.ratchet.GroupPhoto?):ProfileCard {
        requireOpen();val result=runtime.setOwnProfile(photo);requireOpen();workers.tellProfilesSoon();return result
    }
    // The lane tells a new frame right away, as
    // a photo or a gift (before, the card waited for the hourly look).
    fun setOwnFrame(frame:String?) = nativeRead { requireOpen();runtime.setOwnFrame(frame);requireOpen();workers.tellProfilesSoon() }
    fun photoAudience():PhotoAudience = nativeRead { requireOpen();val r=runtime.photoAudience();requireOpen();r }
    fun setPhotoAudience(a:PhotoAudience):Boolean = nativeRead { requireOpen();val r=runtime.setPhotoAudience(a);requireOpen();if(r)workers.tellProfilesSoon();r }
    fun photoPeople():List<String> = nativeRead { requireOpen();val r=runtime.photoPeople();requireOpen();r }
    fun profileFrames(peers:List<String>):Map<String,String?> = nativeRead { requireOpen();val r=runtime.profileFrames(peers);requireOpen();r }
    // Links without the internet: the pair key halves to tell, the pair keys, who is owed an answer.
    fun tellLinks(peers:List<String>,wake:Boolean=false):Int = nativeRead { requireOpen();val r=runtime.tellLinks(peers,wake);requireOpen();r }
    fun linkKeys(peers:List<String>):Map<Pair<String,String>,ByteArray> = nativeRead { requireOpen();val r=runtime.linkKeys(peers);requireOpen();r }
    fun linkAnswers(peers:List<String>,role:Int,transcript:ByteArray):List<ByteArray> = nativeRead { requireOpen();val r=runtime.linkAnswers(peers,role,transcript);requireOpen();r }
    fun takeLinkAnswers(peers:List<String>,role:Int,transcript:ByteArray,entries:List<ByteArray>):Int = nativeRead { requireOpen();val r=runtime.takeLinkAnswers(peers,role,transcript,entries);requireOpen();r }
    fun linksWaiting(peers:List<String>):Boolean = nativeRead { requireOpen();val r=runtime.linksWaiting(peers);requireOpen();r }
    fun keepLinkPair(peer:String,device:String,mine:ByteArray,theirs:ByteArray):Long = nativeRead { requireOpen();val r=runtime.keepLinkPair(peer,device,mine,theirs);requireOpen();r }
    fun linkSelf():Pair<String,String> = nativeRead { requireOpen();val r=runtime.linkSelf();requireOpen();r }
    fun linksOwed(peers:List<String>):List<String> = nativeRead { requireOpen();val r=runtime.linksOwed(peers);requireOpen();r }
    fun offerLinkedTo(account:String):Int = nativeRead { requireOpen();val r=runtime.offerLinkedTo(account);requireOpen();r }
    fun offerRelayed():Int = nativeRead { requireOpen();val r=runtime.offerRelayed();requireOpen();r }
    fun linkDelivered():Boolean = nativeRead { requireOpen();workers.linkDelivered() }
    fun groupWriteRefusal(group:Long):String? = nativeRead { requireOpen();val r=runtime.groupWriteRefusal(group);requireOpen();r }
    /** Test builds' probe (skam.link.WORKERS): the text lanes' states and last results, as text. */
    fun workersText():String = nativeRead { requireOpen();workers.snapshot().toString().take(3000)+" HEAD "+runCatching { runtime.debugHead() }.getOrElse { "failed "+it.javaClass.simpleName+" "+it.message } }
    fun addLinkUpload(id:String,kind:String) = nativeRead { requireOpen();runtime.addLinkUpload(id,kind);requireOpen() }
    fun linkUploads():List<Pair<String,String>> = nativeRead { requireOpen();val r=runtime.linkUploads();requireOpen();r }
    fun dropLinkUpload(id:String) = nativeRead { requireOpen();runtime.dropLinkUpload(id);requireOpen() }
    fun linkPermit(peer:String):Int? = nativeRead { requireOpen();val r=runtime.linkPermit(peer);requireOpen();r }
    fun forgetLink(peer:String) = nativeRead { requireOpen();runtime.forgetLink(peer);requireOpen() }
    fun putLinkMode(peer:String,code:Long) = nativeRead { requireOpen();runtime.putLinkMode(peer,code);requireOpen() }
    fun linkModes(peers:List<String>):Map<String,Long> = nativeRead { requireOpen();val r=runtime.linkModes(peers);requireOpen();r }
    fun linkChosen():List<String>? = nativeRead { requireOpen();val r=runtime.linkChosen();requireOpen();r }
    fun makeLinkChosen(candidates:List<String>):List<String> = nativeRead { requireOpen();val r=runtime.makeLinkChosen(candidates);requireOpen();r }
    fun linkInvite(peer:String):Long? = nativeRead { requireOpen();val r=runtime.linkInvite(peer);requireOpen();r }
    fun dropLinkInvite(peer:String) = nativeRead { requireOpen();runtime.dropLinkInvite(peer);requireOpen() }
    /** This phone's own line of a call [peer] made to it, under a fresh [logicalId] at [at]. */
    fun keepCallTrace(peer:String,callId:String,outcome:String,durationMs:Long?,logicalId:String,at:Long) = nativeRead {
        requireOpen()
        runtime.keepCallTrace(com.skammessenger.ratchet.DmChatMessage(slot.account.server,peer,slot.account.account,logicalId,0,at,
            com.skammessenger.ratchet.DmChatBody.Call(callId,outcome,durationMs)))
        requireOpen()
    }
    fun putLinkPermit(peer:String,bits:Int) = nativeRead { requireOpen();runtime.putLinkPermit(peer,bits);requireOpen() }
    /** A chat envelope over the direct link, kept: its envelope id (to acknowledge over the link) and whether it is a new chat row. */
    fun receiveLinkedGroup(account:String,device:String,envelopeText:String,sig:String):Pair<String,Boolean> = nativeRead {
        requireOpen();val r=runtime.receiveLinkedGroup(account,device,envelopeText,sig);requireOpen();r }
    fun receiveLinked(account:String,device:String,envelopeText:String,sig:String):Pair<String,Boolean> = nativeRead {
        requireOpen();val r=runtime.receiveLinked(account,device,envelopeText,sig)
        try { requireOpen();r.receiptKey.substringAfterLast(':') to (r.isChat && !r.duplicateEnvelope && !r.duplicateLogical) } finally { r.wipe() } }
    fun profilePhotos(peers:List<String>):Map<String,com.skammessenger.ratchet.GroupPhoto?> = nativeRead { nativeReadBody_profilePhotos(peers) }
    private fun nativeReadBody_profilePhotos(peers:List<String>):Map<String,com.skammessenger.ratchet.GroupPhoto?> {
        requireOpen();val result=runtime.profilePhotos(peers);requireOpen();return result
    }
    /** This account's new gift profile (gifts off: one without addresses); the group lane tells it right away. */
    fun setOwnGift(gift:com.skammessenger.ratchet.GiftProfile):ProfileCard = nativeRead { nativeReadBody_setOwnGift(gift) }
    private fun nativeReadBody_setOwnGift(gift:com.skammessenger.ratchet.GiftProfile):ProfileCard {
        requireOpen();val result=runtime.setOwnGift(gift);requireOpen();workers.tellProfilesSoon();return result
    }
    fun giftProfiles(peers:List<String>):Map<String,com.skammessenger.ratchet.GiftProfile?> = nativeRead { nativeReadBody_giftProfiles(peers) }
    private fun nativeReadBody_giftProfiles(peers:List<String>):Map<String,com.skammessenger.ratchet.GiftProfile?> {
        requireOpen();val result=runtime.giftProfiles(peers);requireOpen();return result
    }
    fun profilePhotoBytes(peer:String):ByteArray? = nativeRead { nativeReadBody_profilePhotoBytes(peer) }
    private fun nativeReadBody_profilePhotoBytes(peer:String):ByteArray? { requireOpen();val result=runtime.profilePhotoBytes(peer);requireOpen();return result }
    fun putProfilePhotoBytes(peer:String,id:String,bytes:ByteArray) = nativeRead { nativeReadBody_putProfilePhotoBytes(peer,id,bytes) }
    private fun nativeReadBody_putProfilePhotoBytes(peer:String,id:String,bytes:ByteArray) { requireOpen();runtime.putProfilePhotoBytes(peer,id,bytes);requireOpen() }
    fun verifiedPeers():List<String> = nativeRead { nativeReadBody_verifiedPeers() }
    private fun nativeReadBody_verifiedPeers():List<String> { requireOpen();val result=runtime.verifiedPeers();requireOpen();return result }
    /** Attachments through the bridge in [MEDIA_CHUNK] pieces: one box being kept and one being read out at a time (the page
     * sends them one after another); both wiped at lock and close. */
    private class MediaUpload(val id:String,val kind:String,val outbox:Boolean,val box:ByteArray) { var filled=0 }
    private var mediaUpload:MediaUpload?=null
    private var mediaRead:Pair<String,ByteArray>?=null
    /** One chunk of attachment [id]'s box ([size] bytes in all) from [offset]; true once the whole box is kept. [outbox]: a part
     * of a send that waits in the page's outbox (kept apart from the kept attachments, never counted against their cap). */
    fun keepMediaChunk(id:String,kind:String,size:Int,offset:Int,chunk:ByteArray,outbox:Boolean=false):Boolean = nativeRead {nativeReadBody_keepMediaChunk(id,kind,size,offset,chunk,outbox)}
    @Synchronized private fun nativeReadBody_keepMediaChunk(id:String,kind:String,size:Int,offset:Int,chunk:ByteArray,outbox:Boolean=false):Boolean {
        requireOpen()
        demand(size in 41..NativeDmRuntime.MEDIA_MAX_BOX && offset>=0 && chunk.size in 1..MEDIA_CHUNK && offset+chunk.size<=size,VaultError.INVALID)
        val up=mediaUpload?.takeIf { it.id==id && it.kind==kind && it.outbox==outbox && it.box.size==size && it.filled==offset } ?: run {
            demand(offset==0,VaultError.CONFLICT)
            mediaUpload?.box?.fill(0)
            MediaUpload(id,kind,outbox,ByteArray(size)).also { mediaUpload=it }
        }
        chunk.copyInto(up.box,offset);up.filled=offset+chunk.size
        if(up.filled<size)return false
        mediaUpload=null
        try { if(outbox)runtime.keepOutboxPart(id,up.box) else runtime.keepMedia(id,kind,up.box) } finally { up.box.fill(0) }
        requireOpen();return true
    }
    /** The chunk of attachment [id]'s kept box (or, with [outbox], of a waiting send's part) at [offset] and the box's size, or
     * null when this phone keeps none. */
    fun keptMediaChunk(id:String,offset:Int,outbox:Boolean=false):Pair<Int,ByteArray>? = nativeRead {nativeReadBody_keptMediaChunk(id,offset,outbox)}
    @Synchronized private fun nativeReadBody_keptMediaChunk(id:String,offset:Int,outbox:Boolean=false):Pair<Int,ByteArray>? {
        requireOpen()
        val slot=(if(outbox)"outbox:" else "media:")+id
        val held=mediaRead?.takeIf { it.first==slot } ?: run {
            demand(offset==0,VaultError.CONFLICT)
            mediaRead?.second?.fill(0);mediaRead=null
            val box=(if(outbox)runtime.outboxPart(id) else runtime.keptMedia(id)) ?: return null
            (slot to box).also { mediaRead=it }
        }
        val box=held.second;demand(offset in box.indices,VaultError.INVALID)
        val end=minOf(box.size,offset+MEDIA_CHUNK)
        val size=box.size;val slice=box.copyOfRange(offset,end)
        if(end==size) { box.fill(0);mediaRead=null }
        try { requireOpen() } catch(e:Throwable) { slice.fill(0);throw e }
        return size to slice
    }
    fun hasKeptMedia(id:String):Boolean = nativeRead {nativeReadBody_hasKeptMedia(id)}
    private fun nativeReadBody_hasKeptMedia(id:String):Boolean { requireOpen();val result=runtime.hasKeptMedia(id);requireOpen();return result }
    fun forgetMedia(id:String):Boolean = nativeRead {nativeReadBody_forgetMedia(id)}
    @Synchronized private fun nativeReadBody_forgetMedia(id:String):Boolean {
        requireOpen();if(mediaRead?.first=="media:"+id) { mediaRead?.second?.fill(0);mediaRead=null }
        val result=runtime.forgetMedia(id);requireOpen();return result
    }
    fun clearKeptMedia():Int = nativeRead {nativeReadBody_clearKeptMedia()}
    @Synchronized private fun nativeReadBody_clearKeptMedia():Int {
        requireOpen();mediaRead?.second?.fill(0);mediaRead=null
        val result=runtime.clearKeptMedia();requireOpen();return result
    }
    fun keptMediaUsage():Pair<Int,Long> = nativeRead {nativeReadBody_keptMediaUsage()}
    private fun nativeReadBody_keptMediaUsage():Pair<Int,Long> { requireOpen();val result=runtime.keptMediaUsage();requireOpen();return result }
    fun keptMediaIds():List<String> = nativeRead {nativeReadBody_keptMediaIds()}
    private fun nativeReadBody_keptMediaIds():List<String> { requireOpen();val result=runtime.keptMediaIds();requireOpen();return result }
    fun forgetOutboxPart(id:String):Boolean = nativeRead {nativeReadBody_forgetOutboxPart(id)}
    @Synchronized private fun nativeReadBody_forgetOutboxPart(id:String):Boolean {
        requireOpen();if(mediaRead?.first=="outbox:"+id) { mediaRead?.second?.fill(0);mediaRead=null }
        val result=runtime.forgetOutboxPart(id);requireOpen();return result
    }
    fun outboxRows():List<Pair<String,String>> = nativeRead {nativeReadBody_outboxRows()}
    private fun nativeReadBody_outboxRows():List<Pair<String,String>> { requireOpen();val result=runtime.outboxRows();requireOpen();return result }
    fun putOutboxRow(id:String,json:String):Unit = nativeRead {nativeReadBody_putOutboxRow(id,json)}
    /** Another phone's history rows of this account (LinkHistory, NativeDmRuntime.importHistory). */
    fun importHistory(rows:List<HistoryImportRow>):Pair<Int,Map<String,Long>> = nativeRead { requireOpen();val r=runtime.importHistory(rows);requireOpen();r }
    fun groupInfoDocument(group:Long):ByteArray? = nativeRead { requireOpen();val r=runtime.groupInfoDocument(group);requireOpen();r }
    fun importGroupInfo(group:Long,document:ByteArray):Boolean = nativeRead { requireOpen();val r=runtime.importGroupInfo(group,document);requireOpen();r }
    private fun nativeReadBody_putOutboxRow(id:String,json:String):Unit { requireOpen();runtime.putOutboxRow(id,json);requireOpen() }
    fun removeOutboxRow(id:String):Boolean = nativeRead {nativeReadBody_removeOutboxRow(id)}
    /** 2026-11-24 (emulator and S23: the settings read from the vault and parsed for every ask - 16 callers, every chat
     * screen's sound check, up to 0.36 s of the lane): the text as last read or written here, the only way it is written. A
     * write in flight leaves none kept (a read racing it never keeps the old text); the account closing drops it. */
    private val uiLock=Any();private var uiKnown=false;private var uiText:String?=null;private var uiTurn=0L
    fun uiSettings():String? {
        synchronized(uiLock) { if(uiKnown) { requireOpen();return uiText } }
        val turn=synchronized(uiLock) { uiTurn }
        val result=nativeRead { requireOpen();val result=runtime.uiSettings();requireOpen();result }
        synchronized(uiLock) { if(uiTurn==turn && status==State.OPEN) { uiKnown=true;uiText=result } }
        return result
    }
    private fun dropUiSettings() { synchronized(uiLock) { uiTurn++;uiKnown=false;uiText=null } }
    fun hiddenMessages(chat:String):Set<String> = nativeRead { requireOpen();val result=runtime.hiddenMessages(chat);requireOpen();result }
    fun hideMessages(chat:String,ids:List<String>):Unit = nativeRead { requireOpen();runtime.hideMessages(chat,ids);requireOpen() }
    fun moderationDecisions(chat:String):Map<String,Boolean> = nativeRead { requireOpen();val result=runtime.moderationDecisions(chat);requireOpen();result }
    fun chatLinesJournal():NativeChatLines.Journal = nativeRead { requireOpen();val result=runtime.chatLinesJournal();requireOpen();result }
    fun chatLines(chats:List<String>):Map<String,NativeChatLines.Kept> = nativeRead { requireOpen();val result=runtime.chatLines(chats);requireOpen();result }
    fun putChatLine(chat:String,line:com.skammessenger.chats.ChatSummary.Line,seen:Long,cleared:Long,expected:Long,volatile:Boolean,policy:String):Long? =
        nativeRead { requireOpen();val result=runtime.putChatLine(chat,line,seen,cleared,expected,volatile,policy);requireOpen();result }
    fun putChatLines(puts:List<com.skammessenger.chats.LinePut>):List<Long?> =
        nativeRead { requireOpen();val result=runtime.putChatLines(puts);requireOpen();result }
    fun keepModerationDecisions(chat:String,decided:Map<String,Boolean>):Unit = nativeRead { requireOpen();runtime.keepModerationDecisions(chat,decided);requireOpen() }
    fun putUiSettings(json:String?) {
        dropUiSettings()
        nativeRead { requireOpen();runtime.putUiSettings(json);requireOpen() }
        synchronized(uiLock) { uiTurn++;if(status==State.OPEN) { uiKnown=true;uiText=json } }
    }
    fun listLines():ByteArray? = nativeRead { requireOpen();val result=runtime.listLines()
        try { requireOpen() } catch(e:Throwable) { result?.fill(0);throw e };result }
    fun putListLines(bytes:ByteArray?):Unit = nativeRead { requireOpen();runtime.putListLines(bytes);requireOpen() }
    fun uiSettingsAndPhoto():Pair<String?,ByteArray?> = nativeRead {
        requireOpen();val result=runtime.uiSettingsAndPhoto()
        try { requireOpen() } catch(error:Throwable) { result.second?.fill(0);throw error }
        result
    }
    fun uiPhoto():ByteArray? = nativeRead {
        requireOpen();val result=runtime.uiPhoto()
        try { requireOpen() } catch(error:Throwable) { result?.fill(0);throw error }
        result
    }
    fun putUiPhoto(bytes:ByteArray?):Unit = nativeRead { requireOpen();runtime.putUiPhoto(bytes);requireOpen() }
    private fun nativeReadBody_removeOutboxRow(id:String):Boolean { requireOpen();val result=runtime.removeOutboxRow(id);requireOpen();return result }
    @Synchronized private fun wipeMediaTransfers() {
        mediaUpload?.box?.fill(0);mediaUpload=null
        mediaRead?.second?.fill(0);mediaRead=null
    }
    fun setVerified(peer:String,verified:Boolean):Boolean = nativeRead { nativeReadBody_setVerified(peer,verified) }
    private fun nativeReadBody_setVerified(peer:String,verified:Boolean):Boolean { requireOpen();val result=runtime.setVerified(peer,verified);requireOpen();return result }
    fun putGroupPhoto(group:Long,id:String,bytes:ByteArray) = nativeRead { nativeReadBody_putGroupPhoto(group,id,bytes) }
    private fun nativeReadBody_putGroupPhoto(group:Long,id:String,bytes:ByteArray) { requireOpen();runtime.putGroupPhoto(group,id,bytes);requireOpen() }
    /** Prepares and sends one group message now. Interrupted by the network (or a transient refusal, or a send that used up
     * its moves for now) after it was prepared, it stays queued and the outgoing group lane sends it; interrupted before, the
     * failure comes through (nothing was kept). */
    fun sendGroup(draft:NativeGroupMessageDraft):DmGroupSend = nativeRead { nativeReadBody_sendGroup(draft) }
    private fun nativeReadBody_sendGroup(draft:NativeGroupMessageDraft):DmGroupSend {
        requireOpen()
        val content=com.skammessenger.ratchet.GroupChatMessage(slot.account.server,draft.group,slot.account.account,draft.logicalId,
            draft.revision,draft.createdAt,draft.body)
        val sent=try { runtime.sendGroupMessage(content) } catch(error:Exception) {
            val later=error is com.skammessenger.ratchet.DmV2TransportFailure || error is com.skammessenger.ratchet.GroupV2WriteRefused ||
                error is com.skammessenger.ratchet.GroupV2ReadRefused || error is com.skammessenger.ratchet.GroupRosterRefused ||
                error is VaultException && error.code==VaultError.UNAVAILABLE
            if(!later)throw error
            runtime.groupSend(draft.group,draft.logicalId,draft.revision)?.takeIf { it.pending } ?: throw error
        }
        requireOpen()
        if(sent.pending)workers.wakeGroupSends()
        return sent
    }
    /** Trusted native full-content entry; not the future JavaScript request schema. */
    fun chats(afterRecordId:String?=null,limit:Int=50):HistoryChatPage = nativeRead { nativeReadBody_chats(afterRecordId,limit) }
    /** The chat list's heads of [peers] only, as one page. */
    fun chatHeads(peers:List<String>):HistoryChatPage = nativeRead { requireOpen();val page=HistoryChatPage(runtime.chatHeads(peers),null);requireOpen();page }
    /** The group list's heads of [groups] only, with their views, as one page. */
    fun groupHeads(groups:List<Long>):Pair<HistoryGroupChatPage,Map<Long,NativeGroupView?>> = nativeRead {
        requireOpen()
        val page=HistoryGroupChatPage(runtime.groupHeads(groups),null)
        val views=if(page.chats.isEmpty())emptyMap() else runtime.groupViews(page.chats.map { it.group })
        requireOpen();page to views
    }
    private fun nativeReadBody_chats(afterRecordId:String?=null,limit:Int=50):HistoryChatPage {
        requireOpen();val result=runtime.chats(afterRecordId,limit);requireOpen();return result
    }
    fun contact(peer:String):NativeContact? = nativeRead { nativeReadBody_contact(peer) }
    /** Several cards in one read of the shared lane (the chat list's names: one read a pass, not one a name). */
    fun contactsOf(peers:List<String>):Map<String,NativeContact?> = nativeRead { requireOpen();val r=runtime.contactsOf(peers);requireOpen();r }
    private fun nativeReadBody_contact(peer:String):NativeContact? {
        requireOpen();val result=runtime.contact(peer);requireOpen();return result
    }
    fun contacts(afterRecordId:String?,limit:Int):NativeContactPage = nativeRead { nativeReadBody_contacts(afterRecordId,limit) }
    private fun nativeReadBody_contacts(afterRecordId:String?,limit:Int):NativeContactPage {
        requireOpen();val result=runtime.contacts(afterRecordId,limit);requireOpen();return result
    }
    fun mediaToken():Pair<String,Long> = nativeRead { requireOpen();val result=runtime.mediaToken();requireOpen();result }
    fun refreshContact(peer:String,keepName:Boolean=false):NativeContact? = nativeRead { nativeReadBody_refreshContact(peer,keepName) }
    fun refreshContacts(peers:List<String>):Map<String,NativeContact?> = nativeRead { requireOpen();val r=runtime.refreshContacts(peers);requireOpen();r }
    private fun nativeReadBody_refreshContact(peer:String,keepName:Boolean):NativeContact? {
        requireOpen();val result=runtime.refreshContact(peer,keepName);requireOpen();return result
    }
    fun contactNickname(peer:String,expectedRevision:Long,nickname:String):NativeContact = nativeRead { nativeReadBody_contactNickname(peer,expectedRevision,nickname) }
    private fun nativeReadBody_contactNickname(peer:String,expectedRevision:Long,nickname:String):NativeContact {
        requireOpen();val result=runtime.contactNickname(peer,expectedRevision,nickname);requireOpen();return result
    }
    fun contactPermission(peer:String):NativeContactPermissionView = nativeRead { nativeReadBody_contactPermission(peer) }
    private fun nativeReadBody_contactPermission(peer:String):NativeContactPermissionView {
        requireOpen();val result=runtime.contactPermission(peer);requireOpen();return result
    }
    fun contactPermissions(afterRecordId:String?,limit:Int):NativeContactPermissionPage = nativeRead { nativeReadBody_contactPermissions(afterRecordId,limit) }
    private fun nativeReadBody_contactPermissions(afterRecordId:String?,limit:Int):NativeContactPermissionPage {
        requireOpen();val result=runtime.contactPermissions(afterRecordId,limit);requireOpen();return result
    }
    fun chooseContact(peer:String,expectedRevision:Long,added:Boolean):NativeContactPermissionView = nativeRead { nativeReadBody_chooseContact(peer,expectedRevision,added) }
    private fun nativeReadBody_chooseContact(peer:String,expectedRevision:Long,added:Boolean):NativeContactPermissionView {
        requireOpen();val work=runtime.chooseContact(peer,expectedRevision,added);requireOpen()
        if(added)workers.tellProfilesSoon()
        val result=runtime.contactPermission(peer,work.choice.requestId);requireOpen();return result
    }
    fun retryContactPermission(peer:String,requestId:String):NativeContactPermissionView = nativeRead { nativeReadBody_retryContactPermission(peer,requestId) }
    private fun nativeReadBody_retryContactPermission(peer:String,requestId:String):NativeContactPermissionView {
        requireOpen();runtime.retryContactPermission(peer,requestId);requireOpen()
        workers.tellProfilesSoon()
        val result=runtime.contactPermission(peer,requestId);requireOpen();return result
    }
    /** The wallet's gift flow only: the record of a gift to [peer], queued like a message before
     * the wallet sends the transfer; the same [logicalId] and [createdAt] again prepare nothing new. */
    fun prepareGift(peer:String,gift:com.skammessenger.ratchet.DmChatBody.Gift,logicalId:String,createdAt:Long):DmFanoutManifest = nativeRead { nativeReadBody_prepareGift(peer,gift,logicalId,createdAt) }
    private fun nativeReadBody_prepareGift(peer:String,gift:com.skammessenger.ratchet.DmChatBody.Gift,logicalId:String,createdAt:Long):DmFanoutManifest {
        requireOpen()
        val manifest=runtime.prepareGift(peer,gift,logicalId,createdAt)
        requireOpen()
        workers.wakeOutgoing()
        requireOpen()
        return manifest
    }
    /** A reply, a forward, a reaction, an edit or a tombstone (inner format 2); identity and origin are native. */
    fun prepareMessage(draft:NativeDmMessageDraft):DmFanoutManifest = nativeRead { nativeReadBody_prepareMessage(draft) }
    private fun nativeReadBody_prepareMessage(draft:NativeDmMessageDraft):DmFanoutManifest {
        requireOpen()
        val manifest=runtime.prepareFanoutMessage(com.skammessenger.ratchet.DmChatMessage(slot.account.server,
            slot.account.account,draft.peer,draft.logicalId,draft.revision,draft.createdAt,draft.body))
        requireOpen()
        runCatching { runtime.offerLinked(manifest.key) } // a contact nearby has it at once (links without the internet)
        workers.wakeOutgoing()
        requireOpen()
        return manifest
    }
    fun prepareText(content:DmChatText):DmFanoutManifest = nativeRead { nativeReadBody_prepareText(content) }
    private fun nativeReadBody_prepareText(content:DmChatText):DmFanoutManifest {
        requireOpen()
        val manifest=runtime.prepareFanout(content)
        requireOpen()
        runCatching { runtime.offerLinked(manifest.key) }
        workers.wakeOutgoing()
        requireOpen()
        return manifest
    }
    fun groupDeliveryStates(group:Long,logicalIds:List<String>):Map<String,String> = nativeRead { nativeReadBody_groupDeliveryStates(group,logicalIds) }
    private fun nativeReadBody_groupDeliveryStates(group:Long,logicalIds:List<String>):Map<String,String> {
        requireOpen();val states=runtime.groupDeliveryStates(group,logicalIds);requireOpen();return states
    }
    fun deliveryStates(peer:String,logicalIds:List<String>):Map<String,String> = nativeRead { nativeReadBody_deliveryStates(peer,logicalIds) }
    private fun nativeReadBody_deliveryStates(peer:String,logicalIds:List<String>):Map<String,String> {
        requireOpen();val states=runtime.deliveryStates(peer,logicalIds);requireOpen();return states
    }
    fun page(chat:String,afterSequence:Long=0,limit:Int=50):HistoryPage = nativeRead { nativeReadBody_page(chat,afterSequence,limit) }
    private fun nativeReadBody_page(chat:String,afterSequence:Long=0,limit:Int=50):HistoryPage {
        requireOpen()
        val page=runtime.page(chat,afterSequence,limit)
        try { requireOpen();return page }
        catch(error:Throwable) { page.messages.forEach { it.wipe() };throw error }
    }
    fun wakeAll():NativeDmTextWorkerSession.WakeResult = nativeRead { nativeReadBody_wakeAll() }
    private fun nativeReadBody_wakeAll():NativeDmTextWorkerSession.WakeResult {
        requireOpen();return workers.wakeAll()
    }
    /** A new socket is on this entry's line; every lane runs again now. */
    fun reconnected():Boolean = nativeRead { requireOpen();push.get()?.wake();workers.reconnected() } // The route too: an entry opened locally or offline registers it only once it has a socket.
    /** Public registration progress only; no FCM token, route key or payload crosses this owner. */
    data class PushRegistration(val stage:String,val state:com.skammessenger.ratchet.NativePushRouteState?)
    /** Explicit off-UI native synchronization after user-opened, signed enrollment. First settle
     * exact persisted PENDING work, even if Firebase changed meanwhile. Never silently rebase a
     * conflict. Re-read the latest installation token AFTER settlement, before choosing a new
     * durable request. A callback during that new write is handled by the next explicit call. */
    fun synchronizePushToken(context:android.content.Context):PushRegistration? = nativeRead { nativeReadBody_synchronizePushToken(context) }
    private fun nativeReadBody_synchronizePushToken(context:android.content.Context):PushRegistration? {
        requireOpen();runtime.requireAccountOwner(slot)
        var work=runtime.pushRouteWork()
        requireOpen()
        if(work?.stage=="PENDING") {
            work=runtime.retryPushRoute(work.choice.requestId);requireOpen()
        }
        if(work?.stage=="CONFLICT")return PushRegistration(work.stage,work.result)
        val token=com.skammessenger.NativePushTokenInbox.latest(context)
        requireOpen()
        if(token!=null && (work==null || work.choice.token!=token)) {
            work=runtime.choosePushRoute(token);requireOpen()
        }
        return work?.let { PushRegistration(it.stage,it.result) }
    }
    data class PushWake(val queued:NativeDmRuntime.QueuedPush,val incoming:Boolean,
                        val prekeys:Boolean,val delivery:Boolean,val groups:Boolean=false)
    /** Explicit post-open native lane; off UI, no slot choice or FCM registration from the hint.
     * Reuses this owner's existing workers: their canonical receive commits before storage ACK.
     * No second receive coordinator is started. Scheduling/coalescing never counts as delivery;
     * retained ciphertext hints can be retried even after an unavailable/blocked worker. Group
     * hints wake the group lane, never the personal-text lane. Ordinary cutover stays closed. */
    fun wakeQueuedPush(context:android.content.Context,seen:MutableSet<String>?=null):PushWake = nativeRead { nativeReadBody_wakeQueuedPush(context,seen) }
    private fun nativeReadBody_wakeQueuedPush(context:android.content.Context,seen:MutableSet<String>?=null):PushWake {
        requireOpen();runtime.requireAccountOwner(slot)
        // [seen]: the push lane's hints already turned into wakes (a hint stays in the queue for a day; once is enough).
        val items=com.skammessenger.NativePushWake.queued(context).let { all ->
            if(seen==null)all else synchronized(seen) { all.filter { it.id !in seen } }
        }
        requireOpen()
        val queued=runtime.queuedPush(items)
        requireOpen()
        val incoming=queued.personal>0 && workers.wakeIncoming()
        requireOpen()
        val prekeys=queued.personal>0 && workers.wakePrekeys()
        requireOpen()
        val delivery=queued.personal>0 && workers.wakeDelivery()
        requireOpen()
        val groups=queued.groups>0 && workers.wakeGroups()
        requireOpen()
        // Only now are these hints done with: a failure before this left them to the next pass.
        if(seen!=null)synchronized(seen) { if(seen.size+items.size>4*com.skammessenger.NativePushHintQueue.LIMIT)seen.clear();items.forEach { seen.add(it.id) } }
        return PushWake(queued,incoming,prekeys,delivery,groups)
    }
    /** Closed-app notifications: the push lane of this open account and its signal subscription. */
    private val push=AtomicReference<NativePushWorker?>(null)
    private val pushSignals=AtomicReference<Closeable?>(null)
    private val pushHintsSeen=HashSet<String>()
    internal val pushLane:NativePushWorker? get()=push.get()
    /** One pass now (retained hints, then the route of the installation's latest token), another at each signal. */
    private fun startPush(context:android.content.Context) = nativeRead { nativeReadBody_startPush(context) }
    private fun nativeReadBody_startPush(context:android.content.Context) {
        if(nativeReads!=null) {
            val capture=nativePushCapture ?: throw VaultException(VaultError.UNAVAILABLE)
            val drain=nativePushDrain ?: throw VaultException(VaultError.UNAVAILABLE)
            startPushCaptured(nativePushPort(context),capture,drain);return
        }
        val lane=NativePushWorker.create(nativePushPort(context))
        push.set(lane)
        pushSignals.set(com.skammessenger.NativePushSignals.listen { kind -> push.get()?.signal(kind) })
        // A lock racing the start: closeReads stops what it finds, this stops what it missed.
        if(readsClosed.get() || state.get()!=State.OPEN)stopPush() else lane.wake()
    }
    /** Resource-free callback object; each later invocation acquires its own
     * exact read actor before any slot/runtime/platform access. */
    private fun nativePushPort(context:android.content.Context):NativePushPort = object:NativePushPort {
        override fun register():String? = nativeRead { nativePush_register(context) }
        override fun wakeQueued():Int = nativeRead { nativePush_wakeQueued(context) }
    }

    private fun nativePush_register(context:android.content.Context):String? {
                // DURESS-SPEC §7: only the slot the person chose for the phone's notifications keeps a route (and names for its
                // notices); any other slot removes the route it may still have.
                if(!holdsNotifications(context)) { runtime.dropPushRoute();return null }
                val stage=synchronizePushToken(context)?.stage
                if(stage=="APPLIED") {
                    rememberPushRoute(context)
                    // The phone's preview key follows «Показывать текст сообщения» (on this lane, off the
                    // page's calls; a failure is tried again at the lane's next pass).
                    runCatching { syncPushPreview(com.skammessenger.chats.AccountUiSettings.of(uiSettings()).showContent()) }
                }
                return stage
    }

    private fun nativePush_wakeQueued(context:android.content.Context):Int {
                val queued=wakeQueuedPush(context,pushHintsSeen).queued
                // On screen with the account open, the generic "open SKAM" notice has done its job.
                if(com.skammessenger.MainActivity.isInForeground())com.skammessenger.NativePushWake.cancel(context)
                return queued.personal+queued.groups
    }

    private class NativePushOwned(val receipt:NativeAccountEntryCloseCapture.Record,
        val lane:NativePushWorker,val subscription:Closeable):Closeable {
        override fun close() {
            receipt.firstClose {
                NativeAccountEntryCloseCapture.closeAll(listOf({subscription.close()},{lane.close()}))
            }
        }
    }
    private val nativePushOwned=AtomicReference<NativePushOwned?>(null)

    /** The entire listener invocation uses the SAME Session read gate. The lane
     * reference is immutable; a late snapshot never looks up a replacement. */
    private fun startPushCaptured(port:NativePushPort,capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,
        listen:((com.skammessenger.NativePushSignals.Kind)->Unit,(Closeable)->Unit)->Closeable =
            com.skammessenger.NativePushSignals::listenCaptured) {
        val reads=nativeReads ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(nativeReadsRecord?.belongsTo(capture)==true,VaultError.INVALID)
        // Check exact native gate/creator/scope before production, not after a
        // subscription is installed or a physical executor can be created.
        reads.ports(drain,this,slot)
        capture.producing {
            val receipt=capture.reserve()
            var lane:NativePushWorker?=null
            var subscription:Closeable?=null
            var owned:NativePushOwned?=null
            try {
                val producer=drain.producer(receipt,this)
                producer.borrowed(this)
                lane=NativePushWorker.createCaptured(port,capture,drain)
                receipt.retain(lane);producer.borrowed(lane) // Its own factory owns its WORKER evidence.
                val exactLane=lane
                val returned=listen({kind->nativeRead {exactLane.signal(kind)}},{handle->
                    check(subscription==null) {"Duplicate native subscription acquisition"}
                    subscription=handle // Locally owned BEFORE retain/description can fail.
                    receipt.retain(handle)
                    producer.owned(handle,listOf(reads.callbackPort(drain,handle,this,slot)))
                })
                check(returned===subscription) {"Foreign native subscription result"}
                // No new resource may be acquired after this holder becomes visible.
                val acquired=NativePushOwned(receipt,exactLane,returned)
                owned=acquired;receipt.retain(acquired);producer.borrowed(acquired)
                demand(!readsClosed.get() && state.get()==State.OPEN,VaultError.LOCKED)
                demand(nativePushOwned.compareAndSet(null,acquired),VaultError.CONFLICT)
                demand(push.compareAndSet(null,exactLane),VaultError.CONFLICT)
                if(readsClosed.get() || state.get()!=State.OPEN) {
                    nativePushOwned.compareAndSet(acquired,null)
                    push.compareAndSet(exactLane,null)
                    acquired.close()
                } else exactLane.wake()
            } catch(failure:Throwable) {
                val exactOwned=owned
                if(exactOwned!=null)nativePushOwned.compareAndSet(exactOwned,null)
                lane?.let {push.compareAndSet(it,null)}
                try {
                    if(exactOwned!=null)exactOwned.close()
                    else receipt.firstClose {
                        NativeAccountEntryCloseCapture.closeAll(listOf(
                            {subscription?.close();Unit},{lane?.close();Unit}))
                    }
                } catch(cleanup:Throwable) {
                    if(cleanup!==failure && failure.suppressed.none {it===cleanup})failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }
    }
    private fun stopPushCaptured() {
        val exact=nativePushOwned.getAndSet(null) ?: return
        push.compareAndSet(exact.lane,null)
        exact.close()
    }

    private fun stopPush() {
        if(nativeReads!=null) {stopPushCaptured();return}
 pushSignals.getAndSet(null)?.close();push.getAndSet(null)?.close() }
    /** The applied route of the phone's notification slot, kept outside the vault so a closed app can open its call and
     * message hints and name who they are from. */
    private fun rememberPushRoute(context:android.content.Context) = nativeRead { nativeReadBody_rememberPushRoute(context) }
    private fun nativeReadBody_rememberPushRoute(context:android.content.Context) {
        val work=runtime.pushRouteWork()?.takeIf { it.stage=="APPLIED" } ?: return
        val result=work.result ?: return;val route=result.route ?: return
        requireOpen()
        com.skammessenger.NativePushNames.remember(context,com.skammessenger.NativePushNames.Route(slot.account.server,
            slot.account.account,result.device,result.epoch,route,result.revision,work.choice.pushKey))
    }
    private fun holdsNotifications(context:android.content.Context) = nativeRead { nativeReadBody_holdsNotifications(context) }
    private fun nativeReadBody_holdsNotifications(context:android.content.Context)=
        NativePushSlot.holds(context,slot.session.opened.slot.index,slot.session.generation)
    /** The display names of this account's contacts and groups for the phone's notifications; kept only when this account
     * holds them (DURESS-SPEC §7) and its route is known; false when nothing was kept (the page sends them again later). */
    fun setPushNames(names:Map<String,String>):Boolean = nativeRead { nativeReadBody_setPushNames(names) }
    private fun nativeReadBody_setPushNames(names:Map<String,String>):Boolean {
        requireOpen()
        val context=slot.history.fileContext()
        if(!holdsNotifications(context))return false
        return com.skammessenger.NativePushNames.setNames(context,slot.account.account,names)
    }
    /** This phone's preview key (NativePushNames) published while this account
     * holds the phone's notifications and «Показывать текст сообщения» is on ([show]; once a run of the app, in case the server
     * lost it - the same statement, nothing in it says when); off, it is taken off the server and the phone. Called on the
     * notification lane; a network failure leaves it for the lane's next pass. */
    fun syncPushPreview(show:Boolean) = nativeRead { nativeReadBody_syncPushPreview(show) }
    private fun nativeReadBody_syncPushPreview(show:Boolean) {
        requireOpen()
        val context=slot.history.fileContext()
        if(!holdsNotifications(context))return
        val account=slot.account.account
        com.skammessenger.NativePushNames.setShowText(context,account,show)
        val route=com.skammessenger.NativePushNames.route(context,account) ?: return
        if(show) {
            val key=com.skammessenger.NativePushNames.previewKey(context,account) ?: return
            if(key.published>0 && key.pub==publishedPreview)return
            val statement=com.skammessenger.ratchet.PushPreviewWire.keyStatement(route.server,account,route.device,route.epoch,key.pub)
            runtime.publishPushPreviewKey(route.device,route.epoch,statement);requireOpen()
            com.skammessenger.NativePushNames.markPreviewPublished(context,account,key.pub);publishedPreview=key.pub
        } else if(com.skammessenger.NativePushNames.hasPreview(context,account)) {
            runtime.deletePushPreviewKey(route.device,route.epoch);requireOpen()
            com.skammessenger.NativePushNames.dropPreview(context,account);publishedPreview=null
        }
    }
    /** The preview key this run of the app published (memory: the next run publishes it once again). */
    @Volatile private var publishedPreview:String?=null
    /** «Показывать текст сообщения» changed: the notification lane runs again (and with it the preview key). */
    fun pushSettingsChanged() = nativeRead { nativeReadBody_pushSettingsChanged() }
    private fun nativeReadBody_pushSettingsChanged() {
        requireOpen();val context=slot.history.fileContext()
        // The phone stops (or starts) showing text at once, whatever the lane's route does next (review 2026-10-25).
        if(holdsNotifications(context))com.skammessenger.NativePushNames.setShowText(context,slot.account.account,
            com.skammessenger.chats.AccountUiSettings.of(uiSettings()).showContent())
        com.skammessenger.NativePushSignals.changed(com.skammessenger.NativePushSignals.Kind.TOKEN)
    }
    data class PushChoice(val on:Boolean,val asked:Boolean)
    /** Whether this account gets the phone's notifications, and whether the person was asked about it here. */
    fun pushChoice():PushChoice = nativeRead { nativeReadBody_pushChoice() }
    private fun nativeReadBody_pushChoice():PushChoice {
        requireOpen();val context=slot.history.fileContext()
        val on=holdsNotifications(context);val asked=runtime.pushAsked();requireOpen()
        return PushChoice(on,asked)
    }
    /** The person turns this account's notifications on (taking them from whichever account had them: that account's names
     * go at once, its route when it next opens) or off; the lane registers or removes the route right away. */
    fun setPushChoice(on:Boolean) = nativeRead { nativeReadBody_setPushChoice(on) }
    private fun nativeReadBody_setPushChoice(on:Boolean) {
        requireOpen();val context=slot.history.fileContext()
        val holds=holdsNotifications(context)
        val taking=on && !holds
        if(taking) { com.skammessenger.NativePushNames.forget(context);NativePushSlot.take(context,slot.session.opened.slot.index,slot.session.generation) }
        if(!on && holds) { NativePushSlot.release(context);com.skammessenger.NativePushNames.forget(context) }
        runtime.markPushAsked();requireOpen()
        val signal={ push.get()?.signal(com.skammessenger.NativePushSignals.Kind.TOKEN) }
        // Point 34 (audit 2026-10-20): an account taking the notifications gets a new token first, so the route another
        // account left on the server (one that is hidden now, or did not open again) wakes nothing, and the server never
        // holds two accounts with this phone's token. Without Firebase (a build without push) the old way.
        if(!taking) { signal();return }
        // After deleteToken Firebase gives no onNewToken by itself,
        // so the lane registered the deleted token kept in NativePushTokenInbox; the new one is asked for and kept first.
        val rotating=runCatching {
            val messaging=com.google.firebase.messaging.FirebaseMessaging.getInstance()
            messaging.deleteToken().addOnCompleteListener {
                messaging.token.addOnCompleteListener { task ->
                    val fresh=if(task.isSuccessful)task.result else null
                    // The inbox writes off the main thread.
                    Thread({
                        if(fresh!=null)runCatching { com.skammessenger.NativePushTokenInbox.record(context,fresh) }
                        signal()
                    },"skam-push-token-rotate").apply { isDaemon=true }.start()
                }
            };true
        }.getOrDefault(false)
        if(!rotating)signal()
    }
    /** Unverified durable custody only, including while locked. Never reads secrets or emits ACK. */
    fun queueLocked(raw:IncomingEnvelope):InboxQueued {
        demand(state.get()!=State.CLOSED,VaultError.LOCKED)
        val queued=receiver.queue(raw)
        demand(state.get()!=State.CLOSED,VaultError.LOCKED)
        return queued
    }
    /** Native wallet host only (never JS): this OPEN session's slot for the wallet account switch. */
    /** Native adapter only: exact completed owning Session/root, no current-account selector or new authority. */
    internal fun <T> withCapturedSlot(use:(NativeAccountSlot,NativeAccountEntryCloseCapture,NativeAccountEntryScopeDrain)->T):T = nativeRead {
        requireOpen()
        val capture=nativePushCapture ?: throw VaultException(VaultError.UNAVAILABLE)
        val drain=nativePushDrain ?: throw VaultException(VaultError.UNAVAILABLE)
        requireCapturedOwner(slot,capture,drain)
        use(slot,capture,drain)
    }
    internal fun <T> withWalletSlot(use:(NativeAccountSlot)->T):T = nativeRead { nativeReadBody_withWalletSlot(use) }
    /** The open account's system picker handoff (NativeAccountSlot.beginSystemPicker). */
    internal fun beginSystemPicker():HistoryRemoteAdmission = nativeRead { requireOpen();slot.beginSystemPicker() }
    private fun <T> nativeReadBody_withWalletSlot(use:(NativeAccountSlot)->T):T { requireOpen();return use(slot) }
    /** This account's own code change. Success ends the vault session (the next open needs the new code). */
    fun changeCode(oldCode:CharArray,newCode:CharArray) = nativeRead { nativeReadBody_changeCode(oldCode,newCode) }
    private fun nativeReadBody_changeCode(oldCode:CharArray,newCode:CharArray) { requireOpen();slot.history.changeCode(slot.session,slot.account,oldCode,newCode) }
    /** This account's opening PIN on (the new PIN) or off (the current one).
     * Success ends the vault session, as a code change does. */
    fun setPin(enabled:Boolean,code:CharArray) = nativeRead { nativeReadBody_setPin(enabled,code) }
    private fun nativeReadBody_setPin(enabled:Boolean,code:CharArray) {
        requireOpen()
        if(enabled)slot.history.enablePin(slot.session,slot.account,code) else slot.history.disablePin(slot.session,slot.account,code)
    }
    /** The wallet's own gate over this open account (PIN, or its SKAM fingerprint). */
    fun walletPinEnabled():Boolean = nativeRead { requireOpen();slot.history.walletPinEnabled(slot.session,slot.account) }
    fun verifyWalletCode(code:CharArray) = nativeRead { requireOpen();slot.history.verifyWalletCode(slot.session,slot.account,code) }
    fun beginWalletBiometric():javax.crypto.Cipher = nativeRead { requireOpen();slot.history.beginWalletBiometric(slot.session,slot.account) }
    fun finishWalletBiometric(authorized:javax.crypto.Cipher) = nativeRead { requireOpen();slot.history.finishWalletBiometric(slot.session,slot.account,authorized) }
    fun biometricEnabled():Boolean = nativeRead { nativeReadBody_biometricEnabled() }
    private fun nativeReadBody_biometricEnabled():Boolean { requireOpen();return slot.history.biometricUnlockEnabled(slot.session,slot.account) }
    fun beginBiometricEnrollment():NativeHistoryStore.BiometricEnrollment = nativeRead { nativeReadBody_beginBiometricEnrollment() }
    private fun nativeReadBody_beginBiometricEnrollment():NativeHistoryStore.BiometricEnrollment {
        requireOpen();return slot.history.beginBiometricEnrollment(slot.session,slot.account)
    }
    fun finishBiometricEnrollment(e:NativeHistoryStore.BiometricEnrollment,authorized:javax.crypto.Cipher) = nativeRead { nativeReadBody_finishBiometricEnrollment(e,authorized) }
    private fun nativeReadBody_finishBiometricEnrollment(e:NativeHistoryStore.BiometricEnrollment,authorized:javax.crypto.Cipher) {
        requireOpen();slot.history.finishBiometricEnrollment(slot.session,slot.account,e,authorized)
    }
    fun disableBiometric() = nativeRead { nativeReadBody_disableBiometric() }
    private fun nativeReadBody_disableBiometric() { requireOpen();slot.history.disableBiometricUnlock(slot.session,slot.account) }
    /** This account's saved auto-lock delay, applied again at every unlock. */
    fun autoLock():HistoryAutoLock = nativeRead { nativeReadBody_autoLock() }
    private fun nativeReadBody_autoLock():HistoryAutoLock { requireOpen();return slot.history.backgroundLockDelay(slot.session,slot.account) }
    fun setAutoLock(value:HistoryAutoLock) = nativeRead { nativeReadBody_setAutoLock(value) }
    private fun nativeReadBody_setAutoLock(value:HistoryAutoLock) { requireOpen();slot.history.setBackgroundLockDelay(slot.session,slot.account,value) }
    /** No master monitor: revoke runtime before cancelling workers and clearing account keys.
     * Account-key revocation precedes waiting for a store operation. Public writer is not revoked. */
    internal fun fenceAccess() {
        nativeReads?.fence()
        state.compareAndSet(State.OPEN,State.LOCKED);runtime.revokeAccess()
    }
    fun lock() {
        val held=nativeAggregate
        if(held==null)lockOwned() else held.control {lockOwned()}
    }
    private fun lockOwned() {
        fenceAccess()
        closeAll(listOf(Closeable { closeReads() },lifecycle))
    }
    private fun <T> nativeRead(body:()->T):T {
        val observed=nativeReads
        return if(observed==null)body() else observed.read(body)
    }

    /** Native binding before publication; the slot is borrowed in THIS record
     * and must have its independent owning/SDK evidence in the whole scope. */
    internal fun describeNativeReads(capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,expectedSlot:NativeAccountSlot) {
        val receipt=nativeReadsRecord
        demand(slot===expectedSlot && receipt?.belongsTo(capture)==true,VaultError.INVALID)
        val observed=nativeReads ?: throw VaultException(VaultError.UNAVAILABLE)
        val producer=drain.producer(receipt!!,slot)
        producer.borrowed(slot)
        producer.owned(this,observed.ports(drain,this,slot))
    }

    private fun closeReads() {
        val observed=nativeReads
        if(observed==null)closeReadsOwned()
        else observed.close {
            check(nativeReadsRecord!!.firstClose {
                check(!readsClosed.get()) {"Lost exact first Session read closer"}
                closeReadsOwned()
            }) {"Lost exact Session read capture ownership"}
        }
    }
    private fun closeReadsOwned() {
        if(!readsClosed.compareAndSet(false,true))return
        try { closeAll(listOf(Closeable { wipeMediaTransfers() },Closeable { stopPush() },workers,slot)) }
        catch(error:Throwable) { readsFailed.set(true);throw error }
        finally { readsComplete.set(true) }
    }
    /** Fixed host first requests cleanup, then closes its other exact owners and
     * seals capture before observation. No await/seal/source/Store disposition is
     * hidden inside close. A synchronous close may block in native cleanup. */
    internal fun requestNativeClose(capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,expectedSlot:NativeAccountSlot) {
        requireCapturedOwner(expectedSlot,capture,drain)
        val held=nativeAggregate ?: throw VaultException(VaultError.UNAVAILABLE)
        held.requireComplete(this)
        drain.requireWaitAllowed()
        // Actual local self-wait tests BEFORE any admission/owner mutation.
        held.port(this).await(0)
        val reads=nativeReads ?: throw VaultException(VaultError.UNAVAILABLE)
        reads.ports(drain,this,expectedSlot).forEach {it.await(0)}
        capture.awaitFirstReturns(0)
        close()
    }
    /** Observation ONLY, after the host requested all first closers. Physical
     * Net/Push and source retirement remain mandatory native evidence.
     * Missing domains yield UNKNOWN, never cleanup flags/body-return success. */
    internal fun awaitNativeScopeReturns(capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,expectedSlot:NativeAccountSlot,
        timeoutMillis:Long):NativeAccountEntryScopeDrain.Result {
        requireCapturedOwner(expectedSlot,capture,drain)
        val held=nativeAggregate ?: throw VaultException(VaultError.UNAVAILABLE)
        held.requireComplete(this)
        drain.requireWaitAllowed()
        held.port(this).await(0)
        (nativeReads ?: throw VaultException(VaultError.UNAVAILABLE))
            .ports(drain,this,expectedSlot).forEach {it.await(0)}
        return drain.awaitReturns(timeoutMillis)
    }

    internal fun nativeOwnerPort(capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain,expectedSlot:NativeAccountSlot):NativeAccountEntryScopeDrain.Port {
        requireCapturedOwner(expectedSlot,capture,drain)
        val held=nativeAggregate ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(held.slot===expectedSlot && held.capture===capture && held.drain===drain,VaultError.INVALID)
        return held.port(this)
    }
    override fun close() {
        nativeAggregate?.let {held->
            nativeReads?.fence();state.set(State.CLOSED)
            held.close {closeOwned()};return
        }
        val receipt=nativeOwnerRecord
        if(receipt==null)closeOwned() else {
            nativeReads?.fence();state.set(State.CLOSED)
            receipt.firstClose {receipt.retainClosing(this);closeOwned()}
        }
    }
    private fun closeOwned() {
        nativeReads?.fence()
        state.set(State.CLOSED)
        dropUiSettings()
        closeAll(listOf(Closeable { closeReads() },Closeable {
            if(writerClosed.compareAndSet(false,true))receiver.close()
        },lifecycle))
    }
    // Final constructor resource: all Session field initializers precede this producer.
    // No lifecycle callback is registered or started before this constructor returns.
    private val nativeLifecycle=if(nativePushCapture!=null)createNativeLifecycle() else null
    /** Outer AccountSession construction/first-close stacks only. Read, receiver,
     * writer, lifecycle, worker, Slot and SDK owners keep their own exact receipts.
     * A captured partial this is metadata, never external disposal authority. */
    private class CapturedAccount(val receipt:NativeAccountEntryCloseCapture.Record,
        val slot:NativeAccountSlot,val capture:NativeAccountEntryCloseCapture,
        val drain:NativeAccountEntryScopeDrain) {
        private val completion=NativeAccountEntryLifecycleCompletion()
        private var binding:NativeAccountEntryLifecycleCompletion.Binding?=null
        private var producer:NativeAccountEntryScopeDrain.Producer?=null
        private var accepted=false
        @Volatile private var partial:NativeDmTextAccountSession?=null
        @Volatile private var completed:NativeDmTextAccountSession?=null
        fun initialize() {
            producer=drain.producer(receipt,slot) // Exact issuer BEFORE exclusive Slot transfer.
            accepted=true // Failed issuer validation never reclaims a caller-owned Slot.
            binding=completion.bind(this,slot,receipt)
            borrowed(slot);producer!!.owned(this,ports(this))
        }
        fun acceptedSlot()=accepted
        private fun ports(subject:Any):List<NativeAccountEntryScopeDrain.Port> {
            check(completion.boundTo(this,slot,receipt)) {"Exact AccountSession issuer required"}
            fun observed(s:NativeAccountEntryLifecycleCompletion.Snapshot)=NativeAccountEntryScopeDrain.Observation(
                s.state==NativeAccountEntryLifecycleCompletion.State.RETURNED ||
                    s.state==NativeAccountEntryLifecycleCompletion.State.FAULTED,s.failures.toList())
            return listOf(drain.port(subject,slot,NativeAccountEntryScopeDrain.Kind.LIFECYCLE,
                {_,ms->observed(completion.awaitReturns(ms))},{observed(completion.snapshot())}))
        }
        fun borrowed(value:Any) {producer!!.borrowed(value);receipt.retain(value)}
        fun bindPartial(value:NativeDmTextAccountSession) {
            check(partial==null && value.nativeAggregate===this && value.nativeOwnerRecord===receipt)
            partial=value // BEFORE constructor metadata/other field initializers can fail.
            producer!!.owned(value,ports(value));receipt.retain(value)
        }
        fun complete(value:NativeDmTextAccountSession) {
            check(partial===value && value.nativeAggregate===this && value.nativeOwnerRecord===receipt)
            completed=value // ONLY the actual returned constructor grants host API authority.
        }
        fun requireComplete(value:NativeDmTextAccountSession) {
            demand(completed===value && value.nativeAggregate===this,VaultError.INVALID)
        }
        fun port(value:NativeDmTextAccountSession):NativeAccountEntryScopeDrain.Port {
            check(partial===value && value.nativeAggregate===this) {"Exact AccountSession required"}
            return ports(value).single()
        }
        fun nativeFailure(error:Throwable) {binding?.nativeFailure(error)}
        fun <T> produce(body:()->T):T {
            val actor=checkNotNull(binding).beginStart() ?: throw VaultException(VaultError.LOCKED)
            try {return body()}
            catch(error:Throwable) {actor.fault(error);throw error}
            finally {actor.returned()}
        }
        /** Synchronous lock is held even when its nested read closer fences requests. */
        fun control(body:()->Unit) {
            val actor=checkNotNull(binding).beginRequest() ?: return
            try {body()} catch(error:Throwable) {actor.fault(error);throw error}
            finally {actor.returned()}
        }
        fun close(body:()->Unit) {
            receipt.firstClose {
                val exact=binding;val actor=exact?.beginClose()
                check(exact==null || actor!=null) {"Lost exact AccountSession first closer"}
                try {nativeWorkerCapturedCloseAll(listOf(
                    {producer?.owned(this,ports(this));receipt.retainClosing(this)},
                    {partial?.let {producer?.owned(it,ports(it));receipt.retainClosing(it)};Unit},
                    body))}
                catch(error:Throwable) {actor?.fault(error);throw error}
                finally {actor?.returned()}
            }
        }
    }

    companion object {
        /** The bridge's piece of an attachment: 1 MiB (about 1.4 MB of base64 in one plugin call). */
        const val MEDIA_CHUNK=1024*1024
        /** Consumes the code array on every path, including UI-thread rejection and bad code.
         * The code alone selects the account. No legacy store/account hint, provisioning,
         * namespace preparation, enrollment, v1 fallback or automatic cutover is permitted.
         * Ordinary take() retains its closed gate; a refused admission closes the exact slot.
         */
        fun open(history:NativeHistoryStore,crypto:CryptoPlugin,net:NetPlugin,
                 code:CharArray):NativeDmTextAccountSession =
            openOwned(history,crypto,code) { take(it,net) }

        /** Native SHADOW qualification only; attach must use the supplied exact slot and its
         * already prepared/enrolled namespace. This factory is not registered with Capacitor.
         */
        internal fun openFixture(history:NativeHistoryStore,crypto:CryptoPlugin,code:CharArray,
                                 attach:(NativeAccountSlot)->NativeDmRuntime):NativeDmTextAccountSession =
            openOwned(history,crypto,code) { slot -> takeFixture(slot,attach(slot)) }

        private fun openOwned(history:NativeHistoryStore,crypto:CryptoPlugin,code:CharArray,
                              take:(NativeAccountSlot)->NativeDmTextAccountSession):NativeDmTextAccountSession {
            var slot:NativeAccountSlot?=null
            try {
                slot=NativeAccountSlot.open(history,crypto,code)
                code.fill('\u0000') // Do not retain the code while attachment/workers begin.
                return take(slot)
            } catch(error:Throwable) {
                try { slot?.close() } catch(cleanup:Throwable) {
                    if(cleanup!==error)error.addSuppressed(cleanup)
                }
                throw error
            } finally { code.fill('\u0000') }
        }

        /** Owns the supplied slot on success AND failure. The ordinary gate remains closed,
         * and refuses before runtime construction, network, writer minting or worker creation. */
        fun take(slot:NativeAccountSlot,net:NetPlugin):NativeDmTextAccountSession =
            takeOwned(slot,{ NativeDmRuntime.attach(slot,net) },{ NativeDmTextWorkerSession.takeConnected(it,net) }).withPush(slot)

        /** Explicit native SHADOW owner only. Requires an already enrolled namespace runtime;
         * never creates a slot/namespace, enrolls a device or changes the cutover policy. */
        internal fun takeFixture(slot:NativeAccountSlot,runtime:NativeDmRuntime):NativeDmTextAccountSession =
            takeOwned(slot,{ runtime },{ NativeDmTextWorkerSession.take(it) })

        /** SHADOW only, after a real socket authenticated the already restored exact identity.
         * Unlike the backend fixture, uses actual NetPlugin connection/hint ownership.
         */
        internal fun takeNetFixture(slot:NativeAccountSlot,net:NetPlugin):NativeDmTextAccountSession =
            takeOwned(slot,{ NativeDmRuntime.attachNamespaceNetFixture(slot,net) },
                { NativeDmTextWorkerSession.takeConnected(it,net) }).withPush(slot)
        /** An account connected to its server keeps its push route registered while it is open (NativePushLane.kt). */
        private fun NativeDmTextAccountSession.withPush(slot:NativeAccountSlot):NativeDmTextAccountSession {
            try { startPush(slot.history.fileContext()) }
            catch(error:Throwable) { try { close() } catch(cleanup:Throwable) { if(cleanup!==error)error.addSuppressed(cleanup) };throw error }
            return this
        }

        /** Fixed native creators only. Caller exclusively transfers this exact
         * captured Slot; ordinary/cutover/socket/storage gates remain unchanged. */
        internal fun takeCaptured(slot:NativeAccountSlot,net:NetPlugin,
            capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain,line:NativeDmLine?=null):NativeDmTextAccountSession {
            demand(slot.capturedBy(capture,drain),VaultError.INVALID) // Exact root issuer BEFORE ownership/compensation.
            return takeCapturedOwned(slot,capture,drain,
                {NativeDmRuntime.attachCaptured(slot,net,capture,drain,line)},
                {it.lockedTextReceiverObserved(capture,drain)},
                {NativeDmTextWorkerSession.takeConnectedCaptured(it,net,capture,drain)},
                {runtime->runtime.requireAccountOwner(slot)}).also { owner ->
                // The product path never started the push lane, so
                // no route was ever registered on the server - for Firebase or the phone's own channel. It starts here as the
                // older path's withPush does; a failure leaves the account open (notifications are not worth the session).
                try { owner.startPush(slot.history.fileContext()) }
                catch(error:Throwable) { android.util.Log.w("SKAM","push lane not started: "+error.javaClass.simpleName) }
            }
        }

        /** Fixed SHADOW native Net counterpart; SAME complete captured owning
         * factory and original receiver/six workers/lifecycle as production.
         * Only ordinary cutover is not claimed by this explicit qualification
         * route. Exact authenticated identity/namespace/Slot checks stay intact.
         * Never an App/JS factory, flag override or source retirement grant. */
        internal fun takeNetFixtureCaptured(slot:NativeAccountSlot,net:NetPlugin,
            capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain):NativeDmTextAccountSession {
            demand(slot.capturedBy(capture,drain),VaultError.INVALID)
            return takeCapturedOwned(slot,capture,drain,
                {NativeDmRuntime.attachNamespaceNetFixtureCaptured(slot,net,capture,drain)},
                {it.lockedTextReceiverObserved(capture,drain)},
                {NativeDmTextWorkerSession.takeConnectedCaptured(it,net,capture,drain)},
                {runtime->runtime.requireAccountOwner(slot)})
        }

        /** Private ports are fixed above in production; disposable metadata
         * probes use them without inferring Android/auth/store/SDK authority. */
        private fun takeCapturedOwned(slot:NativeAccountSlot,capture:NativeAccountEntryCloseCapture,
            drain:NativeAccountEntryScopeDrain,attach:()->NativeDmRuntime,
            receive:(NativeDmRuntime)->NativeDmLockedReceiver,
            start:(NativeDmRuntime)->NativeDmTextWorkerSession,
            validate:(NativeDmRuntime)->Unit):NativeDmTextAccountSession {
            demand(slot.capturedBy(capture,drain),VaultError.INVALID) // Fixed creator: exact root before exclusive handoff.
            return capture.producing {
                val ownerReceipt=capture.reserve()
                val held=createCapturedAccount(ownerReceipt) {CapturedAccount(ownerReceipt,slot,capture,drain)}
                var readsReceipt:NativeAccountEntryCloseCapture.Record?=null
                var runtime:NativeDmRuntime?=null;var writer:NativeDmLockedReceiver?=null
                var workers:NativeDmTextWorkerSession?=null;var owner:NativeDmTextAccountSession?=null
                fun compensate(failure:Throwable) {
                    held.nativeFailure(failure)
                    try {
                        if(owner!=null)owner!!.close() else held.close {
                            NativeAccountEntryCloseCapture.closeAll(listOf(
                                {val reads=readsReceipt
                                    if(reads!=null)reads.firstClose {closeAll(listOfNotNull(workers ?: runtime,
                                        if(held.acceptedSlot())slot else null))}
                                    else if(held.acceptedSlot())slot.close();Unit},
                                {writer?.close();Unit}))
                        }
                    } catch(cleanup:Throwable) {
                        held.nativeFailure(cleanup) // Preserve every identity even when an edge would cycle.
                        if(!nativeAccountFaultReaches(failure,cleanup) && !nativeAccountFaultReaches(cleanup,failure))
                            failure.addSuppressed(cleanup)
                    }
                }
                try {held.initialize()} catch(failure:Throwable) {compensate(failure);throw failure}
                var entered=false
                try {held.produce {
                    entered=true
                    try {
                        val reads=capture.reserve();readsReceipt=reads
                        val readProducer=drain.producer(reads,slot)
                        // THIS record retains the read closer's exact children. Each
                        // child keeps its separate owning/physical domain evidence.
                        readProducer.borrowed(slot);held.borrowed(slot)
                        val attached=attach()
                        demand(attached.capturedBy(capture,slot,drain),VaultError.INVALID)
                        runtime=attached // Exact creator/drain BEFORE local disposal authority.
                        readProducer.borrowed(attached);held.borrowed(attached)
                        validate(attached)
                        val receiver=receive(attached)
                        demand(receiver.observedBy(capture,attached),VaultError.INVALID)
                        writer=receiver;held.borrowed(receiver)
                        val lanes=start(attached)
                        demand(lanes.capturedBy(capture,attached,drain),VaultError.INVALID)
                        workers=lanes;readProducer.borrowed(lanes);held.borrowed(lanes)
                        validate(attached)
                        val result=NativeDmTextAccountSession(slot,attached,lanes,receiver,
                            ownerReceipt,reads,capture,drain,held)
                        owner=result // ONLY complete constructor grants its close-method authority.
                        held.complete(result)
                        result.describeNativeReads(capture,drain,slot)
                        result.lifecycle.start()
                        validate(attached)
                        result
                    } catch(failure:Throwable) {compensate(failure);throw failure}
                }} catch(failure:Throwable) {
                    if(!entered)compensate(failure) // Refused START still owns only the accepted exact Slot.
                    throw failure
                }
            }
        }
        /** Guard native holder allocation before any issuer/exclusive Slot transfer. */
        private fun createCapturedAccount(record:NativeAccountEntryCloseCapture.Record,
            create:()->CapturedAccount):CapturedAccount = try {create()}
        catch(original:Throwable) {
            try {record.firstClose {throw original}} catch(cleanup:Throwable) {
                if(cleanup!==original && original.suppressed.none {it===cleanup})original.addSuppressed(cleanup)
            }
            throw original
        }
        private fun nativeAccountFaultReaches(from:Throwable,target:Throwable):Boolean {
            val seen=java.util.IdentityHashMap<Throwable,Boolean>()
            fun visit(value:Throwable):Boolean {
                if(value===target)return true
                if(seen.put(value,true)!=null)return false
                return value.cause?.let(::visit)==true || value.suppressed.any(::visit)
            }
            return visit(from)
        }

        private fun takeOwned(slot:NativeAccountSlot,attach:()->NativeDmRuntime,
                              start:(NativeDmRuntime)->NativeDmTextWorkerSession):NativeDmTextAccountSession {
            var runtime:NativeDmRuntime?=null
            var writer:NativeDmLockedReceiver?=null
            var workers:NativeDmTextWorkerSession?=null
            var owner:NativeDmTextAccountSession?=null
            try {
                runtime=attach()
                runtime.requireAccountOwner(slot)
                writer=runtime.lockedTextReceiver()
                workers=start(runtime)
                runtime.requireAccountOwner(slot)
                owner=NativeDmTextAccountSession(slot,runtime,workers,writer)
                owner.lifecycle.start()
                runtime.requireAccountOwner(slot) // Revocation racing registration cannot return an OPEN owner.
                return owner
            } catch(error:Throwable) {
                try { if(owner!=null)owner.close() else closeAll(listOfNotNull(workers ?: runtime,slot,writer)) }
                catch(cleanup:Throwable) { if(cleanup!==error)error.addSuppressed(cleanup) }
                throw error
            }
        }
        private fun closeAll(resources:List<Closeable>) {
            var failure:Throwable?=null
            resources.forEach { resource ->
                try { resource.close() } catch(error:Throwable) {
                    val previous=failure
                    if(previous==null)failure=error else if(previous!==error)previous.addSuppressed(error)
                }
            }
            failure?.let { throw it }
        }
    }
}
