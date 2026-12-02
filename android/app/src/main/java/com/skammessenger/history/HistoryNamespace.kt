package com.skammessenger.history

/** Native control record identifying a prepared history namespace. */
internal data class HistoryNamespaceAnchor(val intent:String,val id:String,val createdAt:Long,val directoryVersion:Int=1)

/** Kind 10 subtype 7: fixed namespace anchor, with no runtime or cutover grant. */
internal object HistoryNamespaceCodec {
    fun encode(value:HistoryNamespaceAnchor):ByteArray {
        VaultFormat.id(value.intent);VaultFormat.id(value.id)
        demand(value.createdAt>=0,VaultError.INVALID)
        demand(value.directoryVersion in 0..1,VaultError.INVALID)
        return VaultFormat.pack { int(if(value.directoryVersion==1)2 else 1);int(7);text(value.intent);text(value.id);long(value.createdAt) }
    }
    fun decode(raw:ByteArray):HistoryNamespaceAnchor {
        val d=VaultFormat.Decoder(raw)
        val version=d.int();demand(version in 1..2 && d.int()==7)
        val result=HistoryNamespaceAnchor(d.text(64),d.text(64),d.long(),if(version==2)1 else 0);d.end()
        demand(result.intent.matches(Regex("[0-9a-f]{64}")) &&
            result.id.matches(Regex("[0-9a-f]{64}")) && result.createdAt>=0)
        return result
    }
}

/** Native session-bound SHADOW space. Neither a live-runtime grant nor a deletion receipt. */
internal class HistoryNamespace internal constructor(internal val owner:Any,internal val session:HistorySession,
    internal val anchor:HistoryNamespaceAnchor) {
    val id:String get()=anchor.id
    val intent:String get()=anchor.intent
    val runtimeAllowed:Boolean get()=false
    val serverDeletionEligible:Boolean get()=false
}
