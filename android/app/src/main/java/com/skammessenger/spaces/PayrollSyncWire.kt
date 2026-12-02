package com.skammessenger.spaces

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater

/** The owner's payroll book of a space from one of its devices to another, on the
 * ordinary DM route to its own account (no chat row; older phones acknowledge an unknown control and keep nothing):
 * `{"t":"payroll-book","v":1,"server","from":{"account","device","epoch"},"space","book"}` - "book" the PayrollWire text,
 * deflated, base64url. Strict: exact keys, the book at most [PayrollWire.MAX_BYTES] once inflated (never more is read),
 * the whole control at most [MAX_BYTES] (the DM route's payload limit). Who may send it (only another device of the same
 * account, the one its envelope names) is the receiver's check. */
internal object PayrollSyncWire {
    const val TYPE="payroll-book"
    const val MAX_BYTES=46_080
    class Control(val server:String,val account:String,val device:String,val epoch:Long,val space:String,val book:String)
    private val SPACE=Regex("^[A-Za-z0-9_-]{22}$")
    private val ID=Regex("^[A-Za-z0-9_-]{1,128}$")
    private val B64=Regex("^[A-Za-z0-9_-]+$")

    fun encode(c:Control):ByteArray {
        val o=JSONObject().put("t",TYPE).put("v",1).put("server",c.server)
            .put("from",JSONObject().put("account",c.account).put("device",c.device).put("epoch",c.epoch))
            .put("space",c.space).put("book",b64(deflate(c.book.toByteArray(Charsets.UTF_8))))
        return o.toString().toByteArray(Charsets.UTF_8).also { if(it.size>MAX_BYTES)throw Payroll.Invalid("too big");parse(it) }
    }

    fun parse(bytes:ByteArray):Control {
        if(bytes.isEmpty() || bytes.size>MAX_BYTES)throw Payroll.Invalid("size")
        val o=try { JSONObject(String(bytes,Charsets.UTF_8)) } catch(_:Exception) { throw Payroll.Invalid("json") }
        fun keys(x:JSONObject)=x.keys().asSequence().toSet()
        if(keys(o)!=setOf("t","v","server","from","space","book") || o.opt("t")!=TYPE || o.opt("v")!=1)throw Payroll.Invalid("keys")
        val from=o.opt("from") as? JSONObject ?: throw Payroll.Invalid("from")
        if(keys(from)!=setOf("account","device","epoch"))throw Payroll.Invalid("from keys")
        val server=o.opt("server") as? String ?: throw Payroll.Invalid("server")
        val account=from.opt("account") as? String ?: throw Payroll.Invalid("account")
        val device=from.opt("device") as? String ?: throw Payroll.Invalid("device")
        val epoch=when(val e=from.opt("epoch")) { is Int -> e.toLong();is Long -> e;else -> throw Payroll.Invalid("epoch") }
        val space=o.opt("space") as? String ?: throw Payroll.Invalid("space")
        val book=o.opt("book") as? String ?: throw Payroll.Invalid("book")
        if(server.isEmpty() || server.length>256 || !ID.matches(account) || !ID.matches(device) || epoch<0 || !SPACE.matches(space) || !B64.matches(book))
            throw Payroll.Invalid("field")
        val text=String(inflate(unb64(book)),Charsets.UTF_8)
        // The book must be one this version reads, of the space the control names.
        if(PayrollWire.decode(text).first.space!=space)throw Payroll.Invalid("space")
        return Control(server,account,device,epoch,space,text)
    }

    private fun deflate(raw:ByteArray):ByteArray {
        val d=Deflater(Deflater.BEST_COMPRESSION,true)
        try { d.setInput(raw);d.finish();val out=ByteArrayOutputStream();val buf=ByteArray(8192)
            while(!d.finished())out.write(buf,0,d.deflate(buf));return out.toByteArray() } finally { d.end() }
    }
    private fun inflate(packed:ByteArray):ByteArray {
        val i=Inflater(true)
        try {
            i.setInput(packed);val out=ByteArrayOutputStream();val buf=ByteArray(8192)
            while(!i.finished()) {
                val n=i.inflate(buf)
                if(n==0 && (i.needsInput() || i.needsDictionary()))throw Payroll.Invalid("deflate")
                out.write(buf,0,n)
                if(out.size()>PayrollWire.MAX_BYTES)throw Payroll.Invalid("book size")
            }
            if(i.remaining>0)throw Payroll.Invalid("trailing")
            return out.toByteArray()
        } catch(e:java.util.zip.DataFormatException) { throw Payroll.Invalid("deflate") } finally { i.end() }
    }
    private fun b64(b:ByteArray)=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    private fun unb64(s:String)=try { java.util.Base64.getUrlDecoder().decode(s) } catch(_:IllegalArgumentException) { throw Payroll.Invalid("base64") }
}
