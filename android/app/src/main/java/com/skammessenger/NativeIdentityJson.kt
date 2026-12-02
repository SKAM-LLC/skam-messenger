package com.skammessenger

/** Secrets review 2026-10-20 (point 50, finding 2): the identity's JSON inside the password-sealed box - exactly the bytes
 * JSONObject/JSON.stringify give, {"pubkey":"…","privkey":"…"} in base64url without padding - built and read in byte
 * arrays the caller wipes, so the secret key never sits in a String (or a growing StringBuilder) that cannot be wiped. */
internal object NativeIdentityJson {
    private const val ALPHABET="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val HEAD="{\"pubkey\":\"".toByteArray(Charsets.US_ASCII)
    private val MID="\",\"privkey\":\"".toByteArray(Charsets.US_ASCII)
    private val TAIL="\"}".toByteArray(Charsets.US_ASCII)

    /** The JSON of [pk] and [sk] (the caller wipes it). */
    fun bytes(pk:ByteArray,sk:ByteArray):ByteArray {
        val p=b64(pk);val k=b64(sk)
        try {
            val out=ByteArray(HEAD.size+p.size+MID.size+k.size+TAIL.size);var at=0
            for(part in arrayOf(HEAD,p,MID,k,TAIL)) { System.arraycopy(part,0,out,at,part.size);at+=part.size }
            return out
        } finally { p.fill(0);k.fill(0) }
    }
    /** The two keys of a JSON in exactly that shape, decoded in place (the caller wipes them); null for any other shape. */
    fun keys(plain:ByteArray):Pair<ByteArray,ByteArray>? {
        if(plain.size<HEAD.size+MID.size+TAIL.size+2)return null
        for(j in HEAD.indices) if(plain[j]!=HEAD[j])return null
        for(j in TAIL.indices) if(plain[plain.size-TAIL.size+j]!=TAIL[j])return null
        var m=-1
        var at=HEAD.size
        while(at<=plain.size-TAIL.size-MID.size) { if(MID.indices.all { plain[at+it]==MID[it] }) { m=at;break };at++ }
        if(m<0)return null
        val pk=unb64(plain,HEAD.size,m) ?: return null
        val sk=unb64(plain,m+MID.size,plain.size-TAIL.size)
        if(sk==null) { pk.fill(0);return null }
        return pk to sk
    }
    /** base64url without padding into a byte array. */
    fun b64(data:ByteArray):ByteArray {
        val out=ByteArray((data.size*4+2)/3);var o=0;var i=0
        fun put(v:Int) { out[o++]=ALPHABET[v and 63].code.toByte() }
        while(i+2<data.size) {
            val n=((data[i].toInt() and 0xFF) shl 16) or ((data[i+1].toInt() and 0xFF) shl 8) or (data[i+2].toInt() and 0xFF)
            put(n ushr 18);put(n ushr 12);put(n ushr 6);put(n);i+=3
        }
        when(data.size-i) {
            1 -> { val n=(data[i].toInt() and 0xFF) shl 16;put(n ushr 18);put(n ushr 12) }
            2 -> { val n=((data[i].toInt() and 0xFF) shl 16) or ((data[i+1].toInt() and 0xFF) shl 8);put(n ushr 18);put(n ushr 12);put(n ushr 6) }
        }
        return if(o==out.size)out else out.copyOf(o).also { out.fill(0) }
    }
    /** base64url (no padding) of plain[from, to) decoded; null on any other character or length. */
    private fun unb64(plain:ByteArray,from:Int,to:Int):ByteArray? {
        val n=to-from
        if(n<=0 || n%4==1)return null
        val out=ByteArray(n*6/8);var acc=0;var bits=0;var o=0
        for(i in from until to) {
            val c=plain[i].toInt() and 0xFF
            val v=when(c) { in 65..90 -> c-65;in 97..122 -> c-71;in 48..57 -> c+4;45 -> 62;95 -> 63;else -> { out.fill(0);return null } }
            acc=(acc shl 6) or v;bits+=6
            if(bits>=8) { bits-=8;out[o++]=((acc shr bits) and 0xFF).toByte() }
            acc=acc and ((1 shl bits)-1)
        }
        return out
    }
}
