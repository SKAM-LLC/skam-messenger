package com.skammessenger.history

import android.content.ContentValues
import java.io.Closeable

internal data class SlotPosition(val index: Int, val generation: ByteArray, val aliases: List<String>,
    val header: ByteArray, val allocation: ByteArray, val state: Int, val replacement: ByteArray) {
    fun alias(role: VaultKeyRole) = aliases[role.ordinal]
}
/** The tokens one open session made, by their purpose and fields. Bounded;
 * wiped with the session's held secrets (NativeHistoryStore.dropSecretsCache). Tokens are what the vault stores as lookups. */
internal class TokenMemo {
    private val map=object:LinkedHashMap<String,String>(256,0.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,String>?)=size>MAX
    }
    private val children=HashMap<String,TokenMemo>()
    @Synchronized fun get(key:String):String? = map[key]
    @Synchronized fun put(key:String,token:String) { map[key]=token }
    /** The memo of keys derived from this one for [name] (a history namespace: its own index key, made again each time). */
    @Synchronized fun child(name:String):TokenMemo = children.getOrPut(name) { TokenMemo() }
    @Synchronized fun clear() { map.clear();children.values.forEach { it.clear() };children.clear() }
    companion object { const val MAX=4096 }
}

internal class SlotSecrets(val kind: Int, val account: HistoryAccount, val root: ByteArray,
    val history: ByteArray, val index: ByteArray, val inboxPublic: ByteArray, val inboxSecret: ByteArray,
    /** A background session's secrets hold no root
     * (its bytes are zero) - only these derivations, keyed by hex(SHA-256(context)). Anything else derived from the root
     * (the wallet's keys, the account identity's key) is refused as LOCKED. */
    val restricted: Map<String, ByteArray>? = null,
    /** The open session's lookup tokens already made with this [index] (shared by its copies; NativeHistoryStore). */
    val tokens: TokenMemo? = null) : Closeable {
    /** HKDF(root, index, [context]) - or, for a restricted set, its precomputed derivation. A fresh copy: the caller wipes it. */
    fun derive(context: ByteArray): ByteArray {
        val allowed = restricted ?: return VaultFormat.hkdf(root, index, context)
        val key = allowed[VaultFormat.hex(VaultFormat.digest(context))] ?: throw VaultException(VaultError.LOCKED)
        return key.copyOf()
    }
    override fun close() {
        listOf(root, history, index, inboxPublic, inboxSecret).forEach { it.fill(0) }
        restricted?.values?.forEach { it.fill(0) }
    }
}
internal data class OpenedSlot(val slot: SlotPosition, val wrapped: ByteArray, val account: HistoryAccount)

