package com.skammessenger.history

import android.os.Looper

/** Display metadata is not verified identity, mutual contact status, permission or delivery proof. */
internal data class NativeContact(val peer:String,val name:String,val handle:String,val nickname:String,
    val added:Boolean,val revision:Long)
internal data class NativeContactPage(val contacts:List<NativeContact>,val nextRecordId:String?)
internal data class NativeContactPermissionView(val contact:NativeContact?,val work:NativeContactPermissionWork?)
internal data class NativeContactPermissionPage(val entries:List<NativeContactPermissionView>,val nextRecordId:String?)
internal data class NativeContactRows(val rows:List<Pair<String,ByteArray>>,val nextRecordId:String?)

internal object NativeContactCodec {
    const val SAFE=9007199254740991L
    // Checked without a regex, and the handle's pattern made once, not at each validation.
    private val key=IdShape.KEY_32
    private val handle=Regex("[a-z0-9_]{5,32}")
    fun peer(value:String,error:VaultError=VaultError.INVALID) { demand(key.matches(value),error) }
    private fun label(value:String,error:VaultError) {
        try { VaultFormat.textBound(value,160,true) } catch(_:VaultException) { throw VaultException(error) }
        demand(value.codePointCount(0,value.length)<=40 && value.none { it<' ' || it=='\u007f' },error)
    }
    fun validate(row:NativeContact,error:VaultError=VaultError.INVALID) {
        peer(row.peer,error);label(row.name,error);label(row.nickname,error)
        demand(row.handle.isEmpty() || handle.matches(row.handle),error)
        demand(row.revision in 1..SAFE,error)
    }
    fun encode(row:NativeContact):ByteArray {
        validate(row)
        return VaultFormat.pack { int(1);text(row.peer);text(row.name);text(row.handle);text(row.nickname)
            int(if(row.added)1 else 0);long(row.revision) }
    }
    fun decode(raw:ByteArray):NativeContact {
        val d=VaultFormat.Decoder(raw);demand(d.int()==1)
        val peer=d.text(43);val name=d.text(160);val handle=d.text(32);val nickname=d.text(160)
        val added=d.int();demand(added in 0..1)
        val row=NativeContact(peer,name,handle,nickname,added==1,d.long());d.end()
        validate(row,VaultError.CORRUPT);return row
    }
}

/** Native typed API. All reads/writes are guarded by the exact session/slot/server/namespace.
 * Explicit CAS revisions protect local edits/contact removal from stale network display replies.
 * No JS bridge, account switching, server permission changes, implicit migration or key export. */
