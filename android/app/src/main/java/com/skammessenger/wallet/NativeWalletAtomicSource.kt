package com.skammessenger.wallet

import android.os.Looper
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import org.json.JSONObject
import com.skammessenger.history.*
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.CharacterCodingException

/** Native-selected legacy file reader. Caller holds the shared source gate before use.
 * May recover an authoritative AtomicFile backup; never writes/generates an empty source
 * or key. Empty bytes mean BOTH names absent. Not authentication/ownership/retirement. */
internal object NativeWalletAtomicSource {
    fun worker(){demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)}
    private fun present(file:java.io.File):Boolean {
        val stat=try { Os.lstat(file.path) } catch(e:ErrnoException) {
            if(e.errno==OsConstants.ENOENT)return false
            throw VaultException(VaultError.UNAVAILABLE)
        }
        demand(OsConstants.S_ISREG(stat.st_mode),VaultError.UNAVAILABLE)
        return true
    }
    fun read(file:AtomicFile,limit:Int):ByteArray {
        worker();demand(limit in 1..16*1024*1024,VaultError.INVALID)
        val base=file.baseFile;val backup=java.io.File(base.path+".bak")
        var buffer:ByteArray?=null
        try {
            val hasBase=present(base);val hasBackup=present(backup)
            if(!hasBase&&!hasBackup)return byteArrayOf()
            // Final symlinks/devices/directories cannot masquerade as a committed source.
            val owned=ByteArray(limit+1);buffer=owned
            val size=file.openRead().use { input ->
                // AtomicFile may log a failed backup rename and still return a stale base.
                demand(!present(backup),VaultError.UNAVAILABLE)
                demand(present(base),VaultError.UNAVAILABLE)
                var n=0
                while(n<owned.size){val got=input.read(owned,n,owned.size-n);if(got<0)break
                    demand(got>0,VaultError.UNAVAILABLE);n+=got}
                n
            }
            demand(size in 1..limit,VaultError.CORRUPT)
            return owned.copyOf(size)
        } catch(e:VaultException){throw VaultException(e.code)}
        catch(_:Exception){throw VaultException(VaultError.UNAVAILABLE)}
        finally { buffer?.fill(0) }
    }
    fun json(bytes:ByteArray):JSONObject = try {
        demand(bytes.isNotEmpty(),VaultError.CORRUPT)
        val text=Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        PotSnapshotJson.parse(text)
    } catch(e:VaultException){throw VaultException(e.code)}
    catch(_:CharacterCodingException){throw VaultException(VaultError.CORRUPT)}
    catch(_:Exception){throw VaultException(VaultError.CORRUPT)}
}
