package com.skammessenger.history

import com.skammessenger.SodiumRuntime
import com.goterl.lazysodium.interfaces.Sign
import com.skammessenger.ratchet.*
import java.security.SecureRandom

/** Operation-scoped ACK throttle, never a source/target withdrawal. */
internal class DmDeliveryRateLimited:RuntimeException()
internal class DmDeliveryCancelled:RuntimeException()
/** The text/control ACK work for [msgId] ended without a delivery: the server no longer holds the envelope. */
internal class DmAckGone(val msgId:Long):RuntimeException("ack_gone")
/** Refusals of `send_dm_v2` (server/dm-v2.js admitDmEnvelope) by what they mean for one fanout target. Anything else - this
 * device or account refused, a malformed or conflicting envelope, DM v2 off - stops the outgoing lane as before. */
/** `get_group_bundle_v2` answers for a member device that can get no share now: its account is leaving the group, it has no
 * signed device list, or the device is no longer active. */
internal val GROUP_BUNDLE_GONE=setOf("Recipient is not a member","No devices published","No active device")
internal object DmV2SendRefusals {
    /** For good, for this target only: the account is gone, it blocks this one or takes messages from its contacts only,
     * or the device is no longer active. The target ends; the other targets and the messages after it go on. */
    val TARGET=setOf("Recipient not found","Interaction unavailable","Recipient restricted incoming messages","Recipient device unavailable",
        // Five people blocked or reported this account in a day.
        "New chats are paused for this account")
    /** For now, for this recipient device: it waits a minute while the other targets and messages go on. The server's
     * internal error is one too (the app's socket turns it into a transport failure; a test socket keeps it a refusal). */
    val TRANSIENT=setOf("Recipient queue is full",com.skammessenger.NetPlugin.SERVER_INTERNAL_ERROR,
        // This hour's new chats with strangers are used up - the message goes when one frees.
        "Too many new chats, try later")
    /** How long a recipient device waits after such an answer. */
    const val DEFER_MS=60_000L
    /** Not the server's: the other phone kept this target's copy over the direct link (links without the internet, step 3b),
     * so it never goes to the server and the message shows as delivered. */
    const val LINK_DELIVERED="Delivered over the link"
}

/** Open-slot message path. No account creation, migration, JS plugin, implicit enrollment or v1 fallback.
 * Direct preparation accepts a verified bundle; prepareTo discovers identities and reuses a session
 * before acquiring a targeted key. Fanout prepares canonical text atomically; receive/UI integration
 * and ordinary activation remain separate work. Only strict canonical text enters receiveText history.
 */
