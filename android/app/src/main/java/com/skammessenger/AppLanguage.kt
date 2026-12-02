package com.skammessenger

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat

/** The app's language for its native screens. A language chosen in SKAM becomes the app's own
 * locale; none chosen, the phone's. Android 13+ keeps it per app; earlier AppCompat keeps it (autoStoreLocales in the
 * manifest) and applies it before the activity starts - so nothing is applied again at a start (review 2026-10-26: that
 * recreated the activity on Android 12 and lower). MainActivity handles locale|layoutDirection: no recreation. Main thread. */
internal object AppLanguage {
    /** The Play build
     * ships no Russian resources, so Russian is neither offered nor used for the app's own words there. */
    val russian:Boolean get()=BuildConfig.LOCALE_RU
    private val CODE=Regex("[a-z]{2,3}(-[A-Za-z0-9]{2,8})?")
    /** [code] (the page's language code, e.g. "ru", "en", "sr") becomes the app's; nothing when it already is. */
    fun apply(context:Context,code:String) {
        if(!CODE.matches(code))return
        val current=AppCompatDelegate.getApplicationLocales().toLanguageTags()
        if(current.equals(code,ignoreCase=true))return
        runCatching { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(code)) }
    }
    /** No language chosen in SKAM: the phone's (an app language set before goes). */
    fun followPhone(context:Context) {
        if(AppCompatDelegate.getApplicationLocales().isEmpty)return
        runCatching { AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList()) }
    }
}
