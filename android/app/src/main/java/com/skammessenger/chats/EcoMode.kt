package com.skammessenger.chats

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import java.util.concurrent.CopyOnWriteArrayList

/** The animations are never turned off for good: an eco mode instead, with its own item in
 * the settings, never turned on by force; at 15 % SKAM offers it at the bottom of the screen, and «Включить» turns it on at
 * once and ticks «Включать автоматически»). With the automatic switch on, at or below the chosen charge (15 % unless changed)
 * and while the phone is not charging, SKAM moves nothing: no screen slides (Motion), no moving avatar frames, no shimmer.
 * A setting of this phone, not of an account; every SKAM process (the wallet's too) reads it. */
internal object EcoMode {
    /** The slider's charges, in percent. */
    const val MIN=5
    const val MAX=50
    const val STEP=5
    private const val PREFS="skam_eco"
    private const val AUTO="auto"
    private const val THRESHOLD="threshold"
    private const val OFFERED="offered"
    private const val DEFAULT=15

    /** Animations are off now (automatic on, the battery at or below the threshold, not charging). Any thread. */
    @Volatile var active=false
        private set
    /** The last battery charge seen, in percent (-1: not read yet), and whether it charges. */
    @Volatile var level=-1
        private set
    @Volatile var charging=false
        private set
    private var watching=false
    private val listeners=CopyOnWriteArrayList<(Boolean)->Unit>()
    private val battery=CopyOnWriteArrayList<()->Unit>()
    private val receiver=object:BroadcastReceiver() {
        override fun onReceive(context:Context,intent:Intent) { read(context,intent) }
    }
    private fun prefs(context:Context)=context.applicationContext.getSharedPreferences(PREFS,Context.MODE_PRIVATE)

    fun auto(context:Context):Boolean=prefs(context).getBoolean(AUTO,false)
    fun setAuto(context:Context,on:Boolean) { prefs(context).edit().putBoolean(AUTO,on).apply();refresh(context) }
    fun threshold(context:Context):Int=prefs(context).getInt(THRESHOLD,DEFAULT).takeIf { it in MIN..MAX && it%STEP==0 } ?: DEFAULT
    fun setThreshold(context:Context,value:Int) {
        if(value !in MIN..MAX || value%STEP!=0)return
        prefs(context).edit().putInt(THRESHOLD,value).apply();refresh(context)
    }
    /** The bottom offer is due: automatic off, the charge at or below the threshold, not charging, not offered since the
     * battery last went above it or charged. */
    fun offerDue(context:Context):Boolean = !auto(context) && !prefs(context).getBoolean(OFFERED,false) &&
        level in 0..threshold(context) && !charging
    fun markOffered(context:Context) { prefs(context).edit().putBoolean(OFFERED,true).apply() }
    /** «Включить» in the offer: on at once, and «Включать автоматически» ticked. */
    fun accept(context:Context) { prefs(context).edit().putBoolean(AUTO,true).putBoolean(OFFERED,true).apply();refresh(context) }

    /** Main: the battery is followed from now on in this process (its sticky state read at once). */
    fun watch(context:Context) {
        if(watching) { refresh(context);return }
        watching=true
        val app=context.applicationContext
        val now=runCatching { ContextCompat.registerReceiver(app,receiver,IntentFilter(Intent.ACTION_BATTERY_CHANGED),ContextCompat.RECEIVER_NOT_EXPORTED) }.getOrNull()
        if(now!=null)read(app,now) else refresh(app)
    }
    /** The battery's state read once. */
    fun refresh(context:Context) {
        val sticky=runCatching { context.applicationContext.registerReceiver(null,IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        if(sticky!=null)read(context,sticky) else decide(context)
    }
    /** Called on Main whenever [active] changes, until the returned handle is closed. */
    fun listen(change:(Boolean)->Unit):java.io.Closeable { listeners.add(change);return java.io.Closeable { listeners.remove(change) } }
    /** Called on Main at every battery reading (the offer looks then), until the returned handle is closed. */
    fun onBattery(read:()->Unit):java.io.Closeable { battery.add(read);return java.io.Closeable { battery.remove(read) } }

    private fun read(context:Context,intent:Intent) {
        val raw=intent.getIntExtra(BatteryManager.EXTRA_LEVEL,-1);val scale=intent.getIntExtra(BatteryManager.EXTRA_SCALE,100)
        if(raw>=0 && scale>0)level=raw*100/scale
        val status=intent.getIntExtra(BatteryManager.EXTRA_STATUS,-1)
        charging=status==BatteryManager.BATTERY_STATUS_CHARGING || status==BatteryManager.BATTERY_STATUS_FULL ||
            intent.getIntExtra(BatteryManager.EXTRA_PLUGGED,0)!=0
        // Charging, or above the threshold again: the next fall to it is offered again.
        if((charging || level>threshold(context)) && prefs(context).getBoolean(OFFERED,false))prefs(context).edit().putBoolean(OFFERED,false).apply()
        decide(context)
        for(b in battery)runCatching { b() }
    }
    private fun decide(context:Context) {
        val now=auto(context) && level in 0..threshold(context) && !charging
        if(now==active)return
        active=now
        for(l in listeners)runCatching { l(now) }
    }
}
