package com.skammessenger.antifraud

import android.content.Context
import com.skammessenger.R

/**
 * The warning a received message gets, in this
 * phone's language, or null. A message is checked for disguised links and program files; a stranger's is also read by the
 * network while [NETWORK_ON]. Nothing here leaves the phone. Text thread (the network is read from the app's assets once).
 */
internal object AntifraudCheck {
    /** The network's verdicts on strangers' messages: off until it is checked on real messages (2026-12-01). The link and
     * file rules above it stay on. */
    const val NETWORK_ON=false
    @Volatile private var net:AntifraudNet?=null
    @Volatile private var failed=false
    private val lock=Any()

    private fun net(context:Context):AntifraudNet? {
        net?.let { return it }
        if(failed)return null
        synchronized(lock) {
            net?.let { return it }
            return runCatching { context.assets.open("antifraud.bin").use { AntifraudNet.read(it) } }
                .onFailure { failed=true;runCatching { android.util.Log.w("SKAM","antifraud: no network ("+it.javaClass.simpleName+")") } }
                .getOrNull()?.also { net=it }
        }
    }

    /** The warning for one link about to be opened ([href]), or null. Main or text thread (no network read). */
    fun linkWarning(context:Context,href:String):String? = AntifraudLinks.links(href).firstOrNull()?.let { linkText(context,it) }

    private fun linkText(context:Context,f:AntifraudLinks.Finding):String = when(f.reason) {
        AntifraudLinks.Reason.LOOKALIKE -> context.getString(R.string.af_lookalike,f.host,
            if(context.resources.configuration.locales[0].language in setOf("ru","uk","be","kk"))f.pretends else f.pretendsLatin)
        AntifraudLinks.Reason.PUNYCODE,AntifraudLinks.Reason.MIXED_SCRIPT -> context.getString(R.string.af_disguised,f.host)
        AntifraudLinks.Reason.SHORTENER -> context.getString(R.string.af_shortener,f.host)
        AntifraudLinks.Reason.IP_HOST -> context.getString(R.string.af_ip,f.host)
        AntifraudLinks.Reason.APK_LINK,AntifraudLinks.Reason.PROGRAM_FILE -> context.getString(R.string.af_apk_link)
    }

    /** [text] the message's words (or caption), [fileName] a file's name when it carries one, [contact] whether its sender
     * is this account's contact. */
    fun warning(context:Context,text:String?,fileName:String?,contact:Boolean):String? {
        fileName?.let { AntifraudLinks.file(it) }?.let { return context.getString(R.string.af_program_file) }
        val words=text?.takeIf { it.isNotBlank() } ?: return null
        AntifraudLinks.links(words).firstOrNull()?.let { return linkText(context,it) }
        if(contact || !NETWORK_ON)return null
        val n=net(context) ?: return null
        return if(n.fraud(words))context.getString(R.string.af_network) else null
    }
}
