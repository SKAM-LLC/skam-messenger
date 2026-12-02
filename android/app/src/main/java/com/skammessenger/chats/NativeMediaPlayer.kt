package com.skammessenger.chats

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** A video or audio file of a chat played inside the app,
 * from memory (ChatMedia.MemorySource: the decrypted file is never written anywhere), with play/pause, a seek bar, the time
 * and «Сохранить файл» ([save]). The bytes are wiped when it closes. Main thread. */
internal class NativeMediaPlayer private constructor(private val activity:Activity,private val ui:WalletUi,private var data:ByteArray?,
                                                     private val title:String,private val video:Boolean,private val save:()->Unit,
                                                     private val alive:()->Boolean) {
    companion object {
        fun show(activity:Activity,ui:WalletUi,data:ByteArray,title:String,video:Boolean,save:()->Unit,alive:()->Boolean)=
            NativeMediaPlayer(activity,ui,data,title,video,save,alive).also { it.mount() }
    }
    val dialog=Dialog(activity,android.R.style.Theme_Black_NoTitleBar_Fullscreen)
    private val main=Handler(Looper.getMainLooper())
    private var player:MediaPlayer?=null
    private var surface:Surface?=null
    private var closed=false
    private var prepared=false
    private val stage=FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
    private val picture=TextureView(activity)
    private val toggle=ui.iconButton("pause",activity.getString(R.string.media_pause)) { playPause() }.apply { setColorFilter(Color.WHITE) }
    private val seek=SeekBar(activity)
    private val time=TextView(activity).apply { setTextColor(Color.WHITE);textSize=13f;setPadding(ui.dp(8),0,ui.dp(4),0) }

    private fun mount() {
        val bar=LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(4),ui.dp(28),ui.dp(8),ui.dp(8))
            setBackgroundColor(Color.argb(110,0,0,0))
            addView(ui.iconButton("back",activity.getString(R.string.media_close)) { close() }.apply { setColorFilter(Color.WHITE) },
                LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
            addView(TextView(activity).apply { text=title;setTextColor(Color.WHITE);textSize=17f;setPadding(ui.dp(8),0,0,0)
                maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.MIDDLE },LinearLayout.LayoutParams(0,-2,1f))
            addView(ui.iconButton("download",activity.getString(R.string.media_save)) { save() }.apply { setColorFilter(Color.WHITE) },
                LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
        }
        val controls=LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(8),ui.dp(8),ui.dp(16),ui.dp(28))
            setBackgroundColor(Color.argb(110,0,0,0))
            addView(toggle,LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
            addView(seek,LinearLayout.LayoutParams(0,-2,1f))
            addView(time)
        }
        if(video)stage.addView(picture,FrameLayout.LayoutParams(-1,-1,Gravity.CENTER))
        else stage.addView(TextView(activity).apply { text=title;setTextColor(Color.WHITE);textSize=20f;gravity=Gravity.CENTER
            setPadding(ui.dp(24),0,ui.dp(24),0) },FrameLayout.LayoutParams(-1,-2,Gravity.CENTER))
        stage.addView(bar,FrameLayout.LayoutParams(-1,-2,Gravity.TOP))
        stage.addView(controls,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        // Clear of the status bar, a cutout and the navigation buttons (Android 15 draws this window edge to edge).
        ChatInsets.edges(stage) { l,t,r,b ->
            bar.setPadding(ui.dp(4)+l,maxOf(ui.dp(28),t+ui.dp(8)),ui.dp(8)+r,ui.dp(8))
            controls.setPadding(ui.dp(8)+l,ui.dp(8),ui.dp(16)+r,maxOf(ui.dp(28),b+ui.dp(12)))
        }
        // A tap on the picture pauses or plays, as a video player does.
        picture.setOnClickListener { playPause() }
        seek.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar:SeekBar?,value:Int,user:Boolean) { if(user && prepared)runCatching { player?.seekTo(value) };showTime() }
            override fun onStartTrackingTouch(bar:SeekBar?) {}
            override fun onStopTrackingTouch(bar:SeekBar?) {}
        })
        dialog.setContentView(stage)
        com.skammessenger.ScreenCapturePolicy.follow(activity,dialog.window)
        dialog.setOnDismissListener { finish() }
        dialog.show()
        if(video) {
            picture.surfaceTextureListener=object:TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(t:SurfaceTexture,w:Int,h:Int) { surface=Surface(t);start() }
                override fun onSurfaceTextureSizeChanged(t:SurfaceTexture,w:Int,h:Int)=Unit
                override fun onSurfaceTextureDestroyed(t:SurfaceTexture):Boolean { surface?.release();surface=null;return true }
                override fun onSurfaceTextureUpdated(t:SurfaceTexture)=Unit
            }
        } else start()
    }
    private fun start() {
        val bytes=data ?: return
        val p=MediaPlayer()
        try {
            p.setDataSource(ChatMedia.MemorySource(bytes))
            surface?.let { p.setSurface(it) }
            p.setOnPreparedListener { if(closed)return@setOnPreparedListener;prepared=true;seek.max=maxOf(1,it.duration);fit(it.videoWidth,it.videoHeight)
                it.start();toggle.setImageDrawable(ui.icon("pause",Color.WHITE));main.post(tick) }
            p.setOnVideoSizeChangedListener { _,w,h -> fit(w,h) }
            p.setOnCompletionListener { toggle.setImageDrawable(ui.icon("play",Color.WHITE));showTime() }
            p.setOnErrorListener { _,_,_ -> if(!closed) { com.skammessenger.chats.AppNotice.show(activity,R.string.media_failed);close() };true }
            player=p
            p.prepareAsync()
        } catch(_:Throwable) { p.release();com.skammessenger.chats.AppNotice.show(activity,R.string.media_failed);close() }
    }
    /** The picture as large as the screen allows at its own proportions. */
    private fun fit(w:Int,h:Int) {
        if(!video || w<=0 || h<=0 || stage.width==0)return
        val k=minOf(stage.width.toFloat()/w,stage.height.toFloat()/h)
        picture.layoutParams=FrameLayout.LayoutParams((w*k).toInt(),(h*k).toInt(),Gravity.CENTER)
    }
    private fun playPause() {
        val p=player ?: return
        if(!prepared)return
        if(p.isPlaying) { p.pause();toggle.setImageDrawable(ui.icon("play",Color.WHITE)) }
        else { p.start();toggle.setImageDrawable(ui.icon("pause",Color.WHITE));main.removeCallbacks(tick);main.post(tick) }
    }
    // The bar follows the playback while it plays (four times a second), and stops with it.
    private val tick=object:Runnable { override fun run() {
        if(closed)return
        if(!alive()) { close();return }
        val p=player ?: return
        if(!prepared)return
        seek.progress=runCatching { p.currentPosition }.getOrDefault(0);showTime()
        if(runCatching { p.isPlaying }.getOrDefault(false))main.postDelayed(this,250)
    } }
    private fun clock(ms:Int):String { val s=maxOf(0,ms)/1000;return "%d:%02d".format(s/60,s%60) }
    private fun showTime() { time.text=clock(seek.progress)+" / "+clock(seek.max) }
    fun close() { if(!closed)runCatching { dialog.dismiss() };finish() }
    private fun finish() {
        if(closed)return
        closed=true;main.removeCallbacks(tick)
        player?.let { runCatching { it.stop() };it.release() };player=null
        surface?.release();surface=null
        data?.fill(0);data=null
    }
}
