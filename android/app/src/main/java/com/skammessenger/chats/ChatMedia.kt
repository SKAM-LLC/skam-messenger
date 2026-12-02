package com.skammessenger.chats

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** A photo of a native chat: the encrypted box from the server's media store, as the page's
 * media.js downloadEncrypted + decryptFile do - GET {server}/media/{id} with the account's media token as Bearer, then
 * secretbox (the first 24 bytes are the nonce) with the attachment's key; decoded to at most [maxSide] pixels. The plain
 * bytes never leave memory; the bitmap is kept only in the screen's small cache. Off the main thread. */
internal object ChatMedia {
    private const val MAX_BYTES=50L*1024*1024+40
    private val httpLazy = lazy {
        okhttp3.OkHttpClient.Builder().connectTimeout(15,TimeUnit.SECONDS).readTimeout(60,TimeUnit.SECONDS).cache(null)
            .followRedirects(false).build()
    }
    private val http by httpLazy
    /** Point 34 (audit 2026-10-20): a closed chat's connections go, so the next account's media never shares one with this
     * account's (one HTTP/2 connection would tell the server both accounts are on this phone). */
    fun forget() { if(httpLazy.isInitialized()) runCatching { http.connectionPool.evictAll() } }
    class Expired:Exception()
    /** The server no longer has the attachment (it keeps them 24 hours, server/config.json mediaRetentionHours). */
    class Gone:java.io.IOException("media 404")

