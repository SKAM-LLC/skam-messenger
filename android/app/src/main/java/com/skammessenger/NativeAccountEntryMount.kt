package com.skammessenger

import android.graphics.Color
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import com.skammessenger.history.*

/** The native account entry over the page. Started only on Main by the cold-start
 * check or a native gesture (MainActivity.requestNativeEntry), one at a time. The host reserves the page at once, asks the
 * bridges to cancel their old work and waits for the page's calls to drain; then, on its ORIGINAL borrower stack, the
 * metadata-only Lease is retained (attachWithOwner) BEFORE anything is acquired, NativeText's existing store is lent for the
 * exact reservation (borrowForNativeEntryRetained hands the loan into that same Lease), and the page's push operations are
 * retired into the same scope. The code entry is shown over the page in this secure window; its preparation is handed into
 * the Lease as soon as it exists. The page comes back only as a fresh document, and only when the host released it (every
 * acquired resource closed and the scope COMPLETE); a BLOCKED end keeps the page closed and says to restart SKAM. Back
 * before the entry appears cancels the host; the entry screen handles Back itself. */
internal class NativeAccountEntryMount(private val activity:MainActivity,private val page:NativeAccountEntryPrivatePage) {
    enum class State { IDLE, ACQUIRING, MOUNTED, RELEASED, BLOCKED }
    @Volatile var state:State=State.IDLE;private set
    private var host:NativeAccountEntryHost?=null
    private var overlay:FrameLayout?=null
    private var back:OnBackPressedCallback?=null
    /** Point 30: the step whose refusal ended this entry, for the BLOCKED notice only. */
    private enum class Refusal { OTHER, OCCUPIED }
    @Volatile private var refusal:Refusal?=null

