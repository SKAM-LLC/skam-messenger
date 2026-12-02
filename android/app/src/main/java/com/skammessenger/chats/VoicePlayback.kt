package com.skammessenger.chats

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** A voice message goes on when its chat closes and with the screen off, and a pause keeps its
 * place (it began again from the start, and a tap in its first second did nothing). One at a time for the open account: its
 * bytes stay in memory only while it plays or waits paused, and a lock of SKAM (NativeTextPlugin.lock) ends it. Another app
 * taking the sound (a call) pauses it. The bars under the screens' headers ([VoiceBar]) show it. Main thread. */
internal object VoicePlayback {
    /** The one under way: its message [key], its chat ([chat]: "dm:<peer>" / "group:<id>", where the bar's tap goes), the
     * name the bar shows and its length. */
    data class Item(val key:String,val chat:String?,val name:String,val durationMs:Long)
    var item:Item?=null; private set
    var paused=false; private set
    /** The plugin opens [chat] (a tap on the bar). */
    var onOpen:((String)->Unit)?=null
    private var player:MediaPlayer?=null
    private var data:ByteArray?=null
    // The player has its file open: asked its place while it still prepares, it reports error -38.
    private var ready=false
    private var audio:AudioManager?=null
    private var focus:AudioFocusRequest?=null
    private var held=false
    private val lost=AudioManager.OnAudioFocusChangeListener { change ->
        if(change==AudioManager.AUDIOFOCUS_LOSS || change==AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)main.post { pause() } }
    private val main=Handler(Looper.getMainLooper())
    private val listeners=LinkedHashSet<()->Unit>()
    private val tick=object:Runnable { override fun run() { if(player==null || paused)return;changed();main.postDelayed(this,200) } }

    fun listen(l:()->Unit) { listeners.add(l) }
    fun unlisten(l:()->Unit) { listeners.remove(l) }
    private fun changed() { for(l in listeners.toList())runCatching { l() };VoiceBar.update() }

    fun current(key:String)=item?.key==key
    fun playing(key:String)=item?.key==key && !paused
    fun position():Long = player?.takeIf { ready }?.let { p -> runCatching { p.currentPosition.toLong() }.getOrNull() } ?: 0L
    fun progress():Float {
        val p=player?.takeIf { ready } ?: return 0f
        return runCatching { if(p.duration>0)p.currentPosition.toFloat()/p.duration else 0f }.getOrDefault(0f)
    }

