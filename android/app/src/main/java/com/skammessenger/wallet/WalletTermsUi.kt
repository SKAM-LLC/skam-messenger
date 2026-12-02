package com.skammessenger.wallet

import com.skammessenger.R

import android.app.Activity
import android.app.Dialog
import android.view.View
import android.widget.*
import org.json.JSONObject
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner

/** Offline product rules; opening the document never checks the consent box. */
internal object WalletTermsUi {
    private val receiptWorker=java.util.concurrent.Executors.newSingleThreadExecutor()
    private fun document(activity:Activity)=JSONObject(activity.assets.open("public/legal/wallet-terms.json").bufferedReader().use{it.readText()})
    /** The terms' version this app carries: the one the consent records. */
    fun version(activity:Activity):String=document(activity).getString("version")
    fun show(activity:Activity,ui:WalletUi,scope:String,english:Boolean,onClose:()->Unit={}){
        require(scope in setOf("wallet","pot"))
        val doc=document(activity);val copy=doc.getJSONObject(scope).getJSONObject(if(english)"en" else "ru")
        val dialog=Dialog(activity)
        com.skammessenger.ScreenCapturePolicy.follow(activity,dialog.window) // Review 2026-11-10: as the app's window is.
        val root=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL;background=ui.background()}
        root.addView(ui.header(copy.getString("title"),activity.getString(R.string.wt_back),{dialog.dismiss()}))
        val content=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(8),ui.dp(20),ui.dp(24))}
        val points=copy.getJSONArray("points")
        for(i in 0 until points.length())content.addView(ui.text("${i+1}. "+points.getString(i),16f).apply{setPadding(0,ui.dp(8),0,ui.dp(8))})
        content.addView(ui.text(activity.getString(R.string.wt_version,doc.getString("version")),12f))
        // The full terms (section 5, the wallet) in
        // the phone's browser - these points are their summary.
        content.addView(ui.text(activity.getString(R.string.doc_wallet_terms),15f).apply{
            setTextColor(ui.accent);setPadding(0,ui.dp(12),0,ui.dp(12));isClickable=true;isFocusable=true
            // Inside the app, not in the browser.
            setOnClickListener{com.skammessenger.chats.NativeDocumentViewer.open(activity,"https://app.skammessenger.com/wallet-terms.html")}})
        content.addView(ui.button(activity.getString(R.string.wt_return)){dialog.dismiss()})
        root.addView(ScrollView(activity).apply{addView(content)},LinearLayout.LayoutParams(-1,0,1f))
        dialog.setOnDismissListener{onClose()}
        dialog.setContentView(root);dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(-1,-1)
        dialog.window?.let{ui.styleSystemBars(it)}
    }
    fun consent(activity:Activity,ui:WalletUi,body:LinearLayout,scope:String,english:Boolean,label:String,action:()->Unit):Button {
        require(scope in setOf("wallet","pot"))
        val doc=document(activity)
        val link=ui.button(activity.getString(R.string.wt_terms)){show(activity,ui,scope,english)}.apply{tag="wallet-terms-link"}
        body.addView(link,LinearLayout.LayoutParams(-1,-2).apply{topMargin=ui.dp(12)})
        val check=CheckBox(activity).apply{
            text=activity.getString(R.string.wt_accept)
            tag="wallet-terms-consent";isChecked=false;isSaveEnabled=false;textSize=15f;typeface=ui.bodyFont
            setTextColor(ui.ink);minHeight=ui.dp(48);ui.styleChoice(this)
        }
        body.addView(check,LinearLayout.LayoutParams(-1,-2))
        var pending=false
        lateinit var next:Button
        val receiptWork=WalletConsentWork({job->receiptWorker.execute{job()}},{job->activity.runOnUiThread{job()}})
        next=ui.button(label){
            if(check.isChecked&&!pending){
                pending=true;next.isEnabled=false;check.isEnabled=false
                val acceptedAt=System.currentTimeMillis()
                receiptWork.submit({WalletPublicPreferences(activity).acceptTerms(scope,doc.getString("version"),acceptedAt)},
                    { !activity.isDestroyed&&!activity.isFinishing&&next.isAttachedToWindow },
                    { check.isChecked&&(activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED)==true },
                    {pending=false;check.isEnabled=true;next.isEnabled=check.isChecked},
                    {action()},
                    {com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.wt_consent_failed),long=true)})
            }
        }.apply{tag="wallet-terms-continue";isEnabled=false;alpha=0.45f}
        check.setOnCheckedChangeListener{_,checked->next.isEnabled=checked;next.alpha=if(checked)1f else 0.45f}
        body.addView(next,LinearLayout.LayoutParams(-1,-2).apply{topMargin=ui.dp(8)})
        return next
    }
}
