package com.skammessenger.history

import android.content.Context
import android.util.AtomicFile
import java.io.File

/** DURESS-SPEC §7: notifications for ONE slot per phone, the one the person chooses (usually the everyday account). A hidden
 * account's notifications (and its route on the server, tied to the phone's one FCM token) would give it away, so no slot
 * takes them by itself: the person turns them on for an account ([take]), which takes them from whichever had them, or off
 * ([release]). Another slot never keeps a route or names. The marker holds the slot's position and generation (random, no
 * account). */
internal object NativePushSlot {
    private val GENERATION=Regex("[0-9a-f]{16,128}")
    private fun file(context:Context)=AtomicFile(File(context.noBackupFilesDir,"native-push-slot-v1/slot.txt"))
    private fun read(context:Context):Pair<Int,String>? = try {
        val target=file(context)
        if(!target.baseFile.exists() && !File(target.baseFile.path+".bak").exists())null
        else String(target.readFully(),Charsets.US_ASCII).split('\n').let { parts ->
            if(parts.size!=3 || parts[0]!="v1")null
            else parts[1].toIntOrNull()?.takeIf { it in 0..63 }?.let { index -> parts[2].takeIf { GENERATION.matches(it) }?.let { index to it } }
        }
    } catch(_:Exception) { null }
    /** The person turned notifications on for the slot at [index] with [generation]: it holds them from now on. */
    @Synchronized fun take(context:Context,index:Int,generation:String) {
        require(index in 0..63 && GENERATION.matches(generation))
        if(read(context)==index to generation)return
        val target=file(context)
        check(target.baseFile.parentFile!!.let { it.isDirectory || it.mkdirs() })
        val stream=target.startWrite()
        try { stream.write("v1\n$index\n$generation".toByteArray(Charsets.US_ASCII));target.finishWrite(stream) }
        catch(e:Exception) { target.failWrite(stream);throw e }
    }
    /** The person turned the phone's notifications off: no slot holds them. */
    @Synchronized fun release(context:Context) { file(context).delete() }
    /** Whether the slot at [index] with [generation] holds the phone's notifications now (nothing is taken). */
    @Synchronized fun holds(context:Context,index:Int,generation:String):Boolean = read(context)==(index to generation)
}
