package com.skammessenger.wallet

import android.os.Looper
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import com.skammessenger.history.demand

/** The wallet's file lease over its directory (noBackupFilesDir/wallet-v1, named before the account wallet came): every
 * path component is checked before canonicalization can hide a symlink, and the common source gate is held around the job. */
internal object WalletFileGate {
    private fun <T> storage(job: () -> T): T = try { job() }
        catch (e: VaultException) { throw VaultException(e.code) }
        catch (_: Exception) { throw VaultException(VaultError.UNAVAILABLE) }

    private fun stat(file: File) = try { Os.lstat(file.path) }
        catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT) null
            else throw VaultException(VaultError.UNAVAILABLE)
        }

    private fun regular(file: File): Boolean {
        val value = stat(file) ?: return false
        demand(OsConstants.S_ISREG(value.st_mode), VaultError.UNAVAILABLE)
        return true
    }

    /** Check every path component before canonicalization can hide a symlink. */
    internal fun verifyDirectory(file: File): Boolean {
        file.parentFile?.let { if (!verifyDirectory(it)) return false }
        val value = stat(file) ?: return false
        if(OsConstants.S_ISDIR(value.st_mode))return true
        // Android app mount namespaces expose this OS-owned user-0 alias.
        // Permit ONLY that exact protected alias and fixed target; private
        // app/fixture/source symlinks still refuse BEFORE canonicalization.
        val systemData=android.os.Environment.getDataDirectory().absoluteFile
        val userZero=File(systemData,"user/0")
        val aliasTarget=File(systemData,"data")
        if(file.absoluteFile==userZero&&OsConstants.S_ISLNK(value.st_mode)&&
            (value.st_uid==0||value.st_uid==1000)&&Os.readlink(file.path)==aliasTarget.path)
            return verifyDirectory(aliasTarget)
        throw VaultException(VaultError.UNAVAILABLE)
    }

    internal fun <T> sourceGate(root: File, job: () -> T): T {
        // Refuse even an idle UI call before creating/acquiring a filesystem lease.
        if (Looper.myLooper() === Looper.getMainLooper()) throw NativeWalletSourceBusy()
        NativeWalletAtomicSource.worker()
        val parent = storage { root.absoluteFile }
        val gate = File(parent, "wallet-v1")
        fun validate() = storage {
            demand(verifyDirectory(parent), VaultError.UNAVAILABLE)
            verifyDirectory(gate)
            regular(File(gate, ".source-capture.lock"))
        }
        validate()
        return NativeWalletSourceGate.access(gate) {
            validate()
            NativeWalletAtomicSource.worker()
            job()
        }
    }
}
