package com.skammessenger.chats

import android.content.Context
import com.skammessenger.R

/** Grenades in group chats (QA builds only): "/smoke", "/flash" and "/he" (and their
 * Russian names) sent as an ordinary group text, shown as a radio card «Кидаю …!» and thrown over the messages. Owner
 * 2026-11-11: off until the group's owner or an administrator turns them on; then the managers and the members they chose
 * throw, each once per the time they set ([Rules], kept by the server, applied by every member's phone). */
internal object ChatNades {
    val KINDS=listOf("smoke","flash","he")
    private val ALIASES=linkedMapOf("/smoke" to "smoke","/смок" to "smoke","/дым" to "smoke","/flash" to "flash","/флеш" to "flash",
        "/флешка" to "flash","/he" to "he","/хае" to "he","/хе" to "he","/хаешка" to "he","/граната" to "he")
    // In every build, the Play one too.
    // Off everywhere - no «/» menu, no throws, no group settings for them;
    // a «/smoke» is plain text again. true brings all of it back.
    val on get()=false
    /** The grenade a whole message names, or null. */
    fun kind(text:String?):String?=if(!on || text==null)null else ALIASES[text.trim().lowercase()]
    fun command(kind:String)="/"+kind
    /** A group's grenade as the chat list and its banner say it («💨 Дым», 2026-11-19: it read «/smoke»): what the chat draws
     * as one ([group]'s rules let its sender throw; not read yet on this run: a whole «/smoke» is a throw), or null. */
    fun label(c:Context,group:Long?,m:FoldedMessage):String? {
        if(group==null || m.notice || m.mediaId!=null || m.mediaKind!=null || m.editedAt!=null || !(rules(group)?.may(m.sender) ?: true))return null
        val k=kind(m.text) ?: return null
        return (when(k) { "smoke" -> "💨";"flash" -> "⚡";else -> "💥" })+" "+name(c,k)
    }
    /** The grenade's name in the "/" menu. */
    fun name(c:Context,kind:String):String=c.getString(when(kind) { "smoke" -> R.string.chats_nade_smoke_name;"flash" -> R.string.chats_nade_flash_name;else -> R.string.chats_nade_he_name })
    fun hint(c:Context,kind:String):String=c.getString(when(kind) { "smoke" -> R.string.chats_nade_smoke_hint;"flash" -> R.string.chats_nade_flash_hint;else -> R.string.chats_nade_he_hint })
    /** The grenades to offer while a "/" command is typed - all of them after the "/" alone (the preview: up to 8 characters). */
    fun offer(typed:String):List<String> {
        val t=typed.trim().lowercase();if(!on || !t.startsWith("/") || t.length>=9)return emptyList()
        return KINDS.filter { k -> ALIASES.any { (a,v) -> v==k && a.startsWith(t) } }
    }

    /** A group's grenade rules as the server keeps them (get_group_permissions_v2 «nades»): [allowed] = the owner, the
     * administrators and the chosen members ([throwers]); each of them throws once per [cooldownMs]. */
    data class Rules(val enabled:Boolean,val cooldownMs:Long,val allowed:Set<String>,val throwers:Set<String>) {
        fun may(account:String)=enabled && account in allowed
        companion object {
            val OFF=Rules(false,60_000L,emptySet(),emptySet())
            fun of(p:org.json.JSONObject,owner:String?,admins:Collection<String>):Rules {
                val n=p.optJSONObject("nades") ?: return OFF
                val a=n.optJSONArray("throwers")
                val throwers=if(a==null)emptySet() else (0 until a.length()).mapNotNullTo(HashSet()) { a.optString(it).takeIf { s -> s.isNotEmpty() } }
                return Rules(n.optBoolean("enabled",false),n.optLong("cooldown",60L).coerceIn(5L,86_400L)*1000L,throwers+admins+listOfNotNull(owner),throwers)
            }
        }
    }
    private val rules=HashMap<Long,Rules>()
    /** The rules of [group] last read on this run (an opened chat has them before the server answers again). */
    @Synchronized fun rules(group:Long):Rules?=rules[group]
    @Synchronized fun keep(group:Long,r:Rules) { rules[group]=r }
    /** The times offered, in seconds. */
    val PRESETS=listOf(30,60,300,900,3600)
    /** «30 с», «5 мин», «1 ч 30 мин». */
    fun every(c:Context,seconds:Int):String {
        val h=seconds/3600;val m=seconds%3600/60;val s=seconds%60
        return listOfNotNull(if(h>0)c.getString(R.string.nades_hour,h) else null,if(m>0)c.getString(R.string.nades_min,m) else null,
            if(s>0 || seconds<=0)c.getString(R.string.nades_sec,maxOf(s,0)) else null).joinToString(" ")
    }

    // What a blast did stays with the bubbles while the app runs (masks and burns only: no message's picture is kept).
    private val damage=object:LinkedHashMap<String,NadeWreck.Damage>(16,.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,NadeWreck.Damage>?)=size>24 }
    private val scorches=ArrayList<NadeWreck.Scorch>()
    private val seen=object:LinkedHashMap<String,Boolean>(64,.75f,false) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,Boolean>?)=size>500 }
    @Synchronized fun damage(key:String):NadeWreck.Damage?=damage[key]
    @Synchronized fun wrecked(r:NadeWreck.Result) { damage.putAll(r.damage);r.scorch?.let { scorches.add(it);while(scorches.size>8)scorches.removeAt(0) } }
    @Synchronized fun scorches():List<NadeWreck.Scorch> =ArrayList(scorches)
    /** True once per throw message: a chat opened again does not throw its old grenades again. */
    @Synchronized fun firstSight(key:String):Boolean=seen.put(key,true)==null
    // A damaged bubble's layers (main thread): the burns over it, the embers fading, the mask cutting the holes.
    val ATOP=android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply { xfermode=android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_ATOP) }
    val EMBER=android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply { xfermode=android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_ATOP) }
    val DSTIN=android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply { xfermode=android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN) }
}
