package com.skammessenger.chats

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import com.skammessenger.R
import com.skammessenger.calls.AudioRoutes
import com.skammessenger.wallet.WalletUi

/** «Вывод звука» of a call - the phone, the speaker and each headset there, each with its icon, the one in
 * use ticked; a choice calls [chosen]. A sheet from the bottom. Main thread. */
internal object RouteChooser {
    fun icon(kind:AudioRoutes.Kind)=when(kind) {
        AudioRoutes.Kind.EARPIECE -> "phone";AudioRoutes.Kind.SPEAKER -> "speaker"
        AudioRoutes.Kind.BLUETOOTH -> "bluetooth";AudioRoutes.Kind.WIRED -> "headphones"
    }
    fun label(activity:Activity,route:AudioRoutes.Route)=when(route.kind) {
        AudioRoutes.Kind.EARPIECE -> activity.getString(R.string.route_earpiece)
        AudioRoutes.Kind.SPEAKER -> activity.getString(R.string.route_speaker)
        AudioRoutes.Kind.BLUETOOTH -> route.name ?: activity.getString(R.string.route_bluetooth)
        AudioRoutes.Kind.WIRED -> activity.getString(R.string.route_wired)
    }
    fun show(activity:Activity,ui:WalletUi,routes:List<AudioRoutes.Route>,now:AudioRoutes.Kind?,chosen:(AudioRoutes.Kind)->Unit):Dialog {
        val d=Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
        val sheet=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(8),ui.dp(14),ui.dp(8),ui.dp(16));background=ui.card(24,ui.surface)
            addView(ui.text(activity.getString(R.string.route_title),15f,secondary=true).apply { setPadding(ui.dp(16),0,ui.dp(16),ui.dp(8)) })
        }
        for(r in routes) sheet.addView(LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;minimumHeight=ui.dp(52);setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(8))
            background=ui.pressable(14,ui.surface);isClickable=true
            val text=label(activity,r);contentDescription=text
            addView(ImageView(activity).apply { setImageDrawable(ui.icon(icon(r.kind),if(r.kind==now)ui.accent else ui.ink)) },LinearLayout.LayoutParams(ui.dp(24),ui.dp(24)).apply { rightMargin=ui.dp(16) })
            addView(ui.text(text,16f).apply { if(r.kind==now)setTextColor(ui.accent);maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END },LinearLayout.LayoutParams(0,-2,1f))
            if(r.kind==now)addView(ImageView(activity).apply { setImageDrawable(ui.icon("check",ui.accent)) },LinearLayout.LayoutParams(ui.dp(22),ui.dp(22)))
            setOnClickListener { d.dismiss();chosen(r.kind) }
        },LinearLayout.LayoutParams(-1,-2))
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
