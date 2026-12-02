package com.skammessenger.history

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import com.skammessenger.R
import java.io.Closeable

/** The entry's last screen - «Добро пожаловать!» for a new account, «С возвращением!»
 * for one brought back - and «Открыть чаты». The words touch the water as they come. Main thread. */
internal object EntryDoneScreen {
    /** The page itself (a window of the entry shows it as its last page); [open] for «Открыть чаты». */
    fun page(activity: ComponentActivity, look: EntryLook, stage: EntryStage, back: Boolean, open: () -> Unit): View {
        val title = look.title(activity.getString(if (back) R.string.entry2_done_back else R.string.entry2_done_new), 30f, center = true)
        title.postDelayed({ if (title.isAttachedToWindow) stage.touch(title, 1.9f, 3f) }, 420)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(look.grow())
            addView(title, LinearLayout.LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(look.grow())
            addView(look.primary(activity.getString(R.string.entry2_done_open), open), LinearLayout.LayoutParams(-1, -2))
        }
    }
    /** As a window of its own (an account brought back, over its first chats); [done] once it is left. */
    fun show(activity: ComponentActivity, back: Boolean, done: () -> Unit) {
        if (activity.isFinishing) { done(); return }
        val look = EntryLook(activity); val stage = EntryStage(activity, look)
        var shown: Closeable? = null; var ended = false
        val finish = { if (!ended) { ended = true; runCatching { shown?.close() }; done() } }
        stage.show(page(activity, look, stage, back) { finish() })
        shown = runCatching { NativeSecureWindow.of(activity, 0).show(stage) { finish() } }.getOrNull()
        if (shown == null) finish()
    }
}
