package com.skammessenger

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import com.skammessenger.ratchet.PushPreviewWire
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Who a closed app's notification is from. For the
 * phone's notification slot only (DURESS-SPEC §7, history/NativePushSlot.kt): the route its sealed hints are for (scope and
 * key) and the names of its contacts and groups, kept outside the coded vault so a closed app can open a call's or a
 * message's hint and say who it is from. Wrapped by an Android Keystore key without user authentication, as v1 keeps its
 * notification key and names (PushPrivacy); never given to JS or logs. One entry: written while that account is open,
 * replaced when another account takes the phone's notifications.
 * With them the phone's preview key pair (ratchet/PushPreviewWire.kt) - its
 * public half published while «Показывать текст сообщения» is on ([showText]) - so a closed app opens a sender's sealed
 * preview and shows the text; it goes with the route (a new account, device or epoch makes a new one). */
internal object NativePushNames {
    data class Route(val server:String,val account:String,val device:String,val epoch:Long,val route:String,val revision:Long,val key:String) {
        override fun toString()="NativePushNames.Route(redacted)"
    }
    data class Opened(val account:String,val from:String,val group:Long?)
    /** [published]: when the server last took the public half (0: not yet). */
    class PreviewKey(val pub:String,val secret:String,val published:Long) { override fun toString()="NativePushNames.PreviewKey(redacted)" }
    private data class Entry(val route:Route,val names:Map<String,String>,val preview:PreviewKey?=null,val showText:Boolean=true)
    private fun sameDevice(a:Route,b:Route)=a.server==b.server && a.account==b.account && a.device==b.device && a.epoch==b.epoch
    const val MAX_NAMES=2000
    const val MAX_NAME=64
    private const val ALIAS="skam_push_wrap_v2"
    private val KEY=Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val GROUP=Regex("g:[1-9][0-9]{0,15}")
    private val FORBIDDEN=Regex("[\\u0000-\\u001f\\u007f-\\u009f]")
    /** A name key (an account, or "g:<group>") and a display name this store takes. */
    fun validName(key:String,name:String)=(KEY.matches(key) || GROUP.matches(key)) && name.isNotEmpty() && name.length<=MAX_NAME &&
        !FORBIDDEN.containsMatchIn(name)
    private fun file(context:Context)=AtomicFile(File(context.noBackupFilesDir,"native-push-names-v1/entry.bin"))

    @Synchronized fun remember(context:Context,route:Route) {
        require(KEY.matches(route.account) && ID.matches(route.device) && KEY.matches(route.route) && KEY.matches(route.key) &&
            route.epoch in 1..1_000_000_000L && route.revision>=1)
        val old=read(context)
        if(old?.route==route)return
        val same=old!=null && old.route.account==route.account
        write(context,Entry(route,if(same)old!!.names else emptyMap(),if(old!=null && sameDevice(old.route,route))old.preview else null,
            if(same)old!!.showText else true))
    }
    /** The kept route of [account] (the phone's notification account), or null. */
    @Synchronized fun route(context:Context,account:String):Route? = read(context)?.route?.takeIf { it.account==account }
    /** [account]'s preview key pair, made now when there is none; null without [account]'s route. */
    @Synchronized fun previewKey(context:Context,account:String):PreviewKey? {
        val old=read(context)?.takeIf { it.route.account==account } ?: return null
        old.preview?.let { return it }
        val pk=ByteArray(32);val sk=ByteArray(32)
        try {
            check(SodiumRuntime.instance.cryptoBoxKeypair(pk,sk))
            val made=PreviewKey(com.skammessenger.ratchet.DmV2Wire.base64Url(pk),com.skammessenger.ratchet.DmV2Wire.base64Url(sk),0)
            write(context,old.copy(preview=made));return made
        } finally { pk.fill(0);sk.fill(0) }
    }
    @Synchronized fun markPreviewPublished(context:Context,account:String,pub:String) {
        val old=read(context)?.takeIf { it.route.account==account } ?: return
        val key=old.preview?.takeIf { it.pub==pub } ?: return
        write(context,old.copy(preview=PreviewKey(key.pub,key.secret,System.currentTimeMillis())))
    }
    @Synchronized fun hasPreview(context:Context,account:String)=read(context)?.takeIf { it.route.account==account }?.preview!=null
    @Synchronized fun dropPreview(context:Context,account:String) {
        val old=read(context)?.takeIf { it.route.account==account } ?: return
        if(old.preview!=null)write(context,old.copy(preview=null))
    }
    /** «Показывать текст сообщения» of [account] (off: no preview shown, whatever a sender still seals). */
    @Synchronized fun setShowText(context:Context,account:String,on:Boolean) {
        val old=read(context)?.takeIf { it.route.account==account } ?: return
        if(old.showText!=on)write(context,old.copy(showText=on))
    }
    /** A sender's sealed preview ([sealed], the wake's pv) of a message from [from] to this phone's route, opened and checked
     * (PushPreviewWire.open): its kind and text; null when text is not shown here or anything does not check. */
    fun openPreview(context:Context,sealed:String,from:String,group:Long?=null):PushPreviewWire.Preview? {
        val entry=synchronized(this) { read(context) } ?: return null
        if(!entry.showText)return null
        val key=entry.preview ?: return null
        val pub=PushPrivacy.base64url(key.pub)?.takeIf { it.size==32 } ?: return null
        val secret=PushPrivacy.base64url(key.secret)?.takeIf { it.size==32 } ?: run { pub.fill(0);return null }
        try {
            val r=entry.route
            return PushPreviewWire.open(sealed,pub,secret,r.server,r.account,r.device,r.epoch,from,group,System.currentTimeMillis())
        } finally { pub.fill(0);secret.fill(0) }
    }
    /** The names of [account]'s contacts and groups, when [account] holds the phone's notifications and its route is kept;
     * false when nothing was kept (no route yet: the page sends them again). */
    @Synchronized fun setNames(context:Context,account:String,names:Map<String,String>):Boolean {
        require(names.size<=MAX_NAMES && names.all { (k,v) -> validName(k,v) })
        val old=read(context) ?: return false
        if(old.route.account!=account)return false
        if(old.names!=names)write(context,old.copy(names=names))
        return true
    }
    @Synchronized fun forget(context:Context) { file(context).delete() }
    /** A message hint (or with [call], a call's) sealed for the kept route, opened: who it is from and their names; or null. */
    data class Named(val opened:Opened,val names:Map<String,String>)
    fun open(context:Context,hint:String,call:Boolean=false):Named? {
        val entry=synchronized(this) { read(context) } ?: return null
        val key=PushPrivacy.base64url(entry.route.key)?.takeIf { it.size==32 } ?: return null
        val scope=NativePushRouteScope(entry.route.server,entry.route.account,entry.route.device,entry.route.epoch,entry.route.route,entry.route.revision)
        val opened=try { NativePushMetaV2.open(key,hint,scope,System.currentTimeMillis(),if(call)NativePushMetaV2.CALL_AAD else NativePushMetaV2.MESSAGE_AAD) }
            finally { key.fill(0) } ?: return null
        return Named(Opened(opened.scope.account,opened.from,opened.group),entry.names)
    }
    fun name(context:Context,key:String):String? = synchronized(this) { read(context) }?.names?.get(key)
    /** The caller's name of a call wake's hint, or null (not this phone's route, a message's hint, or a person it has no
     * name for). One read and one unwrap: this runs before the phone rings. */
    @JvmStatic fun callerName(context:Context,hint:String):String? = open(context,hint,call=true)?.let { it.names[it.opened.from] }

