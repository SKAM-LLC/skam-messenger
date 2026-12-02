package com.skammessenger.history

/** Where a pass of received messages spent its time (S23 2026-11-20, ~85 ms a message): nanoseconds per phase, summed until
 * the pass log takes them. Diagnostics only - no content, no ids. */
internal object IntakeClock {
    /** QA builds only. */
    @JvmField val on=com.skammessenger.BuildConfig.QA_BUILD
    val names=arrayOf("index","stored","identity","main","sender","verify","decrypt","history","records","inner")
    private val sums=LongArray(names.size)
    fun add(phase:Int,since:Long) { if(!on)return;val d=System.nanoTime()-since;synchronized(this) { sums[phase]+=d } }
    /** Finer spots of the vault (reads, writes, the cache, crypto) - total ms and count. */
    private val spots=LinkedHashMap<String,LongArray>()
    fun spot(name:String,since:Long,allocSince:Long=-1L) {
        if(!on || !Thread.currentThread().name.startsWith("skam-dm-incom"))return // the intake's own time only
        val d=System.nanoTime()-since
        val b=if(allocSince<0L)0L else (alloc()-allocSince).let { if(it<0L)it+(1L shl 32) else it }
        synchronized(this) { val a=spots.getOrPut(name) { LongArray(3) };a[0]+=d;a[1]++;if(a.size>2)a[2]+=b } }
    /** QA: bytes this thread allocated so far (ART's counting, started once) - each spot
     * of the pass log also says how many kilobytes it allocated ("name ms/count/KB"). */
    @Suppress("DEPRECATION") fun alloc():Long { if(!counting) { counting=true;runCatching { android.os.Debug.startAllocCounting() } }
        return runCatching { android.os.Debug.getThreadAllocSize().toLong() and 0xffffffffL }.getOrDefault(0L) }
    @Volatile private var counting=false
    inline fun <T> spot(name:String,block:()->T):T { if(!on)return block();val a=alloc();val t=System.nanoTime();try { return block() } finally { spot(name,t,a) } }
    /** QA: the runtime's garbage collections and bytes allocated so far, process-wide. */
    fun gc():LongArray = if(!on)LongArray(2) else longArrayOf(stat("art.gc.gc-count"),stat("art.gc.bytes-allocated"))
    private fun stat(key:String)=runCatching { android.os.Debug.getRuntimeStat(key)?.toLong() ?: 0L }.getOrDefault(0L)
    /** QA: the collections and megabytes allocated since [mark] (empty outside QA builds). */
    fun gcSince(mark:LongArray):String { if(!on)return "";val n=gc();return "; gc ${n[0]-mark[0]}, allocated ${(n[1]-mark[1])/1_048_576} MB" }
    @Synchronized fun take():String {
        val out=names.indices.filter { sums[it]>0 }.joinToString(" ") { "${names[it]} ${sums[it]/1_000_000}" }+
            (if(spots.isEmpty())"" else "; "+spots.entries.joinToString(" ") { (k,v) -> "$k ${v[0]/1_000_000}/${v[1]}"+(if(v.size>2 && v[2]>0)"/${v[2]/1024}K" else "") })
        sums.fill(0);spots.clear();return out
    }
}
