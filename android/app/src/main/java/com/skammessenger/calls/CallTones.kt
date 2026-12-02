package com.skammessenger.calls

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper

/** The connection signals of a call natively (the page's notifications.js beeps, the same pitches): lost (falling, again
 * every 1.4 s until it stops), back (a short rise), dropped (low, down). Played on the call's own voice stream. Main thread. */
internal class CallTones {
    private val main=Handler(Looper.getMainLooper())
    private val worker=java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r,"SKAM-CallTones").apply { isDaemon=true } }
    private var repeat:Runnable?=null
    /** [beeps]: (start s, Hz, length s, volume) as notifications.js beep(). */
    private fun play(vararg beeps:DoubleArray)=play(AudioAttributes.USAGE_VOICE_COMMUNICATION,*beeps)
    /** [usage]: a call's tones go with the call; a message's beep is a notification (the speaker, not the earpiece). */
    private fun play(usage:Int,vararg beeps:DoubleArray) {
        runCatching { worker.execute {
            val rate=16_000;val end=beeps.maxOf { it[0]+it[2] };val n=(end*rate).toInt()+rate/50
            val pcm=ShortArray(n)
            for(b in beeps) {
                val from=(b[0]*rate).toInt();val len=(b[2]*rate).toInt()
                for(i in 0 until len) {
                    // A quick rise and an exponential fall, as the page's gain envelope.
                    val t=i.toDouble()/rate;val env=minOf(1.0,t/0.01)*Math.exp(-4.0*t/b[2])
                    val v=(Math.sin(2*Math.PI*b[1]*t)*env*b[3]*32767*2).toInt()
                    val k=from+i;if(k<n)pcm[k]=(pcm[k]+v).coerceIn(-32767,32767).toShort()
                }
            }
            runCatching {
                val track=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size*2).build()
                track.write(pcm,0,pcm.size);track.play()
                main.postDelayed({ runCatching { track.release() } },(end*1000).toLong()+300)
            }
        } }
    }
    fun play(kind:String) {
        when(kind) {
            "reconnect" -> { if(repeat!=null)return
                val tone=object:Runnable { override fun run() {
                    play(doubleArrayOf(0.0,620.0,.18,.13),doubleArrayOf(.2,430.0,.22,.13));main.postDelayed(this,1400) } }
                repeat=tone;tone.run() }
            "reconnect-stop" -> stop()
            "reconnected" -> { stop();play(doubleArrayOf(0.0,660.0,.12,.14),doubleArrayOf(.1,990.0,.16,.14)) }
            "dropped" -> { stop();play(doubleArrayOf(0.0,480.0,.22,.15),doubleArrayOf(.2,300.0,.4,.15)) }
            // A new message in the app (notifications.js playMessageTone): two short rising beeps.
            "message" -> play(AudioAttributes.USAGE_NOTIFICATION_EVENT,doubleArrayOf(0.0,880.0,.12,.16),doubleArrayOf(.09,1180.0,.14,.16))
        }
    }
    private fun stop() { repeat?.let { main.removeCallbacks(it) };repeat=null }
    fun close() { stop();worker.shutdown() }
}
