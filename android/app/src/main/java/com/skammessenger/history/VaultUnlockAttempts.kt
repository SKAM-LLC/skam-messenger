package com.skammessenger.history

import android.content.Context
import android.os.SystemClock
import android.provider.Settings

/** Vault code attempts (DURESS-LOCK-AND-VAULTS-SPEC §4). One counter for the whole vault — never per slot,
 * so it reveals nothing about how many accounts exist — kept natively in the vault database, so it survives
 * restarts. Every check of a code against the slot headers is written BEFORE any key is derived and outside
 * any transaction (a crash mid-derivation or a rolled-back refusal still counts):
 *
 * - an unlock attempt counts as a consecutive failure until it succeeds; a success resets the consecutive
 *   count. From the 5th consecutive failure the next attempt waits 30 s, 1, 5, 15, then 60 min.
 * - every failure also counts in a 24-hour window that a success does NOT reset (a success only takes its own
 *   count back). From 20 failures in the window each further attempt waits 60 min. Without it, whoever knows
 *   one code (the decoy's) could reset the counter between guesses of another account's code.
 * - a NEW code checked for collisions (account creation, code change, duress setup) is a probe: it counts in
 *   the window and never succeeds, because its answer tells whether some account already uses that code.
 *
 * Pauses are measured on the monotonic clock within one boot and, after a reboot, never longer than the time
 * since boot — moving the wall clock forward skips nothing. The optional wipe after 10 attempts is duress
 * execution, out of scope here: not implemented. */
internal class VaultUnlockAttempts(private val db: VaultDatabase, private val clock: Clock) {
    interface Clock { fun wall(): Long; fun elapsed(): Long; fun boot(): Int }

    class System(private val context: Context) : Clock {
        override fun wall() = java.lang.System.currentTimeMillis()
        override fun elapsed() = SystemClock.elapsedRealtime()
        override fun boot() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }

    private class Moment(val wall: Long, val elapsed: Long, val boot: Int)
    /** [last] is the latest counted check; [window] starts the 24-hour count. */
    private class State(val failures: Int, val last: Moment, val windowFailures: Int, val window: Moment)

    /** Milliseconds until the next attempt may be made (0 when none is pending). */
    fun remaining(): Long = read()?.let { remaining(it) } ?: 0L

    /** Counts this unlock-type attempt durably before any derivation; refuses with [VaultError.BACKOFF] while paused. */
    fun begin() = count(consecutive = true, n = 1)
    internal fun beginCaptured(paused:(VaultException)->Unit)=count(consecutive=true,n=1,paused=paused)

    /** Counts [n] new-code collision checks (window only); refuses with [VaultError.BACKOFF] while paused. */
    fun probe(n: Int = 1) = count(consecutive = false, n = n)

    /** The attempt proved an existing code: the consecutive count resets and its own window count goes back. */
    fun succeeded() {
        val s = read() ?: return
        if (s.failures == 0 && s.windowFailures == 0) return
        write(State(0, s.last, maxOf(0, s.windowFailures - 1), s.window))
    }

    /** Consecutive failures counted so far (the attempt in progress included): the unlock screen's warning and tests. */
    internal fun failures(): Int = read()?.failures ?: 0

    private fun count(consecutive: Boolean, n: Int, paused:((VaultException)->Unit)?=null) {
        demand(n in 1..4, VaultError.INVALID)
        val s = read()
        if(s!=null && remaining(s)>0L) {
            val refused=VaultException(VaultError.BACKOFF);paused?.invoke(refused);throw refused
        }
        val now = Moment(clock.wall(), clock.elapsed(), clock.boot())
        val active = s != null && windowActive(s)
        write(State(
            (s?.failures ?: 0) + if (consecutive) 1 else 0, now,
            (if (active) s!!.windowFailures else 0) + n, if (active) s!!.window else now))
    }

    private fun since(m: Moment): Long =
        if (m.boot == clock.boot() && m.boot != -1) (clock.elapsed() - m.elapsed).coerceAtLeast(0)
        else minOf((clock.wall() - m.wall).coerceAtLeast(0), clock.elapsed())

    private fun windowActive(s: State) = s.windowFailures > 0 && since(s.window) < WINDOW

    private fun remaining(s: State): Long {
        val sinceLast = since(s.last)
        val consecutive = if (s.failures == 0) 0L else waitFor(s.failures) - sinceLast
        val window = if (windowActive(s) && s.windowFailures >= WINDOW_LIMIT) WINDOW_PAUSE - sinceLast else 0L
        return maxOf(0L, consecutive, window)
    }

    private fun read(): State? {
        val raw = db.meta(META) ?: return null
        val d = VaultFormat.Decoder(raw)
        val version = d.int(); demand(version == 1 || version == 2)
        val failures = d.int(); val last = Moment(d.long(), d.long(), d.int())
        // Version 1 (before the 24-hour window) carried no window: it starts empty.
        val state = if (version == 1) State(failures, last, 0, last)
            else State(failures, last, d.int(), Moment(d.long(), d.long(), d.int()))
        d.end(); demand(state.failures >= 0 && state.windowFailures >= 0)
        return state
    }

    private fun write(s: State) {
        db.tx { db.meta(META, VaultFormat.pack {
            int(2); int(s.failures); long(s.last.wall); long(s.last.elapsed); int(s.last.boot)
            int(s.windowFailures); long(s.window.wall); long(s.window.elapsed); int(s.window.boot)
        }) }
    }

    companion object {
        private const val META = "unlock-attempts"
        private const val WINDOW = 24 * 60 * 60_000L
        const val WINDOW_LIMIT = 20
        const val WINDOW_PAUSE = 60 * 60_000L
        /** No pause for the first two wrong attempts; from the 3rd it is 5 s and triples each time
         * (5, 15, 45 s, ...), capped at 24 h to stay a sane Long. */
        private const val WAIT_CAP = 24 * 60 * 60_000L
        fun waitFor(failures: Int): Long {
            if (failures < 3) return 0L
            var ms = 5_000L
            repeat(failures - 3) { if (ms < WAIT_CAP) ms *= 3 }
            return minOf(ms, WAIT_CAP)
        }
    }
}
