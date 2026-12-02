package com.skammessenger.chats

import androidx.activity.ComponentActivity
import com.skammessenger.R

/** What «Данные и память» reads and does (NativeTextPlugin). [usage], [keep] and [clear] off Main ([run]); [setKeep] Main. */
internal interface DataSource {
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    /** How many attachments this account's vault keeps and their bytes. */
    fun usage():Pair<Int,Long>
    /** The account's «keep attachments» (sm_keep_media; on unless turned off). */
    fun keep():Boolean
    fun setKeep(on:Boolean)
    /** «Автоматическое скачивание вложений» (sm_auto_media; on unless turned off). */
    fun autoDownload():Boolean
    fun setAutoDownload(on:Boolean)
    /** Erases what the vault keeps; how many there were. */
    fun clear():Int
}

/** Settings → «Данные и память» natively, the page section's two rows
 * (screens.js «Вложения»): keep on this phone, and erase what is kept. Main thread. */
internal class NativeDataScreen private constructor(activity:ComponentActivity,private val source:DataSource,onClosed:()->Unit):
    NativeSettingsCover(activity,R.string.settings_data,onClosed) {
    companion object {
        fun show(activity:ComponentActivity,source:DataSource,onClosed:()->Unit)=NativeDataScreen(activity,source,onClosed).also { it.mount() }
    }
    private var keep:Boolean?=null
    private var auto:Boolean?=null
    /** null: being counted; a failed count: [usageFailed]. */
    private var usage:Pair<Int,Long>?=null
    private var usageFailed=false

    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    override fun start() {
        render()
        load({ source.keep() }) { r -> keep=r ?: true;render() }
        load({ source.autoDownload() }) { r -> auto=r ?: true;render() }
        count()
    }
    private fun count() {
        usage=null;usageFailed=false;render()
        load({ source.usage() }) { r -> usage=r;usageFailed=r==null;render() }
    }
    // The app language's decimal mark («1,7 МБ» in Russian, as the chat's file line; 2026-11-19 it read «1.7 МБ»).
    private fun size(bytes:Long)=if(bytes>=1024L*1024)s(R.string.data_mb,String.format(activity.resources.configuration.locales[0],"%.1f",bytes/1024.0/1024.0))
        else s(R.string.data_kb,maxOf(1L,Math.round(bytes/1024.0)).toString())
    override fun render() {
        body.removeAllViews()
        val card=group(R.string.data_attachments)
        // Off, a photo shows blurred and a voice message its download button until tapped.
        val autoOn=auto
        row(card,s(R.string.data_auto),null,autoOn ?: true,enabled=autoOn!=null) { v ->
            source.setAutoDownload(v==true);auto=v==true;render() }
        val on=keep
        row(card,s(R.string.data_keep),null,on ?: true,enabled=on!=null) { v ->
            source.setKeep(v==true);keep=v==true;render() }
        val u=usage
        val sub=when {
            usageFailed -> s(R.string.data_usage_failed)
            u==null -> s(R.string.data_counting)
            u.first==0 -> s(R.string.data_none)
            else -> s(R.string.data_usage,u.first,size(u.second))
        }
        // Nothing to erase: the red row is not an action (UI audit 2026-10-11 F-20).
        row(card,s(R.string.data_clear),sub,null,enabled=u!=null && u.first>0,danger=true) {
            confirm(s(R.string.data_clear_title),s(R.string.data_clear_text),s(R.string.data_clear_yes)) {
                change({ source.clear() },R.string.data_cleared,R.string.data_clear_failed,::count) }
        }
    }
}
