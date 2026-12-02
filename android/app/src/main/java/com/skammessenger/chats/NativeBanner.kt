package com.skammessenger.chats

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import com.skammessenger.wallet.WalletUi

/** What the native message banner reads and does (NativeTextPlugin; main thread unless said). */
internal interface BannerSource {
    val me:String
    /** The page's banner: {title, text, photo ("peer:<id>" | "group:<id>" | "")}, or null when it is gone. */
    fun mirror(done:(JSONObject?)->Unit)
    /** Tapped: the page opens that chat (its own banner's tap), only if it still shows the one [shown] names. */
    fun open(shown:String)
    /** Pixels to keep free above it (the minimised call's bar). */
    fun topOffset():Int=0
    /** ✕: the page's banner closes. */
    fun dismiss()
    /** Tapped on a banner native showed itself ([NativeBanner.showDirect]): the chat [key] opens. */
    fun openDirect(key:String) {}
    /** Text thread: the photo [key] names, or null. */
    fun photo(key:String):ByteArray?
    fun run(task:Runnable)
}

/** The page's banner for a new message (notifications.js showBanner) drawn natively on top of
 * the native screens - the page's own one is under them, so it was never seen over a native chat or list. The page decides
 * when it shows and when it goes (5 s); a tap opens that chat as the page's would. Main thread. */