    /** The decrypted photo, or null when it does not open with [key] (a forged box or the wrong key). Throws on the network;
     * [Expired] when the token was refused (the caller asks a new one once). */
    fun photo(server:String,token:String,id:String,key:String,maxSide:Int):Bitmap? {
        val plain=bytes(server,token,id,key) ?: return null
        try { return decode(plain,maxSide) } finally { plain.fill(0) }
    }
    /** The decrypted attachment (the caller wipes it), or null when it does not open with [key]. */
    fun bytes(server:String,token:String,id:String,key:String,max:Long=MAX_BYTES):ByteArray? {
        val box=download(server,token,id,max)
        try { return open(box,key) } finally { box.fill(0) }
    }
    /** The encrypted box of [id] from the server (what the vault keeps). */
    /** [max]: the most the box may be (a photo's named size + 40; review 2026-10-21: nothing larger is read or opened). */
    /** [progress]: the share come so far (0..1, from the answer's length or [expected]), on this thread, now and then. */
    fun download(server:String,token:String,id:String,max:Long=MAX_BYTES,expected:Long=0L,progress:((Float)->Unit)?=null):ByteArray {
        val limit=minOf(max,MAX_BYTES)
        val base=server.trimEnd('/')
        require(base.startsWith("https://") || base.startsWith("http://127.0.0.1") || base.startsWith("http://localhost"))
        val url=base+"/media/"+java.net.URLEncoder.encode(id,"UTF-8")
        val request=okhttp3.Request.Builder().url(url).header("Authorization","Bearer $token").header("Cache-Control","no-store").build()
        val box=http.newCall(request).also { it.timeout().timeout(90,TimeUnit.SECONDS) }.execute().use { res ->
            if(res.code==401)throw Expired()
            if(res.code==404)throw Gone()
            if(!res.isSuccessful)throw java.io.IOException("media "+res.code)
            val body=res.body ?: throw java.io.IOException("media empty")
            if(body.contentLength()>limit)throw java.io.IOException("media too large")
            val out=ByteArrayOutputStream();val buf=ByteArray(64*1024);val input=body.byteStream();var total=0L
            val whole=body.contentLength().takeIf { it>0 } ?: expected
            while(true) { val n=input.read(buf);if(n<0)break;total+=n;if(total>limit)throw java.io.IOException("media too large");out.write(buf,0,n)
                if(progress!=null && whole>0)progress(minOf(1f,total.toFloat()/whole)) }
            out.toByteArray()
        }
        return box
    }
    /** A voice message played from memory: the decrypted bytes never go to a file. */
    class MemorySource(private val data:ByteArray):android.media.MediaDataSource() {
        override fun readAt(position:Long,buffer:ByteArray,offset:Int,size:Int):Int {
            if(position>=data.size)return -1
            val n=minOf(size.toLong(),data.size-position).toInt();System.arraycopy(data,position.toInt(),buffer,offset,n);return n
        }
        override fun getSize()=data.size.toLong()
        override fun close()=Unit
    }
    /** A picked photo as the page's shrinkPhoto makes it: at most [maxSide] on the longer side, turned as the camera held it,
     * on white, JPEG at [quality] - a new file, so nothing of the original's metadata (place, camera) goes. Off the main thread. */
    class Prepared(val jpeg:ByteArray,val width:Int,val height:Int)
    /** SD and HD of the photo review: the longer side and the JPEG quality. */
    const val SD_SIDE=1600;const val SD_QUALITY=82
    const val HD_SIDE=2560;const val HD_QUALITY=90
    /** [turns]: quarter turns clockwise chosen on the review (NativePhotoReview). */
    fun preparePhoto(resolver:android.content.ContentResolver,uri:android.net.Uri,maxSide:Int=1600,quality:Int=82,turns:Int=0):Prepared {
        require(uri.scheme=="content")
        val decoded:Bitmap=if(android.os.Build.VERSION.SDK_INT>=28) {
            android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(resolver,uri)) { decoder,info,_ ->
                val w=info.size.width;val h=info.size.height
                require(w in 1..32768 && h in 1..32768)
                val scale=minOf(1f,maxSide.toFloat()/maxOf(w,h))
                decoder.setTargetSize(maxOf(1,Math.round(w*scale)),maxOf(1,Math.round(h*scale)))
                decoder.allocator=android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,bounds) }
            require(bounds.outWidth in 1..32768 && bounds.outHeight in 1..32768)
            var sample=1;while(maxOf(bounds.outWidth,bounds.outHeight)/(sample*2)>=maxSide)sample*=2
            requireNotNull(resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,BitmapFactory.Options().apply { inSampleSize=sample }) })
        }
        try {
            val scale=minOf(1f,maxSide.toFloat()/maxOf(decoded.width,decoded.height))
            val w=maxOf(1,Math.round(decoded.width*scale));val h=maxOf(1,Math.round(decoded.height*scale))
            val q=((turns%4)+4)%4
            val ow=if(q%2==1)h else w;val oh=if(q%2==1)w else h
            val out=Bitmap.createBitmap(ow,oh,Bitmap.Config.ARGB_8888)
            try {
                val canvas=android.graphics.Canvas(out);canvas.drawColor(android.graphics.Color.WHITE)
                if(q!=0) { canvas.translate(ow/2f,oh/2f);canvas.rotate(90f*q);canvas.translate(-w/2f,-h/2f) }
                canvas.drawBitmap(decoded,null,android.graphics.Rect(0,0,w,h),android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                val bytes=WipingBuffer(256*1024)
                try { require(out.compress(Bitmap.CompressFormat.JPEG,quality,bytes));return Prepared(bytes.take(),ow,oh) } finally { bytes.wipe() }
            } finally { out.recycle() }
        } finally { decoded.recycle() }
    }
    /** An output stream for plaintext: it grows by copying and wipes every array it leaves behind (a ByteArrayOutputStream
     * drops them as they are); [take] gives the exact bytes, [wipe] clears what is left. */
    class WipingBuffer(initial:Int):java.io.OutputStream() {
        private var buf=ByteArray(maxOf(16,initial));private var size=0
        private fun room(n:Int) {
            if(size+n<=buf.size)return
            val next=buf.copyOf(maxOf(buf.size*2,size+n));buf.fill(0);buf=next
        }
        override fun write(b:Int) { room(1);buf[size++]=b.toByte() }
        override fun write(b:ByteArray,off:Int,len:Int) { room(len);System.arraycopy(b,off,buf,size,len);size+=len }
        fun take():ByteArray=buf.copyOf(size)
        fun wipe() { buf.fill(0);size=0 }
    }
    /** The page's encryptFile: a new random key, secretbox with a random nonce put in front. Returns (key, box). */
    /** The id a server gives this chat attachment's [box]: its SHA-256, base64url (server/media.js CONTENT_ID_KINDS) - known before
     * the upload (links without the internet: the box goes over the direct link first). */
    /** The attachments whose box came over the direct link while a chat may have shown them as not here yet (links without the
     * internet): such a chat tries them again once. */
    val arrived:MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    fun contentId(box:ByteArray):String = Base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(box),
        Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    fun seal(plain:ByteArray):Pair<String,ByteArray> {
        val random=java.security.SecureRandom()
        val key=ByteArray(32).also { random.nextBytes(it) };val nonce=ByteArray(24).also { random.nextBytes(it) }
        try {
            val box=ByteArray(plain.size+16)
            check(com.skammessenger.SodiumRuntime.instance.cryptoSecretBoxEasy(box,plain,plain.size.toLong(),nonce,key))
            return Base64.encodeToString(key,Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP) to (nonce+box)
        } finally { key.fill(0) }
    }
    /** The server refused the upload and said why (its own words: photos off, the day's limit). */
    class Refused(reason:String):java.io.IOException(reason)
    /** POST {server}/media?kind=[kind] with the box: the server's id. [Expired] when the token was refused, [Refused] with the
     * server's reason. */
    /** [extra]: more of the query, already encoded (a group photo's "&group=…&keep=…"). */
    fun upload(server:String,token:String,box:ByteArray,kind:String,extra:String=""):String {
        val base=server.trimEnd('/')
        require(base.startsWith("https://") || base.startsWith("http://127.0.0.1") || base.startsWith("http://localhost"))
        require(box.size<=12*1024*1024)
        val body=okhttp3.RequestBody.create(null,box)
        require(extra.isEmpty() || Regex("^(&[a-z]+=[A-Za-z0-9_-]{1,64}){1,4}$").matches(extra))
        val request=okhttp3.Request.Builder().url(base+"/media?kind="+java.net.URLEncoder.encode(kind,"UTF-8")+extra)
            .header("Authorization","Bearer $token").post(body).build()
        return http.newCall(request).execute().use { res ->
            if(res.code==401)throw Expired()
            val text=res.body?.string().orEmpty()
            val json=runCatching { org.json.JSONObject(text) }.getOrNull()
            if(!res.isSuccessful)throw json?.optString("error")?.takeIf { it.isNotEmpty() }?.let { Refused(it) } ?: java.io.IOException("media "+res.code)
            json?.optString("id")?.takeIf { it.isNotEmpty() } ?: throw java.io.IOException("media id")
        }
    }
    /** secretbox_open_easy(box[24..], box[0..24], key) - the page's decryptFile. */
    fun open(blob:ByteArray,keyB64:String):ByteArray? {
        val n=24;val mac=16
        if(blob.size<=n+mac)return null
        val key=decodeKey(keyB64) ?: return null
        try {
            if(key.size!=32)return null
            val nonce=blob.copyOfRange(0,n);val box=blob.copyOfRange(n,blob.size)
            val out=ByteArray(box.size-mac)
            val ok=com.skammessenger.SodiumRuntime.instance.cryptoSecretBoxOpenEasy(out,box,box.size.toLong(),nonce,key)
            return if(ok)out else { out.fill(0);null }
        } finally { key.fill(0) }
    }
    private fun decodeKey(b64:String):ByteArray? =
        runCatching { Base64.decode(b64,Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP) }.getOrNull()
            ?: runCatching { Base64.decode(b64,Base64.DEFAULT) }.getOrNull()
    /** A photo's blurred preview as its message carries it: the picture at most 24 px a side, JPEG,
     * base64url, at most 2 KB (DmChatContent thumbValid); null when it does not come out so. Off the main thread. */
    fun thumbOf(jpeg:ByteArray):String? {
        val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeByteArray(jpeg,0,jpeg.size,bounds)
        val big=maxOf(bounds.outWidth,bounds.outHeight);if(big<=0)return null
        var sample=1;while(big/(sample*2)>=48)sample*=2
        val bitmap=BitmapFactory.decodeByteArray(jpeg,0,jpeg.size,BitmapFactory.Options().apply { inSampleSize=sample }) ?: return null
        try {
            val scale=24f/maxOf(bitmap.width,bitmap.height)
            val small=Bitmap.createScaledBitmap(bitmap,maxOf(1,Math.round(bitmap.width*scale)),maxOf(1,Math.round(bitmap.height*scale)),true)
            try {
                for(quality in intArrayOf(60,40,25)) {
                    val out=ByteArrayOutputStream();small.compress(Bitmap.CompressFormat.JPEG,quality,out)
                    val bytes=out.toByteArray()
                    if(bytes.size<=2048)return Base64.encodeToString(bytes,Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP).takeIf { it.length in 16..2732 }
                }
                return null
            } finally { if(small!==bitmap)small.recycle() }
        } finally { bitmap.recycle() }
    }
    /** Decodes so the longer side is at most [maxSide]: a power-of-two sample, then scaled exactly when still a quarter larger
     * (review 2026-10-23: HD photos held ~2.5x the memory in the chat's cache). Mutable, so the wipes really clear it. */
    fun decode(bytes:ByteArray,maxSide:Int):Bitmap? {
        val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
        if(bounds.outWidth<=0 || bounds.outHeight<=0)return null
        var sample=1;while(maxOf(bounds.outWidth,bounds.outHeight)/(sample*2)>=maxSide)sample*=2
        val got=BitmapFactory.decodeByteArray(bytes,0,bytes.size,BitmapFactory.Options().apply { inSampleSize=sample;inMutable=true }) ?: return null
        val side=maxOf(got.width,got.height)
        if(side<=maxSide*5/4)return got
        val scale=maxSide.toFloat()/side
        val small=runCatching { Bitmap.createScaledBitmap(got,maxOf(1,Math.round(got.width*scale)),maxOf(1,Math.round(got.height*scale)),true) }.getOrNull() ?: return got
        if(small!==got) { if(got.isMutable)got.eraseColor(0);got.recycle() }
        return small
    }
}
