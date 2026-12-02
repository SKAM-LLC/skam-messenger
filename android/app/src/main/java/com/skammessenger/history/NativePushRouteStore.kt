package com.skammessenger.history

import android.os.Looper
import org.json.JSONObject
import com.skammessenger.NativePushHintV2
import com.skammessenger.NativePushRouteScope
import com.skammessenger.NativePushMetaV2
import com.skammessenger.ratchet.*
import java.nio.ByteBuffer
import java.security.SecureRandom

/** Contains notification custody, not message/wallet keys. Native-only; no JS projection or logging. */
internal data class NativePushRouteWork(val choice:NativePushRouteChoice,val base:NativePushRouteState,
    val stage:String,val result:NativePushRouteState?) {
    override fun toString()="NativePushRouteWork(redacted)"
}
internal object NativePushRouteCodec {
    const val BYTES=8192
    private fun objectState(r:NativePushRouteState)=JSONObject().put("t","native_push_v2").put("protocol",2)
        .put("device",r.device).put("epoch",r.epoch).put("revision",r.revision)
        .put("route",r.route?:JSONObject.NULL).put("requestId",r.requestId?:JSONObject.NULL)
        .also { if(r.outcome!=null)it.put("outcome",r.outcome) }
    fun snapshot(owner:String,r:NativePushRouteState,error:VaultError=VaultError.INVALID) {
        try { NativePushRouteWire.reply(owner,r.device,r.epoch,objectState(r)) }
        catch(_:DmV2TransportFailure){throw VaultException(error)}
    }
    fun validate(owner:String,w:NativePushRouteWork,error:VaultError=VaultError.INVALID) {
        try {
            val c=w.choice
            NativePushRouteWire.choiceRequest(owner,c);snapshot(owner,w.base,error)
            demand(w.base.device==c.device&&w.base.epoch==c.epoch&&w.base.revision==c.expectedRevision,error)
            if(w.base.revision>0)demand(w.base.route==c.route,error)
            when(w.stage) {
                "PENDING"->demand(w.result==null,error)
                "APPLIED","CONFLICT"->{
                    val r=w.result?:throw VaultException(error)
                    NativePushRouteWire.reply(owner,c.device,c.epoch,objectState(r),c)
                    demand(if(w.stage=="APPLIED")r.outcome in listOf("applied","receipt")else r.outcome=="conflict",error)
                }
                else->throw VaultException(error)
            }
        }catch(_:DmV2TransportFailure){throw VaultException(error)}
    }
    fun sameResult(a:NativePushRouteState,b:NativePushRouteState)=
        a.copy(outcome=null)==b.copy(outcome=null)&&
        ((a.outcome in listOf("applied","receipt")&&b.outcome in listOf("applied","receipt"))||a.outcome==b.outcome)
    fun encode(owner:String,w:NativePushRouteWork):ByteArray {
        validate(owner,w)
        val raw=VaultFormat.pack {
            fun state(r:NativePushRouteState){text(r.device);long(r.epoch);long(r.revision)
                text(r.route?:"");text(r.requestId?:"");text(r.outcome?:"")}
            int(1);val c=w.choice;text(c.device);long(c.epoch);long(c.expectedRevision);text(c.requestId)
            text(c.token);text(c.route);text(c.pushKey);state(w.base)
            int(when(w.stage){"PENDING"->1;"APPLIED"->2;else->3})
            int(if(w.result==null)0 else 1);w.result?.let { state(it) }
        }
        return try {demand(raw.size in 1..BYTES-4,VaultError.INVALID)
            ByteBuffer.allocate(BYTES).putInt(raw.size).put(raw).array()}
        finally {raw.fill(0)}
    }
    fun decode(owner:String,raw:ByteArray):NativePushRouteWork {
        demand(raw.size==BYTES);val size=ByteBuffer.wrap(raw).int;demand(size in 1..BYTES-4)
        demand((4+size until BYTES).all {raw[it]==0.toByte()})
        val body=raw.copyOfRange(4,4+size)
        return try {
            val d=VaultFormat.Decoder(body);demand(d.int()==1)
            fun state():NativePushRouteState=NativePushRouteState(d.text(22),d.long(),d.long(),
                d.text(43).ifEmpty{null},d.text(22).ifEmpty{null},d.text(8).ifEmpty{null})
            val c=NativePushRouteChoice(d.text(22),d.long(),d.long(),d.text(22),d.text(4096),d.text(43),d.text(43))
            val base=state();val stage=when(d.int()){1->"PENDING";2->"APPLIED";3->"CONFLICT";else->throw VaultException(VaultError.CORRUPT)}
            val has=d.int();demand(has in 0..1);val result=if(has==1)state()else null;d.end()
            NativePushRouteWork(c,base,stage,result).also {validate(owner,it,VaultError.CORRUPT)}
        }finally{body.fill(0)}
    }
}