internal class NativeBanner private constructor(private val activity:ComponentActivity,private val source:BannerSource,
                                                 private val onClosed:()->Unit):Closeable {
    companion object {
        fun show(activity:ComponentActivity,source:BannerSource,onClosed:()->Unit):NativeBanner {
            require(Looper.myLooper()==Looper.getMainLooper())
            return NativeBanner(activity,source,onClosed).also { it.mount() }
        }
    }
    private val ui=WalletUi(activity)
    private val main=Handler(Looper.getMainLooper())
    private val closed=AtomicBoolean(false)
    // The layer lets every touch through except on the card itself.
    private val layer=FrameLayout(activity).apply { isSaveEnabled=false;isClickable=false;visibility=View.GONE }
    private val avatar=ChatAvatarView(activity,ui.titleFont)
    private val titleView=ui.text("",15f,bold=true).apply { maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END }
    private val textView=ui.text("",14f,secondary=true).apply { maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END }
    private val card=LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(12),ui.dp(10),ui.dp(6),ui.dp(10))
        background=GradientDrawable().apply { setColor(ui.surface);cornerRadius=ui.dp(18).toFloat() };elevation=ui.dp(8).toFloat()
        isClickable=true;setOnClickListener { if(closed.get())return@setOnClickListener
            val key=directKey;if(key!=null) { hideDirect();source.openDirect(key) } else source.open(shownPhoto) }
        accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private var leaving=false
    private var shownKey:String?=null
    private var shownPhoto=""
    // TECH-AUDIT-2026-11-24 A: the page's banner only (setShown) is read again every 400 ms, while it is up; a banner native
    // shows itself (showDirect) needs no read - the timer ran for the whole session after the first new message before.
    private val poll=object:Runnable { override fun run() {
        if(closed.get() || layer.visibility!=View.VISIBLE || directKey!=null)return
        read();main.postDelayed(this,400)
    } }

    private fun mount() {
        card.addView(avatar,LinearLayout.LayoutParams(ui.dp(40),ui.dp(40)).apply { rightMargin=ui.dp(12) })
        card.addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;addView(titleView);addView(textView) },LinearLayout.LayoutParams(0,-2,1f))
        card.addView(ImageView(activity).apply { setImageDrawable(ui.icon("cross",ui.muted));setPadding(ui.dp(10),ui.dp(10),ui.dp(10),ui.dp(10))
            contentDescription=activity.getString(com.skammessenger.R.string.chats_banner_close);isClickable=true
            background=ui.pressable(20,Color.TRANSPARENT);setOnClickListener { if(closed.get())return@setOnClickListener;if(directKey!=null)hideDirect() else source.dismiss() } },LinearLayout.LayoutParams(ui.dp(40),ui.dp(40)))
        layer.addView(card,FrameLayout.LayoutParams(-1,-2,Gravity.TOP).apply { setMargins(ui.dp(10),ui.dp(30),ui.dp(10),0) })
        if(android.os.Build.VERSION.SDK_INT>=26)layer.importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        layer.translationZ=Motion.OVER_TABS;activity.addContentView(layer,FrameLayout.LayoutParams(-1,-1))
        layer.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v:View)=Unit
            override fun onViewDetachedFromWindow(v:View) { main.post { close() } }
        })
    }
    fun raise() { if(!closed.get())layer.bringToFront() }
    // ---- a message banner native decides itself ----
    private var directKey:String?=null
    private val directEnd=Runnable { hideDirect() }
    /** Shows [title] and [text] for [key] ("dm:<peer>" / "group:<id>") for 5 s; a tap opens that chat, ✕ hides it. Main. */
    fun showDirect(title:String,text:String,key:String) {
        if(closed.get())return
        main.removeCallbacks(directEnd)
        directKey=key
        val photo=if(key.startsWith("dm:"))"peer:"+key.removePrefix("dm:") else key
        shownPhoto=photo;titleView.text=title;textView.text=text;textView.visibility=if(text.isEmpty())View.GONE else View.VISIBLE
        card.contentDescription=if(text.isEmpty())title else "$title. $text"
        val tone=AvatarTone.colors(photo.substringAfter(':'))
        val shownNow="$photo|$title|direct";shownKey=shownNow
        avatar.set(title.trim().take(1).uppercase(),tone,null)
        if(Regex("(peer:[A-Za-z0-9_-]{16,64}|group:[0-9]{1,15})").matches(photo)) source.run(Runnable {
            val bytes=runCatching { source.photo(photo) }.getOrNull()
            val p=try { runCatching { ChatAvatar.decode(bytes,ui.dp(40)) }.getOrNull() } finally { bytes?.fill(0) }
            main.post { if(!closed.get() && shownKey==shownNow && p!=null)avatar.set(title.trim().take(1).uppercase(),tone,p) } })
        val was=layer.visibility==View.VISIBLE && !leaving
        if(!was) { shownKey=null;setShownKeepingContent();shownKey=shownNow }
        main.postDelayed(directEnd,5_000)
    }
    private fun setShownKeepingContent() {
        if(leaving) { leaving=false;card.animate().cancel() }
        layer.visibility=View.VISIBLE;raise();place()
        if(Motion.enabled()) { card.alpha=0f;card.translationY=-ui.dp(60).toFloat()
            card.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(android.view.animation.PathInterpolator(.32f,.72f,0f,1f)).start() }
        else { card.alpha=1f;card.translationY=0f;card.scaleX=1f;card.scaleY=1f }
    }
    private fun hideDirect() { main.removeCallbacks(directEnd);if(directKey==null)return;directKey=null;setShown(false) }
    fun setShown(shown:Boolean) {
        if(closed.get())return
        // The page's banner (or its going): a banner native showed itself gives way (review 2026-10-21).
        if(directKey!=null) { main.removeCallbacks(directEnd);directKey=null;if(shown) { shownKey=null;read() } }
        val was=layer.visibility==View.VISIBLE && !leaving
        // Hidden, nothing of the last one stays to be shown again before the next is read.
        val clear={ shownKey=null;shownPhoto="";titleView.text="";textView.text="";avatar.set("",AvatarTone.colors(source.me),null) }
        if(shown) {
            if(leaving) { leaving=false;card.animate().cancel();card.alpha=1f;card.translationY=0f;card.scaleX=1f;card.scaleY=1f }
            layer.visibility=View.VISIBLE;raise();place()
            main.removeCallbacks(poll);main.postDelayed(poll,400)
            if(!was) {
                read()
                // Down from the top (slide-down), and away up again (notif-out).
                if(Motion.enabled()) { card.alpha=0f;card.translationY=-ui.dp(60).toFloat()
                    card.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(android.view.animation.PathInterpolator(.32f,.72f,0f,1f)).start() }
                else { card.alpha=1f;card.translationY=0f;card.scaleX=1f;card.scaleY=1f }
            }
        } else if(layer.visibility==View.VISIBLE && !leaving) {
            if(!Motion.enabled()) { layer.visibility=View.GONE;clear();return }
            leaving=true
            card.animate().alpha(0f).translationY(-ui.dp(14).toFloat()).scaleX(.97f).scaleY(.97f).setDuration(180).withEndAction {
                if(leaving) { leaving=false;layer.visibility=View.GONE;clear();card.alpha=1f;card.translationY=0f;card.scaleX=1f;card.scaleY=1f }
            }.start()
        }
    }
    /** Below the status bar (read from the window: a view over the page may not be given insets). */
    private fun place() {
        val top=androidx.core.view.ViewCompat.getRootWindowInsets(layer)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars() or
            androidx.core.view.WindowInsetsCompat.Type.displayCutout())?.top ?: ui.dp(24)
        val want=top+ui.dp(6)+source.topOffset()
        (card.layoutParams as? FrameLayout.LayoutParams)?.let { lp -> if(lp.topMargin!=want) { lp.topMargin=want;card.layoutParams=lp } }
    }
    private fun read() {
        source.mirror { m ->
            if(closed.get() || m==null)return@mirror
            val title=m.optString("title");val text=m.optString("text");val key=m.optString("photo")
            shownPhoto=key;place()
            titleView.text=title;textView.text=text;textView.visibility=if(text.isEmpty())View.GONE else View.VISIBLE
            card.contentDescription=if(text.isEmpty())title else "$title. $text"
            val tone=AvatarTone.colors(key.substringAfter(':').ifEmpty { source.me })
            val shownNow="$key|$title"
            if(shownNow==shownKey)return@mirror
            shownKey=shownNow
            avatar.set(title.trim().take(1).uppercase(),tone,null)
            if(Regex("(peer:[A-Za-z0-9_-]{16,64}|group:[0-9]{1,15})").matches(key)) source.run(Runnable {
                val bytes=runCatching { source.photo(key) }.getOrNull()
                val p=try { runCatching { ChatAvatar.decode(bytes,ui.dp(40)) }.getOrNull() } finally { bytes?.fill(0) }
                main.post { if(!closed.get() && shownKey==shownNow && p!=null)avatar.set(title.trim().take(1).uppercase(),tone,p) } })
        }
    }
    override fun close() {
        if(!closed.compareAndSet(false,true))return
        val finish={ main.removeCallbacks(poll);(layer.parent as? ViewGroup)?.removeView(layer);onClosed() }
        if(Looper.myLooper()==Looper.getMainLooper())finish() else main.post { finish() }
    }
}
