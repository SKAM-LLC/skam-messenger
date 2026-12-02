package com.skammessenger.spaces

/** A space - the owner's signed document that names its channels (each a V2 group of its
 * own, so a channel can be closed to a role: one group, one key), its roles (what members see, as in Discord) and which
 * role each member has. Salaries and shares are NOT here: they are the owner's own (its vault). This is the model and its
 * rules; the wire (canonical JSON, signed by the owner's account key) is SpaceManifestWire. Pure.
 * Channels sit in
 * [categories] (folded like Discord's), and each role says per channel or per whole category what it may there
 * ([Role.access]: hidden, reads, writes - in a voice channel: hidden, listens, speaks) and what it may do with messages and
 * the voice ([Role.perms], [Perm]). A document that uses none of this is still written as version 1, byte for byte, so the
 * phones that know only version 1 keep reading it. */
internal data class SpaceManifest(
    val v:Int,
    val server:String,
    val space:String,
    val owner:String,
    val revision:Long,
    /** The previous revision's hash (sha-256 hex of its signed bytes); null only for revision 1. */
    val parent:String?,
    val name:String,
    val roles:List<Role>,
    val channels:List<Channel>,
    /** member account -> role id (the owner needs none: it sees and manages everything). */
    val members:Map<String,String>,
    val issued:Long,
    /** Version 2: the folds channels sit in, in the order shown. */
    val categories:List<Category> = emptyList(),
) {
    /** [perms]: [Perm] bits; [access]: channel or category id -> what the role may there (no entry: [Level.WRITE]). */
    data class Role(val id:String,val name:String,val color:Int,val perms:Int=Perm.DEFAULT,val access:Map<String,Level> = emptyMap())
    enum class Kind { TEXT, VOICE }
    /** In a text channel: hidden, reads (and reacts), writes. In a voice channel the same three are hidden, listens (may
     * raise a hand), speaks. Ordered: a lower one never gives more. */
    enum class Level { HIDE, READ, WRITE }
    data class Category(val id:String,val name:String)
    /** [roles] empty: every member; otherwise only members with one of them (and the owner). [category]: version 2, the fold
     * it sits in (null: above every fold). */
    data class Channel(val id:String,val group:Long,val name:String,val kind:Kind,val roles:List<String>,val category:String?=null)
    class Invalid(val reason:String):Exception(reason)

    /** What a role may do besides reading and writing (the main chat's own rights; the owner holds every one). */
    object Perm {
        const val EDIT_OWN=1
        const val DELETE_OWN=2
        /** Delete others' messages (the channel's group administrator with GroupRights.DELETE). */
        const val DELETE_ANY=4
        const val PIN=8
        /** Stop a member writing (GroupRights.RESTRICT). */
        const val RESTRICT=16
        /** Give a listener the word in a voice channel (it sees the raised hands). */
        const val GIVE_FLOOR=32
        const val MUTE_OTHERS=64
        const val INVITE=128
        const val CHANNELS=256
        const val CONTESTS=512
        /** Count a contest's tasks done (a contest's moderator). */
        const val JUDGE=1024
        const val ROLES=2048
        const val ALL=4095
        /** What a role of version 1 may: its own messages, as everyone in a group chat. */
        const val DEFAULT=EDIT_OWN or DELETE_OWN
        /** The rights that make a member its channels' group administrator. */
        const val MODERATION=DELETE_ANY or PIN or RESTRICT
    }

    companion object {
        const val VERSION=2
        const val MAX_ROLES=50
        const val MAX_CHANNELS=50
        const val MAX_CATEGORIES=20
        /** A V2 group holds at most 200 accounts (GroupRosterV2Wire), the owner among them. */
        const val MAX_MEMBERS=199
        private val ID=Regex("^[A-Za-z0-9_-]{1,32}$")
        private val ORIGIN=Regex("^https://[A-Za-z0-9.-]{1,190}(:[0-9]{1,5})?$")
        private val SPACE=Regex("^[A-Za-z0-9_-]{22}$")
        private val ACCOUNT=Regex("^[A-Za-z0-9_-]{43}$")
        private val HASH=Regex("^[0-9a-f]{64}$")
        private const val MAX_SAFE=9_007_199_254_740_991L
        private fun name(s:String,max:Int)=s.isNotBlank() && s.length<=max && s==s.trim() && s.none { it.isISOControl() }
    }

    /** Whether this document says anything version 1 cannot (then it is written as version 2). */
    fun needsV2()=categories.isNotEmpty() || channels.any { it.category!=null } || roles.any { it.perms!=Perm.DEFAULT || it.access.isNotEmpty() }

    /** Throws [Invalid] unless this is a well-formed space document. */
    fun validate():SpaceManifest {
        fun need(ok:Boolean,why:String) { if(!ok)throw Invalid(why) }
        need(v==1 || v==VERSION,"version")
        need(v==VERSION || !needsV2(),"version 1 with version 2 parts")
        need(ORIGIN.matches(server),"server") // review H1: never a control character the wire refuses later
        need(SPACE.matches(space),"space")
        need(ACCOUNT.matches(owner),"owner")
        need(revision in 1..MAX_SAFE,"revision")
        need(if(revision==1L) parent==null else parent!=null && HASH.matches(parent),"parent")
        need(name(name,60),"name")
        need(issued in 1..MAX_SAFE,"issued")
        need(categories.size<=MAX_CATEGORIES,"categories")
        need(categories.map { it.id }.toSet().size==categories.size,"category twice")
        for(c in categories) { need(ID.matches(c.id),"category id");need(name(c.name,40),"category name") }
        val categoryIds=categories.map { it.id }.toSet()
        need(roles.size<=MAX_ROLES,"roles")
        need(roles.map { it.id }.toSet().size==roles.size,"role twice")
        val roleIds=roles.map { it.id }.toSet()
        need(channels.isNotEmpty() && channels.size<=MAX_CHANNELS,"channels")
        need(channels.map { it.id }.toSet().size==channels.size,"channel twice")
        need(channels.map { it.group }.toSet().size==channels.size,"group twice")
        val channelIds=channels.map { it.id }.toSet()
        need(channelIds.none { it in categoryIds },"channel and category of one id")
        for(c in channels) {
            need(ID.matches(c.id),"channel id");need(c.group in 1..MAX_SAFE,"channel group");need(name(c.name,40),"channel name")
            need(c.roles.toSet().size==c.roles.size && c.roles.all { it in roleIds },"channel roles")
            need(c.category==null || c.category in categoryIds,"channel category")
        }
        for(r in roles) {
            need(ID.matches(r.id),"role id");need(name(r.name,40),"role name");need(r.color in 0..0xFFFFFF,"role colour")
            need(r.perms in 0..Perm.ALL,"role perms")
            need(r.access.keys.all { it in channelIds || it in categoryIds },"role access")
        }
        need(members.size<=MAX_MEMBERS,"members")
        need(owner !in members,"owner as member")
        for((m,r) in members) { need(ACCOUNT.matches(m),"member");need(r in roleIds,"member role") }
        return this
    }

    /** Whether [next] may follow this revision: the same space, owner and server, the next number, this one's hash as its
     * parent ([hash]: this revision's), never issued earlier. */
    fun mayBeFollowedBy(next:SpaceManifest,hash:String)=next.space==space && next.owner==owner && next.server==server &&
        next.revision==revision+1 && next.parent==hash && next.issued>=issued

    fun role(id:String?)=roles.firstOrNull { it.id==id }
    /** [account]'s role (null: the owner, or no member). */
    fun roleOf(account:String)=if(account==owner) null else role(members[account])

    /** What [account] may in [channel]: the owner writes everywhere; a member by its role - nothing when the channel is
     * closed to its role, else its role's word for the channel, else for the channel's category, else writes. */
    fun levelOf(account:String,channel:Channel):Level {
        if(account==owner)return Level.WRITE
        return levelOf(roleOf(account) ?: return Level.HIDE,channel)
    }
    /** What a member with [role] may in [channel] (see [levelOf]). */
    fun levelOf(role:Role,channel:Channel):Level {
        if(channel.roles.isNotEmpty() && role.id !in channel.roles)return Level.HIDE
        return role.access[channel.id] ?: channel.category?.let { role.access[it] } ?: Level.WRITE
    }

    /** Whether [account] holds [perm] ([Perm]): the owner always, a member by its role. */
    fun may(account:String,perm:Int):Boolean {
        if(account==owner)return true
        val role=roleOf(account) ?: return false
        return role.perms and perm==perm
    }

    /** The channels [account] sees (the owner: all). */
    fun channelsOf(account:String):List<Channel> = channels.filter { levelOf(account,it)!=Level.HIDE }

    /** Who belongs in [channel]'s group by this document: the owner and every member who sees it. */
    fun audience(channel:Channel)=listOf(owner)+members.keys.filter { m -> levelOf(m,channel)!=Level.HIDE }.sorted()

    /** The channels every member sees (the space's document goes out by these). */
    fun general()=channels.filter { c -> members.keys.all { levelOf(it,c)!=Level.HIDE } && (c.roles.isEmpty()) }

    /** What the owner's phone must change in [channel]'s group so that it holds exactly its audience: who to invite and
     * who to remove. [current] is the group's roster now. */
    fun rosterPlan(channel:Channel,current:Collection<String>):Pair<List<String>,List<String>> {
        val want=audience(channel).toSet()
        return want.filter { it !in current }.sorted() to current.filter { it !in want }.sorted()
    }
}
