package com.skammessenger.chats

import android.app.Activity
import android.graphics.Bitmap
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** An avatar full screen in the photo viewer -
 * the small copy at once, the full size read by [full] (off the main thread, decoded at the screen's size), «⋮» with
 * «Сохранить в галерею» and the [extra] items. Main thread. */
internal object AvatarViewer {
    fun open(activity:Activity,ui:WalletUi,title:String,small:Bitmap?,full:()->ByteArray?,alive:()->Boolean,
             extra:List<Pair<String,()->Unit>> = emptyList(),after:List<Pair<String,()->Unit>> = emptyList()):NativePhotoViewer {
        val main=android.os.Handler(android.os.Looper.getMainLooper())
        val side=maxOf(activity.resources.displayMetrics.widthPixels,activity.resources.displayMetrics.heightPixels).coerceAtMost(2560)
        val holder=arrayOfNulls<NativePhotoViewer>(1)
        val viewer=NativePhotoViewer(activity,ui,listOf("avatar"),0,{ small },{ _,done ->
            Thread({ val bytes=runCatching { full() }.getOrNull()
                val got=try { bytes?.let { ChatMedia.decode(it,side) } } finally { bytes?.fill(0) }
                main.post { if(!alive()) { got?.let { if(it.isMutable)it.eraseColor(0);it.recycle() };done(null) } else done(got) } },"skam-avatar-full").apply { isDaemon=true }.start()
        },alive,{ _ ->
            extra.map { (label,run) -> label to { _:Bitmap? -> holder[0]?.close();run() } } +
                (activity.getString(R.string.photo_menu_save) to { b:Bitmap? ->
                    val copy=b?.takeIf { !it.isRecycled }?.let { runCatching { it.copy(Bitmap.Config.ARGB_8888,false) }.getOrNull() }
                    Thread({ val ok=copy!=null && runCatching { PhotoActions.save(activity,copy) }.getOrDefault(false);copy?.recycle()
                        main.post { com.skammessenger.chats.AppNotice.show(activity,activity.getString(if(ok)R.string.photo_saved else R.string.photo_save_failed)) }
                    },"skam-avatar-save").apply { isDaemon=true }.start() }) +
                // [after]: under «Сохранить в галерею».
                after.map { (label,run) -> label to { _:Bitmap? -> holder[0]?.close();run() } }
        },title) { }
        holder[0]=viewer;viewer.show()
        return viewer
    }
}
