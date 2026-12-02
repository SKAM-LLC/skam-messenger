package com.skammessenger.history

import org.json.JSONObject
import com.skammessenger.ratchet.*
import java.nio.ByteBuffer

/** One immutable network choice; stages never authorize gifts or delivery by themselves. */
internal data class NativeContactPermissionWork(val choice:DmContactPermissionChoice,val stage:String,val result:DmContactPermission?)
internal object NativeContactPermissionCodec {
    const val BYTES=1024
    fun response(row:DmContactPermission):JSONObject=JSONObject().put("t","contact_permission_v2")
        .put("peer",row.peer).put("ownerLifecycle",row.ownerLifecycle).put("peerLifecycle",row.peerLifecycle)
        .put("revision",row.revision).put("allowed",row.allowed).put("requestId",row.requestId?:JSONObject.NULL).put("outcome",row.outcome)
    fun snapshot(owner:String,peer:String,row:DmContactPermission,error:VaultError=VaultError.INVALID) {
        try { DmContactPermissionWire.reply(owner,peer,response(row)) } catch(_:DmV2TransportFailure){throw VaultException(error)}
    }
    fun validate(owner:String,work:NativeContactPermissionWork,error:VaultError=VaultError.INVALID){
        try {
            DmContactPermissionWire.choiceRequest(owner,work.choice)
            when(work.stage){
                "PENDING"->demand(work.result==null,error)
                "APPLIED"->{val r=work.result?:throw VaultException(error);demand(r.outcome in listOf("applied","replayed"),error)
                    DmContactPermissionWire.reply(owner,work.choice.peer,response(r),work.choice)}
                "CONFLICT"->{val r=work.result?:throw VaultException(error);demand(r.outcome=="conflict",error)
                    DmContactPermissionWire.reply(owner,work.choice.peer,response(r),work.choice)}
                else->throw VaultException(error)
            }
        }catch(_:DmV2TransportFailure){throw VaultException(error)}
    }
    /** Phase-independent payload length; no names, codes, roots or keys. */
    fun encode(owner:String,work:NativeContactPermissionWork):ByteArray {
        validate(owner,work)
        val raw=VaultFormat.pack {
            int(1);val c=work.choice;text(c.peer);text(c.ownerLifecycle);text(c.peerLifecycle)
            long(c.expectedRevision);int(if(c.allowed)1 else 0);text(c.requestId)
            int(when(work.stage){"PENDING"->1;"APPLIED"->2;else->3})
            val r=work.result;int(if(r==null)0 else 1)
            if(r!=null){text(r.peer);text(r.ownerLifecycle);text(r.peerLifecycle);long(r.revision)
                int(if(r.allowed)1 else 0);text(r.requestId?:"");text(r.outcome)}
        }
        return try { demand(raw.size in 1..BYTES-4,VaultError.INVALID)
            ByteBuffer.allocate(BYTES).putInt(raw.size).put(raw).array() } finally { raw.fill(0) }
    }
    fun decode(owner:String,raw:ByteArray):NativeContactPermissionWork {
        demand(raw.size==BYTES);val length=ByteBuffer.wrap(raw).int;demand(length in 1..BYTES-4)
        demand((4+length until BYTES).all { raw[it]==0.toByte() })
        val body=raw.copyOfRange(4,4+length)
        return try {
            val d=VaultFormat.Decoder(body);demand(d.int()==1)
            val peer=d.text(43);val ownerLife=d.text(22);val peerLife=d.text(22);val expected=d.long()
            val allowed=d.int();demand(allowed in 0..1);val requestId=d.text(22)
            val stage=when(d.int()){1->"PENDING";2->"APPLIED";3->"CONFLICT";else->throw VaultException(VaultError.CORRUPT)}
            val hasResult=d.int();demand(hasResult in 0..1)
            val result=if(hasResult==0)null else {
                val p=d.text(43);val ol=d.text(22);val pl=d.text(22);val rev=d.long();val grant=d.int();demand(grant in 0..1)
                DmContactPermission(p,ol,pl,rev,grant==1,d.text(22).ifEmpty{null},d.text(8))
            }
            d.end();NativeContactPermissionWork(DmContactPermissionChoice(peer,ownerLife,peerLife,expected,allowed==1,requestId),stage,result)
                .also { validate(owner,it,VaultError.CORRUPT) }
        }finally{body.fill(0)}
    }
    fun sameResult(a:DmContactPermission,b:DmContactPermission):Boolean =
        a.copy(outcome="state")==b.copy(outcome="state") &&
            ((a.outcome in listOf("applied","replayed") && b.outcome in listOf("applied","replayed")) || a.outcome==b.outcome)
}