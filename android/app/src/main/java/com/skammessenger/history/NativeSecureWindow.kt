package com.skammessenger.history

import android.app.Dialog
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable

/** A window of its own for a native entry screen (the welcome, the account's code, the recovery phrase). A [of] secret
 * window (a recovery phrase shown or typed, a backup string) is always FLAG_SECURE; any other follows the user's screenshot
 * choice (ScreenCapturePolicy). Back in the window calls [show]'s back. Main
 * thread only. */
internal fun interface NativeSecureWindow {
    fun show(content: View, back: () -> Unit): Closeable

    companion object {
        /** [animations]: the window's way in and out; 0 for none. With the
         * phone's animations off Android shows and hides it at once. */
        fun of(activity: ComponentActivity, animations: Int = R.style.SkamScreenWindow, secret: Boolean = false): NativeSecureWindow = NativeSecureWindow { content, back ->
            val dialog = Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar)
            val window = requireNotNull(dialog.window)
            // Before the window exists, never after.
            if (secret || !com.skammessenger.ScreenCapturePolicy.allowed(activity)) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            window.setBackgroundDrawable(ColorDrawable(WalletUi(activity).ground))
            dialog.setContentView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            dialog.setCancelable(true); dialog.setCanceledOnTouchOutside(false)
            dialog.setOnCancelListener { back() }
            if (animations != 0) window.setWindowAnimations(animations)
            dialog.show()
            Closeable { dialog.setOnCancelListener(null); if (dialog.isShowing) dialog.dismiss() }
        }

        /** The screen
         * stands in the window's right pane beside the chat list (chats/TwoPane), as a chat does - no window of its own, the
         * list stays in use. Back closes it; a change of the window's width (folding) lays it out again. */
        fun pane(activity: ComponentActivity): NativeSecureWindow = NativeSecureWindow { content, back ->
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val ui = WalletUi(activity)
            val box = android.widget.FrameLayout(activity).apply { isClickable = true; isSaveEnabled = false; background = ui.background()
                translationZ = com.skammessenger.chats.Motion.OVER_TABS
                addView(content, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
            fun place() { val left = com.skammessenger.chats.TwoPane.listWidth(activity, root.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels)
                box.layoutParams = android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { leftMargin = left } }
            root.addView(box); place()
            val watch = View.OnLayoutChangeListener { _, l, _, r, _, ol, _, orr, _ -> if (r - l != orr - ol) root.post { if (box.parent != null) place() } }
            root.addOnLayoutChangeListener(watch)
            val stopInsets = com.skammessenger.chats.ChatInsets.keep(box, content, bottom = true)
            val backCall = object : androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed() = back() }
            activity.onBackPressedDispatcher.addCallback(activity, backCall)
            com.skammessenger.chats.Motion.paneIn(box)
            Closeable { backCall.remove(); root.removeOnLayoutChangeListener(watch); runCatching { stopInsets() }; root.removeView(box) }
        }
        /** The window for a screen opened from the chat list: its pane beside the list on a wide window, else a window of its own. */
        fun forList(activity: ComponentActivity): NativeSecureWindow =
            if (com.skammessenger.chats.TwoPane.listWidth(activity) > 0) pane(activity) else of(activity)
    }
}
