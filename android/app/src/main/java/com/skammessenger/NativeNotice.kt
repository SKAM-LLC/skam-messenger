package com.skammessenger

import android.app.Activity
import android.app.Dialog

/** The start's notice window - the terms, the forced update, the suspended account - built the same for the page's typed
 * "notice" call and for the session without the page. Nothing is typed in
 * it; a link opens in the in-app document viewer, else in the phone's browser. Built, not shown: the caller keeps the
 * dialog and decides when it goes. Main. */
internal object NativeNotice {
    class Button(val id:String,val label:String,val danger:Boolean=false,val needsCheck:Boolean=false)

    /** [chosen] gets the dialog and the tapped button's id (it dismisses the dialog itself); a button with needsCheck stays
     * off until [check] is ticked. No button: a window that stays until its owner takes it away. */
    fun build(activity:Activity,title:String,paragraphs:List<String>,links:List<Pair<String,String>>,check:String?,
              buttons:List<Button>,chosen:(Dialog,String)->Unit):Dialog {
        val ui=com.skammessenger.wallet.WalletUi(activity)
        val dialog=Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
        val sheet=android.widget.LinearLayout(activity).apply { orientation=android.widget.LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(18),ui.dp(20),ui.dp(14));background=ui.card(20,ui.surface) }
        sheet.addView(ui.text(title,19f,bold=true).apply { setPadding(0,0,0,ui.dp(8)) })
        // The words scroll (at most about half the screen), so long texts or a large font never push the buttons off it.
        val most=(activity.resources.displayMetrics.heightPixels*0.55f).toInt()
        val body=android.widget.LinearLayout(activity).apply { orientation=android.widget.LinearLayout.VERTICAL }
        val scroll=object:android.widget.ScrollView(activity) {
            override fun onMeasure(w:Int,h:Int)=super.onMeasure(w,android.view.View.MeasureSpec.makeMeasureSpec(most,android.view.View.MeasureSpec.AT_MOST))
        }.apply { isFillViewport=false;addView(body) }
        for(p in paragraphs) body.addView(ui.text(p,14.5f,secondary=true).apply { setPadding(0,ui.dp(2),0,ui.dp(6)) })
        for((label,url) in links) body.addView(ui.text(label,15.5f).apply { setTextColor(ui.accent);setPadding(0,ui.dp(8),0,ui.dp(8));isClickable=true
            setOnClickListener { runCatching { if(!com.skammessenger.chats.NativeDocumentViewer.open(activity,url))
                activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse(url))) } } })
        val box=check?.let { label -> android.widget.CheckBox(activity).apply { text=label;setTextColor(ui.ink);textSize=14.5f;typeface=ui.bodyFont
            buttonTintList=android.content.res.ColorStateList.valueOf(ui.accent);setPadding(ui.dp(6),ui.dp(6),0,ui.dp(6)) } }
        box?.let { body.addView(it) }
        sheet.addView(scroll)
        val gated=ArrayList<android.view.View>()
        for(button in buttons) {
            val b=ui.button(button.label) { chosen(dialog,button.id) }
            if(button.danger)(b as? android.widget.TextView)?.setTextColor(ui.danger)
            if(button.needsCheck && box!=null) { b.isEnabled=false;b.alpha=.45f;gated.add(b) }
            sheet.addView(b,android.widget.LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(10) })
        }
        box?.setOnCheckedChangeListener { _,on -> gated.forEach { it.isEnabled=on;it.alpha=if(on)1f else .45f } }
        dialog.setContentView(sheet);dialog.setCancelable(false);dialog.window?.setBackgroundDrawable(ui.card(20))
        // A dialog is a window of its own: protected from screenshots exactly when the app's window is.
        runCatching { ScreenCapturePolicy.follow(activity,dialog.window) }
        return dialog
    }
}
