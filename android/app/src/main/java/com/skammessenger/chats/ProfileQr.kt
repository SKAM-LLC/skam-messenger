package com.skammessenger.chats

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** This account's profile link: the short SKAM ID when the server gave one, else
 * the @handle, else none. */
internal object ProfileLink {
    const val BASE="https://app.skammessenger.com/u/#"
    private val SHORT=Regex("^[2-9A-HJKMNP-Z]{6}$")
    fun of(shortId:String?,handle:String?):String? =
        shortId?.takeIf { SHORT.matches(it) }?.let { BASE+it } ?: handle?.takeIf { it.length>=5 }?.let { BASE+it }
    fun copy(activity:Activity,link:String) {
        runCatching { activity.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("SKAM",link)) }
            .onSuccess { com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.find_link_copied)) }
    }
}

/** «Мой QR-код» (the page's contacts.js showMyQr, Kotlin port 2026-10-27): the profile
 * link as a QR code on a sheet - a phone's camera on it opens this profile in SKAM - with [label] under it and a copy
 * button. Main thread; the returned dialog is the caller's to dismiss with its screen. */
internal object ProfileQr {
    /** [text] as a black-on-white QR code, [side] pixels square; null when it cannot be made. */
    fun bitmap(text:String,side:Int=512):Bitmap? = runCatching {
        val matrix=com.google.zxing.qrcode.QRCodeWriter().encode(text,com.google.zxing.BarcodeFormat.QR_CODE,side,side,mapOf(com.google.zxing.EncodeHintType.MARGIN to 2))
        Bitmap.createBitmap(side,side,Bitmap.Config.ARGB_8888).apply { setPixels(IntArray(side*side) { i -> if(matrix[i%side,i/side])Color.BLACK else Color.WHITE },0,side,0,0,side,side) }
    }.getOrNull()
    fun show(activity:Activity,link:String,label:String):Dialog? {
        val ui=WalletUi(activity)
        val bitmap=bitmap(link) ?: return null
        val d=Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
        val sheet=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(18),ui.dp(20),ui.dp(16));background=ui.card(24,ui.surface)
            addView(ui.text(activity.getString(R.string.find_qr_title),20f,bold=true))
            addView(ui.text(activity.getString(R.string.find_qr_note),15f,secondary=true).apply { setPadding(0,ui.dp(6),0,0) })
            // The code on its own white card: a camera reads it on a dark sheet too.
            addView(FrameLayout(activity).apply { background=ui.card(20,Color.WHITE);setPadding(ui.dp(12),ui.dp(12),ui.dp(12),ui.dp(12))
                addView(ImageView(activity).apply { setImageBitmap(bitmap);contentDescription=activity.getString(R.string.find_qr_title) },FrameLayout.LayoutParams(ui.dp(220),ui.dp(220))) },
                LinearLayout.LayoutParams(-2,-2).apply { gravity=Gravity.CENTER_HORIZONTAL;topMargin=ui.dp(18) })
            addView(ui.text(label,17f,bold=true).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(12),0,ui.dp(4)) },LinearLayout.LayoutParams(-1,-2))
            addView(ui.button(activity.getString(R.string.find_copy_link)) { ProfileLink.copy(activity,link) },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8) })
            addView(ui.button(activity.getString(R.string.entry_close)) { d.dismiss() },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8) })
        }
        SheetLook.apply(sheet,ui);d.setContentView(sheet)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT));setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT)
            com.skammessenger.ScreenCapturePolicy.follow(activity,this);setWindowAnimations(R.style.SkamSheetWindow)
        }
        d.show();Motion.sheetUp(sheet,d)
        return d
    }
}