    private fun read(context:Context):Entry? = try {
        val target=file(context)
        if(!target.baseFile.exists() && !File(target.baseFile.path+".bak").exists())null
        else {
            val raw=target.readFully()
            val plain=try { unwrap(raw) } finally { raw.fill(0) }
            try { decode(JSONObject(String(plain,Charsets.UTF_8))) } finally { plain.fill(0) }
        }
    } catch(_:Exception) { null }
    private fun decode(o:JSONObject):Entry? {
        val r=o.getJSONObject("route")
        val route=Route(r.getString("server"),r.getString("account"),r.getString("device"),r.getLong("epoch"),r.getString("route"),
            r.getLong("revision"),r.getString("key"))
        if(!KEY.matches(route.account) || !KEY.matches(route.key) || !KEY.matches(route.route) || !ID.matches(route.device))return null
        val n=o.getJSONObject("names");val names=LinkedHashMap<String,String>()
        for(k in n.keys()) { val v=n.getString(k);if(validName(k,v))names[k]=v }
        val p=o.optJSONObject("preview")
        val preview=p?.let { PreviewKey(it.getString("pub"),it.getString("secret"),it.getLong("published")) }
            ?.takeIf { KEY.matches(it.pub) && KEY.matches(it.secret) }
        return Entry(route,names,preview,o.optBoolean("showText",true))
    }
    private fun write(context:Context,entry:Entry) {
        val r=entry.route
        val json=JSONObject().put("route",JSONObject().put("server",r.server).put("account",r.account).put("device",r.device)
            .put("epoch",r.epoch).put("route",r.route).put("revision",r.revision).put("key",r.key))
            .put("names",JSONObject(entry.names as Map<*,*>)).put("showText",entry.showText)
            .apply { entry.preview?.let { put("preview",JSONObject().put("pub",it.pub).put("secret",it.secret).put("published",it.published)) } }
        val plain=json.toString().toByteArray(Charsets.UTF_8)
        val sealed=try { wrap(plain) } finally { plain.fill(0) }
        val target=file(context)
        check(target.baseFile.parentFile!!.let { it.isDirectory || it.mkdirs() })
        val stream=target.startWrite()
        try { stream.write(sealed);target.finishWrite(stream) } catch(e:Exception) { target.failWrite(stream);throw e }
    }
    private fun wrapKey():SecretKey {
        val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if(!store.containsAlias(ALIAS)) {
            val generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
            generator.init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            generator.generateKey()
        }
        return (store.getEntry(ALIAS,null) as KeyStore.SecretKeyEntry).secretKey
    }
    private fun wrap(plain:ByteArray):ByteArray {
        val cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,wrapKey())
        return cipher.iv+cipher.doFinal(plain)
    }
    private fun unwrap(raw:ByteArray):ByteArray {
        require(raw.size>12+16)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,wrapKey(),GCMParameterSpec(128,raw,0,12))
        return cipher.doFinal(raw,12,raw.size-12)
    }
}

/** The caller's name of an incoming call by its ref, for the call screen and its notification (this process, in memory). */
internal object IncomingCallCaller {
    private val names=object:LinkedHashMap<String,String>(8,0.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,String>?)=size>8
    }
    @JvmStatic @Synchronized fun remember(ref:String,name:String?) { if(name.isNullOrEmpty())names.remove(ref) else names[ref]=name }
    @JvmStatic @Synchronized fun name(ref:String?):String? = ref?.let { names[it] }
}
