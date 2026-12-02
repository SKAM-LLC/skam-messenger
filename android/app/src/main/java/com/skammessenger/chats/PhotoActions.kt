package com.skammessenger.chats

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File

/** A shown photo saved to the gallery or handed to another app. A new JPEG from the
 * pixels on screen, so nothing of the original file's metadata goes. Off the main thread. */
internal object PhotoActions {
    /** Into Pictures/SKAM (Android 10+); false when it could not be written. */
    fun save(activity:Activity,bitmap:Bitmap):Boolean {
        if(android.os.Build.VERSION.SDK_INT<29 || bitmap.isRecycled)return false
        val resolver=activity.contentResolver
        val values=ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME,"SKAM_"+java.text.SimpleDateFormat("yyyyMMdd_HHmmss",java.util.Locale.ROOT).format(java.util.Date())+".jpg")
            put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH,"Pictures/SKAM")
            put(MediaStore.Images.Media.IS_PENDING,1)
        }
        val uri=runCatching { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values) }.getOrNull() ?: return false
        val written=runCatching { resolver.openOutputStream(uri)?.use { bitmap.compress(Bitmap.CompressFormat.JPEG,95,it) } ?: false }.getOrDefault(false)
        if(!written) { runCatching { resolver.delete(uri,null,null) };return false }
        runCatching { resolver.update(uri,ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING,0) },null,null) }
        return true
    }
    /** A copy in the app's cache (one file, replaced each time) offered to another app; false when it could not be made. */
    fun share(activity:Activity,bitmap:Bitmap,title:String):Boolean {
        if(bitmap.isRecycled)return false
        val dir=File(activity.cacheDir,"shared").apply { mkdirs() }
        val file=File(dir,"photo.jpg")
        val ok=runCatching { file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG,95,it) } }.getOrDefault(false)
        if(!ok)return false
        val uri=runCatching { FileProvider.getUriForFile(activity,activity.packageName+".fileprovider",file) }.getOrNull() ?: return false
        val send=Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        activity.runOnUiThread { runCatching { activity.startActivity(Intent.createChooser(send,title).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } }
        return true
    }
    /** The shared copy goes (a lock, the app closing). */
    fun forget(activity:Activity) { runCatching { File(File(activity.cacheDir,"shared"),"photo.jpg").delete() } }
}
