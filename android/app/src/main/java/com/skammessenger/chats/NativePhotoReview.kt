package com.skammessenger.chats

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.ColorDrawable
import android.text.InputFilter
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** A picked or taken photo is looked at before it goes, as the page's review did -
 * the photo full screen, «↻» turns it a quarter, a caption (up to 1024 characters) under it, «Отправить» sends it, the cross
 * or back drops it. [preview] is a small copy (recycled here); [done] gets (quarter turns, caption) or null - exactly once.
 * A secure window of its own, like the chat's. Main thread. */
/** What the review chose: quarter turns, the caption and HD. */
internal class PhotoChoice(val turns:Int,val caption:String,val hd:Boolean)
internal class NativePhotoReview private constructor(private val activity:Activity,private val preview:Bitmap?,private val count:Int,
                                                     private var done:((PhotoChoice?)->Unit)?) {
    companion object {
        /** [count] > 1: an album - its first photo is shown with the count, and it is not turned here. */
        fun show(activity:Activity,preview:Bitmap?,count:Int=1,done:(PhotoChoice?)->Unit)=NativePhotoReview(activity,preview,count,done).also { it.mount() }
        /** The last choice, kept while the app runs (SD by default). */
        private var lastHd=false
    }
    private var hd=lastHd
    private val quality=TextView(activity).apply {
        typeface=WalletUi(activity).titleFont;textSize=13f;gravity=Gravity.CENTER;isClickable=true;isFocusable=true
        setPadding(WalletUi(activity).dp(10),0,WalletUi(activity).dp(10),0)
        setOnClickListener { hd=!hd;lastHd=hd;showQuality() }
        // A button to TalkBack, and 48 dp to tap (drawn 30 dp).
        accessibilityDelegate=object:android.view.View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host:android.view.View,info:android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host,info);info.className=android.widget.Button::class.java.name } }
        post { HitArea.expand(this) }
    }
    private fun showQuality() {
        quality.text=if(hd)"HD" else "SD"
        quality.setTextColor(if(hd)Color.BLACK else Color.WHITE)
        quality.background=android.graphics.drawable.GradientDrawable().apply { cornerRadius=ui.dp(14).toFloat()
            if(hd)setColor(Color.WHITE) else { setColor(Color.TRANSPARENT);setStroke(ui.dp(2),Color.WHITE) } }
        quality.contentDescription=activity.getString(if(hd)R.string.photo_review_hd else R.string.photo_review_sd)
    }
    private val ui=WalletUi(activity)
    private val dialog=Dialog(activity,android.R.style.Theme_Black_NoTitleBar_Fullscreen)
    private var turns=0
    private var turned:Bitmap?=null
    private val image=ImageView(activity).apply { scaleType=ImageView.ScaleType.FIT_CENTER;setBackgroundColor(Color.BLACK);setImageBitmap(preview)
        contentDescription=activity.getString(R.string.chats_photo) }
    /** As Telegram's: the caption a wide round field of its own over the photo, the
     * tools in a pill under it on the left, the send disc on the right. It was squeezed between them on one line. */
    private fun pill(radius:Int)=android.graphics.drawable.GradientDrawable().apply { setColor(Color.argb(214,28,28,30));cornerRadius=ui.dp(radius).toFloat() }
    private val caption=EditText(activity).apply {
        hint=activity.getString(R.string.photo_review_caption);filters=arrayOf(InputFilter.LengthFilter(1024));maxLines=4
        isSaveEnabled=false;typeface=ui.bodyFont;textSize=16f;setTextColor(Color.WHITE);setHintTextColor(Color.argb(150,255,255,255))
        background=pill(22);setPadding(ui.dp(18),ui.dp(12),ui.dp(18),ui.dp(12));minHeight=ui.dp(46)
        inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
    }
    private fun mount() {
        val tools=LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;background=pill(26);setPadding(ui.dp(8),0,ui.dp(10),0)
            if(count>1)addView(ui.text(activity.getString(R.string.photo_review_album,count),15f,true).apply { setTextColor(Color.WHITE);gravity=Gravity.CENTER;setPadding(ui.dp(8),0,ui.dp(6),0) },
                LinearLayout.LayoutParams(-2,ui.dp(52)))
            else addView(ui.text("↻",26f,true).apply {
                setTextColor(Color.WHITE);gravity=Gravity.CENTER;contentDescription=activity.getString(R.string.photo_review_rotate);isClickable=true
                background=ui.pressable(24,Color.TRANSPARENT);setOnClickListener { turn() }
            },LinearLayout.LayoutParams(ui.dp(48),ui.dp(52)))
            showQuality()
            addView(quality,LinearLayout.LayoutParams(-2,ui.dp(30)).apply { leftMargin=ui.dp(6) })
        }
        val bar=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(12),ui.dp(10),ui.dp(12),ui.dp(14))
            background=android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,intArrayOf(Color.argb(170,0,0,0),Color.TRANSPARENT))
            addView(caption,LinearLayout.LayoutParams(-1,-2))
            addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
                addView(tools,LinearLayout.LayoutParams(-2,ui.dp(52)))
                addView(android.view.View(activity),LinearLayout.LayoutParams(0,1,1f))
                // The chat's own send: the accent disc with its dark arrow (UI audit 2026-11-01: a thin grey arrow here).
                addView(ui.iconButton("send",activity.getString(R.string.photo_review_send)) { finish(true) }.apply {
                    setImageDrawable(ui.icon("send",ui.accentInk))
                    background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33000000),ui.accentFill(0f,oval=true),null) },LinearLayout.LayoutParams(ui.dp(56),ui.dp(56)))
            },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(10) })
        }
        val cross=ui.iconButton("cross",activity.getString(R.string.photo_review_close)) { finish(false) }
        val page=FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            addView(image,FrameLayout.LayoutParams(-1,-1))
            addView(cross,FrameLayout.LayoutParams(ui.dp(48),ui.dp(48),Gravity.TOP or Gravity.START).apply { setMargins(ui.dp(8),ui.dp(24),0,0) })
            addView(bar,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        }
        // The cross below the status bar and the caption bar above the navigation buttons and the keyboard.
        ChatInsets.edges(page) { l,t,r,b ->
            (cross.layoutParams as FrameLayout.LayoutParams).let { it.setMargins(ui.dp(8)+l,maxOf(ui.dp(24),t+ui.dp(8)),0,0);cross.layoutParams=it }
            bar.setPadding(ui.dp(12)+l,ui.dp(10),ui.dp(12)+r,ui.dp(14)+b)
        }
        dialog.setContentView(page,ViewGroup.LayoutParams(-1,-1))
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.BLACK));setLayout(-1,-1)
            com.skammessenger.ScreenCapturePolicy.follow(activity,this)
            @Suppress("DEPRECATION") setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.setCancelable(true);dialog.setOnCancelListener { finish(false) }
        // Fades in and out instead of popping.
        dialog.window?.setWindowAnimations(R.style.SkamFirstWindow)
        dialog.show()
    }
    private fun turn() {
        turns=(turns+1)%4
        val p=preview ?: return
        val next=if(turns==0)null else runCatching { Bitmap.createBitmap(p,0,0,p.width,p.height,Matrix().apply { postRotate(90f*turns) },true) }.getOrNull()
        image.setImageBitmap(next ?: p)
        turned?.takeIf { it!==p }?.recycle();turned=next
    }
    private fun finish(send:Boolean) {
        val answer=done ?: return
        done=null
        val words=caption.text?.toString()?.trim().orEmpty()
        caption.text?.clear()
        try { dialog.setOnCancelListener(null);dialog.dismiss() } catch(_:Exception) { }
        image.setImageDrawable(null);turned?.takeIf { it!==preview }?.recycle();turned=null;preview?.recycle()
        answer(if(send)PhotoChoice(turns,words,hd) else null)
    }
    /** Closed from outside (the chat closing, the account locking): the photo is not sent. */
    fun close()=finish(false)
    val showing get()=done!=null
}