/** One registration journal in the owning namespace. All work is committed before network.
 * Missing old device state, server disagreement and corrupt bytes never generate replacement keys.
 * This does NOT create a background-readable key, register a JS bridge, or enable push/ordinary v2.
 */
internal class NativePushRouteStore internal constructor(private val history:NativeHistoryStore,
    private val session:HistorySession,private val scope:HistoryAccount,private val namespace:HistoryNamespace,
    private val enrolledOnly:Boolean=false) {
    private val key=DmStateKey(DmStateFamily.PUSH_ROUTE)
    /** Read signed materials from THIS transaction, never a caller-supplied device id. */
    private fun requireDevice(records:DmStateRecords):Pair<String,Long> {
        val raw=records.get(DmStateKey(DmStateFamily.ENROLLMENT))?:throw VaultException(VaultError.UNAVAILABLE)
        val record=try{DmStateCodec.enrollment(raw,scope)}finally{raw.fill(0)}
        return try {
            demand(record.stage!=DeviceEnrollment.STAGE_REVOKED,VaultError.LOCKED)
            demand(record.stage==DeviceEnrollment.STAGE_KEYS_PUBLISHED,VaultError.UNAVAILABLE)
            val cert=DeviceIdentity.parseCertificate(record.certBytes)
            demand(cert.expires.isAfter(java.time.Instant.now()),VaultError.LOCKED)
            // Enrollment is a saved publication snapshot, not the newest learned device authority.
            // A newer pinned list / sticky burn must win even if that snapshot still says active.
            records.get(DmStateKey(DmStateFamily.BURN,listOf(scope.account,record.deviceId,record.epoch.toString())))?.let { burn ->
                try { demand(burn.contentEquals(byteArrayOf(1)),VaultError.CORRUPT);throw VaultException(VaultError.LOCKED) }
                finally { burn.fill(0) }
            }
            records.get(DmStateKey(DmStateFamily.LIST,listOf(scope.account)))?.let { signed ->
                try {
                    val (bytes,sig)=DmStateCodec.signed(signed,DeviceIdentity.MAX_LIST_BYTES)
                    try {
                        demand(DeviceIdentity.verify(DmV2Wire.DEVICE_LIST_DOMAIN,bytes,sig,scope.account),VaultError.CORRUPT)
                        val pinned=DeviceIdentity.parseDeviceList(bytes)
                        demand(pinned.server==scope.server && pinned.account==scope.account,VaultError.WRONG_SCOPE)
                        if(pinned.revision==record.listRevision)demand(bytes.contentEquals(record.listBytes),VaultError.CONFLICT)
                        if(pinned.revision>=record.listRevision) {
                            try { DeviceIdentity.authorizeDevice(cert,pinned) }
                            catch(_:DeviceIdentityException) { throw VaultException(VaultError.LOCKED) }
                        }
                    } finally { bytes.fill(0) }
                } finally { signed.fill(0) }
            }
            record.deviceId to record.epoch
        }finally{record.deviceSigningSecret.fill(0)}
    }
    private fun bind(records:DmStateRecords,device:Pair<String,Long>) {
        read(records)?.let { demand(it.choice.device==device.first&&it.choice.epoch==device.second,VaultError.WRONG_SCOPE) }
    }
    private fun <T> transaction(block:(DmStateRecords)->T):T {
        check(Looper.myLooper()!=Looper.getMainLooper()){ "Push storage must run off UI" }
        return history.dmTransaction(session,scope,namespace) { records ->
            val device=if(enrolledOnly)requireDevice(records)else null
            device?.let { bind(records,it) }
            val result=block(records)
            device?.let {
                demand(requireDevice(records)==it,VaultError.WRONG_SCOPE)
                bind(records,it)
            }
            result
        }
    }
    fun device():Pair<String,Long> = transaction { requireDevice(it) }
    private fun read(records:DmStateRecords):NativePushRouteWork? {
        val raw=records.get(key)?:return null
        return try {NativePushRouteCodec.decode(scope.account,raw)}finally{raw.fill(0)}
    }
    private fun save(records:DmStateRecords,w:NativePushRouteWork) {
        val raw=NativePushRouteCodec.encode(scope.account,w)
        try{records.put(key,raw)}finally{raw.fill(0)}
    }
    private fun random(bytes:Int):String {
        val raw=ByteArray(bytes).also{SecureRandom().nextBytes(it)}
        return try{DmV2Wire.base64Url(raw)}finally{raw.fill(0)}
    }
    fun work():NativePushRouteWork?=transaction {read(it)}
    /** The route this device removed from the server: the next registration (if this account takes the phone's
     * notifications again) starts afresh, with a new route and key. */
    fun clear() = transaction { records -> records.delete(key) }
    private val asked=DmStateKey(DmStateFamily.PUSH_ASKED)
    /** Whether the person was asked on this phone about this account's notifications (the answer is the phone's
     * notification slot, NativePushSlot; this only stops asking again). */
    fun askedAboutNotifications():Boolean = transaction { records -> records.get(asked)?.let { it.fill(0);true } ?: false }
    fun markAskedAboutNotifications() = transaction { records -> records.put(asked,byteArrayOf(1)) }
    /** Metadata-only hint; never a signed message, ACK or instruction to select another slot.
     * Only the positively committed current route can decrypt; provisional/conflicted work cannot. */
    fun hint(box:String,now:Long):NativePushHintV2? = hints(listOf(box),now).single()
    /** One guarded FULL transaction for the bounded COMMON queue, not one fsync per ciphertext.
     * Only this slot's committed route is tried. Foreign/old/corrupt boxes stay unmatched;
     * no slot enumeration, key generation, network, history, names or ACK here. */
    fun hints(boxes:List<String>,now:Long):List<NativePushHintV2?> {
        demand(boxes.size<=com.skammessenger.NativePushHintQueue.LIMIT,VaultError.INVALID)
        return transaction { records ->
            val work=read(records)
            if(work==null || work.stage!="APPLIED")return@transaction boxes.map { null }
            val result=work.result?:throw VaultException(VaultError.CORRUPT)
            val expected=NativePushRouteScope(scope.server,scope.account,result.device,result.epoch,
                result.route?:throw VaultException(VaultError.CORRUPT),result.revision)
            val key=DeviceIdentity.decodeKey(work.choice.pushKey)
            try { boxes.map { NativePushMetaV2.open(key,it,expected,now) } }
            finally {key.fill(0)}
        }
    }

    /** Caller supplies the verified enrollment device and its current authoritative server state.
     * Unknown pending outcomes must finish first, even if Firebase changed the token meanwhile.
     */
    fun stage(snapshot:NativePushRouteState,token:String):NativePushRouteWork=transaction {records ->
        NativePushRouteCodec.snapshot(scope.account,snapshot)
        try {NativePushRouteWire.validateToken(token)}
        catch(_:DmV2TransportFailure){throw VaultException(VaultError.INVALID)}
        val old=read(records)
        if(old!=null) {
            val c=old.choice
            demand(c.device==snapshot.device&&c.epoch==snapshot.epoch,VaultError.WRONG_SCOPE)
            demand(old.stage!="CONFLICT",VaultError.CONFLICT)
            if(old.stage=="PENDING") {
                demand(token==c.token,VaultError.CONFLICT)
                val applied=NativePushRouteState(c.device,c.epoch,c.expectedRevision+1,c.route,c.requestId,null)
                demand(snapshot==old.base||snapshot==applied,VaultError.CONFLICT)
                return@transaction old
            }
            val current=old.result?:throw VaultException(VaultError.CORRUPT)
            demand(snapshot==current.copy(outcome=null),VaultError.CONFLICT)
            if(token==c.token)return@transaction old
        } else demand(snapshot.revision==0L,VaultError.CONFLICT)
        demand(snapshot.revision<9007199254740991L,VaultError.FULL)
        val c=NativePushRouteChoice(snapshot.device,snapshot.epoch,snapshot.revision,random(16),token,
            old?.choice?.route?:random(32),old?.choice?.pushKey?:random(32))
        val next=NativePushRouteWork(c,snapshot,"PENDING",null);save(records,next);next
    }
    /** Late, substituted or failed responses cannot replace the current key/choice. */
    fun commit(choice:NativePushRouteChoice,result:NativePushRouteState):NativePushRouteWork=transaction {records ->
        val old=read(records)?:throw VaultException(VaultError.CONFLICT)
        demand(old.choice==choice,VaultError.CONFLICT)
        val next=NativePushRouteWork(choice,old.base,if(result.outcome=="conflict")"CONFLICT"else"APPLIED",result)
        NativePushRouteCodec.validate(scope.account,next)
        if(old.stage!="PENDING") {
            demand(old.stage==next.stage&&old.result!=null&&NativePushRouteCodec.sameResult(old.result,result),VaultError.CONFLICT)
            return@transaction old
        }
        save(records,next);next
    }
}
