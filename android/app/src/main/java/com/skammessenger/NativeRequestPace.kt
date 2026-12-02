package com.skammessenger

/**
 * At most [perSecond] native requests in any second on the app's socket (2026-10-07). The server refuses the 21st message
 * of a second on one connection (server/index.js, rateLimitPerSecond), the page paces its own requests to 12 a second
 * (public/js/api.js), and native work comes in bursts (a group key share reads every member's devices back to back): the
 * native side keeps to its own share so the two never meet the limit together. [acquire] waits, off the UI thread, until a
 * request may go; it never drops or reorders one.
 */
internal class NativeRequestPace(
    private val perSecond:Int,
    private val now:()->Long=System::nanoTime,
    private val sleep:(Long)->Unit={ Thread.sleep(it) },
) {
    init { require(perSecond in 1..20) }
    private val sent=java.util.ArrayDeque<Long>()
    fun acquire() {
        while(true) {
            val waitMs=synchronized(sent) {
                val at=now()
                while(sent.isNotEmpty() && at-sent.first()>=SECOND)sent.removeFirst()
                if(sent.size<perSecond) { sent.addLast(at);return }
                (sent.first()+SECOND-at+999_999)/1_000_000
            }
            sleep(maxOf(1L,waitMs))
        }
    }
    private companion object { const val SECOND=1_000_000_000L }
}
