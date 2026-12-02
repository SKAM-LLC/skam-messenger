package com.skammessenger.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock

/**
 * how near each phone met over the link is. Nearby says nothing of it, so while the link runs this phone sends a small BLE
 * advertisement of its link name (SKAM's own service id, the 6 bytes of the random name it already advertises over Nearby this
 * run, so it tells nobody anything new) and listens for the others'. Each name's signal strength, smoothed, is 1-4 bars; a
 * name not heard for [HEARD_MS] has none. Main thread.
 */
internal object LinkSignal {
    private val SERVICE:ParcelUuid=ParcelUuid.fromString("6b9f3a52-5c1e-4b8e-9d0a-5c4b8f1e7a31")
    private const val HEARD_MS=12_000L
    private val main=Handler(Looper.getMainLooper())
    private class Heard(var dbm:Double,var at:Long)
    private val heard=HashMap<String,Heard>()
    private val shown=HashMap<String,Int?>()
    private var beacon:AdvertiseCallback?=null
    private var listening:ScanCallback?=null
    private var context:Context?=null
    /** Names not heard a while lose their bars (the chat header is told). */
    private val tick=object:Runnable { override fun run() { if(context==null)return;tell();main.postDelayed(this,4_000) } }

    /** Main: the beacon of [name] and the listening, again from the start (a new run, or the radios came back). */
    @SuppressLint("MissingPermission")
    fun start(context:Context,name:String) {
        stop(context)
        val bytes=bytesOf(name) ?: return
        val adapter=(context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return
        if(!adapter.isEnabled)return
        this.context=context.applicationContext
        runCatching {
            val callback=object:AdvertiseCallback() { override fun onStartFailure(errorCode:Int) { android.util.Log.i("SKAMLINK","signal beacon failed: $errorCode") } }
            adapter.bluetoothLeAdvertiser?.startAdvertising(AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).setConnectable(false).build(),
                AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false).addServiceData(SERVICE,bytes).build(),callback)
            beacon=callback
        }.onFailure { android.util.Log.i("SKAMLINK","signal beacon: ${it.javaClass.simpleName}") }
        runCatching {
            val callback=object:ScanCallback() {
                override fun onScanResult(callbackType:Int,result:ScanResult) { heardFrom(result) }
                override fun onBatchScanResults(results:MutableList<ScanResult>) { results.forEach { heardFrom(it) } }
                override fun onScanFailed(errorCode:Int) { android.util.Log.i("SKAMLINK","signal listening failed: $errorCode") }
            }
            adapter.bluetoothLeScanner?.startScan(listOf(ScanFilter.Builder().setServiceData(SERVICE,ByteArray(0),ByteArray(0)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(),callback)
            listening=callback
        }.onFailure { android.util.Log.i("SKAMLINK","signal listening: ${it.javaClass.simpleName}") }
        main.removeCallbacks(tick);main.postDelayed(tick,4_000)
    }
    @SuppressLint("MissingPermission")
    fun stop(context:Context) {
        val adapter=(context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        beacon?.let { b -> runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(b) } };beacon=null
        listening?.let { l -> runCatching { adapter?.bluetoothLeScanner?.stopScan(l) } };listening=null
        main.removeCallbacks(tick);this.context=null
        heard.clear();if(shown.values.any { it!=null }) { shown.clear();LinkCourier.changed() } else shown.clear()
    }
    /** 1-4 bars for [name]'s phone (null: not heard lately). Near the phone (-62 dBm and up) 4; a room away 2-3; at the edge 1. */
    fun bars(name:String):Int? {
        val h=heard[name] ?: return null
        if(SystemClock.elapsedRealtime()-h.at>HEARD_MS)return null
        return when { h.dbm>=-62 -> 4;h.dbm>=-72 -> 3;h.dbm>=-82 -> 2;else -> 1 }
    }
    private fun heardFrom(result:ScanResult) {
        val data=result.scanRecord?.getServiceData(SERVICE) ?: return
        if(data.size!=6)return
        val name=data.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val rssi=result.rssi.toDouble();val at=SystemClock.elapsedRealtime()
        main.post {
            if(context==null)return@post
            val h=heard[name]
            // Smoothed: one reading jumps by 10 dB and more.
            if(h==null || at-h.at>HEARD_MS)heard[name]=Heard(rssi,at) else { h.dbm=h.dbm*0.75+rssi*0.25;h.at=at }
            if(heard.size>64)heard.keys.firstOrNull()?.let { heard.remove(it) }
            tell()
        }
    }
    /** The chat header is told when some name's bars changed. */
    private fun tell() {
        var changed=false
        for(name in (heard.keys+shown.keys).toSet()) { val b=bars(name);if(shown[name]!=b) { shown[name]=b;changed=true } }
        if(changed)LinkCourier.changed()
    }
    private fun bytesOf(name:String):ByteArray? {
        if(!Regex("[0-9a-f]{12}").matches(name))return null
        return ByteArray(6) { name.substring(it*2,it*2+2).toInt(16).toByte() }
    }
}
