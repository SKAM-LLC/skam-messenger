package com.skammessenger.history

import android.content.Context

/** Accounts made on this phone whose words were
 * not yet marked written («Слова записаны»). Only the account's card tag (a digest) is kept. An account made in this run is
 * not reminded in it: the page offers its phrase right after the creation. */
internal object NativePhraseReminder {
    private const val PREFS="skam_phrase_reminder"
    private const val KEY="pending"
    /** Each opening of an account's chats is counted (once per app
     * start, unlock or restart - the plugin asks once per run), and the reminder comes on every 20th. */
    private const val EVERY=20
    private fun opens(tag:String)="opens:"+tag
    private val madeNow=HashSet<String>()
    @Synchronized fun made(context:Context,account:String) {
        val tag=NativeSignedOut.tag(account);madeNow.add(tag)
        edit(context) { it.add(tag) }
    }
    /** The first setup made this account in this run of the app (the first steps with no page are its alone). */
    @Synchronized fun madeInThisRun(account:String)=NativeSignedOut.tag(account) in madeNow
    @Synchronized fun written(context:Context,account:String) {
        val tag=NativeSignedOut.tag(account)
        edit(context) { it.remove(tag) };prefs(context).edit().remove(opens(tag)).apply()
        // One phrase of 12 words: the wallet made from it is written with it.
        if(phraseWallet(context,account))edit(context,WALLET) { it.add(tag) }
    }
    /** Accounts whose key came from 12 words
     * (made here, or restored here by them) - their wallet is made from the same words and its phrase is written with the
     * account's. The account's card tag only, set by the welcome from the key itself right before its create or restore call
     * (review 2026-11-22: not at the end of the first setup, where an offline start could lose it). */
    private const val TWELVE="twelve"
    @Synchronized fun markTwelve(context:Context,account:String) { edit(context,TWELVE) { it.add(NativeSignedOut.tag(account)) } }
    /** Review 2026-11-22: the wallet actually made from the account's 12 words (walletMake) - only then is one phrase written
     * for both; a wallet made otherwise keeps its own phrase and its own reminder. */
    private const val PHRASE_WALLET="phraseWallet"
    @Synchronized fun markPhraseWallet(context:Context,account:String) { edit(context,PHRASE_WALLET) { it.add(NativeSignedOut.tag(account)) } }
    @Synchronized fun phraseWallet(context:Context,account:String)=
        prefs(context).getStringSet(PHRASE_WALLET,null)?.contains(NativeSignedOut.tag(account))==true
    @Synchronized fun twelve(context:Context,account:String)=
        prefs(context).getStringSet(TWELVE,null)?.contains(NativeSignedOut.tag(account))==true
    /** The account's words are written (or it was never reminded of them on this phone). */
    @Synchronized fun accountWritten(context:Context,account:String)=
        prefs(context).getStringSet(KEY,null)?.contains(NativeSignedOut.tag(account))!=true
    /** 
     * the wallet's phrase checked on this phone - kept here at once, beside the account's setting (sm_wallet_phrase), whose
     * write could be lost while the wallet opened again (its visit holds the vault). The account's card tag only. */
    private const val WALLET="wallet"
    @Synchronized fun walletWritten(context:Context,account:String) {
        val tag=NativeSignedOut.tag(account)
        edit(context,WALLET) { it.add(tag) }
        // One phrase of 12 words: checked in the wallet made from it, the account's words are written too.
        if(phraseWallet(context,account)) { edit(context) { it.remove(tag) };prefs(context).edit().remove(opens(tag)).apply() }
    }
    @Synchronized fun walletWrittenHere(context:Context,account:String)=
        prefs(context).getStringSet(WALLET,null)?.contains(NativeSignedOut.tag(account))==true
    /** The phone has no account left. */
    @Synchronized fun clear(context:Context) { madeNow.clear();prefs(context).edit().clear().apply() }
    /** This opening counted; whether it is the one to remind at (every [EVERY]th, the words still not marked written). */
    @Synchronized fun due(context:Context,account:String):Boolean {
        val tag=NativeSignedOut.tag(account)
        if(tag in madeNow || prefs(context).getStringSet(KEY,null)?.contains(tag)!=true)return false
        val n=prefs(context).getInt(opens(tag),0)+1
        prefs(context).edit().putInt(opens(tag),n).apply()
        return n%EVERY==0
    }
    private fun prefs(context:Context)=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
    private fun edit(context:Context,key:String=KEY,change:(MutableSet<String>)->Boolean) {
        val set=HashSet(prefs(context).getStringSet(key,null) ?: emptySet())
        if(change(set))prefs(context).edit().putStringSet(key,set).apply()
    }
}
