package com.skammessenger.history

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The open account's recovery phrase, given as v1 gives it: after the warning, only for the account's own code — never the
 * phone's PIN, which must not open an account (NativeTextPlugin) — counted in the vault's attempt limit. The core checks the
 * code and reads the key ([backup]: NativeAccountSlot.backupSelectedIdentity(code), the; the code must open exactly
 * this slot, as changeCode's old code must, and another account's code is just a wrong one); this screen is the.
 * The whole screen — the code pad and the words — is a secure window of its own ([NativeSecureWindow]). The words exist only
 * there: never the page, the clipboard, autofill or a saved state; they go, and the typed code with them, when the app
 * leaves the foreground, the account stops being open or the screen closes. The identity copy is closed as soon as the words
 * are made. They are v1's words for the same key (NativeRecoveryWords), so «Восстановить по фразе» brings the account back.
 * The phone's one account without an opening PIN has no
 * code to ask; [device] replaces the code page with the phone's own screen lock (its [Device.confirm]), then reads the key. */
internal class NativeIdentityBackupScreen private constructor(
    context: Context, private val lifecycle: Lifecycle, window: NativeSecureWindow, kind: NativeCodePad.Kind,
    private val backup: (CharArray) -> NativeAccountRecovery, private val wordList: () -> List<String>,
    subscribeOwner: ((() -> Unit) -> Closeable), private val ownerActive: () -> Boolean,
    private var onClosed: (() -> Unit)?,
    private val device: Device? = null,
    /** Offered right after registration - the way out says «Пропустить». A constructor value:
     * the first page is drawn in init (emulator 2026-11-03: set afterwards, the offered intro still said «Отмена»). */
    private val offer: Boolean = false,
    /** The same confirmation (the PIN, the screen lock or the key password) for «Подключить
     * телефон по QR» - the account's 32-byte seed goes to it once (the receiver wipes it) instead of the words being shown. */
    link: ((ByteArray) -> Unit)? = null,
    /** The phrase is expected to be 12 words (its hidden cells before the confirmation). */
    private val twelve: Boolean = false,
    /** The title and the intro of the confirmation when [link] makes the wallet from the words. */
    private val linkText: Pair<Int, Int?>? = null,
) : Closeable {
    private var linkTo = link
    private val linking = link != null
    /** An account without an opening PIN: [confirm] asks the phone's screen lock (done(true) once confirmed, on any thread);
     * [read] copies the key afterwards (a worker thread), as [backup] does for a code. With [password] (the account keeps its
     * password-sealed copy) the key password is asked on a page
     * of this screen instead: its answer runs on the worker and the words follow only a [Password.OPENS]. */
    class Device(val confirm: ((Boolean) -> Unit) -> Unit, val read: () -> NativeAccountRecovery,
                 val password: ((CharArray) -> Password)? = null)
    enum class Password { OPENS, WRONG, WAIT }
    private enum class Page { INTRO, CODE, PASSWORD, WORDS, CHECK, ERROR, CLOSED }
    /** «Слова записаны» was tapped. */
    internal var written: (() -> Unit)? = null
    private fun leave() = str(if (offer) R.string.entry_backup_skip else R.string.entry_cancel)
    private val ui = WalletUi(context)
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(1))
    private val ownerRevoked = AtomicBoolean(false)
    private var ownerSubscription: Closeable? = null
    private var shown: Closeable? = null
    private val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val pad = NativeCodePad(context, ui, kind, str(R.string.entry_backup_show), { if (page == Page.CODE) { message.text = ""; render(Page.CODE) } }) { chars, typed ->
        entered(chars, typed)
    }.also { it.fixedAny(NativeCodePad.knownLengths(context)) }
    private val message = ui.text("").apply { isSaveEnabled = false }
    /** The key password: no suggestions, autofill or saved state; cleared when the screen closes. */
    private val passwordField = android.widget.EditText(context).apply {
        isSaveEnabled = false; isSingleLine = true
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        hint = context.getString(R.string.entry_backup_password_hint)
        ui.styleInput(this)
    }
    /** The window's content. */
    val view = FrameLayout(context).apply {
        isSaveEnabled = false; isSaveFromParentEnabled = false; setBackground(ui.background())
        if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= 30) importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        // No scroll bar, and no scrolling when only the room under the last button is past the screen's end (owner
        // 2026-12-01: the words fitted, yet a white bar stood beside them and the page moved a couple of centimetres).
        addView(object : ScrollView(context) {
            private fun needed() = (getChildAt(0)?.height ?: 0) - (height - paddingTop - paddingBottom) > content.paddingBottom
            override fun onInterceptTouchEvent(e: android.view.MotionEvent) = needed() && super.onInterceptTouchEvent(e)
            override fun onTouchEvent(e: android.view.MotionEvent) = if (needed()) super.onTouchEvent(e) else false
        }.apply {
            isFillViewport = true; isSaveEnabled = false; isVerticalScrollBarEnabled = false
            addView(NativeEntryColumn(context, ui.dp(560), content), ViewGroup.LayoutParams(-1, -2))
        }, FrameLayout.LayoutParams(-1, -1))
    }.also { NativeEntryUi.insetPadding(it, content, ui.dp(20), ui.dp(24), ui.dp(20), ui.dp(24)) }
    /** Offered right after a new account, the phrase is the entry's own page over
     * the water - its words hidden until «Показать слова», then «Я записал», a check of four of them and «Добро пожаловать!». */
    private val look = if (offer) EntryLook(context) else null
    private val stage = look?.let { EntryStage(context, it) }
    private var words: List<String>? = null
    private enum class Offered { PHRASE, CHECK, DONE }
    private var offered = Offered.PHRASE
    private var page = Page.INTRO
    private var checking = false
    private var generation = 0L
    private val observer = LifecycleEventObserver { _, event ->
        // The words and the typed code never stay in the background.
        if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) close()
    }
    init {
        onUi(); demand(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED), VaultError.LOCKED)
        content.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placeContent() }
        render(Page.INTRO)
        try {
            // May run inside an identity monitor: fence at once, clean up on Main.
            ownerSubscription = subscribeOwner { ownerRevoked.set(true); main.post { close() } }
            lifecycle.addObserver(observer)
            shown = window.show(stage ?: view) { close() }
        } catch (error: Exception) { close(); throw error }
    }
    private fun onUi() = demand(Looper.myLooper() == Looper.getMainLooper(), VaultError.UNAVAILABLE)
    private fun owned() = !ownerRevoked.get() && ownerActive()
    private fun visible() = page != Page.CLOSED && owned() && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    /** The screen's texts in the interface language (res/values-xx/entry.xml). */
    private fun str(id: Int): String = content.context.getString(id)
    private fun line(text: String, heading: Boolean = false, secondary: Boolean = false): TextView =
        ui.text(text, if (heading) 24f else 17f, bold = heading, secondary = secondary).also {
            if (heading) NativeEntryUi.heading(it)
            content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(if (heading) 20 else 16) })
        }
    private fun action(text: String, run: () -> Unit) = ui.button(text) { if (visible()) run() }.also {
        it.isSaveEnabled = false; content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(12) })
    }
    /** The code page stands lower - most
     * of the free height above it (the lock screen's pad keeps four fifths there, NativeUnlockPad.screenPage); the other pages
     * stay at the top, and a page taller than the screen is not moved (it scrolls). */
    private fun placeContent() {
        val column = content.parent as? View ?: return
        val free = (column.height - content.height).coerceAtLeast(0)
        content.translationY = if (page == Page.CODE) free * 0.7f else 0f
    }
    private fun render(next: Page, words: List<String>? = null) {
        if (look != null && stage != null) { onUi(); page = next; if (words != null) this.words = words; renderOffered(look, stage); return }
        onUi(); if (words != null) this.words = words // kept for the check, dropped at close
        val moved = page != next && content.childCount > 0; page = next; content.removeAllViews()
        content.post { placeContent() }
        if (moved) com.skammessenger.chats.Motion.contentIn(content) // the next page a short way in, as a settings section
        when (next) {
            Page.INTRO -> {
                line(str(if (linking) linkText?.first ?: R.string.sec_link else R.string.entry_backup_title), true)
                // A page given no intro (the wallet's) has its title only.
                val intro = if (linking) (if (linkText != null) linkText.second else R.string.link_confirm_intro) else R.string.entry_backup_intro
                if (intro != null) line(str(intro))
                if (!linking) line(str(R.string.entry_backup_warning), secondary = true)
                if (device != null) content.addView(message, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) })
                // «Далее» and (offered) «Пропустить».
                action(str(R.string.wa_phrase_next)) {
                    when {
                        device?.password != null -> { message.text = ""; passwordField.text?.clear(); render(Page.PASSWORD) }
                        device != null -> confirmDevice(device)
                        else -> { message.text = ""; pad.reset(); render(Page.CODE) }
                    }
                }
                action(leave(), ::close)
            }
            Page.CODE -> {
                // No «Код этого аккаунта», «Введите ПИН-код» alone.
                line(str(if (pad.kind == NativeCodePad.Kind.PIN) R.string.unlock_pad_title_pin else R.string.unlock_pad_title_pattern), true)
                content.addView(message, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(16) })
                content.addView(pad.view, LinearLayout.LayoutParams(-1, -2))
                pad.setEnabled(!checking)
                action(leave(), ::close)
            }
            Page.PASSWORD -> {
                line(str(R.string.entry_backup_password_title), true)
                line(str(R.string.entry_backup_password_text))
                content.addView(passwordField, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(12) })
                content.addView(message, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(8) })
                action(str(R.string.entry_backup_show), ::submitPassword)
                action(str(R.string.entry_cancel), ::close)
            }
            Page.WORDS -> {
                line(str(R.string.entry_backup_words_title), true)
                // Two columns of «12. accident»; one with a large font, where a number and its word would part.
                val grid = GridLayout(content.context).apply {
                    columnCount = if (content.resources.configuration.fontScale > 1.3f) 1 else 2; isSaveEnabled = false
                }
                requireNotNull(words ?: this.words).forEachIndexed { i, word ->
                    grid.addView(ui.text("${i + 1}. $word").apply {
                        isSaveEnabled = false
                        if (Build.VERSION.SDK_INT >= 34) setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
                    }, GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply {
                        width = 0; setMargins(0, ui.dp(4), ui.dp(8), ui.dp(4))
                    })
                }
                content.addView(grid, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(16) })
                line(str(R.string.entry_backup_words_note), secondary = true)
                // The same check of four
                // words as after a new account, before the phrase counts as written.
                action(str(R.string.entry_backup_done)) { quizRows = null; render(Page.CHECK) }
                // The page had no way out but the check.
                action(str(R.string.chats_back), ::close)
            }
            Page.CHECK -> plainCheck()
            Page.ERROR -> {
                line(str(R.string.entry_backup_title), true)
                line(str(R.string.entry_backup_read_failed))
                action(str(R.string.entry_close), ::close)
            }
            Page.CLOSED -> Unit
        }
    }
    // ---- The offered phrase in the entry's look ----
    private fun column() = LinearLayout(content.context).apply { orientation = LinearLayout.VERTICAL; isSaveEnabled = false }
    private fun LinearLayout.put(v: View, top: Int = 0, bottom: Int = 0, height: Int = -2) =
        addView(v, LinearLayout.LayoutParams(-1, height).apply { topMargin = ui.dp(top); bottomMargin = ui.dp(bottom) })
    private fun renderOffered(l: EntryLook, s: EntryStage) {
        (message.parent as? ViewGroup)?.removeView(message); (pad.view.parent as? ViewGroup)?.removeView(pad.view)
        (passwordField.parent as? ViewGroup)?.removeView(passwordField)
        message.setTextColor(l.danger); message.textSize = 14f; message.gravity = android.view.Gravity.CENTER
        val skip = l.skip(str(R.string.entry2_skip)) { if (visible()) { offered = Offered.DONE; renderOffered(l, s) } }
        when {
            page == Page.CLOSED -> return
            offered == Offered.DONE -> s.show(EntryDoneScreen.page(content.context as androidx.activity.ComponentActivity, l, s, back = false) { close() })
            page == Page.CODE -> s.show(column().apply {
                addView(l.top({ if (visible()) { message.text = ""; render(Page.INTRO) } }, skip), LinearLayout.LayoutParams(-1, l.dp(44)))
                put(l.title(str(if (pad.kind == NativeCodePad.Kind.PIN) R.string.unlock_pad_title_pin else R.string.unlock_pad_title_pattern), 26f, center = true), 18)
                put(message, 12, 12); put(pad.view); pad.setEnabled(!checking); addView(l.grow())
            })
            page == Page.PASSWORD -> s.show(column().apply {
                addView(l.top({ if (visible()) render(Page.INTRO) }, skip), LinearLayout.LayoutParams(-1, l.dp(44)))
                put(l.title(str(R.string.entry_backup_password_title)), 8); put(l.sub(str(R.string.entry_backup_password_text)), 8)
                put(passwordField, 16, 8); put(message, 4, 8); addView(l.grow())
                put(l.primary(str(R.string.entry_backup_show)) { submitPassword() })
            })
            page == Page.ERROR -> s.show(column().apply {
                addView(l.top(null, skip), LinearLayout.LayoutParams(-1, l.dp(44)))
                put(l.title(str(R.string.entry2_phrase_t)), 8); put(l.sub(str(R.string.entry_backup_read_failed)), 10); addView(l.grow())
                put(l.primary(str(R.string.entry_close)) { close() })
            })
            offered == Offered.CHECK -> s.show(check(l, s))
            else -> s.show(phrase(l, s, skip))
        }
    }
    /** The 12 or 24 words, numbered along the rows, two to a row; hidden ([open] false) until the confirmation has read them. */
    private fun phrase(l: EntryLook, s: EntryStage, skip: View): View = column().apply {
        val open = page == Page.WORDS && words != null
        addView(l.top(null, skip), LinearLayout.LayoutParams(-1, l.dp(44)))
        put(l.title(str(R.string.entry2_phrase_t)), 8)
        put(l.sub(str(if ((words?.size ?: if (twelve) 12 else 24) == 12) R.string.entry2_phrase_s else R.string.entry2_phrase_s24)), 8)
        val grid = GridLayout(content.context).apply { columnCount = 2; isSaveEnabled = false }
        for (i in 0 until (words?.size ?: if (twelve) 12 else 24)) {
            val cell = LinearLayout(content.context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
                background = l.box(11f, EntryLook.withAlpha(l.surface, 0.85f), android.graphics.Color.TRANSPARENT, 0f)
                setPadding(l.dp(10), l.dp(8), l.dp(10), l.dp(8))
                addView(l.text("${i + 1}", 12.5f, l.muted).apply { gravity = android.view.Gravity.END }, LinearLayout.LayoutParams(l.dp(17), -2).apply { rightMargin = l.dp(9) })
                val word = words?.getOrNull(i)
                if (open && word != null) addView(l.text(word, 15f, l.ink, l.ui.mediumFont).oneLine().apply {
                    if (Build.VERSION.SDK_INT >= 34) setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES) })
                // Hidden: a bar of a word's length, no letters at all.
                else addView(View(content.context).apply { background = l.box(4f, EntryLook.withAlpha(l.ink, 0.16f), android.graphics.Color.TRANSPARENT, 0f) },
                    LinearLayout.LayoutParams(l.dp(38 + (i * 7) % 26), l.dp(9)))
            }
            grid.addView(cell, GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply {
                width = 0; setMargins(l.dp(3), l.dp(3), l.dp(3), l.dp(3)) })
        }
        addView(ScrollView(content.context).apply { isVerticalScrollBarEnabled = false; addView(grid) }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = l.dp(14) })
        put(message, 8, 4)
        put(l.primary(str(if (open) R.string.entry2_phrase_wrote else R.string.entry2_phrase_show)) {
            if (!visible() || checking) return@primary
            if (open) { offered = Offered.CHECK; quizRows = null; renderOffered(l, s); return@primary }
            val d = device
            when {
                d?.password != null -> { message.text = ""; passwordField.text?.clear(); render(Page.PASSWORD) }
                d != null -> confirmDevice(d)
                else -> { message.text = ""; pad.reset(); render(Page.CODE) }
            }
        })
    }
    /** After «Я записал» words 4, 10, 14 and 20 are asked; beside each number the right word and two wrong
     * ones (one from elsewhere in the phrase - so it is the place that is checked - and one from the list). Only all four
     * right open «Готово»; a wrong one says so at once and can be tried again; the phrase can be looked at again. */
    private var quizRows: List<Pair<Int, List<String>>>? = null
    private val solved = HashSet<Int>()
    private fun check(l: EntryLook, s: EntryStage): View = column().apply {
        val list = words ?: return@apply
        val rows = quizRows ?: places(list).let { ask -> ask.mapIndexed { k, n ->
            val asked = ask.map { list[it - 1] }.toSet()
            val own = list.filter { it !in asked }.shuffled().getOrElse(k) { list[0] }
            val other = runCatching { wordList() }.getOrDefault(emptyList()).filter { it !in list && it.length > 3 }.shuffled().firstOrNull() ?: own
            n to listOf(list[n - 1], own, other).shuffled()
        } }.also { quizRows = it; solved.clear() }
        addView(l.top({ if (visible()) { offered = Offered.PHRASE; render(Page.WORDS) } }), LinearLayout.LayoutParams(-1, l.dp(44)))
        put(l.title(str(R.string.entry2_check_t)), 8)
        put(l.sub(str(R.string.entry2_check_s)), 8)
        val err = l.err()
        val go = l.primary(str(R.string.entry2_check_done)) {
            if (!visible() || solved.size < ASK.size) return@primary
            try { written?.invoke() } catch (_: Exception) { }
            offered = Offered.DONE; renderOffered(l, s)
        }
        l.dim(go, solved.size < ASK.size)
        val box = LinearLayout(content.context).apply { orientation = LinearLayout.VERTICAL }
        for ((n, choices) in rows) {
            val row = LinearLayout(content.context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
                background = l.box(18f, EntryLook.withAlpha(l.surface, 0.84f), l.line, 1f); setPadding(l.dp(2), l.dp(8), l.dp(8), l.dp(8))
            }
            val num = l.text("$n", 17f, if (n in solved) l.mark else l.muted, l.ui.titleFont, true).apply { gravity = android.view.Gravity.CENTER }
            row.addView(num, LinearLayout.LayoutParams(l.dp(42), -2))
            val box = choiceBox(); row.addView(box, LinearLayout.LayoutParams(0, -2, 1f))
            val buttons = ArrayList<android.widget.TextView>()
            for (w in choices) {
                val b = l.text(w, 15f, l.ink, l.ui.mediumFont, true).oneLine().apply {
                    gravity = android.view.Gravity.CENTER; minHeight = l.dp(48); isClickable = true; isFocusable = true
                    background = l.box(12f, l.surface2, android.graphics.Color.TRANSPARENT, 0f)
                }
                buttons.add(b); addChoice(box, b)
            }
            fun paint() {
                val ok = n in solved
                num.setTextColor(if (ok) l.mark else l.muted)
                for (b in buttons) {
                    val right = b.text.toString() == list[n - 1]
                    if (ok && right) { b.background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR, intArrayOf(l.accent, l.accentB)).apply { cornerRadius = l.dp(12f) }
                        b.setTextColor(l.accentInk); b.alpha = 1f }
                    else if (ok) b.alpha = 0.3f
                }
            }
            for (b in buttons) b.setOnClickListener {
                if (!visible() || n in solved) return@setOnClickListener
                if (b.text.toString() == list[n - 1]) { solved.add(n); err.text = ""; paint(); l.dim(go, solved.size < ASK.size) }
                else {
                    b.background = l.box(12f, EntryLook.mix(l.surface2, l.danger, 0.24f), android.graphics.Color.TRANSPARENT, 0f); b.setTextColor(0xFFFFB3AC.toInt())
                    row.animate().translationX(l.dp(6f)).setDuration(60).withEndAction { row.animate().translationX(0f).setDuration(120).start() }.start()
                    err.text = content.context.getString(R.string.entry2_check_wrong, n)
                    b.postDelayed({ if (n !in solved) { b.background = l.box(12f, l.surface2, android.graphics.Color.TRANSPARENT, 0f); b.setTextColor(l.ink) } }, 900)
                }
            }
            paint()
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = l.dp(9) })
        }
        put(box, 20)
        put(err, 4)
        addView(l.grow())
        put(go)
        put(l.link(str(R.string.chats_back)) { if (visible()) { offered = Offered.PHRASE; render(Page.WORDS) } })
    }

    /** The three words of a check row: side by side, or one under another with a large font (UI audit 2026-11-28: at 2x a
     * word did not fit a third of a phone's row; the chips were 46 dp, under the 48 dp a finger needs). */
    private fun choiceBox() = LinearLayout(content.context).apply {
        // From 1.3x (a full run's audit: «purchase» needed 54 px in 30 at 1.3x on a phone).
        orientation = if (content.resources.configuration.fontScale >= 1.3f) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL; isSaveEnabled = false
    }
    private fun addChoice(box: LinearLayout, chip: View) = box.addView(chip, if (box.orientation == LinearLayout.HORIZONTAL)
        LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = ui.dp(7) }
        else LinearLayout.LayoutParams(-1, -2).apply { leftMargin = ui.dp(7); if (box.childCount > 0) topMargin = ui.dp(6) })
    /** The check of four words in the plain look (the phrase opened from «Резервная копия»): words 4, 10, 14 and 20, each
     * among three, as [check]; only all four right count the phrase as written ([written]) and close the screen. */
    private fun plainCheck() {
        val list = words ?: run { render(Page.ERROR); return }
        val rows = quizRows ?: places(list).let { ask -> ask.mapIndexed { k, n ->
            val asked = ask.map { list[it - 1] }.toSet()
            val own = list.filter { it !in asked }.shuffled().getOrElse(k) { list[0] }
            val other = runCatching { wordList() }.getOrDefault(emptyList()).filter { it !in list && it.length > 3 }.shuffled().firstOrNull() ?: own
            n to listOf(list[n - 1], own, other).shuffled()
        } }.also { quizRows = it; solved.clear() }
        line(str(R.string.entry2_check_t), true)
        line(str(R.string.entry2_check_s), secondary = true)
        val err = ui.text("", 15f).apply { setTextColor(ui.danger); isSaveEnabled = false }
        lateinit var done: View
        fun chip(fill: Int) = android.graphics.drawable.GradientDrawable().apply { setColor(fill); cornerRadius = ui.dp(12).toFloat() }
        for ((n, choices) in rows) {
            val row = LinearLayout(content.context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
                background = ui.card(18); setPadding(ui.dp(2), ui.dp(8), ui.dp(8), ui.dp(8))
            }
            val num = ui.text("$n", 17f, bold = true).apply { gravity = android.view.Gravity.CENTER; setTextColor(if (n in solved) ui.accent else ui.muted) }
            row.addView(num, LinearLayout.LayoutParams(ui.dp(42), -2))
            val box = choiceBox(); row.addView(box, LinearLayout.LayoutParams(0, -2, 1f))
            val buttons = ArrayList<TextView>()
            for (w in choices) {
                val b = ui.text(w, 15f, bold = true).apply {
                    gravity = android.view.Gravity.CENTER; minHeight = ui.dp(48); isClickable = true; isFocusable = true; maxLines = 1
                    isSaveEnabled = false; background = chip(ui.surface2)
                    if (Build.VERSION.SDK_INT >= 34) setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
                }
                buttons.add(b); addChoice(box, b)
            }
            fun paint() {
                val ok = n in solved
                num.setTextColor(if (ok) ui.accent else ui.muted)
                for (b in buttons) {
                    val right = b.text.toString() == list[n - 1]
                    if (ok && right) { b.background = chip(ui.accent); b.setTextColor(ui.accentInk); b.alpha = 1f } else if (ok) b.alpha = 0.3f
                }
            }
            for (b in buttons) b.setOnClickListener {
                if (!visible() || n in solved) return@setOnClickListener
                if (b.text.toString() == list[n - 1]) { solved.add(n); err.text = ""; paint(); done.isEnabled = solved.size >= ASK.size; done.alpha = if (done.isEnabled) 1f else 0.45f }
                else {
                    b.background = chip(ui.danger); b.setTextColor(ui.ink)
                    row.animate().translationX(ui.dp(6).toFloat()).setDuration(60).withEndAction { row.animate().translationX(0f).setDuration(120).start() }.start()
                    err.text = content.context.getString(R.string.entry2_check_wrong, n)
                    b.postDelayed({ if (n !in solved) { b.background = chip(ui.surface2); b.setTextColor(ui.ink) } }, 900)
                }
            }
            paint()
            content.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(9) })
        }
        content.addView(err, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(4) })
        done = action(str(R.string.entry2_check_done)) {
            if (solved.size < ASK.size) return@action
            try { written?.invoke() } catch (_: Exception) { }; close()
        }
        done.isEnabled = solved.size >= ASK.size; done.alpha = if (done.isEnabled) 1f else 0.45f
        // «Назад» (to the words) instead of «Показать фразу ещё раз».
        action(str(R.string.chats_back)) { render(Page.WORDS) }
    }

    /** A code from the pad (its array is ours). A pattern of fewer than 4 points is no one's code: refused here, never an attempt. */
    private fun entered(chars: CharArray, kind: NativeCodePad.Kind) {
        onUi()
        if (page != Page.CODE || checking || !visible()) { chars.fill('\u0000'); return }
        if (kind == NativeCodePad.Kind.PATTERN && NativeCodePad.points(chars) < NativeCodePad.MIN_POINTS) {
            chars.fill('\u0000'); pad.wrong(); message.text = str(R.string.entry_pattern_too_short); return
        }
        val attempt = ++generation
        checking = true; pad.setEnabled(false); message.text = str(R.string.entry_backup_checking)
        try {
            worker.execute {
                val result = try {
                    runCatching {
                        demand(owned(), VaultError.LOCKED)
                        revealed(backup(chars))
                    }
                } finally { chars.fill('\u0000') }
                main.post {
                    if (attempt != generation || page != Page.CODE || !visible()) { result.getOrNull()?.wipe(); return@post }
                    checking = false
                    result.fold({ reveal(it) }, { error ->
                        when ((error as? VaultException)?.code) {
                            // A wrong code, or another account's: the same answer, counted by the core.
                            VaultError.LOCKED -> { pad.wrong(); pad.setEnabled(true); message.text = str(R.string.entry_backup_wrong_code) }
                            VaultError.BACKOFF -> { pad.wrong(); pad.setEnabled(true); message.text = str(R.string.entry_backup_wait) }
                            else -> render(Page.ERROR)
                        }
                    })
                }
            }
        } catch (_: Exception) {
            chars.fill('\u0000'); checking = false; pad.setEnabled(true); message.text = str(R.string.entry_backup_check_failed)
        }
    }
    /** The device page: the phone's screen lock, then the key read off Main; the words only while this screen still shows. */
    private fun confirmDevice(d: Device) {
        onUi()
        if (page != Page.INTRO || checking || !visible()) return
        val attempt = ++generation
        checking = true; message.text = ""
        val fail = { text: Int -> main.post { if (attempt == generation && page == Page.INTRO && visible()) { checking = false; message.text = str(text) } } }
        try {
            d.confirm { ok ->
                if (!ok) { fail(R.string.entry_backup_confirm_failed); return@confirm }
                main.post {
                    if (attempt != generation || page != Page.INTRO || !visible()) return@post
                    // «Reading the key…» stayed in red over the shown words and meant nothing to a person.
                    message.text = ""
                    try {
                        worker.execute {
                            val result = runCatching { demand(owned(), VaultError.LOCKED); revealed(d.read()) }
                            main.post {
                                if (attempt != generation || page != Page.INTRO || !visible()) { result.getOrNull()?.wipe(); return@post }
                                checking = false
                                result.fold({ reveal(it) }, { render(Page.ERROR) })
                            }
                        }
                    } catch (_: Exception) { checking = false; message.text = str(R.string.entry_backup_check_failed) }
                }
            }
        } catch (_: Exception) { checking = false; message.text = str(R.string.entry_backup_confirm_failed) }
    }
    /** The PASSWORD page: the typed key password is checked off Main (its KDF); the words follow only when it opens this
     * account's sealed copy. The typed text leaves the field at once; its array is wiped by the worker. */
    private fun submitPassword() {
        onUi()
        val d = device ?: return
        val check = d.password ?: return
        if (page != Page.PASSWORD || checking || !visible()) return
        val editable = passwordField.text ?: return
        if (editable.isEmpty()) { message.text = str(R.string.entry_backup_wrong_password); return }
        val chars = CharArray(editable.length).also { editable.getChars(0, editable.length, it, 0) }
        editable.clear()
        val attempt = ++generation
        checking = true; message.text = str(R.string.entry_backup_checking_password)
        try {
            worker.execute {
                val result = try {
                    runCatching {
                        demand(owned(), VaultError.LOCKED)
                        when (check(chars)) {
                            Password.OPENS -> Password.OPENS to revealed(d.read())
                            Password.WRONG -> Password.WRONG to null
                            Password.WAIT -> Password.WAIT to null
                        }
                    }
                } finally { chars.fill('\u0000') }
                main.post {
                    if (attempt != generation || page != Page.PASSWORD || !visible()) { result.getOrNull()?.second?.wipe(); return@post }
                    checking = false
                    result.fold({ (answer, words) ->
                        when (answer) {
                            Password.OPENS -> words?.let(::reveal) ?: render(Page.ERROR)
                            Password.WRONG -> message.text = str(R.string.entry_backup_wrong_password)
                            Password.WAIT -> message.text = str(R.string.entry_backup_password_wait)
                        }
                    }, { render(Page.ERROR) })
                }
            }
        } catch (_: Exception) { chars.fill('\u0000'); checking = false; message.text = str(R.string.entry_backup_check_failed) }
    }
    /** What [identity] (closed here) gives this screen: its words, or (linking) a copy of its seed. Off Main. */
    private sealed class Revealed { abstract fun wipe()
        class Words(val list: List<String>) : Revealed() { override fun wipe() = Unit }
        class Seed(val bytes: ByteArray) : Revealed() { override fun wipe() = bytes.fill(0) } }
    /** A 12-word account's phrase shows its 12 words (or hands its 16 bytes to the link); an older
     * account's key its 24 words (or its 32-byte seed). */
    private fun revealed(recovery: NativeAccountRecovery): Revealed = recovery.use { r -> when (r) {
        is NativeAccountRecovery.Twelve -> r.phrase.useEntropy { e ->
            if (linking) Revealed.Seed(e.copyOf()) else Revealed.Words(NativeRecoveryWords.encodeTwelve(e, wordList())) }
        is NativeAccountRecovery.TwentyFour -> r.identity.useKeys { _, secret ->
            val seed = secret.copyOfRange(0, 32)
            if (linking) Revealed.Seed(seed) else try { Revealed.Words(NativeRecoveryWords.encode(seed, wordList())) } finally { seed.fill(0) } }
    } }
    /** Main: the words shown, or the seed handed to the link once and the screen closed. */
    private fun reveal(r: Revealed) {
        when (r) {
            is Revealed.Words -> render(Page.WORDS, r.list)
            is Revealed.Seed -> { val to = linkTo; linkTo = null; close(); if (to == null) r.wipe() else to(r.bytes) }
        }
    }
    override fun close() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { close() }; return }
        if (page == Page.CLOSED) return
        generation++; ownerRevoked.set(true)
        val subscription = ownerSubscription; ownerSubscription = null
        val window = shown; shown = null; val done = onClosed; onClosed = null
        listOf<() -> Unit>({ pad.close() }, { message.text = "" }, { passwordField.text?.clear() }, { render(Page.CLOSED) }, { words = null; quizRows = null; solved.clear() }, { window?.close() },
            { lifecycle.removeObserver(observer) }, { subscription?.close() }, { worker.shutdown() }, { done?.invoke() })
            .forEach { try { it() } catch (_: Exception) { } }
    }

    companion object {
        private val ASK = listOf(4, 10, 14, 20)
        /** The four places asked of a 12-word phrase. */
        private val ASK12 = listOf(2, 5, 8, 11)
        private fun places(list: List<String>) = if (list.size == 12) ASK12 else ASK
        /** Opens the screen over [activity] in its own secure window. [kind]: the pad first shown (the kind of the app's lock
         * code, as for the entry); [backup]: the open slot's code-checked backupSelectedIdentity; [subscribeOwner]/[ownerActive]:
         * the same slot's owner (its identity's onRevoked), as the preparation screen takes them. Main thread, in the foreground. */
        fun show(activity: ComponentActivity, kind: NativeCodePad.Kind, backup: (CharArray) -> NativeAccountRecovery,
                 subscribeOwner: ((() -> Unit) -> Closeable), ownerActive: () -> Boolean, device: Device? = null,
                 written: (() -> Unit)? = null, offer: Boolean = false, link: ((ByteArray) -> Unit)? = null,
                 twelve: Boolean = false, linkText: Pair<Int, Int?>? = null,
                 onClosed: () -> Unit): NativeIdentityBackupScreen {
            demand(Looper.myLooper() == Looper.getMainLooper(), VaultError.UNAVAILABLE)
            val app = activity.applicationContext
            return NativeIdentityBackupScreen(activity, activity.lifecycle, NativeSecureWindow.of(activity, secret = true), kind, backup,
                { NativeRecoveryWords.wordList(app) }, subscribeOwner, ownerActive, onClosed, device, offer, link, twelve, linkText).also { it.written = written }
        }
        internal fun fixture(context: Context, lifecycle: Lifecycle, window: NativeSecureWindow, kind: NativeCodePad.Kind,
                             backup: (CharArray) -> NativeAccountRecovery, onClosed: () -> Unit,
                             subscribeOwner: ((() -> Unit) -> Closeable) = { Closeable {} }, ownerActive: () -> Boolean = { true },
                             device: Device? = null) =
            NativeIdentityBackupScreen(context, lifecycle, window, kind, backup, { NativeRecoveryWords.wordList(context) },
                subscribeOwner, ownerActive, onClosed, device)
    }
}
