package com.skammessenger.history

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The delete request reached the server, but its answer did not come back (the connection ended first): the account may be
 * deleted there. The delete screen erases nothing then and ends SKAM; the next open finds out - deleted, its vault mark
 * erases it; not deleted, it opens as before. */
internal class NativeDeletionOutcomeUnknown(cause:Throwable):RuntimeException("Account deletion outcome unknown",cause)

/** Erases the open account from this phone, the only one too: v1's «Удалить ключи с этого телефона» for a v2 account — the
 * warning, then an explicit button; nothing is erased by opening the screen. The core erases (NativeAccountSlot
 * .eraseOwnedAccount, the API); this screen is the. The text never says whether other accounts exist (hidden ones
 * stay hidden). Once started the erase is not interrupted — Back, the background, a close or the account closing under it —
 * and always reports: [Outcome.ERASED], or [Outcome.UNKNOWN] when it failed, since a failure may already have committed the
 * store's erase intent. Never a promise either way: the host then locks and reopens the app, whose existing recovery settles
 * it. [Outcome.CANCELLED] only when the erase never ran. Mount [view] in the native host (FLAG_SECURE). */
internal class NativeAccountEraseScreen private constructor(
    context: Context, private val lifecycle: Lifecycle, private val label: String, erase: ((Boolean) -> Unit) -> Unit,
    subscribeOwner: ((() -> Unit) -> Closeable), private val ownerActive: () -> Boolean,
    private val deletedOnServer: Boolean, private var finished: ((Outcome) -> Unit)?,
    /** The account's delete - set, this screen is its one confirmation: the button first
     * asks the server to delete the account (this call, on the screen's worker; a throw means not deleted) and only then
     * erases it here. Null: the erase only. */
    private val deleteOnServer: (() -> Unit)? = null,
    /** The delete's second step. Null (fixtures) keeps the one-button screen. */
    private val confirmDelete: DeleteConfirm? = null,
) : Closeable {
    /** Both run on the screen's worker: [pinOn] - whether the account opens with a code; [check] - the typed code ("ok",
     * "wrong" counted like an unlock, "backoff", anything else ends the screen); [check] wipes the code. */
    internal class DeleteConfirm(val pinOn: () -> Boolean, val check: (CharArray) -> String)
    enum class Outcome { ERASED, CANCELLED, UNKNOWN }
    private enum class Page { INTRO, CONFIRM, ERASING, UNKNOWN, CLOSED }
    private var pad: NativeCodePad? = null
    private val ui = WalletUi(context)
    private val main = Handler(Looper.getMainLooper())
    // Dropped when the screen ends (audit 2026-10-14): the core's erase handle is not kept reachable through a finished screen.
    @Volatile private var erase: (((Boolean) -> Unit) -> Unit)? = erase
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(1))
    private val ownerRevoked = AtomicBoolean(false)
    private var ownerSubscription: Closeable? = null
    private val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val view = FrameLayout(context).apply {
        isSaveEnabled = false; isSaveFromParentEnabled = false; setBackground(ui.background())
        if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        addView(ScrollView(context).apply {
            isFillViewport = true; isSaveEnabled = false
            addView(NativeEntryColumn(context, ui.dp(560), content), ViewGroup.LayoutParams(-1, -2))
        }, FrameLayout.LayoutParams(-1, -1))
    }.also { NativeEntryUi.insetPadding(it, content, ui.dp(20), ui.dp(24), ui.dp(20), ui.dp(24)) }
    private var page = Page.INTRO
    private var closeRequested = false
    // Design B's deletion screen (design/pin-wallet-accounts): the avatar in a ring filling per
    // step, the steps' marks, the dust on the phone's step. Set by render(ERASING).
    private var avatar: NativeEraseAvatar? = null
    private var marks: List<NativeEraseStepMark> = emptyList()
    private var runTitle: android.widget.TextView? = null
    private var runNote: android.widget.TextView? = null
    private var back: OnBackPressedCallback? = null
    private val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_DESTROY) close() }
    init {
        onUi(); demand(lifecycle.currentState != Lifecycle.State.DESTROYED, VaultError.LOCKED)
        demand(label.isNotBlank() && label.length <= 80, VaultError.INVALID)
        render(Page.INTRO)
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) = close()
        })
        try {
            // May run inside an identity monitor: fence at once, act on Main. The erase itself closes the account, so a
            // revocation during or after it changes nothing; before it, the screen ends.
            ownerSubscription = subscribeOwner { ownerRevoked.set(true); main.post { if (page == Page.INTRO) close() } }
            lifecycle.addObserver(observer)
        } catch (error: Exception) { close(); throw error }
    }
    private fun onUi() = demand(Looper.myLooper() == Looper.getMainLooper(), VaultError.UNAVAILABLE)
    private fun owned() = !ownerRevoked.get() && ownerActive()
    private fun visible() = page != Page.CLOSED && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    /** The screen's texts in the interface language (res/values-xx/entry.xml). */
    private fun str(id: Int): String = content.context.getString(id)
    private fun str(id: Int, arg: Any): String = content.context.getString(id, arg)
    private fun line(text: String, heading: Boolean = false, secondary: Boolean = false) =
        ui.text(text, if (heading) 24f else 17f, bold = heading, secondary = secondary).also {
            if (heading) NativeEntryUi.heading(it)
            content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(if (heading) 20 else 16) })
        }
    private fun action(text: String, run: () -> Unit) = ui.button(text) { if (visible()) run() }.also {
        it.isSaveEnabled = false; content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(12) })
    }
    private fun render(next: Page, note: String? = null) {
        onUi(); val moved = page != next && content.childCount > 0; page = next; content.removeAllViews()
        if (moved) com.skammessenger.chats.Motion.contentIn(content) // the next page a short way in, as a settings section
        when (next) {
            Page.INTRO -> {
                val deleting = deleteOnServer != null
                if (deleting) { renderDeleteIntro(note); return }
                line(str(if (deleting) R.string.entry_delete_title else R.string.entry_erase_title), true)
                // Deleted on the server: the account is gone for good, the recovery phrase no longer brings it back.
                line(str(if (deleting) R.string.entry_delete_intro else if (deletedOnServer) R.string.entry_erase_deleted_intro else R.string.entry_erase_intro, label))
                line(str(if (deleting) R.string.entry_delete_warning else if (deletedOnServer) R.string.entry_erase_deleted_warning else R.string.entry_erase_warning), secondary = true)
                note?.let { line(it) }
                action(str(if (deleting) R.string.entry_delete_button else R.string.entry_erase_button),
                    if (deleting && confirmDelete != null) ::confirmNow else ::eraseNow).setTextColor(ui.danger)
                action(str(R.string.entry_cancel), ::close)
            }
            Page.CONFIRM -> Unit // Drawn by renderConfirm once the worker knows whether the account has a code.
            Page.ERASING -> renderRunning()
            Page.UNKNOWN -> {
                line(str(R.string.entry_erase_title), true)
                line(str(R.string.entry_erase_unknown))
                action(str(R.string.entry_continue), ::close)
            }
            Page.CLOSED -> Unit
        }
    }
    /** Design B's confirmation of a delete: the account's initial with a trash mark, «Удалить аккаунт «Имя»?», «Это нельзя
     * отменить», the card of what goes (the server's data, the groups you made, the phrase, every session), the small print. */
    private fun renderDeleteIntro(note: String?) {
        val ctx = content.context
        val head = android.widget.FrameLayout(ctx)
        val disc = android.widget.TextView(ctx).apply {
            text = label.trim().take(1).uppercase(); textSize = 28f; gravity = android.view.Gravity.CENTER; setTextColor(android.graphics.Color.WHITE)
            typeface = ui.titleFont; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO // UI audit 2026-11-01: Golos, not the system bold.
            val t = NativeEraseVisuals.tone(label)
            background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, t).apply { shape = android.graphics.drawable.GradientDrawable.OVAL }
        }
        head.addView(disc, android.widget.FrameLayout.LayoutParams(ui.dp(72), ui.dp(72)))
        val badge = android.widget.TextView(ctx).apply {
            text = "✕"; textSize = 13f; gravity = android.view.Gravity.CENTER; setTextColor(android.graphics.Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(ui.danger); setStroke(ui.dp(3), ui.ground) }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        head.addView(badge, android.widget.FrameLayout.LayoutParams(ui.dp(30), ui.dp(30)).apply { leftMargin = ui.dp(50); topMargin = ui.dp(48) })
        content.addView(head, LinearLayout.LayoutParams(ui.dp(84), ui.dp(80)).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL; bottomMargin = ui.dp(12) })
        line(str(R.string.entry_delete_ask, label), true).gravity = android.view.Gravity.CENTER
        line(str(R.string.entry_delete_irreversible), secondary = true).gravity = android.view.Gravity.CENTER
        val card = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; background = ui.card(16, ui.surface2); setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6)) }
        for ((i, id) in listOf(R.string.entry_delete_cons_server, R.string.entry_delete_cons_groups, R.string.entry_delete_cons_phrase, R.string.entry_delete_cons_sessions).withIndex()) {
            if (i > 0) card.addView(View(ctx).apply { setBackgroundColor(ui.line) }, LinearLayout.LayoutParams(-1, 1))
            card.addView(ui.text("•  " + str(id), 15f).apply { setPadding(0, ui.dp(10), 0, ui.dp(10)) }, LinearLayout.LayoutParams(-1, -2))
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(12) })
        // The Google Play build has no wallet: its small print does not speak of one.
        line(str(if (!com.skammessenger.Store.wallet(ctx)) R.string.entry_delete_small_print_play else R.string.entry_delete_small_print), secondary = true).textSize = 13f
        note?.let { line(it).setTextColor(ui.danger) }
        action(str(R.string.entry_delete_forever), if (confirmDelete != null) ::confirmNow else ::eraseNow).setTextColor(ui.danger)
        action(str(R.string.entry_cancel), ::close)
    }
    /** The running deletion: the ring around the avatar, the title, «Не закрывайте приложение», and its steps - the server's
     * delete (which also ends every session) and this phone's erase; an erase only (the account already gone on the server,
     * the phone removed) has the phone's step alone. */
    private fun renderRunning() {
        val ctx = content.context
        val deleting = deleteOnServer != null
        val a = NativeEraseAvatar(ctx, label.trim().take(1).uppercase(), label, ui.danger, android.graphics.Color.parseColor("#5F5F66"),
            ui.accent, ui.accentInk, ui.surface2) // UI audit 2026-11-01: the theme's ink on the accent.
        content.addView(a, LinearLayout.LayoutParams(-2, -2).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL; bottomMargin = ui.dp(10) })
        runTitle = line(str(if (deleting) R.string.entry_delete_running else R.string.entry_erasing_title, label), true).also { it.gravity = android.view.Gravity.CENTER }
        runNote = line(str(R.string.entry_delete_keep_open), secondary = true).also { it.gravity = android.view.Gravity.CENTER }
        val steps = if (deleting) listOf(R.string.entry_delete_step_server, R.string.entry_delete_step_sessions, R.string.entry_delete_step_phone)
            else listOf(R.string.entry_delete_step_phone)
        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        marks = steps.map { id ->
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL; setPadding(ui.dp(4), ui.dp(9), ui.dp(4), ui.dp(9)) }
            val mark = NativeEraseStepMark(ctx, ui.muted, ui.ink, ui.accent, ui.accentInk, ui.danger)
            row.addView(mark); row.addView(ui.text(str(id), 15f).apply { setPadding(ui.dp(12), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
            list.addView(row, LinearLayout.LayoutParams(-1, -2)); mark
        }
        content.addView(list, LinearLayout.LayoutParams(-1, -2))
        avatar = a
        if (deleting) { marks[0].state = NativeEraseStepMark.State.RUN; a.progress = .12f } else phoneStep()
    }
    /** The phone's step begins: the dust beside the erase (it never holds the erase back). */
    private fun phoneStep() {
        val a = avatar ?: return
        marks.dropLast(1).forEach { it.state = NativeEraseStepMark.State.OK }
        marks.last().state = NativeEraseStepMark.State.RUN
        a.progress = if (marks.size > 1) .67f else .34f
        a.dissolve()
    }
    /** Erased: the last mark done, the ring full, the check, «Аккаунт удалён»; SKAM starts again 1.2 s later. */
    private fun erasedLook(done: () -> Unit) {
        val a = avatar ?: return done()
        marks.forEach { it.state = NativeEraseStepMark.State.OK }
        a.progress = 1f
        main.postDelayed({
            a.done()
            runTitle?.text = str(R.string.entry_delete_done)
            runNote?.text = str(if (marks.size > 1) R.string.entry_delete_done_both else R.string.entry_delete_done_phone)
            main.postDelayed(done, 1200)
        }, 300)
    }
    /** The delete's second step: the code pad when the account opens with a code, else the «I understand» tick. */
    private fun confirmNow() {
        onUi(); if (page != Page.INTRO || !visible()) return
        if (!owned()) { close(); return }
        val confirm = confirmDelete ?: return eraseNow()
        page = Page.CONFIRM; content.removeAllViews(); line(str(R.string.entry_delete_confirm_title), true)
        try { worker.execute {
            val coded = runCatching { confirm.pinOn() }.getOrDefault(true) // Unknown: ask the code (the safe side).
            main.post { if (page == Page.CONFIRM && visible()) renderConfirm(coded, null) }
        } } catch (_: Exception) { render(Page.INTRO, str(R.string.entry_erase_start_failed)) }
    }
    private fun renderConfirm(coded: Boolean, note: String?) {
        onUi(); page = Page.CONFIRM; content.removeAllViews(); pad?.close(); pad = null
        line(str(R.string.entry_delete_confirm_title), true)
        line(str(R.string.entry_delete_confirm_text, label))
        note?.let { line(it).setTextColor(ui.danger) }
        val confirm = confirmDelete ?: return
        if (coded) {
            line(str(R.string.entry_delete_confirm_code), secondary = true)
            val entry = NativeCodePad(content.context, ui, NativeCodePad.Kind.PIN, str(R.string.entry_delete_confirm_ok), {}, onSubmit@{ chars, kind ->
                if (page != Page.CONFIRM || !visible()) { chars.fill('\u0000'); return@onSubmit }
                if (kind == NativeCodePad.Kind.PATTERN && NativeCodePad.points(chars) < NativeCodePad.MIN_POINTS) {
                    chars.fill('\u0000'); renderConfirm(true, str(R.string.entry_pattern_too_short)); return@onSubmit
                }
                pad?.setEnabled(false)
                try { worker.execute {
                    val verdict = try { confirm.check(chars) } catch (_: Exception) { "locked" } finally { chars.fill('\u0000') }
                    android.util.Log.w("SKAM", "delete confirm: " + verdict) // Only the verdict word.
                    main.post {
                        if (page != Page.CONFIRM || !visible()) return@post
                        when (verdict) {
                            "ok" -> { pad?.close(); pad = null; page = Page.INTRO; eraseNow() }
                            "wrong" -> renderConfirm(true, str(R.string.entry_delete_wrong_code))
                            "backoff" -> renderConfirm(true, str(R.string.entry_delete_backoff))
                            else -> close()
                        }
                    }
                } } catch (_: Exception) { chars.fill('\u0000'); renderConfirm(true, str(R.string.entry_erase_start_failed)) }
            })
            pad = entry
            entry.fixedAny(NativeCodePad.knownLengths(content.context))
            content.addView(entry.view, LinearLayout.LayoutParams(-1, -2))
        } else {
            val tick = android.widget.CheckBox(content.context).apply {
                text = str(R.string.entry_delete_confirm_check); isSaveEnabled = false; ui.styleChoice(this)
            }
            content.addView(tick, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) })
            val go = action(str(R.string.entry_delete_confirm_button)) { if (tick.isChecked) { page = Page.INTRO; eraseNow() } }
            go.setTextColor(ui.danger); go.isEnabled = false
            tick.setOnCheckedChangeListener { _, checked -> go.isEnabled = checked }
        }
        action(str(R.string.entry_cancel), ::close)
    }
    private fun eraseNow() {
        onUi(); if (page != Page.INTRO || !visible()) return
        // The account closed under the screen (a lock, the page reloaded): the button ends the screen instead of doing nothing.
        if (!owned()) { close(); return }
        render(Page.ERASING)
        // The core answers through a callback: the screen reports what that callback says, once, and nothing before it - a throw while starting is
        // a failure (a durable intent may already be committed), a second answer is ignored.
        val reported = AtomicBoolean(false)
        val report: (Boolean) -> Unit = { erased -> if (reported.compareAndSet(false, true)) main.post { if (page == Page.ERASING) when {
            erased -> erasedLook { if (page == Page.ERASING) finish(Outcome.ERASED) }
            closeRequested || !visible() -> finish(Outcome.UNKNOWN)
            else -> render(Page.UNKNOWN)
        } } }
        try {
            val run = erase ?: return render(Page.INTRO, str(R.string.entry_erase_start_failed))
            val server = deleteOnServer
            worker.execute {
                // The server first: not deleted there (a refusal, no network) - nothing is erased here and the screen says
                // so. A delete whose reply was lost may have happened: UNKNOWN, SKAM ends, and the vault mark written before
                // the request lets the next open erase the account once the server says it is deleted.
                val refused = if (server == null) null else runCatching { server() }.exceptionOrNull()
                if (refused != null) {
                    main.post { if (page == Page.ERASING) when {
                        refused is NativeDeletionOutcomeUnknown ->
                            if (closeRequested || !visible()) finish(Outcome.UNKNOWN) else render(Page.UNKNOWN)
                        closeRequested || !visible() -> finish(Outcome.CANCELLED)
                        else -> render(Page.INTRO, str(R.string.entry_delete_failed))
                    } }
                    return@execute
                }
                // The server deleted the account (its sessions ended with it): the phone's step, the dust beside the erase.
                if (server != null) main.post { if (page == Page.ERASING) phoneStep() }
                try { run(report) } catch (_: Throwable) { report(false) }
            }
        } catch (_: Exception) { render(Page.INTRO, str(R.string.entry_erase_start_failed)) } // erase never ran.
    }
    private fun finish(outcome: Outcome) {
        onUi(); if (page == Page.CLOSED) return
        ownerRevoked.set(true)
        val subscription = ownerSubscription; ownerSubscription = null
        val navigation = back; back = null; val done = finished; finished = null
        erase = null
        listOf<() -> Unit>({ render(Page.CLOSED) }, { lifecycle.removeObserver(observer) }, { navigation?.remove() },
            { subscription?.close() }, { worker.shutdown() }, { done?.invoke(outcome) })
            .forEach { try { it() } catch (_: Exception) { } }
    }
    /** Back, the screen's own buttons, the host or a detached view: before the erase this cancels it; a running erase still
     * finishes and reports its outcome. */
    override fun close() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { close() }; return }
        when (page) {
            Page.CLOSED -> Unit
            Page.ERASING -> closeRequested = true
            Page.UNKNOWN -> finish(Outcome.UNKNOWN)
            Page.INTRO, Page.CONFIRM -> { pad?.close(); pad = null; finish(Outcome.CANCELLED) }
        }
    }

    companion object {
        /** [erase]: the open slot's eraseOwnedAccount; [subscribeOwner]/[ownerActive]: the same slot's owner (its identity's
         * onRevoked), as the preparation screen takes them; [label]: the account's own name. Main thread. The window
         * follows the app-wide screenshot choice while the screen is mounted, never a chat's (ScreenCapturePolicy.hold). */
        fun attach(activity: ComponentActivity, label: String, erase: () -> Unit, subscribeOwner: ((() -> Unit) -> Closeable),
                   ownerActive: () -> Boolean, finished: (Outcome) -> Unit): NativeAccountEraseScreen =
            attachAsync(activity, label, synchronous(erase), subscribeOwner, ownerActive, finished = finished)
        /** [erase] answers through its callback, true only for an erase and a clean return (the core's NativeAccountErasure
         * .erase(done)); the screen waits for that answer. [deletedOnServer]: the account was deleted on the server - the
         * screen says it is gone for good instead of pointing at the recovery phrase. */
        fun attachAsync(activity: ComponentActivity, label: String, erase: ((Boolean) -> Unit) -> Unit, subscribeOwner: ((() -> Unit) -> Closeable),
                   ownerActive: () -> Boolean, deletedOnServer: Boolean = false, deleteOnServer: (() -> Unit)? = null,
                   confirmDelete: DeleteConfirm? = null, finished: (Outcome) -> Unit): NativeAccountEraseScreen {
            demand(Looper.myLooper() == Looper.getMainLooper(), VaultError.UNAVAILABLE)
            val hold = com.skammessenger.ScreenCapturePolicy.hold(activity)
            try {
                demand(com.skammessenger.ScreenCapturePolicy.asChosen(activity), VaultError.UNAVAILABLE)
                return NativeAccountEraseScreen(activity, activity.lifecycle, label, erase, subscribeOwner, ownerActive, deletedOnServer, { outcome ->
                    hold.close(); finished(outcome)
                }, deleteOnServer, confirmDelete).also { screen ->
                    val callback = object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = screen.close() }
                    screen.back = callback
                    try { activity.onBackPressedDispatcher.addCallback(activity, callback) } catch (error: Exception) { screen.close(); throw error }
                }
            } catch (error: Exception) { hold.close(); throw error }
        }
        internal fun fixture(context: Context, lifecycle: Lifecycle, label: String, erase: () -> Unit, finished: (Outcome) -> Unit,
                             subscribeOwner: ((() -> Unit) -> Closeable) = { Closeable {} }, ownerActive: () -> Boolean = { true },
                             deletedOnServer: Boolean = false) =
            NativeAccountEraseScreen(context, lifecycle, label, synchronous(erase), subscribeOwner, ownerActive, deletedOnServer, finished)
        internal fun fixtureAsync(context: Context, lifecycle: Lifecycle, label: String, erase: ((Boolean) -> Unit) -> Unit,
                                  finished: (Outcome) -> Unit, subscribeOwner: ((() -> Unit) -> Closeable) = { Closeable {} },
                                  ownerActive: () -> Boolean = { true }, deleteOnServer: (() -> Unit)? = null) =
            NativeAccountEraseScreen(context, lifecycle, label, erase, subscribeOwner, ownerActive, false, finished, deleteOnServer)
        /** A synchronous erase (the slot's eraseOwnedAccount): it erased when it returned, it failed when it threw. */
        private fun synchronous(erase: () -> Unit): ((Boolean) -> Unit) -> Unit = { done -> done(runCatching { erase() }.isSuccess) }
    }
}