internal class NativeContactStore internal constructor(private val history:NativeHistoryStore,
    private val session:HistorySession,private val scope:HistoryAccount,private val namespace:HistoryNamespace) {
    private fun <T> transaction(block:(DmStateRecords)->T):T {
        check(Looper.myLooper()!=Looper.getMainLooper()) { "Contact storage must run off UI" }
        return history.dmTransaction(session,scope,namespace,block)
    }
    private fun key(peer:String):DmStateKey {
        NativeContactCodec.peer(peer);demand(peer!=scope.account,VaultError.INVALID)
        return DmStateKey(DmStateFamily.CONTACT,listOf(peer))
    }
    private fun read(records:DmStateRecords,peer:String):NativeContact? {
        val raw=records.get(key(peer)) ?: return null
        return try { NativeContactCodec.decode(raw).also { demand(it.peer==peer,VaultError.WRONG_SCOPE) } }
        finally { raw.fill(0) }
    }
    fun get(peer:String):NativeContact?=transaction { read(it,peer) }
    fun page(afterRecordId:String?=null,limit:Int=50):NativeContactPage=transaction { records ->
        val page=records.contacts(afterRecordId,limit)
        try { NativeContactPage(page.rows.map { (peer,raw) ->
            key(peer);NativeContactCodec.decode(raw).also { demand(it.peer==peer,VaultError.WRONG_SCOPE) }
        },page.nextRecordId) } finally { page.rows.forEach { it.second.fill(0) } }
    }
    private fun update(peer:String,expectedRevision:Long,admissionChoice:Boolean=false,change:(NativeContact)->NativeContact):NativeContact=transaction { records ->
        demand(expectedRevision in 0..NativeContactCodec.SAFE,VaultError.INVALID)
        val k=key(peer);val old=read(records,peer)
        if(admissionChoice)demand(readPermission(records,peer)?.stage!="PENDING",VaultError.CONFLICT)
        demand((old?.revision ?: 0)==expectedRevision,VaultError.CONFLICT)
        val base=old ?: NativeContact(peer,"","","",false,0)
        val changed=change(base)
        if(old!=null && changed==old)return@transaction old
        demand(base.revision<NativeContactCodec.SAFE,VaultError.FULL)
        val next=changed.copy(revision=base.revision+1)
        val raw=NativeContactCodec.encode(next)
        try { records.put(k,raw,emptyList());next } finally { raw.fill(0) }
    }
    private fun permissionKey(peer:String):DmStateKey {
        key(peer);return DmStateKey(DmStateFamily.CONTACT_PERMISSION,listOf(peer))
    }
    private fun readPermission(records:DmStateRecords,peer:String):NativeContactPermissionWork? {
        val raw=records.get(permissionKey(peer))?:return null
        return try { NativeContactPermissionCodec.decode(scope.account,raw).also {
            demand(it.choice.peer==peer,VaultError.WRONG_SCOPE)
        }}finally{raw.fill(0)}
    }
    private fun savePermission(records:DmStateRecords,work:NativeContactPermissionWork){
        val raw=NativeContactPermissionCodec.encode(scope.account,work)
        try { records.put(permissionKey(work.choice.peer),raw) }finally{raw.fill(0)}
    }
    private fun saveContact(records:DmStateRecords,row:NativeContact){
        val raw=NativeContactCodec.encode(row)
        try{records.put(key(row.peer),raw,emptyList())}finally{raw.fill(0)}
        NativeChange.contactsChanged() // the contacts list reads again (a rolled-back write costs one read)
    }
    fun permissionWork(peer:String):NativeContactPermissionWork?=transaction { readPermission(it,peer) }
    /** Projection and work share one snapshot. No lifecycle or signed request crosses the bridge. */
    fun permissionView(peer:String,requestId:String?=null):NativeContactPermissionView=transaction { records ->
        val work=readPermission(records,peer)
        if(requestId!=null)demand(work?.choice?.requestId==requestId,VaultError.CONFLICT)
        val contact=read(records,peer)
        demand(work==null || contact!=null,VaultError.CORRUPT)
        NativeContactPermissionView(contact,work)
    }
    /** Walk the existing encrypted contact collection, including rows without work.
     * Filtering pending rows must not create empty non-terminal pages or an unbounded scan. */
    fun permissionPage(afterRecordId:String?=null,limit:Int=50):NativeContactPermissionPage=transaction { records ->
        val page=records.contacts(afterRecordId,limit)
        try { NativeContactPermissionPage(page.rows.map { (peer,raw) ->
            key(peer)
            val contact=NativeContactCodec.decode(raw).also { demand(it.peer==peer,VaultError.WRONG_SCOPE) }
            NativeContactPermissionView(contact,readPermission(records,peer))
        },page.nextRecordId) } finally { page.rows.forEach { it.second.fill(0) } }
    }
    /** No network here: persist the exact request before any caller can send it.
     * Resolve a pending unknown outcome before changing the choice. No silent rebase. */
    fun stagePermission(peer:String,expectedContactRevision:Long,snapshot:com.skammessenger.ratchet.DmContactPermission,
        added:Boolean):NativeContactPermissionWork=transaction { records ->
        key(peer);demand(expectedContactRevision in 0..NativeContactCodec.SAFE,VaultError.INVALID)
        NativeContactPermissionCodec.snapshot(scope.account,peer,snapshot)
        val local=read(records,peer)
        demand((local?.revision?:0)==expectedContactRevision,VaultError.CONFLICT)
        val old=readPermission(records,peer)
        if(old?.stage=="PENDING"){
            val c=old.choice
            demand(c.ownerLifecycle==snapshot.ownerLifecycle&&c.peerLifecycle==snapshot.peerLifecycle&&
                c.expectedRevision==snapshot.revision&&c.allowed==added,VaultError.CONFLICT)
            return@transaction old
        }
        old?.result?.let { previous ->
            if(previous.ownerLifecycle==snapshot.ownerLifecycle&&previous.peerLifecycle==snapshot.peerLifecycle){
                demand(snapshot.revision>=previous.revision,VaultError.STALE)
                if(snapshot.revision==previous.revision)demand(snapshot.allowed==previous.allowed&&snapshot.requestId==previous.requestId,VaultError.CONFLICT)
            }
        }
        demand(snapshot.revision<NativeContactCodec.SAFE,VaultError.FULL)
        val random=ByteArray(16).also{java.security.SecureRandom().nextBytes(it)}
        val id=try{android.util.Base64.encodeToString(random,android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)}finally{random.fill(0)}
        val choice=com.skammessenger.ratchet.DmContactPermissionChoice(peer,snapshot.ownerLifecycle,snapshot.peerLifecycle,snapshot.revision,added,id)
        val work=NativeContactPermissionWork(choice,"PENDING",null)
        // A collection row lets recovery discover this peer without a public slot index.
        // Admission remains false until the exact successful receipt is committed.
        if(local==null)saveContact(records,NativeContact(peer,"","","",false,1))
        savePermission(records,work);work
    }
    /** Receipt + latest local projection are one FULL transaction, checked again at COMMIT. */
    fun commitPermission(choice:com.skammessenger.ratchet.DmContactPermissionChoice,
        result:com.skammessenger.ratchet.DmContactPermission):NativeContactPermissionWork=transaction { records ->
        key(choice.peer)
        val next=NativeContactPermissionWork(choice,if(result.outcome=="conflict")"CONFLICT" else "APPLIED",result)
        NativeContactPermissionCodec.validate(scope.account,next)
        val current=readPermission(records,choice.peer)?:throw VaultException(VaultError.CONFLICT)
        demand(current.choice==choice,VaultError.CONFLICT)
        if(current.stage!="PENDING"){
            demand(current.stage==next.stage&&current.result!=null&&NativeContactPermissionCodec.sameResult(current.result,result),VaultError.CONFLICT)
            return@transaction current
        }
        if(next.stage=="APPLIED"){
            val local=read(records,choice.peer)?:throw VaultException(VaultError.CORRUPT)
            if(local.added!=choice.allowed){
                demand(local.revision<NativeContactCodec.SAFE,VaultError.FULL)
                saveContact(records,local.copy(added=choice.allowed,revision=local.revision+1))
            }
        }
        savePermission(records,next);next
    }
    /** Names from lookup do not overwrite nickname or admit a contact. */
    fun setDisplay(peer:String,expectedRevision:Long,name:String,handle:String):NativeContact =
        update(peer,expectedRevision) { it.copy(name=name,handle=handle) }
    fun setNickname(peer:String,expectedRevision:Long,nickname:String):NativeContact =
        update(peer,expectedRevision) { it.copy(nickname=nickname) }
    /** Explicit address-book choice only; does not claim mutual contact or grant server access. */
    fun setAdded(peer:String,expectedRevision:Long,added:Boolean):NativeContact =
        update(peer,expectedRevision,true) { it.copy(added=added) }
}
