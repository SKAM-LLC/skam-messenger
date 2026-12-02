package com.skammessenger

import android.content.Context

/** The terms without the page (legal.js and legal-config.js in Kotlin; scripts/test-native-legal-version.mjs keeps the two
 * in step). Accepted once per phone and version (a page's acceptance from before was adopted while the page still ran -
 * PageFlags). The server is told after every online sign-in (accept_policy), as the page told it. */
internal object NativeLegal {
    const val VERSION="2026-12-02"
    const val TERMS="https://app.skammessenger.com/terms.html"
    const val PRIVACY="https://app.skammessenger.com/privacy.html"
    const val PLAY_URL="https://play.google.com/store/apps/details?id=skam.messenger"
    private const val PREFS="skam-legal"
    private fun prefs(context:Context)=context.applicationContext.getSharedPreferences(PREFS,Context.MODE_PRIVATE)

    /** This version of the terms was accepted on this phone (natively, or on the page before). */
    fun accepted(context:Context):Boolean {
        if(prefs(context).getString("accepted",null)==VERSION)return true
        if(PageFlags.get("sm_accepted_policy")!=VERSION)return false
        accept(context);return true
    }
    fun accept(context:Context) { prefs(context).edit().putString("accepted",VERSION).apply() }
    /** The account was erased: the next one is asked again (the page forgot its own flag the same way). */
    fun clear(context:Context) { prefs(context).edit().remove("accepted").commit() }
}
