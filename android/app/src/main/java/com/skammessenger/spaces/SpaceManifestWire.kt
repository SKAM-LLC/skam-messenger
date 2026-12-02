package com.skammessenger.spaces

import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.ratchet.DeviceIdentity

/** The space document on the wire: canonical JSON (keys in order, no spaces, no optional forms), signed by the owner's
 * account key under [DOMAIN]. A payload is accepted only in exactly the bytes [encode] makes of what it says, so one document
 * has one form and one hash. At most [MAX_PAYLOAD] bytes.
 * Version 2 adds "categories" at the top, "category" to every channel (null: none) and "access" and
 * "perms" to every role; a version 1 document keeps exactly its version 1 bytes. */
internal object SpaceManifestWire {
    const val DOMAIN="SKAM-space-v1:"
    const val MAX_PAYLOAD=64*1024
    private val SIG=Regex("^[A-Za-z0-9_-]{86}$")

    private fun q(s:String):String {
        val b=StringBuilder(s.length+2).append('"')
        for(c in s) when(c) { '"' -> b.append("\\\""); '\\' -> b.append("\\\\"); else -> { require(!c.isISOControl()) { "control" };b.append(c) } }
        return b.append('"').toString()
    }
    private fun level(l:SpaceManifest.Level)=l.name.lowercase()

    fun encode(m:SpaceManifest):String {
        m.validate()
        val two=m.v>=2
        val b=StringBuilder()
        b.append('{')
        if(two)b.append("\"categories\":[").append(m.categories.joinToString(",") { "{\"id\":${q(it.id)},\"name\":${q(it.name)}}" }).append("],")
        b.append("\"channels\":[")
        m.channels.forEachIndexed { i,c ->
            if(i>0)b.append(',')
            b.append('{')
            if(two)b.append("\"category\":").append(c.category?.let(::q) ?: "null").append(',')
            b.append("\"group\":").append(c.group).append(",\"id\":").append(q(c.id)).append(",\"kind\":").append(q(c.kind.name.lowercase()))
                .append(",\"name\":").append(q(c.name)).append(",\"roles\":[").append(c.roles.joinToString(",") { q(it) }).append("]}")
        }
        b.append("],\"issued\":").append(m.issued)
        b.append(",\"members\":{").append(m.members.toSortedMap().entries.joinToString(",") { q(it.key)+":"+q(it.value) }).append('}')
        b.append(",\"name\":").append(q(m.name)).append(",\"owner\":").append(q(m.owner))
        if(m.parent!=null)b.append(",\"parent\":").append(q(m.parent))
        b.append(",\"revision\":").append(m.revision)
        b.append(",\"roles\":[").append(m.roles.joinToString(",") { r ->
            if(two) "{\"access\":{${r.access.toSortedMap().entries.joinToString(",") { q(it.key)+":"+q(level(it.value)) }}},\"color\":${r.color},\"id\":${q(r.id)},\"name\":${q(r.name)},\"perms\":${r.perms}}"
            else "{\"color\":${r.color},\"id\":${q(r.id)},\"name\":${q(r.name)}}" }).append(']')
        b.append(",\"server\":").append(q(m.server)).append(",\"space\":").append(q(m.space)).append(",\"v\":").append(m.v).append('}')
        return b.toString().also { require(it.toByteArray(Charsets.UTF_8).size<=MAX_PAYLOAD) { "too big" } }
    }

    private fun keys(o:JSONObject)=o.keys().asSequence().toSet()
    private fun long(o:JSONObject,k:String):Long = when(val v=o.opt(k)) { is Int -> v.toLong(); is Long -> v; else -> throw SpaceManifest.Invalid(k) }
    private fun str(o:JSONObject,k:String)=o.opt(k) as? String ?: throw SpaceManifest.Invalid(k)
    private fun strings(a:JSONArray?)=a?.let { List(it.length()) { i -> it.opt(i) as? String ?: throw SpaceManifest.Invalid("list") } } ?: throw SpaceManifest.Invalid("list")
    private fun levelOf(s:String)=when(s) { "hide" -> SpaceManifest.Level.HIDE;"read" -> SpaceManifest.Level.READ;"write" -> SpaceManifest.Level.WRITE
        else -> throw SpaceManifest.Invalid("level") }

