package com.skammessenger.history

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.skammessenger.R
import java.io.Closeable
import java.util.concurrent.Executors

/** Review P2-3: the same phone's way back into its account without a PIN when the device key no longer
 * opens it - the 24 words typed into a secure window of their own ([NativeSecureWindow]), never the page, the clipboard
 * suggestions, autofill or a saved state. The words are checked here (NativeRecoveryWords.decode: count, list, checksum);
 * only a whole phrase's seed leaves, once, through [done] on Main (null: closed without one). The typed text is cleared when
 * the screen closes, which it does when SKAM leaves the foreground. Whether the phrase is this phone's account is the
 * vault's answer to the code it derives (an ordinary counted attempt), not this screen's.
 * Redrawn 2026-11-10 to the entry: a numbered cell a word over the water, the words that begin as typed offered
 * above the button (the keyboard's own suggestions are off for a phrase), a cell whose word is not in the list marked as soon
 * as it is left, and the count typed so far. */
internal class NativeRecoveryPhraseEntryScreen private constructor(
    context: Context, private val lifecycle: Lifecycle, window: NativeSecureWindow,
    private val wordList: () -> List<String>, private var done: ((ByteArray?) -> Unit)?,
) : Closeable {
    private val look = EntryLook(context)
    private val ui = look.ui
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var shown: Closeable? = null
    private var closed = false
    private var checking = false
    private val known: Set<String> by lazy { runCatching { wordList().toHashSet() }.getOrDefault(hashSetOf()) }
    private val message = look.err().apply { isSaveEnabled = false }
    private val go = look.primary(context.getString(R.string.entry2_words_go)) { submit() }
    private val sugg = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private var at = -1
    /** One numbered field a
     * word, in the order the phrase is shown (two columns, «1» «2» on a row). A space or «Далее» moves on; text holding several
     * words (a pasted phrase, numbered or not) fills the fields from this one - all 24 from the first when it holds 24. */
    private val frames = ArrayList<LinearLayout>()
    /** A phrase of 12 words (a newer account) or 24 (an older one) - the cells shown and the count asked. */
    private var size = 12
    private val sizes = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private fun resize(to: Int) {
        if (size == to || closed) return
        size = to
        frames.forEachIndexed { i, row -> row.visibility = if (i < size) View.VISIBLE else View.GONE }
        if (at >= size) focus(size - 1)
        paintSizes(); status()
    }
    private fun paintSizes() {
        sizes.removeAllViews()
        for ((n, label) in listOf(12 to R.string.entry2_words_12, 24 to R.string.entry2_words_24)) {
            val on = n == size
            sizes.addView(look.text(look.context.getString(label), 14.5f, if (on) look.ink else look.muted, ui.mediumFont).apply {
                gravity = Gravity.CENTER; minHeight = look.dp(36); setPadding(look.dp(14), 0, look.dp(14), 0); isClickable = true
                background = look.box(18f, if (on) look.surface2 else Color.TRANSPARENT, if (on) look.accent else look.line, 1f)
                setOnClickListener { resize(n) }
            }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = look.dp(8) })
        }
    }
    private val cells: List<EditText> = List(WORDS) { i -> EditText(context).apply {
        isSaveEnabled = false; isSingleLine = true; maxLines = 1; background = null; setPadding(0, 0, 0, 0)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        imeOptions = (if (i == WORDS - 1) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT) or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        if (Build.VERSION.SDK_INT >= 26) {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        if (Build.VERSION.SDK_INT >= 34) setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
        contentDescription = (i + 1).toString()
        setTextColor(look.ink); textSize = 15.5f; typeface = ui.mediumFont
        setOnEditorActionListener { _, action, _ ->
            when (action) {
                EditorInfo.IME_ACTION_DONE -> { submit(); true }
                EditorInfo.IME_ACTION_NEXT -> { focus(i + 1); true }
                else -> false
            }
        }
        // An empty cell's backspace goes back to the one before.
        setOnKeyListener { _, code, event -> if (code == KeyEvent.KEYCODE_DEL && event.action == KeyEvent.ACTION_DOWN && text.isEmpty() && i > 0) { focus(i - 1); true } else false }
        setOnFocusChangeListener { _, has -> if (has) { at = i; suggest(i) } else { mark(i); if (at == i) { at = -1; suggest(-1) } }; paint(i, has) }
    } }
    private var spreading = false
    private fun focus(i: Int) { val c = cells[i.coerceIn(0, WORDS - 1)]; c.requestFocus(); c.setSelection(c.text.length) }
    private fun bad(i: Int) = cells[i].text.isNotEmpty() && cells[i].text.toString() !in known
    private val marked = BooleanArray(WORDS)
    private fun mark(i: Int) { marked[i] = bad(i); paint(i, cells[i].hasFocus()) }
    private fun paint(i: Int, focused: Boolean) {
        frames.getOrNull(i)?.background = look.box(12f, stroke = when { marked[i] && !focused -> look.danger; focused -> look.accent; else -> look.line })
    }
    /** Several words typed or pasted into [at]: they go to the fields from [at] on (from the first when they are a whole
     * phrase); a single word with a space after it stays and the next field takes the cursor. */
    private fun spread(at: Int, text: Editable) {
        if (spreading || closed) return
        val raw = text.toString()
        if (raw.none { !it.isLetter() }) {
            // A word being typed: in small letters.
            if (raw.any { it.isUpperCase() }) { spreading = true; try { text.replace(0, text.length, raw.lowercase()) } finally { spreading = false } }
            return
        }
        val words = NativeRecoveryWords.words(raw)
        // A whole phrase pasted: its own length (24 words make the window one of 24).
        if (words.size >= 24) resize(24) else if (words.size == 12 && at == 0) resize(12)
        val from = if (words.size >= size) 0 else at
        spreading = true
        try {
            if (words.isEmpty()) { text.clear(); return }
            if (words.size == 1) { text.replace(0, text.length, words[0]); mark(at); if (at < size - 1) focus(at + 1); return }
            for ((k, word) in words.take(size - from).withIndex()) { cells[from + k].setText(word); mark(from + k) }
            focus((from + words.size).coerceAtMost(size - 1))
        } finally { spreading = false }
    }
    /** The words of the list that begin as the cell's text does, four at most, above the button. */
    private fun suggest(i: Int) {
        sugg.removeAllViews()
        val v = if (i < 0) "" else cells[i].text.toString()
        if (v.isEmpty()) return
        val list = runCatching { wordList() }.getOrDefault(emptyList()).asSequence().filter { it.startsWith(v) }.take(4).toList()
        if (list.size == 1 && list[0] == v) return
        for (w in list) sugg.addView(look.text(SpannableStringBuilder(w).apply {
            setSpan(ForegroundColorSpan(look.ink), 0, v.length.coerceAtMost(w.length), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }, 15f, look.muted, ui.mediumFont).apply {
            gravity = Gravity.CENTER; minHeight = look.dp(38); setPadding(look.dp(13), 0, look.dp(13), 0); isClickable = true; isFocusable = false
            background = look.box(11f, look.surface2, Color.TRANSPARENT, 0f)
            setOnClickListener { if (closed || at < 0) return@setOnClickListener
                val c = at; spreading = true; try { cells[c].setText(w) } finally { spreading = false }; mark(c); status()
                if (c < size - 1) focus(c + 1) else { cells[c].setSelection(w.length); suggest(c) } }
        }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = look.dp(7) })
    }
    private fun status() {
        val n = cells.take(size).count { it.text.isNotEmpty() }
        message.setTextColor(look.muted)
        message.text = if (n in 1 until size) look.context.getString(R.string.entry2_words_count, n, size) else ""
        look.dim(go, n < size)
        // The last shown cell finishes the phrase.
        cells.forEachIndexed { i, c -> c.imeOptions = (if (i == size - 1) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT) or
            (c.imeOptions and (EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)) }
    }
    private val table = GridLayout(context).apply {
        columnCount = if (context.resources.configuration.fontScale > 1.3f) 1 else 2; isSaveEnabled = false
        cells.forEachIndexed { i, cell ->
            cell.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(t: Editable) { if (marked[i]) { marked[i] = false; paint(i, cell.hasFocus()) }; spread(i, t); if (!closed) { suggest(at); status() } }
            })
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isSaveEnabled = false; minimumHeight = look.dp(42)
                setPadding(look.dp(8), 0, look.dp(10), 0); isClickable = true; setOnClickListener { focus(i) }
                addView(look.text("${i + 1}", 12.5f, look.muted).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(look.dp(17), -2).apply { rightMargin = look.dp(7) })
                addView(cell, LinearLayout.LayoutParams(0, -2, 1f))
            }
            frames.add(row); paint(i, false); if (i >= size) row.visibility = View.GONE
            addView(row, GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply {
                width = 0; height = look.dp(42); setMargins(look.dp(3), look.dp(3), look.dp(3), look.dp(3))
            })
        }
    }
    private val stage = EntryStage(context, look)
    /** The window's content. */
    val view: View get() = stage
    private val observer = LifecycleEventObserver { _, event ->
        // The typed words never stay in the background.
        if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) close()
    }
    init {
        onUi(); demand(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED), VaultError.LOCKED)
        render()
        try {
            lifecycle.addObserver(observer)
            shown = window.show(stage) { close() }
        } catch (error: Exception) { close(); throw error }
    }
    private fun onUi() = demand(Looper.myLooper() == Looper.getMainLooper(), VaultError.UNAVAILABLE)
    private fun str(id: Int): String = look.context.getString(id)
    private fun render() {
        stage.show(LinearLayout(look.context).apply {
            orientation = LinearLayout.VERTICAL
            addView(look.top({ close() }), LinearLayout.LayoutParams(-1, look.dp(44)))
            addView(look.title(str(R.string.entry2_phrase_t)), LinearLayout.LayoutParams(-1, -2).apply { topMargin = look.dp(8) })
            // No explanation over the fields - the title and the 12/24 switch say it.
            paintSizes()
            addView(sizes, LinearLayout.LayoutParams(-2, -2).apply { topMargin = look.dp(12) })
            addView(ScrollView(look.context).apply { isVerticalScrollBarEnabled = false; isSaveEnabled = false; addView(table) },
                LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = look.dp(14) })
            addView(HorizontalScrollView(look.context).apply { isHorizontalScrollBarEnabled = false; addView(sugg) },
                LinearLayout.LayoutParams(-1, look.dp(38)).apply { topMargin = look.dp(6) })
            addView(message, LinearLayout.LayoutParams(-1, -2).apply { topMargin = look.dp(8); bottomMargin = look.dp(6) })
            addView(go, LinearLayout.LayoutParams(-1, -2))
        })
        status()
    }
    private fun fail(text: String, cell: Int? = null) {
        message.setTextColor(look.danger); message.text = text
        go.animate().translationX(look.dp(6f)).setDuration(60).withEndAction { go.animate().translationX(0f).setDuration(120).start() }.start()
        if (cell != null) focus(cell)
    }
    /** Checks the words off Main; a whole phrase's seed goes to [done] and the screen closes. */
    private fun submit() {
        onUi()
        if (checking || closed) return
        val typed = cells.take(size).flatMap { NativeRecoveryWords.words(it.text) }
        checking = true
        try {
            worker.execute {
                val result = runCatching { NativeRecoveryWords.decode(typed, wordList()) }
                main.post {
                    checking = false
                    val decoded = result.getOrNull()
                    if (closed) { (decoded as? NativeRecoveryWords.Decoded.Seed)?.seed?.fill(0); (decoded as? NativeRecoveryWords.Decoded.Twelve)?.entropy?.fill(0); return@post }
                    when (decoded) {
                        is NativeRecoveryWords.Decoded.Seed -> finish(decoded.seed)
                        // 12 words - the account's key from them (one way), their entropy kept for its vault.
                        is NativeRecoveryWords.Decoded.Twelve -> {
                            val seed = try { NativeTwelve.prepare(decoded.entropy) } catch (_: Exception) { null } finally { decoded.entropy.fill(0) }
                            if (seed == null) fail(str(R.string.entry_backup_read_failed)) else finish(seed)
                        }
                        is NativeRecoveryWords.Decoded.Count -> fail(look.context.getString(R.string.entry2_words_need, size, decoded.words))
                        is NativeRecoveryWords.Decoded.Word -> fail(look.context.getString(R.string.entry2_words_unknown, decoded.position), decoded.position - 1)
                        NativeRecoveryWords.Decoded.Checksum -> fail(str(if (size == 12) R.string.entry2_words_checksum12 else R.string.entry2_words_checksum))
                        null -> fail(str(R.string.entry_backup_read_failed))
                    }
                }
            }
        } catch (_: Exception) { checking = false; fail(str(R.string.entry_backup_read_failed)) }
    }
    /** The seed is [done]'s from here; the screen closes without calling it again. */
    private fun finish(seed: ByteArray) {
        val receiver = done; done = null
        close()
        if (receiver == null) { seed.fill(0); return }
        receiver(seed)
    }
    override fun close() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { close() }; return }
        if (closed) return
        closed = true
        val window = shown; shown = null; val receiver = done; done = null
        listOf<() -> Unit>({ spreading = true; cells.forEach { it.text?.clear() } }, { message.text = "" }, { sugg.removeAllViews() }, { window?.close() },
            { lifecycle.removeObserver(observer) }, { worker.shutdown() }, { receiver?.invoke(null) })
            .forEach { try { it() } catch (_: Exception) { } }
    }

    companion object {
        private const val WORDS = 24
        /** Opens the screen over [activity] in its own secure window; [done] gets the seed (the receiver wipes it) or null,
         * exactly once, on Main. Main thread, in the foreground. */
        fun show(activity: ComponentActivity, done: (ByteArray?) -> Unit): NativeRecoveryPhraseEntryScreen {
            demand(Looper.myLooper() == Looper.getMainLooper(), VaultError.UNAVAILABLE)
            val app = activity.applicationContext
            return NativeRecoveryPhraseEntryScreen(activity, activity.lifecycle, NativeSecureWindow.of(activity, secret = true),
                { NativeRecoveryWords.wordList(app) }, done)
        }
    }
}