internal class NativeDmMessageFlow(
    private val state:NativeDmStateStore, private val scope:HistoryAccount,
    private val transport:DmV2MessageTransport, private val now:()->Long=System::currentTimeMillis,
    /** The monotonic clock of recipient-device waits (a wall clock set back must not stretch a wait). */
    private val ticks:()->Long=android.os.SystemClock::elapsedRealtime,
) {
    init { demand(state.accountScope==scope,VaultError.WRONG_SCOPE) }
    companion object {
        /** The largest page [fetchTextPage] asks for. */
        const val MAX_PAGE=200
        /** [A-Za-z0-9_-]{85}[AQgw]: the own device list's signature. */
        private val LIST_SIG=IdShape.b64(85,"AQgw")
    }
    private val engine=state.engine()
    private val registry=DeviceRegistry(state.registryView(),scope.server)
    private val packetId=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val sodium by lazy { SodiumRuntime.instance }
    private data class Self(val device:String,val epoch:Long,val certificate:String)
    /** What each message this runtime prepared shows in its recipients'
     * closed-app notices (kind, text, time), or that it wakes nobody ([quiet]: a read mark), by logical id and revision;
     * memory only, the last 64 (a fanout resumed after a restart goes without one, and wakes as before). */
    private class PreviewText(val kind:String?,val text:String?,val at:Long,val quiet:Boolean)
    private val previewTexts=object:LinkedHashMap<String,PreviewText>(16,0.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,PreviewText>?)=size>64
    }
    /** The certificate whose Olm keys were found to be this device's Olm account's (S23 2026-11-20: the whole account - up to
     * 1.6 MB with its kept one-time keys - was unpickled several times per received message and per ACK to read two public
     * keys, a backlog crawled at ~10 messages a second). An account's identity keys never change; another certificate (a new
     * enrollment) is checked against the account again. */
    @Volatile private var olmKeysChecked:String?=null
    private fun <T> NativeDmTx.withSelf(block:(EnrollmentRecord)->T):T {
        val rec=enrollment() ?: throw DmProtocolException("not_enrolled")
        try {
            demand(rec.stage==DeviceEnrollment.STAGE_KEYS_PUBLISHED,VaultError.UNAVAILABLE)
            val cert=DeviceIdentity.parseCertificate(rec.certBytes)
            demand(cert.server==scope.server && cert.account==scope.account,VaultError.WRONG_SCOPE)
            demand(cert.issued.toEpochMilli()<=now()+300000 && cert.expires.toEpochMilli()>=now()-300000,VaultError.UNAVAILABLE)
            val checked="${rec.certSha256}|${cert.olmEd25519}|${cert.olmCurve25519}"
            if(olmKeysChecked!=checked) {
                val own=engine.identityKeysIn(this)
                try {
                    demand(DmV2Wire.base64Url(own.ed25519)==cert.olmEd25519 &&
                        DmV2Wire.base64Url(own.curve25519)==cert.olmCurve25519,VaultError.CORRUPT)
                } finally { own.ed25519.fill(0);own.curve25519.fill(0) }
                olmKeysChecked=checked
            }
            return block(rec)
        } finally { rec.deviceSigningSecret.fill(0) }
    }
    private fun NativeDmTx.self():Self=withSelf { Self(it.deviceId,it.epoch,it.certSha256) }
    // Private, bounded cache of PUBLIC verified routing lists. The stamp changes atomically with the
    // list in the vault. Each dispatch re-reads an AEAD-authenticated fixed-size stamp, so a new list
    // invalidates the cache without re-parsing/signature-checking 32 entries for every device.
    private data class ListIndex(val stamp:String?,val revision:Long,val digest:String,val entries:Map<String,DeviceListEntry>)
    // All cache reads/writes below occur only inside state.transaction, serialized by the
    // owning NativeHistoryStore. Do not wrap canonical receive/fetch/ACK with this object's
    // monitor: network waits must not block the other direction's queue/admission work.
    private val listIndexes=LinkedHashMap<String,ListIndex>()
    private fun NativeDmTx.listIndex(account:String):ListIndex? {
        val stamp=deviceListStamp(account)
        if(stamp!=null)listIndexes[account]?.takeIf { it.stamp==stamp }?.let { return it }
        val pinned=pinnedList(account) ?: return null
        val entries=pinned.list.devices.associateBy { it.device }
        val index=ListIndex(stamp,pinned.list.revision,DeviceIdentity.sha256Hex(pinned.list.bytes),entries)
        if(stamp!=null) {
            val encoded=DmStateCodec.signed(pinned.list.bytes,pinned.signature,DeviceIdentity.MAX_LIST_BYTES)
            try { demand(DeviceIdentity.sha256Hex(encoded)==stamp,VaultError.CORRUPT) }
            finally { encoded.fill(0) }
            if(listIndexes.size>=4)listIndexes.remove(listIndexes.keys.first())
            listIndexes[account]=index
        }
        return index
    }
    private fun NativeDmTx.listEntries(account:String)=listIndex(account)?.entries
    /** The last answer and the source
     * version it was found at (NativeDmStateStore.sourceVersion). While no record it reads was written since (nor a transaction
     * undone), the same records give the same answer; its certificate's time window is checked again every time. */
    private class SourceMemo(val version:Long,val me:Self,val issued:Long,val expires:Long)
    @Volatile private var sourceMemo:SourceMemo?=null
    private fun NativeDmTx.requireSource(expected:Self?=null):Self=IntakeClock.spot("source") {
        val version=NativeDmStateStore.sourceVersion.get()
        sourceMemo?.takeIf { it.version==version }?.let { m ->
            val t=now()
            if(m.issued<=t+300000 && m.expires>=t-300000) { demand(expected==null || expected==m.me,VaultError.STALE);return@spot m.me }
        }
        var window=0L to 0L
        val me=requireSourceOwned(expected) { issued,expires -> window=issued to expires }
        sourceMemo=SourceMemo(version,me,window.first,window.second)
        me
    }
    private fun NativeDmTx.requireSourceOwned(expected:Self?,window:(Long,Long)->Unit={ _,_ -> }):Self=withSelf { rec ->
        val me=Self(rec.deviceId,rec.epoch,rec.certSha256)
        demand(expected==null || expected==me,VaultError.STALE)
        demand(!isBurned(scope.account,me.device,me.epoch),VaultError.UNAVAILABLE)
        // A successfully published enrollment may carry a newer own list (explicit re-enrollment).
        // Promote only absent/strictly newer signed data; never roll back a learned revocation.
        val known=listIndex(scope.account)
        if(known==null || rec.listRevision>known.revision)registry.acceptListIn(this,scope.account,rec.listBytes,rec.listSig)
        else if(rec.listRevision==known.revision)demand(DeviceIdentity.sha256Hex(rec.listBytes)==known.digest,VaultError.CONFLICT)
        val entry=listEntries(scope.account)?.get(me.device) ?: throw VaultException(VaultError.UNAVAILABLE)
        val cert=DeviceIdentity.parseCertificate(rec.certBytes)
        demand(entry.status=="active" && entry.epoch==me.epoch && entry.revision==cert.revision &&
            entry.certSha256==cert.sha256,VaultError.STALE)
        window(cert.issued.toEpochMilli(),cert.expires.toEpochMilli())
        me
    }
    private fun NativeDmTx.sign(domain:String,bytes:ByteArray,expected:Self):String=IntakeClock.spot("sign") { signOwned(domain,bytes,expected) }
    private fun NativeDmTx.signOwned(domain:String,bytes:ByteArray,expected:Self):String=withSelf { rec ->
        demand(rec.deviceId==expected.device && rec.epoch==expected.epoch,VaultError.STALE)
        val input=DmV2Wire.signedInput(domain,bytes);val signature=ByteArray(Sign.BYTES)
        try {
            demand(sodium.cryptoSignDetached(signature,input,input.size.toLong(),rec.deviceSigningSecret),VaultError.CORRUPT)
            val sig=DmV2Wire.base64Url(signature)
            demand(DeviceIdentity.verify(domain,bytes,sig,rec.deviceSigningKey),VaultError.CORRUPT)
            sig
        } finally { input.fill(0);signature.fill(0) }
    }
    @Synchronized fun protocol(peer:String,support:DmPeerSupport):Int=state.transaction { DmProtocolPolicy.choose(this,peer,support) }
    @Synchronized fun requireLiveV1(peer:String) { state.transaction { DmProtocolPolicy.requireLiveV1(this,peer) } }

    /** The successful commit pins v2, advances Olm, and stores history plus exact retry bytes together.
     * Plaintext is caller-owned; this method never signs or sends anything before that commit.
     */
    @Synchronized fun prepare(peer:String,device:String,payload:ByteArray,bundle:RawPeerBundle,envelopeId:String) {
        val frozen=payload.copyOf()
        try { prepareFrozen(peer,device,frozen,bundle,envelopeId) } finally { frozen.fill(0) }
    }
    /** Single-device primitive, NOT fanout. Discovery does not spend prekeys; a targeted bundle is
     * requested only if no compatible (device, epoch, Olm identity) session exists. Replays never
     * perform discovery/key acquisition again. The caller supplies a session-guarded native transport.
     */
    @Synchronized fun prepareTo(peer:String,device:String,payload:ByteArray,envelopeId:String,
                                discover:(String)->RawRecipientDevices)=prepareTo(peer,device,payload,envelopeId,discover,Prepared.CHAT)
    /** [prepareTo] for this owner's group invitation (GROUP-V2-SERVER-DESIGN §9.1) to one of the invitee's devices: the
     * payload is a `group-invite` control from this exact device to [peer]; it goes on the ordinary DM route and leaves no
     * chat row (the invitee keeps it as a card); the prepared packet still gives exact-byte retries. */
    @Synchronized fun prepareInvitationTo(peer:String,device:String,payload:ByteArray,envelopeId:String,
                                          discover:(String)->RawRecipientDevices)=prepareTo(peer,device,payload,envelopeId,discover,Prepared.INVITATION)
    /** [prepareTo] for this device's `group-member` control to another device of this account (a group's root and the cards
     * this account joined it by): on the ordinary DM route to its own account, no chat row, exact-byte retries. */
    @Synchronized fun prepareMemberTo(device:String,payload:ByteArray,envelopeId:String,
                                      discover:(String)->RawRecipientDevices)=prepareTo(scope.account,device,payload,envelopeId,discover,Prepared.MEMBER)
    /** [prepareTo] for the owner's payroll book of a space to another device of this account (PayrollSyncWire, money review
     * H2): on the ordinary DM route to its own account, no chat row, exact-byte retries. */
    @Synchronized fun preparePayrollTo(device:String,payload:ByteArray,envelopeId:String,
                                       discover:(String)->RawRecipientDevices)=prepareTo(scope.account,device,payload,envelopeId,discover,Prepared.PAYROLL)
    /** Set when this account's payroll books may differ from what its other devices were last told (NativeDmRuntime.tellOwnPayroll). */
    val payrollDirty=java.util.concurrent.atomic.AtomicBoolean(true)
    /** [prepareTo] for this account's profile photo card to one device of a contact or of this account: on the ordinary DM route, no chat row, the same bytes again on a retry under the same [envelopeId]. */
    @Synchronized fun prepareProfileTo(peer:String,device:String,payload:ByteArray,envelopeId:String,
                                       discover:(String)->RawRecipientDevices)=prepareTo(peer,device,payload,envelopeId,discover,Prepared.PROFILE)
    /** This device's link key half (LinkKeyWire) to [peer]'s [device] (links without the internet). */
    @Synchronized fun prepareLinkTo(peer:String,device:String,payload:ByteArray,envelopeId:String,
                                    discover:(String)->RawRecipientDevices)=prepareTo(peer,device,payload,envelopeId,discover,Prepared.LINK)
    /** Whether this phone holds an Olm session with [peer]'s [device]: a send to it then takes no one-time key and no bundle. */
    fun hasSessionWith(peer:String,device:VerifiedPeerDevice):Boolean = state.transaction {
        self()
        val sessions=sessions(peer,sessionDevice(device))
        try { sessions.isNotEmpty() } finally { sessions.forEach { it.pickle.fill(0) } }
    }
    /** What a single-device packet carries: chat text (kept as history), an owner's invitation, a group root for another device
     * of this account, or this account's profile photo card (none of the last three a chat row on this side). */
    private enum class Prepared { CHAT, INVITATION, MEMBER, PROFILE, PAYROLL, LINK }
    private fun prepareTo(peer:String,device:String,payload:ByteArray,envelopeId:String,
                          discover:(String)->RawRecipientDevices,kind:Prepared) {
        val frozen=payload.copyOf()
        try {
            validatePreparation(peer,device,frozen,envelopeId,kind)
            // Refuse an unopened/unenrolled sender before spending anything on the server.
            if(state.transaction {
                val cached=alreadyPrepared(peer,device,frozen,envelopeId,requireSource())
                if(!cached)outbox(envelopeId)?.let { orphan -> orphan.ciphertext.fill(0);throw VaultException(VaultError.CONFLICT) }
                cached
            })return
            val raw=discover(peer)
            val target=state.transaction {
                DmV2Recipients.verifyIn(this,raw,peer,registry,now()).singleOrNull { it.device==device }
                    ?: throw DmProtocolException("device_unavailable")
            }
            try {
                val existing=state.transaction {
                    self()
                    val sessions=sessions(peer,sessionDevice(target))
                    try { sessions.isNotEmpty() } finally { sessions.forEach { it.pickle.fill(0) } }
                }
                val material=raw.devices.single { it.device==target.device }
                val bundle=if(existing) {
                    RawPeerBundle(peer,raw.listText,raw.listSig,listOf(RawBundleDevice(material.device,
                        material.epoch,material.certText,material.certSig,null)))
                } else {
                    transport.bundle(peer,device).also { candidate ->
                        // A changed snapshot is a new preparation attempt, never a mixed routing set.
                        val d=candidate.devices.singleOrNull()
                        demand(candidate.account==peer && candidate.listText==raw.listText &&
                            candidate.listSig==raw.listSig && d!=null && d.device==material.device &&
                            d.epoch==material.epoch && d.certText==material.certText && d.certSig==material.certSig,
                            VaultError.STALE)
                    }
                }
                prepareFrozen(peer,device,frozen,bundle,envelopeId,kind)
            } finally { target.olmCurve25519?.fill(0) }
        } finally { frozen.fill(0) }
    }
    /** Complete local preparation only. ALL ratchets, packets, one history row and manifest share
     * one FULL tx. Server admission is still per-device; a partial network reply is retried by exact IDs.
     * No UI/JS bridge, auto-enrollment or legacy fallback. Canonical text is mandatory on this path.
     */
    @Synchronized fun prepareFanout(content:DmChatText,discover:(String)->RawRecipientDevices):DmFanoutManifest =
        prepareFanoutMessage(DmChatMessage(content.server,content.from,content.to,content.logicalId,content.revision,
            content.createdAt,DmChatBody.Text(content.text),1),discover)
    /** Inner format 1 or 2 at revision 0: a new message (text with an optional reply or forward) or a reaction. A
     * format 1 text keeps its exact bytes. Edits and tombstones need revision-keyed manifests and are refused here. */
    @Synchronized fun prepareFanoutMessage(content:DmChatMessage,discover:(String)->RawRecipientDevices):DmFanoutManifest {
        val payload=DmChatContent.messageBytes(content) // The codec decides which kinds a later revision may carry.
        val fanoutKey=DmFanoutCodec.key(content.logicalId,content.revision)
        try {
            demand(content.server==scope.server && content.from==scope.account,VaultError.WRONG_SCOPE)
            if(content.to!=scope.account) {
                val shown=PushPreviewWire.of(content.body,content.revision);val quiet=PushPreviewWire.quiet(content.body,content.revision)
                if(shown!=null || quiet)synchronized(previewTexts) {
                    previewTexts["${content.logicalId}:${content.revision}"]=PreviewText(shown?.first,shown?.second,content.createdAt,quiet) }
            }
            val digest=DeviceIdentity.sha256Hex(payload)
            val initial=state.transaction {
                val me=requireSource()
                fanoutSendQueue(me.device,me.epoch)
                fanout(fanoutKey)?.let { return@transaction me to cachedFanout(it,content,digest,me) }
                demand(fanoutSendWork(fanoutKey,me.device,me.epoch)==null &&
                    textAcceptance(sendBindingKey(fanoutKey))==null,VaultError.CORRUPT)
                // A later revision (an edit or a tombstone) names this account's own message in THIS chat: a page bug
                // must never send edit text to another person.
                if(content.revision>0L)demand(hasChatMessage(content.to,scope.account,content.logicalId,0),VaultError.INVALID)
                // «Избранное» kept here with no fanout (below) and asked again - a retry after the queue row outlived it: the
                // same bytes are that note, anything else under its id is refused (review 2026-11-23).
                if(content.to==scope.account) chatBody(content.to,scope.account,content.logicalId,content.revision)?.let { raw ->
                    val same=try { DeviceIdentity.sha256Hex(raw)==digest } finally { raw.fill(0) }
                    demand(same,VaultError.CONFLICT)
                    return@transaction me to DmFanoutManifest(me.device,me.epoch,content.to,content.logicalId,content.revision,digest,now(),emptyList(),emptyList())
                }
                me to null
            }
            initial.second?.let { return it }
            val source=initial.first
            val accounts=listOf(scope.account,content.to).distinct().sorted()
            val snapshots=accounts.map { account ->
                state.transaction { requireSource(source) }
                discover(account)
            }
            data class Route(val snapshot:RawRecipientDevices,val material:RawRecipientDevice,val target:DmFanoutTarget,val hasSession:Boolean)
            fun NativeDmTx.routes():List<Route> {
                requireSource(source)
                val routes=ArrayList<Route>()
                for((account,snapshot) in accounts.zip(snapshots)) {
                    val devices=DmV2Recipients.verifyIn(this,snapshot,account,registry,now())
                    try {
                        if(account==scope.account) {
                            val me=devices.singleOrNull { it.device==source.device && it.epoch==source.epoch }
                                ?: throw DmProtocolException("sender_revoked")
                            withSelf { demand(DeviceIdentity.parseCertificate(it.certBytes).sha256==me.cert.sha256,VaultError.STALE) }
                        }
                        for(device in devices) {
                            if(account==scope.account && device.device==source.device)continue
                            val sessions=sessions(account,sessionDevice(device))
                            val existing=try { sessions.isNotEmpty() } finally { sessions.forEach { it.pickle.fill(0) } }
                            // Without the server (a cached snapshot) a device with no session cannot get a key: left out.
                            if(snapshot.cached && !existing)continue
                            val material=snapshot.devices.single { it.device==device.device }
                            routes.add(Route(snapshot,material,DmFanoutTarget(account,device.device,device.epoch,
                                device.cert.olmCurve25519!!,""),existing))
                        }
                    } finally { devices.forEach { it.olmCurve25519?.fill(0) } }
                }
                return routes.sortedWith(compareBy<Route> { it.target.account }.thenBy { it.target.device })
            }
            val planned=state.transaction { routes() }
            // «Избранное», a message to this account itself while it has no other
            // phone to copy it to - kept in this phone's history at once, nothing sent and no fanout (no delivery state).
            // Only for the account itself: a message to anyone else with no device to reach still fails below.
            if(planned.isEmpty() && content.to==scope.account) return state.transaction {
                requireSource(source)
                demand(routes().isEmpty(),VaultError.STALE) // a phone added meanwhile gets its copy on the next try
                demand(!recordChatMessage(content).duplicate,VaultError.CONFLICT)
                DmFanoutManifest(source.device,source.epoch,content.to,content.logicalId,content.revision,digest,now(),emptyList(),emptyList())
            }
            demand(planned.size in 1..63,VaultError.UNAVAILABLE)
            if(snapshots.any { it.cached } && content.to!=scope.account && planned.none { it.target.account==content.to })
                throw DmProtocolException("device_unavailable")
            val bundles=planned.map { route ->
                state.transaction { requireSource(source) }
                val target=route.target;val material=route.material;val snapshot=route.snapshot
                if(route.hasSession)RawPeerBundle(target.account,snapshot.listText,snapshot.listSig,
                    listOf(RawBundleDevice(target.device,target.epoch,material.certText,material.certSig,null)))
                else transport.bundle(target.account,target.device).also { bundle ->
                    val entry=bundle.devices.singleOrNull()
                    demand(bundle.account==target.account && bundle.listText==snapshot.listText && bundle.listSig==snapshot.listSig &&
                        entry!=null && entry.device==target.device && entry.epoch==target.epoch &&
                        entry.certText==material.certText && entry.certSig==material.certSig,VaultError.STALE)
                }
            }
            return state.transaction {
                requireSource(source)
                fanoutSendQueue(source.device,source.epoch)
                fanout(fanoutKey)?.let { return@transaction cachedFanout(it,content,digest,source) }
                demand(fanoutSendWork(fanoutKey,source.device,source.epoch)==null &&
                    textAcceptance(sendBindingKey(fanoutKey))==null,VaultError.CORRUPT)
                val finalRoutes=routes()
                demand(finalRoutes.map { it.target }==planned.map { it.target },VaultError.STALE)
                val verified=ArrayList<BundleDevice>()
                try {
                    for((route,bundle) in finalRoutes.zip(bundles)) {
                        val device=DmV2Bundles.verifyIn(this,bundle,registry,scope.server,now()).singleOrNull()
                            ?: throw DmProtocolException("device_unavailable")
                        verified.add(device)
                        demand(device.peer.account==route.target.account && device.peer.device==route.target.device &&
                            device.peer.epoch==route.target.epoch && device.peer.cert.olmCurve25519==route.target.olmCurve,VaultError.STALE)
                        // A supplied key with a bad Olm signature is never silently ignored.
                        if(bundle.devices.single().oneTimeKey!=null && device.bundle==null)throw DmProtocolException("prekey_invalid")
                        if(!route.hasSession && device.bundle==null)throw DmProtocolException("prekey_unavailable")
                    }
                    // Existing logical history without this manifest is not permission to resend it.
                    val local=recordChatMessage(content)
                    demand(!local.duplicate,VaultError.CONFLICT)
                    putTextAcceptance(sendBindingKey(fanoutKey),DmTextAcceptance(scope.account,content.to,
                        content.logicalId,content.revision,content.createdAt,digest,local.recordId,true,false))
                    val at=now();val used=HashSet<String>()
                    val targets=finalRoutes.zip(verified).map { (route,device) ->
                        var id:String
                        do { id=DmV2Wire.base64Url(ByteArray(16).also { SecureRandom().nextBytes(it) }) } while(!used.add(id))
                        val strayPacket=preparedPacket(id);val strayOut=outbox(id)
                        try { demand(strayPacket==null && strayOut==null,VaultError.CONFLICT) }
                        finally { strayPacket?.envelope?.fill(0);strayOut?.ciphertext?.fill(0) }
                        val target=route.target.copy(envelopeId=id)
                        val encrypted=engine.encryptIn(this,target.account,sessionDevice(device.peer),payload,device.bundle,id)
                        try {
                            val bytes=DeviceIdentityBuilder.envelope(scope.server,scope.account,source.device,source.epoch,
                                target.account,target.device,id,encrypted.type,DmV2Wire.base64Url(encrypted.ciphertext))
                            try { putPreparedPacket(id,PreparedDmPacket(bytes,digest,at,fanoutKey)) } finally { bytes.fill(0) }
                        } finally { encrypted.ciphertext.fill(0) }
                        rememberV2(target.account);target
                    }
                    val plan=DmFanoutManifest(source.device,source.epoch,content.to,content.logicalId,content.revision,digest,at,
                        snapshots.map { DmFanoutSnapshot(it.account,it.revision,DeviceIdentity.sha256Hex(it.listText.toByteArray(Charsets.UTF_8))) },targets)
                    putFanout(plan);queueFanoutSend(plan)
                    fanout(fanoutKey) ?: throw VaultException(VaultError.CORRUPT)
                } finally { verified.forEach { it.peer.olmCurve25519?.fill(0);it.bundle?.oneTimeKey?.fill(0) } }
            }
        } finally { payload.fill(0) }
    }
    /** [liveShare], or for one named session (a message was prepared under it): its kept distribution, or its raw key while
     * still readable - and only under the pinned roster revision it was made for (STALE otherwise: the message goes again
     * under the next session). */
    private fun NativeDmTx.shareOf(group:Long,revision:Long,only:String?):Pair<String,GroupSessionEngine.KeyShare?> {
        if(only==null)return liveShare(group,revision)
        if(groupKeyShare(group,only)!=null)return only to null
        val share=state.withGroupEngine(this) { it.shareForIn(this,group,only) } ?: throw VaultException(VaultError.STALE)
        if(share.rosterRevision!=revision) { share.key.fill(0);throw VaultException(VaultError.STALE) }
        return only to share
    }
    /** The session this device sends [group] messages under, and its raw key while it has not been distributed; null key:
     * already distributed (the engine dropped it) - then the record of that distribution answers. */
    private fun NativeDmTx.liveShare(group:Long,revision:Long):Pair<String,GroupSessionEngine.KeyShare?> =
        try { state.withGroupEngine(this) { it.currentShareIn(this,group,revision) }.let { it.sessionId to it } }
        catch(e:RatchetException) {
            if(e.code!="grant_consumed")throw e
            val sessions=outboundSessions(group)
            try { (sessions.firstOrNull { it.retiredAt==null } ?: throw VaultException(VaultError.CORRUPT)).sessionId to null }
            finally { sessions.forEach { NativeGroupCodec.wipe(it) } }
        }
    /**
     * Prepares the distribution of this device's outbound Megolm session of [group] (DEVICE-IDENTITY-WIRE-FORMAT §7.2): one
     * `group-key` control for every device of the pinned roster's members - this account's other devices included, never
     * this one - each under that device's Olm session (a one-time key from [bundle], the group route, when there is none;
     * a device the server gives no bundle for gets no share). The packets, the
     * distribution record and the drop of the raw key (GroupSessionEngine.grantDeliveredIn) commit in ONE transaction; a
     * session already distributed answers with its record, and a route set that changed meanwhile refuses (STALE).
     */
    fun prepareGroupKeyShare(group:Long,only:String?,discover:(String)->RawRecipientDevices?,
                             bundle:(String,String)->RawPeerBundle):DmGroupKeyShare =
        // One preparation per group at a time (each would spend bundles); the flow itself is not held through the network
        // reads, so direct-message receive, acknowledgements and sends go on meanwhile. The commit rechecks everything.
        synchronized(shareLocks.computeIfAbsent(group) { Any() }) { prepareGroupKeyShareOf(group,only,discover,bundle) }
    private val shareLocks=java.util.concurrent.ConcurrentHashMap<Long,Any>()
    private fun prepareGroupKeyShareOf(group:Long,only:String?,discover:(String)->RawRecipientDevices?,
                                       bundle:(String,String)->RawPeerBundle):DmGroupKeyShare {
        val initial=state.transaction {
            val me=requireSource()
            val head=rosterHead(group) ?: throw VaultException(VaultError.UNAVAILABLE)
            demand(scope.account in head.members && !head.closed,VaultError.UNAVAILABLE)
            val (session,share)=shareOf(group,head.revision,only)
            share?.key?.fill(0)
            Triple(me,head,if(share==null) groupKeyShare(group,session) ?: throw VaultException(VaultError.CORRUPT) else null)
        }
        initial.third?.let { return it }
        val source=initial.first;val head=initial.second
        val snapshots=head.members.map { account -> state.transaction { requireSource(source) };discover(account) }
        data class Route(val snapshot:RawRecipientDevices,val material:RawRecipientDevice,val target:DmKeyShareTarget,val curve:String,val hasSession:Boolean)
        fun NativeDmTx.routes():List<Route> {
            requireSource(source)
            val routes=ArrayList<Route>()
            for((account,maybe) in head.members.zip(snapshots)) {
                // A member without a usable device gets no share (soft completeness: the server records no_device for it).
                val snapshot=maybe ?: if(account==scope.account)throw VaultException(VaultError.UNAVAILABLE) else continue
                val devices=DmV2Recipients.verifyIn(this,snapshot,account,registry,now())
                try {
                    if(account==scope.account) {
                        val me=devices.singleOrNull { it.device==source.device && it.epoch==source.epoch }
                            ?: throw DmProtocolException("sender_revoked")
                        withSelf { demand(DeviceIdentity.parseCertificate(it.certBytes).sha256==me.cert.sha256,VaultError.STALE) }
                    }
                    for(device in devices) {
                        if(account==scope.account && device.device==source.device)continue
                        val sessions=sessions(account,sessionDevice(device))
                        val existing=try { sessions.isNotEmpty() } finally { sessions.forEach { it.pickle.fill(0) } }
                        routes.add(Route(snapshot,snapshot.devices.single { it.device==device.device },
                            DmKeyShareTarget(account,device.device,device.epoch,""),device.cert.olmCurve25519!!,existing))
                    }
                } finally { devices.forEach { it.olmCurve25519?.fill(0) } }
            }
            return routes.sortedWith(compareBy<Route> { it.target.account }.thenBy { it.target.device })
        }
        val planned=state.transaction { routes() }
        demand(planned.size<=DmGroupKeyShareCodec.MAX_TARGETS,VaultError.UNAVAILABLE)
        val fetched=planned.map { route ->
            state.transaction { requireSource(source) }
            val target=route.target;val material=route.material;val snapshot=route.snapshot
            if(route.hasSession)RawPeerBundle(target.account,snapshot.listText,snapshot.listSig,
                listOf(RawBundleDevice(target.device,target.epoch,material.certText,material.certSig,null)))
            else try {
                bundle(target.account,target.device).also { got ->
                    val entry=got.devices.singleOrNull()
                    demand(got.account==target.account && got.listText==snapshot.listText && got.listSig==snapshot.listSig &&
                        entry!=null && entry.device==target.device && entry.epoch==target.epoch &&
                        entry.certText==material.certText && entry.certSig==material.certSig,VaultError.STALE)
                }
            } catch(e:GroupV2ReadRefused) {
                // The server gives no bundle for this device now (its account is leaving the group, or the device is no longer
                // active): it gets no share, as a member without a usable device. Any other refusal comes through.
                if(e.error in GROUP_BUNDLE_GONE)null else throw e
            }
        }
        // The devices this share goes to, in planned order.
        val kept=planned.indices.filter { fetched[it]!=null }
        val bundles=kept.map { fetched[it]!! }
        return state.transaction {
            requireSource(source)
            val current=rosterHead(group) ?: throw VaultException(VaultError.UNAVAILABLE)
            demand(current.revision==head.revision && current.digest==head.digest,VaultError.STALE)
            val (session,share)=shareOf(group,head.revision,only)
            if(share==null)return@transaction groupKeyShare(group,session) ?: throw VaultException(VaultError.CORRUPT)
            try {
                val allRoutes=routes()
                demand(allRoutes.map { it.target }==planned.map { it.target },VaultError.STALE)
                val finalRoutes=kept.map { allRoutes[it] }
                val verified=ArrayList<BundleDevice>()
                try {
                    for((route,bundle) in finalRoutes.zip(bundles)) {
                        val device=DmV2Bundles.verifyIn(this,bundle,registry,scope.server,now()).singleOrNull()
                            ?: throw DmProtocolException("device_unavailable")
                        verified.add(device)
                        demand(device.peer.account==route.target.account && device.peer.device==route.target.device &&
                            device.peer.epoch==route.target.epoch && device.peer.cert.olmCurve25519==route.curve,VaultError.STALE)
                        if(bundle.devices.single().oneTimeKey!=null && device.bundle==null)throw DmProtocolException("prekey_invalid")
                        if(!route.hasSession && device.bundle==null)throw DmProtocolException("prekey_unavailable")
                    }
                    val at=now();val issued=DeviceIdentityBuilder.time(at);val key=DmV2Wire.base64Url(share.key)
                    val from=SenderDevice(scope.account,source.device,source.epoch);val used=HashSet<String>()
                    // The name and photo of this roster revision travel with its key to every device that can read it.
                    val info=head.info?.let { digest -> groupInfo(group,digest)?.let { doc -> try { DmV2Wire.base64Url(doc) } finally { doc.fill(0) } } }
                    val targets=finalRoutes.zip(verified).map { (route,device) ->
                        var id:String
                        do { id=DmV2Wire.base64Url(ByteArray(16).also { SecureRandom().nextBytes(it) }) } while(!used.add(id))
                        val strayPacket=preparedPacket(id);val strayOut=outbox(id)
                        try { demand(strayPacket==null && strayOut==null,VaultError.CONFLICT) }
                        finally { strayPacket?.envelope?.fill(0);strayOut?.ciphertext?.fill(0) }
                        val control=GroupV2Wire.keyControl(scope.server,group,from,route.target.account,route.target.device,
                            head.revision,head.digest,session,"direct",key,share.fromIndex,issued,info)
                        try {
                            val encrypted=engine.encryptIn(this,route.target.account,sessionDevice(device.peer),control,device.bundle,id)
                            try {
                                val bytes=DeviceIdentityBuilder.envelope(scope.server,scope.account,source.device,source.epoch,
                                    route.target.account,route.target.device,id,encrypted.type,DmV2Wire.base64Url(encrypted.ciphertext))
                                try { putPreparedPacket(id,PreparedDmPacket(bytes,DeviceIdentity.sha256Hex(control),at)) } finally { bytes.fill(0) }
                            } finally { encrypted.ciphertext.fill(0) }
                        } finally { control.fill(0) }
                        rememberV2(route.target.account)
                        route.target.copy(envelopeId=id)
                    }
                    putGroupKeyShare(DmGroupKeyShare(group,session,head.revision,at,targets))
                    // Every entitled device's share now sits in the outbox as exact encrypted bytes: drop the raw key.
                    state.withGroupEngine(this) { it.grantDeliveredIn(this,group,session) }
                    groupKeyShare(group,session) ?: throw VaultException(VaultError.CORRUPT)
                } finally { verified.forEach { it.peer.olmCurve25519?.fill(0);it.bundle?.oneTimeKey?.fill(0) } }
            } finally { share.key.fill(0) }
        }
    }
    /**
     * «Пространства»: prepares part [part] of a signed space document for every device of channel group
     * [group]'s pinned roster (this account's other devices included, never this one), as [prepareGroupKeyShare] does for a
     * key - the same routes, bundles and checks, a `space-part` control (SpacePartWire) instead of the key - and keeps the
     * targets (DmSpaceShare) with the packets in ONE transaction. Only the group's owner sends one. A part already prepared
     * for this group answers with its record (a retry sends the same packets).
     */
    fun prepareSpacePart(group:Long,part:com.skammessenger.spaces.SpaceChunks.Part,discover:(String)->RawRecipientDevices?,
                         bundle:(String,String)->RawPeerBundle):DmSpaceShare =
        synchronized(shareLocks.computeIfAbsent(group) { Any() }) { prepareSpacePartOf(group,part,discover,bundle) }
    private fun prepareSpacePartOf(group:Long,part:com.skammessenger.spaces.SpaceChunks.Part,discover:(String)->RawRecipientDevices?,
                                   bundle:(String,String)->RawPeerBundle):DmSpaceShare {
        val initial=state.transaction {
            val me=requireSource()
            val head=rosterHead(group) ?: throw VaultException(VaultError.UNAVAILABLE)
            demand(head.owner==scope.account && !head.closed,VaultError.UNAVAILABLE)
            Triple(me,head,spaces().share(group,part.hash,part.index,head.revision))
        }
        initial.third?.let { return it }
        val source=initial.first;val head=initial.second
        val snapshots=head.members.map { account -> state.transaction { requireSource(source) };discover(account) }
        data class Route(val snapshot:RawRecipientDevices,val material:RawRecipientDevice,val target:DmKeyShareTarget,val curve:String,val hasSession:Boolean)
        fun NativeDmTx.routes():List<Route> {
            requireSource(source)
            val routes=ArrayList<Route>()
            for((account,maybe) in head.members.zip(snapshots)) {
                val snapshot=maybe ?: if(account==scope.account)throw VaultException(VaultError.UNAVAILABLE) else continue
                val devices=DmV2Recipients.verifyIn(this,snapshot,account,registry,now())
                try {
                    if(account==scope.account) {
                        val me=devices.singleOrNull { it.device==source.device && it.epoch==source.epoch }
                            ?: throw DmProtocolException("sender_revoked")
                        withSelf { demand(DeviceIdentity.parseCertificate(it.certBytes).sha256==me.cert.sha256,VaultError.STALE) }
                    }
                    for(device in devices) {
                        if(account==scope.account && device.device==source.device)continue
                        val sessions=sessions(account,sessionDevice(device))
                        val existing=try { sessions.isNotEmpty() } finally { sessions.forEach { it.pickle.fill(0) } }
                        routes.add(Route(snapshot,snapshot.devices.single { it.device==device.device },
                            DmKeyShareTarget(account,device.device,device.epoch,""),device.cert.olmCurve25519!!,existing))
                    }
                } finally { devices.forEach { it.olmCurve25519?.fill(0) } }
            }
            return routes.sortedWith(compareBy<Route> { it.target.account }.thenBy { it.target.device })
        }
        val planned=state.transaction { routes() }
        demand(planned.size<=DmGroupKeyShareCodec.MAX_TARGETS,VaultError.UNAVAILABLE)
        val fetched=planned.map { route ->
            state.transaction { requireSource(source) }
            val target=route.target;val material=route.material;val snapshot=route.snapshot
            if(route.hasSession)RawPeerBundle(target.account,snapshot.listText,snapshot.listSig,
                listOf(RawBundleDevice(target.device,target.epoch,material.certText,material.certSig,null)))
            else try {
                bundle(target.account,target.device).also { got ->
                    val entry=got.devices.singleOrNull()
                    demand(got.account==target.account && got.listText==snapshot.listText && got.listSig==snapshot.listSig &&
                        entry!=null && entry.device==target.device && entry.epoch==target.epoch &&
                        entry.certText==material.certText && entry.certSig==material.certSig,VaultError.STALE)
                }
            } catch(e:GroupV2ReadRefused) { if(e.error in GROUP_BUNDLE_GONE)null else throw e }
        }
        val kept=planned.indices.filter { fetched[it]!=null }
        val bundles=kept.map { fetched[it]!! }
        val plain=com.skammessenger.spaces.SpacePartWire.build(scope.server,group,part)
        try {
            return state.transaction {
                requireSource(source)
                val current=rosterHead(group) ?: throw VaultException(VaultError.UNAVAILABLE)
                demand(current.revision==head.revision && current.digest==head.digest,VaultError.STALE)
                spaces().share(group,part.hash,part.index,head.revision)?.let { return@transaction it }
                val allRoutes=routes()
                demand(allRoutes.map { it.target }==planned.map { it.target },VaultError.STALE)
                val finalRoutes=kept.map { allRoutes[it] }
                val verified=ArrayList<BundleDevice>()
                try {
                    for((route,b) in finalRoutes.zip(bundles)) {
                        val device=DmV2Bundles.verifyIn(this,b,registry,scope.server,now()).singleOrNull()
                            ?: throw DmProtocolException("device_unavailable")
                        verified.add(device)
                        demand(device.peer.account==route.target.account && device.peer.device==route.target.device &&
                            device.peer.epoch==route.target.epoch && device.peer.cert.olmCurve25519==route.curve,VaultError.STALE)
                        if(b.devices.single().oneTimeKey!=null && device.bundle==null)throw DmProtocolException("prekey_invalid")
                        if(!route.hasSession && device.bundle==null)throw DmProtocolException("prekey_unavailable")
                    }
                    val at=now();val used=HashSet<String>()
                    val targets=finalRoutes.zip(verified).map { (route,device) ->
                        var id:String
                        do { id=DmV2Wire.base64Url(ByteArray(16).also { SecureRandom().nextBytes(it) }) } while(!used.add(id))
                        val strayPacket=preparedPacket(id);val strayOut=outbox(id)
                        try { demand(strayPacket==null && strayOut==null,VaultError.CONFLICT) }
                        finally { strayPacket?.envelope?.fill(0);strayOut?.ciphertext?.fill(0) }
                        val encrypted=engine.encryptIn(this,route.target.account,sessionDevice(device.peer),plain,device.bundle,id)
                        try {
                            val bytes=DeviceIdentityBuilder.envelope(scope.server,scope.account,source.device,source.epoch,
                                route.target.account,route.target.device,id,encrypted.type,DmV2Wire.base64Url(encrypted.ciphertext))
                            try { putPreparedPacket(id,PreparedDmPacket(bytes,DeviceIdentity.sha256Hex(plain),at)) } finally { bytes.fill(0) }
                        } finally { encrypted.ciphertext.fill(0) }
                        rememberV2(route.target.account)
                        route.target.copy(envelopeId=id)
                    }
                    spaces().putShare(DmSpaceShare(group,part.hash,part.index,head.revision,at,targets))
                    spaces().share(group,part.hash,part.index,head.revision) ?: throw VaultException(VaultError.CORRUPT)
                } finally { verified.forEach { it.peer.olmCurve25519?.fill(0);it.bundle?.oneTimeKey?.fill(0) } }
            }
        } finally { plain.fill(0) }
    }
    // ---------- Group messages (2026-10-07) ----------
    /**
     * Prepares [content], this account's message to its group (a new one, or a later revision of its own), for sending:
     * the history row, the Megolm frame under this device's live session for the pinned roster and the exact envelope
     * (DEVICE-IDENTITY-WIRE-FORMAT 7.1/7.6), all in ONE transaction. The same content again answers with its kept record;
     * other content under that identity is a conflict. A later revision waits until the server holds its original.
     */
    @Synchronized fun prepareGroupMessage(content:GroupChatMessage):DmGroupSend=state.transaction {
        val me=requireSource()
        demand(content.server==scope.server && content.from==scope.account,VaultError.WRONG_SCOPE)
        // What it shows in the members' closed-app notices (memory only, as a direct message's).
        PushPreviewWire.of(content.body,content.revision)?.let { (kind,text) -> synchronized(previewTexts) {
            previewTexts["g:${content.group}:${content.logicalId}:${content.revision}"]=PreviewText(kind,text,content.createdAt,false) } }
        groupSend(content.group,content.logicalId,content.revision)?.let { kept ->
            demand(recordGroupMessage(content).duplicate,VaultError.CORRUPT)
            return@transaction kept
        }
        val head=rosterHead(content.group) ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(scope.account in head.members && !head.closed,VaultError.UNAVAILABLE)
        if(content.revision>0) {
            demand(hasGroupMessage(content.group,scope.account,content.logicalId,0),VaultError.INVALID)
            // Sent from this device: only once accepted; from another of this account's devices: its copy is here.
            val original=groupSend(content.group,content.logicalId,0)
            demand(original==null || original.receipt!=null,VaultError.UNAVAILABLE)
        }
        val queue=groupSendQueue()
        demand(queue.entries.size<DmGroupSendQueueCodec.MAX_ENTRIES,VaultError.FULL)
        demand(!recordGroupMessage(content).duplicate,VaultError.CORRUPT)
        val first=groupAttempt(me,head,content,1)
        putGroupSendQueue(DmGroupSendQueue(queue.entries+DmGroupSendKey(content.group,content.logicalId,content.revision)))
        first
    }
    /** This account's group messages still pending on this device, oldest first (the outgoing lane resumes them). */
    @Synchronized fun pendingGroupSends(limit:Int):List<DmGroupSend> = state.transaction {
        demand(limit in 1..DmGroupSendQueueCodec.MAX_ENTRIES,VaultError.INVALID)
        requireSource()
        groupSendQueue().entries.take(limit).map { key ->
            val send=groupSend(key.group,key.logicalId,key.revision) ?: throw VaultException(VaultError.CORRUPT)
            demand(send.pending,VaultError.CORRUPT);send
        }
    }
    private fun NativeDmTx.groupAttempt(me:Self,head:AcceptedRosterHead,content:GroupChatMessage,attempt:Int):DmGroupSend {
        var envelopeId:String
        do { envelopeId=DmV2Wire.base64Url(ByteArray(16).also { SecureRandom().nextBytes(it) }) }
        while(groupOutbox(envelopeId)?.also { it.ciphertext.fill(0) }!=null)
        val plain=DmChatContent.groupMessageBytes(content)
        val out=try { state.withGroupEngine(this) { it.encryptIn(this,content.group,head.revision,envelopeId,plain) } } finally { plain.fill(0) }
        try {
            val bytes=GroupV2Wire.envelope(scope.server,content.group,SenderDevice(scope.account,me.device,me.epoch),head.revision,
                head.digest,out.sessionId,out.index,envelopeId,content.logicalId,content.revision,DmV2Wire.base64Url(out.ciphertext))
            putGroupSend(DmGroupSend(content.group,content.logicalId,content.revision,attempt,String(bytes,Charsets.UTF_8)))
        } finally { out.ciphertext.fill(0);out.share?.key?.fill(0) }
        return groupSend(content.group,content.logicalId,content.revision) ?: throw VaultException(VaultError.CORRUPT)
    }
    /** The next attempt of a pending send the server can no longer take (the pinned roster moved on, or this device's identity
     * changed): the same message from history under a new envelope, a new frame and the pinned roster. */
    @Synchronized fun nextGroupAttempt(send:DmGroupSend):DmGroupSend=state.transaction {
        val me=requireSource()
        val kept=groupSend(send.group,send.logicalId,send.revision) ?: throw VaultException(VaultError.UNAVAILABLE)
        if(kept!=send)return@transaction kept
        demand(kept.pending,VaultError.INVALID)
        val head=rosterHead(send.group) ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(scope.account in head.members && !head.closed,VaultError.UNAVAILABLE)
        val env=kept.parsed()
        demand(env.rosterRevision!=head.revision || env.rosterDigest!=head.digest || env.from.device!=me.device ||
            env.from.epoch!=me.epoch || groupShareGone(send.group,env.session),VaultError.STALE)
        val body=groupBody(send.group,scope.account,send.logicalId,send.revision) ?: throw VaultException(VaultError.CORRUPT)
        val content=try { DmChatContent.parseGroupMessage(body) } catch(_:DmChatContentException) { throw VaultException(VaultError.CORRUPT) }
            finally { body.fill(0) }
        demand(content.server==scope.server && content.from==scope.account && content.group==send.group &&
            content.logicalId==send.logicalId && content.revision==send.revision,VaultError.CORRUPT)
        groupAttempt(me,head,content,kept.attempt+1)
    }
    /** No distribution of [session] was ever kept and its raw key is no longer readable: nobody can read a frame under it. */
    private fun NativeDmTx.groupShareGone(group:Long,session:String):Boolean {
        if(groupKeyShare(group,session)!=null)return false
        val share=state.withGroupEngine(this) { it.shareForIn(this,group,session) }
        share?.key?.fill(0);return share==null
    }
    /** The pending envelope of [send], signed by this device for `send_group_v2`; STALE when the record moved on or this
     * device's identity changed since the envelope was made (the caller starts the next attempt). Nothing sent here. */
    @Synchronized fun signGroupSend(send:DmGroupSend):SignedPacket=state.transaction {
        val me=requireSource()
        val kept=groupSend(send.group,send.logicalId,send.revision) ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(kept==send && kept.pending,VaultError.STALE)
        val env=kept.parsed()
        demand(env.server==scope.server && env.from.account==scope.account,VaultError.CORRUPT)
        demand(env.from.device==me.device && env.from.epoch==me.epoch,VaultError.STALE)
        val bytes=kept.envelope.toByteArray(Charsets.UTF_8)
        SignedPacket(me.device,me.epoch,kept.envelope,sign(GroupV2Wire.ENVELOPE_DOMAIN,bytes,me))
    }
    /** The server's answer to the pending attempt of [send]: its receipt, or a refusal that ends the send. */
    @Synchronized fun settleGroupSend(send:DmGroupSend,receipt:DmGroupSendReceipt?,refusal:String?):DmGroupSend=state.transaction {
        demand((receipt==null)!=(refusal==null),VaultError.INVALID)
        val kept=groupSend(send.group,send.logicalId,send.revision) ?: throw VaultException(VaultError.UNAVAILABLE)
        if(!kept.pending)return@transaction kept
        demand(kept==send,VaultError.STALE)
        putGroupSend(kept.copy(receipt=receipt,refusal=refusal))
        // The server no longer takes this account's messages there: the group shows it as left (display only).
        if(refusal=="Not a member" && groupEnded(send.group)==null)putGroupEnded(send.group,now())
        // The server closed the group (its owner's account was deleted): it shows closed until the chain's head says otherwise.
        if(refusal=="group_closed" && rosterHead(send.group)?.closed==false && groupClosed(send.group)==null)putGroupClosed(send.group,now())
        val key=DmGroupSendKey(send.group,send.logicalId,send.revision)
        val queue=groupSendQueue()
        demand(key in queue.entries,VaultError.CORRUPT)
        putGroupSendQueue(DmGroupSendQueue(queue.entries-key))
        groupSend(send.group,send.logicalId,send.revision) ?: throw VaultException(VaultError.CORRUPT)
    }
    // ---------- Group receive (2026-10-07) ----------
    /** What became of one fetched group envelope. [waiting] (no key for its session yet, a sender device or roster revision
     * this device cannot check now, a row that is not this device's): nothing written, nothing acknowledged, the envelope
     * stays on the server. Otherwise [ack] is its acknowledgement, new or kept, and [route] the history entry it made -
     * null for a repeat or an envelope refused for good (a protocol fault, an edit of a message not here). */
    internal class GroupReceived(val ack:DmGroupAck?,val route:DmChatRoute?,val waiting:String?)
    /**
     * One envelope of this device's group queue (DEVICE-IDENTITY-WIRE-FORMAT 7.1, receiver order): the sender device's
     * signature with the certificate this device pinned from that device's verified key share, the roster the session was
     * shared under (pinned here with the same digest, both sides members), Megolm through the replay journal, then the
     * message bound to the envelope's own fields, the floor and the acknowledgement - all in ONE transaction.
     */
    @Synchronized fun receiveGroupEnvelope(row:UntrustedGroupEnvelopeRow):GroupReceived {
        val bytes=row.text.toByteArray(Charsets.UTF_8)
        try { return state.transaction { receiveGroupIn(row,bytes) } } finally { bytes.fill(0) }
    }
    private fun NativeDmTx.receiveGroupIn(row:UntrustedGroupEnvelopeRow,bytes:ByteArray):GroupReceived {
        fun waiting(reason:String)=GroupReceived(null,null,reason)
        val me=requireSource()
        val env=try { GroupV2Wire.parseEnvelope(bytes) } catch(_:DeviceIdentityException) { return waiting("scope") }
        if(env.server!=scope.server || env.group!=row.group || env.from.account!=row.fromAccount || env.from.device!=row.fromDevice ||
            env.from.epoch!=row.fromEpoch || row.id !in 1..GroupV2Wire.MAX_SAFE ||
            (env.from.account==scope.account && env.from.device==me.device))return waiting("scope")
        return receiveGroupChecked(env,bytes,row.sig,row.id,me)
    }
    /**
     * A group envelope [account]'s device [device] handed over the direct
     * link (the link proved that device; the envelope must be its own). Every check of the server's row is made the same way -
     * signature, roster, session, Megolm - and the acknowledgement is kept with msgId 0 (DmGroupAck): nothing goes to the
     * server for it until the server's own row of it comes. Not kept (waiting): left for the server's copy.
     */
    @Synchronized fun receiveLinkedGroup(account:String,device:String,envelopeText:String,sig:String):GroupReceived {
        demand(account!=scope.account,VaultError.INVALID)
        val bytes=envelopeText.toByteArray(Charsets.UTF_8)
        try {
            demand(bytes.size in 1..GroupV2Wire.MAX_ENVELOPE_BYTES,VaultError.INVALID)
            return state.transaction {
                val me=requireSource()
                val env=try { GroupV2Wire.parseEnvelope(bytes) } catch(_:DeviceIdentityException) { return@transaction GroupReceived(null,null,"scope") }
                if(env.server!=scope.server || env.from.account!=account || env.from.device!=device)GroupReceived(null,null,"scope")
                else receiveGroupChecked(env,bytes,sig,0L,me)
            }
        } finally { bytes.fill(0) }
    }
    /** [receiveGroupIn]'s checks after the row's own: [msgId] the server's row, 0 for a copy over the direct link. */
    private fun NativeDmTx.receiveGroupChecked(env:GroupEnvelope,bytes:ByteArray,sig:String,msgId:Long,me:Self):GroupReceived {
        fun waiting(reason:String)=GroupReceived(null,null,reason)
        groupAck(env.group,env.from,env.envelopeId)?.let { kept ->
            demand(kept.digest==env.sha256,VaultError.CONFLICT)
            // Kept over the direct link first: the server's row of the same envelope gives it its id and is acknowledged.
            if(kept.msgId==0L && msgId!=0L) {
                putGroupAck(kept.copy(msgId=msgId))
                return GroupReceived(groupAck(env.group,env.from,env.envelopeId) ?: throw VaultException(VaultError.CORRUPT),null,null)
            }
            demand(msgId==0L || kept.msgId==msgId,VaultError.CONFLICT)
            return GroupReceived(kept,null,null)
        }
        val head=rosterHead(env.group) ?: return waiting("roster")
        if(env.rosterRevision>head.revision)return waiting("roster")
        val sender=registry.peerDeviceIn(this,env.from.account,env.from.device) ?: return waiting("sender")
        try {
            if(sender.epoch!=env.from.epoch || isBurned(env.from.account,env.from.device,env.from.epoch))return waiting("sender")
            if(!DeviceIdentity.verify(GroupV2Wire.ENVELOPE_DOMAIN,bytes,sig,sender.signingKey))return waiting("signature")
        } finally { sender.olmCurve25519?.fill(0) }
        val inbound=inbound(env.group,env.from,env.session) ?: return waiting("key")
        val sessionRoster=try { inbound.rosterRevision } finally { inbound.pickle.fill(0) }
        val route=if(!groupEnvelopeApplies(env,sessionRoster,head))null
            else try { storeGroupPlaintext(env,me) } catch(_:RatchetException) { null }
        val ack=GroupV2Wire.ack(scope.server,scope.account,me.device,me.epoch,env.group,env.from.account,env.from.device,env.from.epoch,
            env.envelopeId,env.logicalId,env.revision,env.rosterRevision,env.sha256,"stored",DeviceIdentityBuilder.time(now()))
        putGroupAck(DmGroupAck(env.group,env.from,env.envelopeId,msgId,env.sha256,String(ack,Charsets.UTF_8),DmAckStatus.PENDING))
        return GroupReceived(groupAck(env.group,env.from,env.envelopeId) ?: throw VaultException(VaultError.CORRUPT),route,null)
    }
    /** The envelope's roster is the one its session was shared under, pinned here with the same digest, and both its sender
     * and this account are members of it. */
    private fun NativeDmTx.groupEnvelopeApplies(env:GroupEnvelope,sessionRoster:Long,head:AcceptedRosterHead):Boolean {
        if(env.rosterRevision!=sessionRoster)return false
        val pinned=rosterRevision(env.group,env.rosterRevision) ?: return false
        if(pinned.digest!=env.rosterDigest)return false
        val members=if(env.rosterRevision==head.revision)head.members else try {
            GroupRosterV2Wire.parseRoster(pinned.text.toByteArray(Charsets.UTF_8)).members
        } catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) }
        return env.from.account in members && scope.account in members
    }
    /** Megolm, then what the plaintext says, bound to the envelope: the message (an edit or tombstone only of its author's
     * original here), a later format under its header, or the unreadable wrapper of someone else's new message. Null: the
     * plaintext leaves nothing (routed elsewhere, an orphan revision, an unreadable revision or own unreadable copy). */
    private fun NativeDmTx.storeGroupPlaintext(env:GroupEnvelope,me:Self):DmChatRoute? {
        val cipher=try { DeviceIdentity.decodeKey(env.ciphertext) } catch(_:Exception) { return null }
        val got=try { state.withGroupEngine(this) { it.decryptIn(this,env.group,env.from,env.session,env.index,env.sha256,cipher) } }
            finally { cipher.fill(0) }
        // The journal holds these exact bytes, so this envelope was taken before: its acknowledgement must be kept too.
        val plain=got.plaintext ?: throw VaultException(VaultError.CORRUPT)
        try {
            state.withGroupEngine(this) { it.advanceFloorIn(this,env.group,env.from,env.session) }
            fun original(author:String,logicalId:String,revision:Long)=revision==0L || hasGroupMessage(env.group,author,logicalId,0)
            val message=try { DmChatContent.parseGroupMessage(plain) } catch(_:DmChatContentException) { null }
            if(message!=null) {
                val route=try { DmChatContent.routeGroup(message,env,scope.account,me.device) } catch(_:DmChatContentException) { return null }
                if(!original(message.from,message.logicalId,message.revision))return null
                receiveGroupMessage(message);return route
            }
            DmChatContent.peekGroup(plain)?.let { header ->
                val route=try { DmChatContent.routeGroupHeader(header,env,scope.account,me.device) } catch(_:DmChatContentException) { return null }
                if(!original(header.from,header.logicalId,header.revision))return null
                receiveGroupOpaque(header,plain,header.revision==0L);return route
            }
            if(env.revision!=0L || env.from.account==scope.account)return null
            val header=GroupChatHeader(scope.server,env.group,env.from.account,env.envelopeId,0,now())
            val wrapped=DmChatContent.unreadable(plain)
            try { receiveGroupOpaque(header,wrapped,true) } finally { wrapped.fill(0) }
            return DmChatRoute("group:${env.group}",header.from,header.logicalId,0,header.createdAt,false)
        } finally { plain.fill(0) }
    }
    /** The pending acknowledgement [ack], signed by this device for `ack_group_v2`; STALE when it moved on or this device's
     * identity changed since it was made. Nothing sent here. */
    @Synchronized fun signGroupAck(ack:DmGroupAck):SignedPacket=state.transaction {
        val me=requireSource()
        val kept=groupAck(ack.group,ack.from,ack.envelopeId) ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(kept==ack && kept.status==DmAckStatus.PENDING,VaultError.STALE)
        val bytes=kept.ack.toByteArray(Charsets.UTF_8)
        val parsed=try { GroupV2Wire.parseAck(bytes) } catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) }
        demand(parsed.server==scope.server && parsed.account==scope.account,VaultError.CORRUPT)
        demand(parsed.device==me.device && parsed.epoch==me.epoch,VaultError.STALE)
        SignedPacket(me.device,me.epoch,kept.ack,sign(GroupV2Wire.ACK_DOMAIN,bytes,me))
    }
    /** The server's answer to a pending acknowledgement: CONFIRMED, or GONE (the envelope expired or was withdrawn). */
    @Synchronized fun settleGroupAck(ack:DmGroupAck,status:DmAckStatus):DmGroupAck=state.transaction {
        demand(status!=DmAckStatus.PENDING,VaultError.INVALID)
        val kept=groupAck(ack.group,ack.from,ack.envelopeId) ?: throw VaultException(VaultError.UNAVAILABLE)
        if(kept.status!=DmAckStatus.PENDING)return@transaction kept
        putGroupAck(kept.copy(status=status))
        groupAck(ack.group,ack.from,ack.envelopeId) ?: throw VaultException(VaultError.CORRUPT)
    }
    /** The devices the live session of [group] was distributed to; null when none lives or it is not distributed yet. */
    @Synchronized fun liveGroupTargets(group:Long):Set<Triple<String,String,Long>>? = state.transaction {
        val sessions=outboundSessions(group)
        val live=try { sessions.firstOrNull { it.retiredAt==null }?.sessionId } finally { sessions.forEach { NativeGroupCodec.wipe(it) } }
        live?.let { groupKeyShare(group,it) }?.targets?.mapTo(HashSet()) { Triple(it.account,it.device,it.epoch) }
    }
    /** The devices a distribution under the pinned roster would reach now: every verified device of its members except this
     * one ([discover] null: a member without a usable device). */
    fun groupDeviceTargets(group:Long,discover:(String)->RawRecipientDevices?):Set<Triple<String,String,Long>> {
        val (source,head)=state.transaction { requireSource() to (rosterHead(group) ?: throw VaultException(VaultError.UNAVAILABLE)) }
        val snapshots=head.members.map { account -> state.transaction { requireSource(source) };discover(account) }
        return state.transaction {
            requireSource(source)
            val current=rosterHead(group) ?: throw VaultException(VaultError.UNAVAILABLE)
            demand(current.revision==head.revision && current.digest==head.digest,VaultError.STALE)
            val out=HashSet<Triple<String,String,Long>>()
            for((account,maybe) in head.members.zip(snapshots)) {
                val snapshot=maybe ?: if(account==scope.account)throw VaultException(VaultError.UNAVAILABLE) else continue
                val devices=DmV2Recipients.verifyIn(this,snapshot,account,registry,now())
                try { devices.forEach { if(account!=scope.account || it.device!=source.device)out.add(Triple(account,it.device,it.epoch)) } }
                finally { devices.forEach { it.olmCurve25519?.fill(0) } }
            }
            out
        }
    }
    /** A new outbound session of [group] for the pinned roster: the next message goes under it, its key out first. */
    @Synchronized fun rotateGroupSession(group:Long) { state.transaction {
        requireSource()
        val head=rosterHead(group) ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(scope.account in head.members && !head.closed,VaultError.UNAVAILABLE)
        state.withGroupEngine(this) { it.rotateIn(this,group,head.revision) }.key.fill(0)
    } }
    /** A prepared single-device packet signed for dispatch on a route the caller chooses (a key share's group route):
     * the same checks as [sendPrepared], twice, and nothing sent here. */
    internal class SignedPacket(val device:String,val epoch:Long,val text:String,val sig:String)
    @Synchronized fun signPrepared(envelopeId:String):SignedPacket {
        val signed=state.transaction {
            val packet=preparedPacket(envelopeId) ?: throw DmProtocolException("no_prepared_message")
            try {
                val me=requireSource()
                demand(packet.fanoutLogicalId==null,VaultError.UNAVAILABLE)
                val env=DeviceIdentity.parseEnvelope(packet.envelope)
                validatePreparedTarget(env)
                demand(env.server==scope.server && env.fromAccount==scope.account && env.envelopeId==envelopeId &&
                    env.fromDevice==me.device && env.fromEpoch==me.epoch,VaultError.WRONG_SCOPE)
                demand(peerProtocolFloor(env.toAccount)==2,VaultError.CORRUPT)
                me to SignedPacket(me.device,me.epoch,String(packet.envelope,Charsets.UTF_8),sign(DmV2Wire.ENVELOPE_DOMAIN,packet.envelope,me))
            } finally { packet.envelope.fill(0) }
        }
        state.transaction {
            requireSource(signed.first)
            val bytes=signed.second.text.toByteArray(Charsets.UTF_8)
            try { validatePreparedTarget(DeviceIdentity.parseEnvelope(bytes)) } finally { bytes.fill(0) }
        } // Recheck current source/recipient authorization immediately before the caller dispatches.
        return signed.second
    }
    private fun NativeDmTx.cachedFanout(plan:DmFanoutManifest,content:DmChatMessage,digest:String,me:Self):DmFanoutManifest {
        demand(plan.fromDevice==me.device && plan.fromEpoch==me.epoch && plan.peer==content.to &&
            plan.logicalId==content.logicalId && plan.revision==content.revision && plan.bodyDigest==digest,VaultError.CONFLICT)
        savedFanoutWork(plan,me)
        validateFanoutPackets(plan,me,authorizeTargets=false)
        // Missing history is corruption, not permission to silently repair a successful preparation.
        demand(recordChatMessage(content).duplicate,VaultError.CORRUPT)
        return plan
    }
    private fun NativeDmTx.validateFanoutPackets(plan:DmFanoutManifest,me:Self,targets:List<DmFanoutTarget> = plan.targets,
                                               authorizeTargets:Boolean=true) {
        demand(plan.fromDevice==me.device && plan.fromEpoch==me.epoch,VaultError.STALE)
        requireSource(me)
        val lists=if(authorizeTargets)targets.map { it.account }.distinct().associateWith {
            listEntries(it) ?: throw VaultException(VaultError.UNAVAILABLE) } else emptyMap()
        for(target in targets) {
            if(authorizeTargets) {
                demand(!isBurned(target.account,target.device,target.epoch),VaultError.UNAVAILABLE)
                val entry=lists.getValue(target.account)[target.device] ?: throw VaultException(VaultError.UNAVAILABLE)
                val current=certificate(target.account,target.device)?.cert ?: throw VaultException(VaultError.UNAVAILABLE)
                demand(entry.status=="active" && entry.epoch==target.epoch && entry.revision==current.revision &&
                    entry.certSha256==current.sha256 && current.epoch==target.epoch && current.olmCurve25519==target.olmCurve &&
                    current.issued.toEpochMilli()<=now()+300000 && current.expires.toEpochMilli()>=now()-300000,VaultError.STALE)
            }
            val packet=preparedPacket(target.envelopeId) ?: throw VaultException(VaultError.CORRUPT)
            val out=outbox(target.envelopeId)
            try {
                val savedOut=out ?: throw VaultException(VaultError.CORRUPT)
                val env=DeviceIdentity.parseEnvelope(packet.envelope)
                demand(env.server==scope.server && env.fromAccount==scope.account && env.fromDevice==me.device &&
                    env.fromEpoch==me.epoch && env.toAccount==target.account && env.toDevice==target.device &&
                    env.envelopeId==target.envelopeId && packet.bodyDigest==plan.bodyDigest && packet.at==plan.preparedAt &&
                    packet.fanoutLogicalId==plan.key &&
                    savedOut.peer==target.account && savedOut.device=="${target.device}:${target.epoch}:${target.olmCurve}" &&
                    savedOut.type==env.type,VaultError.CORRUPT)
                val cipher=DeviceIdentity.decodeKey(env.ciphertext)
                try { demand(cipher.contentEquals(savedOut.ciphertext),VaultError.CORRUPT) } finally { cipher.fill(0) }
                demand(peerProtocolFloor(target.account)==2,VaultError.CORRUPT)
            } finally { packet.envelope.fill(0);out?.ciphertext?.fill(0) }
        }
    }
    private fun sendBindingKey(logicalId:String)="send:$logicalId"
    private fun NativeDmTx.savedFanoutWork(plan:DmFanoutManifest,me:Self):DmSendWork {
        demand(plan.fromDevice==me.device && plan.fromEpoch==me.epoch,VaultError.STALE)
        val work=fanoutSendWork(plan.key,me.device,me.epoch) ?: throw VaultException(VaultError.CORRUPT)
        val encoded=DmFanoutCodec.encode(plan)
        try { demand(work.manifestDigest==DeviceIdentity.sha256Hex(encoded) &&
            work.admissions.size==plan.targets.size,VaultError.CORRUPT) } finally { encoded.fill(0) }
        val binding=textAcceptance(sendBindingKey(plan.key)) ?: throw VaultException(VaultError.CORRUPT)
        demand(binding.author==scope.account && binding.peer==plan.peer && binding.logicalId==plan.logicalId &&
            binding.revision==plan.revision && binding.bodyDigest==plan.bodyDigest && binding.outgoing &&
            !binding.historyDuplicate,VaultError.CORRUPT)
        checkTextHistory(binding)
        return work
    }
    data class FanoutSent(val target:DmFanoutTarget,val receipt:SentReceipt)
    /** [refused]: targets the server refused for good (the fanout is [settled] once nothing is left to send); [deferred]: targets
     * whose device waits now (its queue was full), skipped without a request until then; [waitMs]: how long until the first of
     * them may be tried (0 when none waits). */
    data class FanoutSubmission(val logicalId:String,val targetCount:Int,val admitted:List<FanoutSent>,
                                val allAdmitted:Boolean,val networkAttempts:Int,val refused:Int=0,val settled:Boolean=allAdmitted,
                                val deferred:Int=0,val waitMs:Long=0)
    /** A recipient device that answered "wait" (a full queue, an internal server error), until when on [ticks], and the queued
     * fanouts that wait for it by their queue sequence: the oldest of them sends it its copy first, so the device still gets
     * this account's messages in order; one full phone never holds back the others (memory only). */
    private class Deferral(var until:Long) { val waiters=java.util.TreeMap<Long,String>() }
    private val deferredDevices=java.util.concurrent.ConcurrentHashMap<String,Deferral>()
    private fun deferralKey(t:DmFanoutTarget)="${t.account}|${t.device}|${t.epoch}"
    /** Links without the internet (stage 1 step 3c): [account]'s last signed device list and certificates as pinned here, in the
     * shape of the server's reply ([RawRecipientDevices.cached]), or null when a device of it has no pinned certificate. */
    fun cachedRecipients(account:String):RawRecipientDevices? = state.transaction {
        val pinned=pinnedList(account)
        if(pinned==null)null else {
            val rows=ArrayList<RawRecipientDevice>();var whole=true
            for(e in pinned.list.devices.filter { it.status=="active" }) {
                val c=certificate(account,e.device)
                if(c==null || c.cert.epoch!=e.epoch) { whole=false;break }
                rows.add(RawRecipientDevice(e.device,e.epoch,String(c.cert.bytes,Charsets.UTF_8),c.signature))
            }
            if(!whole || rows.isEmpty())null
            else RawRecipientDevices(account,pinned.list.revision,String(pinned.list.bytes,Charsets.UTF_8),pinned.signature,rows,cached=true)
        }
    }
    /** Links without the internet (stage 1 step 3c): [key]'s copies for the contact's devices identified nearby now
     * (LinkCourier), signed as the server send signs them, over the direct link - [only] that account's when given. A copy
     * refused for good and one the other phone already kept over the link are left; this account's own devices get theirs
     * via the server. How many went. */
    fun offerLinked(key:String,only:String?=null,relay:Boolean=false):Int {
        demand(packetId.matches(key),VaultError.INVALID)
        val found=state.transaction { val me=requireSource();val plan=fanout(key);if(plan==null)null else plan to savedFanoutWork(plan,me) } ?: return 0
        val (plan,work)=found
        var sent=0
        for((index,target) in plan.targets.withIndex()) {
            if(target.account==scope.account || (only!=null && target.account!=only) || work.refusal(index)!=null)continue
            // [relay] (the gateway, phones 2026-11-27): the copies for devices not met as well, for the contacts met to carry.
            val near=com.skammessenger.link.LinkCourier.canReach(target.account,target.device)
            if(!near && (!relay || target.envelopeId in com.skammessenger.link.LinkCourier.carried) ||
                com.skammessenger.link.LinkCourier.wasDelivered(target.envelopeId))continue
            val signed=try { signedFor(target.envelopeId,plan,target) } catch(_:Exception) { continue }
            val quiet=synchronized(previewTexts) { previewTexts["${plan.logicalId}:${plan.revision}"]?.quiet==true }
            if(com.skammessenger.link.LinkCourier.offer(target.account,target.device,target.envelopeId,signed.first,signed.second,quiet))sent++
        }
        return sent
    }
    /** [target]'s packet of [plan], exact and signed (sendPreparedChecked's checks): (envelope text, signature). */
    private fun signedFor(envelopeId:String,plan:DmFanoutManifest,target:DmFanoutTarget):Pair<String,String> = state.transaction {
        val packet=preparedPacket(envelopeId) ?: throw DmProtocolException("no_prepared_message")
        try {
            val me=requireSource()
            demand(packet.fanoutLogicalId==plan.key,VaultError.CORRUPT)
            val env=DeviceIdentity.parseEnvelope(packet.envelope)
            savedFanoutWork(plan,me);validateFanoutPackets(plan,me,listOf(target))
            demand(env.server==scope.server && env.fromAccount==scope.account && env.envelopeId==envelopeId &&
                env.fromDevice==me.device && env.fromEpoch==me.epoch && env.toAccount==target.account && env.toDevice==target.device,VaultError.WRONG_SCOPE)
            demand(peerProtocolFloor(env.toAccount)==2,VaultError.CORRUPT)
            String(packet.envelope,Charsets.UTF_8) to sign(DmV2Wire.ENVELOPE_DOMAIN,packet.envelope,me)
        } finally { packet.envelope.fill(0) }
    }
    /** Links without the internet (stage 1 step 3b): the queued targets the other phone kept over the direct link (its link
     * ACK, LinkCourier) are done without the server - settled as [DmV2SendRefusals.LINK_DELIVERED], so the copy never goes
     * there. Only a target the server has not taken yet; serialized with the sends. How many. */
    fun settleLinked():Int=state.serializedSend {
        val entries=state.transaction { val me=requireSource();fanoutSendQueue(me.device,me.epoch).entries }
        var settled=0
        for(e in entries.take(64)) {
            settled+=state.transaction {
                val me=requireSource();val plan=fanout(e.logicalId)
                if(plan==null)0 else {
                    var work=savedFanoutWork(plan,me);var n=0
                    for((i,t) in plan.targets.withIndex()) {
                        if(t.account==scope.account || work.admissions[i]!=null || work.refusal(i)!=null)continue
                        if(!com.skammessenger.link.LinkCourier.wasDelivered(t.envelopeId))continue
                        work=refuseFanoutSend(plan,i,DmV2SendRefusals.LINK_DELIVERED);n++
                    }
                    n
                }
            }
        }
        settled
    }
    fun pendingFanouts():List<DmSendEntry> = state.transaction {
        val me=requireSource();fanoutSendQueue(me.device,me.epoch).entries
    }
    /** Server admission only, not recipient storage. Budget counts actual network calls, including
     * a reply whose local confirmation later fails. Already committed admissions are not resent.
     * Only send dispatch is serialized: waiting here never acquires this flow monitor, so receive/ACK
     * can proceed. The routing cache is accessed only inside serialized history transactions. */
    fun submitFanout(logicalId:String,maxTargets:Int=25):FanoutSubmission=state.serializedSend {
        demand(packetId.matches(logicalId) && maxTargets in 1..63,VaultError.INVALID)
        val initial=state.transaction {
            val me=requireSource();val plan=fanout(logicalId) ?: throw DmProtocolException("no_prepared_message")
            savedFanoutWork(plan,me);validateFanoutPackets(plan,me,authorizeTargets=false)
            requireDeliveryCapacity(plan,me)
            Triple(me,plan,fanoutSendQueue(me.device,me.epoch).entries.associate { it.logicalId to it.sequence })
        }
        val (source,plan,queued)=initial
        val mine=queued[logicalId] ?: Long.MAX_VALUE
        // One clock reading for the whole call: a target passed over as waiting is counted as waiting at the end.
        val at=ticks()
        /** How long [target] waits from [at] (1 s to a minute), or null when it may be tried: its device asked to wait until a
         * time not come yet, or an older queued fanout waits for it too (that one sends the device its copy first). A fanout
         * passed over joins the device's waiters. */
        fun waitOf(target:DmFanoutTarget):Long? {
            val d=deferredDevices[deferralKey(target)] ?: return null
            val held=d.waiters.any { (sequence,id) -> sequence<mine && id in queued }
            if(!held && d.until<=at)return null
            d.waiters[mine]=logicalId
            return (d.until-at).coerceIn(1000L,DmV2SendRefusals.DEFER_MS)
        }
        fun defer(target:DmFanoutTarget) {
            val d=deferredDevices.getOrPut(deferralKey(target)) { Deferral(0) }
            d.until=at+DmV2SendRefusals.DEFER_MS;d.waiters[mine]=logicalId
        }
        /** This fanout's copy for [target] went in or ended for good: the device has room again (or will never take one), and the
         * next fanout waiting for it goes in queue order. */
        fun settled(target:DmFanoutTarget) {
            val key=deferralKey(target);val d=deferredDevices[key] ?: return
            d.waiters.remove(mine);d.until=0
            if(d.waiters.values.none { it in queued })deferredDevices.remove(key)
        }
        /** This fanout's copy for [target] was settled earlier (here or by another runtime): it no longer waits for that device. */
        fun left(target:DmFanoutTarget) {
            val key=deferralKey(target);val d=deferredDevices[key] ?: return
            if(d.waiters.remove(mine)!=null && d.until<=at && d.waiters.values.none { it in queued })deferredDevices.remove(key)
        }
        var attempts=0
        val recent=HashMap<Int,SentReceipt>()
        for((index,target) in plan.targets.withIndex()) {
            val work=state.transaction {
                requireSource(source);savedFanoutWork(plan,source)
            }
            if(work.admissions[index]!=null || work.refusal(index)!=null) { left(target);continue }
            if(waitOf(target)!=null)continue
            if(attempts>=maxTargets)break
            attempts++
            // Links without the internet: «Только Bluetooth» / «Только Wi-Fi» - a device paired over the link gets its copy only
            // there (offered now, kept by settleLinked); the contact's other devices get theirs through the server.
            if(target.account!=scope.account && state.transaction { val m=linkMode(target.account)
                    (m==2L || m==3L) && linkHalves(target.account).let { l -> try { l.any { it.device==target.device && it.theirs!=null && it.toldAt>0 } } finally { l.forEach { it.wipe() } } } }) {
                runCatching { offerLinked(plan.key,target.account) }
                defer(target);continue
            }
            // A read mark wakes nobody.
            val quiet=target.account!=scope.account && synchronized(previewTexts) { previewTexts["${plan.logicalId}:${plan.revision}"]?.quiet==true }
            val receipt=try { sendPreparedChecked(target.envelopeId,plan,target,quiet) } catch(e:DmV2TransportFailure) {
                // The server failed inside on this target (not the network): its device waits like a full queue.
                if(e.message!=com.skammessenger.NetPlugin.SERVER_INTERNAL_ERROR)throw e
                defer(target);continue
            } catch(e:DmV2Refusal) {
                // A full queue on the recipient device: that device waits a minute, the other targets and messages go on.
                if(e.message in DmV2SendRefusals.TRANSIENT) { defer(target);continue }
                // The server refuses this device the message for good (the account is gone, blocks this one or takes messages
                // from its contacts only, or the device is no longer active): that target ends, the others go on. Any other
                // refusal comes through as before.
                val reason=e.message
                if(reason !in DmV2SendRefusals.TARGET)throw e
                state.transaction {
                    val me=requireSource(source)
                    demand(fanout(logicalId)==plan,VaultError.CORRUPT)
                    savedFanoutWork(plan,me);refuseFanoutSend(plan,index,reason!!)
                }
                settled(target)
                continue
            }
            state.transaction {
                val me=requireSource(source)
                demand(fanout(logicalId)==plan,VaultError.CORRUPT)
                savedFanoutWork(plan,me);validateFanoutPackets(plan,me,listOf(target),authorizeTargets=false)
                confirmFanoutSend(plan,index,receipt)
            }
            // The device took this fanout's copy: the next fanout waiting for it may send it theirs.
            settled(target)
            recent[index]=receipt
        }
        state.transaction {
            val me=requireSource(source);val work=savedFanoutWork(plan,me)
            val admitted=plan.targets.mapIndexedNotNull { index,target -> work.admissions[index]?.let {
                FanoutSent(target,recent[index] ?: SentReceipt(it.msgId,it.at,true))
            } }
            val waits=plan.targets.indices.filter { work.admissions[it]==null && work.refusal(it)==null }.mapNotNull { waitOf(plan.targets[it]) }
            FanoutSubmission(logicalId,plan.targets.size,java.util.Collections.unmodifiableList(admitted),work.complete,attempts,
                work.refusals.count { it!=null },work.settled,waits.size,waits.minOrNull() ?: 0L)
        }
    }
    /** Complete one bounded fanout. Interrupted submissions remain discoverable after reopen. */
    fun sendFanout(logicalId:String):List<FanoutSent> {
        val result=submitFanout(logicalId,63)
        demand(result.settled,VaultError.CORRUPT)
        return result.admitted
    }
    /** One recipient device's signed durable-storage proof, not read status or whole-chat delivery. */
    data class DeliveryAck(val logicalId:String,val index:Int,val account:String,val device:String,
        val epoch:Long,val msgId:Long,val kind:String,val receivedAt:Long)
    private data class DeliveryBinding(val source:Self,val plan:DmFanoutManifest,val index:Int,
        val target:DmFanoutTarget,val admission:DmSendAdmission)
    private fun NativeDmTx.deliveryBinding(logicalId:String,index:Int,expected:DeliveryBinding?=null):DeliveryBinding {
        demand(packetId.matches(logicalId) && index>=0,VaultError.INVALID)
        val me=requireSource(expected?.source)
        val plan=fanout(logicalId) ?: throw DmProtocolException("no_prepared_message")
        demand(index in plan.targets.indices,VaultError.INVALID)
        val work=savedFanoutWork(plan,me)
        val admission=work.admissions[index] ?: throw VaultException(VaultError.UNAVAILABLE)
        val target=plan.targets[index]
        validateFanoutPackets(plan,me,listOf(target),authorizeTargets=false)
        val bound=DeliveryBinding(me,plan,index,target,admission)
        demand(expected==null || bound==expected,VaultError.CORRUPT)
        return bound
    }
    private fun deliveryMetadata(bound:DeliveryBinding,proof:DmDeliveryProof,kind:String)=DeliveryAck(
        bound.plan.key,bound.index,bound.target.account,bound.target.device,bound.target.epoch,
        bound.admission.msgId,kind,proof.receivedAt)
    private fun NativeDmTx.cachedDelivery(bound:DeliveryBinding):DeliveryAck? {
        val proof=deliveryProof(bound.target.envelopeId) ?: return null
        val packet=preparedPacket(bound.target.envelopeId) ?: throw VaultException(VaultError.CORRUPT)
        // A prior FULL admission is historical proof. Re-verify its signed materials in isolation
        // at the stored acceptance time, never roll back live pins or downgrade after peer revocation.
        val historical=MemoryDeviceRegistryStore();val verifier=DeviceRegistry(historical,scope.server)
        try {
            val ack=try { historical.transaction { DmV2StorageAcks.verifyIn(this,proof.raw,verifier,scope.server,
                scope.account,bound.source.device,packet.envelope,bound.admission.msgId,bound.plan.logicalId,
                bound.plan.revision,bound.target.epoch,proof.receivedAt) } }
            catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) }
            try { return deliveryMetadata(bound,proof,ack.kind) } finally { ack.bytes.fill(0) }
        } finally { packet.envelope.fill(0) }
    }
    private fun NativeDmTx.requireDeliveryCapacity(plan:DmFanoutManifest,me:Self) {
        val queue=deliveryQueue(me.device,me.epoch)
        if(queue.entries.none { it.logicalId==plan.key }) {
            // An already fully admitted fanout makes no new submission/queue reservation.
            if(savedFanoutWork(plan,me).complete)return
            demand(queue.entries.size<DmDeliveryQueueCodec.MAX_ENTRIES &&
                queue.nextSequence<9007199254740991L,VaultError.FULL)
        }
    }
    /** What the chat shows for this account's own new messages to peer: "queued" (no device of the peer has it on
     * the server yet), "sent" (the server accepted it for a peer device), "delivered" (a peer device signed that it
     * stored it, also in its locked inbox) or "refused" (the server refused it for good for every device of the peer).
     * Display only: never read status, an acknowledgement or a permission.
     * A message without a fanout of this device and epoch (sent from another device of this account) is absent. */
    fun deliveryStates(peer:String,logicalIds:List<String>):Map<String,String> = state.transaction {
        demand(logicalIds.size<=100 && logicalIds.all { packetId.matches(it) },VaultError.INVALID)
        val me=requireSource()
        val states=LinkedHashMap<String,String>()
        for(id in logicalIds.distinct()) {
            val plan=fanout(id) ?: continue // Revision 0: the fanout key is the logicalId itself.
            if(plan.peer!=peer || plan.logicalId!=id || plan.revision!=0L || plan.fromDevice!=me.device || plan.fromEpoch!=me.epoch)continue
            val work=fanoutSendWork(plan.key,me.device,me.epoch) ?: continue
            if(work.admissions.size!=plan.targets.size)continue
            val peerTargets=plan.targets.indices.filter { plan.targets[it].account==peer }
            val admitted=peerTargets.filter { work.admissions[it]!=null }
            states[id]=when {
                admitted.any { deliveryProof(plan.targets[it].envelopeId)!=null } -> "delivered"
                // Kept by the other phone over the direct link: its ACK there (this run) or the settled target.
                peerTargets.any { work.refusal(it)==DmV2SendRefusals.LINK_DELIVERED ||
                    com.skammessenger.link.LinkCourier.wasDelivered(plan.targets[it].envelopeId) } -> "delivered"
                admitted.isNotEmpty() -> "sent"
                peerTargets.isNotEmpty() && peerTargets.all { work.refusal(it)!=null } -> "refused"
                else -> "queued"
            }
        }
        java.util.Collections.unmodifiableMap(states)
    }
    /** Bounded persistent recovery index only. Entries are not delivered/read statuses. */
    fun pendingDeliveryFanouts():List<DmDeliveryEntry> = state.transaction {
        val me=requireSource();deliveryQueue(me.device,me.epoch).entries
    }
    /** Admitted target indices only; exact history/packet binding is rechecked by each proof call.
     * No certificate discovery or network/key expenditure here; source and canonical history
     * are still required. An unadmitted fanout target is never queried as if it were submitted. */
    fun pendingDeliveryTargets(logicalId:String):List<Int> = state.transaction {
        demand(packetId.matches(logicalId),VaultError.INVALID)
        val me=requireSource();deliveryQueue(me.device,me.epoch)
        val plan=fanout(logicalId) ?: throw VaultException(VaultError.CORRUPT)
        val work=savedFanoutWork(plan,me)
        java.util.Collections.unmodifiableList(plan.targets.indices.filter { index ->
            if(work.admissions[index]==null)false else {
                val bound=deliveryBinding(logicalId,index)
                cachedDelivery(bound)==null && cachedDeliveryStop(bound)==null
            }
        })
    }
    private fun NativeDmTx.finishDeliveryIfComplete(bound:DeliveryBinding) {
        val work=savedFanoutWork(bound.plan,bound.source)
        val admitted=work.admissions.indices.filter { work.admissions[it]!=null }
        if(admitted.isEmpty())return
        // Active recovery can finish for a partial send too: EVERY currently admitted target
        // requires either an authenticated historical proof or a bound UNKNOWN-stop witness.
        // The send queue is untouched; each later first admission requeues recovery in its FULL.
        for(index in admitted) {
            val target=bound.plan.targets[index]
            if(deliveryProof(target.envelopeId)==null && deliveryStop(target.envelopeId)==null)return
        }
        for(index in admitted) {
            val verified=deliveryBinding(bound.plan.key,index,bound.copy(index=index,
                target=bound.plan.targets[index],admission=work.admissions[index]!!))
            demand(cachedDelivery(verified)!=null || cachedDeliveryStop(verified)!=null,VaultError.CORRUPT)
        }
        removeDelivery(bound.plan.key,bound.source.device,bound.source.epoch)
    }
    /** Local scheduling outcome, NOT a negative ACK or an assertion that delivery failed. */
    data class DeliveryRecoveryStop(val logicalId:String,val index:Int,val account:String,val device:String,
        val epoch:Long,val msgId:Long,val reason:DmDeliveryStopReason,val stoppedAt:Long)
    private fun manifestDigest(plan:DmFanoutManifest):String {
        val bytes=DmFanoutCodec.encode(plan)
        return try { DeviceIdentity.sha256Hex(bytes) } finally { bytes.fill(0) }
    }
    private fun NativeDmTx.envelopeDigest(bound:DeliveryBinding):String {
        val packet=preparedPacket(bound.target.envelopeId) ?: throw VaultException(VaultError.CORRUPT)
        return try { DeviceIdentity.sha256Hex(packet.envelope) } finally { packet.envelope.fill(0) }
    }
    private fun withdrawn(list:DeviceList,target:DmFanoutTarget):Boolean {
        val entry=list.devices.singleOrNull { it.device==target.device } ?: return true
        return (entry.status=="revoked" && entry.epoch>=target.epoch) ||
            (entry.status=="active" && entry.epoch>target.epoch)
    }
    private fun snapshotRevision(bound:DeliveryBinding)=
        bound.plan.snapshots.single { it.account==bound.target.account }.revision
    private fun stopMetadata(bound:DeliveryBinding,stop:DmDeliveryStop)=DeliveryRecoveryStop(
        bound.plan.key,bound.index,bound.target.account,bound.target.device,bound.target.epoch,
        bound.admission.msgId,stop.reason,stop.stoppedAt)
    private fun NativeDmTx.cachedDeliveryStop(bound:DeliveryBinding):DmDeliveryStop? {
        val stop=deliveryStop(bound.target.envelopeId) ?: return null
        demand(stop.sourceDevice==bound.source.device && stop.sourceEpoch==bound.source.epoch &&
            stop.logicalId==bound.plan.key && stop.index==bound.index &&
            stop.manifestDigest==manifestDigest(bound.plan) && stop.envelopeId==bound.target.envelopeId &&
            stop.envelopeDigest==envelopeDigest(bound) && stop.account==bound.target.account &&
            stop.device==bound.target.device && stop.epoch==bound.target.epoch &&
            stop.msgId==bound.admission.msgId && stop.admittedAt==bound.admission.at,VaultError.CORRUPT)
        if(stop.reason==DmDeliveryStopReason.RECIPIENT_REVOKED) {
            val bytes=stop.listText?.toByteArray(Charsets.UTF_8) ?: throw VaultException(VaultError.CORRUPT)
            try {
                demand(DeviceIdentity.verify(DmV2Wire.DEVICE_LIST_DOMAIN,bytes,stop.listSig ?: "",stop.account),VaultError.CORRUPT)
                val list=try { DeviceIdentity.parseDeviceList(bytes) } catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) }
                demand(list.server==scope.server && list.account==stop.account &&
                    list.revision>snapshotRevision(bound) && list.issued.toEpochMilli()<=stop.stoppedAt+300000 &&
                    withdrawn(list,bound.target),VaultError.CORRUPT)
            } finally { bytes.fill(0) }
        }
        return stop
    }
    /** Proof wins over a local scheduling stop, including a later explicit recovery. */
    fun deliveryRecoveryStop(logicalId:String,index:Int):DeliveryRecoveryStop?=state.transaction {
        val bound=deliveryBinding(logicalId,index)
        if(cachedDelivery(bound)!=null)null else cachedDeliveryStop(bound)?.let { stopMetadata(bound,it) }
    }
    /** No discovery, prekey, network, ACK, account reset or deletion. Uses only a signed pinned
     * withdrawal or a local seven-day window based on the admission timestamp hint. The latter
     * is deliberately NOT a signed server-expiry claim; clock skew may stop local retries early.
     * History, exact packets, ratchets, admissions and valid proofs remain intact.
     */
    fun settleDeliveryRecovery(logicalId:String,index:Int):DeliveryRecoveryStop?=state.transaction {
        val bound=deliveryBinding(logicalId,index)
        if(cachedDelivery(bound)!=null) { finishDeliveryIfComplete(bound);return@transaction null }
        cachedDeliveryStop(bound)?.let { finishDeliveryIfComplete(bound);return@transaction stopMetadata(bound,it) }
        val at=now();demand(at in 0..9007199254740991L,VaultError.INVALID)
        val pinned=pinnedList(bound.target.account)
        val withdrawal=pinned?.takeIf { it.list.revision>snapshotRevision(bound) && withdrawn(it.list,bound.target) }
        val reason=when {
            withdrawal!=null->DmDeliveryStopReason.RECIPIENT_REVOKED
            at>=bound.admission.at && at-bound.admission.at>=604800000L->DmDeliveryStopReason.LOCAL_WINDOW_ENDED
            else->return@transaction null
        }
        val stop=DmDeliveryStop(bound.source.device,bound.source.epoch,bound.plan.key,bound.index,
            manifestDigest(bound.plan),bound.target.envelopeId,envelopeDigest(bound),bound.target.account,
            bound.target.device,bound.target.epoch,bound.admission.msgId,bound.admission.at,at,reason,
            withdrawal?.let { String(it.list.bytes,Charsets.UTF_8) },withdrawal?.signature)
        putDeliveryStop(bound.target.envelopeId,stop)
        val saved=cachedDeliveryStop(bound) ?: throw VaultException(VaultError.CORRUPT)
        requireSource(bound.source)
        finishDeliveryIfComplete(bound)
        stopMetadata(bound,saved) // Only after the caller's FULL transaction commits.
    }
    /** How long ago target [index] of [logicalId] was admitted by the server (wall clock, ms; 0 when the clock went back) -
     * the delivery lane's pace for a target that stays silent. Reads only. */
    fun deliveryAgeMs(logicalId:String,index:Int):Long=state.transaction {
        (now()-deliveryBinding(logicalId,index).admission.at).coerceAtLeast(0L)
    }
    /** Reads only an already durable proof; absence is unknown, never a negative delivery claim. */
    fun deliveryAck(logicalId:String,index:Int):DeliveryAck?=state.transaction {
        cachedDelivery(deliveryBinding(logicalId,index))
    }
    /** Network outside SQLite. Receipt+registry+exact canonical-message binding commit together.
     * A raw push/server status cannot call this path without the authoritative signed recovery.
     */
    /** Read-only source probes on the same guarded connection; never checkKeys or publish. */
    data class DeliverySourceProbe(val list:()->OwnDeviceList?,val active:(String,Long)->Unit,val current:()->Boolean={true})
    private fun DeliverySourceProbe.requireCurrent() { if(!current())throw DmDeliveryCancelled() }
    fun refreshDeliveryAck(logicalId:String,index:Int,
        fetch:(device:String,epoch:Long,msgId:Long)->RawStorageAck?):DeliveryAck?=
        refreshDeliveryAck(logicalId,index,null,fetch)
    fun refreshDeliveryAck(logicalId:String,index:Int,sourceProbe:DeliverySourceProbe?,
        fetch:(device:String,epoch:Long,msgId:Long)->RawStorageAck?):DeliveryAck? {
        sourceProbe?.requireCurrent()
        val initial=state.transaction {
            val bound=deliveryBinding(logicalId,index);bound to cachedDelivery(bound)
        }
        initial.second?.let { return it }
        val bound=initial.first
        sourceProbe?.requireCurrent()
        val raw=try { fetch(bound.source.device,bound.source.epoch,bound.admission.msgId) }
        catch(refusal:DmV2Refusal) {
            sourceProbe?.requireCurrent()
            // Exceptions must not bypass the same post-network source/packet/admission guard.
            state.transaction { deliveryBinding(logicalId,index,bound) }
            when(refusal.message) {
                "Storage acknowledgement request limit reached"->throw DmDeliveryRateLimited()
                "Storage acknowledgement unavailable"-> {
                    if(sourceProbe==null)throw refusal
                    return recoverUnavailableDelivery(bound,sourceProbe)
                }
                else->throw refusal // Flag-off, account-wide and unknown refusals remain fatal.
            }
        }
        return state.transaction {
            val current=deliveryBinding(logicalId,index,bound)
            val cached=cachedDelivery(current)
            if(raw==null)return@transaction cached
            if(cached!=null) {
                val old=deliveryProof(current.target.envelopeId) ?: throw VaultException(VaultError.CORRUPT)
                demand(old.raw.msgId==raw.msgId && old.raw.account==raw.account && old.raw.device==raw.device &&
                    old.raw.epoch==raw.epoch && old.raw.ackText==raw.ackText && old.raw.sig==raw.sig,VaultError.CONFLICT)
                finishDeliveryIfComplete(current)
                return@transaction cached // concurrent identical proof keeps its first FULL timestamp/materials
            }
            val packet=preparedPacket(current.target.envelopeId) ?: throw VaultException(VaultError.CORRUPT)
            try {
                val acceptedAt=now()
                val ack=DmV2StorageAcks.verifyIn(this,raw,registry,scope.server,scope.account,current.source.device,
                    packet.envelope,current.admission.msgId,current.plan.logicalId,current.plan.revision,current.target.epoch,acceptedAt)
                try {
                    // An ACK from our other device can advance our own list and revoke/replace
                    // this source. Reauthorize AFTER accepting that list, before any proof escapes.
                    requireSource(current.source)
                    val proof=DmDeliveryProof(acceptedAt,raw)
                    putDeliveryProof(current.target.envelopeId,proof)
                    finishDeliveryIfComplete(current)
                    deliveryMetadata(current,proof,ack.kind)
                } finally { ack.bytes.fill(0) }
            } finally { packet.envelope.fill(0) }
        }
    }

    private fun recoverUnavailableDelivery(bound:DeliveryBinding,probe:DeliverySourceProbe):DeliveryAck? {
        val logicalId=bound.plan.key;val index=bound.index
        // Once the server has refused this in-flight ACK query, reauthorize the source even
        // if another lane committed a proof meanwhile. Source rejection wins over that race.
        probe.requireCurrent()
        val own=probe.list() ?: throw VaultException(VaultError.UNAVAILABLE)
        probe.requireCurrent()
        demand(own.revision in 1..1000000000L && own.listText.length in 1..DeviceIdentity.MAX_LIST_BYTES &&
            LIST_SIG.matches(own.listSig),VaultError.CORRUPT)
        val listBytes=own.listText.toByteArray(Charsets.UTF_8)
        val rejected=try { demand(listBytes.size<=DeviceIdentity.MAX_LIST_BYTES,VaultError.CORRUPT);state.transaction {
            val current=deliveryBinding(logicalId,index,bound)
            val list=registry.acceptListIn(this,scope.account,listBytes,own.listSig)
            demand(list.revision==own.revision && list.issued.toEpochMilli()<=now()+300000,VaultError.CORRUPT)
            // Learn signed source withdrawal in its own security FULL. Throwing inside this
            // transaction would roll the pin/burn back and let reopen use stale authorization.
            try { requireSource(current.source);null }
            catch(error:VaultException) {
                if(error.code==VaultError.UNAVAILABLE || error.code==VaultError.STALE)error.code else throw error
            }
        } } finally { listBytes.fill(0) }
        if(rejected!=null)throw VaultException(rejected) // AFTER the trusted list/burn commit.
        probe.requireCurrent()
        probe.active(bound.source.device,bound.source.epoch) // Direct count, no Olm keys spent.
        probe.requireCurrent()
        return state.transaction {
            val current=deliveryBinding(logicalId,index,bound)
            cachedDelivery(current)?.also { finishDeliveryIfComplete(current) }
            // Still absent: target UNKNOWN only, no marker, negative ACK or dequeue.
        }
    }
    private fun validatePreparation(peer:String,device:String,payload:ByteArray,envelopeId:String,kind:Prepared=Prepared.CHAT) {
        DmProtocolPolicy.requirePeer(peer)
        demand(packetId.matches(device) && packetId.matches(envelopeId),VaultError.INVALID)
        demand(payload.size in 1..46080,VaultError.INVALID)
        when(kind) {
            Prepared.CHAT -> if(GroupV2Wire.controlType(payload)!="msg") throw DmProtocolException("not_chat")
            Prepared.INVITATION -> {
                val invite=try { GroupRosterV2Wire.parseInviteControl(payload) } catch(_:DeviceIdentityException) { throw VaultException(VaultError.INVALID) }
                try { demand(invite.server==scope.server && invite.toAccount==peer && invite.from.account==scope.account,VaultError.INVALID) }
                finally { invite.bytes.fill(0) }
            }
            Prepared.MEMBER -> {
                val member=try { GroupRosterV2Wire.parseMemberControl(payload) } catch(_:DeviceIdentityException) { throw VaultException(VaultError.INVALID) }
                try { demand(member.server==scope.server && peer==scope.account && member.from.account==scope.account,VaultError.INVALID) }
                finally { member.wipe() }
            }
            Prepared.PROFILE -> {
                val card=try { GroupRosterV2Wire.parseProfileControl(payload) } catch(_:DeviceIdentityException) { throw VaultException(VaultError.INVALID) }
                demand(card.server==scope.server && card.to==peer && card.from.account==scope.account,VaultError.INVALID)
            }
            Prepared.PAYROLL -> {
                val c=try { com.skammessenger.spaces.PayrollSyncWire.parse(payload) } catch(_:com.skammessenger.spaces.Payroll.Invalid) { throw VaultException(VaultError.INVALID) }
                demand(c.server==scope.server && peer==scope.account && c.account==scope.account,VaultError.INVALID)
            }
            Prepared.LINK -> {
                val c=try { LinkKeyWire.parse(payload) } catch(_:LinkKeyWire.Invalid) { throw VaultException(VaultError.INVALID) }
                demand(c.server==scope.server && c.toAccount==peer && c.toDevice==device && c.from.account==scope.account && peer!=scope.account,VaultError.INVALID)
            }
        }
    }
    /** An invitation leaves this device only signed as from this device (a stale enrollment never sends an old one). */
    private fun invitationFrom(payload:ByteArray,me:Self) {
        val invite=GroupRosterV2Wire.parseInviteControl(payload)
        try { demand(invite.from==SenderDevice(scope.account,me.device,me.epoch),VaultError.STALE) } finally { invite.bytes.fill(0) }
    }
    /** A profile card leaves this device only as from this device. */
    private fun profileFrom(payload:ByteArray,me:Self) {
        demand(GroupRosterV2Wire.parseProfileControl(payload).from==SenderDevice(scope.account,me.device,me.epoch),VaultError.STALE)
    }
    /** A payroll book leaves this device only as from this device. */
    /** A link key half leaves this device only as from this device (a stale enrollment never sends an old one). */
    private fun linkFrom(payload:ByteArray,me:Self) {
        val c=LinkKeyWire.parse(payload)
        demand(c.from==SenderDevice(scope.account,me.device,me.epoch),VaultError.STALE)
    }
    private fun payrollFrom(payload:ByteArray,me:Self) {
        val c=com.skammessenger.spaces.PayrollSyncWire.parse(payload)
        demand(c.account==scope.account && c.device==me.device && c.epoch==me.epoch,VaultError.STALE)
    }
    /** A group root leaves this device only as from this device, for the same reason. */
    private fun memberFrom(payload:ByteArray,me:Self) {
        val member=GroupRosterV2Wire.parseMemberControl(payload)
        try { demand(member.from==SenderDevice(scope.account,me.device,me.epoch),VaultError.STALE) } finally { member.wipe() }
    }
    /** [text], the payroll book of [space] another device of this account keeps, made one with this phone's (PayrollMerge) and
     * kept when that changes anything; a book this version cannot keep (too big, damaged) changes nothing. */
    private fun NativeDmTx.mergeOwnPayroll(space:String,text:String) {
        try {
            val kept=spaces().payrollBook(space)
            // Terms dated far ahead of this phone's clock never win for good: their time counts as unknown.
            val remote=com.skammessenger.spaces.PayrollWire.decode(text).let { (b,j) -> (if(b.at>System.currentTimeMillis()+24*60*60_000L)b.copy(at=0) else b) to j }
            val merged=com.skammessenger.spaces.PayrollMerge.merge(kept?.let { com.skammessenger.spaces.PayrollWire.decode(it) },remote)
            val c=java.util.Calendar.getInstance()
            val current=String.format(java.util.Locale.ROOT,"%04d-%02d",c.get(java.util.Calendar.YEAR),c.get(java.util.Calendar.MONTH)+1)
            val next=com.skammessenger.spaces.PayrollWire.encode(merged.first,merged.second,keepFrom=com.skammessenger.spaces.PayrollBook.windowStart(current))
            if(next!=kept) { spaces().putPayrollBook(space,next);payrollDirty.set(true) }
        } catch(_:com.skammessenger.spaces.Payroll.Invalid) { }
        // A book kept here that cannot be read stays as it is; the control is still acknowledged (never a stuck inbox head).
        catch(e:VaultException) { if(e.code==VaultError.LOCKED || e.code==VaultError.UNAVAILABLE)throw e }
    }
    /** A group root another device of this account sent ([GroupRosterV2Wire.parseMemberControl], its sender checked): the cards
     * are kept as this account's invitations - a card kept already must be the same exact control - and a root step for the
     * group lane replaces any earlier one of that group, keeping the cards an earlier step of the same root named (the oldest
     * step gives way when the list is full; the phone in the group tells again within a week). Nothing is kept for a group this
     * device pins under another root, or with a card that conflicts. */
    private fun NativeDmTx.keepGroupRoot(member:MemberControl,at:Long) {
        rosterHead(member.group)?.let { pinned -> if(pinned.root!=GroupRosterRoot(member.genesis,member.owner))return }
        val cards=member.invitations.map { it.invitationId to String(it.bytes,Charsets.UTF_8) }
        if(cards.any { (id,control) -> groupInvitation(member.group,id)?.let { it.control!=control }==true })return
        val until=at+DmGroupRootWorkCodec.FOLLOW_MS
        for((id,control) in cards) if(groupInvitation(member.group,id)==null)putGroupInvitation(member.group,id,DmGroupInvitation(control,at,until))
        val work=groupRootWork()
        // An earlier word on the same root may name cards this one lacks (a phone told before it knew a new add): the step keeps
        // both, up to what one control can carry.
        val ids=cards.map { it.first }
        val earlier=work.roots.firstOrNull { it.group==member.group && it.genesis==member.genesis && it.owner==member.owner }
        val merged=(earlier?.invitationIds.orEmpty()+ids).distinct().let { if(it.size<=DmGroupRootWorkCodec.MAX_INVITATIONS)it else ids }
        val roots=work.roots.filterNot { it.group==member.group }+DmPendingRoot(member.group,member.genesis,member.owner,merged,until)
        putGroupRootWork(DmGroupRootWork(roots.takeLast(DmGroupRootWorkCodec.MAX_ROOTS)))
    }
    private fun NativeDmTx.alreadyPrepared(peer:String,device:String,payload:ByteArray,envelopeId:String,me:Self):Boolean {
        demand(peer!=scope.account || device!=me.device,VaultError.INVALID)
        val old=preparedPacket(envelopeId) ?: return false
        try {
            val env=DeviceIdentity.parseEnvelope(old.envelope)
            demand(env.server==scope.server && env.fromAccount==scope.account && env.envelopeId==envelopeId &&
                env.toAccount==peer && env.toDevice==device && env.fromDevice==me.device && env.fromEpoch==me.epoch &&
                old.bodyDigest==DeviceIdentity.sha256Hex(payload),VaultError.CONFLICT)
            demand(peerProtocolFloor(peer)==2,VaultError.CORRUPT)
            return true
        } finally { old.envelope.fill(0) }
    }
    private fun prepareFrozen(peer:String,device:String,payload:ByteArray,bundle:RawPeerBundle,envelopeId:String,kind:Prepared=Prepared.CHAT) {
        validatePreparation(peer,device,payload,envelopeId,kind)
        demand(bundle.account==peer,VaultError.WRONG_SCOPE)
        state.transaction {
            val me=requireSource()
            when(kind) { Prepared.INVITATION->invitationFrom(payload,me);Prepared.MEMBER->memberFrom(payload,me);Prepared.PROFILE->profileFrom(payload,me);Prepared.PAYROLL->payrollFrom(payload,me);Prepared.LINK->linkFrom(payload,me);Prepared.CHAT->{} }
            if(alreadyPrepared(peer,device,payload,envelopeId,me))return@transaction
            // A ciphertext staged by another native path is not proof that it encrypts this plaintext.
            outbox(envelopeId)?.let { orphan -> orphan.ciphertext.fill(0);throw VaultException(VaultError.CONFLICT) }
            val target=DmV2Bundles.verifyIn(this,bundle,registry,scope.server,now()).singleOrNull { it.peer.device==device }
                ?: throw DmProtocolException("device_unavailable")
            val encrypted=engine.encryptIn(this,peer,sessionDevice(target.peer),payload,target.bundle,envelopeId)
            try {
                val bytes=DeviceIdentityBuilder.envelope(scope.server,scope.account,me.device,me.epoch,peer,device,envelopeId,
                    encrypted.type,DmV2Wire.base64Url(encrypted.ciphertext))
                try {
                    val at=now()
                    if(kind==Prepared.CHAT)prepareOutgoing(HistoryMessage("dm:$peer",envelopeId,0,at,payload,bytes))
                    putPreparedPacket(envelopeId,PreparedDmPacket(bytes,DeviceIdentity.sha256Hex(payload),at))
                    rememberV2(peer)
                } finally { bytes.fill(0) }
            } finally { encrypted.ciphertext.fill(0) }
        }
    }
    private fun NativeDmTx.validatePreparedTarget(env:DmEnvelope) {
        demand(env.toAccount!=scope.account || env.toDevice!=env.fromDevice,VaultError.INVALID)
        val out=outbox(env.envelopeId) ?: throw VaultException(VaultError.CORRUPT)
        try {
            val cert=certificate(env.toAccount,env.toDevice)?.cert ?: throw VaultException(VaultError.UNAVAILABLE)
            val entry=listEntries(env.toAccount)?.get(env.toDevice) ?: throw VaultException(VaultError.UNAVAILABLE)
            demand(!isBurned(env.toAccount,env.toDevice,cert.epoch),VaultError.UNAVAILABLE)
            demand(entry.status=="active" && entry.epoch==cert.epoch && entry.revision==cert.revision &&
                entry.certSha256==cert.sha256 && cert.issued.toEpochMilli()<=now()+300000 &&
                cert.expires.toEpochMilli()>=now()-300000,VaultError.STALE)
            demand(out.peer==env.toAccount && out.device=="${cert.device}:${cert.epoch}:${cert.olmCurve25519}" &&
                out.type==env.type,VaultError.STALE)
            val cipher=DeviceIdentity.decodeKey(env.ciphertext)
            try { demand(cipher.contentEquals(out.ciphertext),VaultError.CORRUPT) } finally { cipher.fill(0) }
        } finally { out.ciphertext.fill(0) }
    }
    /** Read the committed bytes by id, then sign. Never accepts a caller-supplied packet or replacement text. */
    /** [quiet]: the recipient's closed app is not woken (a control no person waits for). */
    @Synchronized fun sendPrepared(envelopeId:String,quiet:Boolean=false):SentReceipt=sendPreparedChecked(envelopeId,null,null,quiet)
    private fun sendPreparedChecked(envelopeId:String,plan:DmFanoutManifest?,target:DmFanoutTarget?,quiet:Boolean=false):SentReceipt {
        val signed=state.transaction {
            val packet=preparedPacket(envelopeId) ?: throw DmProtocolException("no_prepared_message")
            try {
                val me=requireSource()
                if(plan==null)demand(packet.fanoutLogicalId==null,VaultError.UNAVAILABLE)
                else demand(packet.fanoutLogicalId==plan.key,VaultError.CORRUPT)
                val env=DeviceIdentity.parseEnvelope(packet.envelope)
                if(plan!=null) {
                    savedFanoutWork(plan,me);validateFanoutPackets(plan,me,listOf(target!!));requireDeliveryCapacity(plan,me)
                } else validatePreparedTarget(env)
                demand(env.server==scope.server && env.fromAccount==scope.account && env.envelopeId==envelopeId &&
                    env.fromDevice==me.device && env.fromEpoch==me.epoch,VaultError.WRONG_SCOPE)
                demand(peerProtocolFloor(env.toAccount)==2,VaultError.CORRUPT)
                Triple(me,String(packet.envelope,Charsets.UTF_8),sign(DmV2Wire.ENVELOPE_DOMAIN,packet.envelope,me))
            } finally { packet.envelope.fill(0) }
        }
        state.transaction {
            val me=requireSource(signed.first)
            val bytes=signed.second.toByteArray(Charsets.UTF_8)
            try {
                if(plan!=null) {
                    savedFanoutWork(plan,me);validateFanoutPackets(plan,me,listOf(target!!));requireDeliveryCapacity(plan,me)
                } else validatePreparedTarget(DeviceIdentity.parseEnvelope(bytes))
            } finally { bytes.fill(0) }
        } // Recheck current source/recipient authorization immediately before dispatch.
        // Links without the internet: a contact's device nearby gets the same signed bytes over the direct link as well.
        if(plan!=null && target!=null && target.account!=scope.account)
            com.skammessenger.link.LinkCourier.offer(target.account,target.device,envelopeId,signed.second,signed.third,quiet)
        val preview=if(quiet || plan==null || target==null)null else previewFor(plan,target,signed.first)
        return if(quiet)transport.sendQuiet(signed.first.device,signed.first.epoch,signed.second,signed.third)
            else if(preview!=null)transport.sendWithPreview(signed.first.device,signed.first.epoch,signed.second,signed.third,preview)
            else transport.send(signed.first.device,signed.first.epoch,signed.second,signed.third)
    }
    /** The sealed notification preview of [plan]'s new message for [target]'s closed app (PushPreviewWire), or null: another
     * device of this account, no text kept for it, no preview key that device published, a key whose signature does not
     * check against the device's pinned certificate, or anything else. Never fails the send. */
    private fun previewFor(plan:DmFanoutManifest,target:DmFanoutTarget,me:Self):String? = try {
        val kept=if(target.account==scope.account)null else synchronized(previewTexts) { previewTexts["${plan.logicalId}:${plan.revision}"] }
        val kind=kept?.kind
        val raw=if(kind==null)null else transport.previewKeys(target.account).firstOrNull { it.device==target.device && it.epoch==target.epoch }
        if(kept==null || kind==null || raw==null)null else state.transaction {
            val self=requireSource(me)
            val peer=registry.peerDeviceIn(this,target.account,target.device)?.takeIf { it.epoch==target.epoch }
            val key=peer?.let { PushPreviewWire.verifiedKey(raw,scope.server,target.account,target.device,target.epoch,it.signingKey) }
            if(key==null)null else try {
                withSelf { rec ->
                    demand(rec.deviceId==self.device && rec.epoch==self.epoch,VaultError.STALE)
                    PushPreviewWire.seal(PushPreviewWire.Preview(scope.server,scope.account,self.device,self.epoch,target.account,target.device,
                        target.epoch,plan.logicalId,plan.revision,kept.at,kind,kept.text),String(rec.certBytes,Charsets.UTF_8),rec.certSig,rec.deviceSigningSecret,key)
                }
            } finally { key.fill(0) }
        }
    } catch(_:Throwable) { null }
    /** The sealed previews of [send]'s message for the members' phones its session key
     * went to ([targets]) - {account: {device: sealed}}, at most GROUP_PREVIEWS_MAX, each for a key that device published and
     * whose signature checks against its pinned certificate - or null. One read of the members' keys (kept 5 minutes); never
     * fails the send. */
    fun groupPreviews(send:DmGroupSend,targets:List<DmKeyShareTarget>):org.json.JSONObject? = try {
        val kept=synchronized(previewTexts) { previewTexts["g:${send.group}:${send.logicalId}:${send.revision}"] }
        val kind=kept?.kind
        val others=targets.filter { it.account!=scope.account }
        if(kept==null || kind==null || others.isEmpty())null else {
            // The phones that published a key first, then the cap (review 2026-10-25: slots never go to phones without one).
            val keys=transport.previewKeysFor(others.map { it.account }.distinct().take(64))
            val out=org.json.JSONObject();var made=0
            state.transaction {
                val self=requireSource()
                withSelf { rec ->
                    demand(rec.deviceId==self.device && rec.epoch==self.epoch,VaultError.STALE)
                    val cert=String(rec.certBytes,Charsets.UTF_8)
                    for(t in others) {
                        if(made>=GROUP_PREVIEWS_MAX)break
                        val raw=keys[t.account]?.firstOrNull { it.device==t.device && it.epoch==t.epoch } ?: continue
                        val peer=registry.peerDeviceIn(this,t.account,t.device)?.takeIf { it.epoch==t.epoch } ?: continue
                        val key=PushPreviewWire.verifiedKey(raw,scope.server,t.account,t.device,t.epoch,peer.signingKey) ?: continue
                        try {
                            val sealed=PushPreviewWire.seal(PushPreviewWire.Preview(scope.server,scope.account,self.device,self.epoch,t.account,t.device,
                                t.epoch,send.logicalId,send.revision,kept.at,kind,kept.text,send.group),cert,rec.certSig,rec.deviceSigningSecret,key) ?: continue
                            (out.optJSONObject(t.account) ?: org.json.JSONObject().also { out.put(t.account,it) }).put(t.device,sealed);made++
                        } finally { key.fill(0) }
                    }
                }
            }
            out.takeIf { made>0 }
        }
    } catch(_:Throwable) { null }
    /** This device's own preview key statement (PushPreviewWire.keyStatement), signed by its device key: only a statement of
     * this server, account and device (its own domain; never a general signer). */
    @Synchronized fun signPreviewKey(device:String,epoch:Long,statement:String):String = state.transaction {
        val me=requireSource()
        val s=PushPreviewWire.parseKeyStatement(statement) ?: throw VaultException(VaultError.INVALID)
        demand(s.server==scope.server && s.account==scope.account && s.device==me.device && s.epoch==me.epoch &&
            device==me.device && epoch==me.epoch,VaultError.WRONG_SCOPE)
        sign(PushPreviewWire.KEY_DOMAIN,statement.toByteArray(Charsets.UTF_8),me)
    }
    private fun receiptKey(env:DmEnvelope)="dm:${env.fromAccount}:${env.fromDevice}:${env.fromEpoch}:${env.envelopeId}"
    private fun logicalId(env:DmEnvelope)="${env.fromDevice}:${env.fromEpoch}:${env.envelopeId}"
    // The same device ID with a replacement epoch/Olm identity must NEVER reuse an old ratchet.
    private fun sessionDevice(peer:VerifiedPeerDevice)="${peer.device}:${peer.epoch}:${peer.cert.olmCurve25519}"
    internal class Received(val receiptKey:String,val duplicate:Boolean,val body:ByteArray?) {
        fun wipe() { body?.fill(0) }
    }
    /** [invite]: the stored row is a group invitation card (the intake asks for its auto-acceptance at once). */
    internal class ReceivedText(val receiptKey:String,val duplicateEnvelope:Boolean,val duplicateLogical:Boolean,
                                private val chatRoute:DmChatRoute?,private val chatRecordId:String?,val body:ByteArray?,
                                val invite:Boolean=false) {
        /** False for an envelope handled without chat history (a group key sent on the ordinary DM route): acknowledged
         * like text, never shown. */
        val isChat:Boolean get()=chatRoute!=null
        val route:DmChatRoute get()=chatRoute ?: throw IllegalStateException("not chat")
        val recordId:String get()=chatRecordId ?: throw IllegalStateException("not chat")
        fun wipe() { body?.fill(0) }
    }
    /** The duplicate answer for a committed envelope: its chat route, or none for a handled non-chat control. */
    private fun NativeDmTx.savedDuplicate(key:String,hint:DmEnvelope,prior:AcceptedDmPacket,me:Self):ReceivedText =
        if(prior.canonicalText) savedText(key,hint,prior,me).let { ReceivedText(key,true,true,textRoute(it),it.historyRecordId,null) }
        else { savedControl(key,hint,prior,me);ReceivedText(key,true,true,null,null,null) }
    /** A DM envelope handled by [receiveGroupControl]: [receiptKey] null while it waits for its routed roster revision to be
     * pinned (not decrypted, not acknowledged, read again later); otherwise acknowledged like text, [applied] false if refused. */
    internal class ReceivedControl(val receiptKey:String?,val applied:Boolean)
    private fun NativeDmTx.savedControl(key:String,env:DmEnvelope,prior:AcceptedDmPacket,me:Self):DmControlAcceptance {
        if(prior.canonicalText)throw DmProtocolException("route_changed")
        demand(env.server==scope.server && env.toAccount==scope.account && env.toDevice==me.device &&
            prior.receivingEpoch==me.epoch && this@NativeDmMessageFlow.receiptKey(env)==key,VaultError.WRONG_SCOPE)
        val binding=controlAcceptance(key) ?: throw VaultException(VaultError.CORRUPT)
        val committed=receipt(key) ?: throw VaultException(VaultError.CORRUPT)
        demand(binding.senderAccount==env.fromAccount && binding.senderDevice==env.fromDevice &&
            binding.senderEpoch==env.fromEpoch,VaultError.WRONG_SCOPE)
        demand(committed.kind=="stored" && committed.digestHex==DeviceIdentity.sha256Hex(prior.envelope) &&
            committed.at==prior.at && peerProtocolFloor(env.fromAccount)==2,VaultError.CORRUPT)
        val work=textAckWork(key,me.device,me.epoch) ?: throw VaultException(VaultError.CORRUPT)
        demand(work.msgId==prior.msgId,VaultError.CORRUPT)
        return binding
    }
    /** The (logicalId, revision) a storage ACK names - the chat message's for text; for a group control, which has no chat
     * identity, the envelope's own id and 0 (the server binds neither) - and the committed binding a recheck compares. */
    private fun NativeDmTx.savedAck(key:String,env:DmEnvelope,prior:AcceptedDmPacket,me:Self):Triple<String,Long,Any> =
        IntakeClock.spot("saved") { savedAckOwned(key,env,prior,me) }
    private fun NativeDmTx.savedAckOwned(key:String,env:DmEnvelope,prior:AcceptedDmPacket,me:Self):Triple<String,Long,Any> =
        if(prior.canonicalText) savedText(key,env,prior,me).let { Triple(it.logicalId,it.revision,it) }
        else savedControl(key,env,prior,me).let { Triple(env.envelopeId,0L,it) }
    /** The committed control for an exact retry (bytes, signature, msgId; never a new identity lookup); a waiting one (no key)
     * while this device has not pinned the routed revision; null when it must be received now. */
    private fun NativeDmTx.knownControl(key:String,hint:DmEnvelope,bytes:ByteArray,raw:IncomingEnvelope,
                                        purpose:EnvelopePurpose,me:Self):ReceivedControl? {
        requireSource(me)
        val prior=acceptedPacket(key)
        if(prior==null) {
            demand(receipt(key)==null && controlAcceptance(key)==null && textAcceptance(key)==null &&
                textAckWork(key,me.device,me.epoch)==null,VaultError.CORRUPT)
            val head=rosterHead(purpose.group)
            return if(head==null || head.revision<purpose.roster)ReceivedControl(null,false) else null
        }
        try {
            demand(prior.envelope.contentEquals(bytes) && prior.signature==raw.sig && prior.msgId==raw.msgId,VaultError.CONFLICT)
            val binding=savedControl(key,hint,prior,me)
            demand(binding.group==purpose.group && binding.routedRoster==purpose.roster,VaultError.CONFLICT)
            return ReceivedControl(key,binding.applied)
        } finally { prior.envelope.fill(0) }
    }
    /**
     * One DM envelope the server routed as a group control (`purpose` group-control: DEVICE-IDENTITY-WIRE-FORMAT §7.2/§7.4,
     * GROUP-V2-SERVER-DESIGN §7а), never a chat message. While this device has not pinned the routed roster revision it waits -
     * not decrypted, not acknowledged - and the caller reads on past it. Otherwise ONE transaction holds the sender identity,
     * signature and Olm decryption (the key is consumed exactly as for text) and, for a `group-key` control that applies
     * ([controlApplies]), its key in Megolm, with the receipt, the control binding and the ACK work. Plaintext that is not such a
     * control, or a key Megolm refuses, is kept as handled but not applied and acknowledged too: its Olm message is spent, and a
     * key is never stored outside Megolm.
     */
    fun receiveGroupControl(raw:IncomingEnvelope):ReceivedControl {
        val purpose=raw.purpose ?: throw DmProtocolException("not_control")
        demand(raw.msgId in 1..9007199254740991L,VaultError.INVALID)
        // A route this version does not know, or a malformed one, waits like a control without its roster: never chat,
        // never decrypted or acknowledged, never in the way of the rest of the queue (the server expires it).
        if(purpose.kind!="group-control" || purpose.group !in 1..GroupV2Wire.MAX_SAFE ||
            purpose.roster !in 1..GroupRosterV2Wire.MAX_REVISION)return ReceivedControl(null,false)
        val bytes=raw.envelopeText.toByteArray(Charsets.UTF_8)
        try {
            demand(bytes.size in 1..DeviceIdentity.MAX_ENVELOPE_BYTES,VaultError.INVALID)
            val hint=DeviceIdentity.parseEnvelope(bytes)
            demand(hint.server==scope.server && hint.toAccount==scope.account,VaultError.WRONG_SCOPE)
            val key=receiptKey(hint)
            val me=state.transaction { val source=requireSource();textAckQueue(source.device,source.epoch);source }
            demand(hint.toDevice==me.device,VaultError.WRONG_SCOPE)
            state.transaction { knownControl(key,hint,bytes,raw,purpose,me) }?.let { return it }
            val identity=try { transport.senderIdentity(me.device,me.epoch,raw.msgId) } catch(lookupFailure:Exception) {
                // As for text: another receiver may have committed and acknowledged these bytes while this lookup waited.
                state.transaction { knownControl(key,hint,bytes,raw,purpose,me) }?.takeIf { it.receiptKey!=null }?.let { return it }
                // The server will not name this sender now (a device revoked after sending, an account gone, a lookup
                // limit): the share cannot be authenticated, so it waits unacknowledged instead of stopping DM intake.
                if(lookupFailure is DmV2Refusal)return ReceivedControl(null,false)
                throw lookupFailure
            }
            return state.transaction {
                knownControl(key,hint,bytes,raw,purpose,me)?.let { return@transaction it }
                val sender=DmV2Incoming.senderIdentityIn(this,raw,identity,registry,now())
                try {
                    val v=DmV2Incoming.verify(raw,sender,scope.server,scope.account,me.device)
                    requireSource(me)
                    val cipher=DeviceIdentity.decodeKey(v.envelope.ciphertext)
                    try {
                        val plain=engine.decryptIn(this,sender.account,sessionDevice(sender),sender.olmCurve25519!!,v.envelope.type,cipher)
                        try {
                            val at=now()
                            val from=SenderDevice(sender.account,v.envelope.fromDevice,v.envelope.fromEpoch)
                            val control=try { GroupV2Wire.parseKeyControl(plain) } catch(_:DeviceIdentityException) { null }
                            val applied=try { control!=null && controlApplies(control,from,purpose,me) && infoApplies(control) && shareApplied(control,from) }
                                finally { control?.bytes?.fill(0) }
                            // Emulator check 2026-11-19 (a new member saw no group name until the first message): why a key share
                            // was not applied - revisions only, never a key.
                            if(control!=null && !applied) runCatching { val head=rosterHead(control.group)
                                android.util.Log.w("SKAM","group key share not applied: control rev ${control.rosterRevision}, pinned head ${head?.revision}, "+
                                    "member ${head?.members?.contains(scope.account)}, info ${control.info!=null}") }
                            // «Пространства»: a part of a space document from the group's owner; a malformed or
                            // foreign one is acknowledged and dropped like any control this phone does not apply.
                            if(control==null && controlType(plain)==com.skammessenger.spaces.SpacePartWire.TYPE)acceptSpacePart(plain,from,purpose)
                            putReceipt(key,DurableReceipt(DeviceIdentity.sha256Hex(v.envelope.bytes),"stored",at))
                            putAcceptedPacket(key,AcceptedDmPacket(v.envelope.bytes,raw.sig,raw.msgId,me.epoch,at,canonicalText=false))
                            putControlAcceptance(key,DmControlAcceptance(purpose.group,purpose.roster,from.account,from.device,
                                from.epoch,control?.session,applied))
                            rememberV2(sender.account)
                            queueTextAck(DmAckWork(raw.msgId,key,me.device,me.epoch,DmAckStatus.PENDING))
                            ReceivedControl(key,applied)
                        } finally { plain.fill(0) }
                    } finally { cipher.fill(0) }
                } finally { sender.olmCurve25519?.fill(0) }
            }
        } finally { bytes.fill(0) }
    }
    /**
     * «Пространства»: keeps a part of a space document sent on the group route of [purpose]'s group. It counts only when it
     * names this server and that group, comes from the group's owner as this device pins it, and every part assembles into a
     * document that its owner signed (SpaceManifestWire.open), for that space and revision, that names this group among its
     * channels and comes after the kept one. Then it replaces the kept document and the parts go. Anything else is dropped
     * (the envelope is acknowledged all the same); a full vault never holds up the queue.
     */
    private fun NativeDmTx.acceptSpacePart(plain:ByteArray,from:SenderDevice,purpose:EnvelopePurpose) {
        // Nothing a sender puts in a part may stop the queue (review H1): any failure drops the part, except this vault
        // being locked or gone (the envelope then waits, as for everything else).
        try {
            val p=com.skammessenger.spaces.SpacePartWire.parse(plain)
            if(p.server!=scope.server || p.group!=purpose.group)return
            val head=rosterHead(p.group) ?: return
            if(head.owner!=from.account || scope.account !in head.members)return
            val part=p.part;val owner=from.account
            val kept=spaces().doc(owner,part.space)?.let { (payload,sig) -> com.skammessenger.spaces.SpaceManifestWire.open(payload,sig) }
            if(kept!=null && part.revision<=kept.revision)return
            spaces().putPart(owner,part.space,part.hash,part.index,part.count,part.text)
            var assembly:com.skammessenger.spaces.SpaceChunks.Assembly?=null
            for(i in 0 until part.count) {
                val text=spaces().part(owner,part.space,part.hash,i) ?: return // not every part yet
                val one=part.copy(index=i,text=text)
                assembly=assembly?.also { it.add(one) } ?: com.skammessenger.spaces.SpaceChunks.Assembly(one)
            }
            val whole=try { assembly?.complete() } finally { if(assembly?.missing?.isEmpty()==true)spaces().dropParts(owner,part.space) } ?: return
            // "<signature>.<payload>": the signature is 86 characters.
            if(whole.length<88 || whole[86]!='.')return
            val sig=whole.substring(0,86);val payload=whole.substring(87)
            val m=com.skammessenger.spaces.SpaceManifestWire.open(payload,sig)
            if(m.owner!=owner || m.space!=part.space || m.revision!=part.revision || m.server!=scope.server)return
            if(m.channels.none { it.group==p.group })return
            if(kept!=null && m.revision<=kept.revision)return
            spaces().putDoc(owner,m.space,payload,sig,scope.account)
        } catch(e:VaultException) {
            if(e.code==VaultError.LOCKED || e.code==VaultError.UNAVAILABLE)throw e
        } catch(_:Exception) { }
    }
    /** §7.2/§7.4: `from` is the envelope's sender and `to` this account and device; the control names the routed group on this
     * server, under a revision at or before the routed one that this device has pinned (exact digest), and both sides are
     * members of that revision (a share for a revision before this account joined, or from outside it, is refused). */
    private fun NativeDmTx.controlApplies(c:GroupKeyControl,from:SenderDevice,purpose:EnvelopePurpose,me:Self):Boolean {
        if(c.server!=scope.server || c.group!=purpose.group || c.rosterRevision>purpose.roster)return false
        if(c.from!=from || c.toAccount!=scope.account || c.toDevice!=me.device)return false
        val head=rosterHead(c.group) ?: return false
        if(c.rosterRevision>head.revision)return false
        val pinned=rosterRevision(c.group,c.rosterRevision) ?: return false
        if(pinned.digest!=c.rosterDigest)return false
        val members=if(c.rosterRevision==head.revision)head.members else try {
            GroupRosterV2Wire.parseRoster(pinned.text.toByteArray(Charsets.UTF_8)).members
        } catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) }
        return from.account in members && scope.account in members
    }
    /** A carried group-info document must be the one the control's pinned roster revision names (its `info` digest); then it is
     * kept for the group's name and photo. False refuses the whole control: a key share with a foreign document is not applied. */
    private fun NativeDmTx.infoApplies(c:GroupKeyControl):Boolean {
        val carried=c.info ?: return true
        val document=try { android.util.Base64.decode(carried,android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP) }
            catch(_:IllegalArgumentException) { return false }
        try {
            val pinned=rosterRevision(c.group,c.rosterRevision) ?: return false
            val roster=try { GroupRosterV2Wire.parseRoster(pinned.text.toByteArray(Charsets.UTF_8)) } catch(_:DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) }
            try { GroupRosterV2Wire.groupInfoFor(roster,document,DeviceIdentity.sha256Hex(document)) } catch(_:DeviceIdentityException) { return false }
            putGroupInfo(c.group,document);return true
        } finally { document.fill(0) }
    }
    /** The key enters Megolm bound to its sender and revision; false when Megolm refuses it (another ratchet under the same
     * session, a retired session, a first index that is not the claimed one). A repeat of a held session counts as applied. */
    private fun NativeDmTx.shareApplied(c:GroupKeyControl,from:SenderDevice):Boolean {
        val key=try { android.util.Base64.decode(c.key,android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP) }
            catch(_:IllegalArgumentException) { return false }
        return try {
            state.withGroupEngine(this) { it.acceptKeyShareIn(this,c.group,from,c.rosterRevision,c.session,key,c.fromIndex) };true
        } catch(_:RatchetException) { false } finally { key.fill(0) }
    }
    private fun controlType(plain:ByteArray):String? = try { GroupV2Wire.controlType(plain) } catch(_:DeviceIdentityException) { null }
    /** The top-level "t" of chat content (DmChatContent); any other one is a control. */
    private val CHAT_TYPE="msg"
    private fun textRoute(binding:DmTextAcceptance)=DmChatRoute("dm:${binding.peer}",binding.author,
        binding.logicalId,binding.revision,binding.createdAt,binding.outgoing)
    private fun NativeDmTx.savedText(key:String,env:DmEnvelope,prior:AcceptedDmPacket,me:Self):DmTextAcceptance {
        demand(prior.canonicalText,VaultError.CORRUPT)
        demand(env.server==scope.server && env.toAccount==scope.account && env.toDevice==me.device &&
            prior.receivingEpoch==me.epoch && this@NativeDmMessageFlow.receiptKey(env)==key,VaultError.WRONG_SCOPE)
        val binding=textAcceptance(key) ?: throw VaultException(VaultError.CORRUPT)
        val committed=receipt(key) ?: throw VaultException(VaultError.CORRUPT)
        demand(binding.author==env.fromAccount && binding.outgoing==(env.fromAccount==scope.account) &&
            (!binding.outgoing || env.fromDevice!=me.device) && (binding.outgoing || binding.peer==env.fromAccount),VaultError.WRONG_SCOPE)
        demand(committed.kind=="stored" && committed.digestHex==DeviceIdentity.sha256Hex(prior.envelope) &&
            committed.at==prior.at && peerProtocolFloor(env.fromAccount)==2,VaultError.CORRUPT)
        val work=textAckWork(key,me.device,me.epoch)
        // Over the direct link (msgId 0): no server work until the server's copy comes (adoptLinked).
        if(prior.msgId==0L)demand(work==null,VaultError.CORRUPT)
        else demand(work!=null && work.msgId==prior.msgId,VaultError.CORRUPT)
        checkTextHistory(binding)
        return binding
    }
    /** Links without the internet (stage 1 step 3): the server's copy of a chat envelope that came over the direct link first -
     * the same bytes and signature - takes the server's msgId, and its ACK is queued like any receipt's (so the server drops it
     * and the sender gets the server's delivery proof). Any other packet is returned as it is. */
    private fun NativeDmTx.adoptLinked(key:String,prior:AcceptedDmPacket,bytes:ByteArray,sig:String,msgId:Long,me:Self):AcceptedDmPacket {
        if(prior.msgId!=0L || msgId<=0L || !prior.canonicalText || prior.receivingEpoch!=me.epoch ||
            !prior.envelope.contentEquals(bytes) || prior.signature!=sig)return prior
        demand(textAckWork(key,me.device,me.epoch)==null,VaultError.CORRUPT)
        // Accepted packets are written once: this is the one change the store allows them (adoptAcceptedPacket).
        adoptAcceptedPacket(key,msgId)
        queueTextAck(DmAckWork(msgId,key,me.device,me.epoch,DmAckStatus.PENDING))
        return prior.copy(msgId=msgId)
    }
    /** Canonical chat-only receiver. Registry, consumed key, ratchet, logical history, original envelope,
     * receipt and typed history binding commit together. No network ACK or plaintext escapes before FULL.
     * A retry authenticates stored bytes and proves the referenced row; it never requests a new identity.
     */
    fun inboxTarget():Pair<String,Long> = state.transaction { val me=requireSource();me.device to me.epoch }
    fun receiveInboxText(item:NativeDmInboxItem):ReceivedText {
        demand(!item.closed,VaultError.STALE)
        val decoded=DmLockedEnvelopeCodec.decode(item.payload)
        demand(decoded.namespace==item.namespace.id,VaultError.WRONG_SCOPE)
        state.transaction {
            val me=requireSource();demand(decoded.device==me.device && decoded.epoch==me.epoch,VaultError.WRONG_SCOPE)
            val exact=VaultFormat.utf8(decoded.incoming.envelopeText)
            try {
                val env=DeviceIdentity.parseEnvelope(exact)
                acceptedPacket(receiptKey(env))?.let { prior ->
                    try {
                        // An unverified queued row conflicting with an already authenticated envelope
                        // is a poison payload, NOT permission to erase or reinitialize durable history.
                        if(!prior.envelope.contentEquals(exact) || prior.signature!=decoded.incoming.sig ||
                            (prior.msgId!=decoded.incoming.msgId && prior.msgId!=0L))
                            throw DmInboxMessageRejected()
                    } finally { prior.envelope.fill(0) }
                }
            } finally { exact.fill(0) }
        }
        return receiveCanonicalText(decoded.incoming,item)
    }
    fun receiveText(raw:IncomingEnvelope):ReceivedText = receiveCanonicalText(raw,null)
    /**
     * A run of envelopes received in ONE commit
     * (NativeDmStateStore.batch) - each exactly as [receiveText] receives it alone, its transactions savepoints of the batch
     * (all of its writes undone when it throws) - with the senders' identities read from the server first, outside the commit.
     * Results in order up to and including the first failure; nothing after it is tried (the caller stops there, as it did
     * message by message). Durable only once this returns: acknowledge after it. Null: this Android cannot batch, nothing ran.
     */
    fun receiveTexts(raws:List<IncomingEnvelope>):List<Result<ReceivedText>>? {
        if(raws.isEmpty())return emptyList()
        if(!VaultDatabase.BATCHES)return null
        prefetchSenders(raws)
        val out=ArrayList<Result<ReceivedText>>(raws.size)
        // This flow's monitor before the store's (the order of every other flow call that opens a transaction), and no
        // network inside: an envelope whose sender is not known yet ends the run before it ([BatchBoundary]).
        val done=try { synchronized(this) {
            batchThread=Thread.currentThread();runFrozen.clear()
            // Step 2: the ack journal's index kept here for the run, written once before its commit.
            val index=NativeDmAckLedger.Deferred();NativeDmAckLedger.deferred.set(index)
            var held:List<Pair<Self,DmAckWork>> = emptyList()
            try {
                state.batch {
                    // Plan step 4 (2026-11-24 «да»): the acks confirmed since the last commit go in this run's commit -
                    // before its receives, so a receive's rollback (its savepoint, the index mark) never undoes them.
                    // (Its own savepoint: a record that fails is undone alone and those acks stay PENDING - sent again later.)
                    held=takeHeldAcks()
                    if(held.isNotEmpty()) { val mark=index.snapshot()
                        if(runCatching { state.transaction { recordHeld(this,held) } }.isFailure) { index.restore(mark);held=emptyList() } }
                    for(raw in raws) {
                        val mark=index.snapshot()
                        val got=runCatching { receiveCanonicalText(raw,null) }
                        // An undone receive (its savepoint rolled back) leaves no trace in the deferred index either.
                        if(got.isFailure)index.restore(mark)
                        if(got.exceptionOrNull() is BatchBoundary)break
                        out.add(got)
                        if(got.isFailure)break
                    }
                    state.transaction { flushTextAckIndex() }
                    true
                }.also { if(it==null)holdAgain(held) }?.also {
                    // Committed: the acks made for the texts this run kept go out without reading them again (a failed
                    // receive's savepoint was undone - its ack, if made, is dropped here).
                    if(readyAcks.size>READY_ACKS_MAX)readyAcks.clear()
                    for(got in out) got.getOrNull()?.let { r -> if(!r.duplicateEnvelope)runFrozen[r.receiptKey]?.let { readyAcks[r.receiptKey]=it } }
                }
            } catch(e:Throwable) { holdAgain(held);throw e } // not committed: the held acks wait for the next commit
            finally { batchThread=null;runFrozen.clear();NativeDmAckLedger.deferred.remove() }
        } } catch(e:Throwable) { out.forEach { it.getOrNull()?.wipe() };throw e } // the commit failed: nothing of it is kept
        if(done==null) { out.forEach { it.getOrNull()?.wipe() };return null }
        return out
    }
    /** The thread receiving a run in one commit ([receiveTexts]); its receives never wait for the network. */
    @Volatile private var batchThread:Thread?=null
    /** A receive in a run that would need a lookup first: the run ends before it, the envelope goes alone. */
    private class BatchBoundary:RuntimeException("batch boundary")
    /** The server's identity of each sender device in [raws] not known yet, before a batch (a lookup inside it would hold the
     * store while the network answers). Best effort: a failure here is met again, exactly as alone, by that envelope's receive. */
    private fun prefetchSenders(raws:List<IncomingEnvelope>) {
        val me=try { state.transaction { requireSource() } } catch(_:Exception) { return }
        val asked=HashSet<String>()
        for(raw in raws) {
            if(raw.purpose!=null || raw.msgId<=0L)continue
            val hint=try { DeviceIdentity.parseEnvelope(raw.envelopeText.toByteArray(Charsets.UTF_8)) } catch(_:Exception) { continue }
            if(hint.server!=scope.server || hint.toAccount!=scope.account || hint.toDevice!=me.device)continue
            if(!asked.add(senderKey(hint)) || knownSender(hint,raw.msgId)!=null)continue
            // A kept copy (a duplicate) needs no identity, and the server gives none for an acknowledged envelope.
            val kept=try { state.transaction { acceptedPacket(receiptKey(hint))?.let { it.envelope.fill(0);true } ?: false } } catch(_:Exception) { true }
            if(kept)continue
            try { senderOf(hint,me.device,me.epoch,raw.msgId) } catch(_:Exception) { }
        }
    }
    /**
     * Links without the internet: a chat envelope [account]'s device [device] handed over
     * the direct link (LinkSession named that device by the pair's proof). No server lookup: the device's signature is checked
     * with its certificate pinned here, then the message is read and kept like a server's copy - without a server msgId (0)
     * and without an ACK; the server's copy of the same bytes later takes its msgId ([adoptLinked]). Only chat from a contact's
     * device: anything else rolls back untouched and comes the usual way.
     */
    fun receiveLinked(account:String,device:String,envelopeText:String,sig:String):ReceivedText =
        receiveCanonicalText(IncomingEnvelope(0L,envelopeText,sig,now(),null),null,account to device)
    private fun receiveCanonicalText(raw:IncomingEnvelope,inbox:NativeDmInboxItem?,linked:Pair<String,String>?=null):ReceivedText {
        if(raw.purpose!=null)throw DmProtocolException("not_chat")
        if(linked==null)demand(raw.msgId in 1..9007199254740991L,VaultError.INVALID)
        else demand(raw.msgId==0L && inbox==null && linked.first!=scope.account,VaultError.INVALID)
        val bytes=raw.envelopeText.toByteArray(Charsets.UTF_8)
        var exposed:ByteArray?=null
        try {
            demand(bytes.size in 1..DeviceIdentity.MAX_ENVELOPE_BYTES,VaultError.INVALID)
            val hint=DeviceIdentity.parseEnvelope(bytes)
            demand(hint.server==scope.server && hint.toAccount==scope.account,VaultError.WRONG_SCOPE)
            if(linked!=null)demand(hint.fromAccount==linked.first && hint.fromDevice==linked.second,VaultError.WRONG_SCOPE)
            val key=receiptKey(hint)
            lateinit var me:Self
            /** The kept packet of [key]: a link receipt takes a server copy's msgId; over the link any kept copy of the same
             * bytes is the duplicate (whatever msgId it has). */
            fun NativeDmTx.kept():AcceptedDmPacket? = acceptedPacket(key)?.let { if(linked==null)adoptLinked(key,it,bytes,raw.sig,raw.msgId,me) else it }
            fun AcceptedDmPacket.same()=envelope.contentEquals(bytes) && signature==raw.sig && (linked!=null || msgId==raw.msgId)
            val c1=System.nanoTime()
            // In a run ([receiveTexts]) the main transaction below makes these same checks first, its savepoint
            // right after this one with nothing between - this one is skipped there (the sender's identity is known: no lookup).
            val batched=linked==null && batchThread===Thread.currentThread()
            // S23 2026-11-20: the journal's check and the kept copy's in one transaction (two before, each its own commit).
            val stored=if(batched)false else state.transaction {
                // The journal ready and its index readable (each entry's record is checked where it is read or settled).
                me=requireSource();textAckIndex(me.device,me.epoch)
                demand(hint.toDevice==me.device,VaultError.WRONG_SCOPE)
                val prior=kept()
                if(prior==null) {
                    demand(receipt(key)==null && textAcceptance(key)==null &&
                        textAckWork(key,me.device,me.epoch)==null,VaultError.CORRUPT)
                    false
                } else try {
                    demand(prior.same(),VaultError.CONFLICT)
                    savedDuplicate(key,hint,prior,me);true
                } finally { prior.envelope.fill(0) }
            }
            // S23 2026-11-20: one lookup per envelope hit the server's 120 a minute in a burst and stopped the intake; the
            // sender device's identity read for an earlier envelope serves for a minute (still fully checked below). If it
            // no longer fits, it is forgotten and the pass is tried again with a fresh lookup.
            IntakeClock.add(1,c1)
            if(!stored && linked==null && batchThread===Thread.currentThread() && knownSender(hint,raw.msgId)==null)throw BatchBoundary()
            var cachedSender=false
            val c2=System.nanoTime()
            val identity=if(stored || linked!=null)null else try {
                knownSender(hint,raw.msgId)?.also { cachedSender=true } ?: senderOf(hint,me.device,me.epoch,raw.msgId)
            } catch(lookupFailure:Exception) {
                // Another receiver can commit and ACK these same bytes while this lookup waits.
                // The server then correctly stops exposing its routing identity. Recover ONLY an
                // exact, currently authorized, readable durable duplicate; absence preserves the
                // original error. No new signature/decrypt/ACK is inferred from an unavailable key.
                val duplicate=state.transaction {
                    requireSource(me)
                    val prior=kept()
                    if(prior==null) {
                        demand(receipt(key)==null && textAcceptance(key)==null &&
                            textAckWork(key,me.device,me.epoch)==null,VaultError.CORRUPT)
                        null
                    } else try {
                        demand(prior.same(),VaultError.CONFLICT)
                        val duplicate=savedDuplicate(key,hint,prior,me)
                        if(inbox!=null)consumeInbox(inbox)
                        duplicate
                    } finally { prior.envelope.fill(0) }
                }
                if(duplicate!=null)return duplicate
                throw lookupFailure
            }
            IntakeClock.add(2,c2)
            val c3=System.nanoTime()
            val mark=identity?.let { identityMark(it) }
            val pinnedBefore=mark!=null && acceptedSenders[senderKey(hint)]==mark
            var senderChecked=false
            try { return state.transaction { val ci=System.nanoTime();try {
                if(batched) { me=requireSource();IntakeClock.spot("s.index") { textAckIndex(me.device,me.epoch) };demand(hint.toDevice==me.device,VaultError.WRONG_SCOPE) }
                else requireSource(me)
                IntakeClock.spot("s.kept") { kept() }?.let { prior ->
                    try {
                        demand(prior.same(),VaultError.CONFLICT)
                        val duplicate=savedDuplicate(key,hint,prior,me)
                        if(inbox!=null)consumeInbox(inbox)
                        return@transaction duplicate
                    } finally { prior.envelope.fill(0) }
                }
                IntakeClock.spot("s.absent") { demand(receipt(key)==null && textAcceptance(key)==null &&
                        textAckWork(key,me.device,me.epoch)==null,VaultError.CORRUPT) }
                val sender=if(linked!=null) {
                    // Over the link: the device as pinned here, its certificate current and Olm-capable (as senderIdentityIn asks).
                    val d=registry.peerDeviceIn(this,linked.first,linked.second) ?: throw DeviceIdentityException("stale-certificate")
                    val t=now()
                    if(d.cert.issued.toEpochMilli()>t+300000L || d.cert.expires.toEpochMilli()<t-300000L || "olm-v1" !in d.cert.capabilities ||
                        d.cert.olmEd25519==null || d.olmCurve25519==null) { d.olmCurve25519?.fill(0);throw DeviceIdentityException("capability") }
                    d
                } else try {
                    val id=identity ?: throw VaultException(VaultError.CORRUPT)
                    IntakeClock.spot(if(pinnedBefore)"s.pinned" else "s.accept") { if(pinnedBefore)DmV2Incoming.pinnedSenderIn(this,raw,id,registry,now()) else DmV2Incoming.senderIdentityIn(this,raw,id,registry,now()) }
                        .also { senderChecked=true }
                } catch(e:DeviceIdentityException) { acceptedSenders.remove(senderKey(hint));if(cachedSender) { forgetSender(hint);throw DmV2TransportFailure("sender identity again") };throw e }
                IntakeClock.add(4,ci)
                try {
                    val cv=System.nanoTime()
                    val v=try { DmV2Incoming.verify(raw,sender,scope.server,scope.account,me.device) }
                        catch(e:DeviceIdentityException) {
                            if(cachedSender) { forgetSender(hint);throw DmV2TransportFailure("sender identity again") }
                            if(inbox!=null)throw DmInboxMessageRejected();throw e }
                    // Own-account discovery may have delivered a newer list; keep the borrowed
                    // peer identity inside this lifetime even when authorization now refuses.
                    requireSource(me)
                    IntakeClock.add(5,cv)
                    val cipher=DeviceIdentity.decodeKey(v.envelope.ciphertext)
                    try {
                        val cd=System.nanoTime()
                        val plain=try { engine.decryptIn(this,sender.account,sessionDevice(sender),sender.olmCurve25519!!,v.envelope.type,cipher) }
                            catch(e:RatchetException) {
                                if(inbox!=null && e.code in setOf("invalid_message","identity_mismatch"))throw DmInboxMessageRejected()
                                throw e // no_session/decrypt/pickle/storage failures retain custody for recovery.
                            }
                        IntakeClock.add(6,cd)
                        try {
                            val at=now()
                            val type=controlType(plain)
                            // Over the link only chat: anything else rolls back (ratchet included) and comes via the server.
                            if(linked!=null && type!=null && type!=CHAT_TYPE)throw DmProtocolException("link_not_chat")
                            /** Handled and acknowledged like any envelope, never chat and never applied to Megolm: a control this
                             * route must not carry, an invitation its envelope does not vouch for, or a group root (kept as
                             * membership work when another device of this account sent it). */
                            fun handled(group:Long,session:String?):ReceivedText {
                                if(linked!=null)throw DmProtocolException("link_not_chat")
                                putReceipt(key,DurableReceipt(DeviceIdentity.sha256Hex(v.envelope.bytes),"stored",at))
                                putAcceptedPacket(key,AcceptedDmPacket(v.envelope.bytes,raw.sig,raw.msgId,me.epoch,at,canonicalText=false))
                                putControlAcceptance(key,DmControlAcceptance(group,0,sender.account,v.envelope.fromDevice,
                                    v.envelope.fromEpoch,session,false))
                                rememberV2(sender.account)
                                queueTextAck(DmAckWork(raw.msgId,key,me.device,me.epoch,DmAckStatus.PENDING))
                                if(inbox!=null)consumeInbox(inbox)
                                return ReceivedText(key,false,false,null,null,null)
                            }
                            if(type==GroupV2Wire.KEY_CONTROL) {
                                // §7а: a key share travels only on the group route. Here it is refused - never applied,
                                // never kept as an unreadable message (keys are not history, §7.2 amendment C) - and
                                // acknowledged like any handled envelope, so it never blocks the queue head.
                                val control=try { GroupV2Wire.parseKeyControl(plain) } catch(_:DeviceIdentityException) { null }
                                try { return@transaction handled(control?.group ?: 0,control?.session) } finally { control?.bytes?.fill(0) }
                            }
                            if(type==GroupRosterV2Wire.PROFILE_CONTROL) {
                                // A profile photo card: a contact's, or this account's own from another
                                // of its devices. Kept when it is from the device its envelope names, to this account on this
                                // server, and newer than the kept one; anything else is handled and dropped.
                                val card=try { GroupRosterV2Wire.parseProfileControl(plain) } catch(_:DeviceIdentityException) { null }
                                if(card!=null && card.server==scope.server && card.to==scope.account &&
                                    card.from==SenderDevice(sender.account,v.envelope.fromDevice,v.envelope.fromEpoch)) {
                                    // The newer card gives the photo; the gift profile is the newer of the two by its own signed
                                    // time, so a phone of the account that missed a change never brings an older profile back.
                                    val own=sender.account==scope.account
                                    val kept=if(own)ownProfile() else peerProfile(sender.account)
                                    val gift=GiftProfiles.newer(kept?.gift,card.gift,sender.account)
                                    val next=if(kept==null || kept.issued<card.issued)ProfileCard(card.photo,card.issued,gift,card.frame)
                                        else if(gift!=kept.gift)kept.copy(gift=gift) else null
                                    if(next!=null) { if(own)putOwnProfile(next) else putPeerProfile(sender.account,next) }
                                    // A new own card from another phone is told onward by that phone (its
                                    // choice of who sees the photo); this one then tells only the account's own devices.
                                    if(own && next!=null && next.issued!=kept?.issued)putOwnProfileForeign(next.issued)
                                }
                                return@transaction handled(0,null)
                            }
                            if(type==GroupRosterV2Wire.MEMBER_CONTROL) {
                                // A group root from another device of this account (one in that group): its cards are kept as this
                                // account's invitations and a root step queued for the group lane, which pins the chain from it.
                                // From another account, or naming another device than its envelope's, nothing is kept.
                                val member=try { GroupRosterV2Wire.parseMemberControl(plain) } catch(_:DeviceIdentityException) { null }
                                try {
                                    if(member!=null && member.server==scope.server && sender.account==scope.account &&
                                        member.from==SenderDevice(sender.account,v.envelope.fromDevice,v.envelope.fromEpoch))keepGroupRoot(member,at)
                                    return@transaction handled(member?.group ?: 0,null)
                                } finally { member?.wipe() }
                            }
                            if(type==com.skammessenger.spaces.PayrollSyncWire.TYPE) {
                                // The owner's payroll book from another device of this account (money review H2): made one with
                                // the book kept here (PayrollMerge), so this phone never offers again someone that one paid. From
                                // another account, naming another device than its envelope's, or unreadable: nothing is kept.
                                val c=try { com.skammessenger.spaces.PayrollSyncWire.parse(plain) } catch(_:Exception) { null }
                                if(c!=null && c.server==scope.server && sender.account==scope.account && c.account==scope.account &&
                                    c.device==v.envelope.fromDevice && c.epoch==v.envelope.fromEpoch)mergeOwnPayroll(c.space,c.book)
                                return@transaction handled(0,null)
                            }
                            if(type==LinkKeyWire.TYPE) {
                                // Links without the internet: a contact device's half of the pair key, kept when it is
                                // from the device its envelope names, to this device on this server; this device's own half is made
                                // then if it has none (NativeDmRuntime.tellLinks sends it back). Anything else is handled and dropped.
                                val c=try { LinkKeyWire.parse(plain) } catch(_:LinkKeyWire.Invalid) { null }
                                if(c!=null && c.server==scope.server && c.toAccount==scope.account && c.toDevice==me.device &&
                                    sender.account!=scope.account && c.from==SenderDevice(sender.account,v.envelope.fromDevice,v.envelope.fromEpoch)) {
                                    val theirs=android.util.Base64.decode(c.half,android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
                                    val list=linkHalves(sender.account).toMutableList()
                                    try {
                                        val i=list.indexOfFirst { it.device==c.from.device }
                                        val old=list.getOrNull(i)
                                        val mode=linkMode(sender.account);val chosen=mode in 2L..4L
                                        if(old?.theirs==null || !old.theirs.contentEquals(theirs)) {
                                            val mine=old?.mine?.copyOf() ?: ByteArray(32).also { SecureRandom().nextBytes(it) }
                                            // A new half of that device (it made the pair anew) is answered again.
                                            val next=LinkHalves(c.from.device,mine,theirs.copyOf(),if(old?.theirs==null)old?.toldAt ?: 0L else 0L)
                                            if(i>=0)list[i]=next else if(list.size<NativeLinkPairs.MAX_DEVICES)list.add(next)
                                            putLinkHalves(sender.account,list)
                                            // Answered at once only when this phone's person chose a direct way.
                                            if(next.toldAt==0L && chosen)com.skammessenger.link.LinkHost.owed()
                                        }
                                        // A half comes only from a contact that chose a direct way: without a way chosen here it is a
                                        // proposal, the chat's invitation («Подключить») - the same half too (a pair made before the
                                        // contact was asked, or that contact's way changed).
                                        // Both «Только …» and on different media: the contact's way is offered too (the phones would
                                        // never meet directly otherwise).
                                        val proposed=when(c.mode) { "bluetooth"->2L;"wifi"->3L;else->4L }
                                        putLinkInvite(sender.account,proposed.takeIf { linkWaysDiffer(mode,it) })
                                        com.skammessenger.link.LinkHost.changed()
                                    } finally { list.forEach { it.wipe() };theirs.fill(0) }
                                }
                                return@transaction handled(0,null)
                            }
                            // A control of a later version (a top-level "t" this one does not know, never chat's "msg"): handled
                            // and acknowledged, never a chat row and never a poison head, so a newer phone's new kind of control
                            // never stops an older phone of the account nor shows its contacts an unreadable message.
                            if(type!=null && type!=CHAT_TYPE && type!=GroupRosterV2Wire.INVITE_CONTROL)return@transaction handled(0,null)
                            // Verified content this version cannot read is kept exactly as received and acknowledged after
                            // the commit like any message, never shown as text; only an own device's unreadable content
                            // remains a poison head (a bug there must not be swallowed). See DM-V2-CANARY-PLAN.
                            var readable=true
                            val (route,local,digest)=if(type==GroupRosterV2Wire.INVITE_CONTROL) {
                                // GROUP-V2-SERVER-DESIGN §9.1: an invitation travels on the ordinary DM route (the invitee is
                                // not a member yet). One its envelope vouches for - this server, this account, the sending
                                // device itself - stays in the chat with the inviter as an invitation card, never as text.
                                readable=false
                                val invite=try { GroupRosterV2Wire.parseInviteControl(plain) } catch(_:DeviceIdentityException) { null }
                                try {
                                    if(invite==null || invite.server!=scope.server || invite.toAccount!=scope.account ||
                                        invite.from!=SenderDevice(sender.account,v.envelope.fromDevice,v.envelope.fromEpoch))
                                        return@transaction handled(invite?.group ?: 0,null)
                                } finally { invite?.bytes?.fill(0) }
                                val card=DmChatHeader(scope.server,v.envelope.fromAccount,scope.account,v.envelope.envelopeId,0,at)
                                val wrapped=DmChatContent.invitation(plain)
                                try {
                                    Triple(DmChatContent.routeHeader(card,v.envelope,scope.account,me.device),
                                        receiveChatOpaque(card,wrapped,true),DeviceIdentity.sha256Hex(wrapped))
                                } finally { wrapped.fill(0) }
                            } else try {
                                val content=DmChatContent.parseMessage(plain)
                                val route=DmChatContent.routeIncoming(content,v.envelope,scope.account,me.device)
                                val ch=System.nanoTime()
                                Triple(route,receiveChatMessage(content).also { IntakeClock.add(7,ch) },DeviceIdentity.sha256Hex(plain))
                            } catch(unreadable:DmChatContentException) {
                                readable=false
                                val header=DmChatContent.peek(plain)
                                if(header!=null) {
                                    val route=DmChatContent.routeHeader(header,v.envelope,scope.account,me.device)
                                    Triple(route,receiveChatOpaque(header,plain,header.revision==0L),DeviceIdentity.sha256Hex(plain))
                                } else {
                                    if(v.envelope.fromAccount==scope.account)throw unreadable
                                    val synthetic=DmChatHeader(scope.server,v.envelope.fromAccount,scope.account,v.envelope.envelopeId,0,at)
                                    val wrapped=DmChatContent.unreadable(plain)
                                    try {
                                        Triple(DmChatContent.routeHeader(synthetic,v.envelope,scope.account,me.device),
                                            receiveChatOpaque(synthetic,wrapped,true),DeviceIdentity.sha256Hex(wrapped))
                                    } finally { wrapped.fill(0) }
                                }
                            }
                            val binding=DmTextAcceptance(route.author,route.chat.removePrefix("dm:"),route.logicalId,route.revision,
                                route.createdAt,digest,local.recordId,route.outgoing,local.duplicate)
                            val cr=System.nanoTime()
                            val durable=DurableReceipt(DeviceIdentity.sha256Hex(v.envelope.bytes),"stored",at)
                            IntakeClock.spot("p.receipt") { putReceipt(key,durable) }
                            IntakeClock.spot("p.packet") { putAcceptedPacket(key,AcceptedDmPacket(v.envelope.bytes,raw.sig,raw.msgId,me.epoch,at,canonicalText=true)) }
                            IntakeClock.spot("p.binding") { putTextAcceptance(key,binding) };IntakeClock.spot("p.v2") { rememberV2(sender.account) }
                            // Over the link: no server work (msgId 0) until the server's copy comes (adoptLinked).
                            if(linked==null) {
                                val ackWork=IntakeClock.spot("p.ack") { queueTextAck(DmAckWork(raw.msgId,key,me.device,me.epoch,DmAckStatus.PENDING)) }
                                if(batchThread===Thread.currentThread())IntakeClock.spot("p.freeze") { freezeAtReceive(key,v.envelope,binding,durable,ackWork,me) }
                            }
                            if(inbox!=null)consumeInbox(inbox)
                            if(!local.duplicate && readable)exposed=plain.copyOf()
                            IntakeClock.add(8,cr)
                            ReceivedText(key,false,local.duplicate,route,local.recordId,exposed,invite=type==GroupRosterV2Wire.INVITE_CONTROL)
                        } finally { plain.fill(0) }
                    } finally { cipher.fill(0) }
                } finally { sender.olmCurve25519?.fill(0) }
            } finally { IntakeClock.add(9,ci) } }.also { if(senderChecked && mark!=null) { if(acceptedSenders.size>500)acceptedSenders.clear();acceptedSenders[senderKey(hint)]=mark } }
            } finally { IntakeClock.add(3,c3) }
        } catch(e:Throwable) { exposed?.fill(0);throw e }
        finally { bytes.fill(0) }
    }
    /** Strict text ACK, not a loose prototype fallback. Rebuilds exact bytes from a complete committed
     * per-envelope receipt + inner logical binding + readable history (or a handled group control's binding).
     * No caller-provided ACK fields. */
    private data class TextAckDispatch(val source:Self,val work:DmAckWork,val binding:Any,
                                       val receipt:DurableReceipt,val text:String?,val signature:String?,val atReceive:Boolean=false)
    /** In a run ([receiveTexts]) each text's ack is made in
     * its own receive, from the values that transaction writes - the same bytes [freezeTextAckIn] would rebuild from them. Kept
     * here (the run's thread only) until the run's commit is done, then in [readyAcks]; dropped if the commit fails. */
    private val runFrozen=HashMap<String,TextAckDispatch>()
    /** Acks made at their receive whose run is committed, by receipt key, until [acknowledgeTexts] sends them. Memory only:
     * anything not here (a restart, a duplicate, a single receive) is frozen from the kept records as before. */
    private val readyAcks=java.util.concurrent.ConcurrentHashMap<String,TextAckDispatch>()
    /** [freezeTextAckIn]'s ack for a text this transaction has just written: [env] verified, its [binding] and [receipt] as
     * written, [work] just queued. */
    private fun NativeDmTx.freezeAtReceive(key:String,env:DmEnvelope,binding:DmTextAcceptance,receipt:DurableReceipt,work:DmAckWork,me:Self) {
        val ack=DeviceIdentityBuilder.storageAck(scope.server,scope.account,me.device,me.epoch,env.fromAccount,
            env.fromDevice,env.envelopeId,binding.logicalId,binding.revision,receipt.digestHex,"stored",
            DeviceIdentityBuilder.time(receipt.at))
        try { runFrozen[key]=TextAckDispatch(me,work,binding,receipt,String(ack,Charsets.UTF_8),sign(DmV2Wire.STORAGE_ACK_DOMAIN,ack,me),atReceive=true) }
        finally { ack.fill(0) }
    }
    fun acknowledgeText(key:String):Long {
        readyAcks.remove(key) // alone it is frozen from the kept records
        val frozen=state.transaction {
            val me=requireSource()
            textAckQueue(me.device,me.epoch) // No network admission without an initialized, intact journal.
            val prior=acceptedPacket(key) ?: throw DmProtocolException("no_saved_message")
            try {
                val env=DeviceIdentity.parseEnvelope(prior.envelope)
                val (logicalId,revision,binding)=savedAck(key,env,prior,me)
                val committed=receipt(key) ?: throw VaultException(VaultError.CORRUPT)
                val work=textAckWork(key,me.device,me.epoch) ?: throw VaultException(VaultError.CORRUPT)
                if(work.status==DmAckStatus.CONFIRMED)
                    return@transaction TextAckDispatch(me,work,binding,committed,null,null)
                val ack=DeviceIdentityBuilder.storageAck(scope.server,scope.account,me.device,me.epoch,env.fromAccount,
                    env.fromDevice,env.envelopeId,logicalId,revision,committed.digestHex,"stored",
                    DeviceIdentityBuilder.time(committed.at))
                try { TextAckDispatch(me,work,binding,committed,String(ack,Charsets.UTF_8),sign(DmV2Wire.STORAGE_ACK_DOMAIN,ack,me)) }
                finally { ack.fill(0) }
            } finally { prior.envelope.fill(0) }
        }
        fun NativeDmTx.recheck():DmAckWork {
            val me=requireSource(frozen.source)
            val prior=acceptedPacket(key) ?: throw VaultException(VaultError.CORRUPT)
            try {
                val savedReceipt=receipt(key) ?: throw VaultException(VaultError.CORRUPT)
                demand(savedAck(key,DeviceIdentity.parseEnvelope(prior.envelope),prior,me).third==frozen.binding &&
                    savedReceipt.digestHex==frozen.receipt.digestHex && savedReceipt.kind==frozen.receipt.kind &&
                    savedReceipt.at==frozen.receipt.at && prior.msgId==frozen.work.msgId,VaultError.CORRUPT)
                val work=textAckWork(key,me.device,me.epoch) ?: throw VaultException(VaultError.CORRUPT)
                demand(work.copy(status=frozen.work.status)==frozen.work,VaultError.CONFLICT)
                return work
            } finally { prior.envelope.fill(0) }
        }
        val current=state.transaction { recheck() }
        if(current.status==DmAckStatus.CONFIRMED)return current.msgId
        if(current.status==DmAckStatus.GONE)throw DmAckGone(current.msgId)
        val got=try {
            transport.ack(frozen.source.device,frozen.source.epoch,
                frozen.text ?: throw VaultException(VaultError.CORRUPT),
                frozen.signature ?: throw VaultException(VaultError.CORRUPT))
        } catch(refused:DmV2Refusal) {
            // The server no longer holds this envelope: its delivery deadline passed (say, a lost reply and then an
            // offline week) or its sender's account was deleted. Nothing is left to acknowledge, and pending work would
            // stop every later pass at the queue head. The stored message stays; the server recorded no delivery.
            if(refused.message !in ENVELOPE_GONE)throw refused
            state.transaction { recheck();goneTextAck(frozen.work) }
            throw DmAckGone(frozen.work.msgId)
        }
        demand(got==frozen.work.msgId,VaultError.CONFLICT)
        // Re-read the CURRENT queue under FULL; another runtime may have appended while HTTP waited.
        // A lost reply/pre-commit failure stays PENDING; a lost post-commit result stays CONFIRMED.
        state.transaction { recheck();confirmTextAck(frozen.work) }
        return got
    }
    /** [journalChecked]: the caller checked the whole journal in this transaction already (a batch checks it once). */
    private fun NativeDmTx.freezeTextAckIn(key:String,journalChecked:Boolean=false):TextAckDispatch {
        val me=requireSource()
        if(!journalChecked)textAckQueue(me.device,me.epoch) // No network admission without an initialized, intact journal.
        val prior=acceptedPacket(key) ?: throw DmProtocolException("no_saved_message")
        try {
            val env=DeviceIdentity.parseEnvelope(prior.envelope)
            val (logicalId,revision,binding)=savedAck(key,env,prior,me)
            val committed=receipt(key) ?: throw VaultException(VaultError.CORRUPT)
            val work=textAckWork(key,me.device,me.epoch) ?: throw VaultException(VaultError.CORRUPT)
            if(work.status==DmAckStatus.CONFIRMED)
                return TextAckDispatch(me,work,binding,committed,null,null)
            val ack=DeviceIdentityBuilder.storageAck(scope.server,scope.account,me.device,me.epoch,env.fromAccount,
                env.fromDevice,env.envelopeId,logicalId,revision,committed.digestHex,"stored",
                DeviceIdentityBuilder.time(committed.at))
            try { return TextAckDispatch(me,work,binding,committed,String(ack,Charsets.UTF_8),sign(DmV2Wire.STORAGE_ACK_DOMAIN,ack,me)) }
            finally { ack.fill(0) }
        } finally { prior.envelope.fill(0) }
    }
    /** [acknowledgeText]'s recheck: the frozen ack still describes the kept message and its work. */
    private fun NativeDmTx.recheckTextAck(key:String,frozen:TextAckDispatch):DmAckWork {
        val me=requireSource(frozen.source)
        val prior=acceptedPacket(key) ?: throw VaultException(VaultError.CORRUPT)
        try {
            val savedReceipt=receipt(key) ?: throw VaultException(VaultError.CORRUPT)
            demand(savedAck(key,DeviceIdentity.parseEnvelope(prior.envelope),prior,me).third==frozen.binding &&
                savedReceipt.digestHex==frozen.receipt.digestHex && savedReceipt.kind==frozen.receipt.kind &&
                savedReceipt.at==frozen.receipt.at && prior.msgId==frozen.work.msgId,VaultError.CORRUPT)
            val work=textAckWork(key,me.device,me.epoch) ?: throw VaultException(VaultError.CORRUPT)
            demand(work.copy(status=frozen.work.status)==frozen.work,VaultError.CONFLICT)
            return work
        } finally { prior.envelope.fill(0) }
    }
    /**
     * [acknowledgeText] for a page of keys with one request (S23 2026-11-20: a round trip per message made a backlog of
     * hundreds crawl at ~3 a second). Each key is frozen and rechecked exactly as alone; the server answers each item on
     * its own. Per key: its msgId, or what [acknowledgeText] would have thrown ([DmAckGone] for an envelope the server no
     * longer holds). A transport failure leaves every sent item PENDING and fails them all (the next pass sends again).
     */
    fun acknowledgeTexts(keys:List<String>):List<Result<Long>> {
        if(keys.size<=1)return keys.map { k -> runCatching { acknowledgeText(k) } }
        val out=arrayOfNulls<Result<Long>>(keys.size)
        val sending=ArrayList<Pair<Int,TextAckDispatch>>()
        // One vault transaction for the page's freezes and rechecks (read and sign only): three per ack was most of its
        // time on the S23, not the network.
        val t0=android.os.SystemClock.elapsedRealtime();var tSend=0L;var tRecord=0L
        val prepared=state.transaction {
            val me=requireSource();textAckQueue(me.device,me.epoch) // the whole journal checked once for the page
            // In the same transaction nothing moves between a freeze and its recheck: the frozen work is the current one
            // (the answers are recorded after a recheck of their own).
            // An ack made at its receive goes as it is while its work is still exactly the one it was made with (the same
            // source, still PENDING); otherwise it is frozen again from the kept records.
            keys.map { key -> runCatching {
                readyAcks.remove(key)?.let { ready -> if(ready.source==me) { val work=textAckWork(key,me.device,me.epoch)
                    if(work==ready.work)return@runCatching ready to work } }
                val f=freezeTextAckIn(key,journalChecked=true);f to f.work } } }
        for((i,ready) in prepared.withIndex()) {
            val (frozen,current)=ready.getOrElse { e -> out[i]=Result.failure(e);continue }
            when {
                current.status==DmAckStatus.CONFIRMED -> out[i]=Result.success(current.msgId)
                current.status==DmAckStatus.GONE -> out[i]=Result.failure(DmAckGone(current.msgId))
                frozen.text==null || frozen.signature==null -> out[i]=Result.failure(VaultException(VaultError.CORRUPT))
                else -> sending.add(i to frozen)
            }
        }
        val tPrepared=android.os.SystemClock.elapsedRealtime()
        // One device and epoch per request: the frozen sources are this account's one current device.
        for((source,group) in sending.groupBy { it.second.source }) {
            val sendAt=android.os.SystemClock.elapsedRealtime()
            val outcomes=try { transport.ackBatch(source.device,source.epoch,group.map { it.second.text!! to it.second.signature!! }) }
                catch(e:Exception) { group.forEach { (i,_) -> out[i]=Result.failure(e) };continue }
            val recordAt=android.os.SystemClock.elapsedRealtime();tSend+=recordAt-sendAt
            // The server's answers recorded in one transaction; if any item fails there, each is recorded on its own instead.
            fun record(tx:NativeDmTx,n:Int,item:Pair<Int,TextAckDispatch>):Long {
                val (i,frozen)=item;val key=keys[i];val outcome=outcomes[n]
                val got=outcome.msgId
                if(got==null) {
                    val refusal=outcome.refusal ?: ""
                    if(refusal !in ENVELOPE_GONE)throw DmV2Refusal(refusal)
                    with(tx) { recheckTextAck(key,frozen);goneTextAck(frozen.work) }
                    throw DmAckGone(frozen.work.msgId)
                }
                demand(got==frozen.work.msgId,VaultError.CONFLICT)
                with(tx) { recheckTextAck(key,frozen);confirmTextAck(frozen.work) }
                return got
            }
            // Plan step 4 (2026-11-24 «да»): acks made at their receive, every one confirmed as sent, need no recheck -
            // their record waits for the next run's commit (or the pass's end, [recordHeldAcks]) instead of an fsync of its own.
            val allHeld=group.withIndex().all { (n,item) -> item.second.atReceive && outcomes[n].msgId!=null && outcomes[n].msgId==item.second.work.msgId }
            if(allHeld) {
                synchronized(heldLock) { group.forEach { (_,frozen) -> heldAcks.add(frozen.source to frozen.work) } }
                for((n,item) in group.withIndex())out[item.first]=Result.success(outcomes[n].msgId!!)
                tRecord+=android.os.SystemClock.elapsedRealtime()-recordAt
                continue
            }
            val together=runCatching { state.transaction {
                // Acks made at their receive: written once by that commit and never rewritten (their work is checked as it is
                // settled), so no recheck reads the message's records again; they are confirmed in one write of the journal.
                val settleTogether=ArrayList<DmAckWork>()
                val results=group.withIndex().map { (n,item) ->
                    val outcome=outcomes[n]
                    if(outcome.msgId==null && (outcome.refusal ?: "") !in ENVELOPE_GONE)Result.failure<Long>(DmV2Refusal(outcome.refusal ?: ""))
                    else if(outcome.msgId==null) { recheckTextAck(keys[item.first],item.second);goneTextAck(item.second.work);Result.failure<Long>(DmAckGone(item.second.work.msgId)) }
                    else { demand(outcome.msgId==item.second.work.msgId,VaultError.CONFLICT)
                        if(item.second.atReceive) { requireSource(item.second.source);settleTogether.add(item.second.work) }
                        else { recheckTextAck(keys[item.first],item.second);confirmTextAck(item.second.work) }
                        Result.success(outcome.msgId!!) }
                }
                if(settleTogether.isNotEmpty())confirmTextAcks(settleTogether)
                results } }
            together.onSuccess { results -> for((n,item) in group.withIndex())out[item.first]=results[n] }
            together.onFailure { for((n,item) in group.withIndex())out[item.first]=runCatching { state.transaction { record(this,n,item) } } }
            tRecord+=android.os.SystemClock.elapsedRealtime()-recordAt
        }
        try { android.util.Log.w("SKAM","acks: ${keys.size}, prepare ${tPrepared-t0} ms, send $tSend ms, record $tRecord ms") } catch(_:Throwable) { }
        return out.map { it ?: Result.failure(VaultException(VaultError.CORRUPT)) }
    }
    /** Acks the server confirmed, waiting for a commit to record them (plan step 4): with the source they were sent for.
     * Memory only - until recorded their work stays PENDING in the vault, so a process death sends them again and the
     * server answers as before (the msgId, or the envelope gone). */
    private val heldAcks=ArrayList<Pair<Self,DmAckWork>>()
    private val heldLock=Any()
    private fun takeHeldAcks():List<Pair<Self,DmAckWork>> = synchronized(heldLock) { if(heldAcks.isEmpty())emptyList() else ArrayList(heldAcks).also { heldAcks.clear() } }
    private fun holdAgain(held:List<Pair<Self,DmAckWork>>) { if(held.isNotEmpty())synchronized(heldLock) { heldAcks.addAll(0,held) } }
    /** [held] recorded in [tx], a source's acks at once; acks of a source that is not this device's current one any more are
     * left as they are (PENDING: sent again and settled then). */
    private fun recordHeld(tx:NativeDmTx,held:List<Pair<Self,DmAckWork>>) {
        if(held.isEmpty())return
        with(tx) {
            for((source,works) in held.groupBy({ it.first },{ it.second })) {
                val current=runCatching { requireSource(source) }.isSuccess
                if(current)confirmTextAcks(works)
            }
        }
    }
    /** The pass's end (NativeDmTextIncomingCoordinator): what is still held recorded in one commit. */
    fun recordHeldAcks() {
        val held=takeHeldAcks()
        if(held.isEmpty())return
        // A record that fails (the account locked meanwhile) leaves those acks PENDING: the next pass sends them again.
        runCatching { state.transaction { recordHeld(this,held) } }
    }
    /** At most this many [readyAcks] are kept (a backlog never acknowledged is frozen again from the kept records). */
    private val READY_ACKS_MAX=4000
    /** ack_dm_v2 refusals (server/dm-v2.js) meaning the server no longer holds the envelope at all. */
    private val ENVELOPE_GONE=setOf("Envelope expired","Unknown envelope")
    /** Enumerates durable work, not the server queue: acknowledged messages may vanish from fetch. */
    fun pendingTextAcks():List<DmAckEntry> = state.transaction {
        val me=requireSource();textAckQueue(me.device,me.epoch).entries
    }
    /** Bounded fetch for THIS authorized device. No durable cursor that could skip an earlier failure; [after] is the
     * caller's pass-local position, used only to read past group controls still waiting for their roster. */
    private class TrialDone(m:String):RuntimeException(m)
    /** Test builds' probe: the head of this device's server queue against what is kept for it here (why a receive refuses).
     * Ids, counts and states only - no content. */
    fun debugHead():String {
        val page=fetchTextPage(3,0)
        return page.joinToString(" | ") { raw ->
            val hint=try { DeviceIdentity.parseEnvelope(raw.envelopeText.toByteArray(Charsets.UTF_8)) } catch(e:Exception) { return@joinToString "msgId=${raw.msgId} unparsable" }
            val key=receiptKey(hint)
            // The receive's first step tried here and rolled back: where it refuses.
            val trial=try { state.transaction {
                val me=requireSource()
                val p=acceptedPacket(key) ?: throw TrialDone("no prior")
                val b=raw.envelopeText.toByteArray(Charsets.UTF_8)
                val a=adoptLinked(key,p,b,raw.sig,raw.msgId,me)
                if(a.msgId!=raw.msgId)throw TrialDone("not adopted: epoch ${p.receivingEpoch} vs ${me.epoch}")
                savedDuplicate(key,hint,a,me)
                throw TrialDone("duplicate ok")
            } } catch(t:TrialDone) { t.message } catch(e:Throwable) {
                e.javaClass.simpleName+" "+(e as? VaultException)?.code+" at "+e.stackTrace.take(8).joinToString("<") { "${it.methodName}:${it.lineNumber}" } }
            state.transaction {
                val me=requireSource()
                val prior=acceptedPacket(key)
                val work=textAckWork(key,me.device,me.epoch)
                val queue=textAckQueue(me.device,me.epoch).entries
                val clash=queue.filter { it.msgId==raw.msgId && it.receiptKey!=key }.size
                try {
                    "trial=[$trial] msgId=${raw.msgId} env=${hint.envelopeId} from=${hint.fromAccount.take(6)} "+
                        "prior=${prior?.let { "msgId ${it.msgId} text ${it.canonicalText} epoch ${it.receivingEpoch}/${me.epoch}" }} "+
                        "work=${work?.let { "msgId ${it.msgId} ${it.status}" }} queue=${queue.size} clash=$clash"
                } finally { prior?.envelope?.fill(0) }
            }
        }
    }
    /** The head of [sender]'s own queue for this device (see [fetchTextPage]). */
    fun fetchTextPageFrom(sender:String,limit:Int):List<IncomingEnvelope> {
        demand(limit in 1..MAX_PAGE,VaultError.INVALID);DmProtocolPolicy.requirePeer(sender)
        val me=state.transaction { val source=requireSource();textAckQueue(source.device,source.epoch);source }
        val page=transport.fetchFrom(me.device,me.epoch,sender,limit)
        state.transaction { requireSource(me);textAckQueue(me.device,me.epoch) }
        demand(page.size<=limit,VaultError.INVALID)
        demand(page.all { it.msgId in 1..9007199254740991L } && page.zipWithNext().all { (a,b) -> a.msgId<b.msgId },VaultError.INVALID)
        return page
    }
    fun fetchTextPage(limit:Int=25,after:Long=0):List<IncomingEnvelope> {
        demand(limit in 1..MAX_PAGE && after in 0..9007199254740991L,VaultError.INVALID)
        val me=state.transaction { val source=requireSource();textAckQueue(source.device,source.epoch);source }
        val page=transport.fetch(me.device,me.epoch,after,limit)
        state.transaction { requireSource(me);textAckQueue(me.device,me.epoch) }
        demand(page.size<=limit,VaultError.INVALID)
        demand(page.all { it.msgId in (after+1)..9007199254740991L } &&
            page.zipWithNext().all { (a,b) -> a.msgId<b.msgId },VaultError.INVALID)
        return page
    }
    /** Full signature+AEAD verification on first receipt. Retries use the previously authenticated bytes
     * and receipt, not a fresh lookup (which becomes unavailable after an on-time ACK).
     */
    @Synchronized fun receive(raw:IncomingEnvelope):Received {
        if(raw.purpose!=null) throw DmProtocolException("not_chat")
        val bytes=raw.envelopeText.toByteArray(Charsets.UTF_8)
        demand(bytes.size in 1..DeviceIdentity.MAX_ENVELOPE_BYTES,VaultError.INVALID)
        // Routing-only parse, never proof of origin or authorization. First acceptance verifies the signature below.
        val hint=DeviceIdentity.parseEnvelope(bytes)
        demand(hint.server==scope.server && hint.toAccount==scope.account,VaultError.WRONG_SCOPE)
        val key=receiptKey(hint)
        val me=state.transaction { self() }
        demand(hint.toDevice==me.device,VaultError.WRONG_SCOPE)
        val stored=state.transaction {
            demand(textAcceptance(key)==null && controlAcceptance(key)==null,VaultError.UNAVAILABLE)
            val saved=acceptedPacket(key)
            if(saved==null) demand(receipt(key)==null,VaultError.CORRUPT) else try {
                demand(!saved.canonicalText,VaultError.UNAVAILABLE)
            } finally { saved.envelope.fill(0) }
            saved!=null
        }
        // S23 2026-11-20: a lookup per message hit the server's 120 a minute at the 121st message of a burst and stopped
        // the whole intake. The sender's device identity is the same for all its envelopes: the one read for an earlier
        // message serves for a minute, still fully checked (list, certificate, this envelope's signature); a mismatch reads it
        // anew once.
        val cachedIdentity=if(stored)null else knownSender(hint,raw.msgId)
        var identity=if(stored)null else cachedIdentity ?: senderOf(hint,me.device,me.epoch,raw.msgId)
        var exposed:ByteArray?=null
        try {
            fun accept()=state.transaction {
                val current=self();demand(current==me,VaultError.STALE)
                acceptedPacket(key)?.let { prior ->
                    try {
                        demand(!prior.canonicalText && controlAcceptance(key)==null,VaultError.UNAVAILABLE)
                        demand(prior.envelope.contentEquals(bytes) && prior.signature==raw.sig && prior.msgId==raw.msgId && prior.receivingEpoch==me.epoch,VaultError.CONFLICT)
                        val committed=receipt(key) ?: throw VaultException(VaultError.CORRUPT)
                        demand(committed.digestHex==DeviceIdentity.sha256Hex(bytes) && peerProtocolFloor(hint.fromAccount)==2,VaultError.CORRUPT)
                        return@transaction Received(key,true,null)
                    } finally { prior.envelope.fill(0) }
                }
                val trusted=identity ?: throw VaultException(VaultError.CORRUPT)
                val v=DmV2Incoming.verifyWithIdentityIn(this,raw,trusted,registry,scope.server,scope.account,me.device,now())
                val plain=engine.decryptIn(this,v.sender.account,sessionDevice(v.sender),v.sender.olmCurve25519!!,v.envelope.type,DeviceIdentity.decodeKey(v.envelope.ciphertext))
                try {
                    if(GroupV2Wire.controlType(plain)!="msg") throw DmProtocolException("not_chat")
                    val at=now()
                    appendIncoming(HistoryMessage("dm:${v.sender.account}",logicalId(v.envelope),0,raw.ts,plain,v.envelope.bytes))
                    putReceipt(key,DurableReceipt(DeviceIdentity.sha256Hex(v.envelope.bytes),"stored",at))
                    putAcceptedPacket(key,AcceptedDmPacket(v.envelope.bytes,raw.sig,raw.msgId,me.epoch,at))
                    rememberV2(v.sender.account)
                    exposed=plain.copyOf();Received(key,false,exposed)
                } finally { plain.fill(0) }
            }
            val result=try { accept() } catch(e:DeviceIdentityException) {
                if(cachedIdentity==null || identity!==cachedIdentity)throw e
                forgetSender(hint);identity=senderOf(hint,me.device,me.epoch,raw.msgId);accept()
            }
            return result
        } catch(e:Throwable) { exposed?.fill(0);throw e }
        finally { bytes.fill(0) }
    }
    /** Sender identities read for this account's device (memory only): "account/device/epoch" to the identity and when. */
    private val senders=java.util.concurrent.ConcurrentHashMap<String,Pair<RawSenderIdentity,Long>>()
    private fun senderKey(hint:DmEnvelope)=hint.fromAccount+"/"+hint.fromDevice+"/"+hint.fromEpoch
    /** The identity read for an earlier envelope of the same sender device within a minute, named for [msgId]; else null. */
    private fun knownSender(hint:DmEnvelope,msgId:Long):RawSenderIdentity? {
        val (id,at)=senders[senderKey(hint)] ?: return null
        // Ten minutes, not one; every
        // envelope is still checked in full against it, and a mismatch reads it again.
        if(android.os.SystemClock.elapsedRealtime()-at>=600_000L) { senders.remove(senderKey(hint));return null }
        return RawSenderIdentity(msgId,id.account,id.device,id.epoch,id.listText,id.listSig,id.certText,id.certSig)
    }
    private fun forgetSender(hint:DmEnvelope) { senders.remove(senderKey(hint));acceptedSenders.remove(senderKey(hint)) }
    /** Per sender device: the digest of the identity bytes (list and certificate with their signatures) a committed receive
     * accepted - the same bytes again are not checked again (DmV2Incoming.pinnedSenderIn). Memory only. */
    private val acceptedSenders=java.util.concurrent.ConcurrentHashMap<String,String>()
    private fun identityMark(id:RawSenderIdentity)=DeviceIdentity.sha256Hex(
        listOf(id.account,id.device,id.epoch.toString(),id.listText,id.listSig,id.certText,id.certSig).joinToString("") { "${it.length}:$it;" }.toByteArray(Charsets.UTF_8))
    /** The server's identity for [msgId]; kept for the sender device the envelope names when it is that device. */
    private fun senderOf(hint:DmEnvelope,device:String,epoch:Long,msgId:Long):RawSenderIdentity {
        val got=transport.senderIdentity(device,epoch,msgId)
        if(got.account==hint.fromAccount && got.device==hint.fromDevice && got.epoch==hint.fromEpoch) {
            if(senders.size>500)senders.clear()
            senders[senderKey(hint)]=got to android.os.SystemClock.elapsedRealtime()
        }
        return got
    }
    /** Regenerate the same ACK from a committed receipt, including after a restart or lost server reply. */
    @Synchronized fun acknowledge(receiptKey:String):Long {
        val signed=state.transaction {
            demand(textAcceptance(receiptKey)==null && controlAcceptance(receiptKey)==null,VaultError.UNAVAILABLE)
            val prior=acceptedPacket(receiptKey) ?: throw DmProtocolException("no_saved_message")
            try {
                demand(!prior.canonicalText,VaultError.UNAVAILABLE)
                val env=DeviceIdentity.parseEnvelope(prior.envelope);val me=self()
                demand(env.server==scope.server && env.toAccount==scope.account && env.toDevice==me.device && prior.receivingEpoch==me.epoch,VaultError.WRONG_SCOPE)
                demand(this@NativeDmMessageFlow.receiptKey(env)==receiptKey,VaultError.WRONG_SCOPE)
                val committed=receipt(receiptKey) ?: throw VaultException(VaultError.CORRUPT)
                demand(committed.kind=="stored" && committed.digestHex==DeviceIdentity.sha256Hex(prior.envelope) && committed.at==prior.at,VaultError.CORRUPT)
                val ack=DeviceIdentityBuilder.storageAck(scope.server,scope.account,me.device,me.epoch,env.fromAccount,env.fromDevice,
                    env.envelopeId,logicalId(env),0,committed.digestHex,"stored",DeviceIdentityBuilder.time(committed.at))
                Triple(me,String(ack,Charsets.UTF_8),sign(DmV2Wire.STORAGE_ACK_DOMAIN,ack,me)) to prior.msgId
            } finally { prior.envelope.fill(0) }
        }
        state.transaction { self() }
        val got=transport.ack(signed.first.first.device,signed.first.first.epoch,signed.first.second,signed.first.third)
        demand(got==signed.second,VaultError.CONFLICT)
        return got
    }
}
