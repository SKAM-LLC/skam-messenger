package com.skammessenger.history

import com.skammessenger.host.*

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Methods run on one application worker; cancel is atomic and never waits on storage/network.
 * Detached cleanup runs separately. Tickets are random process-local routing nonces, not auth,
 * not persistent account identifiers. Factories retain all native authentication/storage gates.
 */
internal class NativeDmTextGateway(
    private val available:()->Boolean,
    private val begin:(CharArray)->NativeDmTextAdmission,
    private val finish:(NativeDmTextAdmission)->NativeDmTextAccountSession,
    private val nonce:()->String,
    private val beginBiometric:((javax.crypto.Cipher)->NativeDmTextAdmission)?=null,
    private val capturedAvailable:()->Boolean={false}, // Fixed native private-page plumbing, never account/runtime authority.
) {
    data class Opened(val ticket:String,val account:HistoryAccount)
    /** Borrowed page source and exact native producers retained before acquisition.
     * close is fence/post only; returned is actual clean scope proof, never enqueue.
     * This adapter uses the existing Binding/Opening epochs, not a second owner. */
    internal interface CapturedEntry:Closeable {
        val returned:Boolean
        fun captureAccountErasure(owner:NativeDmTextAccountSession):NativeAccountErasure =
            throw VaultException(VaultError.UNAVAILABLE)
        fun codeRetryCurrent(error:Throwable):Boolean=false
        fun consumeCodeRetry():Boolean=false
        /** Whether this entry may open without a network - only one its code checked
         * (PIN, fingerprint, recovery phrase), never one opened by the device record alone. */
        fun offlineAllowed():Boolean=false
        /** Whether this phone asked the server to delete this account (its vault mark,
         * NativeHistoryStore.markDeletionRequested). */
        fun deletionRequested():Boolean=false
        /** The native delete after its native confirmation: the mark, then the server's two steps on this entry's line. */
        fun deleteOnServer(net:com.skammessenger.NetPlugin):Unit=throw VaultException(VaultError.UNAVAILABLE)
        /** An open refused because another device removed this phone, kept only to be
         * erased here; and that erase (before any session). */
        fun revokedErasable():Boolean=false
        /** This entry's line made without dialing, so it finishes on it as an
         * offline open does and its first socket comes by the page's reconnect at once; false when it may not (a device not
         * enrolled or removed - the ordinary first connect handles those). */
        fun prepareLocal(net:com.skammessenger.NetPlugin):Boolean=false
        fun captureRevokedErasure():NativeAccountErasure=throw VaultException(VaultError.UNAVAILABLE)
        fun finish(admission:NativeDmTextAdmission):NativeDmTextAccountSession
        fun connect(net:com.skammessenger.NetPlugin,name:String?):com.skammessenger.host.JSObject
        fun finishNetFixture(admission:NativeDmTextAdmission,net:com.skammessenger.NetPlugin):NativeDmTextAccountSession
    }
    private class Binding(val id:String,val epoch:Long,val account:HistoryAccount,
                          admission:NativeDmTextAdmission,val captured:CapturedEntry?=null,val capturedOnly:Boolean=false):Closeable {
        val alive=AtomicBoolean(true)
        val pending=AtomicReference<NativeDmTextAdmission?>(admission)
        val owner=AtomicReference<NativeDmTextAccountSession?>(null)
        fun fence() {
            alive.set(false);pending.get()?.fenceAccess();owner.get()?.fenceAccess()
        }
        override fun close() {
            fence()
            if(captured!=null) {captured.close();return} // Exact Lease owns admission/session independently.
            var first:Throwable?=null
            listOfNotNull(pending.getAndSet(null),owner.getAndSet(null)).forEach {
                try { it.close() } catch(error:Throwable) {
                    val old=first
                    if(old==null)first=error else if(old!==error)old.addSuppressed(error)
                }
            }
            first?.let { throw it }
        }
    }
    internal class Opening(val id:String,val epoch:Long,internal val detached:Closeable?,internal val capturedOnly:Boolean=false) {
        internal val captured=AtomicReference<CapturedEntry?>(null)
    }
    private val opening=AtomicReference<Opening?>(null)
    private val epoch=AtomicLong()
    private val active=AtomicReference<Binding?>(null)
    // Routing cancellation must retain an unsuccessful native predecessor's proof.
    private val retiringCaptured=AtomicReference<CapturedEntry?>(null)
    private fun rememberRetiring(scope:CapturedEntry?) {
        if(scope==null)return
        while(true) {
            val old=retiringCaptured.get()
            if(old===scope || (old!=null && !old.returned))return
            if(retiringCaptured.compareAndSet(old,scope))return
        }
    }
    fun isAvailable():Boolean=available()
    internal fun isCapturedAvailable():Boolean=capturedAvailable()
    /** A native entry is open now (its binding alive), for the cold-start check only. */
    fun hasOpenBinding():Boolean=active.get()?.alive?.get()==true
    /** Reserve before queueing work: an abort received before Argon2 starts still cancels the open. */
    fun reserveOpen(requestId:String):Opening=reserve(requestId,false)
    /** Native typed source only; cannot enter uncaptured code/biometric factories. */
    internal fun reserveCapturedOpen(requestId:String):Opening=reserve(requestId,true)
    /** Only an exact live pending CODE refusal may consume its own retry once. No id-based adoption. */
    internal fun resumeCapturedCode(requestId:String):Opening? {
        val pending=opening.get() ?: return null
        if(pending.id!=requestId)return null
        requireCapturedOpening(pending)
        demand(pending.capturedOnly && active.get()==null,VaultError.LOCKED)
        demand(pending.captured.get()?.consumeCodeRetry()==true,VaultError.LOCKED)
        requireCapturedOpening(pending);return pending
    }
    private fun reserve(requestId:String,capturedOnly:Boolean):Opening {
        demand(if(capturedOnly)capturedAvailable() else available(),VaultError.UNAVAILABLE)
        val attempt=epoch.incrementAndGet()
        val old=active.getAndUpdate { value->rememberRetiring(value?.captured);null }?.also {it.fence()}
        return Opening(requestId,attempt,old,capturedOnly).also { fresh ->
            opening.getAndUpdate { value->rememberRetiring(value?.captured?.get());fresh }?.captured?.get()?.close()
        }
    }
    fun open(code:CharArray,requestId:String=nonce()):Opened {
        val reservation=try { reserveOpen(requestId) } catch(error:Throwable) { code.fill('\u0000');throw error }
        return openReserved(code,reservation)
    }
    fun openReserved(code:CharArray,reservation:Opening):Opened =
        try { openWith(reservation) { begin(code) } } finally { code.fill('\u0000') }
    /** The lock screen's fingerprint, with the cipher the system prompt authorized for the one chosen account. */
    fun openBiometricReserved(authorized:javax.crypto.Cipher,reservation:Opening):Opened {
        val factory=beginBiometric ?: throw VaultException(VaultError.UNAVAILABLE)
        return openWith(reservation) { factory(authorized) }
    }
    /** Main-side detach for the typed path. A legacy live binding is never
     * silently recaptured or synchronously closed on Main. */
    internal fun closeCapturedPrevious(reservation:Opening) {
        val old=reservation.detached as? Binding ?: return
        demand(old.captured!=null,VaultError.UNAVAILABLE)
        old.close() // Fence/post only, before submitting the next provider.
    }
    internal fun requireCapturedOpening(reservation:Opening) {
        demand(if(reservation.capturedOnly)capturedAvailable() else available(),VaultError.UNAVAILABLE)
        demand(opening.get()===reservation && epoch.get()==reservation.epoch,VaultError.LOCKED)
    }
    internal fun retainCapturedOpening(reservation:Opening,scope:CapturedEntry) {
        requireCapturedOpening(reservation)
        demand(reservation.captured.compareAndSet(null,scope),VaultError.CONFLICT)
        try {requireCapturedOpening(reservation)} catch(error:Throwable) {scope.close();throw error}
    }
    internal fun cancelCapturedOpening(reservation:Opening,scope:CapturedEntry) {
        if(reservation.captured.get()!==scope)return
        rememberRetiring(scope)
        if(!opening.compareAndSet(reservation,null))return
        epoch.compareAndSet(reservation.epoch,reservation.epoch+1)
        val binding=active.get() ?: return
        if(binding.epoch==reservation.epoch && binding.captured===scope && active.compareAndSet(binding,null))binding.fence()
    }
    internal fun openCapturedReserved(reservation:Opening,scope:CapturedEntry,admit:()->NativeDmTextAdmission):Opened {
        requireCapturedOpening(reservation)
        demand(reservation.captured.get()===scope,VaultError.WRONG_SCOPE)
        requirePreviousCapturedReturns(reservation)
        return openWith(reservation,scope,admit)
    }
    internal fun requirePreviousCapturedReturns(reservation:Opening) {
        val predecessor=retiringCaptured.get()
        if(predecessor!=null && !predecessor.returned)android.util.Log.w("SKAM","open refused: the previous page open has not returned")
        demand(predecessor==null || predecessor.returned,VaultError.UNAVAILABLE)
        val old=reservation.detached as? Binding
        if(old!=null && old.captured?.returned!=true)android.util.Log.w("SKAM","open refused: the previous binding has not returned")
        demand(old==null || old.captured?.returned==true,VaultError.UNAVAILABLE) // Read proof only, no queue/self join.
    }
    private fun openWith(reservation:Opening,captured:CapturedEntry?=null,admit:()->NativeDmTextAdmission):Opened {
        var admission:NativeDmTextAdmission?=null
        var binding:Binding?=null
        try {
            // A captured-only reservation NEVER reaches either ordinary begin factory.
            demand(if(reservation.capturedOnly)captured!=null && capturedAvailable() else available(),VaultError.UNAVAILABLE)
            if(captured==null)reservation.detached?.close()
            val attempt=reservation.epoch
            demand(opening.get()===reservation && epoch.get()==attempt,VaultError.LOCKED)
            admission=admit()
            demand(epoch.get()==attempt,VaultError.LOCKED)
            binding=Binding(nonce(),attempt,admission.account(),admission,captured,reservation.capturedOnly)
            demand(active.compareAndSet(null,binding),VaultError.LOCKED)
            requireBinding(binding.id)
            return Opened(binding.id,binding.account)
        } catch(error:Throwable) {
            // A proven original CODE/BACKOFF refusal has no Admission/Binding. Keep the SAME OPEN loan.
            // Cancellation/source loss or any independent cleanup fault fails this private witness check.
            if(admission==null && binding==null && reservation.capturedOnly && captured!=null &&
                reservation.captured.get()===captured && opening.get()===reservation && epoch.get()==reservation.epoch &&
                capturedAvailable() && captured.codeRetryCurrent(error))throw error
            rememberRetiring(captured)
            opening.compareAndSet(reservation,null)
            binding?.let { active.compareAndSet(it,null) }
            try { if(binding!=null)binding.close() else if(captured!=null)captured.close() else admission?.close() }
            catch(cleanup:Throwable) { if(cleanup!==error)error.addSuppressed(cleanup) }
            throw error
        }
    }
    fun authenticate(ticket:String)=authenticateWith(ticket,null)
    /** Fixed SHADOW endpoint only; no caller finish callback or product gate override. */
    internal fun authenticateNetFixtureCaptured(ticket:String,net:com.skammessenger.NetPlugin)=authenticateWith(ticket,net)
    private fun authenticateWith(ticket:String,fixture:com.skammessenger.NetPlugin?) {
        val binding=requireBinding(ticket)
        if(binding.owner.get()!=null) { requireBinding(ticket);return }
        val admission=binding.pending.get() ?: throw VaultException(VaultError.CONFLICT)
        var owner:NativeDmTextAccountSession?=null
        try {
            owner=if(fixture!=null)checkNotNull(binding.captured).finishNetFixture(admission,fixture)
                else binding.captured?.finish(admission) ?: finish(admission)
            demand(binding.owner.compareAndSet(null,owner),VaultError.CONFLICT)
            requireBinding(ticket)
            binding.pending.compareAndSet(admission,null)
            admission.close() // Transfer is sticky; never closes the new owner.
            requireBinding(ticket)
        } catch(error:Throwable) {
            // Point 25: a removed phone's open stays bound - nothing started on it - so its account can be erased here.
            if(owner==null && com.skammessenger.isDeviceRevoked(error) && binding.captured?.revokedErasable()==true)throw error
            rememberRetiring(binding.captured)
            active.compareAndSet(binding,null);binding.fence()
            try { if(binding.captured==null)owner?.close() } catch(cleanup:Throwable) { if(cleanup!==error)error.addSuppressed(cleanup) }
            try { binding.close() } catch(cleanup:Throwable) { if(cleanup!==error)error.addSuppressed(cleanup) }
            throw error
        }
    }
    internal fun hasCapturedBinding():Boolean=active.get()?.captured!=null
    internal fun hasCapturedScopes():Boolean=retiringCaptured.get()!=null || opening.get()?.captured?.get()!=null || hasCapturedBinding()
    internal fun capturedCleanupReturned():Boolean=retiringCaptured.get()?.returned!=false &&
        opening.get()?.captured?.get()?.returned!=false && active.get()?.captured?.returned!=false
    internal fun capturedBindingTicket():String {
        val binding=active.get() ?: throw VaultException(VaultError.LOCKED)
        requireBinding(binding.id);demand(binding.captured!=null,VaultError.UNAVAILABLE);return binding.id
    }
    internal fun connectCaptured(net:com.skammessenger.NetPlugin,name:String?,ticket:String):com.skammessenger.host.JSObject {
        val binding=active.get() ?: throw VaultException(VaultError.LOCKED)
        demand(binding.id==ticket,VaultError.LOCKED)
        requireBinding(binding.id)
        val exact=binding.captured ?: throw VaultException(VaultError.UNAVAILABLE)
        try {
            val reply=exact.connect(net,name)
            requireBinding(binding.id);return reply
        } catch(error:Throwable) {
            // A failed first connect still ends the entry. A failed REconnect (the owner
            // is open) keeps it when the failure is ordinary (no network, a refused sign-in) or a vault refusal (the page locks
            // on LOCKED itself): local reading and the offline queue go on, the page tries again later.
            // Review P3 (2026-10-12): a scope/integrity refusal (WRONG_SCOPE, INVALID, CORRUPT...) still ends the entry.
            // A first connect that met only the network
            // keeps a still current entry too - authenticate then opens the vault on its empty line. A sign-in refusal of the
            // server (suspended, update required, any other answer) still ends it. Review H1 (2026-10-14): an account the server
            // deleted is kept as well, so its open owner can be erased from this phone; the page then offers only that erase.
            // Offline only with a code - an entry opened by the device record that meets
            // no network ends, and the page hears why (NativeOfflineCodeRequired).
            val first=binding.owner.get()==null
            val offline=first && com.skammessenger.isOfflineNetOutcome(error)
            val current=first && runCatching {requireBinding(binding.id)}.isSuccess
            val keep=if(!first)com.skammessenger.isOrdinaryNetOutcome(error,false) ||
                (error is VaultException && error.code in setOf(VaultError.LOCKED,VaultError.UNAVAILABLE,VaultError.CONFLICT))
                // A deletion refusal keeps the entry only when this phone asked for the deletion: then it is erased (decision 2).
                else current && ((offline && exact.offlineAllowed()) ||
                    (com.skammessenger.isDeletedAccountRefusal(error) && runCatching {exact.deletionRequested()}.getOrDefault(false)))
            if(!keep)cancel(binding.id)?.close()
            if(offline && current && !keep)throw com.skammessenger.NativeOfflineCodeRequired(error)
            throw error
        }
    }
    /** The open entry, before its first connect, gets its line without dialing
     * ([CapturedEntry.prepareLocal]); false: the ordinary first connect. */
    internal fun prepareLocalCaptured(net:com.skammessenger.NetPlugin,ticket:String):Boolean {
        val binding=active.get() ?: throw VaultException(VaultError.LOCKED)
        demand(binding.id==ticket,VaultError.LOCKED)
        requireBinding(binding.id)
        if(binding.owner.get()!=null)return false
        val exact=binding.captured ?: return false
        val local=exact.prepareLocal(net)
        requireBinding(binding.id);return local
    }
    /** See [CapturedEntry.deleteOnServer]. */
    internal fun deleteOnServer(ticket:String,net:com.skammessenger.NetPlugin) {
        val binding=requireBinding(ticket);requireOwner(binding)
        (binding.captured ?: throw VaultException(VaultError.UNAVAILABLE)).deleteOnServer(net)
    }
    /** Point 25: the erase of the account on a phone another device removed; its open never got a session. */
    internal fun captureRevokedErasure(ticket:String):NativeAccountErasure {
        val binding=requireBinding(ticket);demand(binding.owner.get()==null,VaultError.CONFLICT)
        val captured=binding.captured ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(captured.revokedErasable(),VaultError.CONFLICT)
        val erasure=captured.captureRevokedErasure()
        try { requireBinding(ticket);return erasure } catch(error:Throwable) { erasure.close();throw error }
    }
    internal fun deletionRequested(ticket:String):Boolean {
        val binding=requireBinding(ticket);requireOwner(binding)
        val result=(binding.captured ?: throw VaultException(VaultError.UNAVAILABLE)).deletionRequested()
        requireBinding(ticket);return result
    }
    fun prepareMessage(ticket:String,draft:NativeDmMessageDraft):DmFanoutManifest {
        val binding=requireBinding(ticket)
        val result=requireOwner(binding).prepareMessage(draft)
        requireBinding(ticket);return result
    }
    fun prepare(ticket:String,draft:NativeDmTextDraft):DmFanoutManifest {
        val binding=requireBinding(ticket)
        val result=requireOwner(binding).prepareText(draft)
        requireBinding(ticket);return result
    }
    fun page(ticket:String,peer:String,after:Long,limit:Int):HistoryPage {
        val binding=requireBinding(ticket)
        val result=requireOwner(binding).textPage(peer,after,limit)
        try { requireBinding(ticket);return result }
        catch(error:Throwable) { result.messages.forEach { it.wipe() };throw error }
    }
    fun tail(ticket:String,peer:String,limit:Int):HistoryPage {
        val binding=requireBinding(ticket)
        val result=requireOwner(binding).textTail(peer,limit)
        try { requireBinding(ticket);return result }
        catch(error:Throwable) { result.messages.forEach { it.wipe() };throw error }
    }
    fun tails(ticket:String,peers:List<String>,limit:Int):List<HistoryPage> {
        val binding=requireBinding(ticket)
        val result=requireOwner(binding).textTails(peers,limit)
        try { requireBinding(ticket);return result }
        catch(error:Throwable) { result.forEach { p -> p.messages.forEach { it.wipe() } };throw error }
    }
    /** All of this device's chat marks for the given chats, read in one owner admission. */
    /** What waits on the server for this account's device, shown before it is decrypted (or null). */
    fun queueSummary(ticket:String,quick:Boolean=false):com.skammessenger.ratchet.QueueSummary? {
        val b=requireBinding(ticket);val r=requireOwner(b).queueSummary(quick);requireBinding(ticket);return r
    }
    /** [kinds]: only these marks are read. */
    fun chatMarks(ticket:String,peers:List<String>,kinds:Collection<NativeHistoryStore.ChatMark> = NativeHistoryStore.ChatMark.entries):Map<NativeHistoryStore.ChatMark,Map<String,Long>> {
        val binding=requireBinding(ticket);val owner=requireOwner(binding)
        val result=kinds.distinct().associateWith { owner.chatMarks(it,peers) }
        requireBinding(ticket);return result
    }
    /** Links without the internet: NativeDmRuntime.tellLinks / linkKeys / linksOwed for this account. */
    fun tellLinks(ticket:String,peers:List<String>,wake:Boolean=false):Int { val b=requireBinding(ticket);val r=requireOwner(b).tellLinks(peers,wake);requireBinding(ticket);return r }
    fun linkKeys(ticket:String,peers:List<String>):Map<Pair<String,String>,ByteArray> {
        val b=requireBinding(ticket);val r=requireOwner(b).linkKeys(peers)
        try { requireBinding(ticket);return r } catch(e:Throwable) { r.values.forEach { it.fill(0) };throw e }
    }
    fun linksOwed(ticket:String,peers:List<String>):List<String> { val b=requireBinding(ticket);val r=requireOwner(b).linksOwed(peers);requireBinding(ticket);return r }
    fun addLinkUpload(ticket:String,id:String,kind:String) { val b=requireBinding(ticket);requireOwner(b).addLinkUpload(id,kind);requireBinding(ticket) }
    fun linkUploads(ticket:String):List<Pair<String,String>> { val b=requireBinding(ticket);val r=requireOwner(b).linkUploads();requireBinding(ticket);return r }
    fun dropLinkUpload(ticket:String,id:String) { val b=requireBinding(ticket);requireOwner(b).dropLinkUpload(id);requireBinding(ticket) }
    fun linkModes(ticket:String,peers:List<String>):Map<String,Long> { val b=requireBinding(ticket);val r=requireOwner(b).linkModes(peers);requireBinding(ticket);return r }
    fun linkChosen(ticket:String):List<String>? { val b=requireBinding(ticket);val r=requireOwner(b).linkChosen();requireBinding(ticket);return r }
    fun makeLinkChosen(ticket:String,candidates:List<String>):List<String> { val b=requireBinding(ticket);val r=requireOwner(b).makeLinkChosen(candidates);requireBinding(ticket);return r }
    fun linkInvite(ticket:String,peer:String):Long? { val b=requireBinding(ticket);val r=requireOwner(b).linkInvite(peer);requireBinding(ticket);return r }
    fun linkAnswers(ticket:String,peers:List<String>,role:Int,transcript:ByteArray):List<ByteArray> {
        val b=requireBinding(ticket);val r=requireOwner(b).linkAnswers(peers,role,transcript);requireBinding(ticket);return r }
    fun takeLinkAnswers(ticket:String,peers:List<String>,role:Int,transcript:ByteArray,entries:List<ByteArray>):Int {
        val b=requireBinding(ticket);val r=requireOwner(b).takeLinkAnswers(peers,role,transcript,entries);requireBinding(ticket);return r }
    fun linksWaiting(ticket:String,peers:List<String>):Boolean { val b=requireBinding(ticket);val r=requireOwner(b).linksWaiting(peers);requireBinding(ticket);return r }
    fun keepLinkPair(ticket:String,peer:String,device:String,mine:ByteArray,theirs:ByteArray):Long {
        val b=requireBinding(ticket);val r=requireOwner(b).keepLinkPair(peer,device,mine,theirs);requireBinding(ticket);return r }
    fun linkSelf(ticket:String):Pair<String,String> { val b=requireBinding(ticket);val r=requireOwner(b).linkSelf();requireBinding(ticket);return r }
    fun dropLinkInvite(ticket:String,peer:String) { val b=requireBinding(ticket);requireOwner(b).dropLinkInvite(peer);requireBinding(ticket) }
    fun keepCallTrace(ticket:String,peer:String,callId:String,outcome:String,durationMs:Long?,logicalId:String,at:Long) {
        val b=requireBinding(ticket);requireOwner(b).keepCallTrace(peer,callId,outcome,durationMs,logicalId,at);requireBinding(ticket) }
    fun putLinkMode(ticket:String,peer:String,code:Long) { val b=requireBinding(ticket);requireOwner(b).putLinkMode(peer,code);requireBinding(ticket) }
    fun forgetLink(ticket:String,peer:String) { val b=requireBinding(ticket);requireOwner(b).forgetLink(peer);requireBinding(ticket) }
    fun linkPermit(ticket:String,peer:String):Int? { val b=requireBinding(ticket);val r=requireOwner(b).linkPermit(peer);requireBinding(ticket);return r }
    fun putLinkPermit(ticket:String,peer:String,bits:Int) { val b=requireBinding(ticket);requireOwner(b).putLinkPermit(peer,bits);requireBinding(ticket) }
    fun workersText(ticket:String):String { val b=requireBinding(ticket);val r=requireOwner(b).workersText();requireBinding(ticket);return r }
    fun linkDelivered(ticket:String):Boolean { val b=requireBinding(ticket);val r=requireOwner(b).linkDelivered();requireBinding(ticket);return r }
    fun groupWriteRefusal(ticket:String,group:Long):String? { val b=requireBinding(ticket);val r=requireOwner(b).groupWriteRefusal(group);requireBinding(ticket);return r }
    fun offerLinkedTo(ticket:String,account:String):Int { val b=requireBinding(ticket);val r=requireOwner(b).offerLinkedTo(account);requireBinding(ticket);return r }
    fun offerRelayed(ticket:String):Int { val b=requireBinding(ticket);val r=requireOwner(b).offerRelayed();requireBinding(ticket);return r }
    fun receiveLinkedGroup(ticket:String,account:String,device:String,envelopeText:String,sig:String):Pair<String,Boolean> {
        val b=requireBinding(ticket);val r=requireOwner(b).receiveLinkedGroup(account,device,envelopeText,sig);requireBinding(ticket);return r }
    fun receiveLinked(ticket:String,account:String,device:String,envelopeText:String,sig:String):Pair<String,Boolean> {
        val b=requireBinding(ticket);val r=requireOwner(b).receiveLinked(account,device,envelopeText,sig);requireBinding(ticket);return r }
    /** Every direct chat's newest call time (ChatMark.CALLS), peer -> time. */
    fun callMarks(ticket:String,limit:Int=2000):Map<String,Long> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).callMarks(limit);requireBinding(ticket);return result
    }
    fun setChatMark(ticket:String,mark:NativeHistoryStore.ChatMark,peer:String,at:Long) {
        val binding=requireBinding(ticket);requireOwner(binding).setChatMark(mark,peer,at)
        requireBinding(ticket)
    }
    fun acceptGroupInvitation(ticket:String,peer:String,logicalId:String,expected:Pair<Long,String>?=null):DmGroupInvitation {
        val binding=requireBinding(ticket);val result=requireOwner(binding).acceptGroupInvitation(peer,logicalId,expected)
        requireBinding(ticket);return result
    }
    fun groupInvitation(ticket:String,group:Long,invitationId:String):DmGroupInvitation? {
        val binding=requireBinding(ticket);val result=requireOwner(binding).groupInvitation(group,invitationId)
        requireBinding(ticket);return result
    }
    // ---------- Groups v2 (2026-10-07): each call bound to its ticket like the chat calls ----------
    fun groupChats(ticket:String,afterRecordId:String?,limit:Int):Pair<HistoryGroupChatPage,Map<Long,NativeGroupView?>> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).groupChats(afterRecordId,limit);requireBinding(ticket);return result
    }
    fun groupView(ticket:String,group:Long):NativeGroupView? {
        val binding=requireBinding(ticket);val result=requireOwner(binding).groupView(group);requireBinding(ticket);return result
    }
    fun groupPendingInvitees(ticket:String,group:Long):List<String> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).groupPendingInvitees(group);requireBinding(ticket);return result
    }
    fun closeGroup(ticket:String,group:Long):com.skammessenger.ratchet.AcceptedRosterHead {
        val binding=requireBinding(ticket);val result=requireOwner(binding).closeGroup(group);requireBinding(ticket);return result
    }
    fun changeGroupRoster(ticket:String,group:Long,kind:String,peer:String):com.skammessenger.ratchet.AcceptedRosterHead {
        val binding=requireBinding(ticket);val result=requireOwner(binding).changeGroupRoster(group,kind,peer);requireBinding(ticket);return result
    }
    fun setPushNames(ticket:String,names:Map<String,String>):Boolean {
        val binding=requireBinding(ticket);val kept=requireOwner(binding).setPushNames(names);requireBinding(ticket);return kept
    }
    fun pushSettingsChanged(ticket:String) {
        val binding=requireBinding(ticket);requireOwner(binding).pushSettingsChanged();requireBinding(ticket)
    }
    fun pushChoice(ticket:String):NativeDmTextAccountSession.PushChoice {
        val binding=requireBinding(ticket);val result=requireOwner(binding).pushChoice();requireBinding(ticket);return result
    }
    fun setPushChoice(ticket:String,on:Boolean) {
        val binding=requireBinding(ticket);requireOwner(binding).setPushChoice(on);requireBinding(ticket)
    }
    fun leaveGroup(ticket:String,group:Long):DmGroupExit {
        val binding=requireBinding(ticket);val result=requireOwner(binding).leaveGroup(group);requireBinding(ticket);return result
    }
    fun signJoinApproval(ticket:String,group:Long,account:String,requestId:String,issued:String):org.json.JSONObject {
        val binding=requireBinding(ticket);val result=requireOwner(binding).signJoinApproval(group,account,requestId,issued);requireBinding(ticket);return result
    }
    fun deviceEvidenceCurrent(ticket:String,account:String,device:String,epoch:Long,listRevision:Long):Boolean {
        val binding=requireBinding(ticket);val result=requireOwner(binding).deviceEvidenceCurrent(account,device,epoch,listRevision);requireBinding(ticket);return result
    }
    fun groupList(ticket:String):List<DmGroupDirectoryEntry> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).groupList();requireBinding(ticket);return result
    }
    fun groupChatMarks(ticket:String,groups:List<Long>):Map<Long,DmGroupChatMarks> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).groupChatMarks(groups);requireBinding(ticket);return result
    }
    fun setGroupChatMark(ticket:String,group:Long,mark:NativeHistoryStore.ChatMark,at:Long) {
        val binding=requireBinding(ticket);requireOwner(binding).setGroupChatMark(group,mark,at);requireBinding(ticket)
    }
    fun groupPage(ticket:String,group:Long,after:Long,limit:Int):HistoryPage {
        val binding=requireBinding(ticket);val result=requireOwner(binding).groupPage(group,after,limit)
        try { requireBinding(ticket);return result } catch(error:Throwable) { result.messages.forEach { it.wipe() };throw error }
    }
    fun groupTails(ticket:String,groups:List<Long>,limit:Int):List<HistoryPage> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).groupTails(groups,limit)
        try { requireBinding(ticket);return result } catch(error:Throwable) { result.forEach { p -> p.messages.forEach { it.wipe() } };throw error }
    }
    fun groupTail(ticket:String,group:Long,limit:Int):HistoryPage {
        val binding=requireBinding(ticket);val result=requireOwner(binding).groupTail(group,limit)
        try { requireBinding(ticket);return result } catch(error:Throwable) { result.messages.forEach { it.wipe() };throw error }
    }
    fun createGroup(ticket:String,requestId:String,name:String):com.skammessenger.ratchet.AcceptedRosterHead {
        val binding=requireBinding(ticket);val result=requireOwner(binding).createGroup(requestId,name);requireBinding(ticket);return result
    }
    /** «Устройства»: this account's phones, and another one removed. */
    fun ownDevices(ticket:String):List<com.skammessenger.ratchet.OwnDevice> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).ownDevices();requireBinding(ticket);return result
    }
    fun revokeDevice(ticket:String,device:String) {
        val binding=requireBinding(ticket);requireOwner(binding).revokeDevice(device);requireBinding(ticket)
    }
    // «Пространства»
    fun spaceDocuments(ticket:String):List<Pair<String,String>> { val b=requireBinding(ticket);val r=requireOwner(b).spaceDocuments();requireBinding(ticket);return r }
    fun nextSpaceRevision(ticket:String,space:String):Pair<Long,String?> { val b=requireBinding(ticket);val r=requireOwner(b).nextSpaceRevision(space);requireBinding(ticket);return r }
    fun ownsGroup(ticket:String,group:Long):Boolean { val b=requireBinding(ticket);val r=requireOwner(b).ownsGroup(group);requireBinding(ticket);return r }
    fun keepOwnSpace(ticket:String,payload:String,sig:String) { val b=requireBinding(ticket);requireOwner(b).keepOwnSpace(payload,sig);requireBinding(ticket) }
    fun shareSpaceDocument(ticket:String,group:Long,space:String,revision:Long,document:String):NativeDmRuntime.SpaceShareResult {
        val b=requireBinding(ticket);val r=requireOwner(b).shareSpaceDocument(group,space,revision,document);requireBinding(ticket);return r }
    fun preparePayout(ticket:String,space:String,period:String,members:List<String>,extra:Set<String>):NativeDmRuntime.PreparedPayout {
        val b=requireBinding(ticket);val r=requireOwner(b).preparePayout(space,period,members,extra);requireBinding(ticket);return r }
    /** Native only (the wallet's report): never reached from a page route. */
    fun settlePayout(ticket:String,space:String,moves:List<Triple<String,com.skammessenger.spaces.PayoutJournal.State,String?>>) {
        val b=requireBinding(ticket);requireOwner(b).settlePayout(space,moves);requireBinding(ticket) }
    fun releaseOrphanPayouts(ticket:String,space:String,live:Set<String>):Int { val b=requireBinding(ticket);val r=requireOwner(b).releaseOrphanPayouts(space,live);requireBinding(ticket);return r }
    fun resendOwnSpaces(ticket:String):Int { val b=requireBinding(ticket);val r=requireOwner(b).resendOwnSpaces();requireBinding(ticket);return r }
    fun payrollBook(ticket:String,space:String):String? { val b=requireBinding(ticket);val r=requireOwner(b).payrollBook(space);requireBinding(ticket);return r }
    fun putPayrollTerms(ticket:String,space:String,terms:Map<String,com.skammessenger.spaces.PayrollBook.Terms>,sales:Map<String,Map<String,Long>>) {
        val b=requireBinding(ticket);requireOwner(b).putPayrollTerms(space,terms,sales);requireBinding(ticket) }
    fun inviteToGroup(ticket:String,group:Long,peer:String):DmGroupSentInvite {
        val binding=requireBinding(ticket);val result=requireOwner(binding).inviteToGroup(group,peer);requireBinding(ticket);return result
    }
    fun addGroupMember(ticket:String,group:Long,peer:String):com.skammessenger.ratchet.AcceptedRosterHead {
        val binding=requireBinding(ticket);val result=requireOwner(binding).addGroupMember(group,peer);requireBinding(ticket);return result
    }
    fun joinGroup(ticket:String,group:Long,invitationId:String):com.skammessenger.ratchet.AcceptedRosterHead {
        val binding=requireBinding(ticket);val result=requireOwner(binding).joinGroup(group,invitationId);requireBinding(ticket);return result
    }
    fun setGroupInfo(ticket:String,group:Long,name:String?,photo:com.skammessenger.ratchet.GroupPhoto?=null,
                     keepPhoto:Boolean=false):com.skammessenger.ratchet.AcceptedRosterHead {
        val binding=requireBinding(ticket);val result=requireOwner(binding).setGroupInfo(group,name,photo,keepPhoto);requireBinding(ticket);return result
    }
    fun setOwnProfile(ticket:String,photo:com.skammessenger.ratchet.GroupPhoto?):ProfileCard {
        val binding=requireBinding(ticket);val result=requireOwner(binding).setOwnProfile(photo);requireBinding(ticket)
        com.skammessenger.chats.ProfilePhotoSignal.changed(binding.account.account);return result
    }
    /** Whether the open account has an opening PIN (no PIN: locking it would leave nothing to open it with). */
    fun pinEnabled(ticket:String):Boolean { val binding=requireBinding(ticket);val r=requireOwner(binding).walletPinEnabled();requireBinding(ticket);return r }
    fun setOwnFrame(ticket:String,frame:String?) { val binding=requireBinding(ticket);requireOwner(binding).setOwnFrame(frame);requireBinding(ticket) }
    fun photoAudience(ticket:String):PhotoAudience { val binding=requireBinding(ticket);val r=requireOwner(binding).photoAudience();requireBinding(ticket);return r }
    fun setPhotoAudience(ticket:String,a:PhotoAudience):Boolean { val binding=requireBinding(ticket);val r=requireOwner(binding).setPhotoAudience(a);requireBinding(ticket);return r }
    fun photoPeople(ticket:String):List<String> { val binding=requireBinding(ticket);val r=requireOwner(binding).photoPeople();requireBinding(ticket);return r }
    fun profileFrames(ticket:String,peers:List<String>):Map<String,String?> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).profileFrames(peers);requireBinding(ticket);return result
    }
    fun profilePhotos(ticket:String,peers:List<String>):Map<String,com.skammessenger.ratchet.GroupPhoto?> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).profilePhotos(peers);requireBinding(ticket);return result
    }
    fun setOwnGift(ticket:String,gift:com.skammessenger.ratchet.GiftProfile):ProfileCard {
        val binding=requireBinding(ticket);val result=requireOwner(binding).setOwnGift(gift);requireBinding(ticket);return result
    }
    fun giftProfiles(ticket:String,peers:List<String>):Map<String,com.skammessenger.ratchet.GiftProfile?> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).giftProfiles(peers);requireBinding(ticket);return result
    }
    fun profilePhotoBytes(ticket:String,peer:String):ByteArray? {
        val binding=requireBinding(ticket);val result=requireOwner(binding).profilePhotoBytes(peer)
        try { requireBinding(ticket) } catch(e:Throwable) { result?.fill(0);throw e }
        return result
    }
    fun keepMediaChunk(ticket:String,id:String,kind:String,size:Int,offset:Int,chunk:ByteArray,outbox:Boolean=false):Boolean {
        val binding=requireBinding(ticket);val result=requireOwner(binding).keepMediaChunk(id,kind,size,offset,chunk,outbox);requireBinding(ticket);return result
    }
    fun forgetOutboxPart(ticket:String,id:String):Boolean {
        val binding=requireBinding(ticket);val result=requireOwner(binding).forgetOutboxPart(id);requireBinding(ticket);return result
    }
    fun outboxRows(ticket:String):List<Pair<String,String>> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).outboxRows();requireBinding(ticket);return result
    }
    fun putOutboxRow(ticket:String,id:String,json:String) {
        val binding=requireBinding(ticket);requireOwner(binding).putOutboxRow(id,json);requireBinding(ticket)
    }
    fun removeOutboxRow(ticket:String,id:String):Boolean {
        val binding=requireBinding(ticket);val result=requireOwner(binding).removeOutboxRow(id);requireBinding(ticket);return result
    }
    /** The open account's interface settings and chat background photo. */
    fun uiSettings(ticket:String):Pair<String?,ByteArray?> {
        val binding=requireBinding(ticket);val owner=requireOwner(binding)
        val (settings,photo)=owner.uiSettingsAndPhoto() // One store admission.
        try { requireBinding(ticket) } catch(error:Throwable) { photo?.fill(0);throw error }
        return settings to photo
    }
    /** The messages removed from the open account's own view of [chat]. */
    fun hiddenMessages(ticket:String,chat:String):Set<String> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).hiddenMessages(chat);requireBinding(ticket);return result
    }
    fun hideMessages(ticket:String,chat:String,ids:List<String>) {
        val binding=requireBinding(ticket);requireOwner(binding).hideMessages(chat,ids);requireBinding(ticket)
    }
    /** The chat list's kept lines (NativeChatLines). */
    fun chatLinesJournal(ticket:String):NativeChatLines.Journal {
        val binding=requireBinding(ticket);val result=requireOwner(binding).chatLinesJournal();requireBinding(ticket);return result
    }
    fun chatLines(ticket:String,chats:List<String>):Map<String,NativeChatLines.Kept> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).chatLines(chats);requireBinding(ticket);return result
    }
    fun putChatLine(ticket:String,chat:String,line:com.skammessenger.chats.ChatSummary.Line,seen:Long,cleared:Long,expected:Long,volatile:Boolean,policy:String):Long? {
        val binding=requireBinding(ticket);val result=requireOwner(binding).putChatLine(chat,line,seen,cleared,expected,volatile,policy);requireBinding(ticket);return result
    }
    fun putChatLines(ticket:String,puts:List<com.skammessenger.chats.LinePut>):List<Long?> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).putChatLines(puts);requireBinding(ticket);return result
    }
    fun moderationDecisions(ticket:String,chat:String):Map<String,Boolean> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).moderationDecisions(chat);requireBinding(ticket);return result
    }
    fun keepModerationDecisions(ticket:String,chat:String,decided:Map<String,Boolean>) {
        val binding=requireBinding(ticket);requireOwner(binding).keepModerationDecisions(chat,decided);requireBinding(ticket)
    }
    /** The settings of the account a code has just opened - before its sign-in too (the open admission),
     * for the kept chat list (StartSnapshot.PIN_SETTING). */
    fun openedUiSettingsText(ticket:String):String? {
        val binding=requireBinding(ticket)
        val result=binding.owner.get()?.uiSettings() ?: (binding.pending.get() ?: throw VaultException(VaultError.LOCKED)).uiSettings()
        requireBinding(ticket);return result
    }
    /** The settings alone (no photo read): the sign-in's fast path. */
    fun uiSettingsText(ticket:String):String? {
        val binding=requireBinding(ticket);val result=requireOwner(binding).uiSettings();requireBinding(ticket);return result
    }
    fun putUiSettings(ticket:String,json:String?) {
        val binding=requireBinding(ticket);requireOwner(binding).putUiSettings(json);requireBinding(ticket)
    }
    /** The chat list's kept lines (the caller wipes them), or null. */
    fun listLines(ticket:String):ByteArray? {
        val binding=requireBinding(ticket);val result=requireOwner(binding).listLines()
        try { requireBinding(ticket) } catch(e:Throwable) { result?.fill(0);throw e };return result
    }
    fun putListLines(ticket:String,bytes:ByteArray?) {
        val binding=requireBinding(ticket);requireOwner(binding).putListLines(bytes);requireBinding(ticket)
    }
    fun putUiPhoto(ticket:String,bytes:ByteArray?) {
        val binding=requireBinding(ticket);requireOwner(binding).putUiPhoto(bytes);requireBinding(ticket)
    }
    fun keptMediaChunk(ticket:String,id:String,offset:Int,outbox:Boolean=false):Pair<Int,ByteArray>? {
        val binding=requireBinding(ticket);val result=requireOwner(binding).keptMediaChunk(id,offset,outbox)
        try { requireBinding(ticket) } catch(e:Throwable) { result?.second?.fill(0);throw e }
        return result
    }
    fun hasKeptMedia(ticket:String,id:String):Boolean {
        val binding=requireBinding(ticket);val result=requireOwner(binding).hasKeptMedia(id);requireBinding(ticket);return result
    }
    fun forgetMedia(ticket:String,id:String):Boolean {
        val binding=requireBinding(ticket);val result=requireOwner(binding).forgetMedia(id);requireBinding(ticket);return result
    }
    fun clearKeptMedia(ticket:String):Int {
        val binding=requireBinding(ticket);val result=requireOwner(binding).clearKeptMedia();requireBinding(ticket);return result
    }
    fun keptMediaUsage(ticket:String):Pair<Int,Long> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).keptMediaUsage();requireBinding(ticket);return result
    }
    fun keptMediaIds(ticket:String):List<String> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).keptMediaIds();requireBinding(ticket);return result
    }
    fun verifiedPeers(ticket:String):List<String> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).verifiedPeers();requireBinding(ticket);return result
    }
    fun setVerified(ticket:String,peer:String,verified:Boolean):Boolean {
        val binding=requireBinding(ticket);val result=requireOwner(binding).setVerified(peer,verified);requireBinding(ticket);return result
    }
    fun putProfilePhotoBytes(ticket:String,peer:String,id:String,bytes:ByteArray) {
        val binding=requireBinding(ticket);requireOwner(binding).putProfilePhotoBytes(peer,id,bytes);requireBinding(ticket)
        com.skammessenger.chats.ProfilePhotoSignal.changed(peer)
    }
    fun groupPhoto(ticket:String,group:Long):ByteArray? {
        val binding=requireBinding(ticket);val result=requireOwner(binding).groupPhoto(group)
        try { requireBinding(ticket) } catch(e:Throwable) { result?.fill(0);throw e }
        return result
    }
    fun putGroupPhoto(ticket:String,group:Long,id:String,bytes:ByteArray) {
        val binding=requireBinding(ticket);requireOwner(binding).putGroupPhoto(group,id,bytes);requireBinding(ticket)
    }
    fun sendGroup(ticket:String,draft:NativeGroupMessageDraft):DmGroupSend {
        val binding=requireBinding(ticket);val result=requireOwner(binding).sendGroup(draft);requireBinding(ticket);return result
    }
    /** The chat list's heads of [peers] only (at most 100), as one page. */
    fun chatHeads(ticket:String,peers:List<String>):HistoryChatPage {
        val binding=requireBinding(ticket);val result=requireOwner(binding).chatHeads(peers);requireBinding(ticket);return result
    }
    /** The group list's heads of [groups] only (at most 100), with their views. */
    fun groupHeads(ticket:String,groups:List<Long>):Pair<HistoryGroupChatPage,Map<Long,NativeGroupView?>> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).groupHeads(groups);requireBinding(ticket);return result
    }
    fun chats(ticket:String,afterRecordId:String?,limit:Int):HistoryChatPage {
        val binding=requireBinding(ticket)
        val result=requireOwner(binding).chats(afterRecordId,limit)
        requireBinding(ticket);return result
    }
    /** Another phone's history rows of this account (a QR transfer; LinkHistory). */
    fun importHistory(ticket:String,rows:List<HistoryImportRow>):Pair<Int,Map<String,Long>> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).importHistory(rows);requireBinding(ticket);return result
    }
    fun groupInfoDocument(ticket:String,group:Long):ByteArray? {
        val binding=requireBinding(ticket);val result=requireOwner(binding).groupInfoDocument(group)
        try { requireBinding(ticket);return result } catch(e:Throwable) { result?.fill(0);throw e }
    }
    fun importGroupInfo(ticket:String,group:Long,document:ByteArray):Boolean {
        val binding=requireBinding(ticket);val result=requireOwner(binding).importGroupInfo(group,document);requireBinding(ticket);return result
    }
    fun mediaToken(ticket:String):Pair<String,Long> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).mediaToken();requireBinding(ticket);return result
    }
    fun contactsOf(ticket:String,peers:List<String>):Map<String,NativeContact?> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).contactsOf(peers);requireBinding(ticket);return result
    }
    fun contact(ticket:String,peer:String,refresh:Boolean=false,keepName:Boolean=false):NativeContact? {
        val binding=requireBinding(ticket);val owner=requireOwner(binding)
        val result=if(refresh)owner.refreshContact(peer,keepName)else owner.contact(peer)
        requireBinding(ticket);return result
    }
    fun refreshContacts(ticket:String,peers:List<String>):Map<String,NativeContact?> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).refreshContacts(peers);requireBinding(ticket);return result
    }
    fun contacts(ticket:String,afterRecordId:String?,limit:Int):NativeContactPage {
        val binding=requireBinding(ticket);val result=requireOwner(binding).contacts(afterRecordId,limit)
        requireBinding(ticket);return result
    }
    fun contactNickname(ticket:String,peer:String,expectedRevision:Long,nickname:String):NativeContact {
        val binding=requireBinding(ticket);val result=requireOwner(binding).contactNickname(peer,expectedRevision,nickname)
        requireBinding(ticket);return result
    }
    fun contactPermission(ticket:String,peer:String):NativeContactPermissionView {
        val binding=requireBinding(ticket);val result=requireOwner(binding).contactPermission(peer)
        requireBinding(ticket);return result
    }
    fun contactPermissions(ticket:String,afterRecordId:String?,limit:Int):NativeContactPermissionPage {
        val binding=requireBinding(ticket);val result=requireOwner(binding).contactPermissions(afterRecordId,limit)
        requireBinding(ticket);return result
    }
    fun chooseContact(ticket:String,peer:String,expectedRevision:Long,added:Boolean):NativeContactPermissionView {
        val binding=requireBinding(ticket);val result=requireOwner(binding).chooseContact(peer,expectedRevision,added)
        requireBinding(ticket)
        // A contact added: the link key half it sent before (links without the internet) is answered now.
        if(added)com.skammessenger.link.LinkHost.owed()
        return result
    }
    fun retryContactPermission(ticket:String,peer:String,requestId:String):NativeContactPermissionView {
        val binding=requireBinding(ticket);val result=requireOwner(binding).retryContactPermission(peer,requestId)
        requireBinding(ticket);return result
    }
    fun biometricEnabled(ticket:String):Boolean {
        val binding=requireBinding(ticket);val result=requireOwner(binding).biometricEnabled()
        requireBinding(ticket);return result
    }
    fun beginBiometricEnrollment(ticket:String):NativeHistoryStore.BiometricEnrollment {
        val binding=requireBinding(ticket);val result=requireOwner(binding).beginBiometricEnrollment()
        requireBinding(ticket);return result
    }
    fun finishBiometricEnrollment(ticket:String,e:NativeHistoryStore.BiometricEnrollment,authorized:javax.crypto.Cipher) {
        val binding=requireBinding(ticket);requireOwner(binding).finishBiometricEnrollment(e,authorized)
        requireBinding(ticket)
    }
    fun disableBiometric(ticket:String) {
        val binding=requireBinding(ticket);requireOwner(binding).disableBiometric()
        requireBinding(ticket)
    }
    fun groupDeliveryStates(ticket:String,group:Long,logicalIds:List<String>):Map<String,String> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).groupDeliveryStates(group,logicalIds);requireBinding(ticket);return result
    }
    fun deliveryStates(ticket:String,peer:String,logicalIds:List<String>):Map<String,String> {
        val binding=requireBinding(ticket);val result=requireOwner(binding).deliveryStates(peer,logicalIds)
        requireBinding(ticket);return result
    }
    fun autoLock(ticket:String):HistoryAutoLock {
        val binding=requireBinding(ticket);val result=requireOwner(binding).autoLock()
        requireBinding(ticket);return result
    }
    fun setAutoLock(ticket:String,value:HistoryAutoLock) {
        val binding=requireBinding(ticket);requireOwner(binding).setAutoLock(value)
        requireBinding(ticket)
    }
    /** The open account's own code change. Success locks the vault, so this entry ends here: its binding is
     * fenced and returned for disposal; the page opens again with the new code. A refusal keeps the entry. */
    fun changeCode(ticket:String,oldCode:CharArray,newCode:CharArray):Closeable? {
        val binding=requireBinding(ticket);requireOwner(binding).changeCode(oldCode,newCode)
        return cancel(ticket)
    }
    /** The opening PIN on or off. Success locks the vault like a code change:
     * this entry ends here and its binding is returned for disposal. A refusal keeps the entry. */
    fun setPin(ticket:String,enabled:Boolean,code:CharArray):Closeable? {
        val binding=requireBinding(ticket);requireOwner(binding).setPin(enabled,code)
        return cancel(ticket)
    }
    fun scope(ticket:String):HistoryAccount=requireBinding(ticket).account
    /** The open entry's ticket when it is [account]'s, or null: a call that outlived the page's new sign-in (a reconnection,
     * a reload) follows its own account's newest entry, never another account's. */
    fun currentTicketOf(account:String):String? {
        val binding=active.get() ?: return null
        return binding.id.takeIf { binding.account.account==account && replyCurrent(it) }
    }
    /** Atomic reply fencing only; caller must also check the trusted WebView origin. */
    fun replyCurrent(ticket:String):Boolean {
        val binding=active.get() ?: return false
        return binding.id==ticket && binding.epoch==epoch.get() && binding.alive.get() &&
            (binding.owner.get()?.status==NativeDmTextAccountSession.State.OPEN ||
             binding.pending.get()?.status==NativeDmTextAdmission.State.OPEN)
    }
    private fun requireBinding(ticket:String):Binding {
        val binding=active.get() ?: throw VaultException(VaultError.LOCKED)
        demand(if(binding.capturedOnly)binding.captured!=null && capturedAvailable() else available(),VaultError.UNAVAILABLE)
        demand(replyCurrent(ticket) && active.get()===binding,VaultError.LOCKED)
        return binding
    }
    private fun requireOwner(binding:Binding):NativeDmTextAccountSession =
        binding.owner.get() ?: throw VaultException(VaultError.LOCKED)
    /** Native wallet host only (never JS, no ticket): the authenticated owner of the CURRENT binding.
     * A lock or a newer open fences it; its slot then refuses LOCKED on its own checks. */
    /** Exact ticket selects only its existing binding; callback retains any producer result before these postchecks. */
    internal fun <T> withCapturedSlot(ticket:String,use:(NativeAccountSlot,NativeAccountEntryCloseCapture,NativeAccountEntryScopeDrain)->T):T {
        val binding=requireBinding(ticket)
        val result=requireOwner(binding).withCapturedSlot(use)
        requireBinding(ticket);return result
    }
    /** Native metadata only, before confirmation/worker dispatch; no JS route. */
    internal fun captureAccountErasure(owner:String):NativeAccountErasure {
        val current=active.get() ?: throw VaultException(VaultError.LOCKED)
        val binding=requireBinding(current.id)
        demand(binding.alive.get() && binding.epoch==epoch.get() && binding.account.account==owner,VaultError.WRONG_SCOPE)
        val session=requireOwner(binding)
        val source=(binding.captured ?: throw VaultException(VaultError.UNAVAILABLE)).captureAccountErasure(session)
        try {
            demand(requireBinding(binding.id)===binding && binding.owner.get()===session,VaultError.STALE)
            return source
        } catch(original:Throwable) {source.close();throw original}
    }
    internal fun <T> withWalletSlot(use:(NativeAccountSlot)->T):T {
        val current=active.get() ?: throw VaultException(VaultError.LOCKED)
        val binding=requireBinding(current.id)
        demand(binding.alive.get() && binding.epoch==epoch.get(),VaultError.LOCKED)
        return requireOwner(binding).withWalletSlot(use)
    }
    /** MainActivity's system picker only (never JS, no ticket): the CURRENT binding's owner begins the handoff. */
    internal fun beginSystemPicker():HistoryRemoteAdmission {
        val current=active.get() ?: throw VaultException(VaultError.LOCKED)
        val binding=requireBinding(current.id)
        demand(binding.alive.get() && binding.epoch==epoch.get(),VaultError.LOCKED)
        return requireOwner(binding).beginSystemPicker()
    }
    /** Native wallet gift flow only (never JS, no ticket): the CURRENT binding's owner, and only when it is [owner]. */
    internal fun prepareGift(owner:String,peer:String,gift:com.skammessenger.ratchet.DmChatBody.Gift,logicalId:String,createdAt:Long):DmFanoutManifest {
        val current=active.get() ?: throw VaultException(VaultError.LOCKED)
        val binding=requireBinding(current.id)
        demand(binding.alive.get() && binding.epoch==epoch.get() && binding.account.account==owner,VaultError.LOCKED)
        return requireOwner(binding).prepareGift(peer,gift,logicalId,createdAt)
    }
    /** The wallet gate runs over the open v2 account [owner] only (native callers, no ticket). */
    internal fun <T> withWalletOwner(owner:String,use:(NativeDmTextAccountSession)->T):T {
        val current=active.get() ?: throw VaultException(VaultError.LOCKED)
        val binding=requireBinding(current.id)
        demand(binding.alive.get() && binding.epoch==epoch.get() && binding.account.account==owner,VaultError.LOCKED)
        val result=use(requireOwner(binding))
        requireBinding(current.id);return result
    }
    /** Point 43: the name the open v2 account [owner] keeps for [peer] (its own nickname, else the name the
     * peer's card gave), for a native wallet review; null when that account is not the open one or keeps no name. */
    internal fun walletContactName(owner:String,peer:String):String? {
        val current=active.get() ?: return null
        val binding=try { requireBinding(current.id) } catch(_:Throwable) { return null }
        if(!binding.alive.get() || binding.epoch!=epoch.get() || binding.account.account!=owner)return null
        val contact=try { requireOwner(binding).contact(peer) } catch(_:Throwable) { null } ?: return null
        return contact.nickname.ifBlank { contact.name }.ifBlank { null }
    }
    /** Unknown/old tickets are harmless. Only the matching epoch can cancel a pending open. */
    fun cancel(ticket:String):Closeable? {
        val binding=active.get() ?: return null
        if(binding.id!=ticket)return null
        rememberRetiring(binding.captured)
        if(!active.compareAndSet(binding,null))return null
        epoch.compareAndSet(binding.epoch,binding.epoch+1)
        binding.fence();return binding
    }
    /** Caller knows this nonce BEFORE submitting the code: lost open replies can be cancelled.
     * A stale request cannot cancel a newer opening or completed owner.
     */
    fun cancelOpen(requestId:String):Closeable? {
        val request=opening.get() ?: return null
        if(request.id!=requestId)return null
        rememberRetiring(request.captured.get())
        if(!opening.compareAndSet(request,null))return null
        epoch.compareAndSet(request.epoch,request.epoch+1)
        request.captured.get()?.close()
        val binding=active.get() ?: return null
        if(binding.epoch!=request.epoch || !active.compareAndSet(binding,null))return null
        binding.fence();return binding
    }
    fun cancelAll():Closeable? {
        epoch.incrementAndGet();opening.getAndUpdate {value->rememberRetiring(value?.captured?.get());null}?.captured?.get()?.close()
        return active.getAndUpdate {value->rememberRetiring(value?.captured);null}?.also {it.fence()}
    }
}
