package com.skammessenger.history

/** This account's own interface settings (text size, language, notifications, chat appearance,
 * handwriting fonts, screenshots, read receipts, kept media) live in its encrypted vault, not in the phone's page storage, so
 * another account on the phone never sees them. Two values, each kept in parts because one vault record holds at most
 * MAX_ENVELOPE: the page's opaque settings JSON (handwriting fonts can be large) and the chat background photo (a JPEG).
 * Keyed by the anchor generation like the outbox rows, so an erased or replaced account never reads the previous one's. */
internal class NativeUiSettings(private val records:DmStateRecords) {
    companion object {
        const val MAX_SETTINGS=1024*1024
        const val MAX_PHOTO=1_200_000
        /** The chat list's kept lines (chats.ListLinesCodec: at most 1000 chats of 200 characters). */
        const val MAX_LINES=1024*1024
        const val PART=96*1024
        private val MAX_PARTS=(maxOf(MAX_SETTINGS,MAX_PHOTO)+PART-1)/PART
    }
    private fun generation():String? {
        val raw=records.get(DmStateKey(DmStateFamily.ANCHOR))
        if(raw==null) {
            val stray=records.get(DmStateKey(DmStateFamily.ACCOUNT))
            try { demand(stray==null,VaultError.CORRUPT) } finally { stray?.fill(0) }
            return null
        }
        val anchor=try { DmStateCodec.anchor(raw) } finally { raw.fill(0) }
        val account=records.get(DmStateKey(DmStateFamily.ACCOUNT)) ?: throw VaultException(VaultError.CORRUPT)
        account.fill(0);return anchor.id
    }
    /** Part 0 is the header (size, part count); parts 1..n hold the bytes in order. */
    private fun key(family:DmStateFamily,generation:String,part:Int)=DmStateKey(family,listOf(generation,part.toString()))
    private fun read(family:DmStateFamily,maximum:Int):ByteArray? {
        val g=generation() ?: return null
        val head=records.get(key(family,g,0)) ?: return null
        val (size,parts)=try {
            val d=VaultFormat.Decoder(head);demand(d.int()==1);val size=d.int();val parts=d.int();d.end()
            demand(size in 1..maximum && parts==(size+PART-1)/PART);size to parts
        } finally { head.fill(0) }
        val out=ByteArray(size);var at=0
        try {
            for(i in 1..parts) {
                val part=records.get(key(family,g,i)) ?: throw VaultException(VaultError.CORRUPT)
                try { demand(at+part.size<=size,VaultError.CORRUPT);System.arraycopy(part,0,out,at,part.size);at+=part.size }
                finally { part.fill(0) }
            }
            demand(at==size,VaultError.CORRUPT);return out
        } catch(error:Throwable) { out.fill(0);throw error }
    }
    /** Replaces the value (null removes it). Runs inside the caller's one vault transaction. */
    private fun write(family:DmStateFamily,bytes:ByteArray?) {
        val g=generation() ?: throw VaultException(VaultError.UNAVAILABLE)
        // Every earlier part goes, whatever the old header said: a damaged header still leaves no stray part behind.
        for(i in 0..MAX_PARTS)records.delete(key(family,g,i))
        if(bytes==null)return
        val parts=(bytes.size+PART-1)/PART
        for(i in 0 until parts) {
            val part=bytes.copyOfRange(i*PART,minOf(bytes.size,(i+1)*PART))
            try { records.put(key(family,g,i+1),part) } finally { part.fill(0) }
        }
        val head=VaultFormat.pack { int(1);int(bytes.size);int(parts) }
        try { records.put(key(family,g,0),head) } finally { head.fill(0) }
    }

    fun settings():String? {
        val raw=read(DmStateFamily.UI_SETTINGS,MAX_SETTINGS) ?: return null
        return try { String(raw,Charsets.UTF_8) } finally { raw.fill(0) }
    }
    fun putSettings(json:String?) {
        if(json==null) { write(DmStateFamily.UI_SETTINGS,null);return }
        val bytes=json.toByteArray(Charsets.UTF_8)
        try {
            demand(bytes.size in 2..MAX_SETTINGS && json.startsWith("{") && json.endsWith("}"),VaultError.INVALID)
            write(DmStateFamily.UI_SETTINGS,bytes)
        } finally { bytes.fill(0) }
    }
    /** The chat list's lines as chats.ListLinesCodec made them (the caller wipes them), or
     * null. Interface data like the settings: kept with the account's anchor, erased with it. */
    fun lines():ByteArray?=read(DmStateFamily.LIST_LINES,MAX_LINES)
    /** Replaces the kept lines (null removes them). */
    fun putLines(bytes:ByteArray?) {
        if(bytes!=null)demand(bytes.size in 2..MAX_LINES && bytes[0]=='{'.code.toByte() && bytes[bytes.size-1]=='}'.code.toByte(),VaultError.INVALID)
        write(DmStateFamily.LIST_LINES,bytes)
    }
    /** The kept background photo (the caller wipes it), or null. */
    fun photo():ByteArray?=read(DmStateFamily.UI_PHOTO,MAX_PHOTO)
    fun putPhoto(bytes:ByteArray?) {
        if(bytes!=null)demand(bytes.size in 3..MAX_PHOTO && bytes[0]==0xFF.toByte() && bytes[1]==0xD8.toByte() &&
            bytes[2]==0xFF.toByte(),VaultError.INVALID)
        write(DmStateFamily.UI_PHOTO,bytes)
    }
}
