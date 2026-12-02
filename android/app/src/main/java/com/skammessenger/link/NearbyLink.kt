package com.skammessenger.link

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy

/**
 * The direct link between
 * phones nearby, Google Nearby Connections (it picks Bluetooth, BLE, Wi-Fi Direct, a hotspot or a shared network itself).
 * Every phone both advertises and looks for SKAM phones under [SERVICE]; the name in the air is a random one of this run,
 * nothing of the account. Who is on the other end is the next layer's business (a pair's own proof, step 2b): this one only
 * finds, connects and carries bytes. Of two phones that see each other only the one with the smaller name asks to connect,
 * so they do not both ask at once. Callbacks on the main thread.
 */
internal object NearbyLink {
    const val SERVICE="skam.link.v1"
    /** The test app has a service of its own: on one phone with the released app the two otherwise found
     * each other, held the radio and the released app could not advertise. */
    @Volatile private var service=SERVICE
    private fun serviceOf(context:Context)=if(context.packageName.endsWith(".qa"))"$SERVICE.qa" else SERVICE
    /** Nearby's limit for one BYTES payload. */
    const val BYTES_MAX=32*1024
    private val strategy=Strategy.P2P_CLUSTER
    /** Nearby's default
     * (BALANCED) turns Wi-Fi or Bluetooth on by itself when it wants a faster medium. SKAM never changes the phone's radios:
     * the link uses what the person left on, and a radio turned off stays off (radiosAgain starts again on what is there). */
    private val keepRadios=com.google.android.gms.nearby.connection.ConnectionType.NON_DISRUPTIVE
    interface Listener {
        /** A line of what happened (found, connected, lost ...), for the log and the test hook. */
        fun event(text:String) {}
        /** [token]: the connection's own UKEY2 token, the same on both phones (LinkProof binds the proof to it). */
        fun connected(endpoint:String,token:ByteArray) {}
        fun disconnected(endpoint:String) {}
        /** The connection's medium changed (BandwidthInfo.Quality: 1-2 Bluetooth, 3 Wi-Fi). */
        fun bandwidth(endpoint:String,quality:Int) {}
        fun received(endpoint:String,bytes:ByteArray)
    }
    private val main=Handler(Looper.getMainLooper())
    @Volatile private var listener:Listener?=null
    private var name=""
    private val connected=LinkedHashSet<String>()
    private val tokens=HashMap<String,ByteArray>()
    private val asked=HashSet<String>()
    /** Each connection's bandwidth quality (BandwidthInfo.Quality; 0 until Nearby says). */
    private val qualities=HashMap<String,Int>()
    fun quality(endpoint:String)=synchronized(qualities) { qualities[endpoint] ?: 0 }
    /** The name [endpoint] advertises this run (LinkSignal hears it by it). */
    fun nameOf(endpoint:String)=synchronized(shunned) { names[endpoint] }
    /** The names of this run's strangers (LinkSession could not tell who they are): never asked again, nor let in. */
    private val shunned=HashSet<String>()
    private val names=HashMap<String,String>()
    /** The SKAM phones seen now (endpoint -> name), for asking again after a drop or a failed ask. */
    private val found=LinkedHashMap<String,String>()
    /** When each endpoint was found: past 12 s with no connection, this side asks whatever the names (the other phone may not
     * see this one - its advertising or discovery failed). */
    private val foundAt=HashMap<String,Long>()
    /** Every contact with a direct way chosen is «Только Bluetooth»: a connection is asked on Bluetooth only from the start
     * (asked the ordinary way, Nearby moves it to Wi-Fi and it has to be made again). Set by LinkSession. */
    /** Every contact with a direct way has «Только Bluetooth» (LinkSession.modes). A change starts advertising and discovery
     * again on the power it asks for. */
    @Volatile var lowByDefault=false
        set(value) { val was=field;field=value;if(was!=value && listener!=null)main.post { main.removeCallbacks(radiosAgain);main.postDelayed(radiosAgain,500) } }
    /** Advertising and discovery go on Bluetooth
     * alone - no Wi-Fi medium that Nearby would turn Wi-Fi on for - whenever Bluetooth is all that is wanted, or Wi-Fi is off
     * (the person turned it off: it stays off). The radio watcher starts them again when Wi-Fi comes back on. */
    private fun lowNow(context:Context):Boolean = lowByDefault ||
        runCatching { context.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)?.isWifiEnabled!=true }.getOrDefault(true)
    /** Failed asks in a row per endpoint: one that failed 3 times is asked only every 4th sweep, about every 30 s (the other
     * phone went away or started again under a new endpoint, and Nearby does not always say it was lost; it may also be there
     * still, so it is never given up). */
    private val failures=HashMap<String,Int>()
    private var sweeps=0
    /** Names whose connection is asked for low power (Bluetooth only, no Wi-Fi upgrade): a «Только Bluetooth» contact. */
    private val lowPower=HashSet<String>()
    /** When each Bluetooth-only name was last moved back to Bluetooth: again at most every 15 s (Nearby may move it to Wi-Fi
     * again - Wi-Fi Direct even with Wi-Fi turned off - and a «Только Bluetooth» message then waits). */
    private val lowAgainAt=HashMap<String,Long>()
    /** «Только Wi-Fi» on a Bluetooth connection, made again the ordinary way: when (and how often) for each name. */
    private val highAgain=HashMap<String,Pair<Long,Int>>()
    /** After a drop the side that asks the ordinary way waits 6 s: a Bluetooth-only side asks first, so the connection that
     * comes back is the one on Bluetooth only (asked the ordinary way, Nearby would move it to Wi-Fi again). */
    private val quietUntil=HashMap<String,Long>()
    /** Every 8 s: a phone seen and not connected is asked again (by the smaller name, or by the side that wants it on
     * Bluetooth only) - a dropped connection (Wi-Fi turned off) comes back over Bluetooth. */
    private var sweepContext:Context?=null
    private val sweep=object:Runnable { override fun run() {
        val ctx=sweepContext ?: return
        if(listener==null)return
        val seen=synchronized(found) { found.entries.map { it.key to it.value }.reversed() }
        sweeps++
        // One ask at a time, the phone seen last first: a phone that went away (its old endpoint not reported lost yet) keeps
        // the Bluetooth radio busy for half a minute, and a second ask meanwhile fails.
        for((endpoint,theirs) in seen) {
            if(pending())break
            if(synchronized(found) { (failures[endpoint] ?: 0)>=3 } && sweeps%4!=0)continue
            val busy=synchronized(connected) { endpoint in connected } || synchronized(asked) { endpoint in asked }
            val waited=synchronized(found) { foundAt[endpoint]?.let { android.os.SystemClock.elapsedRealtime()-it>12_000L } ?: false }
            if(!busy && !synchronized(shunned) { theirs in shunned })ask(ctx,endpoint,theirs,force=false,anyway=waited)
        }
        main.postDelayed(this,8_000)
    } }
    /** Each ask's number: the 20 s give-up touches only the ask it was set for. */
    private val askTokens=HashMap<String,Long>()
    private var askSeq=0L
    /** An ask sent and not answered yet (connected or failed). */
    private fun pending():Boolean { val a=synchronized(asked) { HashSet(asked) };return synchronized(connected) { a.any { it !in connected } } }
    /** Asks [endpoint] (name [theirs]) when this side is the one to ask. */
    private fun ask(context:Context,endpoint:String,theirs:String,force:Boolean=false,anyway:Boolean=false) {
        val low=!force && synchronized(lowPower) { theirs in lowPower }
        if(!(name<theirs || low || force || anyway))return
        // Already connected (the other phone asked first): nothing to ask, and no failure to count.
        if(synchronized(connected) { endpoint in connected })return
        if(!low && !force && synchronized(found) { (quietUntil[endpoint] ?: 0L)>android.os.SystemClock.elapsedRealtime() })return
        if(!synchronized(asked) { asked.add(endpoint) })return
        val token=synchronized(askTokens) { (++askSeq).also { askTokens[endpoint]=it } }
        val bluetooth=!force && (low || lowByDefault)
        @Suppress("DEPRECATION")
        val options=com.google.android.gms.nearby.connection.ConnectionOptions.Builder().setLowPower(bluetooth || lowNow(context))
            .setConnectionType(keepRadios).setDisruptiveUpgrade(false).build()
        // A connection takes a few seconds (up to ~14 s seen); an ask still not answered after 20 s (the request itself, or the connection after
        // it) is to a phone that went away - its old endpoint - and would hold the Bluetooth radio for half a minute more, the
        // live connections slowing meanwhile: given up (that cancels a pending request), counted as a failure.
        main.postDelayed({
            val stuck=synchronized(askTokens) { askTokens[endpoint]==token } && synchronized(asked) { endpoint in asked } &&
                synchronized(connected) { endpoint !in connected }
            if(stuck && listener!=null) {
                runCatching { client(context).disconnectFromEndpoint(endpoint) };synchronized(asked) { asked.remove(endpoint) }
                val n=synchronized(found) { (failures[endpoint] ?: 0).plus(1).also { failures[endpoint]=it } }
                tell("ask timed out: $endpoint ($n in a row)")
            } },20_000)
        client(context).requestConnection(name,endpoint,lifecycle(context),options)
            .addOnSuccessListener { tell("asked $endpoint${if(bluetooth)" (Bluetooth only)" else ""}") }
            .addOnFailureListener { synchronized(asked) { asked.remove(endpoint) }
                val n=synchronized(found) { (failures[endpoint] ?: 0).plus(1).also { failures[endpoint]=it } }
                tell("ask failed: $endpoint ${it.message}${if(n>=3)" ($n in a row: asked less often)" else ""}") }
    }
    /** [endpoint]'s connection again on Bluetooth only (its contact's way is «Только Bluetooth» and Nearby moved it to Wi-Fi). */
    fun lowPowerAgain(context:Context,endpoint:String):Boolean {
        val theirs=synchronized(shunned) { names[endpoint] } ?: return false
        val now=android.os.SystemClock.elapsedRealtime()
        val wait=synchronized(lowPower) { lowPower.add(theirs);val last=lowAgainAt[theirs]
            if(last!=null && now-last<15_000L)15_000L-(now-last) else { lowAgainAt[theirs]=now;0L } }
        if(wait>0) {
            // Moved back a moment ago: once more when the 15 s are over, if it is still on Wi-Fi then.
            val ctx=context.applicationContext
            main.postDelayed({ if(listener!=null && synchronized(connected) { endpoint in connected } && quality(endpoint)>=3)lowPowerAgain(ctx,endpoint) },wait+200)
            return false
        }
        tell("Bluetooth only for $theirs: connecting again")
        runCatching { client(context).disconnectFromEndpoint(endpoint) }
        synchronized(connected) { connected.remove(endpoint) };synchronized(tokens) { tokens.remove(endpoint)?.fill(0) }
        synchronized(qualities) { qualities.remove(endpoint) };synchronized(asked) { asked.remove(endpoint) }
        main.post { listener?.disconnected(endpoint) }
        // This side asks at once, on Bluetooth only (the other one waits after the drop), and once more if that failed.
        val ctx=context.applicationContext
        // Both phones may move it back at once (both «Только Bluetooth»): the larger name asks 2 s later, so the two asks
        // do not collide.
        val late=if(name<theirs)0L else 2_000L
        for(delay in AGAIN_MS)main.postDelayed({ if(listener!=null && synchronized(found) { failures.remove(endpoint);endpoint in found })
            ask(ctx,endpoint,theirs) },delay+late)
        return true
    }
    /** After this side dropped a connection to make it again: the other phone notices only within ~10 s and refuses until then,
     * so it is asked at these moments, and those refusals do not make it a phone asked less often. */
    private val AGAIN_MS=longArrayOf(1_000L,4_000L,8_000L,12_000L)
    /** [endpoint] is an old endpoint of a phone met again under another one (LinkSession knew both as the same device): it
     * is not asked any more - nor anything pending to it kept. */
    fun stale(context:Context,endpoint:String) {
        if(synchronized(connected) { endpoint in connected })return
        val was=synchronized(found) { failures.remove(endpoint);found.remove(endpoint)!=null }
        if(synchronized(asked) { asked.remove(endpoint) })runCatching { client(context).disconnectFromEndpoint(endpoint) }
        if(was)tell("forgot $endpoint (the same phone is here under another one)")
    }
    /** [endpoint]'s phone is not asked on Bluetooth only any more (its contact's way is no longer «Только Bluetooth»). */
    fun notLow(endpoint:String) { val theirs=synchronized(shunned) { names[endpoint] } ?: return;synchronized(lowPower) { lowPower.remove(theirs) } }
    /** [endpoint]'s connection again the ordinary way: its contact's way is «Только Wi-Fi» and it is still on Bluetooth (asked
     * on Bluetooth only, or Nearby did not move it) - this side asks, so Nearby can move it to Wi-Fi. At most 3 times a run for
     * a phone, 30 s apart (without Wi-Fi it stays on Bluetooth, and the messages wait). */
    fun highPowerAgain(context:Context,endpoint:String):Boolean {
        val theirs=synchronized(shunned) { names[endpoint] } ?: return false
        val now=android.os.SystemClock.elapsedRealtime()
        val go=synchronized(lowPower) { lowPower.remove(theirs);val (last,n)=highAgain[theirs] ?: (0L to 0)
            if(n>=3 || (n>0 && now-last<30_000L))false else { highAgain[theirs]=now to n+1;true } }
        if(!go)return false
        tell("Wi-Fi for $theirs: connecting again")
        runCatching { client(context).disconnectFromEndpoint(endpoint) }
        synchronized(connected) { connected.remove(endpoint) };synchronized(tokens) { tokens.remove(endpoint)?.fill(0) }
        synchronized(qualities) { qualities.remove(endpoint) };synchronized(asked) { asked.remove(endpoint) }
        main.post { listener?.disconnected(endpoint) }
        val ctx=context.applicationContext
        for(delay in AGAIN_MS)main.postDelayed({ if(listener!=null && synchronized(found) { failures.remove(endpoint);endpoint in found })
            ask(ctx,endpoint,theirs,force=true) },delay)
        return true
    }
    val running get()=listener!=null
    fun peers():Set<String> = synchronized(connected) { LinkedHashSet(connected) }

    private fun client(context:Context)=Nearby.getConnectionsClient(context.applicationContext)
    /** The runtime permissions Nearby needs here («Устройства поблизости»; before Android 13 Wi-Fi scanning needs location). */
    fun permissions():List<String> {
        val p=ArrayList<String>()
        if(android.os.Build.VERSION.SDK_INT>=31)p.addAll(listOf(android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_ADVERTISE,android.Manifest.permission.BLUETOOTH_CONNECT))
        p.add(if(android.os.Build.VERSION.SDK_INT>=33)android.Manifest.permission.NEARBY_WIFI_DEVICES else android.Manifest.permission.ACCESS_FINE_LOCATION)
        return p
    }
    fun permitted(context:Context)=permissions().all { androidx.core.content.ContextCompat.checkSelfPermission(context,it)==
        android.content.pm.PackageManager.PERMISSION_GRANTED }

    /** Advertises and looks at once under a fresh random name; [listener] hears everything until [stop]. */
    fun start(context:Context,listener:Listener) {
        stop(context)
        this.listener=listener
        name=randomName()
        service=serviceOf(context)
        sweepContext=context.applicationContext
        advertise(context.applicationContext,0);discover(context.applicationContext,0)
        LinkSignal.start(context.applicationContext,name)
        main.removeCallbacks(sweep);main.postDelayed(sweep,8_000)
        watchRadios(context.applicationContext)
    }
    /** Advertising (and discovery) that failed - the radio busy, Bluetooth off for a moment - is tried again every 10 s while
     * the link runs: the other phone otherwise never sees this one. [run] ties a retry to the run it was set for. */
    private var runs=0
    private fun advertise(context:Context,attempt:Int,run:Int=runs) {
        if(listener==null || run!=runs)return
        @Suppress("DEPRECATION")
        val options=AdvertisingOptions.Builder().setStrategy(strategy).setConnectionType(keepRadios).setDisruptiveUpgrade(false).setLowPower(lowNow(context)).build()
        client(context).startAdvertising(name,service,lifecycle(context),options)
            .addOnSuccessListener { tell("advertising as $name${if(options.lowPower)" (Bluetooth only)" else ""}") }
            .addOnFailureListener { tell("advertising failed: ${it.message}")
                if(it.message?.contains("8001")!=true)main.postDelayed({ advertise(context,attempt+1,run) },10_000) }
    }
    private fun discover(context:Context,attempt:Int,run:Int=runs) {
        if(listener==null || run!=runs)return
        client(context).startDiscovery(service,discovery(context),DiscoveryOptions.Builder().setStrategy(strategy).setLowPower(lowNow(context)).build())
            .addOnSuccessListener { tell("discovering${if(lowNow(context))" (Bluetooth only)" else ""}") }
            .addOnFailureListener { tell("discovery failed: ${it.message}")
                if(it.message?.contains("8002")!=true)main.postDelayed({ discover(context,attempt+1,run) },10_000) }
    }
    /** Bluetooth or Wi-Fi turned on or off: advertising and discovery start again 2 s later on what is there now (Nearby keeps
     * the media it began with), the connections stay; a dropped one is asked again by the sweep. */
    private var radios:android.content.BroadcastReceiver?=null
    private val radiosAgain=Runnable {
        val ctx=sweepContext ?: return@Runnable
        if(listener==null)return@Runnable
        tell("radios changed: advertising and discovery again")
        LinkSignal.start(ctx,name)
        runs++
        runCatching { client(ctx).stopAdvertising();client(ctx).stopDiscovery() }
        synchronized(found) { found.clear();failures.clear();foundAt.clear() }
        advertise(ctx,0);discover(ctx,0)
    }
    private fun watchRadios(context:Context) {
        if(radios!=null)return
        val r=object:android.content.BroadcastReceiver() { override fun onReceive(c:Context,i:android.content.Intent) {
            val on=when(i.action) {
                android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED->i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE,-1).let {
                    it==android.bluetooth.BluetoothAdapter.STATE_ON || it==android.bluetooth.BluetoothAdapter.STATE_OFF }
                android.net.wifi.WifiManager.WIFI_STATE_CHANGED_ACTION->i.getIntExtra(android.net.wifi.WifiManager.EXTRA_WIFI_STATE,-1).let {
                    it==android.net.wifi.WifiManager.WIFI_STATE_ENABLED || it==android.net.wifi.WifiManager.WIFI_STATE_DISABLED }
                else->false }
            if(on) { main.removeCallbacks(radiosAgain);main.postDelayed(radiosAgain,2_000) }
        } }
        val filter=android.content.IntentFilter().apply { addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(android.net.wifi.WifiManager.WIFI_STATE_CHANGED_ACTION) }
        runCatching { androidx.core.content.ContextCompat.registerReceiver(context,r,filter,androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED) }
            .onSuccess { radios=r }
    }
    fun stop(context:Context) {
        if(listener==null)return
        LinkSignal.stop(context.applicationContext)
        val c=client(context)
        runCatching { c.stopAdvertising();c.stopDiscovery();c.stopAllEndpoints() }
        runs++;main.removeCallbacks(radiosAgain)
        radios?.let { r -> runCatching { context.applicationContext.unregisterReceiver(r) } };radios=null
        main.removeCallbacks(sweep);sweepContext=null
        synchronized(found) { found.clear();failures.clear();quietUntil.clear();foundAt.clear() };synchronized(lowPower) { lowPower.clear();lowAgainAt.clear();highAgain.clear() }
        synchronized(connected) { connected.clear() };synchronized(asked) { asked.clear() };synchronized(shunned) { shunned.clear();names.clear() }
        synchronized(tokens) { tokens.values.forEach { it.fill(0) };tokens.clear() }
        tell("stopped");listener=null
    }
    /** [bytes] to [to] (every connected phone when null); how many it went to. */
    fun send(context:Context,bytes:ByteArray,to:Collection<String>?=null):Int {
        // Review 2026-11-27: too long is "sent to none", never a throw on the main thread.
        if(bytes.size>BYTES_MAX) { tell("too long to send: ${bytes.size}");return 0 }
        val targets=synchronized(connected) { if(to==null)connected.toList() else to.filter { it in connected } }
        if(targets.isNotEmpty())client(context).sendPayload(targets,Payload.fromBytes(bytes))
            .addOnFailureListener { tell("send failed: ${it.message}") }
        return targets.size
    }

    /** The strangers of this run are strangers no more: a pair key came or a way was chosen, so a phone met a moment before
     * (two phones meet before the proposal is accepted) may be a contact now - asked again by the next sweep. */
    fun forgive() { val n=synchronized(shunned) { val n=shunned.size;shunned.clear();n };if(n>0)tell("strangers forgiven: $n") }
    /** Drops [endpoint]; with [shun] its name is not asked nor let in again this run (a stranger). */
    fun disconnect(context:Context,endpoint:String,shun:Boolean) {
        if(shun)synchronized(shunned) { names[endpoint]?.let { shunned.add(it) } }
        runCatching { client(context).disconnectFromEndpoint(endpoint) }
        synchronized(connected) { connected.remove(endpoint) };synchronized(tokens) { tokens.remove(endpoint)?.fill(0) }
        tell("dropped $endpoint${if(shun)" (stranger)" else ""}")
    }

    private fun discovery(context:Context)=object:EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpoint:String,info:DiscoveredEndpointInfo) {
            if(info.serviceId!=service)return
            tell("found $endpoint (${info.endpointName})")
            // Only the smaller name asks: two phones that both ask collide. A stranger of this run is not asked again.
            synchronized(found) { found.remove(endpoint);found[endpoint]=info.endpointName;foundAt[endpoint]=android.os.SystemClock.elapsedRealtime() }
            if(synchronized(shunned) { info.endpointName in shunned })return
            ask(context,endpoint,info.endpointName)
        }
        override fun onEndpointLost(endpoint:String) { synchronized(found) { found.remove(endpoint);failures.remove(endpoint);foundAt.remove(endpoint) };synchronized(asked) { asked.remove(endpoint) };tell("lost $endpoint") }
    }
    private fun lifecycle(context:Context)=object:ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpoint:String,info:ConnectionInfo) {
            tell("initiated $endpoint (${info.endpointName}, incoming ${info.isIncomingConnection})")
            if(synchronized(shunned) { info.endpointName in shunned }) { client(context).rejectConnection(endpoint);return }
            synchronized(shunned) { names[endpoint]=info.endpointName }
            synchronized(tokens) { tokens[endpoint]=info.rawAuthenticationToken.copyOf() }
            client(context).acceptConnection(endpoint,payloads)
        }
        override fun onConnectionResult(endpoint:String,result:ConnectionResolution) {
            if(result.status.statusCode==ConnectionsStatusCodes.STATUS_OK) {
                synchronized(connected) { connected.add(endpoint) };synchronized(found) { failures.remove(endpoint) };tell("connected $endpoint")
                val token=synchronized(tokens) { tokens[endpoint]?.copyOf() } ?: ByteArray(0)
                main.post { listener?.connected(endpoint,token) }
            } else { synchronized(asked) { asked.remove(endpoint) };tell("connection to $endpoint failed: ${result.status.statusCode}") }
        }
        override fun onBandwidthChanged(endpoint:String,info:com.google.android.gms.nearby.connection.BandwidthInfo) {
            synchronized(qualities) { qualities[endpoint]=info.quality };tell("bandwidth $endpoint ${info.quality}")
            main.post { listener?.bandwidth(endpoint,info.quality) }
        }
        override fun onDisconnected(endpoint:String) {
            synchronized(qualities) { qualities.remove(endpoint) }
            synchronized(connected) { connected.remove(endpoint) };synchronized(asked) { asked.remove(endpoint) };synchronized(tokens) { tokens.remove(endpoint)?.fill(0) }
            synchronized(found) { quietUntil[endpoint]=android.os.SystemClock.elapsedRealtime()+6_000L }
            tell("disconnected $endpoint")
            main.post { listener?.disconnected(endpoint) }
        }
    }
    private val payloads=object:PayloadCallback() {
        override fun onPayloadReceived(endpoint:String,payload:Payload) {
            val bytes=payload.asBytes() ?: return
            main.post { listener?.received(endpoint,bytes) }
        }
        override fun onPayloadTransferUpdate(endpoint:String,update:PayloadTransferUpdate) {}
    }
    private fun tell(text:String) { android.util.Log.i("SKAMLINK",text);main.post { listener?.event(text) } }
    private fun randomName():String {
        val b=ByteArray(6);java.security.SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }
}
