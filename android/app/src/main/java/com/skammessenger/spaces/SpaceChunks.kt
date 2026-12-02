package com.skammessenger.spaces

import java.security.MessageDigest

/** A signed space document sent to the members of its general channel's group over the group-control route, whose
 * server caps one control at 8192 base64 characters (about 6 KB of plaintext): so it travels in numbered parts of at most
 * [PART] bytes of UTF-8 (never cut inside a character), each naming the whole document's hash, and is assembled again only when every part is in and the
 * hash matches (then SpaceManifestWire.open checks the owner's signature). Pure. */
internal object SpaceChunks {
    /** UTF-8 bytes of document per part: JSON-escaped (at worst twice as long) with the control's fields it stays within
     * SpacePartWire.MAX_BYTES, and with the Olm overhead, base64-encoded, within the route's 8192 characters. */
    const val PART=2_500
    /** A document is at most SpaceManifestWire.MAX_PAYLOAD + its signature: at most this many parts. */
    const val MAX_PARTS=30
    private val HASH=Regex("^[0-9a-f]{64}$")

    data class Part(val space:String,val revision:Long,val hash:String,val index:Int,val count:Int,val text:String)
    class Invalid(val reason:String):Exception(reason)

    fun sha256(s:String)=MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    /** [document] (the signed payload and signature, as one text) in parts. */
    fun split(space:String,revision:Long,document:String):List<Part> {
        if(document.isEmpty())throw Invalid("empty")
        val pieces=ArrayList<String>();val b=StringBuilder();var bytes=0
        var i=0
        while(i<document.length) {
            val cp=document.codePointAt(i);val n=Character.charCount(cp)
            val size=when { cp<0x80 -> 1;cp<0x800 -> 2;cp<0x10000 -> 3;else -> 4 }
            if(bytes+size>PART) { pieces.add(b.toString());b.setLength(0);bytes=0 }
            b.appendCodePoint(cp);bytes+=size;i+=n
        }
        if(b.isNotEmpty())pieces.add(b.toString())
        if(pieces.size>MAX_PARTS)throw Invalid("too big")
        val hash=sha256(document)
        return pieces.mapIndexed { i,p -> Part(space,revision,hash,i,pieces.size,p) }
    }

    /** The parts of one document as they arrive (any order, repeats harmless); [complete] once all are in and the whole
     * matches its hash. A part that disagrees with the first one seen (another count, revision or space for the same
     * hash) is refused. */
    class Assembly(first:Part) {
        val space=first.space;val revision=first.revision;val hash=first.hash;val count=first.count
        private val parts=arrayOfNulls<String>(count)
        init { check(first);add(first) }
        private fun check(p:Part) {
            if(!HASH.matches(p.hash) || p.count !in 1..MAX_PARTS || p.index !in 0 until p.count || p.text.isEmpty() || p.text.toByteArray(Charsets.UTF_8).size>PART)throw Invalid("part")
        }
        fun add(p:Part) {
            check(p)
            if(p.hash!=hash || p.count!=count || p.revision!=revision || p.space!=space)throw Invalid("other document")
            val had=parts[p.index]
            if(had!=null && had!=p.text)throw Invalid("part differs")
            parts[p.index]=p.text
        }
        val missing get()=parts.indices.filter { parts[it]==null }
        /** The whole document, or null while parts are missing; [Invalid] when assembled it is not what the hash says. */
        fun complete():String? {
            if(parts.any { it==null })return null
            val whole=parts.joinToString("") { it!! }
            if(sha256(whole)!=hash)throw Invalid("hash")
            return whole
        }
    }
}
