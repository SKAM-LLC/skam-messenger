package com.skammessenger

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput

/**
 * What a message notice may do while this phone's account is open and unlocked -
 * its sender's photo, «Ответить» right in the shade and «Прочитано». NativeTextPlugin sets [open] for the account whose chats
 * are shown and clears it with them (a lock closes them); it is asked again at every use. Nothing is kept for it outside the
 * vault: the photo is the chat list's own in memory, and a button's intent carries only the notice's tag (a digest, as the
 * shade's tags), resolved here in memory. Locked, the buttons open SKAM (its code) - Android 12+ lets a notice's button
 * start the app only directly, never through a receiver (CallActionReceiver).
 */
internal object UnlockedNotices {
    interface Account {
        /** The account's key: a notice is served only for its own account (NativePushNames' Opened.account). */
        val account:String
        fun alive():Boolean
        /** The chat list's photo of [peer] (a direct chat), if it has one in memory. */
        fun avatar(peer:String):Bitmap?
        /** Off Main. [chat]: "d:<peer>" or "g:<group>" (NativePushWake.ChatNotice.chat). True when queued. */
        fun reply(chat:String,text:String):Boolean
        /** Off Main. The chat's messages so far are read (a direct chat also tells its peer, as the open chat does). */
        fun read(chat:String):Boolean
    }
    @Volatile var open:Account?=null
    fun forAccount(account:String):Account? = open?.takeIf { it.account==account && runCatching { it.alive() }.getOrDefault(false) }
    /** The app's context, kept from the first notice decorated (to make the shown notices the locked kind later). */
    @Volatile private var app:Context?=null
    /** The account's chats closed: its notices shown with a photo and working buttons become the locked kind. */
    fun close(account:Account) { if(open===account)open=null;locked() }
    /** The vault locked (NativeHistoryStore.lock: the screen off, the background deadline, a lock) or the account closed: no
     * notice keeps a photo or a button that sends (review 2026-11-03). Any thread. */
    fun locked() {
        open=null
        if(targets.isEmpty())return
        targets.clear()
        app?.let { runCatching { NativePushWake.relock(it) } }
    }

    const val ACTION_REPLY="com.skammessenger.NOTICE_REPLY"
    const val ACTION_READ="com.skammessenger.NOTICE_READ"
    const val EXTRA_TAG="tag"
    const val REPLY_KEY="skam_reply"
    /** Notice tag -> (account, chat), for the buttons of the notices shown while unlocked (memory only; a new process has none
     * and its buttons then say to open SKAM). */
    private val targets=java.util.concurrent.ConcurrentHashMap<String,Pair<String,String>>()
    fun target(tag:String)=targets[tag]
    fun forget(tag:String) { targets.remove(tag) }

    /** The notice's photo and buttons for [account]'s chat [chat] (tag [tag]); [peer]: the sender of a direct chat. */
    fun decorate(context:Context,builder:NotificationCompat.Builder,tag:String,account:String,chat:String,peer:String?,open:PendingIntent) {
        val unlocked=forAccount(account)
        if(unlocked==null) { lockedButtons(context,builder,open);return }
        app=context.applicationContext
        val reply=context.getString(R.string.chats_reply);val read=context.getString(R.string.notif_mark_read)
        if(peer!=null)runCatching { unlocked.avatar(peer)?.let(::round) }.getOrNull()?.let { builder.setLargeIcon(it) }
        targets[tag]=account to chat
        val code=tag.hashCode()
        fun broadcast(action:String,flags:Int)=PendingIntent.getBroadcast(context,code xor action.hashCode(),
            Intent(context,NoticeActionReceiver::class.java).setAction(action).putExtra(EXTRA_TAG,tag),flags or PendingIntent.FLAG_UPDATE_CURRENT)
        // The reply's text comes back in the intent: it must be mutable (Android 12+), and it goes to this app's receiver only.
        val input=RemoteInput.Builder(REPLY_KEY).setLabel(context.getString(R.string.chats_message_hint)).build()
        // On a locked phone the system asks for its unlock first (Android 12+; review: never a send from the lock screen).
        builder.addAction(NotificationCompat.Action.Builder(0,reply,broadcast(ACTION_REPLY,PendingIntent.FLAG_MUTABLE))
            .addRemoteInput(input).setAllowGeneratedReplies(false).setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false).setAuthenticationRequired(true).build())
        builder.addAction(NotificationCompat.Action.Builder(0,read,broadcast(ACTION_READ,PendingIntent.FLAG_IMMUTABLE))
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ).setShowsUserInterface(false)
            .setAuthenticationRequired(true).build())
    }
    /** Locked: both buttons open SKAM and its code (as the notice's own tap does); no photo. */
    fun lockedButtons(context:Context,builder:NotificationCompat.Builder,open:PendingIntent) {
        builder.addAction(0,context.getString(R.string.chats_reply),open).addAction(0,context.getString(R.string.notif_mark_read),open)
    }
    /** A round copy of [src] for the notice (the shade shows a large icon as it is given). */
    private fun round(src:Bitmap):Bitmap? {
        if(src.isRecycled)return null
        val side=minOf(src.width,src.height,256);if(side<=0)return null
        val out=Bitmap.createBitmap(side,side,Bitmap.Config.ARGB_8888)
        val canvas=android.graphics.Canvas(out)
        val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
        canvas.drawCircle(side/2f,side/2f,side/2f,paint)
        paint.xfermode=android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
        val scale=side.toFloat()/minOf(src.width,src.height)
        val w=src.width*scale;val h=src.height*scale
        canvas.drawBitmap(src,null,android.graphics.RectF((side-w)/2f,(side-h)/2f,(side+w)/2f,(side+h)/2f),paint)
        return out
    }
}
