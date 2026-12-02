package com.skammessenger

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.SoundPool
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings

/** SKAM's own sound for a new message and a news post - res/raw/skam_message
 * (Pixabay «notification-1» 269296, its silence trimmed, levelled to -1 dB). A channel's sound cannot change once it
 * is made, so the messages are on «messages_v2» now and the news on «skam_news_v2»; the old channel goes, and what its
 * owner chose there comes along: a channel turned off stays off, a lower importance stays, a sound of their own or
 * «none» stays, and so do the vibration, the badge and the lock screen. Android 7 has no channels: the notice itself
 * carries the sound ([uri]). Any thread. */
object MessageSound {
    const val MESSAGES = "messages_v2"
    const val NEWS = "skam_news_v2"
    private const val OLD_MESSAGES = "messages"
    private const val OLD_NEWS = "skam_news"

    @JvmStatic fun uri(context: Context): Uri =
        Uri.parse("android.resource://${context.packageName}/${R.raw.skam_message}")

    /** The same sound inside SKAM in front - a new message in a chat not on screen (it was two synthesized beeps).
     * At the notification-event volume, silent in silent mode as
     * before. Any thread; never throws. */
    @JvmStatic fun play(context: Context) {
        runCatching {
            val player = MediaPlayer()
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            context.resources.openRawResourceFd(R.raw.skam_message).use { fd -> player.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length) }
            player.setOnPreparedListener { it.start() }
            player.setOnCompletionListener { it.release() }
            player.setOnErrorListener { mp, _, _ -> mp.release(); true }
            player.prepareAsync()
        }
    }

    /** The chat's own sounds - a message sent
     * (res/raw/chat_send: Pixabay «Soft pop SFX», OxidVideos 433612) and one coming into the chat on screen
     * (res/raw/chat_receive: Pixabay «Happy Pop 1», floraphonic 185286), both trimmed and levelled. Short, so a SoundPool
     * keeps them loaded. Quiet in the silent and vibrate modes (the ringer is asked); one coming-in sound in 0.7 s at most
     * (several messages at once sound once). Main thread; never throws. */
    private var pool: SoundPool? = null
    private var sendSound = 0
    private var receiveSound = 0
    private var pending = 0
    private var receivedAt = 0L

    @JvmStatic fun chat(context: Context, sent: Boolean) {
        runCatching {
            if (context.getSystemService(AudioManager::class.java)?.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
            if (!sent) {
                val now = SystemClock.elapsedRealtime()
                if (now - receivedAt < 700) return
                receivedAt = now
            }
            val p = pool ?: SoundPool.Builder().setMaxStreams(2).setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .build().also { made ->
                    pool = made
                    // The first sound plays when it is loaded (a SoundPool plays nothing before).
                    made.setOnLoadCompleteListener { sp, sample, status -> if (status == 0 && sample == pending) { pending = 0; sp.play(sample, 1f, 1f, 1, 0, 1f) } }
                    sendSound = made.load(context.applicationContext, R.raw.chat_send, 1)
                    receiveSound = made.load(context.applicationContext, R.raw.chat_receive, 1)
                }
            val sample = if (sent) sendSound else receiveSound
            if (p.play(sample, 1f, 1f, 1, 0, 1f) == 0) pending = sample
        }
    }

    /** The message channel, made (or carried over from «messages») if missing. */
    @JvmStatic fun messages(context: Context, manager: NotificationManager): String =
        ensure(context, manager, MESSAGES, OLD_MESSAGES, R.string.msg_channel, NotificationManager.IMPORTANCE_HIGH)

    /** The news channel, made (or carried over from «skam_news») if missing. */
    @JvmStatic fun news(context: Context, manager: NotificationManager): String =
        ensure(context, manager, NEWS, OLD_NEWS, R.string.channel_news_notices, NotificationManager.IMPORTANCE_DEFAULT)

    private fun ensure(context: Context, manager: NotificationManager, id: String, oldId: String, name: Int, importance: Int): String {
        if (Build.VERSION.SDK_INT < 26 || manager.getNotificationChannel(id) != null) return id
        val old = manager.getNotificationChannel(oldId)
        val chosen = old?.importance?.takeIf { it != NotificationManager.IMPORTANCE_UNSPECIFIED } ?: importance
        val channel = NotificationChannel(id, context.getString(name), chosen)
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        // The old channel's own sound: none (silenced) or one the person picked stays; the phone's default becomes SKAM's.
        val sound = when {
            old == null -> uri(context)
            old.sound == null -> null
            old.sound == Settings.System.DEFAULT_NOTIFICATION_URI -> uri(context)
            else -> old.sound
        }
        channel.setSound(sound, attributes)
        if (old != null) {
            channel.enableVibration(old.shouldVibrate())
            channel.setShowBadge(old.canShowBadge())
            channel.lockscreenVisibility = old.lockscreenVisibility
        }
        manager.createNotificationChannel(channel)
        if (old != null) runCatching { manager.deleteNotificationChannel(oldId) }
        return id
    }
}
