package com.skammessenger.history

import android.os.Looper
import com.skammessenger.CryptoPlugin
import com.skammessenger.NetPlugin
import com.skammessenger.NativeIdentitySession
import com.skammessenger.NativeDmConnection
import com.skammessenger.NativeDmLine
import com.skammessenger.NativePushHintV2
import com.skammessenger.ratchet.*
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** Native process facade for an EXPLICITLY opened slot. No provisioning, code UI, migration or JS bridge.
 * Identity lock/reload revokes this session's storage epoch without acquiring the history monitor.
 */
internal class NativeDmRuntime private constructor(
    private val history:NativeHistoryStore, private val session:HistorySession,
    /** Null only for the background intake: the account key stays under the
     * PIN, so whatever needs it (account-signed requests) refuses there. */
    private val crypto:CryptoPlugin?, private val identity:NativeIdentitySession?,
    transport:DmV2Transport, messages:DmV2MessageTransport,
    private val namespace:HistoryNamespace?=null,
    private val connection:NativeDmConnection?=null,
    private val nativeResources:CapturedResources?=null,
    /** The entry's stable line instead of one socket. A lost socket does not revoke
     * this runtime (local reads and queue admission keep working offline); the store epoch, identity and lock policy do. */
    private val line:NativeDmLine?=null,
):Closeable {
    private val closed=AtomicBoolean(false)
    private val resourcesClosed=AtomicBoolean(false)
    init {nativeResources?.bind(this)}
    internal fun capturedBy(capture:NativeAccountEntryCloseCapture):Boolean=
        nativeResources?.receipt?.belongsTo(capture)==true
    internal fun capturedBy(capture:NativeAccountEntryCloseCapture,creator:NativeAccountSlot,drain:NativeAccountEntryScopeDrain):Boolean=
        capturedBy(capture) && nativeResources?.createdBy(creator,drain)==true
    internal val accessRevoked:Boolean get()=closed.get()
    private val scope=session.account
    private val state=if(namespace==null)history.dmState(session,scope)else history.namespaceDmState(session,scope,namespace)
    private val subscription:Closeable
    private var connectionSubscription:Closeable?=null
    init {
        demand(if(identity==null)session.background && crypto==null else identity.account==scope.account && crypto!=null,VaultError.WRONG_SCOPE)
        subscription=if(identity==null)java.io.Closeable {} // The background session ends with its store session (a lock, an erase).
        else if(nativeResources==null)identity.onRevoked {revokeAccess()}
        else nativeResources.identity {retain->identity.onRevokedCaptured({nativeResources.callback {revokeAccess()}},retain)}
        try {
            // The line is held to this session's exact identity, account and origin; no
            // revocation subscription for it (a socket's revocation must not revoke access). One pin or the other, never both.
            line?.let {demand(connection==null && it.identity===identity && it.account==scope.account && it.origin==scope.server,VaultError.WRONG_SCOPE)}
            connection?.let {
                demand(it.identity===identity && it.account==scope.account && it.origin==scope.server,VaultError.WRONG_SCOPE)
                connectionSubscription=if(nativeResources==null)it.onRevoked {revokeAccess()}
                else nativeResources.connection {retain->it.onRevoked {nativeResources.callback {revokeAccess()}}.also(retain)}
            }
            checkAccess()
        } catch(e:Throwable) {
            try { close() } catch(cleanup:Throwable) { if(cleanup!==e)e.addSuppressed(cleanup) }
            throw e
        }
    }
    private fun checkAccess() {
        demand(!closed.get(),VaultError.LOCKED)
        if(identity==null)demand(session.background,VaultError.LOCKED)
        else {
            try { identity.requireCurrent() } catch(_:IllegalStateException) { throw VaultException(VaultError.LOCKED) }
            demand(crypto?.nativeIdentitySession()===identity,VaultError.LOCKED)
        }
        // With a line, only its end (lock, entry close) locks; a socket gone does not.
        if(line!=null)demand(!line.closed,VaultError.LOCKED)
        else try { connection?.requireCurrent() } catch(_:IllegalStateException) { throw VaultException(VaultError.LOCKED) }
        state.transaction { Unit } // The store also checks screen state, deadline, server, generation and epoch.
    }
    private fun <T> guarded(wipe:(T)->Unit={},action:()->T):T {
        val held=nativeResources
        return if(held==null)guardedOwned(wipe,action) else held.read {guardedOwned(wipe,action)}
    }
    private fun <T> guardedOwned(wipe:(T)->Unit={},action:()->T):T {
        check(Looper.myLooper()!=Looper.getMainLooper()) { "Native DM work must run off the UI thread" }
        checkAccess();val result=action()
        try { checkAccess();return result } catch(e:Throwable) { wipe(result);throw e }
    }
    private val enrollmentTransport=object:DmV2Transport {
        override fun publishDevice(certText:String,certSig:String,listText:String,listSig:String):Long=
            guarded { transport.publishDevice(certText,certSig,listText,listSig) }
        override fun publishPrekeys(device:String,epoch:Long,keys:List<PrekeyBatchItem>,fallback:PrekeyBatchItem?):PrekeyCounters=
            guarded { transport.publishPrekeys(device,epoch,keys,fallback) }
        override fun prekeyCount(device:String,epoch:Long):PrekeyCounters=guarded { transport.prekeyCount(device,epoch) }
        override fun ownDeviceList():OwnDeviceList?=guarded { transport.ownDeviceList() }
        override fun ownAuthorizationList():OwnDeviceList?=guarded { transport.ownAuthorizationList() }
    }
    private val messageTransport=object:DmV2MessageTransport {
        override fun bundle(account:String,device:String?):RawPeerBundle=guarded { messages.bundle(account,device) }
        override fun senderIdentity(device:String,epoch:Long,msgId:Long):RawSenderIdentity=guarded { messages.senderIdentity(device,epoch,msgId) }
        override fun send(device:String,epoch:Long,envelopeText:String,sig:String):SentReceipt=guarded { messages.send(device,epoch,envelopeText,sig) }
        override fun sendQuiet(device:String,epoch:Long,envelopeText:String,sig:String):SentReceipt=guarded { messages.sendQuiet(device,epoch,envelopeText,sig) }
        override fun sendWithPreview(device:String,epoch:Long,envelopeText:String,sig:String,preview:String):SentReceipt=
            guarded { messages.sendWithPreview(device,epoch,envelopeText,sig,preview) }
        override fun previewKeys(account:String):List<RawPreviewKey> = guarded { messages.previewKeys(account) }
        override fun previewKeysFor(accounts:List<String>):Map<String,List<RawPreviewKey>> = guarded { messages.previewKeysFor(accounts) }
        override fun fetch(device:String,epoch:Long,after:Long,limit:Int):List<IncomingEnvelope> =guarded { messages.fetch(device,epoch,after,limit) }
        // 2026-11-20 («открытый чат первым»): without this the interface's default answered the whole queue's head.
        override fun fetchFrom(device:String,epoch:Long,sender:String,limit:Int):List<IncomingEnvelope> =guarded { messages.fetchFrom(device,epoch,sender,limit) }
        override fun ack(device:String,epoch:Long,ackText:String,sig:String):Long=guarded { messages.ack(device,epoch,ackText,sig) }
        override fun queueSummary(device:String,epoch:Long):QueueSummary? = guarded { messages.queueSummary(device,epoch) }
        // 2026-11-20: without this the interface's default sent a page's acks one by one past NetDmV2Transport's batch.
        override fun ackBatch(device:String,epoch:Long,items:List<Pair<String,String>>):List<AckOutcome> =
            guarded { messages.ackBatch(device,epoch,items) }
    }
    /** The account key, for this account's device objects and its own group exits only ([DeviceIdentitySigningRequest]). */
    private val accountSigner=AppAccountSigner(scope.account,scope.server,{ crypto },identity)
    private val enrollment=DeviceEnrollment(state.enrollmentView(),state.engine(),accountSigner,enrollmentTransport,scope.server)
    private val groupReader=(transport as? GroupV2Requests)?.groupReads(scope.server)
    private val groupOutcomeReader=(transport as? GroupV2Requests)?.groupOutcomes(scope.server)
    private val groupWriter=(transport as? GroupV2Requests)?.groupWrites(scope.server)
    private val pushTransport=transport as? NativePushRouteTransport
    private val previewTransport=transport as? PushPreviewTransport
    private val contactTransport=transport as? DmContactDirectoryTransport
    private val mediaTransport=transport as? com.skammessenger.ratchet.DmMediaTokenTransport
    private val contactPermissionTransport=transport as? DmContactPermissionTransport
    private val recipientTransport=messages as? DmV2RecipientTransport
    private val deliveryTransport=messages as? DmV2DeliveryTransport
    private val registry=DeviceRegistry(state.registryView(),scope.server)
    private val flow=NativeDmMessageFlow(state,scope,messageTransport)
    data class DeviceStatus(val device:String,val epoch:Long,val stage:String)
    fun enroll():DeviceStatus=guarded {
        val record=noticingRevocation { enrollment.ensure() }
        try { DeviceStatus(record.deviceId,record.epoch,record.stage) } finally { record.deviceSigningSecret.fill(0) }
    }
    fun checkKeys()=guarded { noticingRevocation { enrollment.checkKeys() } }
    /** Points 39/25: a worker or a screen that learns this phone was removed by another device
     * of the account drops the phone's notification hold and names of this account at once, not only at the next open. */
    private fun <T> noticingRevocation(action:()->T):T {
        val known=revokedHere()
        return try { action() } catch(error:EnrollmentException) {
            if(error.code=="revoked") { try { history.forgetNotificationsOfRevoked(session) } catch(cleanup:Throwable) { error.addSuppressed(cleanup) }
                if(!known)DeviceRevokedSignal.noticed() }
            throw error
        }
    }
    /** Whether this phone's enrolment already says revoked (only a change to revoked is news for [DeviceRevokedSignal]). */
    private fun revokedHere():Boolean = runCatching { enrollment.record()?.let { r ->
        try { r.stage==DeviceEnrollment.STAGE_REVOKED } finally { r.deviceSigningSecret.fill(0) } } }.getOrNull() ?: false
    /** «Устройства»: this
     * account's phones as its own signed list names them, each certificate verified (DeviceEnrollment.ownDevices). */
    fun ownDevices():List<OwnDevice> = guarded { enrolled {
        val known=revokedHere()
        enrollment.ownDevices().also { list ->
            // The list itself may be how this phone learns it was removed (ownDevicesOf records it and answers the list).
            if(list.any { it.thisDevice && !it.active }) { try { history.forgetNotificationsOfRevoked(session) } catch(_:Throwable) { }
                if(!known && revokedHere())DeviceRevokedSignal.noticed() }
        }
    } }
    /** Another phone of this account removed: its own signed list, revision + 1, with that phone revoked; never this one. */
    fun revokeDevice(device:String) = guarded { enrolled { enrollment.revokeDevice(device) } }
    /** A list, enrollment or server refusal is UNAVAILABLE for the page - the screen says it failed - never a slot fault;
     * a lock meanwhile (the account signer refuses with a plain IllegalStateException then) stays LOCKED (review 2026-10-14). */
    private fun <T> enrolled(action:()->T):T = try { noticingRevocation(action) }
        catch(error:VaultException) { throw error }
        catch(_:EnrollmentException) { unavailable() }
        catch(_:DmV2Refusal) { unavailable() }
        catch(_:DmV2TransportFailure) { unavailable() }
        catch(_:IllegalStateException) { unavailable() }
    private fun unavailable():Nothing { checkAccess();throw VaultException(VaultError.UNAVAILABLE) }
    fun protocol(peer:String,support:DmPeerSupport):Int=guarded {
        DmProtocolPolicy.requirePeer(peer)
        if(namespace!=null && support==DmPeerSupport.LEGACY)throw DmProtocolException("v2_required")
        flow.protocol(peer,support)
    }
    fun requireLiveV1(peer:String)=guarded {
        DmProtocolPolicy.requirePeer(peer)
        if(namespace!=null)throw DmProtocolException("v2_required")
        flow.requireLiveV1(peer)
    }
    /** Complete signed routing snapshot only. No implicit enrollment, Olm key consumption, protocol
     * transition or history write. Network runs outside the vault monitor; late replies cannot commit
     * after identity/storage revocation. Pins live in this runtime's native namespace transaction. */
    fun discoverRecipients(peer:String):List<VerifiedPeerDevice> = guarded {
        DmProtocolPolicy.requirePeer(peer)
        val backend=recipientTransport ?: throw VaultException(VaultError.UNAVAILABLE)
        val raw=backend.recipientDevices(peer)
        checkAccess()
        state.transaction { DmV2Recipients.verifyIn(this,raw,peer,registry) }
    }
    /** Trusted-native single-device prototype. Canonical chat text uses atomic prepareFanout instead. */
    fun prepare(peer:String,device:String,payload:ByteArray,bundle:RawPeerBundle,envelopeId:String)=
        guarded { flow.prepare(peer,device,payload,bundle,envelopeId) }
    /** One-device preparation only; never loop this method to simulate atomic fanout. */
    fun prepareTo(peer:String,device:String,payload:ByteArray,envelopeId:String)=guarded {
        flow.prepareTo(peer,device,payload,envelopeId) { account ->
            guarded {
                val backend=recipientTransport ?: throw VaultException(VaultError.UNAVAILABLE)
                backend.recipientDevices(account)
            }
        }
    }
    /** One `group-member` control from this device to another device of this account ([tellOwnDevices]): no chat row, the
     * same bytes again on a retry under the same [envelopeId]. */
    fun prepareMemberTo(device:String,payload:ByteArray,envelopeId:String)=guarded {
        flow.prepareMemberTo(device,payload,envelopeId) { account ->
            guarded {
                val backend=recipientTransport ?: throw VaultException(VaultError.UNAVAILABLE)
                backend.recipientDevices(account)
            }
        }
    }
    /** All peer devices + own other devices; one native history/ratchet/manifest commit. Text only. */
    fun prepareFanout(content:DmChatText):DmFanoutManifest=guarded {
        flow.prepareFanout(content) { account -> guarded { recipientsFor(account,content.to) } }
    }
    /** Inner format 1 or 2 at revision 0 (text with an optional reply/forward, or a reaction); same fanout. */
    fun prepareFanoutMessage(content:DmChatMessage):DmFanoutManifest=guarded {
        flow.prepareFanoutMessage(content) { account -> guarded { recipientsFor(account,content.to) } }
    }
    /** The server's device list of [account]; when the server cannot be reached and [peer] is nearby over the direct link
     * (links without the internet), the list as pinned on this phone. */
    private fun recipientsFor(account:String,peer:String):RawRecipientDevices {
        val backend=recipientTransport ?: throw VaultException(VaultError.UNAVAILABLE)
        return try { backend.recipientDevices(account) } catch(e:DmV2TransportFailure) {
            // The gateway (phones 2026-11-27): with a contact met to carry it, a message to one far away is made too.
            if(!com.skammessenger.link.LinkCourier.reachable(peer) && !com.skammessenger.link.LinkCourier.relayNow())throw e
            flow.cachedRecipients(account) ?: throw e
        }
    }
    /** Links without the internet (stage 1 step 4): an attachment handed over the direct link before the server took it, to upload
     * once the server is back; the oldest goes when there are [NativeLinkUploads.MAX]. */
    fun addLinkUpload(id:String,kind:String) = guarded { state.transaction {
        val list=linkUploads().filter { it.first!=id }.toMutableList();list.add(id to kind)
        putLinkUploads(list.takeLast(NativeLinkUploads.MAX)) } }
    fun linkUploads():List<Pair<String,String>> = guarded { state.transaction { linkUploads() } }
    fun linkPermit(peer:String):Int? = guarded { state.transaction { linkPermit(peer) } }
    /** «Только интернет» for [peer]: this device's pair key halves with its devices go, so it is not recognised nearby any more
     * (a direct way chosen again makes a new pair). */
    fun forgetLink(peer:String) = guarded { state.transaction { forgetLinkHalves(peer) } }
    /** The way chosen for [peer] (vault code: 0 none, 2 Bluetooth, 3 Wi-Fi, 4 «Авто»); choosing one answers its invitation. A
     * direct way newly chosen makes this phone's halves for that contact untold: the next [tellLinks] sends them again with
     * that way (a pair from before the contact was asked, or another way, is a proposal the other side has not seen). */
    fun putLinkMode(peer:String,code:Long) = guarded { state.transaction {
        val before=linkMode(peer)
        if(before!=code)putLinkMode(peer,code,System.currentTimeMillis());if(code in 2L..4L || code==0L)putLinkInvite(peer,null)
        if(code in 2L..4L && before!=code) {
            val list=linkHalves(peer)
            val fresh=if(list.any { it.toldAt>0 })list.map { LinkHalves(it.device,it.mine.copyOf(),it.theirs?.copyOf(),0L) } else emptyList()
            try { if(fresh.isNotEmpty())putLinkHalves(peer,fresh) } finally { list.forEach { it.wipe() };fresh.forEach { it.wipe() } }
        }
    } }
    fun linkModes(peers:Collection<String>):Map<String,Long> = guarded { state.transaction { peers.distinct().take(2000).associateWith { linkMode(it) } } }
    /** The accounts with a way chosen (NativeLinkModes.chosen); null until the list was made ([makeLinkChosen]). */
    fun linkChosen():List<String>? = guarded { state.transaction { linkChosen() } }
    /** The list made once from [candidates]' ways, in one transaction (kept by every way's change after that); a list made
     * meanwhile is taken as it is. */
    fun makeLinkChosen(candidates:Collection<String>):List<String> = guarded { state.transaction {
        linkChosen() ?: candidates.distinct().take(2000).filter { linkMode(it)!=0L }.also { makeLinkChosen(it) } } }
    /** [peer]'s invitation: its proposed way, when this phone's person has chosen none - or chose «Только …» the other medium
     * (then the two phones would never meet directly). */
    fun linkInvite(peer:String):Long? = guarded { state.transaction { val m=linkMode(peer)
        linkInvite(peer)?.takeIf { i -> linkWaysDiffer(m,i) } } }
    /** [peer]'s proposal declined: it is not offered again until the contact proposes anew. */
    fun dropLinkInvite(peer:String) = guarded { state.transaction { if(linkInvite(peer)!=null)putLinkInvite(peer,null) } }
    /** This phone's own line of a call it was called on - a call row from the caller, kept here only (no
     * envelope, receipt or acknowledgement; never sent). */
    fun keepCallTrace(content:DmChatMessage) = guarded {
        demand(content.body is DmChatBody.Call && content.to==scope.account && content.from!=scope.account && content.revision==0L,VaultError.INVALID)
        state.transaction { recordChatMessage(content) }
    }
    fun putLinkPermit(peer:String,bits:Int) = guarded { state.transaction { if(linkPermit(peer)!=bits)putLinkPermit(peer,bits,System.currentTimeMillis()) } }
    fun dropLinkUpload(id:String) = guarded { state.transaction { val list=linkUploads();if(list.any { it.first==id })putLinkUploads(list.filter { it.first!=id }) } }
    /** The queued copies the other phone kept over the direct link, settled without the server (links without the internet). */
    fun settleLinked():Int = guarded { flow.settleLinked() }
    fun debugHead():String = guarded { flow.debugHead() }
    /** The copies of fanout [key] for contacts' devices nearby, over the direct link (links without the internet). */
    fun offerLinked(key:String):Int = guarded { flow.offerLinked(key,relay=com.skammessenger.link.LinkCourier.relayNow()) }
    /** The gateway (phones 2026-11-27): every queued fanout's copies for devices not met, for the contacts met to carry. */
    fun offerRelayed():Int = guarded {
        var sent=0
        for(e in flow.pendingFanouts().take(64))sent+=runCatching { flow.offerLinked(e.logicalId,relay=true) }.getOrDefault(0)
        sent
    }
    /** Every queued fanout's copies for [account]'s devices nearby (it has just come into range). */
    fun offerLinkedTo(account:String):Int = guarded {
        var sent=0
        for(e in flow.pendingFanouts().take(64))sent+=runCatching { flow.offerLinked(e.logicalId,account) }.getOrDefault(0)
        sent
    }
    /** The record of a gift to [peer]: only to an address the newest card [peer] gave this phone
     * names for that currency (an ethereum address in lower case), queued like any message. */
    fun prepareGift(peer:String,gift:DmChatBody.Gift,logicalId:String,createdAt:Long):DmFanoutManifest = guarded {
        demand(peer!=scope.account,VaultError.INVALID)
        // The same transfer again (a lost reply, a retry after a later step failed): its record as first kept, whatever time
        // this request names — never a second record, never a conflict with the first.
        val kept=state.transaction { chatBody(peer,scope.account,logicalId,0) }?.let { raw ->
            try { DmChatContent.parseMessage(raw) } catch(_:DmChatContentException) { throw VaultException(VaultError.CORRUPT) } finally { raw.fill(0) }
        }
        if(kept!=null) {
            demand(kept.body==gift,VaultError.CONFLICT)
            return@guarded prepareFanoutMessage(kept)
        }
        val profile=state.transaction { peerProfile(peer)?.gift } ?: throw VaultException(VaultError.INVALID)
        val given=GiftProfiles.addresses(profile.payload,peer)?.get(gift.asset) ?: throw VaultException(VaultError.INVALID)
        demand((if(GiftProfiles.ASSETS[gift.asset]=="ethereum")given.lowercase() else given)==gift.address,VaultError.INVALID)
        prepareFanoutMessage(DmChatMessage(scope.server,scope.account,peer,logicalId,0,createdAt,gift))
    }
    fun sendFanout(logicalId:String):List<NativeDmMessageFlow.FanoutSent> = guarded { flow.sendFanout(logicalId) }
    fun submitFanout(logicalId:String,maxTargets:Int=25):NativeDmMessageFlow.FanoutSubmission =
        guarded { flow.submitFanout(logicalId,maxTargets) }
    fun pendingFanouts():List<DmSendEntry> = guarded { flow.pendingFanouts() }
    fun pendingDeliveryFanouts()=guarded { flow.pendingDeliveryFanouts() }
    fun deliveryStates(peer:String,logicalIds:List<String>)=guarded { flow.deliveryStates(peer,logicalIds) }
    fun pendingDeliveryTargets(logicalId:String)=guarded { flow.pendingDeliveryTargets(logicalId) }
    fun deliveryAck(logicalId:String,index:Int)=guarded { flow.deliveryAck(logicalId,index) }
    fun deliveryRecoveryStop(logicalId:String,index:Int)=guarded { flow.deliveryRecoveryStop(logicalId,index) }
    fun settleDeliveryRecovery(logicalId:String,index:Int)=guarded { flow.settleDeliveryRecovery(logicalId,index) }
    fun deliveryAgeMs(logicalId:String,index:Int)=guarded { flow.deliveryAgeMs(logicalId,index) }
    fun refreshDeliveryAck(logicalId:String,index:Int,current:()->Boolean={true})=guarded {
        val probe=NativeDmMessageFlow.DeliverySourceProbe(
            list={ enrollmentTransport.ownAuthorizationList() },
            active={ device,epoch -> enrollmentTransport.prekeyCount(device,epoch);Unit },current=current)
        flow.refreshDeliveryAck(logicalId,index,probe) { device,epoch,msgId -> guarded {
            val backend=deliveryTransport ?: throw VaultException(VaultError.UNAVAILABLE)
            backend.storageAck(device,epoch,msgId)
        } }
    }

    fun sendPrepared(envelopeId:String):SentReceipt=guarded { flow.sendPrepared(envelopeId) }
    /** Canonical chat receive/ACK; the ordinary bridge must use only this route after cutover. */
    fun receiveText(raw:IncomingEnvelope):NativeDmMessageFlow.ReceivedText=guarded({ it.wipe() }) { flow.receiveText(raw) }
    /** A run of envelopes in one commit (NativeDmMessageFlow.receiveTexts); null: one by one. */
    fun receiveTexts(raws:List<IncomingEnvelope>):List<Result<NativeDmMessageFlow.ReceivedText>>? =
        guarded({ list -> list?.forEach { it.getOrNull()?.wipe() } }) { flow.receiveTexts(raws) }
    /** A chat envelope over the direct link from [account]'s device [device] (links without the internet, stage 1 step 3). */
    fun receiveLinked(account:String,device:String,envelopeText:String,sig:String):NativeDmMessageFlow.ReceivedText=
        guarded({ it.wipe() }) { flow.receiveLinked(account,device,envelopeText,sig) }
    /** Offline stage 2b: a group envelope over the direct link (NativeDmMessageFlow.receiveLinkedGroup):
     * its envelope id, and whether a message was kept now. */
    fun receiveLinkedGroup(account:String,device:String,envelopeText:String,sig:String):Pair<String,Boolean> = guarded {
        val got=flow.receiveLinkedGroup(account,device,envelopeText,sig)
        // Phones 2026-11-26: why a copy over the link was left for the server's (a reason word only, nothing of the envelope).
        if(got.ack==null)throw IllegalStateException("group over the link waits: "+got.waiting)
        got.ack.envelopeId to (got.route!=null)
    }
    fun lockedTextReceiver():NativeDmLockedReceiver=guarded({ it.close() }) {
        val n=namespace ?: throw VaultException(VaultError.UNAVAILABLE)
        val target=flow.inboxTarget()
        NativeDmLockedReceiver(history,history.receiveDmPermit(session,scope,n),n.id,target.first,target.second)
    }
    /** Exact native receiver/writer producer. Capture owns failure-local cleanup
     * before the permit acquisition; no ordinary route/factory is switched here. */
    internal fun lockedTextReceiverObserved(capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain):NativeDmLockedReceiver =capture.producing {
        val receipt=capture.reserve()
        var acquired:InboxPermit?=null;var receiver:NativeDmLockedReceiver?=null
        try {
            val producer=drain.producer(receipt,this)
            producer.borrowed(this);producer.borrowed(history)
            check(Looper.myLooper()!=Looper.getMainLooper()) { "Native DM work must run off the UI thread" }
            checkAccess()
            val n=namespace ?: throw VaultException(VaultError.UNAVAILABLE)
            val target=flow.inboxTarget()
            val permit=history.receiveDmPermit(session,scope,n)
            demand(permit.owner===history,VaultError.INVALID) // Foreign capability gives no disposal authority.
            acquired=permit;receipt.retain(permit)
            val result=NativeDmLockedReceiver(history,permit,n.id,target.first,target.second,receipt,this)
            receiver=result;receipt.retain(result)
            result.describeNative(capture,drain,this)
            checkAccess()
            result
        } catch(error:Throwable) {
            try {
                val result=receiver
                if(result!=null)result.close()
                else receipt.firstClose {acquired?.let(history::revokeReceivePermit)}
            } catch(cleanup:Throwable) {
                if(cleanup!==error && error.suppressed.none {it===cleanup})error.addSuppressed(cleanup)
            }
            throw error
        }
    }

    fun queuedLockedTexts():Int=guarded {
        history.dmInboxQueued(session,scope,namespace ?: throw VaultException(VaultError.UNAVAILABLE))
    }
    /** Does not send ACKs. Each success is the existing canonical receive FULL, including inbox removal.
     * Ciphertext/parser/signature rejections cannot create receipts. Infrastructure failures stay queued.
     */
    fun drainLockedTexts(limit:Int=16):List<NativeDmMessageFlow.ReceivedText> = guarded({ rows -> rows.forEach { it.wipe() } }) {
        val n=namespace ?: throw VaultException(VaultError.UNAVAILABLE)
        val target=flow.inboxTarget()
        val items=history.dmInboxPage(session,scope,n,target.first,target.second,limit)
        val output=ArrayList<NativeDmMessageFlow.ReceivedText>()
        try {
            for(item in items) {
                checkAccess()
                try { output.add(flow.receiveInboxText(item)) }
                catch(_:DmInboxMessageRejected) {
                    checkAccess();history.rejectDmInbox(session,scope,n,item)
                } catch(_:DmChatContentException) {
                    checkAccess();history.rejectDmInbox(session,scope,n,item)
                }
            }
            output
        } catch(e:Throwable) { output.forEach { it.wipe() };throw e }
        finally { items.forEach { it.close() } }
    }
    fun acknowledgeText(key:String):Long=guarded { flow.acknowledgeText(key) }
    /** What still waits on the server for this device, per direct
     * chat's sender and per group - minus what this phone keeps already and has not acknowledged yet (it is counted locally),
     * so a message is never counted twice. Null where the server cannot say. */
    fun queueSummary(quick:Boolean=false):QueueSummary? = guarded {
        // [quick]: no store read at all (the device as read before, nothing subtracted) - for the list's count while the
        // intake holds the store (S23 2026-11-20: a list pass waited 16 s behind it).
        val (device,epoch)=inboxSeen ?: flow.inboxTarget().also { inboxSeen=it }
        // A full ask right after a quick one (the list's thread asks both) takes the server's answer it just brought.
        val raw=rawSeen?.takeIf { !quick && android.os.SystemClock.elapsedRealtime()-it.first<2_000L }?.second
            ?: (messageTransport.queueSummary(device,epoch) ?: return@guarded null).also { rawSeen=android.os.SystemClock.elapsedRealtime() to it }
        if(quick)return@guarded raw
        val kept=HashMap<String,Int>()
        for(e in flow.pendingTextAcks()) e.receiptKey.split(':').takeIf { it.size>=2 && it[0]=="dm" }?.let { kept[it[1]]=(kept[it[1]] ?: 0)+1 }
        val senders=raw.senders.mapValues { (account,q) -> QueuedCount(maxOf(0,q.count-(kept[account] ?: 0)),q.last) }.filterValues { it.count>0 }
        QueueSummary(senders,raw.names,raw.groups)
    }
    /** The server's last summary for [queueSummary] and when it came. */
    @Volatile private var rawSeen:Pair<Long,QueueSummary>?=null
    /** This account's receiving device as [queueSummary] last read it. */
    @Volatile private var inboxSeen:Pair<String,Long>?=null
    /** A page of text acks in one request (NativeDmMessageFlow.acknowledgeTexts). */
    fun acknowledgeTexts(keys:List<String>):List<Result<Long>> = guarded { flow.acknowledgeTexts(keys) }
    fun pendingTextAcks():List<DmAckEntry> = guarded { flow.pendingTextAcks() }
    /** Acks held for a commit recorded now (NativeDmMessageFlow.recordHeldAcks, the intake pass's end). */
    fun recordHeldAcks():Unit = guarded { flow.recordHeldAcks() }
    /** This phone's receiving device and epoch (the background intake line signs in for exactly these). */
    fun intakeTarget():Pair<String,Long> = guarded { flow.inboxTarget() }
    fun fetchTextPage(limit:Int=25,after:Long=0):List<IncomingEnvelope> = guarded { flow.fetchTextPage(limit,after) }
    fun fetchTextPageFrom(sender:String,limit:Int):List<IncomingEnvelope> = guarded { flow.fetchTextPageFrom(sender,limit) }
    fun receiveGroupControl(raw:IncomingEnvelope):NativeDmMessageFlow.ReceivedControl=guarded { flow.receiveGroupControl(raw) }
    fun receive(raw:IncomingEnvelope):NativeDmMessageFlow.Received=guarded({ it.wipe() }) { flow.receive(raw) }
    fun acknowledge(receiptKey:String):Long=guarded { flow.acknowledge(receiptKey) }
    fun page(chat:String,afterSequence:Long=0,limit:Int=50):HistoryPage=
        guarded({ p -> p.messages.forEach { it.wipe() } }) {
            if(namespace==null)history.queryPage(session,scope,chat,afterSequence,limit)
            else history.queryNamespacePage(session,scope,namespace,chat,afterSequence,limit)
        }
    /** The last [limit] rows of a chat (chat list preview and unread count). */
    fun tail(chat:String,limit:Int):HistoryPage=
        guarded({ p -> p.messages.forEach { it.wipe() } }) {
            if(namespace==null)history.queryTail(session,scope,chat,limit)
            else history.queryNamespaceTail(session,scope,namespace,chat,limit)
        }
    /** The last [limit] rows of up to 16 chats in one store admission (chat list lines). */
    fun tails(chats:List<String>,limit:Int):List<HistoryPage> =
        guarded({ pages -> pages.forEach { p -> p.messages.forEach { it.wipe() } } }) {
            if(namespace==null)history.queryTails(session,scope,chats,limit)
            else history.queryNamespaceTails(session,scope,namespace,chats,limit)
        }
    /** This device's per-chat marks, kept beside the messages they describe (the namespace when there is one). */
    fun chatMarks(mark:NativeHistoryStore.ChatMark,peers:List<String>)=guarded {
        if(namespace==null)history.chatMarks(session,scope,mark,peers)
        else history.namespaceChatMarks(session,scope,namespace,mark,peers)
    }
    fun callMarks(limit:Int)=guarded {
        if(namespace==null)history.callMarks(session,scope,limit)
        else history.namespaceCallMarks(session,scope,namespace,limit)
    }
    fun setChatMark(mark:NativeHistoryStore.ChatMark,peer:String,at:Long)=guarded {
        if(namespace==null)history.setChatMark(session,scope,mark,peer,at)
        else history.setNamespaceChatMark(session,scope,namespace,mark,peer,at)
        // What is seen or cleared moves the chat's unread count and newest message - its kept
        // list line is folded again (the mark has its own transaction, so the line is told right after it).
        // The mark is kept already: a failure here leaves the line as it was and is not the mark's failure.
        if(mark==NativeHistoryStore.ChatMark.SEEN || mark==NativeHistoryStore.ChatMark.CLEARED)runCatching { state.transaction { staleChatLine("dm:$peer") } }
    }
    /** The chat list's heads of [peers] only. */
    fun chatHeads(peers:List<String>):List<HistoryChat> =guarded {
        if(namespace==null)history.queryChatHeads(session,scope,peers)
        else history.queryNamespaceChatHeads(session,scope,namespace,peers)
    }
    fun groupHeads(groups:List<Long>):List<HistoryGroupChat> =guarded {
        if(namespace==null)history.queryGroupHeads(session,scope,groups)
        else history.queryNamespaceGroupHeads(session,scope,namespace,groups)
    }
    fun chats(afterRecordId:String?=null,limit:Int=50):HistoryChatPage=guarded {
        if(namespace==null)history.queryChatDirectory(session,scope,afterRecordId,limit)
        else history.queryNamespaceChatDirectory(session,scope,namespace,afterRecordId,limit)
    }
    /** The group list: one entry per group with history, its count of new messages and the time of the latest. */
    fun groupChats(afterRecordId:String?=null,limit:Int=50):HistoryGroupChatPage=guarded {
        if(namespace==null)history.queryGroupDirectory(session,scope,afterRecordId,limit)
        else history.queryNamespaceGroupDirectory(session,scope,namespace,afterRecordId,limit)
    }
    /** RAW read only. Captured account/origin/connection + opened-slot guards, no roster authority,
     * device enrollment, history write, ACK, key sharing or ratchet mutation implied by these shapes. */
    fun rawGroupRoster(group:Long,pin:GroupRosterPin?=null,afterRevision:Long=0):UntrustedGroupRosterPage=guarded {
        (groupReader?:throw VaultException(VaultError.UNAVAILABLE)).roster(group,pin,afterRevision)
    }
    /** Accepts the group's signed roster chain up to the server's head ([GroupRosterChain]): each page is read outside the vault
     * transaction and accepted in one. Reading starts at the pinned head's own revision, so the last page always holds the head
     * and brings the current membership contexts. [root]: the genesis of this account's own creation or of an invitation it
     * accepted ([invitations]), never a server reply. Refusals ([GroupRosterRefused], [GroupV2ReadFailure]) pin nothing new. */
    fun acceptGroupRoster(group:Long,root:GroupRosterRoot,invitations:List<InviteControl> = emptyList()):AcceptedRosterHead=guarded {
        val reader=groupReader ?: throw VaultException(VaultError.UNAVAILABLE)
        var head=state.transaction { rosterHead(group) }
        var after=maxOf(0L,(head?.revision ?: 0L)-1)
        while(true) {
            val pin=head?.let { GroupRosterPin(it.revision,it.digest) }
            val page=try { reader.roster(group,pin,after) } catch(e:Exception) { noteMembershipEnded(group,e);throw e }
            checkAccess()
            // The server's events behind new account deletions, read before the transaction (hints from the unchecked parse;
            // the chain binds each to its signer-checked proof).
            val events=page.revisions.filter { it.revision>(head?.revision ?: 0L) && it.roster.op.kind=="deletion" }
                .flatMap { it.roster.op.proofs.mapNotNull { p -> p.eventId } }.distinct().associateWith { reader.deletionEvent(group,it) }
            checkAccess()
            val accepted=state.transaction {
                val pinned=GroupRosterChain.accept(this,scope.server,page,root,scope.account,invitations,events)
                // At the server's head: whether it closed the group without a signed revision (its owner's account was deleted).
                // Display only, and the server's word each time: an open state takes the mark away again.
                if(page.reachedHead) {
                    val closedAt=page.state.closedAt
                    if(closedAt!=null && !pinned.closed) { if(groupClosed(group)!=closedAt)putGroupClosed(group,closedAt) }
                    else if(groupClosed(group)!=null)putGroupClosed(group,null)
                }
                pinned
            }
            head=accepted
            if(page.reachedHead || page.revisions.isEmpty())break
            after=page.nextAfterRevision ?: throw VaultException(VaultError.CORRUPT)
        }
        // The server lets this account read the chain again (it joined anew): the group is no longer shown as left.
        state.transaction { if(groupEnded(group)!=null)putGroupEnded(group,null) }
        head!!
    }
    /** A server answer that this account no longer reads or writes [group] ("Not a member") marks the group as left when this
     * device still pins it with this account in it: display only (the chain stays; another member's word would be needed to
     * know more), so the app stops offering to write there. */
    private fun noteMembershipEnded(group:Long,e:Exception) {
        val refusal=when(e) { is GroupV2ReadRefused->e.error;is GroupV2WriteRefused->e.error;is DmV2Refusal->e.message;else->null }
        if(refusal!="Not a member")return
        state.transaction {
            if(rosterHead(group)?.members?.contains(scope.account)==true && groupEnded(group)==null)putGroupEnded(group,System.currentTimeMillis())
        }
    }
    /**
     * This account's answer to an invitation card in its chat with [peer] ([logicalId] as the page lists it, `peer:envelopeId`;
     * GROUP-V2-SERVER-DESIGN §9.1). The card's exact control is read back from history and checked again (this server, this
     * account, sent by [peer]); the server records the acceptance; the control is kept with the server's receipt for the
     * chain acceptance after the inviter's `add` - a cleared chat keeps it. A kept acceptance still inside its window is
     * answered without the network.
     */
    fun acceptGroupInvitation(peer:String,logicalId:String,expected:Pair<Long,String>?=null):DmGroupInvitation=guarded {
        val writer=groupWriter ?: throw VaultException(VaultError.UNAVAILABLE)
        DmProtocolPolicy.requirePeer(peer)
        demand(logicalId.startsWith("$peer:"),VaultError.INVALID)
        val invite=state.transaction {
            val body=chatBody(peer,peer,logicalId.removePrefix("$peer:"),0) ?: throw VaultException(VaultError.UNAVAILABLE)
            try {
                val control=DmChatContent.invitationControl(body) ?: throw VaultException(VaultError.INVALID)
                try { GroupRosterV2Wire.parseInviteControl(control) }
                catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) } finally { control.fill(0) }
            } finally { body.fill(0) }
        }
        demand(invite.server==scope.server && invite.toAccount==scope.account && invite.from.account==peer,VaultError.CORRUPT)
        // An automatic acceptance names what it decided on (review 2026-10-21): another stored copy under the same id never
        // joins a group the decision was not about.
        expected?.let { (g,id) -> demand(invite.group==g && invite.invitationId==id,VaultError.INVALID) }
        val kept=state.transaction { groupInvitation(invite.group,invite.invitationId) }
        if(kept!=null && kept.expiresAt>System.currentTimeMillis())return@guarded kept
        val accepted=try {
            val receipt=writer.acceptInvite(invite.group,invite.genesis,peer,invite.invitationId)
            DmGroupInvitation(String(invite.bytes,Charsets.UTF_8),receipt.acceptedAt,receipt.expiresAt)
        } catch(e:GroupV2WriteRefused) {
            // Another phone of this account accepted the card and the owner added the account already: this phone keeps
            // the same card, checked above, and joins with it. The owner's signed add naming this invitation is still the
            // proof (GroupRosterChain), and the server lets this account read the chain now; nothing else is granted.
            if(e.error!="Already a member")throw e
            val at=System.currentTimeMillis()
            DmGroupInvitation(String(invite.bytes,Charsets.UTF_8),at,at+GROUP_FOLLOW_MS)
        }
        checkAccess()
        state.transaction {
            putGroupInvitation(invite.group,invite.invitationId,accepted)
            // The join waits for the owner's add; the group lane tries it until the acceptance expires.
            val work=groupMembershipWork()
            if(work.joins.none { it.group==invite.group && it.invitationId==invite.invitationId })
                putGroupMembershipWork(work.copy(joins=work.joins+DmPendingJoin(invite.group,invite.invitationId,accepted.expiresAt)))
        }
        accepted
    }
    /**
     * Creates a group owned by this account alone (GROUP-V2-SERVER-DESIGN §9.4) and pins its chain. [requestId] makes it
     * idempotent: the reservation is the server's per request, and the exact signed genesis is kept in the vault BEFORE it is
     * submitted, so a retry after a lost reply submits the same bytes and gets the server's repeat receipt.
     */
    fun createGroup(requestId:String,name:String?=null):AcceptedRosterHead=guarded {
        val writer=groupWriter ?: throw VaultException(VaultError.UNAVAILABLE)
        val source=flow.inboxTarget()
        val creation=state.transaction { groupCreation(requestId) } ?: run {
            val group=writer.reserve(requestId).group
            checkAccess()
            // The name document is kept with the genesis that names its digest, so a retry submits the same bytes.
            val document=name?.let { GroupRosterV2Wire.groupInfo(scope.server,group,it,null,DmV2Wire.base64Url(ByteArray(16).also { b -> java.security.SecureRandom().nextBytes(b) })) }
            val genesis=GroupRosterV2Wire.roster(scope.server,group,1,null,SenderDevice(scope.account,source.first,source.second),
                RosterOp("create",emptyList(),emptyList()),scope.account,listOf(scope.account),DeviceIdentityBuilder.time(System.currentTimeMillis()),
                info=document?.let(DeviceIdentity::sha256Hex))
            val made=DmGroupCreation(group,String(genesis,Charsets.UTF_8),enrollment.deviceSign(GroupRosterV2Wire.ROSTER_DOMAIN,genesis))
            state.transaction { document?.let { putGroupInfo(group,it) };putGroupCreation(requestId,made);groupCreation(requestId)!! }
        }
        val genesis=GroupRosterV2Wire.parseRoster(creation.roster.toByteArray(Charsets.UTF_8))
        demand(genesis.from.account==scope.account && genesis.from.device==source.first && genesis.from.epoch==source.second,VaultError.STALE)
        writer.submitRoster(source.first,source.second,creation.roster,creation.sig,0)
        checkAccess()
        acceptGroupRoster(creation.group,GroupRosterRoot(genesis.sha256,scope.account))
    }
    /**
     * Sends this owner's invitation to every device [invitee] has now (GROUP-V2-SERVER-DESIGN §9.1; only the current owner
     * invites, §12). The control - from this device, under the group's genesis - is made once per (group, invitee) until an
     * add uses it, and kept before sending; each device gets it on the ordinary DM route under an envelope id derived from
     * the invitation and the device, so a retry sends the same bytes and the server answers with its first receipt. No chat
     * row on this side.
     */
    fun inviteToGroup(group:Long,invitee:String):DmGroupSentInvite=guarded {
        DmProtocolPolicy.requirePeer(invitee)
        val backend=recipientTransport ?: throw VaultException(VaultError.UNAVAILABLE)
        val source=flow.inboxTarget()
        val head=state.transaction { rosterHead(group) } ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(head.owner==scope.account && !head.closed,VaultError.UNAVAILABLE)
        demand(invitee!=scope.account && invitee !in head.members,VaultError.INVALID)
        val sent=state.transaction { groupSentInvite(group,invitee) } ?: run {
            val control=GroupRosterV2Wire.inviteControl(scope.server,group,head.root.digest,SenderDevice(scope.account,source.first,source.second),
                invitee,DmV2Wire.base64Url(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }),
                DeviceIdentityBuilder.time(System.currentTimeMillis()))
            state.transaction { putGroupSentInvite(group,invitee,DmGroupSentInvite(String(control,Charsets.UTF_8)));groupSentInvite(group,invitee)!! }
        }
        val invitationId=sent.invite().let { invite -> try { invite.invitationId } finally { invite.bytes.fill(0) } }
        val payload=sent.control.toByteArray(Charsets.UTF_8)
        try {
            for(device in discoverRecipients(invitee)) {
                val envelopeId=invitationEnvelopeId(invitationId,device.device)
                flow.prepareInvitationTo(invitee,device.device,payload,envelopeId) { account -> guarded { backend.recipientDevices(account) } }
                checkAccess()
                flow.sendPrepared(envelopeId)
                checkAccess()
            }
        } finally { payload.fill(0) }
        // The add waits for the invitee's acceptance; the group lane makes it when the server lists one. A step left from an
        // earlier invitation of the same account (used up by an add the lane has not seen yet) gives way to this one.
        state.transaction {
            val work=groupMembershipWork()
            val earlier=work.adds.filter { it.group==group && it.invitee==invitee }
            if(earlier.none { it.invitationId==invitationId })
                putGroupMembershipWork(work.copy(adds=work.adds-earlier.toSet()+DmPendingAdd(group,invitee,invitationId,System.currentTimeMillis())))
        }
        sent
    }
    /** Invite links phase 2: this device's approval of one join request, as an administrator of [group]'s
     * pinned head - only this one statement shape is ever signed here (chats.GroupLinkFormat.approvalBytes), never other bytes.
     * → {statement, sig, device, epoch}; the owner's phone checks it against this device's signed list and its own roster. */
    fun signJoinApproval(group:Long,account:String,requestId:String,issued:String):org.json.JSONObject=guarded {
        DmProtocolPolicy.requirePeer(account)
        val head=state.transaction { rosterHead(group) } ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(!head.closed && scope.account in head.admins && account !in head.members,VaultError.UNAVAILABLE)
        val source=flow.inboxTarget()
        val bytes=try { com.skammessenger.chats.GroupLinkFormat.approvalBytes(scope.server,group,account,requestId,scope.account,source.first,source.second,issued) }
            catch(_:IllegalArgumentException) { throw VaultException(VaultError.INVALID) }
        val sig=enrollment.deviceSign(com.skammessenger.chats.GroupLinkFormat.APPROVAL_DOMAIN,bytes)
        org.json.JSONObject().put("statement",String(bytes,Charsets.UTF_8)).put("sig",sig).put("device",source.first).put("epoch",source.second)
    }
    /** Phase 2 review (2026-10-21): whether an administrator's device evidence of [listRevision] may stand on this phone - the
     * device never burned here, and the list not older than the one this phone pinned for [account] (nor naming the device
     * revoked there): a server serving an old list cannot revive a revoked admin device. */
    fun deviceEvidenceCurrent(account:String,device:String,epoch:Long,listRevision:Long):Boolean=guarded {
        DmProtocolPolicy.requirePeer(account)
        state.transaction {
            if(isBurned(account,device,epoch))return@transaction false
            val pinned=pinnedList(account)?.list ?: return@transaction true
            if(listRevision<pinned.revision)return@transaction false
            pinned.devices.firstOrNull { it.device==device }?.let { it.status=="active" || it.epoch!=epoch } ?: true
        }
    }
    /** The pinned head of [group] with its name document when this device holds it; null when this device pins no chain of it. */
    fun groupView(group:Long):NativeGroupView?=guarded { state.transaction { groupViewIn(group) } }
    /** The accounts this device invited to [group] whose add still waits for their acceptance (the pending adds), members left out. */
    fun groupPendingInvitees(group:Long):List<String> =guarded { state.transaction {
        val members=rosterHead(group)?.members?.toSet() ?: emptySet()
        groupMembershipWork().adds.filter { it.group==group && it.invitee !in members }.map { it.invitee }.distinct() } }
    /** [groupView] of each of [groups] in one vault transaction: the page's group list reads every group's view on each 2 s pass,
     * and one transaction per group cost a Keystore unwrap each (device profile 2026-10-15, Fold5). */
    // The page and the native chat list ask every group's view every one to two seconds, four
    // vault reads a group. The views read are kept for this open account until a group state write (NativeGroupState.
    // viewWrites) or 10 s; display only - a send reads the roster itself.
    private val viewCache=HashMap<Long,NativeGroupView?>()
    private var viewCacheStamp=-1L
    private var viewCacheAt=0L
    fun groupViews(groups:List<Long>):Map<Long,NativeGroupView?> =guarded {
        demand(groups.size<=100,VaultError.INVALID)
        val wanted=groups.distinct()
        val stamp=NativeGroupState.viewWrites.get();val now=android.os.SystemClock.elapsedRealtime()
        val missing=synchronized(viewCache) {
            if(stamp!=viewCacheStamp || now-viewCacheAt>10_000L) { viewCache.clear();viewCacheStamp=stamp;viewCacheAt=now }
            wanted.filter { !viewCache.containsKey(it) }
        }
        val read=if(missing.isEmpty())emptyMap() else state.transaction { missing.associateWith { groupViewIn(it) } }
        synchronized(viewCache) {
            // A write since the stamp: what was read is shown, not kept.
            if(read.isNotEmpty() && NativeGroupState.viewWrites.get()==stamp && viewCacheStamp==stamp)viewCache.putAll(read)
            wanted.associateWith { g -> if(read.containsKey(g))read[g] else viewCache[g] }
        }
    }
    private fun NativeDmTx.groupViewIn(group:Long):NativeGroupView? {
        val pinned=rosterHead(group) ?: return null
        // A group the server closed shows closed with the members it had; one the server says this account left shows without
        // it (the members it last knew, roles as pinned).
        val me=scope.account
        val closed=pinned.closed || groupClosed(group)!=null
        val left=!closed && groupEnded(group)!=null && me in pinned.members && me!=pinned.owner
        val head=if(!left && closed==pinned.closed)pinned else AcceptedRosterHead(pinned.group,pinned.revision,pinned.digest,pinned.root,
            pinned.owner,if(left)pinned.members-me else pinned.members,if(left)pinned.admins-me else pinned.admins,pinned.info,closed,
            if(left)pinned.since-me else pinned.since,if(left)pinned.lifecycles-me else pinned.lifecycles)
        val info=head.info?.let { digest -> groupInfo(group,digest)?.let { document ->
            try { GroupRosterV2Wire.parseGroupInfo(document) } catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) }
            finally { document.fill(0) } } }
        return NativeGroupView(head,info)
    }
    /** The groups this device pins with when it first pinned each, oldest first: the list of groups, messages or not. */
    fun groupList():List<DmGroupDirectoryEntry> =guarded { state.transaction { groupDirectory().entries } }
    /** This device's marks of these group chats (at most 100): seen, cleared, muted and the screenshot choice. */
    fun groupChatMarks(groups:List<Long>):Map<Long,DmGroupChatMarks> =guarded {
        demand(groups.size<=100,VaultError.INVALID)
        state.transaction { groups.distinct().associateWith { groupChatMarks(it) } }
    }
    /** One mark of one group chat on this device: seen and cleared only move forward, the mute and the screenshot choice are set. */
    fun setGroupChatMark(group:Long,mark:NativeHistoryStore.ChatMark,at:Long)=guarded {
        state.transaction { DmGroupChatMarksCodec.with(groupChatMarks(group),mark,at)?.let { putGroupChatMarks(group,it) };Unit }
    }
    /** This device's record of one of its group messages, or null. */
    fun groupSend(group:Long,logicalId:String,revision:Long):DmGroupSend?=guarded { state.transaction { groupSend(group,logicalId,revision) } }
    /** The name and photo of [group] as its pinned head names them; null when it has none, or this device has not received the
     * document yet (it travels with key shares). */
    fun groupInfo(group:Long):GroupInfo?=guarded {
        state.transaction {
            val head=rosterHead(group) ?: return@transaction null
            val digest=head.info ?: return@transaction null
            val document=groupInfo(group,digest) ?: return@transaction null
            try { GroupRosterV2Wire.parseGroupInfo(document) } catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) }
            finally { document.fill(0) }
        }
    }
    /**
     * A new name (and photo) for [group] by its owner or an administrator (GROUP-V2-ADMINS-IMPLEMENTATION §2): the document is
     * kept, the signed `info` revision naming its digest is submitted and pinned, and this device's key for the new revision
     * goes out at once carrying the document, so every member sees the new name before anyone writes.
     */
    fun setGroupInfo(group:Long,name:String?,photo:GroupPhoto?=null,keepPhoto:Boolean=false):AcceptedRosterHead=guarded { afterDepartures(group) {
        val writer=groupWriter ?: throw VaultException(VaultError.UNAVAILABLE)
        val reader=groupReader ?: throw VaultException(VaultError.UNAVAILABLE)
        val source=flow.inboxTarget()
        val root=(state.transaction { rosterHead(group) } ?: throw VaultException(VaultError.UNAVAILABLE)).root
        val head=acceptGroupRoster(group,root)
        demand(!head.closed && (head.owner==scope.account || scope.account in head.admins),VaultError.UNAVAILABLE)
        // What is not changed (the photo for a new name, the name for a new photo: [name] null) is taken from the document the
        // pinned head names, never from the page's possibly older view; refused while that document has not arrived here.
        val current=if(name!=null && !keepPhoto)null else state.transaction {
            val digest=head.info ?: return@transaction null
            val kept=groupInfo(group,digest) ?: throw VaultException(VaultError.UNAVAILABLE)
            try { GroupRosterV2Wire.parseGroupInfo(kept).also { it.bytes.fill(0) } }
            catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) } finally { kept.fill(0) }
        }
        val shownName=name ?: current?.name ?: throw VaultException(VaultError.UNAVAILABLE)
        val shown=if(!keepPhoto)photo else current?.photo
        val document=GroupRosterV2Wire.groupInfo(scope.server,group,shownName,shown,DmV2Wire.base64Url(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }))
        val digest=DeviceIdentity.sha256Hex(document)
        demand(digest!=head.info,VaultError.INVALID)
        state.transaction { putGroupInfo(group,document) }
        val departures=reader.roster(group,GroupRosterPin(head.revision,head.digest),head.revision).state.departureRevision
        checkAccess()
        val next=GroupRosterV2Wire.roster(scope.server,group,head.revision+1,RosterParent(head.revision,head.digest),
            SenderDevice(scope.account,source.first,source.second),RosterOp("info",emptyList(),emptyList()),head.owner,head.members,
            DeviceIdentityBuilder.time(System.currentTimeMillis()),head.admins,digest)
        writer.submitRoster(source.first,source.second,String(next,Charsets.UTF_8),enrollment.deviceSign(GroupRosterV2Wire.ROSTER_DOMAIN,next),departures)
        checkAccess()
        val pinned=acceptGroupRoster(group,root)
        shareGroupKey(group)
        pinned
    } }
    /**
     * The owner's change of [group]'s roster that needs no proof (group-roster-v2.js expectedMembers): `admin`/`unadmin` (the
     * administrator role of [subject] on or off), `remove` ([subject] leaves; its role leaves with it) or `transfer` (the group
     * passes to [subject], this account stays a plain member). The chain is first brought up to the server's head, then the
     * next revision is signed by this device, submitted under the server's current departure revision and pinned. A removed
     * member gets no key of a later session: the next message goes under a new one (the roster changed).
     */
    /** The current owner closes by the existing signed close transition, preserving members/info and the departure barrier.
     * A lost-reply retry first reads the pinned original chain; an already closed head creates no second revision. */
    fun closeGroup(group:Long):AcceptedRosterHead=guarded { afterDepartures(group) {
        val writer=groupWriter ?: throw VaultException(VaultError.UNAVAILABLE)
        val reader=groupReader ?: throw VaultException(VaultError.UNAVAILABLE)
        val source=flow.inboxTarget()
        val root=(state.transaction { rosterHead(group) } ?: throw VaultException(VaultError.UNAVAILABLE)).root
        val head=acceptGroupRoster(group,root)
        demand(head.owner==scope.account && scope.account in head.members,VaultError.UNAVAILABLE)
        if(head.closed)return@afterDepartures head
        val departures=reader.roster(group,GroupRosterPin(head.revision,head.digest),head.revision).state.departureRevision
        checkAccess()
        val next=GroupRosterV2Wire.roster(scope.server,group,head.revision+1,RosterParent(head.revision,head.digest),
            SenderDevice(scope.account,source.first,source.second),RosterOp("close",emptyList(),emptyList()),head.owner,head.members,
            DeviceIdentityBuilder.time(System.currentTimeMillis()),head.admins,head.info)
        writer.submitRoster(source.first,source.second,String(next,Charsets.UTF_8),enrollment.deviceSign(GroupRosterV2Wire.ROSTER_DOMAIN,next),departures)
        checkAccess()
        acceptGroupRoster(group,root)
    } }
    fun changeGroupRoster(group:Long,kind:String,subject:String):AcceptedRosterHead=guarded { afterDepartures(group) {
        DmProtocolPolicy.requirePeer(subject)
        demand(kind in GROUP_OWNER_CHANGES,VaultError.INVALID)
        val writer=groupWriter ?: throw VaultException(VaultError.UNAVAILABLE)
        val reader=groupReader ?: throw VaultException(VaultError.UNAVAILABLE)
        val source=flow.inboxTarget()
        val root=(state.transaction { rosterHead(group) } ?: throw VaultException(VaultError.UNAVAILABLE)).root
        val head=acceptGroupRoster(group,root)
        // An administrator removes plain members too (never the owner or another administrator; the
        // server checks its right); every other change stays the owner's.
        val adminRemoval=kind=="remove" && scope.account in head.admins && subject!=head.owner && subject !in head.admins
        demand(!head.closed && (head.owner==scope.account || adminRemoval) && subject!=scope.account && subject in head.members,VaultError.UNAVAILABLE)
        val (owner,members,admins)=when(kind) {
            "admin" -> { demand(subject !in head.admins,VaultError.INVALID);Triple(head.owner,head.members,GroupRosterV2Wire.sortKeys(head.admins+subject)) }
            "unadmin" -> { demand(subject in head.admins,VaultError.INVALID);Triple(head.owner,head.members,head.admins-subject) }
            "remove" -> Triple(head.owner,head.members-subject,head.admins-subject)
            else -> Triple(subject,head.members,head.admins-subject)
        }
        val departures=reader.roster(group,GroupRosterPin(head.revision,head.digest),head.revision).state.departureRevision
        checkAccess()
        val next=GroupRosterV2Wire.roster(scope.server,group,head.revision+1,RosterParent(head.revision,head.digest),
            SenderDevice(scope.account,source.first,source.second),RosterOp(kind,listOf(subject),emptyList()),owner,members,
            DeviceIdentityBuilder.time(System.currentTimeMillis()),admins,head.info)
        writer.submitRoster(source.first,source.second,String(next,Charsets.UTF_8),enrollment.deviceSign(GroupRosterV2Wire.ROSTER_DOMAIN,next),departures)
        checkAccess()
        acceptGroupRoster(group,root)
    } }
    /**
     * A departure the server queued for [group] (a member left, or its account was deleted: the server's departure batch) is
     * committed by any survivor: this device signs the next revision with the batch's proofs as given (the exit statements the
     * leavers signed, or the deletion events), the departed accounts out of members and roles. Null when nothing waits, when
     * this account cannot sign it (not a member, its own departure, a closed group) or when another survivor was first (the
     * chain is caught up). The chain acceptance checks every proof again, as for anyone else's commit.
     */
    fun commitGroupDepartures(group:Long):AcceptedRosterHead?=guarded {
        val writer=groupWriter ?: throw VaultException(VaultError.UNAVAILABLE)
        val reader=groupReader ?: throw VaultException(VaultError.UNAVAILABLE)
        val source=flow.inboxTarget()
        val root=(state.transaction { rosterHead(group) } ?: return@guarded null).root
        val head=acceptGroupRoster(group,root)
        if(head.closed || scope.account !in head.members || state.transaction { groupClosed(group) }!=null)return@guarded null
        // The server names the waiting batch only on a page that holds the head itself: read from just before it.
        val page=reader.roster(group,GroupRosterPin(head.revision,head.digest),head.revision-1)
        checkAccess()
        val batch=page.departures ?: return@guarded null
        // The chain moved after the catch-up, or the batch names this account or the owner (whose deletion closes the group).
        if(page.state.revision!=head.revision || scope.account in batch.subject || head.owner in batch.subject)return@guarded null
        val gone=batch.subject.toSet()
        val next=GroupRosterV2Wire.roster(scope.server,group,head.revision+1,RosterParent(head.revision,head.digest),
            SenderDevice(scope.account,source.first,source.second),RosterOp(batch.kind,batch.subject,batch.proofs),head.owner,
            head.members.filterNot { it in gone },DeviceIdentityBuilder.time(System.currentTimeMillis()),head.admins.filterNot { it in gone },head.info)
        try {
            writer.submitRoster(source.first,source.second,String(next,Charsets.UTF_8),enrollment.deviceSign(GroupRosterV2Wire.ROSTER_DOMAIN,next),
                page.state.departureRevision)
        } catch(e:GroupV2WriteRefused) {
            if(e.error !in GROUP_DEPARTURE_RACES)throw e
            checkAccess();acceptGroupRoster(group,root);return@guarded null
        }
        checkAccess()
        acceptGroupRoster(group,root)
    }
    /** [action], and when the server refuses it because a departure waits, the departure committed first and [action] once more. */
    private fun <T> afterDepartures(group:Long,action:()->T):T = try { action() } catch(e:GroupV2WriteRefused) {
        if(e.error!="departures_pending")throw e
        commitGroupDepartures(group);action()
    }
    /** What a key distribution reached: the record, and the devices the server refused (each with its reason). */
    class GroupKeyShareResult(val share:DmGroupKeyShare,val refused:Map<DmKeyShareTarget,String>)
    /**
     * Distributes this device's current Megolm session of [group] to every device of the pinned roster's members (§7.2):
     * prepared atomically by [NativeDmMessageFlow.prepareGroupKeyShare], then each packet signed and sent on the group route
     * (`send_group_control_v2`, which marks it as a group control for the receiver). A retry sends the same packets and the
     * server answers with its first receipts. A device the server refuses (say, revoked meanwhile) is reported, not retried
     * forever; the others still get their share.
     */
    fun shareGroupKey(group:Long,session:String?=null):GroupKeyShareResult=guarded {
        val writer=groupWriter ?: throw VaultException(VaultError.UNAVAILABLE)
        val reader=groupReader ?: throw VaultException(VaultError.UNAVAILABLE)
        // Bundles come by the group route: membership, not the direct-message rules, entitles a member's device to the key.
        val share=flow.prepareGroupKeyShare(group,session,{ account -> guarded { memberDevices(reader,group,account) } }) { account,device ->
            guarded { reader.bundle(group,account,device) }
        }
        checkAccess()
        val refused=LinkedHashMap<DmKeyShareTarget,String>()
        for(target in share.targets) {
            val signed=flow.signPrepared(target.envelopeId)
            checkAccess()
            try { writer.sendControl(signed.device,signed.epoch,group,signed.text,signed.sig) }
            catch(e:GroupV2WriteRefused) { refused[target]=e.error }
            checkAccess()
        }
        GroupKeyShareResult(share,refused)
    }
    // ---------- «Пространства» ----------
    private fun spaceInvalid(block:()->Unit) { try { block() } catch(_:com.skammessenger.spaces.SpaceManifest.Invalid) { throw VaultException(VaultError.INVALID) } }
    /** This account's spaces: each one's signed document (payload, signature) as kept. */
    fun spaceDocuments():List<Pair<String,String>> = guarded { state.transaction { val s=spaces();s.spaces().mapNotNull { (o,id) -> s.doc(o,id) } } }
    /** The number and parent of [space]'s next revision (1 and none for a new space). */
    fun nextSpaceRevision(space:String):Pair<Long,String?> = guarded { state.transaction {
        val kept=spaces().doc(scope.account,space) ?: return@transaction 1L to null
        var next=0L;spaceInvalid { next=com.skammessenger.spaces.SpaceManifestWire.decode(kept.first).revision+1 }
        next to com.skammessenger.spaces.SpaceManifestWire.hash(kept.first)
    } }
    /** Whether this account owns open group [group] as this device pins it (a channel of its space must be). */
    fun ownsGroup(group:Long):Boolean = guarded { state.transaction { rosterHead(group)?.let { it.owner==scope.account && !it.closed }==true } }
    /** Keeps this account's own signed space document: its own, on this server, revision 1 or the one after the kept one. */
    fun keepOwnSpace(payload:String,sig:String) = guarded { state.transaction {
        spaceInvalid {
            val m=com.skammessenger.spaces.SpaceManifestWire.open(payload,sig)
            demand(m.owner==scope.account && m.server==scope.server,VaultError.INVALID)
            val kept=spaces().doc(scope.account,m.space)
            if(kept==null)demand(m.revision==1L,VaultError.STALE)
            else demand(com.skammessenger.spaces.SpaceManifestWire.open(kept.first,kept.second)
                .mayBeFollowedBy(m,com.skammessenger.spaces.SpaceManifestWire.hash(kept.first)),VaultError.STALE)
            spaces().putDoc(scope.account,m.space,payload,sig,scope.account)
        }
    } }
    /** Sends each of this account's own spaces' current document again by its general channels: only a roster that
     * changed since (a member who joined) gets it - sends are kept per roster revision, the rest is already there. */
    fun resendOwnSpaces():Int = guarded {
        val own=state.transaction { val s=spaces();s.spaces().filter { it.first==scope.account }.mapNotNull { (o,id) -> s.doc(o,id) } }
        var refused=0
        for((payload,sig) in own) {
            val m=try { com.skammessenger.spaces.SpaceManifestWire.decode(payload) } catch(_:com.skammessenger.spaces.SpaceManifest.Invalid) { continue }
            for(c in m.general()) {
                if(!ownsGroup(c.group))continue
                refused+=try { shareSpaceDocument(c.group,m.space,m.revision,"$sig.$payload",onlyNew=true).refused.size } catch(e:VaultException) {
                    if(e.code==VaultError.LOCKED)throw e;1 }
            }
        }
        refused
    }
    /** This month by this phone's clock ("YYYY-MM"), the end of the payout window. */
    private fun currentPeriod():String { val c=java.util.Calendar.getInstance()
        return String.format(java.util.Locale.ROOT,"%04d-%02d",c.get(java.util.Calendar.YEAR),c.get(java.util.Calendar.MONTH)+1) }
    private fun keepFrom()=com.skammessenger.spaces.PayrollBook.windowStart(currentPeriod())
    private fun NativeDmTx.requireOwnSpace(space:String) {
        val kept=spaces().doc(scope.account,space) ?: throw VaultException(VaultError.UNAVAILABLE)
        spaceInvalid { demand(com.skammessenger.spaces.SpaceManifestWire.decode(kept.first).owner==scope.account,VaultError.INVALID) }
    }
    /** The owner's payroll book of its own [space] (PayrollWire), or null. */
    fun payrollBook(space:String):String? = guarded { state.transaction { requireOwnSpace(space);spaces().payrollBook(space) } }
    /** The owner's roles' pay and entered sales of [space] ([terms] and [sales] of a PayrollBook); the payout journal is
     * never the caller's: the kept one stays (it is what stops a second payment). */
    fun putPayrollTerms(space:String,terms:Map<String,com.skammessenger.spaces.PayrollBook.Terms>,sales:Map<String,Map<String,Long>>) = guarded { state.transaction {
        requireOwnSpace(space)
        try {
            val book=com.skammessenger.spaces.PayrollBook(space,terms,sales,System.currentTimeMillis()).validate()
            val journal=spaces().payrollBook(space)?.let { com.skammessenger.spaces.PayrollWire.decode(it).second } ?: com.skammessenger.spaces.PayoutJournal()
            spaces().putPayrollBook(space,com.skammessenger.spaces.PayrollWire.encode(book,journal,keepFrom=keepFrom()))
            flow.payrollDirty.set(true)
        } catch(_:com.skammessenger.spaces.Payroll.Invalid) { throw VaultException(VaultError.INVALID) }
    } }
    /** One line of a payout the wallet is to pay: the journal line [id], who, where (their verified USDT TRC-20 address) and
     * how much (micro-USDT). */
    class PayoutLine(val id:String,val member:String,val address:String,val amount:Long)
    class PreparedPayout(val lines:List<PayoutLine>,val noAddress:List<String>)
    /**
     * The owner's payout of its own [space] for [period] to [members] ([extra]: paid again on purpose): planned from its
     * payroll book, its space's roles and members and the journal (nobody already paid or still in flight), each person's
     * USDT TRC-20 address taken from their own signed gift profile (checked again here), and every line written PLANNED in
     * the journal BEFORE the wallet signs anything - in one transaction. A person without such an address is reported and
     * not planned.
     */
    fun preparePayout(space:String,period:String,members:List<String>,extra:Set<String>):PreparedPayout = guarded { val dev=flow.inboxTarget().first;state.transaction {
        requireOwnSpace(space)
        try {
            val m=com.skammessenger.spaces.SpaceManifestWire.decode(spaces().doc(scope.account,space)!!.first)
            val kept=spaces().payrollBook(space)?.let { com.skammessenger.spaces.PayrollWire.decode(it) }
            val book=kept?.first ?: com.skammessenger.spaces.PayrollBook.empty(space)
            val journal=kept?.second ?: com.skammessenger.spaces.PayoutJournal()
            val plan=book.plan(m,period,members,journal,extra,currentPeriod())
            val addresses=HashMap<String,String>()
            for(line in plan.lines) {
                val gift=profileCardIn(line.member)?.gift ?: continue
                if(!GiftProfiles.valid(gift,line.member))continue
                GiftProfiles.addresses(gift.payload,line.member)?.get("USDT_TRON")?.let { addresses[line.member]=it }
            }
            val review=com.skammessenger.spaces.PayoutReview.review(plan,addresses,{ 0L },Long.MAX_VALUE,Long.MAX_VALUE,"")
            val payable=plan.lines.filter { l -> review.lines.any { it.member==l.member } }
            val ids=payable.map { DmV2Wire.base64Url(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }) }
            val made=journal.plan(period,payable,ids,extra,dev)
            spaces().putPayrollBook(space,com.skammessenger.spaces.PayrollWire.encode(book,journal,keepFrom=keepFrom()))
            flow.payrollDirty.set(true)
            PreparedPayout(made.map { e -> PayoutLine(e.id,e.member,review.lines.first { it.member==e.member }.address,e.amount) },review.noAddress)
        } catch(_:com.skammessenger.spaces.Payroll.Invalid) { throw VaultException(VaultError.INVALID) }
        catch(_:com.skammessenger.spaces.PayoutJournal.Refused) { throw VaultException(VaultError.CONFLICT) }
        catch(_:com.skammessenger.spaces.SpaceManifest.Invalid) { throw VaultException(VaultError.CORRUPT) }
    } }
    /** What the wallet reports for journal lines of [space]: each [id] moved to its state (only forward), with its Tron
     * transaction once known. A line the wallet never signed (the payout was cancelled before the PIN) goes FAILED. */
    fun settlePayout(space:String,moves:List<Triple<String,com.skammessenger.spaces.PayoutJournal.State,String?>>,expires:Map<String,Long> = emptyMap()) = guarded { state.transaction {
        requireOwnSpace(space)
        try {
            val (book,journal)=com.skammessenger.spaces.PayrollWire.decode(spaces().payrollBook(space) ?: throw VaultException(VaultError.UNAVAILABLE))
            for((id,to,tx) in moves)journal.move(id,to,tx,expires[id])
            spaces().putPayrollBook(space,com.skammessenger.spaces.PayrollWire.encode(book,journal,keepFrom=keepFrom()))
            flow.payrollDirty.set(true)
        } catch(_:com.skammessenger.spaces.Payroll.Invalid) { throw VaultException(VaultError.INVALID) }
        catch(_:com.skammessenger.spaces.PayoutJournal.Refused) { throw VaultException(VaultError.CONFLICT) }
    } }
    /** Review 2026-10-20: every PLANNED line of [space] this device planned (or one from before devices were named) that no
     * live payout of this phone names ([live]) is released as FAILED - nothing can keep it any more. A line another phone of
     * the account planned is never released here (its wallet may still be paying it). Returns how many. */
    fun releaseOrphanPayouts(space:String,live:Set<String>):Int = guarded { val me=flow.inboxTarget().first;state.transaction {
        requireOwnSpace(space)
        try {
            val (book,journal)=com.skammessenger.spaces.PayrollWire.decode(spaces().payrollBook(space) ?: return@transaction 0)
            val gone=journal.toSend().filter { (it.dev==null || it.dev==me) && it.id !in live }
            for(e in gone)journal.move(e.id,com.skammessenger.spaces.PayoutJournal.State.FAILED)
            if(gone.isNotEmpty()) { spaces().putPayrollBook(space,com.skammessenger.spaces.PayrollWire.encode(book,journal,keepFrom=keepFrom()));flow.payrollDirty.set(true) }
            gone.size
        } catch(_:com.skammessenger.spaces.Payroll.Invalid) { throw VaultException(VaultError.INVALID) }
        catch(_:com.skammessenger.spaces.PayoutJournal.Refused) { throw VaultException(VaultError.CONFLICT) }
    } }
    /** What this device last told each other device of the account of each payroll book: "space/device/epoch" -> digest. */
    private val payrollTold=HashMap<String,String>()
    /**
     * Money review H2 (2026-10-20): the owner's payroll book of each of its own spaces to every other device of this account
     * (PayrollSyncWire on the DM route to its own account; each merges it, PayrollMerge), when a book changed since that
     * device was last told. Nothing is read or sent while nothing changed. A device that cannot be reached now is tried at
     * the next change or the next start. Returns how many were told.
     */
    fun tellOwnPayroll():Int=guarded {
        if(!flow.payrollDirty.getAndSet(false))return@guarded 0
        val backend=recipientTransport ?: return@guarded 0
        var done=false
        try {
            val source=flow.inboxTarget()
            // What goes is the payout window and every line still open (older settled lines matter to nobody's next click and
            // would only make the control too big; the other phone keeps its own older ones).
            val from=keepFrom()
            val books=state.transaction {
                val s=spaces();s.spaces().filter { it.first==scope.account }.mapNotNull { (_,id) -> s.payrollBook(id)?.let { id to it } }
            }.mapNotNull { (id,text) -> try {
                val (b,j)=com.skammessenger.spaces.PayrollWire.decode(text)
                val open=setOf(com.skammessenger.spaces.PayoutJournal.State.PLANNED,com.skammessenger.spaces.PayoutJournal.State.SENT,com.skammessenger.spaces.PayoutJournal.State.UNKNOWN)
                id to com.skammessenger.spaces.PayrollWire.encode(b,com.skammessenger.spaces.PayoutJournal(j.entries.filter { it.period>=from || it.state in open }))
            } catch(_:com.skammessenger.spaces.Payroll.Invalid) { null } }
            if(books.isEmpty()) { done=true;return@guarded 0 }
            val digests=books.associate { (id,text) -> id to DeviceIdentity.sha256Hex(text.toByteArray(Charsets.UTF_8)) }
            val raw=try { backend.recipientDevices(scope.account) } catch(e:Exception) { DmMembershipFailure.of(e,waiting=null);return@guarded 0 }
            checkAccess()
            val listed=try { state.transaction { DmV2Recipients.verifyIn(this,raw,scope.account,registry) } }
                catch(e:Exception) { DmMembershipFailure.of(e,waiting=null);return@guarded 0 }
            val devices=listed.filter { it.device!=source.first && it.olmCurve25519!=null }.map { it.device to it.epoch }
            listed.forEach { it.olmCurve25519?.fill(0) }
            var told=0;var all=true
            for((device,epoch) in devices) for((space,text) in books) {
                val digest=digests.getValue(space);val key="$space/$device/$epoch"
                if(synchronized(payrollTold) { payrollTold[key] }==digest)continue
                val payload=try { com.skammessenger.spaces.PayrollSyncWire.encode(com.skammessenger.spaces.PayrollSyncWire.Control(
                    scope.server,scope.account,source.first,source.second,space,text)) } catch(_:com.skammessenger.spaces.Payroll.Invalid) {
                    // Too big even as the window: said in the log; the screen asks to pay from one phone in any case.
                    try { android.util.Log.w("SKAM","payroll book too big to tell the account's other devices") } catch(_:Throwable) { }
                    synchronized(payrollTold) { payrollTold[key]=digest };continue }
                val envelopeId=DmV2Wire.base64Url(java.security.MessageDigest.getInstance("SHA-256")
                    .digest("SKAM-payroll-envelope-v1\n$device\n$epoch\n$digest".toByteArray(Charsets.UTF_8)).copyOf(16))
                try {
                    flow.preparePayrollTo(device,payload,envelopeId) { raw }
                    checkAccess()
                    flow.sendPrepared(envelopeId)
                    checkAccess()
                } catch(e:Exception) {
                    // A network failure or a locked or damaged vault ends the call (thrown on by [DmMembershipFailure.of]).
                    if(DmMembershipFailure.of(e,waiting=null)==DmMembershipFailure.DROP) {
                        // A refusal: most often the server keeps an earlier envelope under this id - the same book (the id is
                        // its digest) to the same device, sent before this phone last started - so that device has it. Any
                        // other refusal (a device revoked meanwhile) will not change on a retry either.
                        state.transaction { forgetPreparedPacket(envelopeId) }
                        synchronized(payrollTold) { payrollTold[key]=digest }
                    } else all=false // Tried again at the next pass; the other books still go now.
                    continue
                }
                state.transaction { forgetPreparedPacket(envelopeId) }
                synchronized(payrollTold) { payrollTold[key]=digest }
                told++
            }
            done=all
            told
        } finally { if(!done)flow.payrollDirty.set(true) }
    }
    /** What sending a space document to one channel group did: the parts prepared and the devices the server refused. */
    class SpaceShareResult(val parts:List<DmSpaceShare>,val refused:Map<DmKeyShareTarget,String>)
    /**
     * «Пространства»: sends the signed space document [document] ("<sig>.<payload>", revision [revision]
     * of space [space]) to every device of channel group [group]'s roster, in parts (SpaceChunks) over the group-control
     * route, as [shareGroupKey] sends a key: each part prepared atomically, then each packet signed and sent; a retry sends
     * the same packets. Only the group's owner can.
     */
    fun shareSpaceDocument(group:Long,space:String,revision:Long,document:String,onlyNew:Boolean=false):SpaceShareResult=guarded {
        val writer=groupWriter ?: throw VaultException(VaultError.UNAVAILABLE)
        val reader=groupReader ?: throw VaultException(VaultError.UNAVAILABLE)
        val parts=com.skammessenger.spaces.SpaceChunks.split(space,revision,document)
        val refused=LinkedHashMap<DmKeyShareTarget,String>()
        val shares=parts.map { part ->
            // [onlyNew] (the resend): a part already prepared for the group's current roster has gone (or goes with the next
            // full send); only a changed roster's new preparation is sent.
            val had=onlyNew && state.transaction { rosterHead(group)?.let { spaces().share(group,part.hash,part.index,it.revision) } }!=null
            val share=flow.prepareSpacePart(group,part,{ account -> guarded { memberDevices(reader,group,account) } }) { account,device ->
                guarded { reader.bundle(group,account,device) }
            }
            checkAccess()
            if(!had) for(target in share.targets) {
                val signed=flow.signPrepared(target.envelopeId)
                checkAccess()
                try { writer.sendControl(signed.device,signed.epoch,group,signed.text,signed.sig) }
                catch(e:GroupV2WriteRefused) { refused[target]=e.error }
                checkAccess()
            }
            share
        }
        SpaceShareResult(shares,refused)
    }
    /**
     * Sends [content], this account's message to its group (GROUP-V2-SERVER-DESIGN §3), and returns where it stands: the
     * server's receipt, a final refusal, or still pending after a transient refusal (thrown; the caller tries again later).
     * Prepared atomically first ([NativeDmMessageFlow.prepareGroupMessage]); the key of the session it is under goes to
     * every device of the roster before the message, once per session; a retry sends the same envelope. When the roster
     * moved on before the server took it, the new chain is pinned and the next attempt goes under a new session.
     */
    fun sendGroupMessage(content:GroupChatMessage):DmGroupSend=guarded {
        try {
            rotateIfDevicesChanged(content.group)
            deliverGroupSend(flow.prepareGroupMessage(content))
        } catch(e:Exception) { noteMembershipEnded(content.group,e);throw e }
    }
    /** What one pass of the outgoing group lane did: sends settled by a receipt or a final refusal, sends still pending after a
     * transient refusal ([transient]: the lane backs off), and [more] still queued beyond this pass. */
    class GroupSendPass(val sent:Int,val refused:Int,val pending:Int,val more:Boolean,val transient:Boolean=false)
    /**
     * One pass of the outgoing group lane: every message still pending on this device (prepared, then interrupted by the
     * network or a transient refusal) goes again exactly as [sendGroupMessage] would continue it, oldest first. A transient
     * refusal leaves that send pending and is reported; a network failure ends the pass (the lane backs off).
     */
    fun resumeGroupSends(limit:Int=25):GroupSendPass=guarded {
        demand(limit in 1..100,VaultError.INVALID)
        var sent=0;var refused=0;var pending=0
        val queued=flow.pendingGroupSends(limit+1)
        for(send in queued.take(limit)) {
            // A transient refusal, or a send that went through its moves for now, stays pending: one send never blocks the others.
            val done=try { deliverGroupSend(send) } catch(_:GroupV2WriteRefused) { pending++;continue } catch(_:GroupV2ReadRefused) { pending++;continue }
                catch(_:GroupRosterRefused) { pending++;continue }
                catch(e:DmV2TransportFailure) { if(e.message!=com.skammessenger.NetPlugin.SERVER_INTERNAL_ERROR)throw e;pending++;continue }
                catch(e:VaultException) { if(e.code!=VaultError.UNAVAILABLE)throw e;pending++;continue }
            checkAccess()
            when { done.receipt!=null->sent++;done.refusal!=null->refused++;else->pending++ }
        }
        GroupSendPass(sent,refused,pending,queued.size>limit,pending>0)
    }
    /** Sends a prepared group message until the server took it or refused it for good; a transient refusal is thrown and the
     * record stays pending. */
    private fun deliverGroupSend(prepared:DmGroupSend):DmGroupSend {
        val writer=groupWriter ?: throw VaultException(VaultError.UNAVAILABLE)
        var send=prepared
        var moves=0
        fun repin() {
            val root=(state.transaction { rosterHead(send.group) } ?: throw VaultException(VaultError.UNAVAILABLE)).root
            acceptGroupRoster(send.group,root)
            // A roster that no longer lets this account write ends the send at the top of the loop instead.
            if(cannotWrite(send.group)==null)send=flow.nextGroupAttempt(send)
        }
        while(send.pending) {
            // The pinned roster no longer lets this account write there (it was removed, or the group was closed): the send ends
            // with the reason the server gives for it.
            val gone=cannotWrite(send.group)
            if(gone!=null) { send=flow.settleGroupSend(send,null,gone);break }
            demand(moves++<GROUP_SEND_MOVES,VaultError.UNAVAILABLE)
            val session=send.parsed().session
            try {
                if(state.transaction { groupKeyShareSent(send.group,session) }==null) {
                    try { shareGroupKey(send.group,session) } catch(e:GroupV2ReadRefused) {
                        // The server gives no member's devices to this account (the group closed, this account is no longer in it):
                        // the message can never go. Only the device-read limit is worth another try.
                        if(e.error in GROUP_READ_TRANSIENT)throw e
                        checkAccess();send=flow.settleGroupSend(send,null,e.error);continue
                    }
                    state.transaction { putGroupKeyShareSent(DmGroupKeyShareSent(send.group,session,System.currentTimeMillis())) }
                }
                val signed=flow.signGroupSend(send)
                checkAccess()
                // Offline stage 2b: the members' devices met over the direct link get the same signed envelope
                // too (each opens it with the session key it already has); the server's copy still goes below.
                val nearby=runCatching { state.transaction { groupKeyShare(send.group,session)?.targets } }.getOrNull()
                    ?.filter { it.account!=scope.account }?.map { it.account to it.device }?.toSet()
                if(!nearby.isNullOrEmpty() && com.skammessenger.link.LinkCourier.sink!=null) runCatching {
                    val went=com.skammessenger.link.LinkCourier.offerGroup(nearby,send.parsed().envelopeId,signed.text,signed.sig)
                    android.util.Log.i("SKAMLINK","group send: ${nearby.size} devices with the key, ${com.skammessenger.link.LinkCourier.near.count { it in nearby }} met, handed to $went") }
                // The members' phones' sealed previews, to the phones the session key went to (never fails the send).
                val previews=runCatching { state.transaction { groupKeyShare(send.group,session)?.targets }?.let { flow.groupPreviews(send,it) } }.getOrNull()
                checkAccess()
                val receipt=writer.send(signed.device,signed.epoch,signed.text,signed.sig,previews)
                checkAccess()
                send=flow.settleGroupSend(send,DmGroupSendReceipt(receipt.msgId,receipt.acceptedAt,receipt.expiresAt,receipt.recipients),null)
                // The server reached another number of devices than the key went to: look at the devices before the next send.
                if(state.transaction { groupKeyShare(send.group,session)?.targets?.size?.toLong() }!=receipt.recipients)groupDeviceChecks.remove(send.group)
            } catch(e:VaultException) {
                if(e.code!=VaultError.STALE)throw e
                checkAccess();repin()
            } catch(e:GroupV2WriteRefused) {
                checkAccess()
                when(e.error) {
                    "roster_stale" -> repin()
                    in GROUP_SEND_TRANSIENT -> throw e
                    else -> send=flow.settleGroupSend(send,null,e.error)
                }
            }
        }
        return send
    }
    /** [cannotWrite] for the chat's composer. */
    fun groupWriteRefusal(group:Long):String? = guarded { cannotWrite(group) }
    /** Why this account can no longer write in [group] as this device pins it ("group_closed", "Not a member"), or null. */
    private fun cannotWrite(group:Long):String? = state.transaction {
        val head=rosterHead(group) ?: return@transaction null
        when { head.closed || groupClosed(group)!=null -> "group_closed";scope.account !in head.members -> "Not a member";else -> null }
    }
    /** One member's current devices for key shares (`get_group_devices_v2`, shared membership instead of DM privacy); null
     * when the member has no usable device, or is leaving or gone by the server's word while this device still pins it (that
     * member gets no share; the server records no_device or leaves it out). */
    private fun memberDevices(reader:GroupV2ReadTransport,group:Long,account:String):RawRecipientDevices? =
        try { reader.devices(group,account) } catch(e:GroupV2ReadRefused) { if(e.error in GROUP_MEMBER_GONE) null else throw e }
    /** When this runtime last compared a group's member devices with its live session's distribution (memory only). */
    private val groupDeviceChecks=java.util.concurrent.ConcurrentHashMap<Long,Long>()
    /** At most every [GROUP_DEVICE_CHECK_MS] per group, before a send: when the members' devices are no longer the ones the
     * live session went to (a phone added, revoked or replaced), the next message starts a new session, so a new phone can
     * read it and a removed one cannot. */
    private fun rotateIfDevicesChanged(group:Long) {
        val at=System.currentTimeMillis()
        groupDeviceChecks[group]?.let { if(at-it in 0 until GROUP_DEVICE_CHECK_MS)return }
        val reader=groupReader ?: return
        val distributed=flow.liveGroupTargets(group) ?: return
        // A refused read (the group closed, this account is out) leaves the decision to the send itself. A check that cannot be
        // made now (the device-read limit, the network) leaves this runtime's last one standing for a while; past that the send
        // waits rather than going on under a session no recent check looked at.
        fun later(e:Exception):Nothing? { val last=groupDeviceChecks[group];if(last!=null && at-last in 0 until GROUP_DEVICE_CHECK_STALE_MS)return null;throw e }
        val current=try { flow.groupDeviceTargets(group) { account -> guarded { memberDevices(reader,group,account) } } }
            catch(e:GroupV2ReadRefused) { if(e.error in GROUP_READ_TRANSIENT)later(e);return }
            catch(e:DmV2TransportFailure) { later(e);return }
        checkAccess()
        if(current!=distributed)flow.rotateGroupSession(group)
        groupDeviceChecks[group]=at
    }
    /** What one round of membership work did: groups this account joined, invitees this owner added, steps dropped for good, and
     * steps kept after a failure that may pass (tried again next round). */
    class GroupMembershipPass(val joined:Int,val added:Int,val dropped:Int,val deferred:Int,val departed:Int=0,val pending:Boolean=false)
    /**
     * The membership steps this device owes (DmGroupMembershipWork): it joins the group of each invitation it accepted once the
     * owner's `add` is in, pins each group another phone of this account told it about (DmGroupRootWork), and, as an owner,
     * adds each invitee whose acceptance the server lists. A step that cannot be taken
     * yet stays; an expired acceptance, a group this account no longer owns, a refused chain or a permanent server answer drops
     * it ([DmMembershipFailure]). One step's failure never stops the others or the group queue after them: only a network
     * failure or a locked or damaged vault ends the round.
     */
    fun maintainGroupMemberships():GroupMembershipPass=guarded {
        val reader=groupReader ?: throw VaultException(VaultError.UNAVAILABLE)
        val at=System.currentTimeMillis()
        var joined=0;var added=0;var dropped=0;var deferred=0
        val work=state.transaction { groupMembershipWork() }
        for(join in work.joins) {
            // Tried even past the acceptance window (the owner may have added this account in time while this phone was away)
            // and for a group pinned before (this account was removed and invited again: the chain is caught up to the new add).
            val done=try { joinGroup(join.group,join.invitationId);joined++;true } catch(e:Exception) {
                // Before the owner's add the server lets no outsider read the chain: "Not a member" is "not yet", and "never" once
                // the window in which the owner could add this account is over.
                when(DmMembershipFailure.of(e,waiting="Not a member")) {
                    DmMembershipFailure.WAIT -> if(join.expiresAt+GROUP_JOIN_GRACE_MS<=at) { dropped++;true } else false
                    DmMembershipFailure.DROP -> { dropped++;true }
                    DmMembershipFailure.RETRY -> { deferred++;false }
                }
            }
            checkAccess()
            if(done)state.transaction { val now=groupMembershipWork();putGroupMembershipWork(now.copy(joins=now.joins.filterNot { it==join })) }
        }
        // Groups another phone of this account is in (it sent the root): the account is in already, so any refusal ends the step;
        // a failure that may pass is tried again until the step expires.
        for(root in state.transaction { groupRootWork() }.roots) {
            val done=try { joinFromRoot(root);joined++;true } catch(e:Exception) {
                if(DmMembershipFailure.of(e,waiting=null)==DmMembershipFailure.RETRY && root.expiresAt>at) { deferred++;false }
                else { dropped++;true }
            }
            checkAccess()
            if(done)state.transaction { putGroupRootWork(DmGroupRootWork(groupRootWork().roots.filterNot { it==root })) }
        }
        for((group,adds) in work.adds.groupBy { it.group }) {
            val (head,serverClosed)=state.transaction { rosterHead(group) to (groupClosed(group)!=null) }
            val finished=HashSet<DmPendingAdd>()
            if(head==null || head.closed || serverClosed || head.owner!=scope.account) { finished.addAll(adds);dropped+=adds.size }
            else {
                val accepted=try { reader.acceptances(group) } catch(e:Exception) {
                    // "Not the owner": ownership moved on and only the current owner adds, so these steps are gone.
                    if(DmMembershipFailure.of(e,waiting=null)==DmMembershipFailure.DROP) { finished.addAll(adds);dropped+=adds.size }
                    else deferred+=adds.size
                    null
                }
                checkAccess()
                if(accepted!=null) for(add in adds) {
                    when {
                        add.invitee in head.members -> { state.transaction { removeGroupSentInvite(group,add.invitee) };finished.add(add) }
                        accepted.any { it.invitee==add.invitee && it.invitationId==add.invitationId } ->
                            try { addGroupMember(group,add.invitee);added++;finished.add(add) } catch(e:Exception) {
                                if(DmMembershipFailure.of(e,waiting=null)==DmMembershipFailure.DROP) { dropped++;finished.add(add) } else deferred++
                            }
                        // The invitation window is the server's: past it, an acceptance can no longer be consumed.
                        at-add.sentAt>GROUP_INVITATION_MS -> { dropped++;finished.add(add) }
                    }
                    checkAccess()
                }
            }
            if(finished.isNotEmpty())state.transaction {
                val now=groupMembershipWork();putGroupMembershipWork(now.copy(adds=now.adds.filterNot { it in finished }))
                // A step that ended, added or not, leaves the invitation it named used up or useless: the next invitation of
                // that account to this group is a new one.
                for(add in finished) groupSentInvite(group,add.invitee)?.let { sent ->
                    val named=sent.invite().let { invite -> try { invite.invitationId } finally { invite.bytes.fill(0) } }
                    if(named==add.invitationId)removeGroupSentInvite(group,add.invitee)
                }
            }
        }
        // Departures the server queued wait for any survivor; each open group this account is in is looked at every few minutes
        // (a few groups per round), which also keeps its pinned chain fresh.
        var departed=0
        for(group in groupsDueForDepartures(at)) {
            try { if(commitGroupDepartures(group)!=null)departed++;rosterRefresh.complete(group) } catch(e:Exception) {
                if(DmMembershipFailure.of(e,waiting=null)==DmMembershipFailure.DROP)rosterRefresh.complete(group)
                else { deferred++;rosterRefresh.retry(group) }
            }
            checkAccess()
        }
        // Waiting for another device is durable work too, even when this round had no failure.
        val pending=state.transaction { val remaining=groupMembershipWork();remaining.joins.isNotEmpty() || remaining.adds.isNotEmpty() || groupRootWork().roots.isNotEmpty() } || rosterRefresh.pending
        GroupMembershipPass(joined,added,dropped,deferred,departed,pending)
    }
    private val rosterRefresh=NativeGroupRosterRefreshSchedule(GROUP_DEPARTURE_CHECK_MS)
    /** Advisory only: no payload, storage access or network on the socket callback.
     * The guarded membership pass still verifies the original signed roster chain. */
    internal fun refreshGroupRosterSoon() { if(!closed.get())rosterRefresh.request() }
    private fun groupsDueForDepartures(at:Long):List<Long> {
        val active=state.transaction {
            groupDirectory().entries.map { it.group }.filter { g ->
                groupEnded(g)==null && groupClosed(g)==null && rosterHead(g)?.let { !it.closed && scope.account in it.members } == true }
        }
        return rosterRefresh.take(active,at)
    }
    /** What one pass over this device's group queue did: messages kept, acknowledgements confirmed or gone, envelopes waiting;
     * [more]: it stopped at its page budget with a full last page. */
    /** [rest]: side work (a profile card look) waits for its paced next call: the lane looks again within a minute. */
    class GroupReceivePass(val stored:Int,val acked:Int,val gone:Int,val waiting:Int,val more:Boolean=false,val rest:Boolean=false)
    /** Tests only: the delivery-status keys this runtime trusts instead of the pinned ones (a disposable server's key). */
    @Volatile internal var deliveryKeysForTests:Map<String,String>?=null
    private fun deliveryKeys():Map<String,String> = deliveryKeysForTests ?: DeliveryStatusPins.keys(scope.server)
    /**
     * The server's signed terminal outcomes of this account's group envelopes (`fetch_group_sent_outcomes_v2`,
     * GROUP-V2-SERVER-DESIGN §10) from where this device last read: one is kept only under a pinned key and for an envelope of
     * this device; whether it matches the kept send (epoch, roster, digest) is checked when it is shown. A few pages per call;
     * returns how many were kept. Nothing without a pinned key.
     */
    fun receiveGroupOutcomes(maxPages:Int=4):Int=guarded {
        val reader=groupReader ?: return@guarded 0
        val pins=deliveryKeys()
        if(pins.isEmpty())return@guarded 0
        val source=flow.inboxTarget()
        var after=state.transaction { groupOutcomeCursor() }
        var kept=0
        repeat(maxPages) {
            val rows=reader.sentOutcomes(source.first,source.second,after)
            checkAccess()
            if(rows.isEmpty())return@guarded kept
            state.transaction {
                for(row in rows) {
                    val st=GroupDeliveryStatus.verified(row.statement,row.sig,pins) ?: continue
                    if(st.server!=scope.server || st.from.account!=scope.account || st.from.device!=source.first)continue
                    if(groupOutcome(st.group,st.envelopeId)!=null)continue
                    putGroupOutcome(st.group,st.envelopeId,DmGroupOutcome(st.outcome,st.from.epoch,st.roster,st.digest,
                        java.time.Instant.parse(st.at).toEpochMilli()))
                    kept++
                }
                putGroupOutcomeCursor(rows.last().id)
            }
            after=rows.last().id
            if(rows.size<GroupV2ReadTransport.FETCH_LIMIT)return@guarded kept
        }
        kept
    }
    /** Display states of this account's own messages in [group] by logical id (revision 0): 'queued', 'sent' (the server took
     * it), 'delivered' (the server's signed word that every device it went to stored it) or 'refused'; absent for a message
     * this device did not send. Display only. */
    fun groupDeliveryStates(group:Long,logicalIds:List<String>):Map<String,String> = guarded {
        demand(group in 1..GroupV2Wire.MAX_SAFE && logicalIds.size<=100,VaultError.INVALID)
        state.transaction {
            val out=LinkedHashMap<String,String>()
            for(id in logicalIds) {
                val send=groupSend(group,id,0) ?: continue
                out[id]=when {
                    send.refusal!=null -> "refused"
                    send.receipt==null -> "queued"
                    else -> {
                        val env=send.parsed()
                        val o=groupOutcome(group,env.envelopeId)
                        if(o!=null && o.outcome=="delivered" && o.epoch==env.from.epoch && o.roster==env.rosterRevision && o.digest==env.sha256)
                            "delivered" else "sent"
                    }
                }
            }
            out
        }
    }
    /**
     * One pass over this device's group queue (`fetch_group_v2`, GROUP-V2-SERVER-DESIGN §4-5), in server order: each
     * envelope is taken in one transaction with its acknowledgement ([NativeDmMessageFlow.receiveGroupEnvelope]), then
     * acknowledged (`ack_group_v2`). An envelope that waits (its session key not here yet, a roster this device has not
     * pinned) is passed over for now and stays on the server; a repeat sends its kept acknowledgement again.
     */
    fun receiveGroupMessages(maxPages:Int=8):GroupReceivePass=guarded {
        demand(maxPages in 1..80,VaultError.INVALID)
        val reader=groupReader ?: throw VaultException(VaultError.UNAVAILABLE)
        val writer=groupWriter ?: throw VaultException(VaultError.UNAVAILABLE)
        val source=flow.inboxTarget()
        var after=0L;var stored=0;var acked=0;var gone=0;var waiting=0;var more=false
        // With a group open, its own waiting envelopes first - that page alone, and the
        // next pass asks again until none are left; then the whole queue as before.
        val focus=NativeIntakeFocus.group
        for(n in 0 until maxPages) {
            val focused=if(n==0 && focus!=null) reader.fetch(source.first,source.second,0,group=focus).takeIf { it.rows.isNotEmpty() } else null
            val page=focused ?: reader.fetch(source.first,source.second,after)
            checkAccess()
            // A round trip per ACK made a backlog crawl - a page's ACKs
            // go in one request after its rows. Each received row stays durable PENDING work until then; a pass cut short
            // leaves its rows on the server, fetched and acknowledged again by the next pass.
            val toAck=ArrayList<Pair<DmGroupAck,NativeDmMessageFlow.SignedPacket>>()
            fun take(row:UntrustedGroupEnvelopeRow) {
                after=row.id
                val got=flow.receiveGroupEnvelope(row)
                checkAccess()
                if(got.waiting!=null) { waiting++;return }
                if(got.route!=null)stored++
                val ack=got.ack ?: return
                if(ack.status!=DmAckStatus.PENDING)return
                toAck.add(ack to flow.signGroupAck(ack))
                checkAccess()
            }
            // The page's rows in ONE commit, each row's
            // transactions savepoints of it (a row that throws is undone alone); the rows before a failure are kept and
            // acknowledged, then the failure ends the pass as before. Where this Android cannot batch: row by row.
            var failure:Throwable?=null
            val (s0,w0,a0)=Triple(stored,waiting,toAck.size)
            // The flow's monitor before the store's, the order of its own calls (receiveGroupEnvelope opens a transaction).
            val batched=try { synchronized(flow) { state.batch { for(row in page.rows) { try { take(row) } catch(e:Throwable) { failure=e;break } } } } }
                catch(e:Throwable) { stored=s0;waiting=w0;while(toAck.size>a0)toAck.removeAt(toAck.size-1);throw e } // nothing kept
            if(batched==null)for(row in page.rows)take(row)
            if(toAck.isNotEmpty()) { val (a,g)=sendGroupAcks(writer,toAck);acked+=a;gone+=g }
            failure?.let { throw it }
            if(focused!=null) { more=true;break } // the open group's page: no position in the whole queue is learned from it
            if(page.rows.size<page.limit)break
            more=n==maxPages-1
        }
        GroupReceivePass(stored,acked,gone,waiting,more)
    }
    /** A page's signed group ACKs: in one `ack_group_v2_batch` request (one by one from a server without it), each answer
     * settled; the first refusal that is not "gone" is thrown after all the others were settled. Confirmed and gone counts. */
    private fun sendGroupAcks(writer:GroupV2WriteTransport,items:List<Pair<DmGroupAck,NativeDmMessageFlow.SignedPacket>>):Pair<Int,Int> {
        val first=items.first().second
        val together=items.size>1 && items.all { it.second.device==first.device && it.second.epoch==first.epoch }
        val outcomes=if(together)writer.ackBatch(first.device,first.epoch,items.map { it.second.text to it.second.sig }) else null
        var acked=0;var gone=0;var refused:GroupV2WriteRefused?=null
        fun settle(n:Int,item:Pair<DmGroupAck,NativeDmMessageFlow.SignedPacket>) {
            val (ack,signed)=item
            val refusal=if(outcomes!=null)outcomes[n].refusal
                else try { writer.ack(signed.device,signed.epoch,signed.text,signed.sig);null } catch(e:GroupV2WriteRefused) { e.error }
            when {
                refusal==null -> { flow.settleGroupAck(ack,DmAckStatus.CONFIRMED);acked++ }
                refusal in GROUP_ACK_GONE -> { flow.settleGroupAck(ack,DmAckStatus.GONE);gone++ }
                refused==null -> refused=GroupV2WriteRefused(refusal)
            }
            checkAccess()
        }
        // The server's answers settled in one commit (no network inside it: they are all in [outcomes]).
        var failure:Throwable?=null
        val batched=if(outcomes==null)null else {
            val (a0,g0)=acked to gone
            try { synchronized(flow) { state.batch { for((n,item) in items.withIndex()) { try { settle(n,item) } catch(e:Throwable) { failure=e;break } } } } }
            catch(e:Throwable) { acked=a0;gone=g0;throw e }
        }
        if(batched==null)for((n,item) in items.withIndex())settle(n,item)
        failure?.let { throw it }
        refused?.let { throw it }
        return acked to gone
    }
    /**
     * Brings each of [groups] this device already pinned up to the server's head (a key share or a message waits for a newer
     * roster): [acceptGroupRoster] from the pinned root, [GroupRosterChain] deciding. A refused chain or a refused read leaves
     * that head as it was. Returns how many heads moved.
     */
    fun catchUpGroupRosters(groups:Set<Long>):Int=guarded {
        var moved=0
        for(group in groups.sorted().take(GROUP_CATCH_UPS)) {
            val head=state.transaction { rosterHead(group) } ?: continue
            if(head.closed)continue
            val next=try { acceptGroupRoster(group,head.root) }
                catch(_:GroupRosterRefused) { continue } catch(_:GroupV2ReadFailure) { continue } catch(_:DmV2Refusal) { continue }
            if(next.revision>head.revision)moved++
        }
        moved
    }
    /** One envelope id per (invitation, device): 16 bytes of a domain-separated digest, so retries reuse it. */
    private fun invitationEnvelopeId(invitationId:String,device:String):String =
        DmV2Wire.base64Url(java.security.MessageDigest.getInstance("SHA-256")
            .digest("SKAM-group-invite-envelope-v1\n$invitationId\n$device".toByteArray(Charsets.UTF_8)).copyOf(16))
    /**
     * This owner's `add` of [invitee] after it accepted the invitation this owner sent (§9.1): the chain is first brought up
     * to the server's head (a retry after a lost reply finds the invitee already there), then the next revision - members
     * plus the invitee, owner, administrators and info unchanged, the kept invitation as its proof - is signed by this
     * device, submitted under the server's current departure revision and pinned.
     */
    fun addGroupMember(group:Long,invitee:String):AcceptedRosterHead=guarded {
        val head=afterDepartures(group) { addGroupMemberOnce(group,invitee) }
        // The server consumed the invitation with this add: inviting the account again later (after a removal or its exit)
        // takes a new one.
        if(invitee in head.members)state.transaction { removeGroupSentInvite(group,invitee) }
        // Two-phone test 2026-10-13: the new member saw no group name until the owner's first message, because the
        // name document travels with key shares. As a new name does (setGroupInfo), this revision's key goes out at once, so
        // the member sees the name before anyone writes. A failure leaves the share to the first message, as before; a lock
        // still ends the call. Review 2026-10-13: any other failure (the network, a device without a key bundle, a ratchet
        // refusal) must not turn the committed add into an error or stop a membership pass, so only the global vault states
        // (DmMembershipFailure.GLOBAL: locked, corrupt, wrong scope, protected) end it.
        if(invitee in head.members) try { shareGroupKey(group) } catch(e:Exception) {
            if(e is VaultException && (e.code==VaultError.LOCKED || e.code==VaultError.CORRUPT || e.code==VaultError.WRONG_SCOPE ||
                e.code==VaultError.PROTECTED))throw e
            // The share is tried again on the group lane, as for a new own device.
            try { android.util.Log.w("SKAM","group add: key share later (${e.javaClass.simpleName} ${(e as? VaultException)?.code ?: ""})") } catch(_:Throwable) { }
            ownDeviceShares.putIfAbsent(group,System.currentTimeMillis())
        }
        head
    }
    private fun addGroupMemberOnce(group:Long,invitee:String):AcceptedRosterHead {
        DmProtocolPolicy.requirePeer(invitee)
        val writer=groupWriter ?: throw VaultException(VaultError.UNAVAILABLE)
        val reader=groupReader ?: throw VaultException(VaultError.UNAVAILABLE)
        val source=flow.inboxTarget()
        val root=(state.transaction { rosterHead(group) } ?: throw VaultException(VaultError.UNAVAILABLE)).root
        val head=acceptGroupRoster(group,root)
        // A retry after a lost reply finds the invitee in (its invitation may be used up already).
        if(invitee in head.members)return head
        val sent=state.transaction { groupSentInvite(group,invitee) } ?: throw VaultException(VaultError.UNAVAILABLE)
        val invitationId=sent.invite().let { invite -> try { invite.invitationId } finally { invite.bytes.fill(0) } }
        demand(head.owner==scope.account && !head.closed,VaultError.UNAVAILABLE)
        val departures=reader.roster(group,GroupRosterPin(head.revision,head.digest),head.revision).state.departureRevision
        checkAccess()
        val add=GroupRosterV2Wire.roster(scope.server,group,head.revision+1,RosterParent(head.revision,head.digest),
            SenderDevice(scope.account,source.first,source.second),
            RosterOp("add",listOf(invitee),listOf(RosterProof("invite",invitationId=invitationId))),head.owner,
            GroupRosterV2Wire.sortKeys(head.members+invitee),DeviceIdentityBuilder.time(System.currentTimeMillis()),head.admins,head.info)
        writer.submitRoster(source.first,source.second,String(add,Charsets.UTF_8),enrollment.deviceSign(GroupRosterV2Wire.ROSTER_DOMAIN,add),departures)
        checkAccess()
        return acceptGroupRoster(group,root)
    }
    /**
     * Pins the chain of a group this account was invited to, once the inviter's `add` is committed (§9.1). The root is the
     * kept invitation's genesis with the owner its revision 1 names - that revision must hash to the genesis - and the kept
     * control proves this account's own `add` ([GroupRosterChain]). Before the `add` the server lets no outsider read the
     * chain: its refusal comes through and nothing is pinned.
     */
    fun joinGroup(group:Long,invitationId:String):AcceptedRosterHead=guarded {
        val reader=groupReader ?: throw VaultException(VaultError.UNAVAILABLE)
        val invite=(state.transaction { groupInvitation(group,invitationId) } ?: throw VaultException(VaultError.UNAVAILABLE)).invite()
        val first=reader.roster(group,null,0)
        checkAccess()
        val genesis=first.revisions.firstOrNull() ?: throw GroupRosterRefused("root")
        if(genesis.revision!=1L || genesis.roster.sha256!=invite.genesis)throw GroupRosterRefused("root")
        acceptGroupRoster(group,GroupRosterRoot(invite.genesis,genesis.roster.owner),listOf(invite))
    }
    /** Pins the group of [root], a step another phone of this account sent: the chain from its root (the server's word is never
     * one), each `add` of this account checked against the cards that came with it. */
    private fun joinFromRoot(root:DmPendingRoot):AcceptedRosterHead {
        val cards=state.transaction {
            root.invitationIds.map { id -> groupInvitation(root.group,id) ?: throw VaultException(VaultError.UNAVAILABLE) }
        }.map { it.invite() }
        try { return acceptGroupRoster(root.group,GroupRosterRoot(root.genesis,root.owner),cards) } finally { cards.forEach { it.bytes.fill(0) } }
    }
    /**
     * Tells this account's other devices the root of each open group this device is in, with the cards this account joined it
     * by (a `group-member` control on the ordinary DM route to its own account), so a phone enrolled later can pin it: no server
     * answer is ever a root. Each (group, device) is told again after this account was added anew, and a week after the last
     * time (the server keeps an undelivered envelope that long, and a phone that lost the step gets it again). A device that
     * cannot be reached now is tried at the next call. One device-list read per call; at most [GROUP_MEMBER_TELLS] per call;
     * returns how many were told. A network failure or a locked or damaged vault ends the call.
     */
    fun tellOwnDevices():Int=guarded {
        val backend=recipientTransport ?: return@guarded 0
        val source=flow.inboxTarget()
        val heads=state.transaction {
            groupDirectory().entries.mapNotNull { entry -> rosterHead(entry.group)?.takeIf { head -> !head.closed &&
                head.since.containsKey(scope.account) && groupEnded(entry.group)==null && groupClosed(entry.group)==null } }
        }
        if(heads.isEmpty())return@guarded 0
        // (DmMembershipFailure.of rethrows a network failure and a locked or damaged vault.)
        val raw=try { backend.recipientDevices(scope.account) } catch(e:Exception) { DmMembershipFailure.of(e,waiting=null);return@guarded 0 }
        checkAccess()
        // A list this phone cannot accept now (a clock far apart from the new phone's) tells nobody this time.
        val listed=try { state.transaction { DmV2Recipients.verifyIn(this,raw,scope.account,registry) } }
            catch(e:Exception) { DmMembershipFailure.of(e,waiting=null);return@guarded 0 }
        val devices=listed.filter { it.device!=source.first && it.olmCurve25519!=null }.map { it.device to it.epoch }
        listed.forEach { it.olmCurve25519?.fill(0) }
        val at=System.currentTimeMillis()
        var told=0
        for((device,epoch) in devices) for(head in heads) {
            if(told>=GROUP_MEMBER_TELLS)return@guarded told
            val since=head.since.getValue(scope.account)
            val last=state.transaction { groupMemberTold(head.group,device,epoch) }?.takeIf { it.since>=since }
            // Not again within a week of the last word, nor while this clock is behind it: each word's time is then later than the
            // last one's by a week at least, so no two words are ever the same bytes.
            if(last!=null && at-last.at<GROUP_TELL_AGAIN_MS)continue
            // A first word carries the time this membership began, a word again the time a week after the last one: every try of
            // the same word gives the same bytes (and envelope), and each new word is a new envelope.
            val payload=memberControl(head,source,last?.let { DeviceIdentityBuilder.time(it.at+GROUP_TELL_AGAIN_MS) }) ?: continue
            val envelopeId=memberEnvelopeId(device,epoch,DeviceIdentity.sha256Hex(payload))
            try {
                flow.prepareMemberTo(device,payload,envelopeId) { raw }
                checkAccess()
                flow.sendPrepared(envelopeId)
                checkAccess()
            } catch(e:Exception) {
                // Not now for this device (revoked meanwhile, no key left to open a session, a refusal): its other groups wait.
                DmMembershipFailure.of(e,waiting=null);break
            } finally { payload.fill(0) }
            // The next tell (a week on, or after a new add) is a new envelope: this one's exact bytes are not needed any more.
            state.transaction { putGroupMemberTold(head.group,device,epoch,DmMemberTold(since,at));forgetPreparedPacket(envelopeId) }
            told++
            // Emulators 2026-11-04: a phone linked by QR showed its groups as «…» until someone wrote there - the name document
            // travels with key shares. As for a new member (addGroupMember), this device's key is to go out to the new device;
            // the group route lists a device a moment after its first keys, so the lane sends it ([retryOwnDeviceShares]).
            if(last==null)ownDeviceShares.putIfAbsent(head.group,at)
        }
        told
    }
    /** Groups whose key is to go out to a newly told device of this account, with when it was first due (memory only). */
    private val ownDeviceShares=java.util.concurrent.ConcurrentHashMap<Long,Long>()
    /** When each was last tried: one try a group every 20 s at most (the lane may pass more often). */
    private val ownShareTried=java.util.concurrent.ConcurrentHashMap<Long,Long>()
    /** The group lane's side work: each such group's key shared once the group route lists the new device (§7.2, as after an
     * add); given up after [OWN_SHARE_MS] - the first message there carries it anyway. Only the global vault states end it. */
    fun retryOwnDeviceShares():Int {
        var shared=0
        val now=System.currentTimeMillis()
        for((group,since) in ownDeviceShares.entries.toList()) {
            if(now-since>OWN_SHARE_MS) { ownDeviceShares.remove(group,since);ownShareTried.remove(group);continue }
            if(now-(ownShareTried[group] ?: 0L)<20_000)continue
            ownShareTried[group]=now
            try { shareGroupKey(group);ownDeviceShares.remove(group,since);ownShareTried.remove(group);shared++ } catch(e:Exception) {
                if(e is VaultException && (e.code==VaultError.LOCKED || e.code==VaultError.CORRUPT || e.code==VaultError.WRONG_SCOPE ||
                    e.code==VaultError.PROTECTED))throw e
            }
        }
        return shared
    }
    /** The `group-member` control for [head] from this device at [issued] (null: the time of the revision this membership
     * began at): the group's root and, for each `add` of this account in the pinned chain, the card that add named. Null when a
     * card is not kept here or there are more than [GroupRosterV2Wire.MAX_MEMBER_INVITATIONS]: the other device could not check
     * those adds. */
    private fun memberControl(head:AcceptedRosterHead,source:Pair<String,Long>,issued:String?):ByteArray? {
        val (cards,time)=state.transaction {
            val named=ArrayList<String>()
            for(revision in 1..head.revision) {
                val roster=storedRoster(head.group,revision)
                try {
                    val i=roster.op.subject.indexOf(scope.account)
                    if(roster.op.kind=="add" && i>=0)named.add(roster.op.proofs.getOrNull(i)?.invitationId ?: return@transaction null)
                } finally { roster.bytes.fill(0) }
            }
            if(named.size>GroupRosterV2Wire.MAX_MEMBER_INVITATIONS)return@transaction null
            val cards=named.map { id -> groupInvitation(head.group,id)?.control ?: return@transaction null }
            cards to (issued ?: storedRoster(head.group,head.since.getValue(scope.account)).let { began ->
                try { began.issued } finally { began.bytes.fill(0) } })
        } ?: return null
        val bytes=cards.map { it.toByteArray(Charsets.UTF_8) }
        return try {
            GroupRosterV2Wire.memberControl(scope.server,head.group,SenderDevice(scope.account,source.first,source.second),
                head.root.digest,head.root.owner,bytes,time)
        } catch(_:DeviceIdentityException) { null } finally { bytes.forEach { it.fill(0) } }
    }
    private fun NativeDmTx.storedRoster(group:Long,revision:Long):GroupRoster {
        val stored=rosterRevision(group,revision) ?: throw VaultException(VaultError.CORRUPT)
        return try { GroupRosterV2Wire.parseRoster(stored.text.toByteArray(Charsets.UTF_8)) }
        catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) }
    }
    private fun memberEnvelopeId(device:String,epoch:Long,digest:String):String =
        DmV2Wire.base64Url(java.security.MessageDigest.getInstance("SHA-256")
            .digest("SKAM-group-member-envelope-v1\n$device\n$epoch\n$digest".toByteArray(Charsets.UTF_8)).copyOf(16))
    /** The kept acceptance of one invitation, or null: what an invitation card shows. */
    fun groupInvitation(group:Long,invitationId:String):DmGroupInvitation?=guarded { state.transaction { groupInvitation(group,invitationId) } }
    // ---------- v2 profile photos ----------
    data class ProfileTells(val told:Int,val finished:Boolean)
    /** One look at everyone a card goes to: this account's other devices first, then its added contacts page by page. */
    /** One account a look tells: whether its card carries the photo and the gift profile. */
    private data class ProfileTarget(val account:String,val photo:Boolean,val gift:Boolean) {
        val variant get()=(if(photo)ProfileTold.PHOTO else 0) or (if(gift)ProfileTold.GIFT else 0)
    }
    /** One look at everyone for [issued]: [targets] read at its start. */
    private class ProfileSweep(val issued:String) { var ownDone=false;var targets:List<ProfileTarget>?=null;var at=0
        /** Only the people the photo is for whom no look reached yet ([newPhotoPeers]): the full look keeps its own time. */
        var fresh=false
        /** Of such a look: those not reached now (no connection yet, a refusal), tried again a minute on, [PHOTO_PEER_RETRIES] times. */
        val failed=LinkedHashSet<ProfileTarget>();var retries=0 }
    @Volatile private var profileSweep:ProfileSweep?=null
    /** The accounts [newPhotoPeers] already sent a look for, for the card issued at [Pair.first] (memory only). */
    @Volatile private var photoPeersTried:Pair<String,HashSet<String>>?=null
    /** When [photoPeersDue] last looked (memory only). */
    @Volatile private var photoPeersChecked=0L
    /** When this phone opened an Olm session for a card in the last hour: each takes a one-time key of the contact's device and
     * one of this account's hourly bundle requests, which its own messages need too ([PROFILE_NEW_SESSIONS] an hour). */
    private val profileSessions=java.util.ArrayDeque<Long>()
    /** This account's new profile photo card ([photo] null: no photo), set later than the last one even when this clock went
     * back; the group lane then tells this account's contacts and other devices. */
    fun setOwnProfile(photo:GroupPhoto?):ProfileCard=guarded { state.transaction { val current=ownProfile();putNextOwnProfile { ProfileCard(photo,it,current?.gift,current?.frame) } } }
    /** This account's avatar frame (null: none), told in its card like the photo; the same again changes nothing. */
    fun setOwnFrame(frame:String?):ProfileCard?=guarded {
        frame?.let { demand(GroupRosterV2Wire.FRAME.matches(it),VaultError.INVALID) }
        state.transaction {
            val current=ownProfile()
            if((current?.frame)==frame)return@transaction current
            putNextOwnProfile { ProfileCard(current?.photo,it,current?.gift,frame) }
        }
    }
    /** The frame each of [peers] (this account among them) names in its newest card here (null: none); no card: absent. */
    fun profileFrames(peers:List<String>):Map<String,String?> = guarded {
        demand(peers.size<=200,VaultError.INVALID)
        state.transaction { peers.distinct().mapNotNull { p -> profileCardIn(p)?.let { p to it.frame } }.toMap() }
    }
    /** This account's new gift profile — the receiving addresses it chose (none: gifts off), signed by its key and set later
     * than the one this phone holds; the group lane then tells it, in the encrypted card, to this account's added contacts
     * and other devices only. The same profile again changes nothing. */
    fun setOwnGift(gift:GiftProfile):ProfileCard=guarded {
        demand(GiftProfiles.valid(gift,scope.account),VaultError.INVALID)
        state.transaction {
            val current=ownProfile()
            if(current!=null && current.gift==gift)return@transaction current
            demand(GiftProfiles.newer(current?.gift,gift,scope.account)==gift,VaultError.INVALID)
            putNextOwnProfile { ProfileCard(current?.photo,it,gift,current?.frame) }
        }
    }
    /** The next own card at a time later than the last one's, even when this clock went back. */
    private fun NativeDmTx.putNextOwnProfile(card:(String)->ProfileCard):ProfileCard {
        var at=System.currentTimeMillis()
        ownProfile()?.let { old -> val last=java.time.Instant.parse(old.issued).toEpochMilli();if(at<last+1000)at=last+1000 }
        return card(DeviceIdentityBuilder.time(at)).also { putOwnProfile(it) }
    }
    /**
     * Tells this account's current card to the devices that do not have it from this phone: this account's other devices first,
     * then each added contact's; [PROFILE_PEERS] accounts (one device-list read each), at most [PROFILE_TELLS] envelopes and,
     * across calls, [PROFILE_NEW_SESSIONS] new sessions an hour, going on where the last call stopped (the group lane calls at
     * most once a minute: this account's own messages keep the server's request budget). Quiet: no envelope wakes a closed app.
     * A device told this card is told it once more a week on (the server keeps an undelivered envelope that long), then not
     * again. A finished look is kept; the next one starts [PROFILE_SWEEP_MS] later, at a new card, or after a contact was added
     * (that mark is kept in the vault). An account whose devices cannot be read or reached now waits for the next look; a
     * network failure or a locked or damaged vault ends the call.
     */
    fun tellProfiles():ProfileTells=guarded {
        var card=state.transaction { ownProfile() } ?: return@guarded ProfileTells(0,true)
        val backend=recipientTransport ?: return@guarded ProfileTells(0,true)
        val now=System.currentTimeMillis()
        val sweep=profileSweep?.takeIf { it.issued==card.issued } ?: run {
            val (last,asked)=state.transaction { profileSwept() to profileAsked() }
            if(!asked && last!=null && last.first==card.issued && now>=last.second && now-last.second<PROFILE_SWEEP_MS) {
                // Someone the
                // photo is for since that look - a chat begun after it - is told now, not up to [PROFILE_SWEEP_MS] later.
                val fresh=newPhotoPeers(card)
                if(fresh.isEmpty())return@guarded ProfileTells(0,true)
                return@run ProfileSweep(card.issued).also { it.targets=fresh;it.ownDone=true;it.fresh=true;profileSweep=it }
            }
            // Taken as the look begins: an add while it runs asks for the next one.
            if(asked)state.transaction { putProfileAsked(false) }
            // Someone whose card must now carry the photo or no longer carry it was told this card the other
            // way - a receiving phone ignores another photo at the same time, so the card is issued again (told to all anew).
            val targets=profileTargets(card)
            if(profileVariantChanged(card,targets))
                card=state.transaction { val c=ownProfile() ?: card;putNextOwnProfile { ProfileCard(c.photo,it,c.gift,c.frame) } }
            ProfileSweep(card.issued).also { it.targets=targets;profileSweep=it }
        }
        val source=flow.inboxTarget()
        // This account's other devices and its first contacts in one call.
        val own=!sweep.ownDone
        val targets=sweep.targets ?: profileTargets(card).also { sweep.targets=it }
        val slice=targets.subList(minOf(sweep.at,targets.size),minOf(sweep.at+PROFILE_PEERS,targets.size))
        val next=sweep.at+slice.size
        val accounts=if(own)listOf(ProfileTarget(scope.account,true,true))+slice else slice
        var told=0
        for(target in accounts) {
            val account=target.account;val variant=target.variant
            if(sweep.fresh)sweep.failed.remove(target)
            // The photo to the chosen people only, the gift profile (receiving addresses) to added contacts
            // and the account's own devices only.
            val sent=card.copy(photo=if(target.photo)card.photo else null,gift=if(target.gift)card.gift else null)
            // (DmMembershipFailure.of rethrows a network failure and a locked or damaged vault.)
            val raw=try { backend.recipientDevices(account) } catch(e:Exception) { if(sweep.fresh)sweep.failed.add(target);DmMembershipFailure.of(e,waiting=null);continue }
            checkAccess()
            val listed=try { state.transaction { DmV2Recipients.verifyIn(this,raw,account,registry) } }
                catch(e:Exception) { DmMembershipFailure.of(e,waiting=null);continue }
            val devices=try {
                listed.filter { it.olmCurve25519!=null && !(account==scope.account && it.device==source.first) }
                    .map { Triple(it.device,it.epoch,flow.hasSessionWith(account,it)) }
            } finally { listed.forEach { it.olmCurve25519?.fill(0) } }
            for((device,epoch,session) in devices) {
                val last=state.transaction { profileTold(account,device,epoch) }?.takeIf { it.issued==card.issued && it.variant==variant }
                // Told this card already: once more a week on, never while this clock is behind the last time, and not a third
                // time (each telling stays as records on the receiving phone).
                if(last!=null && (last.times>=2 || now<last.at || now-last.at<PROFILE_TELL_AGAIN_MS))continue
                // The rest waits for the next call (the devices told by then are skipped).
                if(told>=PROFILE_TELLS)return@guarded ProfileTells(told,false)
                if(!session) {
                    while(profileSessions.isNotEmpty() && (now-profileSessions.peekFirst()>=3_600_000L || now<profileSessions.peekFirst()))
                        profileSessions.pollFirst()
                    if(profileSessions.size>=PROFILE_NEW_SESSIONS)return@guarded ProfileTells(told,false)
                    profileSessions.addLast(now)
                }
                val payload=GroupRosterV2Wire.profileControl(GroupRosterV2Wire.ProfileControl(scope.server,
                    SenderDevice(scope.account,source.first,source.second),account,sent.photo,sent.issued,sent.gift,sent.frame))
                // Each telling of a card to a device is its own envelope, the same one again on a retry: the first by the card, a
                // later one by the time of the last.
                val envelopeId=profileEnvelopeId(account,device,epoch,DeviceIdentity.sha256Hex(payload),last?.at ?: 0)
                try {
                    flow.prepareProfileTo(account,device,payload,envelopeId) { raw }
                    checkAccess()
                    flow.sendPrepared(envelopeId,quiet=true)
                    checkAccess()
                } catch(e:Exception) {
                    // Not now for this device (revoked meanwhile, no key left to open a session, a refusal): the account's
                    // other devices wait too.
                    if(sweep.fresh)sweep.failed.add(target)
                    DmMembershipFailure.of(e,waiting=null);break
                } finally { payload.fill(0) }
                state.transaction { putProfileTold(account,device,epoch,ProfileTold(card.issued,now,(last?.times ?: 0)+1,variant));forgetPreparedPacket(envelopeId)
                    if(account!=scope.account && card.photo!=null) { if(sent.photo!=null)putProfileShown(account,card.issued) else putProfileBare(account,card.issued) } }
                told++
            }
        }
        sweep.ownDone=true
        sweep.at=next
        if(next<targets.size)return@guarded ProfileTells(told,false)
        if(sweep.fresh) {
            // Emulators 2026-11-04: the first try ran before the connection was up («нет соединения») and nobody tried again.
            if(sweep.failed.isNotEmpty() && sweep.retries<PHOTO_PEER_RETRIES) {
                sweep.targets=sweep.failed.toList();sweep.failed.clear();sweep.at=0;sweep.retries++
                return@guarded ProfileTells(told,false)
            }
            profileSweep=null
            return@guarded ProfileTells(told,true)
        }
        profileSweep=null
        // A contact added during this look may have been passed: then the next call looks again.
        val again=state.transaction { if(ownProfile()?.issued==card.issued)putProfileSwept(card.issued,now);profileAsked() }
        ProfileTells(told,!again)
    }
    /**
     * Links without the internet: this device's link key half (LinkKeyWire) to each device of
     * [peers] - the contacts someone chose a direct way for, and those whose half came and is not answered yet. Made once a
     * device pair, told once (again when that device made the pair anew: NativeDmMessageFlow resets it). Quiet; at most
     * [LINK_PEERS] accounts a call. A device that cannot be reached now waits for the next call; a network failure or a locked or
     * damaged vault ends the call. How many halves went.
     */
    /** [wake]: the other phone is woken for it (a proposal its person is asked about); an answer goes quietly. */
    fun tellLinks(peers:Collection<String>,wake:Boolean=false):Int=guarded {
        val backend=recipientTransport ?: return@guarded 0
        val source=flow.inboxTarget()
        var told=0
        for(peer in peers.distinct().filter { it!=scope.account }.take(LINK_PEERS)) {
            val raw=try { backend.recipientDevices(peer) } catch(e:Exception) { android.util.Log.i("SKAMLINK","tell: devices ${e.javaClass.simpleName} ${e.message}");DmMembershipFailure.of(e,waiting=null);continue }
            checkAccess()
            val listed=try { state.transaction { DmV2Recipients.verifyIn(this,raw,peer,registry) } }
                catch(e:Exception) { DmMembershipFailure.of(e,waiting=null);continue }
            val devices=try { listed.filter { it.olmCurve25519!=null }.map { it.device to it.epoch } }
                finally { listed.forEach { it.olmCurve25519?.fill(0) } }
            for((device,epoch) in devices) {
                // This device's half for that one: made now when there is none; nothing when it was told already. With it, what
                // the envelope answers: the other device's half as kept here (a new pair of theirs is a new envelope, not a
                // duplicate of the first answer; the same call again is the same envelope).
                val (half,answers)=state.transaction {
                    val list=linkHalves(peer).toMutableList()
                    try {
                        val i=list.indexOfFirst { it.device==device }
                        val h=list.getOrNull(i)
                        when {
                            h!=null && h.toldAt>0 -> null
                            h!=null -> h.mine.copyOf() to (h.theirs?.let { DeviceIdentity.sha256Hex(it) } ?: "")
                            list.size>=NativeLinkPairs.MAX_DEVICES -> null
                            else -> ByteArray(32).also { java.security.SecureRandom().nextBytes(it)
                                list.add(LinkHalves(device,it.copyOf(),null,0L));putLinkHalves(peer,list) } to ""
                        }
                    } finally { list.forEach { it.wipe() } }
                } ?: continue
                // The way this phone's person chose for that contact goes with the half (the other side offers it as an invitation).
                val (mode,since)=state.transaction { linkMode(peer) to linkModeSince(peer) }
                val way=when(mode) { 2L->"bluetooth";3L->"wifi";else->"auto" }
                val payload=try { LinkKeyWire.control(LinkKeyWire.Control(scope.server,SenderDevice(scope.account,source.first,source.second),
                    peer,device,DmV2Wire.base64Url(half),way)) } finally { half.fill(0) }
                val envelopeId=DmV2Wire.base64Url(java.security.MessageDigest.getInstance("SHA-256")
                    .digest("SKAM-link-envelope-v3\n$peer\n$device\n$epoch\n${DeviceIdentity.sha256Hex(payload)}\n$answers\n$since".toByteArray(Charsets.UTF_8)).copyOf(16))
                try {
                    flow.prepareLinkTo(peer,device,payload,envelopeId) { raw }
                    checkAccess()
                    flow.sendPrepared(envelopeId,quiet=!wake)
                    checkAccess()
                } catch(e:Exception) { android.util.Log.i("SKAMLINK","tell: send ${e.javaClass.simpleName} ${(e as? VaultException)?.code} ${e.message}");DmMembershipFailure.of(e,waiting=null);continue } finally { payload.fill(0) }
                val now=System.currentTimeMillis()
                state.transaction {
                    val list=linkHalves(peer).toMutableList()
                    try {
                        val i=list.indexOfFirst { it.device==device }
                        if(i>=0) { val h=list[i];list[i]=LinkHalves(h.device,h.mine.copyOf(),h.theirs?.copyOf(),maxOf(1L,now));putLinkHalves(peer,list) }
                        forgetPreparedPacket(envelopeId)
                    } finally { list.forEach { it.wipe() } }
                }
                told++
            }
        }
        told
    }
    /** The pair keys of this device with each device of [peers] whose half came (both halves known): what the direct link
     * proves a contact with (link/LinkProof). Keyed by (account, device). */
    fun linkKeys(peers:Collection<String>):Map<Pair<String,String>,ByteArray> = guarded {
        state.transaction {
            val out=LinkedHashMap<Pair<String,String>,ByteArray>()
            for(peer in peers.distinct().filter { it!=scope.account }.take(2000)) {
                val list=linkHalves(peer)
                try { for(h in list) { val t=h.theirs ?: continue;out[peer to h.device]=com.skammessenger.link.LinkProof.pairKey(h.mine,t) } }
                finally { list.forEach { it.wipe() } }
            }
            out
        }
    }
    /** This device's halves for the contacts with a direct way
     * chosen whose half came, sealed for one connection (LinkProof.answer) - the not yet told ones first, at most
     * [LINK_ANSWERS]. The contact's phone opens the one made for it and has the pair whole without the server. */
    fun linkAnswers(peers:Collection<String>,role:Int,transcript:ByteArray):List<ByteArray> = guarded {
        state.transaction {
            val owed=ArrayList<ByteArray>();val told=ArrayList<ByteArray>()
            for(peer in peers.distinct().filter { it!=scope.account }.take(2000)) {
                if(linkMode(peer) !in 2L..4L)continue
                val list=linkHalves(peer)
                try { for(h in list) { val t=h.theirs ?: continue;(if(h.toldAt==0L)owed else told).add(com.skammessenger.link.LinkProof.answer(h.mine,t,role,transcript)) } }
                finally { list.forEach { it.wipe() } }
            }
            (owed+told).take(LINK_ANSWERS)
        }
    }
    /** The halves a contact's phone handed over the link ([entries], its [role]) for this device's halves it has not answered:
     * kept as that device's, so the pair is whole (the server's answer, when it comes, is the same half). How many were kept. */
    fun takeLinkAnswers(peers:Collection<String>,role:Int,transcript:ByteArray,entries:List<ByteArray>):Int = guarded {
        if(entries.isEmpty())return@guarded 0
        state.transaction {
            var kept=0
            for(peer in peers.distinct().filter { it!=scope.account }.take(2000)) {
                val list=linkHalves(peer).toMutableList();val gone=ArrayList<LinkHalves>()
                try {
                    var changed=false
                    for(i in list.indices) {
                        val h=list[i];if(h.theirs!=null || h.toldAt==0L)continue
                        val half=entries.firstNotNullOfOrNull { com.skammessenger.link.LinkProof.openAnswer(it,h.mine,role,transcript) } ?: continue
                        list[i]=LinkHalves(h.device,h.mine.copyOf(),half,h.toldAt);gone.add(h);changed=true;kept++
                    }
                    if(changed)putLinkHalves(peer,list)
                } finally { list.forEach { it.wipe() };gone.forEach { it.wipe() } }
            }
            kept
        }
    }
    /** A pair made in person - [peer]'s device [device] and the two halves the phones
     * traded over the link under the code - kept, with a direct way for that contact: its own when it is Bluetooth or Wi-Fi,
     * else Bluetooth. A proposal waiting from it is settled. The way kept (2 Bluetooth, 3 Wi-Fi). */
    fun keepLinkPair(peer:String,device:String,mine:ByteArray,theirs:ByteArray):Long = guarded {
        demand(peer!=scope.account && mine.size==32 && theirs.size==32,VaultError.INVALID)
        state.transaction {
            val now=System.currentTimeMillis()
            val mode=linkMode(peer).takeIf { it==2L || it==3L } ?: 2L
            if(linkMode(peer)!=mode)putLinkMode(peer,mode,now)
            putLinkInvite(peer,null)
            val list=linkHalves(peer).toMutableList();val gone=ArrayList<LinkHalves>()
            try {
                val next=LinkHalves(device,mine.copyOf(),theirs.copyOf(),now)
                val i=list.indexOfFirst { it.device==device }
                if(i>=0) { gone.add(list[i]);list[i]=next } else { demand(list.size<NativeLinkPairs.MAX_DEVICES,VaultError.INVALID);list.add(next) }
                putLinkHalves(peer,list)
            } finally { list.forEach { it.wipe() };gone.forEach { it.wipe() } }
            mode
        }
    }
    /** This account and this device, as a pair made in person names them to the other phone. */
    fun linkSelf():Pair<String,String> = guarded { scope.account to flow.inboxTarget().first }
    /** Whether a contact with a direct way chosen has this device's half and has not answered it yet: the link runs for it, so
     * the answer can come over it. */
    fun linksWaiting(peers:Collection<String>):Boolean = guarded {
        state.transaction {
            peers.distinct().filter { it!=scope.account }.take(2000).any { p -> linkMode(p) in 2L..4L &&
                linkHalves(p).let { list -> try { list.any { it.theirs==null && it.toldAt>0L } } finally { list.forEach { it.wipe() } } } }
        }
    }
    /** The contacts whose link half came and this device has not answered (NativeDmMessageFlow keeps it, [tellLinks] answers). */
    fun linksOwed(peers:Collection<String>):List<String> = guarded {
        state.transaction { peers.distinct().filter { p -> val list=linkHalves(p);try { list.any { it.theirs!=null && it.toldAt==0L } } finally { list.forEach { it.wipe() } } } }
    }
    /** The accounts a look tells - the chosen audience with the card, then everyone outside it who had the
     * photo from this phone (the added contacts had it before the choice existed) with the card without it. */
    private fun profileTargets(card:ProfileCard):List<ProfileTarget> {
        // A card another phone of this account issued is told onward by that phone (its own choice); here only own devices.
        if(state.transaction { ownProfileForeign() }==card.issued)return emptyList()
        val audience=state.transaction { photoAudience() }
        val added=LinkedHashSet<String>();val chatted=LinkedHashSet<String>()
        var after:String?=null;var pages=0
        do { val p=contacts(after,100);p.contacts.forEach { if(it.added)added.add(it.peer) };after=p.nextRecordId } while(after!=null && ++pages<100)
        after=null;pages=0
        do { val p=chats(after,100);p.chats.forEach { chatted.add(it.peer) };after=p.nextRecordId } while(after!=null && ++pages<100)
        added.remove(scope.account);chatted.remove(scope.account)
        val everyone=LinkedHashSet(added).apply { addAll(chatted) }
        val chosen:Set<String> = when(audience.mode) {
            PhotoAudience.ALL -> everyone
            PhotoAudience.EXCEPT -> everyone.filterNotTo(LinkedHashSet()) { it in audience.except }
            else -> added
        }
        val outside=LinkedHashSet(everyone).apply { addAll(audience.except);removeAll(chosen) }
        val withdraw=state.transaction { outside.filter { it in added || profileShown(it)!=null } }
        return chosen.map { ProfileTarget(it,true,it in added) }+withdraw.map { ProfileTarget(it,false,it in added) }
    }
    /** Whether a profile look should run for someone the photo is for whom no look told it yet (a new chat): the DM lanes ask
     * after a new message, at most every [PHOTO_PEERS_CHECK_MS], from this phone's own records only. */
    fun photoPeersDue():Boolean=guarded {
        val now=System.currentTimeMillis()
        if(now in photoPeersChecked until photoPeersChecked+PHOTO_PEERS_CHECK_MS)return@guarded false
        photoPeersChecked=now
        val card=state.transaction { ownProfile() }?.takeIf { it.photo!=null } ?: return@guarded false
        val tried=photoPeersTried?.takeIf { it.first==card.issued }?.second.orEmpty()
        val candidates=profileTargets(card).filter { t -> t.photo && t.account!=scope.account && t.account !in tried }
        candidates.isNotEmpty() && state.transaction { candidates.any { t -> profileShown(t.account)!=card.issued && profileBare(t.account)!=card.issued } }
    }
    /** The people [card]'s photo is for whom no look told it, with or without the photo - a chat begun after the last look.
     * Each once per card in this run of the app: one whose phones cannot be reached now waits for the next full look. */
    private fun newPhotoPeers(card:ProfileCard):List<ProfileTarget> {
        if(card.photo==null)return emptyList()
        val tried=photoPeersTried?.takeIf { it.first==card.issued }?.second ?: HashSet<String>().also { photoPeersTried=card.issued to it }
        val candidates=profileTargets(card).filter { t -> t.photo && t.account!=scope.account && t.account !in tried }
        val fresh=if(candidates.isEmpty())emptyList()
            else state.transaction { candidates.filter { t -> profileShown(t.account)!=card.issued && profileBare(t.account)!=card.issued } }
        fresh.forEach { tried.add(it.account) }
        return fresh
    }
    /** Whether someone was told [card] with the photo and must now not have it, or without it and must now have it. */
    private fun profileVariantChanged(card:ProfileCard,targets:List<ProfileTarget>):Boolean {
        if(card.photo==null)return false
        return state.transaction { targets.any { t -> if(t.photo)profileBare(t.account)==card.issued else profileShown(t.account)==card.issued } }
    }
    /** Who gets the photo from this phone. */
    fun photoAudience():PhotoAudience=guarded { state.transaction { photoAudience() } }
    /** A new choice: kept, and the card issued again so everyone is told anew (those outside it get it without the photo). */
    fun setPhotoAudience(a:PhotoAudience):Boolean=guarded {
        val next=a.copy(except=a.except.distinct().sorted())
        val changed=state.transaction {
            if(photoAudience()==next)return@transaction false
            putPhotoAudience(next)
            ownProfile()?.let { c -> putNextOwnProfile { ProfileCard(c.photo,it,c.gift,c.frame) } }
            true
        }
        if(changed)profileSweep=null
        changed
    }
    /** Everyone the choice is about: the added contacts and everyone with a chat (never this account). */
    fun photoPeople():List<String> = guarded {
        val out=LinkedHashSet<String>()
        var after:String?=null;var pages=0
        do { val p=contacts(after,100);p.contacts.forEach { if(it.added)out.add(it.peer) };after=p.nextRecordId } while(after!=null && ++pages<100)
        after=null;pages=0
        do { val p=chats(after,100);p.chats.forEach { out.add(it.peer) };after=p.nextRecordId } while(after!=null && ++pages<100)
        out.remove(scope.account);out.toList()
    }
    private fun profileEnvelopeId(peer:String,device:String,epoch:Long,digest:String,last:Long):String =
        DmV2Wire.base64Url(java.security.MessageDigest.getInstance("SHA-256")
            .digest("SKAM-profile-envelope-v1\n$peer\n$device\n$epoch\n$digest\n$last".toByteArray(Charsets.UTF_8)).copyOf(16))
    /** An added contact gets this account's card at the next look. */
    private fun profileAdded(work:NativeContactPermissionWork):NativeContactPermissionWork {
        // A removed contact too: with «Мои контакты» its photo is taken back at the next look.
        if(work.stage=="APPLIED")state.transaction { putProfileAsked(true) }
        return work
    }
    /** The photo each of [peers] (this account among them) names in its newest card here (null: none); a peer without a card
     * here is absent. */
    fun profilePhotos(peers:List<String>):Map<String,GroupPhoto?> = guarded {
        demand(peers.size<=200,VaultError.INVALID)
        state.transaction { peers.distinct().mapNotNull { p -> profileCardIn(p)?.let { p to it.photo } }.toMap() }
    }
    private fun NativeDmTx.profileCardIn(peer:String):ProfileCard? = if(peer==scope.account)ownProfile() else peerProfile(peer)
    /** The gift profile each of [peers] (this account among them) gives in its newest card here (null: no gifts); a peer without
     * a card here is absent. A contact's was checked against its key when its card came. */
    fun giftProfiles(peers:List<String>):Map<String,GiftProfile?> = guarded {
        demand(peers.size<=200,VaultError.INVALID)
        state.transaction { peers.distinct().mapNotNull { p -> profileCardIn(p)?.let { p to it.gift } }.toMap() }
    }
    /** The decrypted photo kept for [peer] when it is the photo its newest card names, or null (a kept older one goes). */
    fun profilePhotoBytes(peer:String):ByteArray? = guarded({ it?.fill(0) }) {
        state.transaction {
            val photo=profileCardIn(peer)?.photo
            val kept=keptPeerPhoto(peer) ?: return@transaction null
            if(photo!=null && kept.first==photo.id)kept.second else { kept.second.fill(0);removeKeptPeerPhoto(peer);null }
        }
    }
    /** Keeps the decrypted photo of [peer] (or of this account) when it is the photo its newest card names: the same id and
     * size and a JPEG start. */
    fun putProfilePhotoBytes(peer:String,id:String,bytes:ByteArray)=guarded {
        state.transaction {
            val photo=profileCardIn(peer)?.photo ?: throw VaultException(VaultError.UNAVAILABLE)
            demand(photo.id==id && bytes.size.toLong()==photo.bytes && bytes.size>=3 && bytes[0]==0xFF.toByte() &&
                bytes[1]==0xD8.toByte() && bytes[2]==0xFF.toByte(),VaultError.INVALID)
            putKeptPeerPhoto(peer,id,bytes)
        }
    }
    // ---------- v2 attachments kept on the phone ----------
    /** The vault's name of attachment [id] of this account: under its namespace anchor, so another account in this slot never
     * reads it. */
    private fun mediaName(id:String):String {
        demand(MEDIA_ID.matches(id),VaultError.INVALID)
        val ns=namespace ?: throw VaultException(VaultError.UNAVAILABLE)
        return "dm2-media:"+ns.id+":"+id
    }
    /** How much this account keeps: bytes of boxes and their count; past either the oldest go first. Tests set it lower. */
    @Volatile internal var keptMediaCap:Pair<Long,Int> = KEPT_MEDIA_MAX_BYTES to NativeKeptMediaIndex.MAX_ENTRIES
    /** Keeps attachment [id]'s encrypted box as uploaded or downloaded (sealed with its own key; in the vault padded and sealed
     * again with this slot's media key, NativeHistoryStore.storeMedia), indexed so the account's total stays within
     * [keptMediaCap]: the oldest kept boxes go first. One already kept changes nothing. */
    fun keepMedia(id:String,kind:String,box:ByteArray)=guarded {
        val (maxBytes,maxCount)=keptMediaCap
        demand(kind in MEDIA_KINDS && box.size in 41..MEDIA_MAX_BOX,VaultError.INVALID);demand(box.size<=maxBytes,VaultError.FULL)
        val name=mediaName(id)
        // The index first, with room made: a crash later leaves at most an entry whose box is missing (read as none).
        val evicted=state.transaction {
            val now=keptMediaIndex()
            if(now.any { it.id==id })return@transaction null
            val keep=ArrayDeque(now);var total=keep.sumOf { it.size.toLong() };val gone=ArrayList<String>()
            while(keep.isNotEmpty() && (total+box.size>maxBytes || keep.size+1>maxCount)) { val old=keep.removeFirst();total-=old.size;gone.add(old.id) }
            putKeptMediaIndex(keep+KeptMediaEntry(id,box.size,System.currentTimeMillis()));gone
        } ?: return@guarded
        for(old in evicted) history.deleteMedia(session,scope,mediaName(old))
        try { history.storeMedia(session,scope,name,"skam-box/"+kind,box) }
        catch(e:Throwable) { try { dropKeptMedia(id) } catch(_:Throwable) {};throw e }
        Unit
    }
    private fun dropKeptMedia(id:String) = state.transaction {
        val now=keptMediaIndex();if(now.any { it.id==id })putKeptMediaIndex(now.filter { it.id!=id })
    }
    /** The kept box of attachment [id], or null (never kept on this phone, or its file is gone: then its entry goes too). */
    fun keptMedia(id:String):ByteArray? = guarded({ it?.fill(0) }) {
        val name=mediaName(id)
        try { history.readMedia(session,scope,name) } catch(e:VaultException) {
            if(e.code!=VaultError.UNAVAILABLE)throw e
            dropKeptMedia(id);null
        }
    }
    /** Whether this phone keeps attachment [id] (from the index: nothing is read). */
    fun hasKeptMedia(id:String):Boolean = guarded { mediaName(id);state.transaction { keptMediaIndex().any { it.id==id } } }
    /** Forgets attachment [id] (a copy that does not open): its entry and its box; false when none was kept. */
    fun forgetMedia(id:String):Boolean = guarded {
        val name=mediaName(id);dropKeptMedia(id);history.deleteMedia(session,scope,name)
    }
    /** Forgets every kept attachment of this account; how many there were. */
    fun clearKeptMedia():Int = guarded {
        val all=state.transaction { keptMediaIndex().also { putKeptMediaIndex(emptyList()) } }
        for(entry in all) history.deleteMedia(session,scope,mediaName(entry.id))
        all.size
    }
    // ---------- the page's outbox of v2 sends across restarts (2026-10-08: as in v1, an unfinished send survives closing) ----------
    /** The vault's name of an outbox part: never in the kept-media index (no cap takes a box that waits to be sent). */
    private fun outboxName(part:String):String {
        demand(MEDIA_ID.matches(part),VaultError.INVALID)
        val ns=namespace ?: throw VaultException(VaultError.UNAVAILABLE)
        return "dm2-outbox:"+ns.id+":"+part
    }
    fun keepOutboxPart(part:String,box:ByteArray)=guarded {
        demand(box.size in 41..MEDIA_MAX_BOX,VaultError.INVALID)
        history.storeMedia(session,scope,outboxName(part),"skam-box/outbox",box);Unit
    }
    fun outboxPart(part:String):ByteArray? = guarded({ it?.fill(0) }) {
        val name=outboxName(part)
        try { history.readMedia(session,scope,name) } catch(e:VaultException) { if(e.code==VaultError.UNAVAILABLE)null else throw e }
    }
    fun forgetOutboxPart(part:String):Boolean = guarded { history.deleteMedia(session,scope,outboxName(part)) }
    /** The page's outbox rows (opaque JSON), in the order they were queued. */
    fun outboxRows():List<Pair<String,String>> = guarded { state.transaction { outboxRows() } }
    fun putOutboxRow(id:String,json:String)=guarded { state.transaction { putOutboxRow(id,json) } }
    /** Another phone's history rows of this account, written
     * here as content received. Each must read as a stored row of THIS account (DmChatContent.stored / storedGroup with its
     * server) whose header is the row's own - a direct chat's between this account and that peer, a group's of that group;
     * anything else is skipped. 200 rows a transaction. Answers how many were new here and each chat's newest time. */
    fun importHistory(rows:List<HistoryImportRow>):Pair<Int,Map<String,Long>> = guarded {
        var added=0;val newest=HashMap<String,Long>()
        for(batch in rows.chunked(200)) state.transaction {
            for(r in batch) {
                val commit=runCatching { importRow(this,r) }.getOrNull() ?: continue
                newest[r.chat]=maxOf(newest[r.chat] ?: 0L,r.timestamp)
                if(!commit.duplicate)added++
            }
        }
        added to newest
    }
    /** The name document this device holds for [group]'s pinned head (a QR transfer carries it; LinkHistory). */
    fun groupInfoDocument(group:Long):ByteArray? = guarded { state.transaction { rosterHead(group)?.info?.let { groupInfo(group,it) } } }
    /** Another phone's copy of [group]'s name document: kept only when it is exactly the one this device's own pinned head
     * names (its digest) and this device has none yet. */
    fun importGroupInfo(group:Long,document:ByteArray):Boolean = guarded { state.transaction {
        val digest=rosterHead(group)?.info ?: return@transaction false
        val held=groupInfo(group,digest)
        if(held!=null) { held.fill(0);return@transaction false }
        if(DeviceIdentity.sha256Hex(document)!=digest)return@transaction false
        putGroupInfo(group,document);true
    } }
    private fun importRow(tx:NativeDmTx,r:HistoryImportRow):LocalCommit? {
        if(r.chat.startsWith("dm:")) {
            val peer=r.chat.removePrefix("dm:")
            val (h,m)=DmChatContent.stored(r.body,r.logical,r.revision,r.timestamp,scope.server,scope.account)
            if(h.server!=scope.server || r.logical!="${h.from}:${h.logicalId}" || h.revision!=r.revision || h.createdAt!=r.timestamp)return null
            if(!((h.from==scope.account && h.to==peer) || (h.from==peer && h.to==scope.account)))return null
            return if(m!=null)tx.receiveChatMessage(m) else tx.receiveChatOpaque(h,r.body,DmChatContent.isInvitation(r.body))
        }
        val group=r.chat.removePrefix("group:").toLongOrNull() ?: return null
        val (h,m)=DmChatContent.storedGroup(r.body,r.logical,r.revision,r.timestamp,scope.server,scope.account,group)
        if(h.server!=scope.server || h.group!=group || r.logical!="${h.from}:${h.logicalId}" || h.revision!=r.revision || h.createdAt!=r.timestamp)return null
        return if(m!=null)tx.receiveGroupMessage(m) else tx.receiveGroupOpaque(h,r.body,false)
    }
    fun removeOutboxRow(id:String):Boolean = guarded { state.transaction { removeOutboxRow(id) } }
    /** This account's interface settings (the page's opaque JSON) and chat background photo. */
    fun uiSettings():String? = guarded { state.transaction { uiSettings() } }
    /** The messages removed from this account's own view of [chat]. */
    fun hiddenMessages(chat:String):Set<String> = guarded { state.transaction { hiddenMessages(chat) } }
    fun hideMessages(chat:String,ids:List<String>)=guarded { state.transaction { putHiddenMessages(chat,ids) } }
    fun moderationDecisions(chat:String):Map<String,Boolean> = guarded { state.transaction { moderationDecisions(chat) } }
    /** The kept list lines (NativeChatLines) - the journal, up to 64 chats' lines in one
     * transaction (a line that cannot be read comes back as none: the list folds that chat), and the list's fold put back. */
    fun chatLinesJournal():NativeChatLines.Journal = guarded { state.transaction { chatLinesJournal() } }
    fun chatLines(chats:List<String>):Map<String,NativeChatLines.Kept> = guarded {
        demand(chats.size<=64,VaultError.INVALID)
        state.transaction { chats.distinct().mapNotNull { c -> try { chatLine(c)?.let { c to it } } catch(_:VaultException) { null } }.toMap() }
    }
    fun putChatLine(chat:String,line:com.skammessenger.chats.ChatSummary.Line,seen:Long,cleared:Long,expected:Long,volatile:Boolean,policy:String):Long? =
        guarded { state.transaction { putChatLine(chat,line,seen,cleared,expected,volatile,policy) } }
    /** The list's folds of a pass in one transaction (at most 64; one that cannot be kept is skipped, its version null). */
    fun putChatLines(puts:List<com.skammessenger.chats.LinePut>):List<Long?> = guarded {
        demand(puts.size<=64,VaultError.INVALID)
        state.transaction { puts.map { p -> try { putChatLine(p.key,p.line,p.seen,p.cleared,p.expected,p.volatile,p.policy) } catch(_:VaultException) { null } } }
    }
    fun keepModerationDecisions(chat:String,decided:Map<String,Boolean>)=guarded { state.transaction { putModerationDecisions(chat,decided) } }
    fun putUiSettings(json:String?)=guarded { state.transaction { putUiSettings(json) } }
    fun uiPhoto():ByteArray? = guarded({ it?.fill(0) }) { state.transaction { uiPhoto() } }
    /** The chat list's kept lines (chats.ListLinesCodec), or null. */
    fun listLines():ByteArray? = guarded({ it?.fill(0) }) { state.transaction { listLines() } }
    fun putListLines(bytes:ByteArray?)=guarded { state.transaction { putListLines(bytes) } }
    /** Both in one transaction (the sign-in reads them together). */
    fun uiSettingsAndPhoto():Pair<String?,ByteArray?> = guarded({ it.second?.fill(0) }) { state.transaction { uiSettings() to uiPhoto() } }
    fun putUiPhoto(bytes:ByteArray?)=guarded { state.transaction { putUiPhoto(bytes) } }
    /** How many attachments this account keeps and the bytes of their boxes. */
    fun keptMediaUsage():Pair<Int,Long> = guarded { state.transaction { keptMediaIndex().let { it.size to it.sumOf { e -> e.size.toLong() } } } }
    /** The ids of the attachments this phone keeps (from the index, oldest kept first): the chat's gallery in one call. */
    fun keptMediaIds():List<String> = guarded { state.transaction { keptMediaIndex().map { it.id } } }
    /** The contacts whose security code this account marked as matching (the v1 "Коды совпадают" mark, in the vault). */
    fun verifiedPeers():List<String> = guarded { state.transaction { verifiedMarks() } }
    /** Marks [peer]'s security code as compared and matching, or takes the mark away; false when nothing changed. */
    fun setVerified(peer:String,verified:Boolean):Boolean = guarded {
        demand(peer!=scope.account,VaultError.INVALID)
        state.transaction { putVerifiedMark(peer,verified) }
    }
    /** Tests only: [peer] becomes a contact this account added (the address-book choice the permission flow makes). */
    internal fun addContactForTests(peer:String)=guarded {
        contactBook().let { book -> book.setAdded(peer,book.get(peer)?.revision ?: 0,true) }.also { state.transaction { putProfileAsked(true) } }
    }
    /** The photo the pinned name document of [group] names now, or null (none, or the document has not arrived here). */
    private fun NativeDmTx.currentGroupPhoto(group:Long):GroupPhoto? {
        val digest=rosterHead(group)?.info ?: return null
        val document=groupInfo(group,digest) ?: return null
        return try { GroupRosterV2Wire.parseGroupInfo(document).photo } catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) }
            finally { document.fill(0) }
    }
    /** The decrypted photo of [group] this device keeps when it is the photo the pinned name document names now, or null
     * (none kept, or one of an earlier photo: the page then downloads the current one). A kept photo the document no longer
     * names is removed; while the document has not arrived here, what is kept stays. */
    fun groupPhoto(group:Long):ByteArray?=guarded {
        state.transaction {
            val digest=rosterHead(group)?.info
            val document=digest?.let { groupInfo(group,it) }
            if(digest!=null && document==null)return@transaction null
            val photo=document?.let { d -> try { GroupRosterV2Wire.parseGroupInfo(d).photo }
                catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) } finally { d.fill(0) } }
            val kept=keptGroupPhoto(group) ?: return@transaction null
            if(photo!=null && kept.first==photo.id)kept.second else { kept.second.fill(0);removeKeptGroupPhoto(group);null }
        }
    }
    /** Keeps the decrypted photo of [group] when it is the photo the pinned
     * name document names now: the same id and size and a JPEG start. The page downloads it and decrypts it with that
     * document's key; nothing else is kept. */
    fun putGroupPhoto(group:Long,id:String,bytes:ByteArray)=guarded {
        state.transaction {
            val photo=currentGroupPhoto(group) ?: throw VaultException(VaultError.UNAVAILABLE)
            demand(photo.id==id && bytes.size.toLong()==photo.bytes && bytes.size>=3 && bytes[0]==0xFF.toByte() &&
                bytes[1]==0xD8.toByte() && bytes[2]==0xFF.toByte(),VaultError.INVALID)
            putKeptGroupPhoto(group,id,bytes)
        }
    }
    /**
     * This account leaves [group] of its own will (GROUP-V2-SERVER-DESIGN §4а). The exit statement
     * names this server, this account, and the lifecycle and start of its current membership as the caught-up chain and the
     * server's context give them; the ACCOUNT key signs it, and it is kept before it is submitted, so a retry after a lost reply
     * submits the same bytes and gets the server's first receipt. The server closes this account's access at acceptance (the
     * group shows as left here from then on) and the members left commit the departure. An owner hands the group over first
     * (DmProtocolException `owner_transfer_required`).
     */
    fun leaveGroup(group:Long):DmGroupExit=guarded { leaveGroupOnce(group,again=true) }
    private fun leaveGroupOnce(group:Long,again:Boolean):DmGroupExit {
        val writer=groupWriter ?: throw VaultException(VaultError.UNAVAILABLE)
        // A statement kept from an earlier membership of this group (left, then joined again; emulators 2026-11-19) is no
        // proof for this one: the server answered its old receipt and queued nothing - this phone showed the group as left,
        // the others kept sending to it and its link request was answered «member». Kept for THIS membership (a lost reply)
        // it is sent again as it is; otherwise it goes and a new one is signed.
        state.transaction { groupExit(group) }?.let { kept ->
            val root=(state.transaction { rosterHead(group) } ?: throw VaultException(VaultError.UNAVAILABLE)).root
            val head=acceptGroupRoster(group,root)
            if(scope.account in head.members) {
                val st=runCatching { GroupRosterV2Wire.parseExitStatement(kept.statement.toByteArray(Charsets.UTF_8)) }.getOrNull()
                if(st==null || st.lifecycle!=head.lifecycles[scope.account] || st.since!=head.since[scope.account])
                    state.transaction { removeGroupExit(group) }
            }
        }
        val exit=state.transaction { groupExit(group) } ?: run {
            val root=(state.transaction { rosterHead(group) } ?: throw VaultException(VaultError.UNAVAILABLE)).root
            val head=acceptGroupRoster(group,root)
            demand(!head.closed && scope.account in head.members,VaultError.UNAVAILABLE)
            if(head.owner==scope.account)throw DmProtocolException("owner_transfer_required")
            val lifecycle=head.lifecycles[scope.account] ?: throw VaultException(VaultError.UNAVAILABLE)
            val statement=GroupRosterV2Wire.exitStatement(scope.server,group,scope.account,lifecycle,head.since.getValue(scope.account),
                head.revision,DmV2Wire.base64Url(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }),
                DeviceIdentityBuilder.time(System.currentTimeMillis()))
            try {
                val made=DmGroupExit(String(statement,Charsets.UTF_8),accountSigner.sign(GroupRosterV2Wire.EXIT_DOMAIN,statement))
                checkAccess()
                state.transaction { putGroupExit(group,made);groupExit(group)!! }
            } finally { statement.fill(0) }
        }
        val bytes=exit.statement.toByteArray(Charsets.UTF_8)
        try { writer.submitExit(group,bytes,exit.sig) } catch(e:GroupV2WriteRefused) {
            when(e.error) {
                // Out already, or another phone of this account asked first: this account has left all the same.
                "Not a member","pending_exists" -> {}
                // The membership changed since the statement was made (removed and invited again): once more with a new one.
                "since","lifecycle" -> { state.transaction { removeGroupExit(group) };if(again)return leaveGroupOnce(group,again=false);throw e }
                else -> throw e
            }
        } finally { bytes.fill(0) }
        checkAccess()
        // The server closed this account's access: the group shows as left from now on.
        state.transaction { if(groupEnded(group)==null)putGroupEnded(group,System.currentTimeMillis()) }
        return exit
    }
    /** Device/epoch come from this namespace's signed, currently authorized Olm enrollment, never JS.
     * Recheck after network, so a learned source revocation/replacement cannot release an old reply. */
    fun rawGroupEnvelopes(after:Long=0,limit:Int=25):UntrustedGroupEnvelopePage=guarded {
        val reader=groupReader?:throw VaultException(VaultError.UNAVAILABLE)
        val source=flow.inboxTarget()
        val page=reader.fetch(source.first,source.second,after,limit)
        checkAccess();demand(flow.inboxTarget()==source,VaultError.STALE)
        page
    }
    fun rawGroupOutcomes(after:Long=0,limit:Int=25):UntrustedGroupOutcomePage=guarded {
        val reader=groupOutcomeReader?:throw VaultException(VaultError.UNAVAILABLE)
        val source=flow.inboxTarget()
        val page=reader.fetch(source.first,source.second,after,limit)
        checkAccess();demand(flow.inboxTarget()==source,VaultError.STALE)
        page
    }
    private fun pushBook():NativePushRouteStore = history.namespaceEnrolledPushRoutes(session,scope,
        namespace ?: throw VaultException(VaultError.UNAVAILABLE))
    /** Native-only custody. No enroll/provision/network when merely reading pending work. */
    fun pushRouteWork():NativePushRouteWork?=guarded { pushBook().work() }
    /** Removes this device's route from the server and forgets it here (DURESS-SPEC §7: only the phone's notification
     * account keeps one); false when there was none. A network failure leaves everything as it was. */
    fun dropPushRoute():Boolean=guarded {
        val book=pushBook()
        if(book.work()==null)return@guarded false
        val backend=pushTransport ?: throw VaultException(VaultError.UNAVAILABLE)
        val (device,epoch)=book.device();checkAccess()
        backend.deletePushRoute(device,epoch);checkAccess()
        book.clear();true
    }
    /** This device's notification preview key published - its statement
     * signed here by the device key (NativeDmMessageFlow.signPreviewKey). */
    fun publishPushPreviewKey(device:String,epoch:Long,statement:String)=guarded {
        val backend=previewTransport ?: throw VaultException(VaultError.UNAVAILABLE)
        val sig=flow.signPreviewKey(device,epoch,statement);checkAccess()
        backend.setPreviewKey(device,epoch,statement,sig);checkAccess()
    }
    /** The key taken off the server: no sender seals a preview for this device any more. */
    fun deletePushPreviewKey(device:String,epoch:Long)=guarded {
        (previewTransport ?: throw VaultException(VaultError.UNAVAILABLE)).deletePreviewKey(device,epoch);checkAccess()
    }
    fun pushAsked():Boolean=guarded { pushBook().askedAboutNotifications() }
    fun markPushAsked()=guarded { pushBook().markAskedAboutNotifications() }
    /** Called only AFTER opening this slot. No route/key/recipient identity accepted from JS. */
    fun pushHint(box:String):NativePushHintV2?=guarded { pushBook().hint(box,System.currentTimeMillis()) }

    data class QueuedPush(val scanned:Int,val personal:Int,val groups:Int,val unmatched:Int)
    /** A bounded opaque snapshot, tried against ONLY the already user-opened authorized slot.
     * No sender/identity escapes; a hint is advisory, never message/roster/ACK authority.
     * All common rows remain for retry/another slot/TTL; waking a worker is not durable delivery. */
    fun queuedPush(items:List<com.skammessenger.NativePushHintQueue.Item>):QueuedPush = guarded {
        demand(items.size<=com.skammessenger.NativePushHintQueue.LIMIT,VaultError.INVALID)
        val hints=pushBook().hints(items.map { it.box },System.currentTimeMillis())
        val personal=hints.count { it!=null && it.group==null }
        val groups=hints.count { it?.group!=null }
        QueuedPush(items.size,personal,groups,items.size-personal-groups)
    }

    /** Only a completed signed local enrollment can choose its notification route.
     * Unknown outcomes finish verbatim before accepting Firebase's next token. */
    fun choosePushRoute(token:String):NativePushRouteWork=guarded {
        try { NativePushRouteWire.validateToken(token) }
        catch(_:DmV2TransportFailure){throw VaultException(VaultError.INVALID)}
        val backend=pushTransport?:throw VaultException(VaultError.UNAVAILABLE)
        val book=pushBook();val device=book.device();val existing=book.work()
        demand(existing?.stage!="CONFLICT",VaultError.CONFLICT)
        val work=if(existing?.stage=="PENDING"){
            demand(existing.choice.token==token,VaultError.CONFLICT);existing
        }else{
            val snapshot=backend.pushRoute(device.first,device.second);checkAccess()
            book.stage(snapshot,token)
        }
        if(work.stage!="PENDING")work else {
            checkAccess();book.device()
            val result=backend.registerPushRoute(work.choice);checkAccess()
            book.commit(work.choice,result)
        }
    }
    /** Exact persisted retry only. A terminal result never causes a read, rebase or network write. */
    fun retryPushRoute(requestId:String):NativePushRouteWork=guarded {
        val book=pushBook();val work=book.work()?:throw VaultException(VaultError.CONFLICT)
        demand(work.choice.requestId==requestId,VaultError.CONFLICT)
        if(work.stage!="PENDING")work else{
            val backend=pushTransport?:throw VaultException(VaultError.UNAVAILABLE)
            checkAccess();book.device()
            val result=backend.registerPushRoute(work.choice);checkAccess()
            book.commit(work.choice,result)
        }
    }
    private fun contactBook():NativeContactStore = history.namespaceContacts(session,scope,
        namespace ?: throw VaultException(VaultError.UNAVAILABLE))
    fun contact(peer:String):NativeContact?=guarded { contactBook().get(peer) }
    /** Several cards in one read (the chat list's names, 2026-11-24). */
    fun contactsOf(peers:List<String>):Map<String,NativeContact?> =guarded { val book=contactBook();peers.associateWith { book.get(it) } }
    fun contacts(afterRecordId:String?=null,limit:Int=50):NativeContactPage=guarded { contactBook().page(afterRecordId,limit) }
    fun contactNickname(peer:String,expectedRevision:Long,nickname:String):NativeContact=guarded {
        contactBook().setNickname(peer,expectedRevision,nickname)
    }
    fun contactPermissionWork(peer:String):NativeContactPermissionWork?=guarded { contactBook().permissionWork(peer) }
    fun contactPermission(peer:String,requestId:String?=null):NativeContactPermissionView=guarded {
        contactBook().permissionView(peer,requestId)
    }
    fun contactPermissions(afterRecordId:String?,limit:Int):NativeContactPermissionPage=guarded {
        contactBook().permissionPage(afterRecordId,limit)
    }
    /** Native caller only. No caller-supplied lifecycle/requestId/server or implicit opposite choice. */
    fun chooseContact(peer:String,expectedRevision:Long,added:Boolean):NativeContactPermissionWork=guarded {
        val book=contactBook();val backend=contactPermissionTransport?:throw VaultException(VaultError.UNAVAILABLE)
        val existing=book.permissionWork(peer)
        val work=if(existing?.stage=="PENDING"){
            demand(existing.choice.allowed==added && book.get(peer)?.revision==expectedRevision,VaultError.CONFLICT)
            existing
        }else{
            val snapshot=backend.contactPermission(peer);checkAccess()
            book.stagePermission(peer,expectedRevision,snapshot,added)
        }
        checkAccess();val reply=backend.setContactPermission(work.choice);checkAccess()
        profileAdded(book.commitPermission(work.choice,reply))
    }
    /** Recovery can send ONLY a request already committed in this namespace. */
    fun retryContactPermission(peer:String,requestId:String):NativeContactPermissionWork=guarded {
        val book=contactBook();val work=book.permissionWork(peer)?:throw VaultException(VaultError.CONFLICT)
        demand(work.choice.requestId==requestId,VaultError.CONFLICT)
        if(work.stage!="PENDING")work else {
            val backend=contactPermissionTransport?:throw VaultException(VaultError.UNAVAILABLE)
            val reply=backend.setContactPermission(work.choice);checkAccess()
            profileAdded(book.commitPermission(work.choice,reply))
        }
    }
    /** Only the captured authenticated transport can supply public names. It changes no contact
     * admission/permissions; a late lookup cannot overwrite an edit or commit after revocation. */
    /** The account's media token for the native chat's photos (server media_token on this account's line). */
    fun mediaToken():Pair<String,Long> =guarded { (mediaTransport ?: throw VaultException(VaultError.UNAVAILABLE)).mediaToken() }
    /** [keepName]: only the handle is taken from the
     * person's card; the name the contact was kept with stays. */
    fun refreshContact(peer:String,keepName:Boolean=false):NativeContact?=guarded {
        val book=contactBook();val before=book.get(peer)
        val directory=contactTransport ?: throw VaultException(VaultError.UNAVAILABLE)
        val found=directory.lookupContact(peer);checkAccess()
        if(found==null)book.get(peer) else {
            demand(found.peer==peer,VaultError.WRONG_SCOPE)
            val name=if(keepName && before!=null && before.name.isNotEmpty())before.name else found.name
            if(before!=null && before.name==name && before.handle==found.handle)before else book.setDisplay(peer,before?.revision ?: 0,name,found.handle)
        }
    }
    /** [refreshContact] for several people in one round trip; a name already kept by a contact is never replaced here. */
    fun refreshContacts(peers:List<String>):Map<String,NativeContact?> = guarded {
        val book=contactBook()
        val directory=contactTransport ?: throw VaultException(VaultError.UNAVAILABLE)
        val found=directory.lookupContacts(peers);checkAccess()
        peers.associateWith { peer ->
            val before=book.get(peer);val f=found[peer]
            if(f==null)before else {
                demand(f.peer==peer,VaultError.WRONG_SCOPE)
                if(before!=null && before.name==f.name && before.handle==f.handle)before else book.setDisplay(peer,before?.revision ?: 0,f.name,f.handle)
            }
        }
    }
    /** Atomic only: safe under NetPlugin/Crypto identity locks; never enters storage/network monitors. */
    internal fun revokeAccess() { closed.set(true);line?.close();history.invalidateAccess(session) } // line.close is atomic too
    /** Ownership comparison is object-exact, including slot generation and namespace admission.
     * The text owner cannot combine a runtime with a different slot that happens to share an account. */
    internal fun requireAccountOwner(account:NativeAccountSlot)=guarded {
        demand(account.history===history && account.session===session && account.crypto===crypto &&
            account.identity===identity && namespace!=null,VaultError.WRONG_SCOPE)
    }
    internal fun connectionScope():NativeDmConnection {
        val held=nativeResources
        return if(held==null)connectionScopeOwned() else held.read {connectionScopeOwned()}
    }
    private fun connectionScopeOwned():NativeDmConnection {
        check(Looper.myLooper()!=Looper.getMainLooper()) { "Native DM work must run off the UI thread" }
        checkAccess()
        return connection ?: throw VaultException(VaultError.UNAVAILABLE)
    }
    /** The entry's line for its hint consumer, under the same checks. */
    internal fun lineScope():NativeDmLine {
        val held=nativeResources
        return if(held==null)lineScopeOwned() else held.read {lineScopeOwned()}
    }
    private fun lineScopeOwned():NativeDmLine {
        check(Looper.myLooper()!=Looper.getMainLooper()) { "Native DM work must run off the UI thread" }
        checkAccess()
        return line ?: throw VaultException(VaultError.UNAVAILABLE)
    }
    override fun close() {
        nativeResources?.let {closed.set(true);it.close();return}
        revokeAccess() // revocation must precede even a failed observer unsubscribe
        if(resourcesClosed.compareAndSet(false,true)) {
            try { connectionSubscription?.close() } finally { subscription.close() }
        }
    }
    /** Exact Runtime facade stacks; no private executor, SDK/socket join or
     * Slot disposal authority. The producer owns unfinished construction. */
    private class CapturedResources(
        val receipt:NativeAccountEntryCloseCapture.Record,
        private val creator:NativeAccountSlot,
        private val drain:NativeAccountEntryScopeDrain?,
        private val capture:NativeAccountEntryCloseCapture,
    ) {
        private val completion=NativeAccountEntryLifecycleCompletion()
        private var binding:NativeAccountEntryLifecycleCompletion.Binding?=null
        private var producer:NativeAccountEntryScopeDrain.Producer?=null
        @Volatile private var runtime:NativeDmRuntime?=null
        private val identitySubscription=java.util.concurrent.atomic.AtomicReference<CapturedSubscription?>(null)
        private val connectionSubscription=java.util.concurrent.atomic.AtomicReference<CapturedSubscription?>(null)
        fun createdBy(expected:NativeAccountSlot,scope:NativeAccountEntryScopeDrain):Boolean=creator===expected && drain===scope
        fun initialize() {
            binding=completion.bind(this,creator,receipt) // This facade owns no physical executor.
            producer=drain?.producer(receipt,creator)
            borrowed(creator)
            owned(this)
        }
        private fun ports(subject:Any):List<NativeAccountEntryScopeDrain.Port> {
            val exact=checkNotNull(drain)
            check(completion.boundTo(this,creator,receipt)) {"Requires exact Runtime facade issuer"}
            fun observed(value:NativeAccountEntryLifecycleCompletion.Snapshot)=
                NativeAccountEntryScopeDrain.Observation(
                    value.state==NativeAccountEntryLifecycleCompletion.State.RETURNED ||
                        value.state==NativeAccountEntryLifecycleCompletion.State.FAULTED,value.failures.toList())
            // Covers this facade's synchronous request/callback/first-close stacks.
            // Physical child workers and the borrowed transport have separate owners/ports.
            return listOf(NativeAccountEntryScopeDrain.Kind.READS,NativeAccountEntryScopeDrain.Kind.LIFECYCLE).map {kind->
                exact.port(subject,creator,kind,{_,ms->observed(completion.awaitReturns(ms))},
                    {observed(completion.snapshot())})
            }
        }
        private fun owned(value:Any) {
            producer?.owned(value,ports(value)) // BEFORE fallible postchecks or loss of local ownership.
            receipt.retain(value)
        }
        private fun ownedIn(record:NativeAccountEntryCloseCapture.Record,value:Any) {
            drain?.producer(record,creator)?.owned(value,ports(value))
            record.retain(value)
        }
        fun borrowed(value:Any) {
            producer?.borrowed(value)
            receipt.retain(value)
        }
        private fun ownedClosing(value:Any) {
            producer?.owned(value,ports(value))
            receipt.retainClosing(value)
        }
        private fun borrowedClosing(value:Any) {
            producer?.borrowed(value)
            receipt.retainClosing(value)
        }
        fun ownedFacade(value:Any)=owned(value)
        fun bind(value:NativeDmRuntime) {
            check(runtime==null)
            runtime=value // Partial this is locally owned before metadata can fail.
            owned(value)
        }
        /** Reserve BEFORE the exact native provider. Unfinished retention stays
         * producer-local; publication is possible only AFTER that provider returns. */
        private inner class CapturedSubscription(val record:NativeAccountEntryCloseCapture.Record):Closeable {
            private var value:Closeable?=null
            fun retain(selected:Closeable) {
                check(value==null || value===selected) {"Subscription provider returned multiple identities"}
                value=selected // Exact fresh native provider acquisition BEFORE metadata can fail.
                ownedIn(record,selected)
            }
            fun requireReturned(selected:Closeable) {check(value===selected) {"Foreign returned Runtime subscription"}}
            override fun close() {record.firstClose {value?.close()}}
        }
        private fun subscription(identity:Boolean,
            produce:((Closeable)->Unit)->Closeable):Closeable = capture.producing {
            val record=capture.reserve()
            var pending:CapturedSubscription?=null
            var actor:NativeAccountEntryLifecycleCompletion.Actor?=null
            try {
                actor=checkNotNull(binding).beginCleanup()
                val held=CapturedSubscription(record);pending=held
                ownedIn(record,held)
                val selected=produce(held::retain) // Native provider owns throw-before-return rollback.
                held.requireReturned(selected) // No foreign disposal authority from a returned reference.
                val destination=if(identity)identitySubscription else connectionSubscription
                check(destination.compareAndSet(null,held)) {"Duplicate Runtime subscription producer"}
                // Its independent child record already owns every acquisition.
                // A late producer cannot reopen the returned parent first-close record.
                if(completion.snapshot().state!=NativeAccountEntryLifecycleCompletion.State.OPEN)held.close()
                selected
            } catch(original:Throwable) {
                actor?.producerFault(original) // A lock that stopped the creation is no fault (points 32/33, source283).
                try {
                    val held=pending
                    if(held==null)record.firstClose {} else held.close()
                } catch(cleanup:Throwable) {
                    actor?.fault(cleanup)
                    if(cleanup!==original && original.suppressed.none {it===cleanup})original.addSuppressed(cleanup)
                }
                throw original
            } finally {actor?.returned()}
        }
        fun identity(produce:((Closeable)->Unit)->Closeable)=subscription(true,produce)
        fun connection(produce:((Closeable)->Unit)->Closeable)=subscription(false,produce)
        fun <T> read(body:()->T):T {
            val actor=checkNotNull(binding).beginRequest() ?: throw VaultException(VaultError.LOCKED)
            try {return body()}
            catch(error:Throwable) {error.suppressed.forEach(actor::fault);throw error}
            finally {actor.returned()}
        }
        fun callback(body:()->Unit) {
            val actor=checkNotNull(binding).beginRequest() ?: return // Fenced late snapshots cannot enter.
            try {body()}
            catch(error:Throwable) {actor.fault(error);throw error}
            finally {actor.returned()}
        }
        fun close() {
            receipt.firstClose {
                val native=binding
                val actor=native?.beginClose()
                check(native==null || actor!=null) {"Lost exact first Runtime facade closer"}
                try {
                    NativeAccountEntryCloseCapture.closeAll(listOf(
                        {ownedClosing(this)},
                        {runtime?.let(::ownedClosing)},
                        {identitySubscription.get()?.let(::borrowedClosing)},
                        {connectionSubscription.get()?.let(::borrowedClosing)},
                        {runtime?.revokeAccess();Unit},
                        {connectionSubscription.get()?.close();Unit},
                        {identitySubscription.get()?.close();Unit}))
                } catch(error:Throwable) {actor?.fault(error);throw error}
                finally {actor?.returned()}
            }
        }
    }

    companion object {
        /** Attempts and pins one [sendGroupMessage] may go through before it gives up for now (the record stays pending). */
        private const val GROUP_SEND_MOVES=4
        /** Refusals of `send_group_v2` that end nothing: the same envelope goes again later. */
        private val GROUP_SEND_TRANSIENT=setOf("Sender queue is full","Too many envelopes","retry_later",com.skammessenger.NetPlugin.SERVER_INTERNAL_ERROR)
        /** Refusals of `get_group_devices_v2` worth another try later; any other one ends the send that needed the read. */
        private val GROUP_READ_TRANSIENT=setOf("Member device request limit reached","Bundle request limit reached",com.skammessenger.NetPlugin.SERVER_INTERNAL_ERROR)
        /** How long a device check this runtime made still stands when the next one cannot be made now. */
        private const val GROUP_DEVICE_CHECK_STALE_MS=30L*60*1000
        /** `get_group_devices_v2` answers for a member who has no usable device or is leaving or gone: no share for it. */
        private val GROUP_MEMBER_GONE=setOf("Member devices unavailable","Recipient is not a member")
        /** The roster changes only the owner makes and that carry no proof (changeGroupRoster). */
        private val GROUP_OWNER_CHANGES=setOf("admin","unadmin","remove","transfer")
        /** How long an owner keeps trying to add an invitee after sending the invitation (the server's acceptance window plus a day). */
        private const val GROUP_INVITATION_MS=8L*24*60*60*1000
        /** The same day of margin for the invitee's own clock: a join still "not yet" is dropped only a day past its window. */
        private const val GROUP_JOIN_GRACE_MS=24L*60*60*1000
        /** How long a phone tries to join with a card another phone of this account accepted (the account is in already). */
        private const val GROUP_FOLLOW_MS=7L*24*60*60*1000
        /** Group roots one [tellOwnDevices] call sends at most (the group lane calls again at once while a call uses them all). */
        const val GROUP_MEMBER_TELLS=8
        /** How long a new own device's group key is retried (retryOwnDeviceShares). */
        const val OWN_SHARE_MS=15L*60*1000
        /** Accounts one [tellProfiles] call looks at (one device-list read each), and envelopes it sends at most. */
        /** Accounts one tellLinks call looks at (links without the internet). */
        const val LINK_PEERS=20
        /** The most halves handed over one connection (LinkSession.MAX_ANSWERS). */
        const val LINK_ANSWERS=16
        const val PROFILE_PEERS=8
        /** An attachment as the server names it (server/media.js ID_RE) and what kinds a chat keeps. */
        val MEDIA_ID=Regex("[A-Za-z0-9_-]{43}")
        val MEDIA_KINDS=setOf("photo","voice","gif","file")
        /** The largest box: the server's file limit (12 MiB, the nonce and the tag within it). */
        const val MEDIA_MAX_BOX=12*1024*1024
        /** The boxes an account keeps at most (padded on disk; v1 keeps 600 MiB of device copies). */
        const val KEPT_MEDIA_MAX_BYTES=400L*1024*1024
        const val PROFILE_TELLS=16
        /** New sessions (one-time keys, bundle requests) the card may open from this phone in an hour. */
        const val PROFILE_NEW_SESSIONS=20
        /** How long a finished look at everyone this account's card goes to stands before the next one. */
        private const val PROFILE_SWEEP_MS=12L*60*60*1000
        /** How many times a look for a new chat partner tries again, a minute apart. */
        private const val PHOTO_PEER_RETRIES=5
        /** How often a new DM message makes [photoPeersDue] look for a new chat partner the photo is for. */
        private const val PHOTO_PEERS_CHECK_MS=10_000L
        /** How long a told card stands before the device is told it again: the server's lifetime of an undelivered envelope. */
        private const val PROFILE_TELL_AGAIN_MS=7L*24*60*60*1000
        /** How long a told group root stands before it is told again: the server's lifetime of an undelivered DM envelope. */
        private const val GROUP_TELL_AGAIN_MS=7L*24*60*60*1000
        /** How often an open group this account is in is looked at for a departure waiting to be committed. */
        private const val GROUP_DEPARTURE_CHECK_MS=2L*60*1000
        /** Another survivor committed first, or the server's queue moved: catch up, look again next round. */
        private val GROUP_DEPARTURE_RACES=setOf("no_pending_departure","batch_mismatch","roster_stale","departure_stale","proof_mismatch")
        /** How often a sender compares a group's member devices with its live session's distribution. */
        private const val GROUP_DEVICE_CHECK_MS=5L*60*1000
        /** Groups one catch-up pins at most (each costs a roster read). */
        private const val GROUP_CATCH_UPS=8
        /** Refusals of `ack_group_v2` meaning the envelope is no longer waiting for this device: nothing to acknowledge. */
        private val GROUP_ACK_GONE=setOf("Envelope not found","not_recipient","envelope_revoked","envelope_expired")
        /** Exact native creator; reference metadata never grants foreign disposal. */
        /** [line] is the entry's own line (NetPlugin.newNativeLine), with or without
         * a socket on it; null keeps the line of the socket signed in now (NetPlugin.captureNativeLine). */
        internal fun attachCaptured(account:NativeAccountSlot,net:NetPlugin,
            capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain?=null,line:NativeDmLine?=null):NativeDmRuntime =
            attachCapturedOwned(account,net,capture,drain,true,line)

        /** Fixed SHADOW counterpart of attachNamespaceNetFixture. Genuine captured
         * Slot/prepared namespace/exact authenticated Net are still mandatory.
         * No provisioning, namespace creation, enrollment or product flag change.
         * Not registered with Capacitor and never selected by JS/App admission. */
        internal fun attachNamespaceNetFixtureCaptured(account:NativeAccountSlot,net:NetPlugin,
            capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain):NativeDmRuntime =
            attachCapturedOwned(account,net,capture,drain,false)

        private fun attachCapturedOwned(account:NativeAccountSlot,net:NetPlugin,
            capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain?,
            requireCutover:Boolean,entryLine:NativeDmLine?=null):NativeDmRuntime {
            demand(drain!=null && account.capturedBy(capture,drain),VaultError.INVALID) // Exact root before acquisition.
            return createCaptured(capture,account,drain,{resources->
                if(requireCutover)account.requireV2Cutover()
                val history=account.history;val session=account.session;val identity=account.identity
                resources.borrowed(history);resources.borrowed(session)
                resources.borrowed(identity);resources.borrowed(account.crypto)
                // Pinned to this entry's line (this exact Slot and capture), not to the
                // socket of the moment. Each request still runs on exactly one socket: the line's current one at its start.
                // The entry's own line may have no socket yet (opened offline).
                val line=if(entryLine==null)net.captureNativeLine(session.account.account,identity,session.account.server)
                    else net.captureEntryLine(entryLine,session.account.account,identity,session.account.server)
                demand(line.belongsTo(account,capture),VaultError.WRONG_SCOPE)
                resources.borrowed(line) // Borrowed line, no disconnect authority.
                val bound=NetDmV2Transport(session.account.account,{payload->
                    net.requestNative(session.account.account,payload,expectedIdentity=identity,
                        expectedOrigin=session.account.server,expectedConnection=line.current() ?: throw DmV2TransportFailure("нет соединения"))
                })
                resources.ownedFacade(bound)
                val namespace=account.openHistoryNamespace();resources.borrowed(namespace)
                NativeDmRuntime(history,session,account.crypto,identity,bound,bound,namespace,null,resources,line)
            },{it.requireAccountOwner(account)})
        }
        private fun createCaptured(capture:NativeAccountEntryCloseCapture,creator:NativeAccountSlot,
            drain:NativeAccountEntryScopeDrain?,create:(CapturedResources)->NativeDmRuntime,
            validate:(NativeDmRuntime)->Unit):NativeDmRuntime = capture.producing {
                val receipt=capture.reserve() // BEFORE holder allocation/initialization and all nested acquisitions.
                var resources:CapturedResources?=null
                try {
                    drain?.producer(receipt,creator)?.borrowed(creator) // Issuer refusal before acquisition.
                    val held=CapturedResources(receipt,creator,drain,capture);resources=held
                    held.initialize()
                    val result=create(held)
                    demand(result.nativeResources===held,VaultError.INVALID)
                    validate(result)
                    result
                } catch(original:Throwable) {
                    try {
                        val held=resources
                        if(held==null)receipt.firstClose {} else held.close()
                    } catch(cleanup:Throwable) {
                        if(cleanup!==original && original.suppressed.none {it===cleanup})original.addSuppressed(cleanup)
                    }
                    throw original
                }
            }

        /** The closed app's intake over its own intake
         * line - a background session (NativeHistoryStore.unlockWithBackground), its prepared namespace, no account identity
         * and no Crypto. Only intake works through it: anything that needs the account key refuses. */
        internal fun attachBackground(history:NativeHistoryStore,session:HistorySession,request:(org.json.JSONObject)->org.json.JSONObject):NativeDmRuntime {
            check(Looper.myLooper()!=Looper.getMainLooper()) { "Native DM work must run off the UI thread" }
            demand(session.background && session.owner===history,VaultError.WRONG_SCOPE)
            val bound=NetDmV2Transport(session.account.account,request)
            return NativeDmRuntime(history,session,null,null,bound,bound,history.openHistoryNamespace(session,session.account))
        }
        /** Actual app transport: origin/identity checked before request and after response by NetPlugin. */
        fun attach(account:NativeAccountSlot,net:NetPlugin):NativeDmRuntime {
            account.requireV2Cutover() // Snapshot verification/key custody alone cannot enable migrated chats.
            val session=account.session;val identity=account.identity
            val connection=net.captureNativeConnection(session.account.account,identity,session.account.server)
            val bound=NetDmV2Transport(session.account.account,{ payload ->
                net.requestNative(session.account.account,payload,expectedIdentity=identity,expectedOrigin=session.account.server,expectedConnection=connection)
            })
            // After the cutover gate is qualified, ordinary runtime MUST use the prepared namespace.
            // Missing/corrupt namespace never falls through to the old slot-key record space.
            return NativeDmRuntime(account.history,session,account.crypto,identity,bound,bound,account.openHistoryNamespace(),connection)
        }
        /** Explicit SHADOW native NetPlugin qualification only. No ordinary cutover, enrollment,
         * migration or namespace creation. Requires the caller's already opened ready namespace. */
        fun attachNamespaceNetFixture(account:NativeAccountSlot,net:NetPlugin):NativeDmRuntime {
            check(Looper.myLooper()!=Looper.getMainLooper()) { "Native DM work must run off the UI thread" }
            val session=account.session;val identity=account.identity
            val connection=net.captureNativeConnection(session.account.account,identity,session.account.server)
            val bound=NetDmV2Transport(session.account.account,{ payload ->
                net.requestNative(session.account.account,payload,expectedIdentity=identity,
                    expectedOrigin=session.account.server,expectedConnection=connection)
            })
            return NativeDmRuntime(account.history,session,account.crypto,identity,bound,bound,
                account.openHistoryNamespace(),connection)
        }
        /** SHADOW qualification only with an explicit trusted backend; not exposed to Capacitor/JS.
         * Does not qualify real cutover, retire any source or change namespace readiness flags. */
        fun <T> attachNamespaceFixture(account:NativeAccountSlot,backend:T,connection:NativeDmConnection?=null):NativeDmRuntime
            where T:DmV2Transport,T:DmV2MessageTransport {
            check(Looper.myLooper()!=Looper.getMainLooper()) { "Native DM work must run off the UI thread" }
            val namespace=account.openHistoryNamespace()
            return NativeDmRuntime(account.history,account.session,account.crypto,account.identity,backend,backend,namespace,connection)
        }
        /** Dependency injection for trusted native backends/tests; not registered with Capacitor. */
        fun <T> attachFixture(history:NativeHistoryStore,session:HistorySession,crypto:CryptoPlugin,backend:T):NativeDmRuntime
            where T:DmV2Transport,T:DmV2MessageTransport {
            check(Looper.myLooper()!=Looper.getMainLooper()) { "Native DM work must run off the UI thread" }
            val identity=crypto.nativeIdentitySession() ?: throw VaultException(VaultError.LOCKED)
            return NativeDmRuntime(history,session,crypto,identity,backend,backend)
        }
    }
}
