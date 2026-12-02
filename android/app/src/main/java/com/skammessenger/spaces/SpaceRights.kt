package com.skammessenger.spaces

import com.skammessenger.spaces.SpaceManifest.Level
import com.skammessenger.spaces.SpaceManifest.Perm

/** A text channel is a V2 group, so what its document says each
 * role may there is laid onto the group's own rules (server/group-permissions-v2.js) by the owner's phone after it publishes:
 * who of the members writes (the group's «members write», or a stop on one member), and who moderates (the group's
 * administrators with the rights their role gives). The document is the channel group's rule (review 2026-10-25): an
 * administrator, the writing setting or a stop for good it does not ask for is undone, so a step that failed is made again
 * at the next publish whatever the document before said, and a temporary stop never stands in for a reader's own. Pure. */
internal object SpaceRights {
    /** The group's own state now, as its owner reads it. [restricted]: account -> until (null: for good). */
    data class GroupState(val admins:Set<String>,val adminRights:Map<String,Int>,val restricted:Map<String,Long?>,val membersWrite:Boolean)
    /** What to change, in this order: [unadmin], [rights] (set before [admin]: a new administrator never holds the server's
     * full default), [admin], [membersWrite] (null: as it is), [restrict] (for good), [lift]. */
    data class Plan(val unadmin:List<String>,val admin:List<String>,val rights:Map<String,Int>,val membersWrite:Boolean?,
                    val restrict:List<String>,val lift:List<String>) {
        val empty get()=unadmin.isEmpty() && admin.isEmpty() && rights.isEmpty() && membersWrite==null && restrict.isEmpty() && lift.isEmpty()
    }
    /** GroupRights bits (chats/GroupRights: DELETE=2, RESTRICT=8), kept here as numbers so this stays pure. */
    const val GROUP_DELETE=2
    const val GROUP_RESTRICT=8

    /** The group rights a moderator of [m] has by its role. */
    fun groupRights(m:SpaceManifest,account:String):Int {
        var bits=0
        if(m.may(account,Perm.DELETE_ANY))bits=bits or GROUP_DELETE
        if(m.may(account,Perm.RESTRICT))bits=bits or GROUP_RESTRICT
        return bits
    }
    /** Whether [account] moderates [channel] by [m]: a member (not the owner) whose role has a moderation right and who
     * writes there. */
    fun moderates(m:SpaceManifest,channel:SpaceManifest.Channel,account:String):Boolean {
        if(account==m.owner || account !in m.members)return false
        val role=m.roleOf(account) ?: return false
        return role.perms and Perm.MODERATION!=0 && m.levelOf(account,channel)==Level.WRITE
    }

    /** What the owner's phone changes in text [channel]'s group so that it follows [next] ([previous]: the document before,
     * null for a new space). A voice channel's group carries no messages: nothing. */
    fun plan(previous:SpaceManifest?,next:SpaceManifest,channel:SpaceManifest.Channel,state:GroupState):Plan {
        if(channel.kind!=SpaceManifest.Kind.TEXT)return Plan(emptyList(),emptyList(),emptyMap(),null,emptyList(),emptyList())
        val audience=next.members.keys.filter { next.levelOf(it,channel)!=Level.HIDE }.sorted()
        val moderators=audience.filter { moderates(next,channel,it) }.toSet()
        val unadmin=state.admins.filter { it !in moderators && it!=next.owner }.sorted()
        val admin=moderators.filter { it !in state.admins }.sorted()
        val rights=moderators.associateWith { groupRights(next,it) }.filter { (a,bits) -> a in admin || state.adminRights[a]!=bits }
        val writers=audience.filter { it !in moderators && next.levelOf(it,channel)==Level.WRITE }
        val wantWrite=when { audience.isEmpty() -> null;else -> writers.isNotEmpty() }
        val membersWrite=wantWrite?.takeIf { it!=state.membersWrite }
        val writeOn=wantWrite ?: state.membersWrite
        val readers=audience.filter { it !in moderators && next.levelOf(it,channel)==Level.READ }
        // A reader without a stop for good gets one (a temporary stop ends; one not yet joined is stopped before they join).
        val restrict=if(writeOn) readers.filter { !(state.restricted.containsKey(it) && state.restricted[it]==null) } else emptyList()
        val lift=state.restricted.filter { (a,until) -> until==null && a !in readers && a!=next.owner }.keys.sorted()
        return Plan(unadmin,admin,rights,membersWrite,restrict,lift)
    }
}
