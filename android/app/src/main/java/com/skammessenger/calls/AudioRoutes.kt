package com.skammessenger.calls

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/** Where a call's or a voice channel's sound goes - the phone's earpiece, its loudspeaker, a Bluetooth
 * headset or wired headphones. A headset is taken as soon as it is there (at the start and when it comes during the talk);
 * when the one in use goes, the sound falls back. Any thread (the audio service is thread safe); the watch calls back on Main. */
internal object AudioRoutes {
    enum class Kind { EARPIECE, SPEAKER, BLUETOOTH, WIRED }
    data class Route(val kind:Kind,val name:String?)

    private val BLUETOOTH_TYPES=setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)+(if(Build.VERSION.SDK_INT>=31)setOf(AudioDeviceInfo.TYPE_BLE_HEADSET) else emptySet())
    private val WIRED_TYPES=setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET,AudioDeviceInfo.TYPE_WIRED_HEADPHONES,AudioDeviceInfo.TYPE_USB_HEADSET)
    private fun kindOf(type:Int)=when(type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> Kind.EARPIECE
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> Kind.SPEAKER
        in BLUETOOTH_TYPES -> Kind.BLUETOOTH
        in WIRED_TYPES -> Kind.WIRED
        else -> null
    }
    private fun audio(context:Context)=context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /** The routes there are now: the earpiece (not with wired headphones in), the loudspeaker, then each headset. */
    fun routes(context:Context):List<Route> {
        val am=audio(context) ?: return emptyList()
        val out=LinkedHashMap<Kind,Route>()
        if(Build.VERSION.SDK_INT>=31) {
            for(d in am.availableCommunicationDevices) { val k=kindOf(d.type) ?: continue;if(k !in out)out[k]=Route(k,d.productName?.toString()?.takeIf { it.isNotBlank() }) }
        } else {
            val outputs=am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val wired=outputs.any { it.type in WIRED_TYPES }
            if(!wired)out[Kind.EARPIECE]=Route(Kind.EARPIECE,null)
            out[Kind.SPEAKER]=Route(Kind.SPEAKER,null)
            outputs.firstOrNull { it.type==AudioDeviceInfo.TYPE_BLUETOOTH_SCO }?.let { out[Kind.BLUETOOTH]=Route(Kind.BLUETOOTH,it.productName?.toString()) }
            if(wired)out[Kind.WIRED]=Route(Kind.WIRED,null)
        }
        return listOf(Kind.EARPIECE,Kind.SPEAKER,Kind.BLUETOOTH,Kind.WIRED).mapNotNull { out[it] }
    }
    fun headset(context:Context)=routes(context).any { it.kind==Kind.BLUETOOTH || it.kind==Kind.WIRED }

    /** Where the sound goes now (null: it cannot be told). */
    fun current(context:Context):Kind? {
        val am=audio(context) ?: return null
        if(Build.VERSION.SDK_INT>=31)return am.communicationDevice?.let { kindOf(it.type) }
        @Suppress("DEPRECATION")
        return when {
            am.isBluetoothScoOn -> Kind.BLUETOOTH
            am.isSpeakerphoneOn -> Kind.SPEAKER
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in WIRED_TYPES } -> Kind.WIRED
            else -> Kind.EARPIECE
        }
    }

    /** The last route chosen (review 2026-10-25: Android applies a communication device a moment later, so the speaker
     * going off returns to this one, not to what is reported meanwhile). */
    @Volatile private var chosen:Kind?=null
    /** The sound to [kind]; true when it went there. The previous device is let go first (Android 12+ keeps it otherwise). */
    fun select(context:Context,kind:Kind):Boolean {
        chosen=kind
        val am=audio(context) ?: return false
        if(Build.VERSION.SDK_INT>=31) {
            val target=am.availableCommunicationDevices.firstOrNull { kindOf(it.type)==kind } ?: return false
            am.clearCommunicationDevice()
            return am.setCommunicationDevice(target)
        }
        @Suppress("DEPRECATION")
        when(kind) {
            Kind.BLUETOOTH -> { am.isSpeakerphoneOn=false;am.startBluetoothSco();am.isBluetoothScoOn=true }
            Kind.SPEAKER -> { if(am.isBluetoothScoOn) { am.isBluetoothScoOn=false;am.stopBluetoothSco() };am.isSpeakerphoneOn=true }
            Kind.EARPIECE,Kind.WIRED -> { if(am.isBluetoothScoOn) { am.isBluetoothScoOn=false;am.stopBluetoothSco() };am.isSpeakerphoneOn=false }
        }
        return current(context)==kind || kind==Kind.WIRED
    }
    /** The route a talk starts on: a Bluetooth headset, else wired headphones, else the loudspeaker ([speaker]: a voice
     * channel) or the earpiece. */
    fun preferred(context:Context,speaker:Boolean):Kind {
        val kinds=routes(context).map { it.kind }
        return when {
            Kind.BLUETOOTH in kinds -> Kind.BLUETOOTH
            Kind.WIRED in kinds -> Kind.WIRED
            speaker || Kind.EARPIECE !in kinds -> Kind.SPEAKER
            else -> Kind.EARPIECE
        }
    }
    fun applyPreferred(context:Context,speaker:Boolean):Boolean = select(context,preferred(context,speaker))
    /** The loudspeaker on, or off to the headset in use or there (else the earpiece). */
    fun setSpeaker(context:Context,on:Boolean):Boolean {
        if(on)return select(context,Kind.SPEAKER)
        val now=chosen?.takeIf { it!=Kind.SPEAKER } ?: current(context)
        return select(context,if(now!=null && now!=Kind.SPEAKER && routes(context).any { it.kind==now })now else preferred(context,false))
    }
    /** Lets the communication device go (the talk ended). */
    fun release(context:Context) {
        chosen=null
        val am=audio(context) ?: return
        if(Build.VERSION.SDK_INT>=31) { am.clearCommunicationDevice();return }
        @Suppress("DEPRECATION")
        run { if(am.isBluetoothScoOn) { am.isBluetoothScoOn=false;am.stopBluetoothSco() };am.isSpeakerphoneOn=false }
    }

    /** While a talk goes on: a headset that comes is taken; when the device in use goes, the sound goes to [fallback]'s
     * choice ([speaker] or not). [changed] hears every change (Main). The returned function stops it. */
    fun follow(context:Context,speaker:()->Boolean,changed:()->Unit={}):()->Unit {
        val am=audio(context) ?: return {}
        val main=Handler(Looper.getMainLooper())
        var used=current(context)
        val callback=object:AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added:Array<out AudioDeviceInfo>?) {
                val headset=added.orEmpty().mapNotNull { kindOf(it.type) }.firstOrNull { it==Kind.BLUETOOTH || it==Kind.WIRED }
                // SCO comes a moment after the headset connects: looked at again shortly.
                if(headset!=null)main.postDelayed({ if(select(context,preferred(context,speaker())))used=current(context);changed() },400)
                else changed()
            }
            override fun onAudioDevicesRemoved(removed:Array<out AudioDeviceInfo>?) {
                main.postDelayed({
                    val now=current(context)
                    if(now==null || routes(context).none { it.kind==now } || (used!=null && routes(context).none { it.kind==used }))
                        select(context,preferred(context,speaker()))
                    used=current(context);changed()
                },250)
            }
        }
        am.registerAudioDeviceCallback(callback,main)
        return { runCatching { am.unregisterAudioDeviceCallback(callback) };main.removeCallbacksAndMessages(null) }
    }
}
