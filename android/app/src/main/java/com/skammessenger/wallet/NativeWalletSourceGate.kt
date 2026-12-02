package com.skammessenger.wallet

import android.os.Looper
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

internal class NativeWalletSourceBusy:IllegalStateException("Кошелёк занят сохранением данных. Повторите действие.")

/** Shared native legacy-file barrier. Enter BEFORE any source-specific monitor/lock.
 * Same-thread nested access reuses the existing lease; a different root is refused.
 * Holding this gate freezes only participating file APIs, not signing, SDK/network
 * work, UI or other not-yet-integrated control sources.
 * Original vault, signed queues, public controls, watcher files, balance disk
 * local external-wallet JSON files, recovery/export markers and public preferences participate.
 * This temporary exclusion still does not stop or retire producers.
 * No admission, owner association, durable capture/retirement proof or public route. */
internal object NativeWalletSourceGate {
    private val monitor=ReentrantLock(true)
    private val held=ThreadLocal<File?>()
    private fun ui()=Looper.getMainLooper()?.let { Looper.myLooper()===it } ?: false
    private fun lock(channel:FileChannel,onUi:Boolean):FileLock {
        val started=System.nanoTime()
        while(true) {
            val acquired=try { channel.tryLock() }
                catch(_:OverlappingFileLockException) { null }
                catch(_:Exception) { throw VaultException(VaultError.UNAVAILABLE) }
            if(acquired!=null)return acquired
            if(onUi||System.nanoTime()-started>=TimeUnit.SECONDS.toNanos(2))throw NativeWalletSourceBusy()
            try { Thread.sleep(10) }
            catch(_:InterruptedException) { Thread.currentThread().interrupt();throw NativeWalletSourceBusy() }
        }
    }
    /** Nonblocking assertion for native capture guards already inside this lease.
     * Never acquire from a history/source-specific monitor or a precommit callback. */
    internal fun requireHeld(directory:File) {
        val canonical=try { directory.canonicalFile } catch(_:Exception){throw VaultException(VaultError.UNAVAILABLE)}
        if(held.get()!=canonical)throw VaultException(VaultError.UNAVAILABLE)
    }
    /** SDK effects may not run under an outer reentrant file lease. */
    internal fun requireNotHeld(){if(held.get()!=null)throw VaultException(VaultError.CONFLICT)}
    fun <T> access(directory:File,job:()->T):T {
        val canonical=try { directory.canonicalFile }
            catch(_:Exception) { throw VaultException(VaultError.UNAVAILABLE) }
        held.get()?.let { active ->
            if(active!=canonical)throw VaultException(VaultError.CONFLICT)
            return job()
        }
        val onUi=ui()
        val entered=try { if(onUi)monitor.tryLock() else monitor.tryLock(2,TimeUnit.SECONDS) }
            catch(_:InterruptedException) { Thread.currentThread().interrupt();throw NativeWalletSourceBusy() }
        if(!entered)throw NativeWalletSourceBusy()
        try {
            val file=try {
                if(!canonical.isDirectory&&!canonical.mkdirs()&&!canonical.isDirectory)throw VaultException(VaultError.UNAVAILABLE)
                RandomAccessFile(File(canonical,".source-capture.lock"),"rw")
            } catch(_:Exception) { throw VaultException(VaultError.UNAVAILABLE) }
            return file.use { source ->
                lock(source.channel,onUi).use {
                    held.set(canonical)
                    try { job() } finally { held.remove() }
                }
            }
        } finally { monitor.unlock() }
    }
}
