package com.skammessenger.wallet

import java.math.BigInteger
import java.security.MessageDigest
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** Nile-only shared pot policy. No Android, networking or signing in this file. */
internal object PotPolicy {
    const val NETWORK = "tron-usdt-nile"
    const val GENESIS = "0000000000000000d698d4192c56cb6be724a558448e2684802de4d6cd8690dc"
    const val RPC = "https://nile.trongrid.io"
    const val TOKEN = "TXYZopYRdj2D9XRtbG411XZZ3kM5VkAeBf"
    const val TOKEN_CODE = "1c32379f645df32d2a8e45de37319983d01d47185588337985aeefb4672a91f2"
    const val OPERATIONS = "0200008000000000000000000000000000000000000000000000000000000000"
    const val MAX_FEE = 500_000_000L
    const val LIFETIME = 6 * 60 * 60 * 1000L
    const val EVENT_DOMAIN = "SKAM-pot-event-v1:"
    fun hash(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes)
    fun hex(bytes:ByteArray)=bytes.joinToString(""){"%02x".format(it)}
    fun boundedJson(text:String){
        require(text.toByteArray(Charsets.UTF_8).size in 1..12_000)
        var depth=0;var quoted=false;var escaped=false
        for(c in text){
            if(quoted){if(escaped)escaped=false else if(c=='\\')escaped=true else if(c=='"')quoted=false}
            else when(c){'"'->quoted=true;'[','{'->{depth++;require(depth<=12)};']','}'->{depth--;require(depth>=0)}}
        };require(depth==0&&!quoted)
    }
    fun member(key:String) { require(key.matches(Regex("[A-Za-z0-9_-]{43}"))) { "Invalid account key" } }
    fun threshold(count:Int,m:Int) { require(count in 3..5 && m in 2 until count) { "A pot requires 3–5 members and 2…n−1 signatures" } }
    fun tronHex(s:String):String { require(s.matches(Regex("41[0-9a-f]{40}"))&&s.drop(2).any{it!='0'}) {"Invalid Tron address"};return s }
    fun amount(s:String):BigInteger {
        require(s.matches(Regex("(?:0|[1-9][0-9]{0,11})(?:\\.[0-9]{1,6})?"))) {"Use a positive amount with at most 6 decimals"}
        val parts=s.split('.');val n=BigInteger(parts[0])*BigInteger.valueOf(1_000_000)+BigInteger(parts.getOrElse(1){""}.padEnd(6,'0'))
        require(n.signum()>0);return n
    }
    fun path(config:String,role:Int=0):String {
        require(config.matches(Regex("[0-9a-f]{64}"))&&role in 0..1)
        return "m/44'/195'/2147483000'/"+config.chunked(8).joinToString("/"){(it.toLong(16) and 0x7fffffff).toString()+"'"}+"/$role'/0'"
    }
}
/** [version] 1: a pot of a v1 group; 2: of a v2 group (2026-10-08). Group ids of the two are separate spaces; the version is
 * part of the hash, so a pot of one never counts as a pot of the other. */
internal data class PotConfig(val id:String,val groupId:Long,val name:String,val creator:String,val members:List<String>,val threshold:Int,val version:Int=1) {
    init {
        require(version in 1..2&&id.matches(Regex("[A-Za-z0-9_-]{22}"))&&groupId in 1..9_007_199_254_740_991L)
        require(name.isNotBlank()&&name.codePointCount(0,name.length)<=32&&!name.any{it<' '})
        PotPolicy.threshold(members.size,threshold);members.forEach(PotPolicy::member)
        require(members==members.sorted()&&members.distinct().size==members.size&&creator in members)
    }
    val hash:String get(){
        val bytes=ByteArrayOutputStream();DataOutputStream(bytes).use { out ->
            listOf("SKAM-pot-config-v$version",PotPolicy.NETWORK,id,groupId.toString(),name,creator,threshold.toString()).plus(members).forEach { v ->
                val b=v.toByteArray(Charsets.UTF_8);out.writeInt(b.size);out.write(b)
            }
        };return PotPolicy.hex(PotPolicy.hash(bytes.toByteArray()))
    }
}
internal data class PotPermission(val type:Int,val id:Int,val threshold:Int,val keys:List<Pair<String,Long>>,val operations:String="",val parent:Int=0)
internal object PotPermissions {
    fun validate(expected:Set<String>,threshold:Int,owner:PotPermission,active:List<PotPermission>,witness:Boolean=false) {
        PotPolicy.threshold(expected.size,threshold);expected.forEach(PotPolicy::tronHex)
        require(!witness&&active.size==1) {"Unexpected permission sets"}
        fun check(p:PotPermission,type:Int,id:Int){
            require(p.type==type&&p.id==id&&p.parent==0&&p.threshold==threshold) {"Permission type, ID, parent or threshold differs from the agreed pot"}
            require(p.keys.size==expected.size&&p.keys.map{it.first}.toSet()==expected&&p.keys.all{it.second==1L}) {"Wrong signers or weights"}
        }
        check(owner,0,0);check(active.single(),2,2)
        require(owner.operations.isEmpty()&&active.single().operations==PotPolicy.OPERATIONS) {"Unexpected operation permissions"}
    }
}
