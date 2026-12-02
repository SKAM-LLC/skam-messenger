package com.skammessenger.link

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Beside Nearby, SKAM's own channels for the contacts whose way is «Только Bluetooth» or «Только Wi-Fi» -
 * Nearby moves a connection to Wi-Fi Direct by itself, and «Только Bluetooth» held only by asking it again and again.
 *  - [BleChannel] (Android 10+): BLE advertising with this run's random name and an L2CAP port, a connection-oriented L2CAP
 *  channel to it - no pairing, no «make visible» prompt, Bluetooth only;
 *  - [LanChannel]: a shared network (a router without the internet, a phone's hotspot): mDNS (NSD) and TCP, Wi-Fi only.
 * Their endpoints are named "b:…" and "w:…" (Nearby's never hold a colon) and carry LinkSession's frames as Nearby's do,
 * each connection sealed by its own one-time keys (StreamLink). Who is on the other end is still LinkSession's business:
 * the pair's proof, bound to the connection's token. Listener calls on the main thread, as Nearby's.
 */
internal object LinkChannels {
    private val main=Handler(Looper.getMainLooper())
    private val ble=BleChannel()
    private val lan=LanChannel()
    @Volatile private var context:Context?=null
    @Volatile private var listener:NearbyLink.Listener?=null
    @Volatile private var bleWanted=false
    @Volatile private var lanWanted=false

    fun isNearby(endpoint:String)=!endpoint.contains(':')
    private fun own(endpoint:String):OwnChannel? = when { endpoint.startsWith(ble.prefix)->ble;endpoint.startsWith(lan.prefix)->lan;else->null }

    /** Nearby and, when some contact's way needs them, the own channels; [events] hears all of them. Main. */
    fun start(context:Context,events:NearbyLink.Listener) {
        this.context=context.applicationContext;listener=events
        NearbyLink.start(context,events)
        apply()
    }
    fun stop(context:Context) {
        NearbyLink.stop(context)
        ble.stop();lan.stop()
        listener=null;this.context=null
    }
    /** Which own channels run: «Только Bluetooth» for some contact - Bluetooth's, «Только Wi-Fi» - the network's. Main. */
    fun want(bluetooth:Boolean,wifi:Boolean) { bleWanted=bluetooth;lanWanted=wifi;main.post { apply() } }
    private fun apply() {
        val ctx=context ?: return;val events=listener ?: return
        if(bleWanted)ble.start(ctx,events) else ble.stop()
        if(lanWanted)lan.start(ctx,events) else lan.stop()
    }
    /** [bytes] to each of [to]; how many took it. Any thread. */
    fun send(context:Context,bytes:ByteArray,to:Collection<String>):Int {
        val nearby=to.filter(::isNearby)
        var n=if(nearby.isEmpty())0 else NearbyLink.send(context,bytes,nearby)
        for(endpoint in to) own(endpoint)?.let { if(it.send(endpoint,bytes))n++ }
        return n
    }
    /** The medium's quality as Nearby gives it: 3 Wi-Fi, below it Bluetooth. */
    fun quality(endpoint:String):Int = own(endpoint)?.quality ?: NearbyLink.quality(endpoint)
    /** The name the endpoint advertises (LinkSignal's bars): Nearby's only. */
    fun nameOf(endpoint:String):String? = if(isNearby(endpoint))NearbyLink.nameOf(endpoint) else null
    fun disconnect(context:Context,endpoint:String,shun:Boolean) {
        val o=own(endpoint);if(o!=null)o.disconnect(endpoint) else NearbyLink.disconnect(context,endpoint,shun)
    }
    /** A device met again under a new endpoint: the old one goes. */
    fun stale(context:Context,endpoint:String) {
        val o=own(endpoint);if(o!=null)o.disconnect(endpoint) else NearbyLink.stale(context,endpoint)
    }
}

/** What both own channels share: the connections (endpoint → StreamLink), a reader thread each, the listener's calls on
 * Main, sends on one thread of the channel's. */
internal abstract class OwnChannel(val prefix:String,val quality:Int) {
    protected val main=Handler(Looper.getMainLooper())
    @Volatile protected var listener:NearbyLink.Listener?=null
    @Volatile protected var running=false
    /** This run's name in the air: random, nothing of the account (the smaller of two names asks, as Nearby's). */
    protected var name=""
    private class Conn(val link:StreamLink,val close:()->Unit)
    private val connections=ConcurrentHashMap<String,Conn>()
    private val sender=Executors.newSingleThreadExecutor { r -> Thread(r,"skam-link-$prefix").apply { isDaemon=true } }
    private val crypto get()=com.skammessenger.history.DeviceLinkSodium

    protected fun freshName()=(1..6).map { "abcdefghijkmnpqrstuvwxyz23456789"[java.security.SecureRandom().nextInt(32)] }.joinToString("")
    protected fun tell(text:String) { android.util.Log.i("SKAMLINK","$prefix $text");main.post { listener?.event("$prefix $text") } }

    /** A connected stream (either side's): its keys first, then its frames until it ends. Off Main. */
    protected fun attach(input:InputStream,output:OutputStream,close:()->Unit) {
        Thread({
            val link=try { StreamLink.open(input,output,crypto) } catch(e:Throwable) { tell("handshake failed: ${e.javaClass.simpleName}");runCatching(close);return@Thread }
            if(!running) { link.wipe();runCatching(close);return@Thread }
            val endpoint=prefix+freshName()+freshName()
            connections[endpoint]=Conn(link,close)
            val token=link.token.copyOf()
            tell("connected $endpoint")
            main.post { listener?.connected(endpoint,token);listener?.bandwidth(endpoint,quality) }
            try { while(true) { val frame=link.receive();main.post { listener?.received(endpoint,frame) } } }
            catch(_:Throwable) { }
            finally { if(connections.remove(endpoint)!=null) { link.wipe();runCatching(close);tell("lost $endpoint");main.post { listener?.disconnected(endpoint) } } }
        },"skam-link-read-$prefix").apply { isDaemon=true }.start()
    }
    fun send(endpoint:String,bytes:ByteArray):Boolean {
        val c=connections[endpoint] ?: return false
        if(bytes.size>StreamLink.FRAME_MAX)return false
        val copy=bytes.copyOf()
        sender.execute { try { c.link.send(copy) } catch(_:Throwable) { disconnect(endpoint) } }
        return true
    }
    fun disconnect(endpoint:String) {
        val c=connections.remove(endpoint) ?: return
        c.link.wipe();runCatching(c.close)
        main.post { listener?.disconnected(endpoint) }
    }
    protected fun dropAll() { connections.keys.toList().forEach { disconnect(it) } }
    protected fun count()=connections.size
    abstract fun start(context:Context,events:NearbyLink.Listener)
    abstract fun stop()
}

/** «Только Bluetooth»: BLE advertising (this run's name and the L2CAP port in the service data) and an L2CAP channel. */
internal class BleChannel:OwnChannel("b:",1) {
    companion object {
        private val SERVICE=java.util.UUID.fromString("6f8a2c1e-5b3d-4e71-9a0c-2d4b8e6f1a57")
        private val SERVICE_QA=java.util.UUID.fromString("6f8a2c1e-5b3d-4e71-9a0c-2d4b8e6f1a58")
    }
    private var server:android.bluetooth.BluetoothServerSocket?=null
    private var adapter:android.bluetooth.BluetoothAdapter?=null
    private var advertising:android.bluetooth.le.AdvertiseCallback?=null
    private var scanning:android.bluetooth.le.ScanCallback?=null
    /** Names asked or connected this run (each once; another try after a drop when it is seen again). */
    private val asked=HashSet<String>()
    private val seenAt=HashMap<String,Long>()

    override fun start(context:Context,events:NearbyLink.Listener) {
        listener=events
        if(running || android.os.Build.VERSION.SDK_INT<29 || !NearbyLink.permitted(context))return
        val adapter=context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter ?: return
        if(!adapter.isEnabled)return
        this.adapter=adapter
        val service=if(context.packageName.endsWith(".qa"))SERVICE_QA else SERVICE
        try {
            val s=adapter.listenUsingInsecureL2capChannel();server=s;running=true;name=freshName()
            Thread({ while(running) { val socket=try { s.accept() } catch(_:Throwable) { break }
                attach(socket.inputStream,socket.outputStream) { socket.close() } } },"skam-link-ble-accept").apply { isDaemon=true }.start()
            val data=ByteArray(2+6).also { it[0]=(s.psm ushr 8).toByte();it[1]=s.psm.toByte();name.toByteArray(Charsets.US_ASCII).copyInto(it,2) }
            val cb=object:android.bluetooth.le.AdvertiseCallback() {
                override fun onStartFailure(errorCode:Int) { tell("advertising failed $errorCode") } }
            adapter.bluetoothLeAdvertiser?.startAdvertising(android.bluetooth.le.AdvertiseSettings.Builder()
                .setAdvertiseMode(android.bluetooth.le.AdvertiseSettings.ADVERTISE_MODE_BALANCED).setConnectable(true)
                .setTxPowerLevel(android.bluetooth.le.AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).build(),
                android.bluetooth.le.AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
                    .addServiceData(android.os.ParcelUuid(service),data).build(),cb)
            advertising=cb
            val scan=object:android.bluetooth.le.ScanCallback() {
                override fun onScanResult(callbackType:Int,result:android.bluetooth.le.ScanResult) { seen(result,service) }
                override fun onScanFailed(errorCode:Int) { tell("scan failed $errorCode") } }
            adapter.bluetoothLeScanner?.startScan(listOf(android.bluetooth.le.ScanFilter.Builder().setServiceData(android.os.ParcelUuid(service),ByteArray(0),ByteArray(0)).build()),
                android.bluetooth.le.ScanSettings.Builder().setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_BALANCED).build(),scan)
            scanning=scan
            tell("started as $name, port ${s.psm}")
        } catch(e:Throwable) { tell("start failed: ${e.javaClass.simpleName}");stop() }
    }
    private fun seen(result:android.bluetooth.le.ScanResult,service:java.util.UUID) {
        if(!running || android.os.Build.VERSION.SDK_INT<29)return
        val data=result.scanRecord?.getServiceData(android.os.ParcelUuid(service)) ?: return
        if(data.size!=8)return
        val psm=((data[0].toInt() and 0xff) shl 8) or (data[1].toInt() and 0xff)
        val theirs=String(data,2,6,Charsets.US_ASCII)
        if(theirs==name)return
        val now=android.os.SystemClock.elapsedRealtime()
        synchronized(asked) {
            val first=seenAt.getOrPut(theirs) { now }
            // The smaller name asks; past 12 s with no connection this side asks anyway (the other may not see this one).
            if(theirs in asked || (name>theirs && now-first<12_000L))return
            asked.add(theirs)
        }
        val device=result.device
        Thread({
            try {
                val socket=device.createInsecureL2capChannel(psm)
                socket.connect()
                attach(socket.inputStream,socket.outputStream) { socket.close() }
            } catch(e:Throwable) { tell("connect to $theirs failed: ${e.javaClass.simpleName}");synchronized(asked) { asked.remove(theirs);seenAt.remove(theirs) } }
        },"skam-link-ble-connect").apply { isDaemon=true }.start()
    }
    override fun stop() {
        if(!running && server==null)return
        running=false
        runCatching { advertising?.let { a -> adapter?.bluetoothLeAdvertiser?.stopAdvertising(a) } };advertising=null
        runCatching { scanning?.let { s -> adapter?.bluetoothLeScanner?.stopScan(s) } };scanning=null
        runCatching { server?.close() };server=null
        synchronized(asked) { asked.clear();seenAt.clear() }
        dropAll()
        tell("stopped")
    }
}

/** «Только Wi-Fi»: a shared network without the internet - mDNS (NSD) under this run's name and a TCP port. */
internal class LanChannel:OwnChannel("w:",3) {
    private var server:java.net.ServerSocket?=null
    private var nsd:android.net.nsd.NsdManager?=null
    private var registration:android.net.nsd.NsdManager.RegistrationListener?=null
    private var discovery:android.net.nsd.NsdManager.DiscoveryListener?=null
    private var type=""
    private val asked=HashSet<String>()
    private val seenAt=HashMap<String,Long>()
    /** NSD resolves one service at a time (before Android 14 a second at once fails): the names waiting for theirs. */
    private val resolving=ArrayDeque<android.net.nsd.NsdServiceInfo>()
    private var resolveBusy=false

    override fun start(context:Context,events:NearbyLink.Listener) {
        listener=events
        if(running)return
        try {
            val manager=context.getSystemService(android.net.nsd.NsdManager::class.java) ?: return
            val s=java.net.ServerSocket(0);server=s;nsd=manager;running=true;name=freshName()
            type=if(context.packageName.endsWith(".qa"))"_skamlinkqa._tcp" else "_skamlink._tcp"
            Thread({ while(running) { val socket=try { s.accept() } catch(_:Throwable) { break }
                socket.tcpNoDelay=true;attach(socket.getInputStream(),socket.getOutputStream()) { socket.close() } } },"skam-link-lan-accept").apply { isDaemon=true }.start()
            val reg=object:android.net.nsd.NsdManager.RegistrationListener {
                override fun onServiceRegistered(info:android.net.nsd.NsdServiceInfo) { tell("registered ${info.serviceName}") }
                override fun onRegistrationFailed(info:android.net.nsd.NsdServiceInfo,code:Int) { tell("register failed $code") }
                override fun onServiceUnregistered(info:android.net.nsd.NsdServiceInfo) {}
                override fun onUnregistrationFailed(info:android.net.nsd.NsdServiceInfo,code:Int) {} }
            manager.registerService(android.net.nsd.NsdServiceInfo().apply { serviceName="skam-$name";serviceType=type;port=s.localPort },
                android.net.nsd.NsdManager.PROTOCOL_DNS_SD,reg)
            registration=reg
            val disc=object:android.net.nsd.NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType:String) {}
                override fun onDiscoveryStopped(serviceType:String) {}
                override fun onStartDiscoveryFailed(serviceType:String,code:Int) { tell("discovery failed $code") }
                override fun onStopDiscoveryFailed(serviceType:String,code:Int) {}
                override fun onServiceLost(info:android.net.nsd.NsdServiceInfo) {}
                override fun onServiceFound(info:android.net.nsd.NsdServiceInfo) { found(info) } }
            manager.discoverServices(type,android.net.nsd.NsdManager.PROTOCOL_DNS_SD,disc)
            discovery=disc
            tell("started as $name, port ${s.localPort}")
        } catch(e:Throwable) { tell("start failed: ${e.javaClass.simpleName}");stop() }
    }
    private fun found(info:android.net.nsd.NsdServiceInfo) {
        val theirs=info.serviceName.removePrefix("skam-")
        if(!running || theirs==name || theirs.length!=6)return
        val now=android.os.SystemClock.elapsedRealtime()
        synchronized(asked) {
            val first=seenAt.getOrPut(theirs) { now }
            if(theirs in asked || (name>theirs && now-first<12_000L))return
            asked.add(theirs)
            resolving.addLast(info)
        }
        resolveNext()
    }
    private fun resolveNext() {
        val manager=nsd ?: return
        val next=synchronized(asked) { if(resolveBusy || resolving.isEmpty())return;resolveBusy=true;resolving.removeFirst() }
        val theirs=next.serviceName.removePrefix("skam-")
        @Suppress("DEPRECATION")
        manager.resolveService(next,object:android.net.nsd.NsdManager.ResolveListener {
            override fun onResolveFailed(info:android.net.nsd.NsdServiceInfo,code:Int) {
                synchronized(asked) { resolveBusy=false;asked.remove(theirs);seenAt.remove(theirs) };resolveNext() }
            override fun onServiceResolved(info:android.net.nsd.NsdServiceInfo) {
                synchronized(asked) { resolveBusy=false };resolveNext()
                @Suppress("DEPRECATION") val host=info.host ?: return
                val port=info.port
                Thread({
                    try {
                        val socket=java.net.Socket();socket.connect(java.net.InetSocketAddress(host,port),5_000);socket.tcpNoDelay=true
                        attach(socket.getInputStream(),socket.getOutputStream()) { socket.close() }
                    } catch(e:Throwable) { tell("connect to $theirs failed: ${e.javaClass.simpleName}");synchronized(asked) { asked.remove(theirs);seenAt.remove(theirs) } }
                },"skam-link-lan-connect").apply { isDaemon=true }.start()
            } })
    }
    override fun stop() {
        if(!running && server==null)return
        running=false
        runCatching { registration?.let { nsd?.unregisterService(it) } };registration=null
        runCatching { discovery?.let { nsd?.stopServiceDiscovery(it) } };discovery=null
        runCatching { server?.close() };server=null
        synchronized(asked) { asked.clear();seenAt.clear();resolving.clear();resolveBusy=false }
        dropAll()
        tell("stopped")
    }
}