/** No active-account fallback. All errors preserve the existing store. */
internal class VaultSlots(private val db: VaultDatabase, val keys: VaultKeystore,
    val crypto: VaultCrypto, private val fault: (String) -> Unit) {
    val install: ByteArray
    val mode: HistoryProtection
    val pool: VaultPoolController
    // Vacancy proofs remembered (vacantWith); declared before init, whose provisioning writes slots and so forgets them.
    private val proofLock=Any()
    private var provenRows:ByteArray?=null
    private val provenVacant=HashSet<Int>()
    init {
        var layout = db.meta("layout")
        if (layout == null) {
            // An existing partial/corrupt store is not a new empty account.
            val count = db.sql.rawQuery("SELECT count(*) FROM slots", null).use { it.moveToFirst(); it.getInt(0) }
            demand(db.sql.version == 1 && count == 0 && db.meta("initialized") == null && db.meta("layout-intent")?.contentEquals(byteArrayOf(1)) == true)
            demand(keys.deviceUnlocked(), VaultError.LOCKED)
            val selected = keys.recommendedMode()
            layout = VaultFormat.pack { int(VaultFormat.VERSION); int(VaultFormat.SLOTS); int(VaultFormat.PROFILE); bytes(crypto.random(32)); int(selected.ordinal) }
            db.tx {
                db.meta("layout", layout)
                db.meta("initialized", byteArrayOf(1))
                db.sql.delete("meta", "name=?", arrayOf("layout-intent"))
                repeat(VaultFormat.SLOTS) { n ->
                    val slot = fresh(n)
                    slotWrite().insertOrThrow("slots", null, values(slot))
                    db.sql.insertOrThrow("pool", null, ContentValues().apply { put("position", n); put("box", crypto.random(VaultFormat.POOL_ENTRY_BYTES)) })
                }
                initializePoolReservation()
            }
        }
        val d = VaultFormat.Decoder(layout)
        demand(d.int() == VaultFormat.VERSION && d.int() == VaultFormat.SLOTS && d.int() == VaultFormat.PROFILE)
        install = d.bytes(32); demand(install.size == 32)
        val modeValue = d.int(); demand(modeValue in HistoryProtection.entries.indices)
        mode = HistoryProtection.entries[modeValue]; d.end()
        val slots = positions(); demand(slots.size == VaultFormat.SLOTS && slots.map { it.index } == (0 until VaultFormat.SLOTS).toList())
        demand(slots.flatMap { it.aliases }.toSet().size==VaultFormat.SLOTS*VaultKeyRole.entries.size)
        demand(db.meta("pool-descriptor")?.size == 64)
        db.sql.rawQuery("SELECT position,length(box) FROM pool ORDER BY position", null).use { c ->
            var n=0; while(c.moveToNext()) { demand(c.getInt(0)==n++ && c.getInt(1)==VaultFormat.POOL_ENTRY_BYTES) }; demand(n==VaultFormat.SLOTS)
        }
        pool = VaultPoolController(db, this, fault)
        // The slots still being built are finished together ([finishEmpty]).
        val building = slots.filter { it.state == INITIALIZING }
        slots.forEach { slot -> when(slot.state) {
            READY -> slot.aliases.forEach { demand(keys.contains(it), VaultError.UNAVAILABLE) }
            INITIALIZING -> Unit
            ERASING -> resumeErase(slot)
            else -> throw VaultException(VaultError.CORRUPT)
        } }
        if (building.isNotEmpty()) finishEmpty(building, remember = building.size == slots.size)
        demand(db.meta("pool-descriptor")?.size == 64)
        db.sql.rawQuery("SELECT position,length(box) FROM pool ORDER BY position", null).use { c ->
            var n=0; while(c.moveToNext()) { demand(c.getInt(0)==n++ && c.getInt(1)==VaultFormat.POOL_ENTRY_BYTES) }; demand(n==VaultFormat.SLOTS)
        }
    }
    companion object {
        /** How many slot headers the Keystore opened, and in how long (timing only). */
        internal val unwraps=java.util.concurrent.atomic.AtomicLong()
        internal val unwrapNanos=java.util.concurrent.atomic.AtomicLong()
        const val READY=0; const val INITIALIZING=1; const val ERASING=2
        /** The sealed openers' binding domains (sealedInner/openSealed): no other name reaches the READ key. */
        private val SEALED_DOMAINS=setOf("biometric","device")
    }
    private fun fresh(index: Int) = SlotPosition(index, crypto.random(32), VaultKeyRole.entries.map { crypto.randomId() },
        crypto.random(VaultFormat.HEADER_BYTES), crypto.random(VaultFormat.ALLOCATION_BYTES), INITIALIZING, crypto.random(512))
    private fun aliasesEncoded(aliases: List<String>) = VaultFormat.pack { aliases.forEach { text(it) } }
    private fun values(s: SlotPosition) = ContentValues().apply {
        put("position",s.index); put("generation",s.generation); put("aliases",aliasesEncoded(s.aliases)); put("header",s.header)
        put("allocation",s.allocation); put("state",s.state); put("replacement",s.replacement)
    }
    /** Within one
     * transaction the rows are read once while no slot is written (every slot write moves [slotWrites] first; a write by
     * another caller waits for this transaction's store, so none can come between). Copies out, dropped when it ends. */
    @Volatile private var slotWrites = 0L
    private fun slotWrite(): android.database.sqlite.SQLiteDatabase { slotWrites++;forgetVacancy();return db.sql }
    private class PositionsMemo(var writes: Long = -1, var list: List<SlotPosition>? = null) : VaultDatabase.TxScratch {
        /** The session values [stillReady] found matching these very rows (by identity): asked again, the answer stands. */
        var okIndex = -1; var okGeneration: ByteArray? = null; var okHeader: ByteArray? = null; var okAliases: List<String>? = null
        /** The rows the answer was found against: any reload (a slot written, [positions] reading again) makes it void. */
        var okList: List<SlotPosition>? = null
        override fun wipe() { list = null; okList = null; okGeneration = null; okHeader = null; okAliases = null; okIndex = -1 }
    }
    private fun SlotPosition.deep() = SlotPosition(index, generation.copyOf(), aliases, header.copyOf(), allocation.copyOf(), state, replacement.copyOf())
    fun positions(): List<SlotPosition> {
        val memo = db.scratch(PositionsMemo::class.java) { PositionsMemo() }
        if (memo != null && memo.writes == slotWrites) memo.list?.let { kept -> return kept.map { it.deep() } }
        val writes = slotWrites
        val read = readPositions()
        if (memo != null) { memo.writes = writes; memo.list = read.map { it.deep() } }
        return read
    }
    private fun readPositions(): List<SlotPosition> = db.sql.rawQuery("SELECT position,generation,aliases,header,allocation,state,replacement FROM slots ORDER BY position",null).use { c ->
        val result= mutableListOf<SlotPosition>()
        while(c.moveToNext()) {
            val d=VaultFormat.Decoder(c.getBlob(2)); val aliases=VaultKeyRole.entries.map { d.text(64).also(VaultFormat::id) }; d.end()
            val s=SlotPosition(c.getInt(0),c.getBlob(1),aliases,c.getBlob(3),c.getBlob(4),c.getInt(5),c.getBlob(6))
            demand(s.generation.size==32 && s.header.size==VaultFormat.HEADER_BYTES && s.allocation.size==VaultFormat.ALLOCATION_BYTES && s.replacement.size==512)
            result.add(s)
        }; result
    }
    fun position(index:Int) = positions().singleOrNull { it.index==index } ?: throw VaultException(VaultError.STALE)
    /** Whether slot [index] is still READY with this [generation], [header] and [aliases] - the open session's check before and
     * after every vault operation. The kept rows are compared, never handed out. */
    fun stillReady(index:Int,generation:ByteArray,header:ByteArray,aliases:List<String>):Boolean {
        val memo = db.scratch(PositionsMemo::class.java) { PositionsMemo() }
        val kept = memo?.list?.takeIf { memo.writes == slotWrites }
                // the same session's own values against the same kept rows, unchanged since, were found matching already.
        if (memo != null && kept != null && memo.okList === kept && memo.okIndex == index && memo.okGeneration === generation &&
            memo.okHeader === header && memo.okAliases === aliases) return true
        val list = kept ?: run { val writes = slotWrites; val read = readPositions()
            if (memo != null) { memo.writes = writes; memo.list = read.map { it.deep() }; memo.okGeneration = null }; read }
        val s = list.singleOrNull { it.index==index } ?: throw VaultException(VaultError.STALE)
        val ok = s.state==READY && VaultFormat.equal(s.generation,generation) && VaultFormat.equal(s.header,header) && s.aliases==aliases
        if (ok && memo != null && memo.list != null && memo.writes == slotWrites) {
            memo.okList = memo.list; memo.okIndex = index; memo.okGeneration = generation; memo.okHeader = header; memo.okAliases = aliases }
        return ok
    }
    fun binding(s:SlotPosition,domain:String,salt:ByteArray=byteArrayOf()) = VaultFormat.context(domain, install,
        VaultFormat.int(s.index),s.generation,aliasesEncoded(s.aliases),VaultFormat.int(VaultFormat.PROFILE),VaultFormat.int(mode.ordinal),salt)
    private fun secretBytes(s:SlotPosition,k:SlotSecrets) = VaultFormat.pack {
        bytes(binding(s,"secrets")); int(k.kind); text(k.account.server); text(k.account.account)
        listOf(k.root,k.history,k.index,k.inboxPublic,k.inboxSecret).forEach { bytes(it) }
    }
    private fun freshSecrets(kind:Int,account:HistoryAccount):SlotSecrets {
        val (pk,sk)=crypto.boxKeys()
        // Point 50 (audit 2026-10-13): a failed self-check wipes the fresh key pair instead of dropping it.
        try {
            val sample=crypto.random(32)
            try {
                val sealed=crypto.seal(sample,pk)
                val opened=crypto.open(sealed,pk,sk)
                try { demand(VaultFormat.equal(sample,opened)) } finally { opened.fill(0) }
            } finally { sample.fill(0) }
        } catch(error:Throwable) { pk.fill(0);sk.fill(0);throw error }
        return SlotSecrets(kind,account,crypto.random(32),crypto.random(32),crypto.random(32),pk,sk)
    }
    private fun header(s:SlotPosition,code:ByteArray,k:SlotSecrets):ByteArray {
        val raw=secretBytes(s,k)
        return try { wrapHeader(s,code,raw) } finally { raw.fill(0) }
    }
    private fun wrapHeader(s:SlotPosition,code:ByteArray,raw:ByteArray):ByteArray=sealHeader(s,code,raw).use { it.header }
    /** A header with what made it: the READ-wrapped secrets and the code's wrap key (both wiped on close). */
    private class SealedHeader(val header:ByteArray,val wrapped:ByteArray,val key:ByteArray):java.io.Closeable {
        override fun close() { wrapped.fill(0);key.fill(0) }
    }
    private fun sealHeader(s:SlotPosition,code:ByteArray,raw:ByteArray):SealedHeader =
        headerParts(s,raw).use { p -> sealWith(s,p,headerKey(s,code,p)) }
    /** A header's Keystore steps, done before its Argon2: a fresh salt, the READ-wrapped secrets, the pepper (both wiped on
     * close). Split from [sealHeader] so a new vault's four headers derive their keys at once ([finishEmpty]). */
    private class HeaderParts(val salt:ByteArray,val wrapped:ByteArray,val pepper:ByteArray):java.io.Closeable {
        override fun close() { wrapped.fill(0);pepper.fill(0) }
    }
    private fun headerParts(s:SlotPosition,raw:ByteArray):HeaderParts {
        val salt=crypto.random(16)
        val wrapped=keys.wrap(s.alias(VaultKeyRole.READ),raw,binding(s,"read",salt))
        val pepper=try { keys.mac(s.alias(VaultKeyRole.PEPPER),binding(s,"pepper",salt)) } catch(e:Throwable) { wrapped.fill(0);throw e }
        return HeaderParts(salt,wrapped,pepper)
    }
    /** The code's wrap key for a header made of [p] (the Argon2). */
    private fun headerKey(s:SlotPosition,code:ByteArray,p:HeaderParts)=crypto.derive(code,p.salt,p.pepper,binding(s,"wrap",p.salt))
    /** The header sealed with [key], which the result takes (wiped with it, or at once if sealing fails). */
    private fun sealWith(s:SlotPosition,p:HeaderParts,key:ByteArray):SealedHeader {
        try {
            val plain=crypto.padded(p.wrapped,VaultFormat.HEADER_BYTES-16-40)
            try { return SealedHeader(p.salt+crypto.encrypt(plain,binding(s,"header",p.salt),key),p.wrapped.copyOf(),key) }
            finally { plain.fill(0) }
        } catch(e:Throwable) { key.fill(0);throw e }
    }
    /** Always four Argon2 evaluations, including failure/empty slots; no early match return. Device profile 2026-10-15
     * (Fold5): the four ran one after another on every PIN; they now run at once ([deriveAll]) and are all joined first. */
    fun candidates(code:ByteArray):List<Pair<SlotPosition,ByteArray>> {
        val started=System.nanoTime()
        try { return candidatesTimed(code) }
        finally { if(com.skammessenger.BuildConfig.QA_BUILD)android.util.Log.w("SKAM","timing: vault pass ${(System.nanoTime()-started)/1_000_000} ms") }
    }
    private fun candidatesTimed(code:ByteArray):List<Pair<SlotPosition,ByteArray>> {
        val matches= mutableListOf<Pair<SlotPosition,ByteArray>>(); var broken=false
        try {
        val slots=positions().onEach { demand(it.state==READY,VaultError.UNAVAILABLE) }
        val salts=slots.map { it.header.copyOfRange(0,16) }
        val peppers=slots.mapIndexed { i,s -> try { keys.mac(s.alias(VaultKeyRole.PEPPER),binding(s,"pepper",salts[i])) }
            catch (_:Exception) { broken=true;crypto.random(32) } }
        val derived=try { deriveAll(code,slots,salts,peppers) } finally { peppers.forEach { it.fill(0) } }
        try { for((i,s) in slots.withIndex()) {
            val key=derived[i]
            val plain=try { crypto.decrypt(s.header.copyOfRange(16,s.header.size),binding(s,"header",salts[i]),key) } finally { key.fill(0) }
            if(plain!=null) try { matches.add(s to crypto.unpad(plain)) } catch (_:Exception) { broken=true } finally { plain.fill(0) }
        } } finally { derived.forEach { it.fill(0) } }
        if(broken || matches.size>1) { matches.forEach { it.second.fill(0) };throw VaultException(if(broken)VaultError.UNAVAILABLE else VaultError.CONFLICT) }
        return matches
        } catch(e:Throwable) { matches.forEach { it.second.fill(0) };throw e }
    }
    /** The wrap key of each slot: all at once on a phone with a core for each (4 x 64 MiB, the peak of one PasswordKdf v2
     * evaluation), every one joined before any is used; a parallel pass that fails is wiped and run again one at a time. */
    private fun deriveAll(code:ByteArray,slots:List<SlotPosition>,salts:List<ByteArray>,peppers:List<ByteArray>):List<ByteArray> =
        deriveEach(slots.size) { i -> crypto.derive(code,salts[i],peppers[i],binding(slots[i],"wrap",salts[i])) }
    /** [one] for each of [n] indexes, as [deriveAll] runs them (a new vault's empty headers use it too, [finishEmpty]). */
    private fun deriveEach(n:Int,one:(Int)->ByteArray):List<ByteArray> {
        if(n>1 && Runtime.getRuntime().availableProcessors()>=n) {
            val pool=java.util.concurrent.Executors.newFixedThreadPool(n)
            try {
                val futures=(0 until n).map { i -> pool.submit(java.util.concurrent.Callable { one(i) }) }
                var interrupted=false
                val results=futures.map { future ->
                    var result:Result<ByteArray>?=null
                    while(result==null) {
                        result=try { Result.success(future.get()) }
                            catch(_:InterruptedException) { interrupted=true;null }
                            catch(e:java.util.concurrent.ExecutionException) { Result.failure(e.cause ?: e) }
                    }
                    result
                }
                if(interrupted)Thread.currentThread().interrupt()
                if(results.all { it.isSuccess })return results.map { it.getOrThrow() }
                results.forEach { it.getOrNull()?.fill(0) }
            } finally { pool.shutdown() }
        }
        val out=ArrayList<ByteArray>(n)
        try { for(i in 0 until n)out.add(one(i)) } catch(e:Throwable) { out.forEach { it.fill(0) };throw e }
        return out
    }
    private fun openHeader(s:SlotPosition,wrapped:ByteArray)=
        keys.unwrap(s.alias(VaultKeyRole.READ),wrapped,binding(s,"read",s.header.copyOfRange(0,16)))
    fun secrets(s:SlotPosition,wrapped:ByteArray):SlotSecrets {
        val started=System.nanoTime()
        val plain=try { openHeader(s,wrapped) } finally { unwraps.incrementAndGet();unwrapNanos.addAndGet(System.nanoTime()-started) }
        return try { decodeSecrets(s,plain) } finally { plain.fill(0) }
    }
    /** The position a background record names, checked as [openSealed] checks a
     * sealed opener's (READY, the same generation and binding). A slot erased or re-occupied since is STALE. */
    internal fun backgroundPosition(index:Int,generation:ByteArray,bound:ByteArray):SlotPosition {
        demand(index in 0 until VaultFormat.SLOTS,VaultError.CORRUPT)
        val s=position(index)
        demand(s.state==READY && VaultFormat.equal(s.generation,generation) && VaultFormat.equal(bound,binding(s,"background")),VaultError.STALE)
        return s
    }
    private fun decodeSecrets(s:SlotPosition,plain:ByteArray):SlotSecrets {
        val d=VaultFormat.Decoder(plain);demand(VaultFormat.equal(d.bytes(1024),binding(s,"secrets")))
        val kind=d.int()
        // Until the complete erasure/rebuild dispatcher is ready, ordinary unlock never accepts duress.
        demand(kind!=DuressHeader.KIND,VaultError.LOCKED);demand(kind in 0..1)
        val account=HistoryAccount(d.text(256),d.text(43))
        val fields=mutableListOf<ByteArray>()
        try {
            repeat(5) { fields.add(d.bytes(32));demand(fields.last().size==32) };d.end()
            return SlotSecrets(kind,account,fields[0],fields[1],fields[2],fields[3],fields[4])
        } catch(e:Throwable) { fields.forEach { it.fill(0) };throw e }
    }
    /** The duress header only ever stores this capsule. Deleting the decoy READ key makes it unreadable. */
    internal fun wrapDecoy(decoy:SlotPosition,k:SlotSecrets):ByteArray {
        demand(db.sql.inTransaction(),VaultError.INVALID)
        val raw=secretBytes(decoy,k)
        return try { keys.wrap(decoy.alias(VaultKeyRole.READ),raw,binding(decoy,"duress-decoy")) } finally { raw.fill(0) }
    }
    internal fun openDecoy(decoy:SlotPosition,capsule:ByteArray):SlotSecrets {
        val plain=try { keys.unwrap(decoy.alias(VaultKeyRole.READ),capsule,binding(decoy,"duress-decoy")) }
            catch(e:Exception) { throw e as? VaultException ?: VaultException(VaultError.STALE) }
        return try { decodeSecrets(decoy,plain) } finally { plain.fill(0) }
    }
    internal fun duress(s:SlotPosition,wrapped:ByteArray):DuressHeader {
        val plain=openHeader(s,wrapped)
        return try {
            val d=VaultFormat.Decoder(plain);demand(VaultFormat.equal(d.bytes(1024),binding(s,"secrets")))
            demand(d.int()==DuressHeader.KIND,VaultError.CONFLICT)
            DuressHeader.decode(plain,binding(s,"secrets"))
        } finally { plain.fill(0) }
    }
    /** Conservative durable occupancy, not a count, selector or ordinary-account
     * admission. Reuses vacancy proof; never tries a code against occupied headers.
     * A pending erase/replacement must be recovered by reopening, not called empty. */
    internal fun hasAccounts():Boolean {
        demand(keys.deviceUnlocked(),VaultError.LOCKED)
        val current=positions()
        demand(current.size==VaultFormat.SLOTS &&
            current.map {it.index}==(0 until VaultFormat.SLOTS).toList(),VaultError.CORRUPT)
        demand(current.all {it.state==READY},VaultError.STALE)
        // A startup profile once showed 23 s in candidates from hasAccounts before the PIN screen. The slots were proved vacant one by one in order, four Argon2 runs for each vacant slot before the first
        // occupied one - up to twelve, about 0.2 s each on a phone, and the time told which slot holds the account. Every slot's
        // allocation capsule is unwrapped first now (Keystore only): an occupied slot's capsule does not unwrap, so a vault
        // with an account answers true at once, in the same time whichever slot it is. Only a vault whose every capsule unwraps
        // - one that looks wholly vacant - runs the full proof as before; a vacant slot that fails it still throws. A slot proved
        // vacant on the same rows is not proved again (vacantWith).
        val capsules=current.map { s -> try { keys.unwrap(s.alias(VaultKeyRole.ALLOCATION),s.allocation,binding(s,"allocation")) }
            catch(_:Exception) { null } }
        try {
            val occupied=capsules.any { it==null } || current.indices.any { !vacantWith(current[it],capsules[it]!!) }
            demand(keys.deviceUnlocked(),VaultError.LOCKED)
            return occupied
        } finally { capsules.forEach { it?.fill(0) } }
    }

    /** Vacant allocation capsules only. A failed occupied capsule never opens its account header. */
    private fun vacant(s:SlotPosition):Boolean {
        val padded=try { keys.unwrap(s.alias(VaultKeyRole.ALLOCATION),s.allocation,binding(s,"allocation")) }
            catch(_:Exception) { return false }
        return try { vacantWith(s,padded) } finally { padded.fill(0) }
    }
    /** [padded]: this slot's unwrapped allocation capsule (the caller wipes it). */
    private fun vacantWith(s:SlotPosition,padded:ByteArray):Boolean {
        val rows=positions().let { now -> if(now.singleOrNull { it.index==s.index }?.let { same(it,s) }==true)rowsDigest(now) else null }
        if(rows!=null && provedVacant(rows,s.index)) {
            if(com.skammessenger.BuildConfig.QA_BUILD)android.util.Log.w("SKAM","timing: vault vacancy already proved")
            return true
        }
        val emptyCode=crypto.unpad(padded)
        try {
            val matches=candidates(emptyCode)
            try {
                demand(matches.size==1 && matches[0].first.index==s.index)
                secrets(s,matches[0].second).use { demand(it.kind==0) }
                // Remembered only for the rows the proof itself ran on (candidates read them again).
                if(rows!=null && java.security.MessageDigest.isEqual(rows,rowsDigest(positions())))rememberVacant(rows,s.index)
                return true
            } finally { matches.forEach { it.second.fill(0) } }
        } finally { emptyCode.fill(0) }
    }
    // 2026-11-27 (a clean emulator: from «Создать аккаунт» to the list about 14 s). One
    // creation proved the same vacancy again and again - the start look, the bootstrap's hasAccounts, firstVacant, occupy -
    // each proof a full four-slot Argon2 pass. A slot proved vacant is remembered for exactly the four slot rows it was proved
    // on (the proof also shows its empty code opens no other header); any write gives other rows and the proof runs again.
    // The callers still unwrap its allocation capsule every time (Keystore: an occupied slot's does not unwrap), so a taken
    // slot answers as before and the time still does not tell which one it is. Memory only, and forgotten at any slot write
    // and when the store locks (review 2026-11-27: which positions are vacant tells how many accounts the phone holds).
    private fun provedVacant(rows:ByteArray,index:Int)=synchronized(proofLock) {
        provenRows?.let { java.security.MessageDigest.isEqual(it,rows) }==true && index in provenVacant }
    private fun rememberVacant(rows:ByteArray,index:Int)=synchronized(proofLock) {
        if(provenRows?.let { java.security.MessageDigest.isEqual(it,rows) }!=true) { provenRows=rows;provenVacant.clear() }
        provenVacant.add(index)
    }
    /** Drops every remembered vacancy proof (any thread; no other monitor). */
    fun forgetVacancy()=synchronized(proofLock) { provenRows=null;provenVacant.clear() }
    private fun same(a:SlotPosition,b:SlotPosition)=a.index==b.index && a.state==b.state && a.aliases==b.aliases &&
        VaultFormat.equal(a.generation,b.generation) && VaultFormat.equal(a.header,b.header) &&
        VaultFormat.equal(a.allocation,b.allocation) && VaultFormat.equal(a.replacement,b.replacement)
    /** SHA-256 of every slot row as read (a vacancy proof's whole input besides the Keystore). */
    private fun rowsDigest(rows:List<SlotPosition>):ByteArray=java.security.MessageDigest.getInstance("SHA-256").run {
        for(s in rows) {
            update(VaultFormat.int(s.index));update(s.generation);update(VaultFormat.int(s.aliases.size))
            for(alias in s.aliases) { val bytes=alias.toByteArray(Charsets.UTF_8);update(VaultFormat.int(bytes.size));update(bytes) }
            update(s.header);update(s.allocation);update(VaultFormat.int(s.state));update(s.replacement)
        }
        digest()
    }
    /** Biometric convenience unlock (DURESS-LOCK-AND-VAULTS-SPEC §4): this open ordinary slot's secrets under its
     * own READ key, bound to the slot and its generation but NOT to the header salt, so a code change keeps it
     * while erasing the slot (its READ key) erases it. Sealed again under the biometric key by the store. */
    internal fun biometricInner(opened:OpenedSlot):ByteArray=sealedInner(opened,"biometric")
    /** The same inner capsule for each sealed opener: the fingerprint and
     * the opening without a code, its [domain] in the READ binding, so one opener's capsule never
     * opens under the other's name. */
    internal fun sealedInner(opened:OpenedSlot,domain:String):ByteArray {
        demand(domain in SEALED_DOMAINS,VaultError.INVALID)
        val plain=openHeader(opened.slot,opened.wrapped)
        try {
            decodeSecrets(opened.slot,plain).use { demand(it.kind==1,VaultError.LOCKED) }
            return keys.wrap(opened.slot.alias(VaultKeyRole.READ),plain,binding(opened.slot,"$domain-read"))
        } finally { plain.fill(0) }
    }
    /** Opens exactly the slot a biometric seal names, as a code unlock would: the same generation and binding,
     * an ordinary kind, and a READ wrapping for the CURRENT header handed to the session. A slot erased or
     * re-occupied since is STALE. No Argon2 pass runs, so nothing is learned about the other positions. */
    internal fun openBiometric(index:Int,generation:ByteArray,bound:ByteArray,inner:ByteArray):OpenedSlot=
        openSealed("biometric",index,generation,bound,inner)
    /** [openBiometric] for each sealed opener's [domain]. For the opening
     * without a code a READ key failure of a slot whose generation still matches is a key or lock failure, never STALE -
     * that record is the account's only opener and STALE drops it; the fingerprint keeps its original STALE. */
    internal fun openSealed(domain:String,index:Int,generation:ByteArray,bound:ByteArray,inner:ByteArray):OpenedSlot {
        demand(domain in SEALED_DOMAINS,VaultError.INVALID)
        demand(keys.deviceUnlocked(),VaultError.LOCKED);demand(index in 0 until VaultFormat.SLOTS,VaultError.CORRUPT)
        val s=position(index)
        demand(s.state==READY && VaultFormat.equal(s.generation,generation) && VaultFormat.equal(bound,binding(s,domain)),VaultError.STALE)
        val plain=try { keys.unwrap(s.alias(VaultKeyRole.READ),inner,binding(s,"$domain-read")) }
            catch(_:java.security.GeneralSecurityException) {
                throw VaultException(if(domain=="biometric")VaultError.STALE else if(keys.deviceUnlocked())VaultError.UNAVAILABLE else VaultError.LOCKED)
            }
        try {
            val account=decodeSecrets(s,plain).use { demand(it.kind==1,VaultError.LOCKED);it.account }
            val wrapped=keys.wrap(s.alias(VaultKeyRole.READ),plain,binding(s,"read",s.header.copyOfRange(0,16)))
            return OpenedSlot(s,wrapped,account)
        } finally { plain.fill(0) }
    }
    /** How many positions are proven vacant. Every allocation capsule is unwrapped first
     * (Keystore only: an occupied position's does not unwrap) and only those get the full proof, so the time does not tell
     * which position is taken; no occupied header is ever opened. */
    internal fun vacantCount():Int {
        demand(keys.deviceUnlocked(),VaultError.LOCKED)
        val current=positions()
        demand(current.size==VaultFormat.SLOTS && current.map {it.index}==(0 until VaultFormat.SLOTS).toList(),VaultError.CORRUPT)
        demand(current.all {it.state==READY},VaultError.STALE)
        val capsules=current.map { s -> try { keys.unwrap(s.alias(VaultKeyRole.ALLOCATION),s.allocation,binding(s,"allocation")) }
            catch(_:Exception) { null } }
        try {
            val vacant=current.indices.count { i -> capsules[i]?.let { c -> try { vacantWith(current[i],c) } catch(_:VaultException) { false } } ?: false }
            demand(keys.deviceUnlocked(),VaultError.LOCKED)
            return vacant
        } finally { capsules.forEach { it?.fill(0) } }
    }
    /** Whether every position except [index] is proven vacant - no other
     * account and no duress header. Three full four-slot passes (unless proved on the same rows already); an unreadable
     * capsule counts as occupied, and no
     * occupied header is ever opened. */
    internal fun onlyOccupied(index:Int):Boolean {
        demand(keys.deviceUnlocked(),VaultError.LOCKED)
        val current=positions()
        demand(current.size==VaultFormat.SLOTS && current.map {it.index}==(0 until VaultFormat.SLOTS).toList(),VaultError.CORRUPT)
        demand(current.all {it.state==READY},VaultError.STALE)
        val alone=current.filter {it.index!=index}.all {vacant(it)}
        demand(keys.deviceUnlocked(),VaultError.LOCKED)
        return alone
    }
    /** The first vacant position for a new ordinary account (the same order duress uses; the index is never
     * visible outside native code). Each check is a full four-slot pass unless proved on the same rows already. */
    fun firstVacant():Int {
        demand(keys.deviceUnlocked(),VaultError.LOCKED)
        return positions().firstOrNull { it.state==READY && vacant(it) }?.index ?: throw VaultException(VaultError.FULL)
    }
    /** Caller atomically publishes the descriptor and all cells in this same FULL transaction. */
    internal fun occupyDuress(code:ByteArray,payload:DuressHeader):SlotPosition {
        demand(db.sql.inTransaction(),VaultError.INVALID);demand(keys.deviceUnlocked(),VaultError.LOCKED)
        val collisions=candidates(code)
        if(collisions.isNotEmpty()) { collisions.forEach { it.second.fill(0) };throw VaultException(VaultError.CONFLICT) }
        val slot=positions().firstOrNull { it.state==READY && vacant(it) } ?: throw VaultException(VaultError.FULL)
        demand(slot.index!=payload.decoyIndex,VaultError.INVALID)
        val raw=payload.encode(binding(slot,"secrets"))
        val header=try { wrapHeader(slot,code,raw) } finally { raw.fill(0) }
        demand(keys.deviceUnlocked(),VaultError.LOCKED)
        demand(slotWrite().update("slots",values(slot.copy(header=header,allocation=crypto.random(VaultFormat.ALLOCATION_BYTES))),
            "position=?",arrayOf(slot.index.toString()))==1)
        return position(slot.index)
    }
    internal fun rewrapDuress(slot:SlotPosition,code:ByteArray,payload:DuressHeader) {
        demand(db.sql.inTransaction(),VaultError.INVALID);demand(keys.deviceUnlocked(),VaultError.LOCKED)
        val current=position(slot.index)
        demand(current.state==READY && VaultFormat.equal(current.generation,slot.generation) &&
            VaultFormat.equal(current.header,slot.header),VaultError.STALE)
        val collisions=candidates(code)
        try { demand(collisions.all { it.first.index==slot.index },VaultError.CONFLICT) }
        finally { collisions.forEach { it.second.fill(0) } }
        val raw=payload.encode(binding(slot,"secrets"))
        val header=try { wrapHeader(slot,code,raw) } finally { raw.fill(0) }
        demand(keys.deviceUnlocked(),VaultError.LOCKED)
        demand(slotWrite().update("slots",values(current.copy(header=header)),"position=?",arrayOf(slot.index.toString()))==1)
    }
    /** The open ordinary account's own header under a new code: the same secrets (decoded from the open
     * session's wrapped copy), a fresh salt and READ wrapping; the new code must open no other slot. */
    internal fun rewrapAccount(slot:SlotPosition,wrapped:ByteArray,code:ByteArray) {
        demand(db.sql.inTransaction(),VaultError.INVALID);demand(keys.deviceUnlocked(),VaultError.LOCKED)
        val current=position(slot.index)
        demand(current.state==READY && VaultFormat.equal(current.generation,slot.generation) &&
            VaultFormat.equal(current.header,slot.header) && current.aliases==slot.aliases,VaultError.STALE)
        val collisions=candidates(code)
        try { demand(collisions.all { it.first.index==slot.index },VaultError.CONFLICT) }
        finally { collisions.forEach { it.second.fill(0) } }
        val header=secrets(slot,wrapped).use { demand(it.kind==1,VaultError.LOCKED);header(slot,code,it) }
        demand(keys.deviceUnlocked(),VaultError.LOCKED)
        demand(slotWrite().update("slots",values(current.copy(header=header)),"position=?",arrayOf(slot.index.toString()))==1)
    }
    /** Empty headers for slots still being built: a new vault's four, or one after an erase. The Keystore steps run one after another and the Argon2 of all of them at once
     * ([deriveEach], as a PIN's pass); each slot is still written in its own transaction. A new vault's ([remember]) stored
     * headers are then read back with the keys just derived - each opens with its own slot's empty code and holds empty
     * secrets, its capsule unwraps to that code - and the slots are remembered as proved vacant for exactly these rows
     * ([rememberVacant]): the proof would only run the same four random codes against the same four headers again. The four
     * codes are checked to differ; that one of them opens another slot's header, sealed under another random code's key, has
     * a negligible chance (review 2026-11-28). A read-back that fails remembers nothing: the proof runs. */
    private fun finishEmpty(list:List<SlotPosition>,remember:Boolean) {
        // QA timing: the Keystore keys, the Keystore wraps, the Argon2, the writes, the read-back (ms each).
        val marks=LongArray(6).also { it[0]=System.nanoTime() }
        try { finishEmptyTimed(list,remember,marks) }
        finally { if(com.skammessenger.BuildConfig.QA_BUILD)android.util.Log.w("SKAM","timing: vault build ${list.size}: "+
            (1 until 6).joinToString(" ") { i -> if(marks[i]==0L)"-" else ((marks[i]-marks[i-1])/1_000_000).toString() }) }
    }
    private fun finishEmptyTimed(list:List<SlotPosition>,remember:Boolean,marks:LongArray) {
        demand(keys.deviceUnlocked(),VaultError.LOCKED)
        for(s in list) for(role in VaultKeyRole.entries) if(!keys.contains(s.alias(role))) keys.create(s.alias(role),role,mode)
        marks[1]=System.nanoTime()
        fault("provision-keys")
        val codes=ArrayList<ByteArray>();val parts=ArrayList<HeaderParts>();val sealed=ArrayList<SealedHeader>()
        var derived:List<ByteArray> = emptyList()
        try {
            for(s in list) {
                codes.add(crypto.random(32))
                val raw=freshSecrets(0,HistoryAccount("https://unused.invalid","A".repeat(43))).use { secretBytes(s,it) }
                try { parts.add(headerParts(s,raw)) } finally { raw.fill(0) }
            }
            marks[2]=System.nanoTime()
            derived=deriveEach(list.size) { i -> headerKey(list[i],codes[i],parts[i]) }
            marks[3]=System.nanoTime()
            for((i,s) in list.withIndex())sealed.add(sealWith(s,parts[i],derived[i]))
            for((i,s) in list.withIndex()) {
                val a=crypto.padded(codes[i],VaultFormat.ALLOCATION_BYTES-28)
                val allocation=try { keys.wrap(s.alias(VaultKeyRole.ALLOCATION),a,binding(s,"allocation")) } finally { a.fill(0) }
                db.tx { slotWrite().update("slots",values(s.copy(header=sealed[i].header,allocation=allocation,state=READY)),"position=?",arrayOf(s.index.toString()));fault("provision-before-commit") }
            }
            marks[4]=System.nanoTime()
            if(remember)runCatching { rememberBuilt(list,codes,sealed) }
            marks[5]=System.nanoTime()
        } finally { codes.forEach { it.fill(0) };parts.forEach { it.close() };sealed.forEach { it.close() };derived.forEach { it.fill(0) } }
    }
    /** [finishEmpty]'s read-back of a new vault (see there); throws when anything differs, and then nothing is remembered. */
    private fun rememberBuilt(list:List<SlotPosition>,codes:List<ByteArray>,sealed:List<SealedHeader>) {
        demand(keys.deviceUnlocked(),VaultError.LOCKED)
        // A broken random source giving two slots one code: the full proof would answer CONFLICT; so does this.
        for(i in codes.indices) for(j in i+1 until codes.size) demand(!VaultFormat.equal(codes[i],codes[j]),VaultError.CONFLICT)
        val rows=positions()
        for((i,s) in list.withIndex()) {
            val stored=rows.single { it.index==s.index }
            demand(same(stored,s.copy(header=stored.header,allocation=stored.allocation,state=READY)) &&
                VaultFormat.equal(stored.header,sealed[i].header),VaultError.STALE)
            val capsule=keys.unwrap(stored.alias(VaultKeyRole.ALLOCATION),stored.allocation,binding(stored,"allocation"))
            try { val code=crypto.unpad(capsule);try { demand(VaultFormat.equal(code,codes[i])) } finally { code.fill(0) } }
            finally { capsule.fill(0) }
            val salt=stored.header.copyOfRange(0,16)
            val plain=crypto.decrypt(stored.header.copyOfRange(16,stored.header.size),binding(stored,"header",salt),sealed[i].key)
                ?: throw VaultException(VaultError.CORRUPT)
            val wrapped=try { crypto.unpad(plain) } finally { plain.fill(0) }
            try { secrets(stored,wrapped).use { demand(it.kind==0) } } finally { wrapped.fill(0) }
        }
        val digest=rowsDigest(rows)
        list.forEach { rememberVacant(digest,it.index) }
    }
    fun occupy(index:Int,code:ByteArray,account:HistoryAccount):OpenedSlot {
        demand(keys.deviceUnlocked(),VaultError.LOCKED)
        val collisions=candidates(code)
        if(collisions.isNotEmpty()) { collisions.forEach { it.second.fill(0) };throw VaultException(VaultError.CONFLICT) }
        val s=position(index);demand(s.state==READY)
        // A valid allocation capsule is proof of vacancy, never a password bypass for an account.
        val padded=try { keys.unwrap(s.alias(VaultKeyRole.ALLOCATION),s.allocation,binding(s,"allocation")) }
            catch (_:Exception) { throw VaultException(VaultError.CONFLICT) }
        try { demand(vacantWith(s,padded),VaultError.CONFLICT) } finally { padded.fill(0) }
        val raw=freshSecrets(1,account).use { secretBytes(s,it) }
        val sealed=try { sealHeader(s,code,raw) } finally { raw.fill(0) }
        sealed.use { made ->
            db.tx {
                demand(keys.deviceUnlocked(),VaultError.LOCKED)
                slotWrite().update("slots",values(s.copy(header=made.header,allocation=crypto.random(VaultFormat.ALLOCATION_BYTES))),"position=?",arrayOf(index.toString()))
                pool.slotChanged(position(index));fault("occupy-before-commit")
            }
            // The stored header is read back with the wrap key just derived
            // for it, not by a fresh unlock (one more four-slot Argon2 pass). The code opens no other header: the collision
            // pass above checked every slot before the write, and only this slot changed.
            demand(keys.deviceUnlocked(),VaultError.LOCKED)
            val stored=position(index)
            demand(stored.state==READY && VaultFormat.equal(stored.header,made.header),VaultError.STALE)
            val salt=stored.header.copyOfRange(0,16)
            val plain=crypto.decrypt(stored.header.copyOfRange(16,stored.header.size),binding(stored,"header",salt),made.key)
                ?: throw VaultException(VaultError.LOCKED)
            val wrapped=try { crypto.unpad(plain) } finally { plain.fill(0) }
            try {
                demand(VaultFormat.equal(wrapped,made.wrapped),VaultError.LOCKED)
                secrets(stored,wrapped).use { k -> demand(k.kind==1,VaultError.LOCKED);return OpenedSlot(stored,wrapped,k.account) }
            } catch(e:Throwable) { wrapped.fill(0);throw e }
        }
    }
    /** [onDuress]: The code opened the duress header; the store's dispatcher erases the hidden
     * accounts and answers the decoy. Without it a duress header answers like a wrong code, as before. */
    fun unlock(code:ByteArray,noMatch:((VaultException)->Unit)?=null,onDuress:((SlotPosition,DuressHeader)->OpenedSlot)?=null):OpenedSlot {
        demand(keys.deviceUnlocked(),VaultError.LOCKED)
        val matches=candidates(code)
        if(matches.isEmpty()) {
            // candidates returned after ALL KDF/wipe stacks. No selected-slot/duress/device failure is classified here.
            val refused=VaultException(VaultError.LOCKED);noMatch?.invoke(refused);throw refused
        }
        demand(matches.size==1,VaultError.LOCKED)
        val (s,wrapped)=matches.single()
        if(onDuress!=null) {
            val header=try { duress(s,wrapped) } catch(e:VaultException) { if(e.code!=VaultError.CONFLICT) { wrapped.fill(0);throw e };null }
                catch(e:Throwable) { wrapped.fill(0);throw e }
            if(header!=null) {
                wrapped.fill(0)
                return try { header.use { onDuress(s,it) } } catch(e:Throwable) { throw e as? VaultException ?: VaultException(VaultError.LOCKED) }
            }
        }
        try {
            secrets(s,wrapped).use { demand(it.kind==1,VaultError.LOCKED);return OpenedSlot(s,wrapped,it.account) }
        } catch(e:Throwable) { wrapped.fill(0);throw e }
    }
    /** The decoy opened from the duress header's capsule, as after its own code: the same
     * generation, an ordinary kind, and a READ wrapping for its CURRENT header handed to the session. */
    internal fun openDecoySlot(index:Int,generation:ByteArray,capsule:ByteArray):OpenedSlot {
        demand(keys.deviceUnlocked(),VaultError.LOCKED);demand(index in 0 until VaultFormat.SLOTS,VaultError.CORRUPT)
        val s=position(index)
        demand(s.state==READY && VaultFormat.equal(s.generation,generation),VaultError.STALE)
        val plain=try { keys.unwrap(s.alias(VaultKeyRole.READ),capsule,binding(s,"duress-decoy")) }
            catch(e:Exception) { throw e as? VaultException ?: VaultException(VaultError.STALE) }
        try {
            val account=decodeSecrets(s,plain).use { demand(it.kind==1,VaultError.LOCKED);it.account }
            val wrapped=keys.wrap(s.alias(VaultKeyRole.READ),plain,binding(s,"read",s.header.copyOfRange(0,16)))
            return OpenedSlot(s,wrapped,account)
        } finally { plain.fill(0) }
    }
    private fun initializePoolReservation() {
        val (pk,sk)=crypto.boxKeys()
        try { db.meta("pool-descriptor",crypto.random(32)+pk) } finally { sk.fill(0) }
        // Used only while first provisioning schema 1, before the controller is installed.
    }
    fun erase(s:SlotPosition) {
        db.tx { pool.prepare(false) } // Fail before erasure intent if published controller state is lost.
        db.tx { stageErase(s) }
        fault("erase-intent-committed")
        finishErase(s.index)
    }
    /** Caller's transaction commits the ERASING intent; keys are deleted only by finishErase after that commit. */
    internal fun stageErase(s:SlotPosition) {
        demand(db.sql.inTransaction(),VaultError.INVALID)
        demand(keys.deviceUnlocked(),VaultError.LOCKED)
        val current=position(s.index)
        demand(current.state==READY && VaultFormat.equal(current.generation,s.generation) &&
            VaultFormat.equal(current.header,s.header) && current.aliases==s.aliases,VaultError.STALE)
        val next=fresh(s.index)
        val body=VaultFormat.pack { bytes(next.generation);next.aliases.forEach { text(it) } }
        val recovery=try { crypto.padded(body,512) } finally { body.fill(0) }
        demand(slotWrite().update("slots",values(current.copy(state=ERASING,replacement=recovery)),"position=?",arrayOf(s.index.toString()))==1)
        fault("erase-intent")
    }
    internal fun finishErase(index:Int) {
        demand(!db.sql.inTransaction(),VaultError.INVALID)
        resumeErase(position(index))
    }
    private fun resumeErase(old:SlotPosition) {
        demand(old.state==ERASING)
        for(role in VaultKeyRole.entries) { keys.delete(old.alias(role));fault("erase-key-${role.name}") }
        val raw=crypto.unpad(old.replacement)
        val d=VaultFormat.Decoder(raw)
        val generation=d.bytes(32);val aliases=VaultKeyRole.entries.map { d.text(64).also(VaultFormat::id) };d.end();raw.fill(0)
        demand(generation.size==32 && aliases.toSet().size==VaultKeyRole.entries.size && aliases.none { it in old.aliases })
        val next=SlotPosition(old.index,generation,aliases,crypto.random(VaultFormat.HEADER_BYTES),crypto.random(VaultFormat.ALLOCATION_BYTES),INITIALIZING,crypto.random(512))
        db.tx { slotWrite().update("slots",values(next),"position=?",arrayOf(old.index.toString()));pool.slotChanged(next);fault("erase-header") }
        fault("erase-replacement-pending")
        finishEmpty(listOf(next),remember=false) // May wait for unlock. Old aliases are already irrecoverable, never recreated.
    }
}
