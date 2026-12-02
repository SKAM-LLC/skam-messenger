package com.skammessenger.chats

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.wallet.WalletUi
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A Telegram-like start for the account that opens
 * without a code. Whether the native chat list had chats at its last look (since 2026-11-10 nothing of them: [rowsJson]) is
 * kept encrypted under an app Keystore key (bound to an unlocked phone where the vault's device key is), with the alias of the
 * vault's device record it was made under; at the next start it is drawn at once - only when that same device record is
 * still the vault's and ready (NativeTextPlugin.showStartLook) - and goes as soon as the live list is there or anything
 * else is shown (a code, the start screens, a refused opening). Never a hidden or signed-out account, never behind the
 * phone's lock screen. Every change of how the account opens [clear]s it, and no write queued before a clear lands after it
 * (a generation checked under one lock); the list that saw the clear keeps nothing more. */
internal object StartSnapshot {
    private const val FILE="skam-start-list.bin"
    private const val ALIAS="skam-start-list-v1"
    private const val MAX_AGE_MS=30L*24*3600*1000
    private const val EVERY_MS=3000L
    private val lock=Any()
    @Volatile private var generation=0L
    /** A clear happened since the live list was made: that list keeps nothing (a new list - the next open - starts again). */
    @Volatile private var blocked=false
    @Volatile private var lastSaved=0L
    @Volatile private var lastText:String?=null
    private val main=Handler(Looper.getMainLooper())
    private var pending:Runnable?=null

    private fun file(context:Context)=File(context.noBackupFilesDir,FILE)
    private fun tmp(context:Context)=File(context.noBackupFilesDir,"$FILE.tmp")
    private fun store()=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key(context:Context,create:Boolean):SecretKey? {
        (store().getKey(ALIAS,null) as? SecretKey)?.let { return it }
        if(!create)return null
        val spec=KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256)
        // As the vault's device key (VaultDeviceKeys): bound to an unlocked phone where the hardware can (API 35+, a secure lock).
        if(Build.VERSION.SDK_INT>=35 && context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure==true)spec.setUnlockedDeviceRequired(true)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply { init(spec.build()) }.generateKey()
    }

    /** A new live list (a new open): it may keep its look again. Main thread. */
    fun allow() { blocked=false }
    /** Main thread: the rows just drawn for [account] under the device record [deviceAlias]; written at most every 3 s, the
     * newest rows always written (a trailing write). Off Main by [run]. */
    fun save(context:Context,account:String,deviceAlias:String,rows:List<ChatRow>,run:(Runnable)->Unit) {
        if(blocked)return
        val text=JSONObject().put("account",account).put("device",deviceAlias).put("rows",rowsJson(rows)).toString()
        if(text==lastText)return
        lastText=text
        pending?.let { main.removeCallbacks(it) }
        val app=context.applicationContext
        val gen=generation
        val write=Runnable {
            pending=null
            if(blocked || gen!=generation)return@Runnable
            lastSaved=SystemClock.elapsedRealtime()
            run(Runnable {
                runCatching {
                    synchronized(lock) {
                        if(gen!=generation)return@Runnable // Cleared after this was queued: nothing is written.
                        val plain=JSONObject(text).put("at",System.currentTimeMillis()).toString().toByteArray(Charsets.UTF_8)
                        val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key(app,true)) }
                        val sealed=cipher.doFinal(plain)
                        val t=tmp(app);t.writeBytes(byteArrayOf(cipher.iv.size.toByte())+cipher.iv+sealed)
                        val out=file(app);if(!t.renameTo(out)) { out.delete();t.renameTo(out) }
                    }
                }
            })
        }
        pending=write
        main.postDelayed(write,maxOf(0L,EVERY_MS-(SystemClock.elapsedRealtime()-lastSaved)))
    }
    /** The kept look: (account, device record alias, rows), or null (none, unreadable, too old). Any thread. */
    fun read(context:Context):Triple<String,String,List<ChatRow>>? = runCatching {
        val bytes=file(context).takeIf { it.isFile && it.length() in 16..2_000_000 }?.readBytes() ?: return null
        val n=bytes[0].toInt();if(n !in 12..16)return null
        val cipher=Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE,key(context,false) ?: return null,GCMParameterSpec(128,bytes,1,n)) }
        val o=JSONObject(String(cipher.doFinal(bytes,1+n,bytes.size-1-n),Charsets.UTF_8))
        if(System.currentTimeMillis()-o.optLong("at")>MAX_AGE_MS)return null
        val device=o.optString("device").takeIf { it.isNotEmpty() } ?: return null
        val a=o.optJSONArray("rows") ?: return null
        Triple(o.optString("account"),device,rowsOf(a))
    }.getOrNull()
    /** The rows as kept. The start shows the S stroke while the list loads, never the kept rows ([show]) -
     * so only that the account has chats is kept, one empty row (review 2026-11-10: the chats' names and last lines were
     * still written to the file and to the account's settings, though nothing showed them). */
    fun rowsJson(rows:List<ChatRow>):JSONArray {
        val list=JSONArray()
        if(rows.any { !it.section && !it.key.startsWith("hit:") })list.put(JSONObject().put("k","kept"))
        return list
    }
    fun rowsOf(a:JSONArray):List<ChatRow> = (0 until minOf(a.length(),40)).mapNotNull { a.optJSONObject(it) }.map { r ->
        ChatRow(r.optString("k").take(80),r.optString("t").take(80),r.optString("p").take(160),r.optString("m").take(16),r.optInt("u"),
            r.optBoolean("me"),r.optBoolean("c"),r.optString("l").take(2),r.optInt("a") to r.optInt("b"))
    }

    /** The list at once after the PIN too. An account with a code keeps the list's
     * last look in its own settings ("nk_start_list", a native key the page never sees) - inside the account's encrypted
     * storage, which only its code opens, beside the chats themselves. Right after the code opens the account it is drawn
     * by [show] as the look without a code is, until the live list is there. Never a hidden account's. */
    const val PIN_SETTING="nk_start_list"
    /** The setting's value for [rows] (with the time it was kept). */
    fun pinLook(rows:JSONArray):JSONObject=JSONObject().put("at",System.currentTimeMillis()).put("rows",rows)
    /** The rows kept in the account's settings text [settings], or null (none, unreadable, older than 30 days). */
    fun pinLookRows(settings:String?):List<ChatRow>? = runCatching {
        val o=JSONObject(settings ?: return null).optJSONObject(PIN_SETTING) ?: return null
        if(System.currentTimeMillis()-o.optLong("at")>MAX_AGE_MS)return null
        rowsOf(o.optJSONArray("rows") ?: return null).takeIf { it.isNotEmpty() }
    }.getOrNull()
    /** Removes the kept look and its key (sign-out, a PIN, an erase, a deletion, a removed phone); nothing queued before
     * lands after it, and the live list keeps nothing more. Any thread. */
    fun clear(context:Context) {
        blocked=true;lastText=null
        synchronized(lock) {
            generation++
            val app=context.applicationContext
            runCatching { file(app).delete() };runCatching { tmp(app).delete() }
            runCatching { store().deleteEntry(ALIAS) }
        }
    }

    private var shown:View?=null
    private var shownAt=0L
    /** The chat tapped on the kept look: the live list opens it when it comes (hide's answer). */
    private var tapped:String?=null
    private var tappedAt=0L
    /** Main thread: draws [rows] over everything until [hide] (or 5 s). A tapped chat waits for the live list. */
    fun show(activity:Activity,rows:List<ChatRow>) {
        // A chat cannot open from the kept rows
        // anyway, so the start's S stroke stays until the live list is drawn (finishBrand) instead of them.
        if(rows.isNotEmpty()) { showBrand(activity,force=true);holdBrand(10_000);return }
        if(shown!=null || rows.isEmpty())return
        dropBrand() // Review 2026-10-27: the kept list replaces the mark; it never finishes over the live list later.
        val ui=WalletUi(activity)
        tapped=null
        val list=NativeChatListView(activity,ui,onOpen={ row -> if(row.key.startsWith("dm:") || row.key.startsWith("group:")) { tapped=row.key;tappedAt=SystemClock.elapsedRealtime() } },
            onCompose={ _ -> },onSearch={},onLock={})
        list.setRows(rows)
        val cover=FrameLayout(activity).apply { setBackground(ui.background());isClickable=true;addView(list,FrameLayout.LayoutParams(-1,-1)) }
        ChatInsets.keep(cover,list,bottom=false)
        cover.translationZ=Motion.OVER_TABS;activity.addContentView(cover,FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
        shown=cover;shownAt=SystemClock.elapsedRealtime()
        // The live list takes it over (hide); 10 s at most (5 s left an empty list on a slow cold start, 2026-11-01).
        // A chat tapped on it still opens when the live list comes later (emulator 2026-11-03: the list came after 10 s and
        // the tap was lost) - within 20 s of the tap, never long after.
        cover.postDelayed({ if(shown===cover)hide(keepTap=true) },10_000)
    }
    /** Main thread: the kept look goes (the live list is there, or something else is shown); the chat tapped on it, if any,
     * for the live list only ([live]). [keepTap]: the tap waits for the live list (the fallback). */
    fun hide(live:Boolean=false,under:ViewGroup?=null,keepTap:Boolean=false):String? {
        val v=shown ?: return if(live)tapped.takeIf { SystemClock.elapsedRealtime()-tappedAt<20_000 }.also { tapped=null } else run { tapped=null;null }
        shown=null
        val chat=tapped.takeIf { live };if(!keepTap)tapped=null
        android.util.Log.w("SKAM","timing: start list shown "+(SystemClock.elapsedRealtime()-shownAt)+" ms before the live one")
        // Over the live list it fades into it (the rows and their frames settle without a jump); otherwise it goes at once.
        // In the live list's overlay ([under]) while it fades: an overlay's views take no touches, so a tap reaches the list
        // (review 2026-11-01: the fading copy's rows swallowed taps), and it stays under the tab bar and the banners above it.
        val host=under ?: v.parent as? ViewGroup
        // A chat tapped on it opens at once: then it goes at once too, never fading over that chat (review 2026-11-01).
        if(live && chat==null && Motion.enabled() && host!=null) { host.overlay.add(v);v.animate().alpha(0f).setDuration(180).withEndAction { host.overlay.remove(v) }.start() }
        else (v.parent as? ViewGroup)?.removeView(v)
        return chat
    }
    val showing get()=shown!=null
    /** A tapped chat the live list cannot open yet (its rows not read, an early reveal): kept for its next look, within the
     * same 20 s of the tap. */
    fun keepTap(key:String) { tapped=key }
    /** The live list is opening the tapped chat (posted, main thread). */
    var opening=false
    /** A chat tapped on the kept look still waits to open (nothing else should come up over it first). */
    val tapPending get()=opening || (tapped!=null && SystemClock.elapsedRealtime()-tappedAt<20_000)

    private var brand:View?=null
    /** The start mark's square, where the splash's S stood and as big: in the middle of the window (it stood 28 dp higher) and,
     * on Samsung's One UI, whose splash draws the icon 1.12 times larger than Android's own, as much larger (S23 2026-12-01:
     * the S shrank as SKAM opened). */
    fun markSide(context:android.content.Context):Int {
        val dp=if(android.os.Build.MANUFACTURER.equals("samsung",ignoreCase=true)) 175f else 156f
        return (dp*context.resources.displayMetrics.density).toInt()
    }
    /** The
     * mark is on screen - put up, or finishing its letter and fading - and the tab bar waits under it (NativeTabBar). */
    private var leaving:View?=null
    val brandUp get()=brand!=null || leaving?.isAttachedToWindow==true
    /** The page's start screen was painted once: the native mark is never put over it afterwards. */
    @Volatile private var pagePainted=false
    /** Without a kept list, the splash's S goes on as the «Росчерк» on the
     * splash's colours until the page's own start screen is painted ([hideBrand], at most 3 s). Main thread.
     * [force]: a right-length code was just typed on the lock pad -
     * the mark covers the page's lock card and the list's own loading until the list (or the screen opened) is drawn. */
    fun showBrand(activity:Activity,force:Boolean=false) {
        if(brand!=null || shown!=null || (pagePainted && !force))return
        val ui=WalletUi(activity)
        val cover=android.widget.LinearLayout(activity).apply {
            orientation=android.widget.LinearLayout.VERTICAL;gravity=android.view.Gravity.CENTER;isClickable=true
            setBackgroundColor(SkamTheme.launchGround(ui.theme)) // The theme's start colours, as the splash.
            val side=markSide(activity)
            addView(StrokeMark(activity,SkamTheme.launchInk(ui.theme)),android.widget.LinearLayout.LayoutParams(side,side))
        }
        cover.translationZ=Motion.OVER_TABS;activity.addContentView(cover,FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
        brand=cover
        // The mark stays until the first screen, at most 8 s.
        armFallback(cover,8000)
    }
    private var fallback:Runnable?=null
    private fun armFallback(cover:View,ms:Long) {
        fallback?.let { cover.removeCallbacks(it) }
        fallback=Runnable { if(brand===cover)dropBrand() }.also { cover.postDelayed(it,ms) }
    }
    fun hideBrand() { pagePainted=true;dropBrand() }
    /** After [ms] (a window fading in over the mark: the page under it never shows for a moment). */
    fun dropBrandAfter(ms:Long) { val v=brand ?: return;armFallback(v,ms) }
    /** At once (a start screen of the page's, a refused opening, the code pad cancelled). */
    fun dropBrand() { val v=brand ?: return;brand=null;fallback?.let { v.removeCallbacks(it) };fallback=null;(v.parent as? ViewGroup)?.removeView(v) }
    /** The page is painted: the mark is never put up again. */
    fun pagePainted() { pagePainted=true }
    /** A new activity: the new page is
     * not painted yet, and the views kept here belong to the old window. Main thread. */
    fun newActivity(activity:Activity) {
        pagePainted=false
        brand?.let { if(it.context!==activity) { fallback?.let { f -> it.removeCallbacks(f) };fallback=null;brand=null } }
        shown?.let { if(it.context!==activity)shown=null }
    }
    /** The account is being opened (the fingerprint prompt,
     * the code pad over the mark): the mark stays under it - never the page's «С возвращением» - for up to 20 s more. */
    fun holdBrand(ms:Long=20_000) { val v=brand ?: return;armFallback(v,ms) }
    /** The live chat list is drawn: the «Росчерк» fades away at once. It no longer waits
     * for its whole letter (up to 2.8 s, ~1.5 s on average, of a list ready under it). */
    fun finishBrand() {
        val v=brand ?: return
        brand=null;fallback?.let { v.removeCallbacks(it) };fallback=null
        com.skammessenger.StartTiming.mark("list seen",again=true) // the mark goes: what the person sees from here
        v.isClickable=false;v.isFocusable=false // Fading it no longer takes the taps meant for the list.
        leaving=v
        val gone={ (v.parent as? ViewGroup)?.removeView(v);if(leaving===v)leaving=null }
        if(Motion.enabled()) v.animate().alpha(0f).setDuration(150).withEndAction { gone() }.start() else gone()
    }
}
