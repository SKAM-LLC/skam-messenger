package com.skammessenger.spaces

import com.skammessenger.spaces.SpaceManifest.Category
import com.skammessenger.spaces.SpaceManifest.Channel
import com.skammessenger.spaces.SpaceManifest.Level
import com.skammessenger.spaces.SpaceManifest.Role

/** What the native «Пространства» screens
 * change in a space's document before the owner's phone publishes it as the next revision (NativeTextPlugin
 * publishSpaceDraft gives it its number, parent and time). Every change keeps who sees what unless it is the change itself:
 * a channel moved to another fold, a fold removed or a role deleted leaves each role's word for each channel as it was.
 * Pure. */
internal object SpaceEdit {
    /** An id none of [m]'s roles, channels or folds has: [prefix] and [seed] in base 36 (the next number when taken). */
    fun freshId(m:SpaceManifest,prefix:String,seed:Long):String {
        val taken=(m.roles.map { it.id }+m.channels.map { it.id }+m.categories.map { it.id }).toSet()
        var n=maxOf(0L,seed)
        while(true) { val id=(prefix+java.lang.Long.toString(n,36)).take(32);if(id !in taken)return id;n++ }
    }

    fun rename(m:SpaceManifest,name:String)=m.copy(name=name)

    // ---------- folds ----------
    fun addCategory(m:SpaceManifest,id:String,name:String)=m.copy(categories=m.categories+Category(id,name))
    fun renameCategory(m:SpaceManifest,id:String,name:String)=m.copy(categories=m.categories.map { if(it.id==id)it.copy(name=name) else it })
    /** The fold [id] goes; its channels stay, above every fold, each role's word for them kept. */
    fun removeCategory(m:SpaceManifest,id:String):SpaceManifest {
        val kept=pin(m,m.channels.filter { it.category==id }.map { it.id }.toSet())
        return kept.copy(categories=kept.categories.filter { it.id!=id },channels=kept.channels.map { if(it.category==id)it.copy(category=null) else it },
            roles=kept.roles.map { it.copy(access=it.access-id) })
    }

    // ---------- channels ----------
    /** [channel] added; the roles in [hiddenFor] do not see it. */
    fun addChannel(m:SpaceManifest,channel:Channel,hiddenFor:Set<String> = emptySet())=m.copy(channels=m.channels+channel,
        roles=m.roles.map { if(it.id in hiddenFor)it.copy(access=it.access+(channel.id to Level.HIDE)) else it })
    fun renameChannel(m:SpaceManifest,id:String,name:String)=m.copy(channels=m.channels.map { if(it.id==id)it.copy(name=name) else it })
    /** Channel [id] into fold [category] (null: above every fold); who sees it and how stays as it was. */
    fun moveChannel(m:SpaceManifest,id:String,category:String?):SpaceManifest {
        val kept=pin(m,setOf(id))
        return kept.copy(channels=kept.channels.map { if(it.id==id)it.copy(category=category) else it })
    }
    /** Channel [id] out of the space (its group stays the owner's). */
    fun removeChannel(m:SpaceManifest,id:String)=m.copy(channels=m.channels.filter { it.id!=id },roles=m.roles.map { it.copy(access=it.access-id) })

    // ---------- roles ----------
    fun addRole(m:SpaceManifest,role:Role)=m.copy(roles=m.roles+role)
    fun restyleRole(m:SpaceManifest,id:String,name:String,color:Int)=m.copy(roles=m.roles.map { if(it.id==id)it.copy(name=name,color=color) else it })
    /** Role [id] gone; its people get [fallback]. A channel open only to some roles keeps exactly the roles it had. */
    fun removeRole(m:SpaceManifest,id:String,fallback:String):SpaceManifest {
        require(id!=fallback && m.role(fallback)!=null)
        var d=m
        for(c in m.channels.filter { id in it.roles })d=openToAll(d,c.id)
        return d.copy(roles=d.roles.filter { it.id!=id },members=d.members.mapValues { (_,r) -> if(r==id)fallback else r })
    }
    fun setPerm(m:SpaceManifest,role:String,bit:Int,on:Boolean)=m.copy(roles=m.roles.map {
        if(it.id!=role)it else it.copy(perms=if(on)it.perms or bit else it.perms and bit.inv()) })
    /** What role [role] has in [target] (a channel or a whole fold): [level], or null for no word of its own (a channel:
     * its fold's; a fold: each channel's own). A fold hidden hides every channel in it: their own words go. */
    fun setLevel(m:SpaceManifest,role:String,target:String,level:Level?):SpaceManifest {
        var d=m
        if(d.channels.any { it.id==target && it.roles.isNotEmpty() })d=openToAll(d,target)
        val inFold=d.channels.filter { it.category==target }.map { it.id }.toSet()
        return d.copy(roles=d.roles.map { r ->
            if(r.id!=role)r
            else {
                var a=if(level==null)r.access-target else r.access+(target to level)
                if(level==Level.HIDE && inFold.isNotEmpty())a=a-inFold
                r.copy(access=a)
            } })
    }
    /** What a role has in [channel] by [m] (see [SpaceManifest.levelOf]). */
    fun level(m:SpaceManifest,role:String,channel:Channel)=m.role(role)?.let { m.levelOf(it,channel) } ?: Level.HIDE

    // ---------- people ----------
    fun setMember(m:SpaceManifest,account:String,role:String)=if(account==m.owner)m else m.copy(members=m.members+(account to role))
    fun addMembers(m:SpaceManifest,accounts:Collection<String>,role:String)=m.copy(members=m.members+accounts.filter { it!=m.owner && it !in m.members }.associateWith { role })
    fun removeMember(m:SpaceManifest,account:String)=m.copy(members=m.members-account)

    /** Whether the document still reaches everyone: one channel at least that every member sees (the document goes out by
     * those, SpaceManifest.general). */
    fun reachesEveryone(m:SpaceManifest)=m.general().isNotEmpty()

    // ---------- the words kept ----------
    /** Channel [id]'s «only these roles» turned into each role's own word (the other roles: hidden there), so that a role
     * can be given another word for it. */
    private fun openToAll(m:SpaceManifest,id:String):SpaceManifest {
        val c=m.channels.firstOrNull { it.id==id } ?: return m
        if(c.roles.isEmpty())return m
        return m.copy(channels=m.channels.map { if(it.id==id)it.copy(roles=emptyList()) else it },
            roles=m.roles.map { if(it.id in c.roles)it else it.copy(access=it.access+(id to Level.HIDE)) })
    }
    /** Each role's word for the channels [ids] that comes from their fold written as the channel's own. */
    private fun pin(m:SpaceManifest,ids:Set<String>):SpaceManifest = m.copy(roles=m.roles.map { r ->
        var a=r.access
        for(c in m.channels) if(c.id in ids && c.category!=null && c.id !in a && (c.roles.isEmpty() || r.id in c.roles))
            r.access[c.category]?.let { a=a+(c.id to it) }
        r.copy(access=a) })
}
