package com.skammessenger.history

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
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

/** 
 * the V2 backup string in a secure window of its own. The SKAM password is typed here, checked natively ([open], a counted
 * vault attempt) and the string - the account's password-sealed copy as SKAM-BACKUP-1 - is shown and copied here; the page
 * only asks for the window and never holds the password together with the sealed key. The field, the string and the copy
 * button go when the screen closes, which it does when SKAM leaves the foreground or the account stops being open. */
internal class NativeBackupStringScreen private constructor(
    context: Context, private val lifecycle: Lifecycle, window: NativeSecureWindow,
    private val open: (CharArray) -> Answer, subscribeOwner: ((() -> Unit) -> Closeable), private val ownerActive: () -> Boolean,
    private var onClosed: (() -> Unit)?,
) : Closeable {
    /** [open]'s answer: the string, a wrong password (counted), a pause (not tried) or no copy kept for this account. */
    sealed class Answer {
        class Shown(val text: String) : Answer()
        object Wrong : Answer()
        object Wait : Answer()
        object None : Answer()
    }
    private enum class Page { PASSWORD, STRING, ERROR, CLOSED }
    private val ui = WalletUi(context)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val ownerRevoked = AtomicBoolean(false)
    private var ownerSubscription: Closeable? = null
    private var shown: Closeable? = null
    private var page = Page.PASSWORD
    private var checking = false
    private var generation = 0L
    private val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val message = ui.text("").apply { isSaveEnabled = false }
    private val field = EditText(context).apply {
        isSaveEnabled = false; isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        hint = context.getString(R.string.entry_backup_password_hint)
        ui.styleInput(this)
    }
    /** The window's content. */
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
        render(Page.PASSWORD)
        try {
            ownerSubscription = subscribeOwner { ownerRevoked.set(true); main.post { close() } }
            lifecycle.addObserver(observer)
            shown = window.show(view) { close() }
        } catch (error: Exception) { close(); throw error }
    }
    private fun onUi() = demand(Looper.myLooper() == Looper.getMainLooper(), VaultError.UNAVAILABLE)
    private fun owned() = !ownerRevoked.get() && ownerActive()
    private fun visible() = page != Page.CLOSED && owned() && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    private fun str(id: Int): String = content.context.getString(id)
    private fun line(text: String, heading: Boolean = false, secondary: Boolean = false): TextView =
        ui.text(text, if (heading) 24f else 17f, bold = heading, secondary = secondary).also {
            if (heading) NativeEntryUi.heading(it)
            content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(if (heading) 20 else 16) })
        }
    private fun action(text: String, run: () -> Unit) = ui.button(text) { if (visible()) run() }.also {
        it.isSaveEnabled = false; content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(12) })
    }
    private fun render(next: Page, text: String? = null) {
        onUi(); val moved = page != next && content.childCount > 0; page = next; content.removeAllViews()
        if (moved) com.skammessenger.chats.Motion.contentIn(content) // the next page a short way in, as a settings section
        when (next) {
            Page.PASSWORD -> {
                line(str(R.string.entry_backup_string_title), true)
                line(str(R.string.entry_backup_string_intro))
                content.addView(field, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(12) })
                content.addView(message, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) })
                action(str(R.string.entry_backup_string_show), ::submit)
                action(str(R.string.entry_cancel), ::close)
            }
            Page.STRING -> {
                line(str(R.string.entry_backup_string_result_title), true)
                line(str(R.string.entry_backup_string_note))
                content.addView(ui.text(requireNotNull(text), 15f).apply {
                    isSaveEnabled = false; setTextIsSelectable(true)
                    if (Build.VERSION.SDK_INT >= 34) setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
                }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(16) })
                line(str(R.string.entry_backup_string_pair), secondary = true)
                content.addView(message, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) })
                action(str(R.string.entry_backup_string_copy)) { copy(text) }
                action(str(R.string.entry_close), ::close)
            }
            Page.ERROR -> {
                line(str(R.string.entry_backup_string_title), true)
                line(str(R.string.entry_backup_read_failed))
                action(str(R.string.entry_close), ::close)
            }
            Page.CLOSED -> Unit
        }
    }
    /** The typed password leaves the field at once and is checked off Main; its array is wiped by the worker. */
    private fun submit() {
        onUi()
        if (page != Page.PASSWORD || checking || !visible()) return
        val editable = field.text ?: return
        if (editable.isEmpty()) { message.text = str(R.string.entry_backup_wrong_password); return }
        val chars = CharArray(editable.length).also { editable.getChars(0, editable.length, it, 0) }
        editable.clear()
        val attempt = ++generation
        checking = true; message.text = str(R.string.entry_backup_checking_password)
        try {
            worker.execute {
                val result = try { runCatching { demand(owned(), VaultError.LOCKED); open(chars) } } finally { chars.fill('\u0000') }
                main.post {
                    if (attempt != generation || page != Page.PASSWORD || !visible()) return@post
                    checking = false
                    when (val answer = result.getOrNull()) {
                        is Answer.Shown -> { message.text = ""; render(Page.STRING, answer.text) }
                        Answer.Wrong -> message.text = str(R.string.entry_backup_wrong_password)
                        Answer.Wait -> message.text = str(R.string.entry_backup_password_wait)
                        Answer.None -> message.text = str(R.string.entry_backup_string_none)
                        null -> render(Page.ERROR)
                    }
                }
            }
        } catch (_: Exception) { chars.fill('\u0000'); checking = false; message.text = str(R.string.entry_backup_check_failed) }
    }
    /** The string to the clipboard, marked sensitive (Android 13+ hides its preview). It is encrypted by the password. */
    private fun copy(text: String) {
        try {
            val clip = ClipData.newPlainText("SKAM", text)
            if (Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
            content.context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
            message.text = str(R.string.entry_backup_string_copied)
        } catch (_: Exception) { message.text = str(R.string.entry_backup_check_failed) }
    }
    override fun close() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { close() }; return }
        if (page == Page.CLOSED) return
        generation++; ownerRevoked.set(true)
        val subscription = ownerSubscription; ownerSubscription = null
        val window = shown; shown = null; val done = onClosed; onClosed = null
        listOf<() -> Unit>({ field.text?.clear() }, { message.text = "" }, { render(Page.CLOSED) }, { window?.close() },
            { lifecycle.removeObserver(observer) }, { subscription?.close() }, { worker.shutdown() }, { done?.invoke() })
            .forEach { try { it() } catch (_: Exception) { } }
    }

    companion object {
        /** Opens the screen over [activity] in its own secure window. [open] checks the password and formats the string off
         * Main; [subscribeOwner]/[ownerActive]: the open account's revocation and currency, as the phrase screen takes them. */
        fun show(activity: ComponentActivity, open: (CharArray) -> Answer, subscribeOwner: ((() -> Unit) -> Closeable),
                 ownerActive: () -> Boolean, onClosed: () -> Unit): NativeBackupStringScreen {
            demand(Looper.myLooper() == Looper.getMainLooper(), VaultError.UNAVAILABLE)
            return NativeBackupStringScreen(activity, activity.lifecycle, NativeSecureWindow.of(activity, secret = true), open, subscribeOwner,
                ownerActive, onClosed)
        }
    }
}
