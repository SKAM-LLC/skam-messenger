package com.skammessenger.history

/** Encrypted local policy. Retirement records source disposal, not a server reset or physical SDK proof.
 * Runtime admission must also recheck the exact session/namespace and its published enrollment. */
internal data class HistoryFreshStart(val intent:String,val createdAt:Long,val namespaceId:String?=null,
    val retiredAt:Long?=null) {
    val phase:String get()=if(retiredAt==null)"prepared" else "retired"
    val importsLegacyMessages:Boolean get()=false
    val importsLegacyDrafts:Boolean get()=false
    val automaticallyRetriesLegacySends:Boolean get()=false
    val legacyRetirementAllowed:Boolean get()=retiredAt!=null
    val serverDeletionEligible:Boolean get()=false
    val runtimeAllowed:Boolean get()=retiredAt!=null
}

/** Kind 10 subtype 6: fixed policy, not caller-selected options or plaintext tags. */
internal object FreshStartCodec {
    private const val POLICY=15 // discard v1 messages/drafts; no automatic retry; no old-server import
    fun encode(value:HistoryFreshStart):ByteArray {
        VaultFormat.id(value.intent);demand(value.createdAt>=0,VaultError.INVALID)
        value.namespaceId?.let { VaultFormat.id(it) }
        value.retiredAt?.let { demand(value.namespaceId!=null && it>=value.createdAt,VaultError.INVALID) }
        return VaultFormat.pack {
            int(if(value.retiredAt!=null)3 else if(value.namespaceId==null)1 else 2)
            int(6);int(POLICY);text(value.intent);long(value.createdAt)
            value.namespaceId?.let { text(it) };value.retiredAt?.let { long(it) }
        }
    }
    fun decode(raw:ByteArray):HistoryFreshStart {
        val d=VaultFormat.Decoder(raw)
        val version=d.int();demand(version in 1..3 && d.int()==6 && d.int()==POLICY)
        val result=HistoryFreshStart(d.text(64),d.long(),if(version>=2)d.text(64)else null,
            if(version==3)d.long()else null);d.end()
        demand(result.intent.matches(Regex("[0-9a-f]{64}")) && result.createdAt>=0 &&
            (result.namespaceId==null || result.namespaceId.matches(Regex("[0-9a-f]{64}"))) &&
            (result.retiredAt==null || (result.namespaceId!=null && result.retiredAt>=result.createdAt)))
        return result
    }
}
