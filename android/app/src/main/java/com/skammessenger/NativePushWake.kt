package com.skammessenger

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/** FCM ciphertext admission ([record]: never decrypts, enumerates slots, reads names/Keystore, switches accounts, connects,
 * marks durable delivery, ACKs or invokes JS/Capacitor). The notice of a closed app ([receive]) names the sender only for
 * the phone's notification account (NativePushNames). */
internal object NativePushWake {
    enum class Result { OTHER, INVALID, STORED, STORAGE_UNAVAILABLE }
    private val monitor=Any()
    private const val TYPE="message-v2"
    private const val CHANNEL=MessageSound.MESSAGES
    private const val TAG="skam-native-wake"
    private const val ID=7101
    private const val URI="skam://native-push-wake"
    private val PREVIEW=Regex("[A-Za-z0-9_-]{80,2400}")
    /** The lines one chat's notice keeps (the newest last). */
    private const val LINES=6
    private const val PREVIEW_EXTRA="com.skammessenger.PREVIEW_NOTICE"
    /** The lines' message ids (digests), parallel to the lines: an edit or a deletion finds its line. */
    private const val IDS_EXTRA="com.skammessenger.PREVIEW_IDS"
    /** The previews already shown (digests of sender, id, revision and kind, with when), kept as long as a preview stays fresh
     * (a day) - also after the app opens - so the server never shows one twice. */
    private const val SEEN="skam-native-wake-seen"
    private fun digest(text:String)=java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .take(12).joinToString("") { "%02x".format(it) }

