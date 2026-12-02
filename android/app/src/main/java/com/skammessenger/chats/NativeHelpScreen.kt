package com.skammessenger.chats

import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import com.skammessenger.R

/** What «Помощь» reads and does (NativeTextPlugin). Main thread; the report is the page's (report.js), built and sent there. */
internal interface HelpSource {
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    /** Exactly what is sent with [note] (buildReport), or null. */
    fun report(note:String,done:(String?)->Unit)
    /** True: sent; false: no connection; a text: the error. */
    fun send(note:String,done:(Any?)->Unit)
    /** The automatic error reports' consent (report.js), and what they hold. */
    fun errorReports(done:(Boolean?)->Unit)
    fun setErrorReports(on:Boolean,done:(Boolean?)->Unit)
    fun errorReportsData(done:(String?)->Unit)
}

/** Settings → «Помощь» natively (screens.js "help"): «Сообщить о проблеме» with
 * the whole report shown before it goes (openReportModal), and what each password and phrase is (secretsGlossary). */
internal class NativeHelpScreen private constructor(activity:ComponentActivity,private val source:HelpSource,onClosed:()->Unit):
    NativeSettingsCover(activity,R.string.settings_help,onClosed) {
    companion object {
        fun show(activity:ComponentActivity,source:HelpSource,onClosed:()->Unit)=NativeHelpScreen(activity,source,onClosed).also { it.mount() }
    }
    private var reporting=false
    private var note=""
    private var preview:android.widget.TextView?=null
    private var sending=false

    private var autoReports:Boolean?=null
    override fun start() { render();source.errorReports { on -> if(isClosed)return@errorReports;autoReports=on;render() } }
    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    override fun back():Boolean { if(!reporting)return false;open(false);return true }
    private fun open(report:Boolean) {
        val back=reporting && !report
        reporting=report;retitle(s(if(report)R.string.help_report else R.string.settings_help));render();Motion.contentIn(body,back)
    }
    override fun render() {
        body.removeAllViews();preview=null
        if(reporting)return reportPage()
        val card=group(null)
        row(card,s(R.string.help_report),null,null) { open(true) }
        // The automatic reports - a «Да» the person gave (after registration) or gives here.
        val auto=group(null)
        row(auto,s(R.string.help_auto_reports),null,autoReports ?: false,enabled=autoReports!=null) { on ->
            source.setErrorReports(on==true) { now -> if(isClosed)return@setErrorReports;autoReports=now;render() } }
        row(auto,s(R.string.help_auto_reports_data),null,null) {
            source.errorReportsData { text -> if(isClosed || text==null)return@errorReportsData
                dialog(android.app.AlertDialog.Builder(activity).setTitle(s(R.string.help_auto_reports_data)).setMessage(text).setPositiveButton(android.R.string.ok,null).create()) } }
        // No «Пароли и фразы — что это» section any more.
    }
    private fun reportPage() {
        body.addView(ui.text(s(R.string.help_note),14f,secondary=true).apply { setPadding(ui.dp(4),ui.dp(16),ui.dp(4),ui.dp(6)) })
        val input=EditText(activity).apply {
            setText(note);hint=s(R.string.help_note_hint);minLines=3;maxLines=6;gravity=android.view.Gravity.TOP
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setTextColor(ui.ink);setHintTextColor(ui.muted);setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12))
            typeface=ui.bodyFont // UI audit 2026-11-01: the app's Golos, not the system font.
            background=android.graphics.drawable.GradientDrawable().apply { setColor(ui.surface);cornerRadius=ui.dp(18).toFloat() }
            filters=arrayOf(android.text.InputFilter.LengthFilter(2000))
        }
        body.addView(input,LinearLayout.LayoutParams(-1,-2))
        val text=ui.text("",12f,secondary=true).apply { typeface=android.graphics.Typeface.MONOSPACE;setTextIsSelectable(true)
            setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12))
            background=android.graphics.drawable.GradientDrawable().apply { setColor(ui.surface);cornerRadius=ui.dp(18).toFloat() } }
        body.addView(text,LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(8) });preview=text
        refresh()
        input.addTextChangedListener(object:TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
            override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int) {}
            override fun afterTextChanged(e:Editable?) { note=e?.toString().orEmpty();refresh() }
        })
        val go=group(null)
        row(go,s(if(sending)R.string.help_sending else R.string.help_send),null,null,enabled=!sending) { send() }
    }
    private fun refresh() {
        val asked=note
        source.report(asked) { r -> if(isClosed || asked!=note)return@report;preview?.text=r ?: s(R.string.help_report_unavailable) }
    }
    private fun send() {
        if(sending || !alive())return
        sending=true;render()
        source.send(note) { r -> if(isClosed)return@send
            sending=false
            when(r) {
                true -> { toast(s(R.string.help_sent));note="";open(false) }
                is String -> { toast(r);render() }
                else -> { toast(s(R.string.help_offline));render() }
            }
        }
    }
}