    /** The document [payload] says, when it is well-formed and canonical; [SpaceManifest.Invalid] otherwise. */
    fun decode(payload:String):SpaceManifest {
        if(payload.isEmpty() || payload.toByteArray(Charsets.UTF_8).size>MAX_PAYLOAD)throw SpaceManifest.Invalid("size")
        val o=try { JSONObject(payload) } catch(_:Exception) { throw SpaceManifest.Invalid("json") }
        val v=long(o,"v")
        if(v!=1L && v!=2L)throw SpaceManifest.Invalid("version")
        val two=v==2L
        val top=setOf("channels","issued","members","name","owner","revision","roles","server","space","v")+(if(two)setOf("categories") else emptySet())
        if(keys(o)!=top && keys(o)!=top+"parent")throw SpaceManifest.Invalid("keys")
        val categories=if(!two) emptyList() else (o.opt("categories") as? JSONArray ?: throw SpaceManifest.Invalid("categories")).let { a -> List(a.length()) { i ->
            val c=a.opt(i) as? JSONObject ?: throw SpaceManifest.Invalid("category")
            if(keys(c)!=setOf("id","name"))throw SpaceManifest.Invalid("category keys")
            SpaceManifest.Category(str(c,"id"),str(c,"name"))
        } }
        val channels=(o.opt("channels") as? JSONArray ?: throw SpaceManifest.Invalid("channels")).let { a -> List(a.length()) { i ->
            val c=a.opt(i) as? JSONObject ?: throw SpaceManifest.Invalid("channel")
            if(keys(c)!=setOf("group","id","kind","name","roles")+(if(two)setOf("category") else emptySet()))throw SpaceManifest.Invalid("channel keys")
            val kind=when(str(c,"kind")) { "text" -> SpaceManifest.Kind.TEXT;"voice" -> SpaceManifest.Kind.VOICE;else -> throw SpaceManifest.Invalid("kind") }
            val category=if(!two) null else when(val x=c.opt("category")) { JSONObject.NULL -> null;is String -> x;else -> throw SpaceManifest.Invalid("category") }
            SpaceManifest.Channel(str(c,"id"),long(c,"group"),str(c,"name"),kind,strings(c.opt("roles") as? JSONArray),category)
        } }
        val roles=(o.opt("roles") as? JSONArray ?: throw SpaceManifest.Invalid("roles")).let { a -> List(a.length()) { i ->
            val r=a.opt(i) as? JSONObject ?: throw SpaceManifest.Invalid("role")
            if(keys(r)!=setOf("color","id","name")+(if(two)setOf("access","perms") else emptySet()))throw SpaceManifest.Invalid("role keys")
            val color=long(r,"color").toInt().also { c -> if(c.toLong()!=long(r,"color"))throw SpaceManifest.Invalid("color") }
            if(!two)SpaceManifest.Role(str(r,"id"),str(r,"name"),color)
            else {
                val perms=long(r,"perms").also { p -> if(p !in 0..SpaceManifest.Perm.ALL.toLong())throw SpaceManifest.Invalid("perms") }.toInt()
                val acc=r.opt("access") as? JSONObject ?: throw SpaceManifest.Invalid("access")
                SpaceManifest.Role(str(r,"id"),str(r,"name"),color,perms,acc.keys().asSequence().associateWith { levelOf(str(acc,it)) })
            }
        } }
        val membersObj=o.opt("members") as? JSONObject ?: throw SpaceManifest.Invalid("members")
        val members=membersObj.keys().asSequence().associateWith { str(membersObj,it) }
        val m=SpaceManifest(v.toInt(),str(o,"server"),str(o,"space"),str(o,"owner"),long(o,"revision"),
            if(o.has("parent"))str(o,"parent") else null,str(o,"name"),roles,channels,members,long(o,"issued"),categories).validate()
        if(encode(m)!=payload)throw SpaceManifest.Invalid("not canonical")
        return m
    }

    /** sha-256 hex of [payload]'s bytes (the next revision's parent). */
    fun hash(payload:String)=DeviceIdentity.sha256Hex(payload.toByteArray(Charsets.UTF_8))

    /** The document of a signed [payload] when [sig] is its owner's account signature; [SpaceManifest.Invalid] otherwise. */
    fun open(payload:String,sig:String):SpaceManifest {
        val m=decode(payload)
        if(!SIG.matches(sig) || !DeviceIdentity.verify(DOMAIN,payload.toByteArray(Charsets.UTF_8),sig,m.owner))throw SpaceManifest.Invalid("signature")
        return m
    }
}