    fun record(context:Context,data:Map<String,String>):Result {
        if(data["type"]!=TYPE)return Result.OTHER
        // pv: a sender's sealed preview, only for the notice; never queued or given to the account.
        if(data.keys!=setOf("type","box") && data.keys!=setOf("type","box","pv"))return Result.INVALID
        val box=data["box"] ?: return Result.INVALID
        // Cheap bound before opening disk. The queue checks canonical base64url/decoded size.
        if(!NativePushHintQueue.saneBox(box))return Result.INVALID
        val result=synchronized(monitor) {
            try { NativePushHintQueue(context).use { it.add(box) };Result.STORED }
            catch(_:IllegalArgumentException) { Result.INVALID }
            catch(_:Exception) { Result.STORAGE_UNAVAILABLE }
        }
        // An open account looks at the retained hints at once (outside the monitor; nothing is decrypted here).
        if(result==Result.STORED)NativePushSignals.changed(NativePushSignals.Kind.HINT)
        return result
    }
    /** Ciphertext-only snapshot, serialized with FCM admission. The file lock is released BEFORE
     * any slot/Keystore/worker access, so a slow unlock cannot hold up message-v2 admission. */
    fun queued(context:Context):List<NativePushHintQueue.Item> = synchronized(monitor) {
        NativePushHintQueue(context).use { it.page(NativePushHintQueue.LIMIT) }
    }
    /** A generic manual opening has no chat/account, code, call action, hint or decrypted key. */
    fun openIntent(context:Context):Intent=Intent(context,MainActivity::class.java)
        .setAction("com.skammessenger.NATIVE_PUSH_WAKE").setData(Uri.parse(URI))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    /** Who a retained hint is from, for the notice: the sender (and the group), when it is the notification slot's hint and the
     * phone has the name; null otherwise (the generic notice). */
    internal fun notice(context:Context,box:String):Pair<String,String>? = chatNotice(context,box)?.let { it.title to it.text }
    /** The notice of one chat: [chat] names it for this phone only (the shade keeps one notice a chat). */
    /** [named]: the chat has its name on this phone (a person's, a group's), so its previews may show; [who]: the sender's. */
    internal class ChatNotice(val chat:String,val title:String,val text:String,val from:String?=null,val named:Boolean=false,
                              val group:Long?=null,val who:String?=null,
                              /** The phone's account the hint is for (its notice's buttons serve that account only). */
                              val account:String?=null)
    internal fun chatNotice(context:Context,box:String):ChatNotice? {
        val named=NativePushNames.open(context,box) ?: return null
        val opened=named.opened;val who=named.names[opened.from]
        // Texts follow the phone's language (res/values-*/calls.xml).
        return if(opened.group!=null)
            ChatNotice("g:${opened.group}",named.names["g:${opened.group}"] ?: context.getString(R.string.msg_group),
                if(who!=null)context.getString(R.string.msg_new_from,who) else context.getString(R.string.msg_new),
                opened.from,named.names.containsKey("g:${opened.group}"),opened.group,who,opened.account)
        else ChatNotice("d:${opened.from}",who ?: context.getString(R.string.msg_new),if(who!=null)context.getString(R.string.msg_new) else context.getString(R.string.msg_from_new_peer),
            opened.from,who!=null,null,who,opened.account)
    }
    private const val GROUP="skam-messages"
    private const val SUMMARY_ID=7102
    private const val COUNTS="skam-native-wake-counts"
    /** One chat's notice tag: a digest of its id, never the id itself (the shade's tags are visible to the system). */
    private fun chatTag(chat:String)=TAG+":"+java.security.MessageDigest.getInstance("SHA-256").digest(chat.toByteArray(Charsets.UTF_8))
        .take(8).joinToString("") { "%02x".format(it) }
    /** A group's line names who wrote it («Анна: текст»), as Telegram's. */
    private fun inGroup(context:Context,notice:ChatNotice,line:String)=if(notice.group==null)line
        else "${notice.who ?: context.getString(R.string.push_member)}: $line"
    /** One line of a preview: the text, or what was sent («Фото», «Голосовое сообщение», a caption after it). */
    private fun previewLine(context:Context,p:com.skammessenger.ratchet.PushPreviewWire.Preview):String? {
        val text=com.skammessenger.ratchet.PushPreviewWire.line(p.text)
        val label=when(p.kind) { "text" -> return text;"photo" -> R.string.push_kind_photo;"album" -> R.string.push_kind_album
            "gif" -> R.string.push_kind_gif;"voice" -> R.string.push_kind_voice;"file" -> R.string.push_kind_file
            // A gift from a site user: the Google Play build has no wallet, so no «Подарок» line.
            "gift" -> if(!Store.wallet(context))return null else R.string.push_kind_gift
            "call" -> R.string.push_kind_call
            "reaction" -> return text?.let { context.getString(R.string.push_kind_reaction,it) }
            else -> return null }
        return if(text!=null)context.getString(R.string.push_kind_caption,context.getString(label),text) else context.getString(label)
    }
    /** The app's colour on the notice's icon and name, the chosen theme's accent. */
    private fun tint(context:Context)=runCatching { com.skammessenger.chats.SkamTheme.current(context).accent }.getOrDefault(0)
    /** [chat]/[tag]: one chat's notice - its photo and «Ответить» / «Прочитано» (UnlockedNotices). */
    /** [whenMs]: the notice's own time when it is drawn again (relock), else now. */
    fun notification(context:Context,notice:Pair<String,String>?=null,group:Boolean=false,lines:List<CharSequence>?=null,
                     ids:List<String>?=null,count:Int=0,silent:Boolean=false,chat:ChatNotice?=null,tag:String?=null,whenMs:Long?=null):Notification {
        // Every message notice is built here: its channel (with SKAM's sound) exists before it is shown.
        context.getSystemService(NotificationManager::class.java)?.let { MessageSound.messages(context,it) }
        val tap=PendingIntent.getActivity(context,ID,openIntent(context),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text=context.getString(R.string.msg_open_to_check)
        val public=NotificationCompat.Builder(context,CHANNEL).setSmallIcon(R.drawable.ic_stat_skam).setColor(tint(context))
            .setContentTitle("SKAM").setContentText(text).build()
        return NotificationCompat.Builder(context,CHANNEL).setSmallIcon(R.drawable.ic_stat_skam).setColor(tint(context))
            .setContentTitle(notice?.first ?: "SKAM").setContentText(notice?.second ?: text).setContentIntent(tap)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE).setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public)
            // Every new message pops up and sounds again - once-only
            // alerting turned a second message into a silent update of the notice still in the shade.
            .setAutoCancel(true).setWhen(whenMs ?: System.currentTimeMillis()).setShowWhen(true)
            .setSound(MessageSound.uri(context)) // Android 7 (no channels); a silent update below still makes none
            .apply {
                if(group)setGroup(GROUP)
                if(lines!=null) {
                    // The chat's last lines, the newest last; «Новых сообщений: N» under them once there are more than one.
                    setStyle(NotificationCompat.InboxStyle().also { st -> lines.forEach { st.addLine(it) }
                        if(count>1)st.setSummaryText(context.getString(R.string.push_new_count,count)) })
                    if(count>1)setNumber(count)
                    addExtras(android.os.Bundle().apply { putBoolean(PREVIEW_EXTRA,true);ids?.let { putStringArray(IDS_EXTRA,it.toTypedArray()) } })
                }
                // A changed or removed line: the notice is updated without a sound or a pop-up.
                if(silent) { setSilent(true);setOnlyAlertOnce(true) }
                if(chat?.account!=null && tag!=null)
                    UnlockedNotices.decorate(context,this,tag,chat.account,chat.chat,if(chat.group==null)chat.from else null,tap)
                else if(tag!=null)UnlockedNotices.lockedButtons(context,this,tap)
            }.build()
    }
    /** The vault locked (UnlockedNotices.locked): every chat's notice drawn again as the locked kind - no photo, its buttons
     * open SKAM - with its own lines, count and time, without a sound. */
    fun relock(context:Context) {
        val manager=context.getSystemService(NotificationManager::class.java) ?: return
        for(n in runCatching { manager.activeNotifications }.getOrDefault(emptyArray())) {
            val tag=n.tag ?: continue
            if(!tag.startsWith("$TAG:") || n.id!=ID)continue
            runCatching {
                val e=n.notification.extras
                val lines=e.getCharSequenceArray(NotificationCompat.EXTRA_TEXT_LINES)?.toList()
                val title=e.getCharSequence(NotificationCompat.EXTRA_TITLE)?.toString() ?: "SKAM"
                val text=e.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString() ?: context.getString(R.string.msg_open_to_check)
                manager.notify(tag,ID,notification(context,title to text,group=true,lines=lines,ids=e.getStringArray(IDS_EXTRA)?.toList(),
                    count=n.notification.number,silent=true,tag=tag,whenMs=n.notification.`when`))
            }
        }
    }
    /** A notice's «Ответить» or «Прочитано» was done (NoticeActionReceiver): the chat's notice goes, and the group's summary
     * when it was the last one. */
    fun settled(context:Context,tag:String) {
        try {
            val manager=context.getSystemService(NotificationManager::class.java) ?: return
            manager.cancel(tag,ID);UnlockedNotices.forget(tag)
            context.getSharedPreferences(COUNTS,Context.MODE_PRIVATE).edit().remove(tag).apply()
            if(manager.activeNotifications.none { it.tag?.startsWith("$TAG:")==true && it.tag!=tag })manager.cancel(TAG,SUMMARY_ID)
        } catch(_:Exception) { }
    }
    /** The notice again as it was (a reply that did not go: its field stops waiting). */
    fun repost(context:Context,tag:String) {
        try {
            val manager=context.getSystemService(NotificationManager::class.java) ?: return
            // Without its sound or pop-up again (review 2026-11-03).
            manager.activeNotifications.firstOrNull { it.tag==tag && it.id==ID }?.let { sbn -> val n=sbn.notification
                n.flags=n.flags or Notification.FLAG_ONLY_ALERT_ONCE;manager.notify(tag,ID,n) }
        } catch(_:Exception) { }
    }
    /** The person opened the app and an account (its code entered): "open SKAM" has done its job. */
    fun cancel(context:Context) {
        try {
            val manager=context.getSystemService(NotificationManager::class.java) ?: return
            manager.cancel(TAG,ID);manager.cancel(TAG,SUMMARY_ID)
            // Every chat's notice too.
            for(n in manager.activeNotifications)if(n.tag?.startsWith("$TAG:")==true)manager.cancel(n.tag,n.id)
            context.getSharedPreferences(COUNTS,Context.MODE_PRIVATE).edit().clear().apply()
        } catch(_:Exception) { /* nothing posted, nothing to do */ }
    }
    /** Links without the internet: a message from [peer] that came over the direct link while SKAM is out of sight - no server,
     * so no push - gets that chat's notice as a push without a preview would: one notice a chat, counting, under the group;
     * the sender's [name] (null: «Новое сообщение» from someone new), never the text. [account]: the open account's key (the
     * notice's «Ответить» / «Прочитано» serve it only). */
    fun linkNotice(context:Context,peer:String,name:String?,account:String?) {
        if(Build.VERSION.SDK_INT>=33 && ContextCompat.checkSelfPermission(context,android.Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)return
        val manager=context.getSystemService(NotificationManager::class.java) ?: return
        MessageSound.messages(context,manager)
        val notice=ChatNotice("d:$peer",name ?: context.getString(R.string.msg_new),
            if(name!=null)context.getString(R.string.msg_new) else context.getString(R.string.msg_from_new_peer),peer,name!=null,null,name,account)
        try {
            val tag=chatTag(notice.chat);val counts=context.getSharedPreferences(COUNTS,Context.MODE_PRIVATE)
            val extras=try { manager.activeNotifications.firstOrNull { it.tag==tag && it.id==ID }?.notification?.extras
                ?.takeIf { it.getBoolean(PREVIEW_EXTRA) } } catch(_:Exception) { null }
            val before=extras?.let { e -> e.getCharSequenceArray(NotificationCompat.EXTRA_TEXT_LINES)?.toList()
                ?: listOfNotNull(e.getCharSequence(NotificationCompat.EXTRA_TEXT)) }.orEmpty()
            val beforeIds=extras?.getStringArray(IDS_EXTRA)?.toList()?.takeIf { it.size==before.size } ?: before.map { "" }
            val count=counts.getInt(tag,0)+1;counts.edit().putInt(tag,count).apply()
            if(before.isNotEmpty()) {
                val lines=(before+notice.text).takeLast(LINES);val ids=(beforeIds+"").takeLast(LINES)
                manager.notify(tag,ID,notification(context,notice.title to lines.last().toString(),group=true,lines=lines,ids=ids,count=count,chat=notice,tag=tag))
            } else {
                val text=if(count<2)notice.text else context.getString(R.string.push_new_count,count)
                manager.notify(tag,ID,notification(context,notice.title to text,group=true,chat=notice,tag=tag))
            }
            manager.notify(TAG,SUMMARY_ID,NotificationCompat.Builder(context,CHANNEL).setSmallIcon(R.drawable.ic_stat_skam).setColor(tint(context))
                .setContentTitle("SKAM").setContentText(context.getString(R.string.msg_open_to_check)).setGroup(GROUP).setGroupSummary(true)
                .setAutoCancel(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(PendingIntent.getActivity(context,ID,openIntent(context),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
        } catch(_:SecurityException) {}
    }
    @JvmStatic fun receive(context:Context,data:Map<String,String>,foreground:Boolean) {
        val result=record(context,data)
        // Native malformed/unavailable push never downgrades to legacy decryption or JS.
        if(result!=Result.STORED || foreground)return
        if(Build.VERSION.SDK_INT>=33 && ContextCompat.checkSelfPermission(context,android.Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)return
        val manager=context.getSystemService(NotificationManager::class.java) ?: return
        MessageSound.messages(context,manager)
        val notice=try { data["box"]?.let { chatNotice(context,it) } } catch(_:Exception) { null }
        try {
            // Without a name this phone may show: the one generic notice, as before.
            if(notice==null) { manager.notify(TAG,ID,notification(context,null));return }
            // One notice a chat, counting its new messages, gathered under
            // one group in the shade. A direct chat with a person this phone has a name for shows the text the sender sealed
            // for this phone (when «Показывать текст сообщения» is on); otherwise «Новое сообщение» as before.
            val tag=chatTag(notice.chat);val counts=context.getSharedPreferences(COUNTS,Context.MODE_PRIVATE)
            // Review 2026-10-25: a malformed preview never costs the wake; a library that fails to load never the service.
            val preview=if(notice.named && notice.from!=null)data["pv"]?.takeIf { PREVIEW.matches(it) }?.let { pv ->
                try { NativePushNames.openPreview(context,pv,notice.from,notice.group) } catch(_:Throwable) { null } } else null
            if(preview!=null) {
                // Each preview once: the server may hand an old one with a new wake (it cannot make one).
                val seen=context.getSharedPreferences(SEEN,Context.MODE_PRIVATE)
                val mark=digest("${notice.from}|${preview.id}|${preview.rev}|${preview.kind}")
                val now=System.currentTimeMillis()
                // Each entry "<when>:<mark>"; older than a preview may be, it goes.
                val known=seen.getStringSet("seen",null).orEmpty().mapNotNull { e -> e.substringBefore(':').toLongOrNull()?.let { it to e.substringAfter(':') } }
                    .filter { (at,_) -> now-at in 0..(86_400_000L+10*60_000L) }
                if(known.any { it.second==mark })return
                seen.edit().putStringSet("seen",(known.sortedBy { it.first }.takeLast(499)+(now to mark)).map { "${it.first}:${it.second}" }.toSet()).apply()
            }
            // The lines already in the shade for this chat (the system keeps them; nothing is written here).
            val extras=try { manager.activeNotifications.firstOrNull { it.tag==tag && it.id==ID }?.notification?.extras
                ?.takeIf { it.getBoolean(PREVIEW_EXTRA) } } catch(_:Exception) { null }
            val before=extras?.let { e -> e.getCharSequenceArray(NotificationCompat.EXTRA_TEXT_LINES)?.toList()
                ?: listOfNotNull(e.getCharSequence(NotificationCompat.EXTRA_TEXT)) }.orEmpty()
            val beforeIds=extras?.getStringArray(IDS_EXTRA)?.toList()?.takeIf { it.size==before.size } ?: before.map { "" }
            // A group's step no person waits for (a moderator's removal, a cleared history, a pot): no notice at all.
            if(preview?.kind=="quiet")return
            // A message changed or removed: its line is changed or goes, silently; nothing else of the notice moves.
            if(preview!=null && (preview.kind=="edit" || preview.kind=="delete")) {
                val at=beforeIds.indexOf(digest("${preview.from}|${preview.id}"));if(at<0)return
                val lines=before.toMutableList();val ids=beforeIds.toMutableList()
                val count=counts.getInt(tag,1)
                if(preview.kind=="delete") { lines.removeAt(at);ids.removeAt(at) }
                else lines[at]=inGroup(context,notice,com.skammessenger.ratchet.PushPreviewWire.line(preview.text) ?: context.getString(R.string.msg_new))
                if(lines.isEmpty()) { manager.cancel(tag,ID);counts.edit().remove(tag).apply();return }
                val left=if(preview.kind=="delete")(count-1).coerceAtLeast(lines.size) else count
                counts.edit().putInt(tag,left).apply()
                manager.notify(tag,ID,notification(context,notice.title to lines.last().toString(),group=true,lines=lines,ids=ids,count=left,silent=true,chat=notice,tag=tag))
                return
            }
            val count=counts.getInt(tag,0)+1;counts.edit().putInt(tag,count).apply()
            val line=preview?.let { previewLine(context,it) }?.let { inGroup(context,notice,it) }
            if(line!=null || before.isNotEmpty()) {
                val lines=(before+(line ?: notice.text)).takeLast(LINES)
                val ids=(beforeIds+(if(line!=null)digest("${preview!!.from}|${preview.id}") else "")).takeLast(LINES)
                manager.notify(tag,ID,notification(context,notice.title to lines.last().toString(),group=true,lines=lines,ids=ids,count=count,chat=notice,tag=tag))
            } else {
                val text=if(count<2)notice.text else context.getString(R.string.push_new_count,count)
                manager.notify(tag,ID,notification(context,notice.title to text,group=true,chat=notice,tag=tag))
            }
            manager.notify(TAG,SUMMARY_ID,NotificationCompat.Builder(context,CHANNEL).setSmallIcon(R.drawable.ic_stat_skam).setColor(tint(context))
                .setContentTitle("SKAM").setContentText(context.getString(R.string.msg_open_to_check)).setGroup(GROUP).setGroupSummary(true)
                .setAutoCancel(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(PendingIntent.getActivity(context,ID,openIntent(context),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
        } catch(_:SecurityException) { /* No permission is not a storage receipt failure. */ }
    }
}
