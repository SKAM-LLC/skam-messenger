package com.skammessenger.chats

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.URLSpan
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.text.HtmlCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/**
 * SKAM's
 * own documents - the privacy policy, the terms, the child safety standards and the account deletion page - open in a
 * window of the app. The window shows the copy the app carries (public/, the same text it
 * asks to accept) as native text; a link to another of the four opens it over this one, a link to anyone else's site or an
 * email address goes to the phone's app for it. The deletion page's request form is the site's (it needs its script): the
 * window shows a link to it in the phone's browser instead.
 */
internal object NativeDocumentViewer {
    private const val ORIGIN="https://app.skammessenger.com"
    /** The documents shown here, by page, with their window titles. */
    private val DOCS=mapOf("privacy.html" to R.string.doc_privacy,"terms.html" to R.string.doc_terms,
        "child-safety.html" to R.string.doc_child_safety,"rules.html" to R.string.doc_rules,"account-deletion.html" to R.string.doc_deletion,
        "wallet-terms.html" to R.string.doc_wallet_terms)
    /** The deletion form's place in the text: a link that opens the published page in the browser. */
    private const val SITE_FORM="skam-site-form:account-deletion.html"

    /** The page of SKAM's own documents [url] names (https on app.skammessenger.com, no user info), or null. */
    fun page(url:String?):String? {
        val u=runCatching { Uri.parse(url ?: return null) }.getOrNull() ?: return null
        if(u.scheme!="https" || u.host!="app.skammessenger.com" || u.port!=-1 || u.userInfo!=null)return null
        val name=u.path?.removePrefix("/") ?: return null
        return name.takeIf { it in DOCS }
    }

    /** Main thread: [url]'s document in the app's window; false when it is not one of SKAM's documents. */
    fun open(activity:Activity,url:String):Boolean {
        val name=page(url) ?: return false
        if(activity.isFinishing)return true
        val ui=WalletUi(activity)
        val dialog=Dialog(activity)
        // Review 2026-11-10: protected as the app's window is (screenshots turned off for the whole app hold here too).
        com.skammessenger.ScreenCapturePolicy.follow(activity,dialog.window)
        val pad=ui.dp(20)
        val body=TextView(activity).apply {
            setTextColor(ui.ink);setLinkTextColor(ui.accent);textSize=16f;setLineSpacing(0f,1.3f)
            setPadding(pad,ui.dp(8),pad,ui.dp(32))
            text=render(activity,name) { link -> follow(activity,link) }
            movementMethod=LinkMovementMethod.getInstance()
        }
        val scroll=ScrollView(activity).apply { isFillViewport=true;clipToPadding=false;addView(body,ViewGroup.LayoutParams(-1,-2)) }
        // The window draws under the navigation bar: the text's end stays above it.
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v,insets ->
            val bars=insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0,0,0,bars.bottom);insets }
        val root=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;background=ui.background() }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v,insets ->
            v.setPadding(0,insets.getInsets(WindowInsetsCompat.Type.systemBars()).top,0,0);insets }
        root.addView(ui.header(activity.getString(DOCS.getValue(name)),activity.getString(R.string.wt_back),{ dialog.dismiss() }))
        root.addView(scroll,LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,0,1f))
        dialog.setContentView(root)
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setLayout(-1,-1)
        dialog.window?.let { ui.styleSystemBars(it) }
        return true
    }

    /** The carried copy of [name] as text: the head, styles and scripts left out, links made the app's own. */
    private fun render(activity:Activity,name:String,follow:(String)->Unit):CharSequence {
        var html=runCatching { activity.assets.open("public/$name").use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull()
            ?: return activity.getString(R.string.doc_unavailable)
        html=html.replace(Regex("(?is)<head>.*?</head>"),"").replace(Regex("(?is)<script.*?</script>"),"")
            .replace(Regex("(?is)<style.*?</style>"),"")
        if(name=="account-deletion.html")
            html=html.replace(Regex("(?is)<form.*?</form>"),"<p><a href=\"$SITE_FORM\">"+
                android.text.TextUtils.htmlEncode(activity.getString(R.string.doc_deletion_on_site))+"</a></p>")
        val text=SpannableStringBuilder(HtmlCompat.fromHtml(html,HtmlCompat.FROM_HTML_MODE_LEGACY))
        for(span in text.getSpans(0,text.length,URLSpan::class.java)) {
            val start=text.getSpanStart(span);val end=text.getSpanEnd(span);val target=span.url
            text.removeSpan(span)
            text.setSpan(object:ClickableSpan() { override fun onClick(widget:View) { follow(target) } },start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        while(text.isNotEmpty() && text[text.length-1].isWhitespace())text.delete(text.length-1,text.length)
        return text
    }

    /** A link in a document: another of SKAM's documents over this one; the deletion form or anything else outside the app. */
    private fun follow(activity:Activity,link:String) {
        if(activity.isFinishing)return
        val target=if(link==SITE_FORM)"$ORIGIN/account-deletion.html" else runCatching { java.net.URI("$ORIGIN/").resolve(link).toString() }.getOrNull() ?: return
        if(link!=SITE_FORM && open(activity,target))return
        val uri=Uri.parse(target)
        if(uri.scheme !in setOf("https","mailto"))return
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW,uri).addCategory(Intent.CATEGORY_BROWSABLE)) }
    }
}
