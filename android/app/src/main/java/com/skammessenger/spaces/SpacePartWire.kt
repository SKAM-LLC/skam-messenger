package com.skammessenger.spaces

import org.json.JSONObject
import org.json.JSONTokener

/** One part of a space document as the plaintext of a group control (the group-control route: one per member device,
 * under that device's Olm session): `{"t":"space-part","v":1,"server","group","space","revision","hash","index","count",
 * "text"}`. Its sender is the envelope's verified device (the receiver requires the group's owner); a phone that does not
 * know "space-part" acknowledges it and goes on. Strict: exact keys, integers in range. */
internal object SpacePartWire {
    const val TYPE="space-part"
    /** The control's plaintext at most (a part's text plus its fields; the route's server cap is ~6 KB). */
    const val MAX_BYTES=5_600
    private val ORIGIN=Regex("^https://[A-Za-z0-9.-]+(:[0-9]{1,5})?$")
    private const val MAX_SAFE=9_007_199_254_740_991L

    data class Parsed(val server:String,val group:Long,val part:SpaceChunks.Part)

    fun build(server:String,group:Long,part:SpaceChunks.Part):ByteArray {
        require(ORIGIN.matches(server) && group in 1..MAX_SAFE)
        val o=JSONObject().put("t",TYPE).put("v",1).put("server",server).put("group",group).put("space",part.space).put("revision",part.revision)
            .put("hash",part.hash).put("index",part.index).put("count",part.count).put("text",part.text)
        return o.toString().toByteArray(Charsets.UTF_8).also { require(it.size<=MAX_BYTES) { "part too big" } }
    }

    private fun long(o:JSONObject,k:String):Long = when(val v=o.opt(k)) { is Int -> v.toLong(); is Long -> v; else -> throw SpaceChunks.Invalid(k) }

    /** The part [plain] carries, or [SpaceChunks.Invalid]. */
    fun parse(plain:ByteArray):Parsed {
        if(plain.isEmpty() || plain.size>MAX_BYTES)throw SpaceChunks.Invalid("size")
        val text=String(plain,Charsets.UTF_8)
        val o=try { JSONTokener(text).nextValue() as? JSONObject } catch(_:Exception) { null } ?: throw SpaceChunks.Invalid("json")
        if(o.keys().asSequence().toSet()!=setOf("t","v","server","group","space","revision","hash","index","count","text"))throw SpaceChunks.Invalid("keys")
        if(o.opt("t")!=TYPE || o.opt("v")!=1)throw SpaceChunks.Invalid("type")
        val server=o.opt("server") as? String ?: throw SpaceChunks.Invalid("server")
        if(!ORIGIN.matches(server))throw SpaceChunks.Invalid("server")
        val group=long(o,"group");if(group !in 1..MAX_SAFE)throw SpaceChunks.Invalid("group")
        val revision=long(o,"revision");if(revision !in 1..MAX_SAFE)throw SpaceChunks.Invalid("revision")
        val index=long(o,"index");val count=long(o,"count")
        if(count !in 1..SpaceChunks.MAX_PARTS.toLong() || index !in 0 until count)throw SpaceChunks.Invalid("index")
        val part=SpaceChunks.Part(o.opt("space") as? String ?: throw SpaceChunks.Invalid("space"),revision,
            o.opt("hash") as? String ?: throw SpaceChunks.Invalid("hash"),index.toInt(),count.toInt(),o.opt("text") as? String ?: throw SpaceChunks.Invalid("text"))
        if(!Regex("^[A-Za-z0-9_-]{22}$").matches(part.space))throw SpaceChunks.Invalid("space")
        SpaceChunks.Assembly(part) // the part's own checks (hash form, size)
        return Parsed(server,group,part)
    }
}
