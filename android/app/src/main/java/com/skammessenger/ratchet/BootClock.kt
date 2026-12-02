package com.skammessenger.ratchet

import java.io.File
import java.util.UUID

/**
 * Boot identity plus a monotonic clock for session lifetimes. On Android the token is the
 * kernel boot id and the clock is SystemClock.elapsedRealtime(), so ages stay comparable
 * across process restarts within one boot; where either is unavailable (JVM probes, a
 * device that hides /proc), the token is per process and the clock is nanoTime, and every
 * session from an earlier token is treated as of unknown age and rotated (conservative).
 * Shared by every engine in the process: a reconstructed engine never gets a fresh token.
 */
internal object BootClock {
    val token: String by lazy {
        val bootId = try { File("/proc/sys/kernel/random/boot_id").readText().trim().takeIf { it.length in 8..64 } } catch (_: Exception) { null }
        bootId ?: ("process:" + UUID.randomUUID())
    }
    private val realtime = try { Class.forName("android.os.SystemClock").getMethod("elapsedRealtime") } catch (_: Throwable) { null }
    private val processStart = System.nanoTime()

    /** Milliseconds, monotonic; never negative, never adjusted by the user. */
    fun elapsed(): Long = (try { realtime?.invoke(null) as? Long } catch (_: Throwable) { null }) ?: ((System.nanoTime() - processStart) / 1_000_000)
}