    /** Main only. False while another entry is open or after a BLOCKED end (only a restart opens a page again). */
    fun request():Boolean=requestWith(null)
    /** Original successful create reply chose this exact bootstrap; no later worker may substitute another one. */
    fun requestFirstSetup(exact:NativeAccountEntryCryptoCall.FirstSetup):Boolean {
        exact.requireCurrent()
        return requestWith(exact)
    }
    private fun requestWith(firstSetup:NativeAccountEntryCryptoCall.FirstSetup?):Boolean {
        demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
        if(state==State.ACQUIRING || state==State.MOUNTED || state==State.BLOCKED)return false
        refusal=null
        demand(ScreenCapturePolicy.asChosen(activity),VaultError.UNAVAILABLE)
        val text=runCatching { activity.module(NativeTextPlugin::class.java) }.getOrNull() ?: throw VaultException(VaultError.UNAVAILABLE)
        val crypto=runCatching { activity.module(CryptoPlugin::class.java) }.getOrNull() ?: throw VaultException(VaultError.UNAVAILABLE)
        val net=runCatching { activity.module(NetPlugin::class.java) }.getOrNull() ?: throw VaultException(VaultError.UNAVAILABLE)
        val wallet=runCatching { activity.module(WalletPlugin::class.java) }.getOrNull()
        val push=runCatching { activity.module(PushPrivacyPlugin::class.java) }.getOrNull()
        // A new account's first start is one picture to its chats. A creation's is up
        // since the welcome's tap; a restore by the phrase starts its own here, over the black cover below and all after it.
        if(firstSetup?.registrationName!=null)
            NativeCreatingCover.overAll(activity,com.skammessenger.wallet.WalletUi(activity),activity.getString(R.string.entry_restoring))
        val firstStart=java.util.concurrent.atomic.AtomicBoolean(false)
        // An existing account without a PIN opens here by its device record.
        val deviceStart=java.util.concurrent.atomic.AtomicBoolean(false)
        // The page is covered at once: nothing behind it is touchable while its calls drain.
        val cover=FrameLayout(activity).apply { isClickable=true;isFocusable=true;setBackgroundColor(Color.BLACK) }
        activity.addContentView(cover,ViewGroup.LayoutParams(-1,-1))
        overlay=cover;state=State.ACQUIRING
        val cancelBack=object:OnBackPressedCallback(true) { override fun handleOnBackPressed() { host?.close() } }
        back=cancelBack;activity.onBackPressedDispatcher.addCallback(activity,cancelBack)
        try {
            host=NativeAccountEntryHost.attachWithOwner(activity.lifecycle,page.barrier,page.pageEpoch(),
                cancelPage={
                    // Requests only (off Main, after the reservation): each bridge fences and queues its own cleanup.
                    listOf<()->Unit>({ text.cancelForNativeEntry() },{ push?.cancelForNativeEntry() },
                        { wallet?.cancelForNativeEntry() },{ net.cancelForNativeEntry() }).forEach { request -> try { request() } catch(_:Throwable) { } }
                },
                borrow={ owner,active,retain ->
                    // ORIGINAL borrower stack: the metadata-only Lease is retained BEFORE any acquisition.
                    val lease=NativeAccountEntryStoreLease(NativeAccountEntryCloseCapture(),{ held,screenActive,onDisposed ->
                        mountEntry(held,crypto,net,screenActive,onDisposed,firstStart.get(),firstSetup,deviceStart.get()) },sourceReturned={true})
                    retain(lease)
                    // 2026-11-13 (no page; S23: a QR transfer's registration refused at completeNativeCutover). The source
                    // to retire was the page's document, proven gone by a fresh document's challenge (the crypto ingress). With no
                    // page the source is the native session: its work was cancelled (cancelForNativeEntry), its calls are refused
                    // while this entry owns the barrier, and they were drained before this borrow (the owner is ready). So it is
                    // retired here, on Main, before the entry's screen exists; the session that follows is a fresh one (freshStart).
                    activity.runOnUiThread { runCatching { owner.sourceRetirementReturned() }
                        .onFailure { android.util.Log.w("SKAM","entry: the source's retirement was not recorded: "+it.javaClass.simpleName) } }
                    // Point 30: which acquisition step refused, so a BLOCKED end can say why. Display only;
                    // every refusal is rethrown unchanged.
                    var stage=Refusal.OTHER
                    try {
                        // Host has drained the original page's workers. Reject a replacement published
                        // before reserve, BEFORE retiring the old source or borrowing/opening the Store.
                        firstSetup?.requireIdentityCurrent()
                        text.lendStoreForEntry(owner,lease.capture,lease::acceptLoan)
                        val loan=lease.loan()
                        if(loan!=null && active()) {
                            // «Добавить аккаунт» starts beside the accounts there while there is room.
                            firstStart.set(!loan.hasAccounts() || (firstSetup?.adding==true && loan.roomForAccount()))
                            if(firstSetup?.adding==true && !firstStart.get())stage=Refusal.OTHER // full: never the old-data offer
                            if(firstSetup?.adding!=true)stage=Refusal.OCCUPIED
                            if(firstSetup!=null)demand(firstStart.get(),VaultError.CONFLICT)
                            stage=Refusal.OTHER
                            if(!firstStart.get())deviceStart.set(loan.deviceUnlockOffered())
                        }
                        // The page's push operations: their exact first closer and proof join the same scope.
                        if(loan!=null && active()) {
                            stage=Refusal.OTHER
                            if(push!=null)push.retireOperationsForNative(lease.capture,loan.drain,lease::acquired)
                        }
                    } catch(refused:Throwable) {
                        // Review 2026-10-12 (F7): only the step's own refusal names the cause (the old data: UNAVAILABLE/CONFLICT from
                        // the wallet vacancy check, CONFLICT from the one-account check); a LOCKED fence or another fault is OTHER, so
                        // the destructive offer never follows a transient failure.
                        val code=(refused as? VaultException)?.code
                        refusal=when {
                            stage==Refusal.OCCUPIED && code==VaultError.CONFLICT->Refusal.OCCUPIED
                            else->Refusal.OTHER
                        }
                        throw refused
                    }
                    lease
                },
                onClosed={ result -> finished(result) })
        } catch(error:Throwable) {
            // attachWithOwner refuses before reserving the page (its checks come first): the page was never taken.
            back?.remove();back=null;overlay=null;(cover.parent as? ViewGroup)?.removeView(cover);state=State.IDLE
            NativeCreatingCover.dropWhole() // The page says why; never under the picture.
            throw error
        }
        return true
    }
    /** Main, by the host: the code entry over the borrowed store, inside the cover; its preparation joins the Lease.
     * A first start makes an account without a PIN and [device] opens one,
     * neither with the pad. */
    private fun mountEntry(lease:NativeAccountEntryStoreLease,crypto:CryptoPlugin,net:NetPlugin,
                           active:()->Boolean,onDisposed:()->Unit,creating:Boolean,
                           firstSetup:NativeAccountEntryCryptoCall.FirstSetup?,device:Boolean):NativeAccountEntryHost.Screen {
        val cover=overlay ?: throw VaultException(VaultError.LOCKED)
        val registrationName=firstSetup?.registrationName // Immutable metadata; original bootstrap is intentionally revoked by createFromLoan.
        val loan=lease.loan() ?: throw VaultException(VaultError.LOCKED)
        val permitted=if(BuildConfig.QA_BUILD)BuildConfig.QA_SERVER_URL else "wss://app.skammessenger.com"
        demand(permitted.startsWith("wss://"),VaultError.UNAVAILABLE)
        val server="https://"+permitted.removePrefix("wss://")
        val screen=NativeAccountEntryScreen.attachLoan(activity,loan,crypto,net,{ account -> label(account) },active,onDisposed,
            creating=creating,server=server,beforeCreate={firstSetup?.requireIdentityCurrent()},
            opened={ preparation -> lease.acquiredPreparation(preparation) },
            finishNative={ preparation,hostActive ->
                // the native phases on this entry's capture/drain, each exact result handed into the Lease on the
                // provider's stack before its postchecks. The pre-auth loan already holds the SDK absence End.
                // finishCaptured keeps the ordinary admission gate: while v2 is off it refuses before any publication.
                val drain=(lease.loan() ?: throw VaultException(VaultError.LOCKED)).drain
                // 2026-11-18: an account made with no link to the server, SKAM then closed, came back without its first setup
                // and the server refused it for good («укажите имя»: a new account needs its name). The name now goes on the
                // account's card before the first try, and a later start sends it from there until the server has the account.
                if(creating && registrationName!=null)runCatching {
                    com.skammessenger.history.NativeSignedOut.remember(activity,preparation.accountId(),registrationName,"",preparation.opensWithoutCode()) }
                val name=registrationName ?: runCatching { com.skammessenger.history.NativeSignedOut.card(activity,preparation.accountId())?.name }.getOrNull()
                preparation.connectForNative(net,lease.capture,drain,hostActive,{ exact -> lease.acquired(exact) },name=name)
                preparation.completeNativeCutover(net,lease.loan() ?: throw VaultException(VaultError.LOCKED),hostActive)
                preparation.finishCaptured(net,lease.capture,drain,hostActive,{ ticket -> lease.acquired(ticket) },{ owner -> lease.acquiredSession(owner) })
                // Review 2026-10-26 (variant А): a new account's card at once - the start page counts the visible accounts by their
                // cards, and a reload before its first sign-in reply would otherwise show a new phone's welcome again.
                if(creating && registrationName!=null)runCatching {
                    com.skammessenger.history.NativeSignedOut.remember(activity,preparation.accountId(),registrationName,"",preparation.opensWithoutCode())
                    // Its words are asked to be written until «Слова записаны» (NativePhraseReminder).
                    com.skammessenger.history.NativePhraseReminder.made(activity,preparation.accountId()) }
            },device=device && !creating,adding=creating && firstSetup?.adding==true)
        back?.remove();back=null // The entry screen owns Back from here.
        cover.addView(screen.view,FrameLayout.LayoutParams(-1,-1));state=State.MOUNTED
        return object:NativeAccountEntryHost.Screen {
            override fun holdsCredentialPrompt()=screen.holdsCredentialPrompt()
            override fun close()=screen.close()
        }
    }
    private fun finished(result:NativeAccountEntryHost.Result) {
        host=null;back?.remove();back=null
        val cover=overlay
        if(result.pageReleased) {
            overlay=null;(cover?.parent as? ViewGroup)?.removeView(cover)
            // Lease published the clean Push successor and re-observed its original scope BEFORE Host source release.
            // The old page's JS context, tickets and identity are never resumed.
            state=State.RELEASED
            // No page to load again: the native session starts afresh.
            activity.module(NativeTextPlugin::class.java)?.freshStart()
        } else {
            state=State.BLOCKED
            com.skammessenger.history.NativeCreatingCover.dropWhole() // The notice is read, never covered by the creation's picture.
            cover?.removeAllViews();cover?.addView(blockedNotice(),FrameLayout.LayoutParams(-1,-1))
            // Point 70 (2026-10-12): Back on this notice leaves SKAM instead of reaching the retired page behind it.
            val leave=object:OnBackPressedCallback(true) { override fun handleOnBackPressed() { leaveBlocked() } }
            back=leave;activity.onBackPressedDispatcher.addCallback(activity,leave)
        }
    }
    /** A blocked entry holds until this process ends - the page open it kept borrowed
     * refuses every later open in it. Finishing the task alone left the process cached, and SKAM opened again in it said «Вход
     * пока недоступен» until Android happened to end it. Leaving the notice ends the process too: the restart its text asks for
     * (nothing is open; the store is crash-safe; keys in memory go with the process). */
    private fun leaveBlocked() {
        activity.finishAndRemoveTask()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) },300)
    }
    private fun blockedNotice():View=LinearLayout(activity).apply {
        orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;setPadding(dp(24),dp(24),dp(24),dp(24))
        addView(TextView(activity).apply {
            // Point 30 (field finding 2026-10-12, QA installed over an older app with data): say why instead of a generic notice.
            // Nothing is deleted here and no advice to clear data is given: the old data may hold wallet keys.
            // The old data can be deleted from here, after a strong warning (oldDataErase).
            text=when(refusal) {
                Refusal.OCCUPIED->activity.getString(R.string.entry_blocked_occupied)
                else->activity.getString(R.string.entry_blocked_other)
            }
            setTextColor(Color.WHITE);textSize=18f;gravity=Gravity.CENTER
        })
        // Point 70 (2026-10-12): a way out on the notice itself.
        addView(android.widget.Button(activity).apply {
            text=activity.getString(R.string.entry_close_skam);setOnClickListener { leaveBlocked() }
        },LinearLayout.LayoutParams(-2,-2).apply { topMargin=dp(24) })
        if(refusal==Refusal.OCCUPIED)addView(android.widget.Button(activity).apply {
            text=activity.getString(R.string.entry_old_data_delete);setOnClickListener { oldDataErase() }
        },LinearLayout.LayoutParams(-2,-2).apply { topMargin=dp(12) })
    }
    /** Two confirmations, the second only with the wallet box ticked, then Android's own
     * "clear data" for this app (everything SKAM keeps on this phone; the process ends). Nothing is deleted before that. */
    private fun oldDataErase() {
        val warning=activity.getString(R.string.entry_old_data_warning)
        android.app.AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_old_data_title)).setMessage(warning)
            .setNegativeButton(activity.getString(R.string.entry_cancel),null)
            .setPositiveButton(activity.getString(R.string.entry_continue)) { _,_ -> oldDataEraseFinal() }.show()
    }
    private fun oldDataEraseFinal() {
        val box=android.widget.CheckBox(activity).apply {
            text=activity.getString(R.string.entry_old_data_confirm)
            setPadding(dp(8),dp(8),dp(8),dp(8))
        }
        val frame=FrameLayout(activity).apply { setPadding(dp(16),dp(8),dp(16),0);addView(box) }
        val dialog=android.app.AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_old_data_final_title))
            .setMessage(activity.getString(R.string.entry_old_data_final_message)).setView(frame)
            .setNegativeButton(activity.getString(R.string.entry_cancel),null)
            .setPositiveButton(activity.getString(R.string.entry_old_data_final_button)) { _,_ ->
                val manager=activity.getSystemService(android.app.ActivityManager::class.java)
                val started=try { manager?.clearApplicationUserData()==true } catch(_:Throwable) { false }
                if(!started)com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.entry_old_data_failed),long=true)
            }.create()
        dialog.setOnShowListener {
            val erase=dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE);erase.isEnabled=false
            box.setOnCheckedChangeListener { _,checked -> erase.isEnabled=checked }
        }
        dialog.show()
    }
    private fun dp(value:Int)=(value*activity.resources.displayMetrics.density).toInt()
    /** The account's neutral native label: a prefix of its public key (the page's names never reach native screens). */
    private fun label(account:HistoryAccount):String=activity.getString(R.string.entry_account_key,account.account.take(8))
    /** Device tests: the host, so a test can close it as Back or STOP would. */
    internal fun closeForTest() { host?.close() }
}
