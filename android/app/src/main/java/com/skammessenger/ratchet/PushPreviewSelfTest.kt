package com.skammessenger.ratchet

import com.skammessenger.SodiumRuntime

/** QA builds only: the preview format end to end on the phone's own libsodium, at the app's start
 * and off the main thread - a sender's seal and the phone's open with throwaway keys, and the checks that must refuse (another
 * sender, another group, another phone, a stale one, a changed byte). Crypto only: no account, vault, network or notice. The
 * result is one log line («SKAM preview self-test: ok» or what failed). */
internal object PushPreviewSelfTest {
    private const val SERVER="https://selftest.invalid"
    fun run():String = try { check();"ok" } catch(e:Throwable) { "FAILED: "+(e.message ?: e.javaClass.simpleName) }
    private fun need(ok:Boolean,what:String) { if(!ok)throw IllegalStateException(what) }
    private fun check() {
        val sodium=SodiumRuntime.instance
        val b64={ b:ByteArray -> DmV2Wire.base64Url(b) }
        val id={ b64(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }) }
        // The sender: its account key and a device key; the phone: its preview key pair.
        val accountPk=ByteArray(32);val accountSk=ByteArray(64);need(sodium.cryptoSignKeypair(accountPk,accountSk),"account keys")
        val devicePk=ByteArray(32);val deviceSk=ByteArray(64);need(sodium.cryptoSignKeypair(devicePk,deviceSk),"device keys")
        val previewPk=ByteArray(32);val previewSk=ByteArray(32);need(sodium.cryptoBoxKeypair(previewPk,previewSk),"preview keys")
        val account=b64(accountPk);val device=id();val to=b64(ByteArray(32).also { java.security.SecureRandom().nextBytes(it) });val toDevice=id()
        val now=System.currentTimeMillis()
        val iso={ ms:Long -> java.time.Instant.ofEpochMilli(ms/1000*1000).toString() }
        val cert=org.json.JSONObject().put("v",2).put("server",SERVER).put("account",account).put("device",device).put("epoch",1)
            .put("signingKey",b64(devicePk)).put("capabilities",org.json.JSONArray().put("storage-ack-v1"))
            .put("issued",iso(now-60_000)).put("expires",iso(now+86_400_000L)).put("revision",1).toString()
        val certInput=DmV2Wire.signedInput(DmV2Wire.DEVICE_DOMAIN,cert.toByteArray(Charsets.UTF_8))
        val sig=ByteArray(64);need(sodium.cryptoSignDetached(sig,certInput,certInput.size.toLong(),accountSk),"cert signature")
        val certSig=b64(sig)
        DeviceIdentity.parseCertificate(cert.toByteArray(Charsets.UTF_8))
        fun preview(group:Long?,at:Long=now,kind:String="text",text:String?="Привет 👋 test")=PushPreviewWire.Preview(SERVER,account,device,1,to,toDevice,1,id(),0,at,kind,text,group)
        fun open(sealed:String,from:String=account,group:Long?=null,phone:String=toDevice)=
            PushPreviewWire.open(sealed,previewPk,previewSk,SERVER,to,phone,1,from,group,now)
        // A direct message and a group's, as the phone shows them.
        val p=preview(null)
        val sealed=PushPreviewWire.seal(p,cert,certSig,deviceSk,previewPk) ?: throw IllegalStateException("seal")
        val opened=open(sealed) ?: throw IllegalStateException("open")
        need(opened.id==p.id && opened.text==p.text && opened.kind=="text" && opened.group==null,"opened fields")
        val g=PushPreviewWire.seal(preview(42),cert,certSig,deviceSk,previewPk) ?: throw IllegalStateException("group seal")
        need(open(g,group=42)?.group==42L,"group open")
        // Every refusal: another sender, another group (or none), another phone, a stale preview, a changed byte.
        need(open(sealed,from=b64(devicePk))==null,"another sender accepted")
        need(open(g)==null && open(g,group=43)==null && open(sealed,group=42)==null,"another group accepted")
        need(open(sealed,phone=id())==null,"another phone accepted")
        val stale=PushPreviewWire.seal(preview(null,at=now-3*86_400_000L),cert,certSig,deviceSk,previewPk) ?: throw IllegalStateException("stale seal")
        need(open(stale)==null,"a stale preview accepted")
        val changed=sealed.toCharArray().also { it[60]=if(it[60]=='A')'B' else 'A' }.concatToString()
        need(open(changed)==null,"a changed preview accepted")
        // A long text is cut to fit one wake; the sizes are the padded ones.
        val long=PushPreviewWire.seal(preview(null,text="я".repeat(PushPreviewWire.MAX_TEXT)),cert,certSig,deviceSk,previewPk) ?: throw IllegalStateException("long seal")
        need(long.length<=PushPreviewWire.MAX_SEALED && open(long)!=null,"long preview")
        need(sealed.length==long.length || sealed.length<long.length,"padding")
        listOf(accountSk,deviceSk,previewSk).forEach { it.fill(0) }
    }
}
