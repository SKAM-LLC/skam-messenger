package com.skammessenger.chats

import android.app.AlertDialog
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import com.skammessenger.R

/** What a direct chat's «Медиа» reads. */
internal interface SharedMediaSource {
    /** "dm:<peer>": the voice player's chat. */
    val chatKey:String
    /** The person's name (the voice player's line). */
    val name:String
    fun alive():Boolean
    /** Runs [task] on the chat's own thread; false when it is gone. */
    fun run(task:Runnable):Boolean
    /** Off Main: the chat's shared media from this phone's history, newest first. */
    fun media():List<SharedItem>
    /** Off Main: an attachment's plain bytes - the copy kept here, or (with [network]) downloaded. */
    fun mediaBytes(id:String,key:String,network:Boolean):ByteArray?
    /** Main: the chat opened at the message [key]. */
    fun openMessage(key:String)
}

/** «Медиа» of a direct chat: chips Фото / Файлы / Голосовые / Ссылки, the photos as a grid (a tap full screen, a hold «Показать
 * в чате»), voice messages played right here, files and links as rows that show their message. The group panel's «Медиа» in a
 * screen of its own. Main thread. */
internal class NativeSharedMediaScreen private constructor(activity:ComponentActivity,private val source:SharedMediaSource,onClosed:()->Unit):
    NativeSettingsCover(activity,R.string.contact_media,onClosed) {
    companion object {
        fun show(activity:ComponentActivity,source:SharedMediaSource,onClosed:()->Unit)=NativeSharedMediaScreen(activity,source,onClosed).also { it.mount() }
    }
    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    private var kind="photo"
    private var items:List<SharedItem>?=null
    private var reading=false
    private val labels=mapOf("photo" to R.string.panel_media_photo,"file" to R.string.panel_media_file,"voice" to R.string.panel_media_voice,"link" to R.string.panel_media_link)

    override fun render() {
        body.removeAllViews()
        val chips=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;isBaselineAligned=false;setPadding(0,ui.dp(4),0,ui.dp(8)) }
        for(k in SharedMedia.KINDS) chips.addView(ui.text(s(labels.getValue(k)),13f).apply {
            gravity=Gravity.CENTER;setPadding(ui.dp(6),ui.dp(8),ui.dp(6),ui.dp(8));isClickable=true;isSelected=k==kind
            maxLines=1;if(android.os.Build.VERSION.SDK_INT>=26)setAutoSizeTextTypeUniformWithConfiguration(8,13,1,android.util.TypedValue.COMPLEX_UNIT_SP)
            setTextColor(if(k==kind)NativeChatListView.ACCENT_INK else ui.accent)
            background=ui.pressable(16,if(k==kind)ui.accent else ui.surface)
            setOnClickListener { if(!isClosed) { kind=k;render() } }
        },LinearLayout.LayoutParams(0,ui.dp(42),1f).apply { setMargins(ui.dp(3),0,ui.dp(3),0) })
        body.addView(chips)
        val all=items
        if(all==null) {
            note(s(R.string.group_new_loading))
            if(!reading) { reading=true
                if(!source.run(Runnable { val r=runCatching { source.media() }.getOrDefault(emptyList())
                    main.post { reading=false;if(!isClosed) { items=r;render() } } }))close() }
            return
        }
        val shown=all.filter { it.kind==kind }
        if(shown.isEmpty()) { note(s(R.string.panel_media_none));return }
        if(kind=="photo") { photoGrid(shown);return }
        val when_=java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM)
        for(it in shown.take(300)) body.addView(if(kind=="voice")voiceRow(it,when_) else LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(12),ui.dp(10),ui.dp(12),ui.dp(10));background=ui.pressable(14,ui.surface);isClickable=true
            addView(ui.text(it.title.ifEmpty { s(labels.getValue(it.kind)) },15f).apply { maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END })
            addView(ui.text(when_.format(java.util.Date(it.ts)),12f,secondary=true))
            contentDescription=it.title+", "+when_.format(java.util.Date(it.ts))
            setOnClickListener { _ -> if(!isClosed)source.openMessage(it.key.substringBefore('#')) }
        },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(6) })
    }

    private val thumbs=object:LinkedHashMap<String,android.graphics.Bitmap>(32,.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,android.graphics.Bitmap>?)=size>120 }
    private val thumbsAsked=HashSet<String>()
    private fun photoGrid(shown:List<SharedItem>) {
        val cols=3;val gap=ui.dp(3)
        val side=((activity.resources.displayMetrics.widthPixels-ui.dp(32))/cols-gap).coerceAtLeast(ui.dp(60))
        val grid=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        var row:LinearLayout?=null
        val wanted=ArrayList<Triple<String,String,ImageView>>()
        for((i,it) in shown.take(300).withIndex()) {
            if(i%cols==0) { row=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL };grid.addView(row,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=gap }) }
            val cell=ImageView(activity).apply { scaleType=ImageView.ScaleType.CENTER_CROP;setBackgroundColor(ui.surface2);isClickable=true
                clipToOutline=true;outlineProvider=object:android.view.ViewOutlineProvider() {
                    override fun getOutline(v:View,o:android.graphics.Outline) { o.setRoundRect(0,0,v.width,v.height,ui.dp(6).toFloat()) } }
                contentDescription=s(R.string.panel_media_photo)
                val cached=it.mediaId?.let { k -> thumbs[k] }
                if(cached!=null)setImageBitmap(cached) else it.thumb?.let { t -> softThumb(t)?.let { b -> setImageBitmap(b) } }
                setOnClickListener { _ -> if(!isClosed)openPhoto(it) }
                setOnLongClickListener { _ -> if(!isClosed)photoMenu(it);true }
            }
            row!!.addView(cell,LinearLayout.LayoutParams(side,side).apply { rightMargin=gap })
            val id=it.mediaId;val key=it.mediaKey
            if(id!=null && key!=null && thumbs[id]==null && thumbsAsked.add(id))wanted.add(Triple(id,key,cell))
        }
        body.addView(grid)
        // One after another on the chat's thread, only the copies kept on this phone.
        if(wanted.isNotEmpty()) source.run(Runnable {
            for((id,key,cell) in wanted) { if(isClosed)break
                val plain=runCatching { source.mediaBytes(id,key,network=false) }.getOrNull()
                val bmp=try { plain?.let { p -> ChatMedia.decode(p,side) } } finally { plain?.fill(0) }
                main.post { if(isClosed) { bmp?.recycle();return@post }
                    if(bmp!=null) { thumbs[id]=bmp;if(cell.isAttachedToWindow)cell.setImageBitmap(bmp) } } } })
    }
    /** A photo's sent preview (a tiny JPEG), blurred by scaling: until the photo itself is read. */
    private fun softThumb(thumb:String):android.graphics.Bitmap? = runCatching {
        val bytes=android.util.Base64.decode(thumb,android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
        if(bytes.size>2048)return@runCatching null
        val src=android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: return@runCatching null
        if(src.width>96 || src.height>96) { src.recycle();return@runCatching null }
        android.graphics.Bitmap.createScaledBitmap(src,maxOf(4,src.width/2),maxOf(4,src.height/2),true).also { if(it!==src)src.recycle() }
    }.getOrNull()
    private fun openPhoto(it:SharedItem) {
        val id=it.mediaId
        if(id==null) { source.openMessage(it.key.substringBefore('#'));return }
        val key=it.mediaKey ?: return
        AvatarViewer.open(activity,ui,it.title.ifEmpty { s(R.string.panel_media_photo) },thumbs[id],{ source.mediaBytes(id,key,network=true) },
            { !isClosed && source.alive() },listOf(s(R.string.panel_show_in_chat) to { if(!isClosed)source.openMessage(it.key.substringBefore('#')) }))
    }
    private fun photoMenu(it:SharedItem) {
        val items=listOf(s(R.string.panel_show_in_chat) to { if(!isClosed)source.openMessage(it.key.substringBefore('#')) })
        dialog(AlertDialog.Builder(activity).setItems(items.map { i -> i.first }.toTypedArray()) { _,i -> items[i].second() }.create())
    }
    private var voiceLoading:String?=null
    private val voiceTick=object:Runnable { override fun run() { if(isClosed)return
        if(kind=="voice")render()
        if(VoicePlayback.item!=null && !VoicePlayback.paused)main.postDelayed(this,1000) } }
    private fun voiceRow(it:SharedItem,when_:java.text.DateFormat):View = LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(10),ui.dp(8),ui.dp(12),ui.dp(8))
        background=ui.pressable(14,ui.surface);isClickable=true
        val playing=VoicePlayback.current(it.key) && !VoicePlayback.paused
        addView(ImageView(activity).apply { setImageDrawable(ui.icon(if(playing)"pause" else "play",NativeChatListView.ACCENT_INK))
            scaleType=ImageView.ScaleType.CENTER_INSIDE;setPadding(ui.dp(10),ui.dp(10),ui.dp(10),ui.dp(10));background=ui.accentFill(0f,oval=true)
            alpha=if(voiceLoading==it.key).5f else 1f;contentDescription=s(R.string.chats_voice_message);isClickable=true
            setOnClickListener { _ -> playVoice(it) } },LinearLayout.LayoutParams(ui.dp(42),ui.dp(42)).apply { rightMargin=ui.dp(12) })
        addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
            val secs=(it.durationMs+500)/1000
            addView(ui.text(s(R.string.chats_voice_message)+" · "+String.format(java.util.Locale.ROOT,"%d:%02d",secs/60,secs%60),15f))
            addView(ui.text(when_.format(java.util.Date(it.ts)),12f,secondary=true)) },LinearLayout.LayoutParams(0,-2,1f))
        setOnClickListener { _ -> if(!isClosed)source.openMessage(it.key.substringBefore('#')) }
    }
    private fun playVoice(it:SharedItem) {
        if(isClosed)return
        if(VoicePlayback.current(it.key)) { VoicePlayback.toggle(activity);render();main.postDelayed(voiceTick,300);return }
        val id=it.mediaId ?: return;val key=it.mediaKey ?: return
        if(voiceLoading!=null)return
        voiceLoading=it.key;render()
        source.run(Runnable {
            val bytes=runCatching { source.mediaBytes(id,key,network=true) }.getOrNull()
            main.post {
                voiceLoading=null
                if(isClosed) { bytes?.fill(0);return@post }
                if(bytes==null) { render();toast(s(R.string.chats_voice_failed));return@post }
                VoicePlayback.start(activity,VoicePlayback.Item(it.key,source.chatKey,source.name,it.durationMs),bytes) {
                    if(!isClosed)toast(s(R.string.chats_voice_failed)) }
                render();main.postDelayed(voiceTick,300)
            }
        })
    }
}
