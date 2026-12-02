package com.skammessenger.history

/** Already-local v1 group keys, NOT a network key-share or a portable live session pickle. */
internal data class MigratedGroupKey(val group:Long,val version:Int,val key:ByteArray) {
    fun wipe() { key.fill(0) }
}
internal object GroupKeyMigrationCodec {
    const val MAX_ENTRIES=256
    private const val MAX_GROUP=9_007_199_254_740_991L
    private fun ordered(a:MigratedGroupKey,b:MigratedGroupKey)=a.group<b.group || (a.group==b.group && a.version<b.version)
    private fun valid(k:MigratedGroupKey)=k.group in 1..MAX_GROUP && k.version>0 && k.key.size==32
    fun encode(entries:List<MigratedGroupKey>):ByteArray {
        demand(entries.size in 1..MAX_ENTRIES,VaultError.INVALID)
        demand(entries.all(::valid) && entries.zipWithNext().all { ordered(it.first,it.second) },VaultError.INVALID)
        return VaultFormat.pack {
            int(1);int(HistoryMigrationSource.GROUP_KEYS.wire);int(entries.size)
            entries.forEach { long(it.group);int(it.version);bytes(it.key) }
        }
    }
    fun decode(raw:ByteArray):List<MigratedGroupKey> {
        demand(raw.size in 12..MigrationCodec.MAX_CHUNK)
        val d=VaultFormat.Decoder(raw);demand(d.int()==1 && d.int()==HistoryMigrationSource.GROUP_KEYS.wire)
        val n=d.int();demand(n in 1..MAX_ENTRIES);val result=ArrayList<MigratedGroupKey>(n)
        try {
            repeat(n) {
                val group=d.long();val version=d.int();val key=d.bytes(32)
                val entry=MigratedGroupKey(group,version,key)
                try { demand(valid(entry) && (result.isEmpty() || ordered(result.last(),entry)));result.add(entry) }
                catch(e:Throwable) { entry.wipe();throw e }
            }
            d.end();return result
        } catch(e:Throwable) { result.forEach { it.wipe() };throw e }
    }
}

internal data class HistoryChunkImport(val source:HistoryMigrationSource,val index:Int,val entries:Int,val duplicate:Boolean) {
    val serverDeletionEligible:Boolean get()=false
    val legacyRetirementAllowed:Boolean get()=false
}
