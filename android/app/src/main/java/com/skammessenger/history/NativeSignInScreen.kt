package com.skammessenger.history

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Coming back into an account its owner signed out of (NativeSignedOut) asks the SKAM password - the one
 * typed at registration - in a secure window of its own, like the backup string's: the password never reaches the page, it
 * is checked natively against the account's password-sealed copy (a counted vault attempt, the same pauses), and the page
 * learns only whether the person signed in. [done] gets true once the password opened the copy, false when the window
 * closed without it (Отмена, the app leaving the screen, the account no longer open); exactly once. */
internal class NativeSignInScreen private constructor(
    context: Context, private val lifecycle: Lifecycle, window: NativeSecureWindow, label: String?,
    private val check: (CharArray) -> NativeIdentityBackupScreen.Password, private val wait: () -> Long,
    subscribeOwner: ((() -> Unit) -> Closeable),
    private val ownerActive: () -> Boolean, private var onDelete: (() -> Unit)?, private var done: ((Boolean) -> Unit)?,
) : Closeable {
    private val ui = WalletUi(context)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val ownerRevoked = AtomicBoolean(false)
    private var ownerSubscription: Closeable? = null
    private var shown: Closeable? = null
    private var closed = false
    private var checking = false
    private var generation = 0L
    /** Main: the end of the pause after wrong passwords (uptime ms), 0 when none - typing and «Войти» wait for it. */
    private var pausedUntil = 0L
    private var signIn: View? = null
    private val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val message = ui.text("").apply { isSaveEnabled = false }
    private val field = EditText(context).apply {
        isSaveEnabled = false; isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        imeOptions = EditorInfo.IME_ACTION_DONE
        if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        hint = context.getString(R.string.entry_backup_password_hint)
        ui.styleInput(this)
        setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_DONE) { submit(); true } else false }
    }
    val view = FrameLayout(context).apply {
        isSaveEnabled = false; isSaveFromParentEnabled = false; setBackground(ui.background())
        if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= 30) importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        addView(ScrollView(context).apply {
            isFillViewport = true; isSaveEnabled = false
            addView(NativeEntryColumn(context, ui.dp(560), content), ViewGroup.LayoutParams(-1, -2))
        }, FrameLayout.LayoutParams(-1, -1))
    }.also { NativeEntryUi.insetPadding(it, content, ui.dp(20), ui.dp(24), ui.dp(20), ui.dp(24)) }
    private val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) close()
    }
    init {
        onUi(); demand(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED), VaultError.LOCKED)
        line(str(R.string.entry_signin_title), true)
        if (label != null) line(label, secondary = true)
        line(str(R.string.entry_signin_text))
        content.addView(field, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(12) })
        content.addView(message, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) })
        signIn = action(str(R.string.entry_signin_button), ::submit)
        action(str(R.string.entry_cancel), ::close)
        // An account whose password is not known (one made
        // after hiding has none of its own) can be deleted from here - its own delete screen, with its code, takes over.
        if (onDelete != null) action(str(R.string.entry_signin_delete)) { if (!checking) handOver() }
        try {
            ownerSubscription = subscribeOwner { ownerRevoked.set(true); main.post { close() } }
            lifecycle.addObserver(observer)
            shown = window.show(view) { close() }
        } catch (error: Exception) { close(); throw error }
    }
    private fun onUi() = demand(Looper.myLooper() == Looper.getMainLooper(), VaultError.UNAVAILABLE)
    private fun owned() = !ownerRevoked.get() && ownerActive()
    private fun visible() = !closed && owned() && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    private fun str(id: Int): String = content.context.getString(id)
    private fun line(text: String, heading: Boolean = false, secondary: Boolean = false): TextView =
        ui.text(text, if (heading) 24f else 17f, bold = heading, secondary = secondary).also {
            if (heading) NativeEntryUi.heading(it)
            content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(if (heading) 20 else 16) })
        }
    private fun action(text: String, run: () -> Unit) = ui.button(text) { if (visible()) run() }.also {
        it.isSaveEnabled = false; content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(12) })
    }
    /** The typed password leaves the field at once and is checked off Main (its KDF); its array is wiped by the worker. */
    private fun submit() {
        onUi()
        if (checking || !visible() || paused()) return
        val editable = field.text ?: return
        if (editable.isEmpty()) { message.text = str(R.string.entry_backup_wrong_password); return }
        val chars = CharArray(editable.length).also { editable.getChars(0, editable.length, it, 0) }
        editable.clear()
        val attempt = ++generation
        checking = true; message.text = str(R.string.entry_backup_checking_password)
        try {
            worker.execute {
                val result = try { runCatching { demand(owned(), VaultError.LOCKED); check(chars) } } finally { chars.fill('\u0000') }
                // The pause the
                // vault set after this try (the PIN's own: one counter, tripling) is said with its seconds and counted down.
                val waitMs = if (result.getOrNull().let { it == NativeIdentityBackupScreen.Password.WRONG || it == NativeIdentityBackupScreen.Password.WAIT })
                    runCatching { wait() }.getOrDefault(0L) else 0L
                main.post {
                    if (attempt != generation || !visible()) return@post
                    checking = false
                    when (result.getOrNull()) {
                        NativeIdentityBackupScreen.Password.OPENS -> finish(true)
                        NativeIdentityBackupScreen.Password.WRONG -> if (waitMs > 0) pause(waitMs, true) else message.text = str(R.string.entry_backup_wrong_password)
                        NativeIdentityBackupScreen.Password.WAIT -> if (waitMs > 0) pause(waitMs, false) else message.text = str(R.string.entry_backup_password_wait)
                        null -> message.text = str(R.string.entry_backup_check_failed)
                    }
                }
            }
        } catch (_: Exception) { chars.fill('\u0000'); checking = false; message.text = str(R.string.entry_backup_check_failed) }
    }
    private fun paused() = pausedUntil > android.os.SystemClock.elapsedRealtime()
    /** Main: the field and «Войти» rest for [ms]; the message counts the seconds down («Отмена» stays). */
    private fun pause(ms: Long, wrong: Boolean) {
        pausedUntil = android.os.SystemClock.elapsedRealtime() + ms // keeps running while the phone sleeps
        field.isEnabled = false; signIn?.isEnabled = false; signIn?.alpha = 0.5f
        val prefix = if (wrong) str(R.string.entry_backup_wrong_password) + " " else ""
        val pass = generation
        fun tick() {
            if (closed || pass != generation) return
            val left = pausedUntil - android.os.SystemClock.elapsedRealtime()
            if (left <= 0) {
                pausedUntil = 0L; field.isEnabled = true; signIn?.isEnabled = true; signIn?.alpha = 1f
                message.text = str(R.string.entry_signin_again); field.requestFocus(); return
            }
            message.text = prefix + if (left >= 60_000) content.context.getString(R.string.entry_wait_minutes, ((left + 59_999) / 60_000).toInt())
                else content.context.getString(R.string.entry_wait_seconds, ((left + 999) / 1000).toInt())
            main.postDelayed({ tick() }, minOf(1000L, left))
        }
        tick()
    }
    /** The delete screen answers instead of this window: closed without an answer here. */
    private fun handOver() {
        val run = onDelete ?: return
        onDelete = null; done = null
        close()
        try { run() } catch (_: Exception) { }
    }
    private fun finish(signedIn: Boolean) {
        val answer = done; done = null
        close()
        try { answer?.invoke(signedIn) } catch (_: Exception) { }
    }
    override fun close() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { close() }; return }
        if (closed) return
        closed = true; generation++; ownerRevoked.set(true)
        val subscription = ownerSubscription; ownerSubscription = null
        val window = shown; shown = null; val answer = done; done = null
        listOf<() -> Unit>({ field.text?.clear() }, { message.text = "" }, { content.removeAllViews() }, { window?.close() },
            { lifecycle.removeObserver(observer) }, { subscription?.close() }, { worker.shutdown() }, { answer?.invoke(false) })
            .forEach { try { it() } catch (_: Exception) { } }
    }

    companion object {
        /** Opens the window over [activity] (Main, in the foreground). [label]: the account's name and @handle, as its card
         * showed them; [check]: the password against the open account's copy, off Main. */
        fun show(activity: ComponentActivity, label: String?, check: (CharArray) -> NativeIdentityBackupScreen.Password,
                 wait: () -> Long, subscribeOwner: ((() -> Unit) -> Closeable), ownerActive: () -> Boolean,
                 onDelete: (() -> Unit)?, done: (Boolean) -> Unit): NativeSignInScreen {
            demand(Looper.myLooper() == Looper.getMainLooper(), VaultError.UNAVAILABLE)
            return NativeSignInScreen(activity, activity.lifecycle, NativeSecureWindow.of(activity), label, check, wait,
                subscribeOwner, ownerActive, onDelete, done)
        }
    }
}
