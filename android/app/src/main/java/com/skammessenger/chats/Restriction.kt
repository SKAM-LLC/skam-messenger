package com.skammessenger.chats

import android.app.Activity
import android.content.Context
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/**
 * A restriction by the SKAM administration (server/moderation.js LEVELS), mildest first: «Только контакты»,
 * «Без сообщений и звонков», «Только чтение», «Полная блокировка». The restricted account is told what it is, why and since
 * when, and where to appeal (DSA art. 17); the administration chooses it (NativeAdminScreen).
 */
internal object Restriction {
    val LEVELS=listOf("contacts" to R.string.restrict_level_contacts,"silent" to R.string.restrict_level_silent,
        "readonly" to R.string.restrict_level_readonly,"full" to R.string.restrict_level_full)
    /** The levels an account still signs in under, so the app says them itself. */
    val SHOWN=setOf("contacts","silent","readonly")
    private val REASONS=mapOf("spam" to R.string.mod_r_spam,"harassment" to R.string.mod_r_harassment,"impersonation" to R.string.mod_r_impersonation,
        "fraud" to R.string.mod_r_fraud,"child-safety" to R.string.mod_r_child,"illegal-content" to R.string.mod_r_illegal,"other" to R.string.mod_r_other)
    /** How long it lasts: 7 or 30 days, or until it is lifted (null). */
    val TERMS=listOf(7 to R.string.restrict_days_7,30 to R.string.restrict_days_30,null to R.string.restrict_days_none)
    const val SUPPORT="support@skammessenger.com"

    fun name(context:Context,level:String)=LEVELS.firstOrNull { it.first==level }?.let { context.getString(it.second) } ?: level
    /** The reason, the date and the end as the notice and the blocked window say them ([until] 0: until it is lifted). */
    fun facts(context:Context,reason:String?,since:Long,until:Long):List<String> {
        val locale=context.resources.configuration.locales.get(0)
        val pattern=runCatching { android.text.format.DateFormat.getBestDateTimePattern(locale,"dMMMyyyyHHmm") }.getOrDefault("d MMM yyyy, HH:mm")
        fun date(at:Long)=java.text.SimpleDateFormat(pattern,locale).format(java.util.Date(at))
        return listOfNotNull(reason?.let { context.getString(R.string.restricted_reason,REASONS[it]?.let(context::getString) ?: it) },
            since.takeIf { it>0 }?.let { context.getString(R.string.restricted_since,date(it)) },
            if(until>0)context.getString(R.string.restricted_until,date(until)) else context.getString(R.string.restrict_days_none))
    }
    /** A letter to support about this account's restriction. */
    fun appealUrl(shortId:String?):String {
        val subject="Appeal"+(shortId?.takeIf { it.isNotEmpty() }?.let { " $it" } ?: "")
        return "mailto:$SUPPORT?subject="+android.net.Uri.encode(subject)
    }
    /** Main thread: the window that tells the account its restriction; «Обжаловать» opens a letter to support. */
    fun notice(activity:Activity,level:String,reason:String?,since:Long,until:Long,shortId:String?) {
        if(activity.isFinishing || activity.isDestroyed)return
        val ui=WalletUi(activity)
        val lines=listOf(name(activity,level))+facts(activity,reason,since,until)
        val d=android.app.AlertDialog.Builder(activity).setTitle(activity.getString(R.string.restricted_title)).setMessage(lines.joinToString("\n"))
            .setPositiveButton(activity.getString(R.string.restricted_ok),null)
            .setNeutralButton(activity.getString(R.string.restricted_appeal)) { _,_ ->
                runCatching { activity.startActivity(android.content.Intent(android.content.Intent.ACTION_SENDTO,android.net.Uri.parse(appealUrl(shortId)))) } }
            .create()
        d.setOnShowListener { ui.styleDialog(d.window) }
        d.show()
    }
}
