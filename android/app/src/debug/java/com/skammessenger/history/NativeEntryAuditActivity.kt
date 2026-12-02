package com.skammessenger.history

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity

/** Debug-only, non-exported host for the entry screens' Back test (limited UI audit, 2026-10-08): a bare secure window with
 * the system Back. No WebView, bridge, plugin, account storage or network of its own; the test mounts a fixture's screens. */
class NativeEntryAuditActivity : ComponentActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}
