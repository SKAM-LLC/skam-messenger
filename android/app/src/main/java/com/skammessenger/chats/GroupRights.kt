package com.skammessenger.chats

import com.skammessenger.R

/** What a group's administrator may do, as the owner chose
 * (server/group-permissions-v2.js ADMIN_RIGHTS, the same bits). The owner holds every right; an administrator the owner never
 * chose for holds every one too. */
internal object GroupRights {
    const val INFO=1;const val DELETE=2;const val CLEAR=4;const val RESTRICT=8;const val REMOVE=16;const val CLOSE=32
    const val ALL=63
    /** Each right with its switch's words, in the order the owner sees them. */
    val LIST=listOf(INFO to R.string.right_info,DELETE to R.string.right_delete,CLEAR to R.string.right_clear,
        RESTRICT to R.string.right_restrict,REMOVE to R.string.right_remove,CLOSE to R.string.right_close)
    /** Whether [account] holds [right]: the owner always, an administrator by [rights] (absent: all). */
    fun may(account:String,owner:String,admins:Collection<String>,rights:Map<String,Int>?,right:Int)=
        account==owner || (account in admins && ((rights?.get(account) ?: ALL) and right)!=0)
}
