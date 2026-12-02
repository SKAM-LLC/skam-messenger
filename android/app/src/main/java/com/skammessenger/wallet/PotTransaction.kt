package com.skammessenger.wallet

import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger

/** Bounded, closed protobuf subset of protocol.Transaction.raw; never trusts node JSON. */
internal object PotWire {
    sealed class Value
    data class Bytes(val value:ByteArray):Value()
    data class Number(val value:Long):Value()
    fun encode(vararg fields:Pair<Int,Value>):ByteArray {
        val stream=ByteArrayOutputStream();val out=CodedOutputStream.newInstance(stream)
        for((n,v) in fields)when(v){is Bytes->out.writeByteArray(n,v.value);is Number->{require(v.value>=0);if(v.value!=0L)out.writeUInt64(n,v.value)}}
        out.flush();return stream.toByteArray()
    }
    fun parse(bytes:ByteArray,allowed:Set<Int>,repeated:Set<Int> = emptySet()):Map<Int,List<Value>> {
        require(bytes.size in 1..8192);val input=CodedInputStream.newInstance(bytes);input.setSizeLimit(8192)
        val fields=linkedMapOf<Int,MutableList<Value>>()
        while(!input.isAtEnd){val tag=input.readTag();val id=tag ushr 3;require(id in allowed)
            val list=fields.getOrPut(id){mutableListOf()};require(id in repeated||list.isEmpty()) {"Duplicate protobuf field"}
            require(list.size<8)
            list+=when(tag and 7){0->Number(input.readUInt64().also{require(it>=0)});2->Bytes(input.readByteArray().also{require(it.size<=4096)});else->error("Unsupported protobuf field")}
        };return fields
    }
    fun Map<Int,List<Value>>.bytes(id:Int)=((get(id)?.singleOrNull()) as? Bytes)?.value?:error("Missing bytes $id")
    fun Map<Int,List<Value>>.number(id:Int,default:Long=0)=if(containsKey(id))((getValue(id).singleOrNull()) as? Number)?.value?:error("Invalid number $id")else default
}
internal data class PotTransfer(val from:String,val to:String,val token:String,val amount:BigInteger,val timestamp:Long,val expiration:Long,val feeLimit:Long,val referenceBytes:String,val referenceHash:String)
internal object PotTransaction {
    private fun b(hex:String)=PotWire.Bytes(hex.hexBytes())
    private fun n(v:Long)=PotWire.Number(v)
    private fun str(s:String)=PotWire.Bytes(s.toByteArray(Charsets.US_ASCII))
    fun contract(type:Int,name:String,body:ByteArray,permission:Int)=PotWire.encode(1 to n(type.toLong()),2 to PotWire.Bytes(PotWire.encode(1 to str("type.googleapis.com/protocol.$name"),2 to PotWire.Bytes(body))),5 to n(permission.toLong()))
    fun raw(contract:ByteArray,height:Long,blockId:String,time:Long,fee:Long,life:Long=PotPolicy.LIFETIME):ByteArray {
        require(height>0&&blockId.matches(Regex("[0-9a-f]{64}"))&&time>0&&fee in 0..PotPolicy.MAX_FEE&&life in 60_000..PotPolicy.LIFETIME)
        require(blockId.take(16).toLong(16)==height)
        return PotWire.encode(1 to b(height.toString(16).padStart(16,'0').takeLast(4)),4 to b(blockId.substring(16,32)),8 to n(time+life),11 to PotWire.Bytes(contract),14 to n(time),18 to n(fee))
    }
    fun transferBody(from:String,to:String,token:String,amount:BigInteger):ByteArray {
        PotPolicy.tronHex(from);PotPolicy.tronHex(to);PotPolicy.tronHex(token);require(amount.signum()>0&&amount.bitLength()<=256)
        val data="a9059cbb"+to.drop(2).padStart(64,'0')+amount.toString(16).padStart(64,'0')
        return PotWire.encode(1 to b(from),2 to b(token),4 to b(data))
    }
    fun permissionUpdate(from:String,members:List<String>,threshold:Int):ByteArray {
        PotPolicy.tronHex(from);PotPolicy.threshold(members.size,threshold);require(members.distinct().size==members.size&&from !in members);members.forEach(PotPolicy::tronHex)
        fun permission(type:Int,id:Int,name:String,operations:String):ByteArray {
            val fields=mutableListOf(1 to n(type.toLong()),2 to n(id.toLong()),3 to str(name),4 to n(threshold.toLong()))
            if(operations.isNotEmpty())fields+=6 to b(operations)
            members.sorted().forEach{fields+=7 to PotWire.Bytes(PotWire.encode(1 to b(it),2 to n(1)))}
            return PotWire.encode(*fields.toTypedArray())
        }
        return PotWire.encode(1 to b(from),2 to PotWire.Bytes(permission(0,0,"owner","")),4 to PotWire.Bytes(permission(2,2,"pot",PotPolicy.OPERATIONS)))
    }
    fun parse(raw:ByteArray,permission:Int=2):PotTransfer = with(PotWire) {
        val r=parse(raw,setOf(1,4,8,11,14,18));val c=parse(r.bytes(11),setOf(1,2,5))
        require(permission in setOf(0,2)&&c.number(1)==31L&&c.number(5)==permission.toLong()) {"Only active-permission TRC20 transfers are accepted"}
        val a=parse(c.bytes(2),setOf(1,2));require(String(a.bytes(1),Charsets.US_ASCII)=="type.googleapis.com/protocol.TriggerSmartContract")
        val call=parse(a.bytes(2),setOf(1,2,4)) // Reject call_value, TRC10 value, token_id and all unknown fields.
        val from=PotPolicy.tronHex(PotPolicy.hex(call.bytes(1)));val token=PotPolicy.tronHex(PotPolicy.hex(call.bytes(2)))
        val data=PotPolicy.hex(call.bytes(4));require(data.length==136&&data.startsWith("a9059cbb")&&data.substring(8,32)=="0".repeat(24)) {"Only transfer(address,uint256) is accepted"}
        val to=PotPolicy.tronHex("41"+data.substring(32,72));val amount=BigInteger(data.substring(72),16);require(amount.signum()>0)
        require(r.bytes(1).size==2&&r.bytes(4).size==8)
        val timestamp=r.number(14);val expiration=r.number(8);val fee=r.number(18)
        require(timestamp>0&&expiration>timestamp&&expiration-timestamp<=PotPolicy.LIFETIME&&fee in 1..PotPolicy.MAX_FEE)
        // There must be exactly one canonical serialization, including no explicit zero fields.
        val rebuilt=PotWire.encode(1 to PotWire.Bytes(r.bytes(1)),4 to PotWire.Bytes(r.bytes(4)),8 to PotWire.Number(expiration),11 to PotWire.Bytes(contract(31,"TriggerSmartContract",transferBody(from,to,token,amount),permission)),14 to PotWire.Number(timestamp),18 to PotWire.Number(fee))
        require(rebuilt.contentEquals(raw)) {"Non-canonical transaction"}
        PotTransfer(from,to,token,amount,timestamp,expiration,fee,PotPolicy.hex(r.bytes(1)),PotPolicy.hex(r.bytes(4)))
    }
    fun validate(raw:ByteArray,hash:String,from:String,to:String,amount:BigInteger,token:String,headTime:Long,permission:Int=2):PotTransfer {
        require(raw.size<=8192&&PotPolicy.hex(PotPolicy.hash(raw))==hash) {"Transaction hash mismatch"}
        return parse(raw,permission).also { tx ->
            require(tx.from==from&&tx.to==to&&tx.amount==amount&&tx.token==token) {"Transaction differs from the proposal"}
            require(tx.timestamp<=headTime+60_000&&tx.expiration>headTime+30_000&&tx.expiration<=headTime+PotPolicy.LIFETIME) {"Transaction expired or not yet valid"}
        }
    }
}
