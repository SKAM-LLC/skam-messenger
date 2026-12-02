package com.skammessenger.chats

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.random.Random

/** The grenades' sounds, made as the preview's WebAudio made them (a clink on a bounce, the smoke's hiss, the bangs and the
 * flash's ringing) and played at the media volume, like calls/CallTones.kt plays its beeps. */
internal object NadeSound {
    private const val RATE=22050
    private val main=Handler(Looper.getMainLooper())
    private val worker=java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r,"skam-nades-sound").apply { isDaemon=true } }
    private const val LP=0;private const val HP=1;private const val BP=2
    /** An RBJ biquad, the filter WebAudio's BiquadFilterNode is. */
    private class Biquad(type:Int=LP,f:Double=1000.0,q:Double=.707) {
        private var b0=0.0;private var b1=0.0;private var b2=0.0;private var a1=0.0;private var a2=0.0
        private var x1=0.0;private var x2=0.0;private var y1=0.0;private var y2=0.0
        init { set(type,f,q) }
        fun set(type:Int,f:Double,q:Double) {
            val w=2*PI*f/RATE;val cs=cos(w);val al=sin(w)/(2*q)
            when(type) { LP -> { b0=(1-cs)/2;b1=1-cs;b2=(1-cs)/2 };HP -> { b0=(1+cs)/2;b1=-(1+cs);b2=(1+cs)/2 };else -> { b0=al;b1=0.0;b2=-al } }
            val a0=1+al;b0/=a0;b1/=a0;b2/=a0;a1=-2*cs/a0;a2=(1-al)/a0
        }
        fun run(x:Double):Double { val y=b0*x+b1*x1+b2*x2-a1*y1-a2*y2;x2=x1;x1=x;y2=y1;y1=y;return y }
    }
    private fun rnd()=Random.nextDouble()*2-1
    /** exponentialRampToValueAtTime from 0.0001 to [peak] over [att], then back over [dec]. */
    private fun env(t:Double,peak:Double,att:Double,dec:Double)=if(t<att)1e-4*Math.pow(peak/1e-4,t/att) else peak*Math.pow(1e-4/peak,min(1.0,(t-att)/dec))
    private fun sweep(f0:Double,f1:Double,t:Double,over:Double)=f0*Math.pow(f1/f0,min(1.0,t/over))

    fun clink()=play(.2) { o ->
        val f=2100+Random.nextDouble()*700;var ph=0.0
        for(i in o.indices) { val t=i.toDouble()/RATE;ph+=f/RATE;val p=ph-floor(ph);o[i]+=(1-4*abs(p-.5))*env(t,.12,.002,.12) }
        val hp=Biquad(HP,3000.0)
        for(i in 0 until (.05*RATE).toInt()) o[i]+=hp.run(rnd())*env(i.toDouble()/RATE,.08,.001,.04)
    }
    fun hiss(len:Double=2.6)=play(len) { o ->
        val bp=Biquad(BP,3800.0,.6)
        for(i in o.indices) { val t=i.toDouble()/RATE
            val g=if(t<.08).22*t/.08 else if(t<len*.6).22 else maxOf(0.0,.22*(1-(t-len*.6)/(len*.4)));o[i]+=bp.run(rnd())*g }
    }
    fun bang(big:Boolean)=play(if(big)2.6 else .8) { o ->
        val lp=Biquad();val f0=if(big)2400.0 else 6000.0;val f1=if(big)110.0 else 900.0;val ft=if(big)1.6 else .3
        val peak=if(big).95 else .7;val dec=if(big)2.2 else .35
        for(i in 0 until min(o.size,((if(big)2.6 else .5)*RATE).toInt())) { val t=i.toDouble()/RATE
            if(i%32==0)lp.set(LP,sweep(f0,f1,t,ft),.707);o[i]+=lp.run(rnd())*env(t,peak,.004,dec) }
        val s0=if(big)70.0 else 120.0;val bodyPeak=if(big).9 else .4;var ph=0.0
        for(i in 0 until min(o.size,(.8*RATE).toInt())) { val t=i.toDouble()/RATE;ph+=sweep(s0,30.0,t,.6)/RATE;o[i]+=sin(2*PI*ph)*env(t,bodyPeak,.004,.7) }
        if(big)repeat(14) {
            val s=((.25+Random.nextDouble()*1.6)*RATE).toInt();val pk=.1+Random.nextDouble()*.12;val hp=Biquad(HP,2500.0)
            for(j in 0 until (.03*RATE).toInt()) { if(s+j>=o.size)break;o[s+j]+=hp.run(rnd())*env(j.toDouble()/RATE,pk,.001,.025) }
        }
    }
    fun ring()=play(4.3) { o ->
        for(i in o.indices) { val t=i.toDouble()/RATE
            val g=if(t<.05).09*t/.05 else if(t<1.2).09 else maxOf(0.0,.09*(1-(t-1.2)/3.0));o[i]+=sin(2*PI*3400*t)*g }
    }
    /** The grenades are silent until the sounds are asked back. */
    @Volatile var on=false
    private fun play(seconds:Double,fill:(DoubleArray)->Unit) {
        if(!on)return
        runCatching { worker.execute { runCatching {
            val o=DoubleArray((seconds*RATE).toInt()+RATE/50);fill(o)
            val pcm=ShortArray(o.size) { (tanh(o[it])*32000).toInt().toShort() }
            val track=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size*2).build()
            track.write(pcm,0,pcm.size);track.play()
            main.postDelayed({ runCatching { track.release() } },(seconds*1000).toLong()+300)
        } } }
    }
}