    /** [bytes] of [item] from its start; taken: wiped when it ends. [failed]: the player refused them. */
    fun start(context:Context,item:Item,bytes:ByteArray,failed:()->Unit) {
        stop()
        val p=MediaPlayer()
        try {
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            p.setDataSource(ChatMedia.MemorySource(bytes))
            p.setOnCompletionListener { if(player===p)stop() }
            p.setOnErrorListener { _,_,_ -> if(player===p) { stop();failed() };true }
            p.setOnPreparedListener { if(player!==p)return@setOnPreparedListener
                ready=true
                if(!paused && takeFocus(context)) { p.start();main.removeCallbacks(tick);main.post(tick) } else paused=true
                changed() }
            player=p;data=bytes;this.item=item;paused=false;ready=false
            p.prepareAsync()
        } catch(_:Throwable) {
            p.release();bytes.fill(0)
            if(player===p) { player=null;data=null;this.item=null }
            failed()
        }
        changed()
    }
    fun toggle(context:Context) { if(item==null)return;if(paused)resume(context) else pause() }
    fun pause() {
        val p=player ?: return
        paused=true
        if(ready)runCatching { if(p.isPlaying)p.pause() }
        dropFocus() // Another app's sound is not held back while this one waits.
        main.removeCallbacks(tick);changed()
    }
    fun resume(context:Context) {
        val p=player ?: return
        if(ready && !takeFocus(context))return
        paused=false
        if(ready) { runCatching { p.start() };main.removeCallbacks(tick);main.post(tick) }
        changed()
    }
    /** Ends it (a lock, ✕, its end, another one): the player goes and its bytes are wiped. */
    fun stop() {
        main.removeCallbacks(tick)
        player?.let { runCatching { it.stop() };it.release() };player=null;ready=false;paused=false
        data?.fill(0);data=null
        dropFocus()
        val had=item!=null;item=null
        if(had)changed()
    }
    private fun takeFocus(context:Context):Boolean {
        val am=audio ?: (context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.also { audio=it } ?: return true
        val got=if(android.os.Build.VERSION.SDK_INT>=26) {
            val request=focus ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener(lost,main).build().also { focus=it }
            am.requestAudioFocus(request)
        } else @Suppress("DEPRECATION") am.requestAudioFocus(lost,AudioManager.STREAM_MUSIC,AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        held=got!=AudioManager.AUDIOFOCUS_REQUEST_FAILED
        return held
    }
    private fun dropFocus() {
        if(!held)return
        held=false
        runCatching { if(android.os.Build.VERSION.SDK_INT>=26)focus?.let { audio?.abandonAudioFocusRequest(it) } else @Suppress("DEPRECATION") audio?.abandonAudioFocus(lost) }
    }
}

/** The voice message's bar in every screen's [CallSlot], under the call's bar when there is one: it opens while a voice
 * message plays or waits paused and closes when it ends. Main thread. */
internal object VoiceBar {
    private val slots=java.util.Collections.newSetFromMap(java.util.WeakHashMap<CallSlot,Boolean>())
    var open=false; private set
    fun attach(slot:CallSlot) { slots.add(slot);slot.voice.refresh();slot.snapVoice(open) }
    fun detach(slot:CallSlot) { slots.remove(slot) }
    fun update() {
        val shown=VoicePlayback.item!=null
        for(s in slots.toList())s.voice.refresh()
        if(shown==open)return
        open=shown
        for(s in slots.toList()) { if(s.isShown)s.slideVoice(shown) else s.snapVoice(shown) }
    }
}

/** ⏯, «Имя · 0:12» with the played part under it, and ✕; a tap on the words opens its chat. */
internal class VoiceBarView(context:Context):FrameLayout(context) {
    private val ui=WalletUi(context)
    private val dp=context.resources.displayMetrics.density
    private val toggle=ImageView(context).apply {
        scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ui.dp(10),ui.dp(10),ui.dp(10),ui.dp(10))
        isClickable=true;isFocusable=true;background=ui.pressable(22,android.graphics.Color.TRANSPARENT)
        setOnClickListener { VoicePlayback.toggle(context) }
    }
    private val text=TextView(context).apply { typeface=ui.titleFont;textSize=15f;maxLines=1;ellipsize=TextUtils.TruncateAt.END
        fontFeatureSettings="tnum";setTextColor(ui.ink);gravity=Gravity.CENTER_VERTICAL }
    private val words=LinearLayout(context).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;isClickable=true;isFocusable=true
        setOnClickListener { VoicePlayback.item?.chat?.let { c -> VoicePlayback.onOpen?.invoke(c) } }
        addView(text,LinearLayout.LayoutParams(0,-1,1f))
    }
    private val close=ImageView(context).apply {
        scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ui.dp(12),ui.dp(12),ui.dp(12),ui.dp(12))
        setImageDrawable(ui.icon("cross",ui.muted));contentDescription=context.getString(R.string.chats_banner_close)
        isClickable=true;isFocusable=true;background=ui.pressable(22,android.graphics.Color.TRANSPARENT)
        setOnClickListener { VoicePlayback.stop() }
    }
    private val played=View(context).apply { background=GradientDrawable().apply { setColor(ui.accent);cornerRadius=dp };pivotX=0f;scaleX=0f }
    init {
        isSaveEnabled=false;clipToOutline=true
        background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=14*dp }
        addView(LinearLayout(context).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
            addView(toggle,LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)))
            addView(words,LinearLayout.LayoutParams(0,-1,1f))
            addView(close,LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)))
        },LayoutParams(-1,-1))
        addView(played,LayoutParams(-1,(2*dp).toInt(),Gravity.BOTTOM).apply { setMargins(ui.dp(14),0,ui.dp(14),ui.dp(3)) })
    }
    private var shownIcon:Boolean?=null
    /** Says what [VoicePlayback] has now. */
    fun refresh() {
        val item=VoicePlayback.item ?: return
        val paused=VoicePlayback.paused
        if(shownIcon!=paused) {
            shownIcon=paused
            toggle.setImageDrawable(ui.icon(if(paused)"play" else "pause",ui.ink))
            toggle.contentDescription=context.getString(if(paused)R.string.media_play else R.string.media_pause)
        }
        val s=(VoicePlayback.position()+500)/1000
        val line=item.name+" · "+"%d:%02d".format(s/60,s%60)
        if(text.text.toString()!=line)text.text=line
        words.contentDescription=context.getString(R.string.chats_voice_message)+", "+line
        played.scaleX=VoicePlayback.progress().coerceIn(0f,1f)
    }
}

/** The motion the call's slot gives its voice bar (the same as its own bar's). */
internal object VoiceSlotMotion {
    fun animator(from:Float,to:Float,update:(Float)->Unit):ValueAnimator = ValueAnimator.ofFloat(from,to).apply {
        duration=if(to>from)300 else 240;interpolator=if(to>from)CallMotion.ease else CallMotion.leave
        addUpdateListener { update(it.animatedValue as Float) }
    }
}
