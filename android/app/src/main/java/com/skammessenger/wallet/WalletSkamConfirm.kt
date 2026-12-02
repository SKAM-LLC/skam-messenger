package com.skammessenger.wallet

import com.skammessenger.R
import android.app.Activity
import android.app.AlertDialog
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.skammessenger.history.NativeCodePad
import javax.crypto.Cipher

/** A SKAM-sealed wallet's confirmation in the wallet's own window - this account's SKAM fingerprint
 * (the wallet's own per-use biometric key, WalletFingerKey) when it is on, else, or on «Ввести ПИН-код», the SKAM code on the
 * app's own native pad (PIN or pattern, as the lock screen: the code never passes a keyboard app). Never the phone's screen
 * lock. UI only: the checks are the main process's (NativeWalletLeaseBroker.unsealRemote); this class hands over the code's
 * characters or the authorized cipher and shows the answer. [pattern]: the pad starts with the pattern (it can switch). */
internal class WalletSkamConfirm(private val activity: Activity, private val pattern: Boolean = false) {
    private val ui = WalletUi(activity)
    private var dialog: android.app.Dialog? = null
    private var cancelLink: TextView? = null
    private var pad: NativeCodePad? = null
    private var error: TextView? = null
    private var prompt: CancellationSignal? = null
    private var busy = false

    /** The SKAM code, under «Введите ПИН-код» alone. [code]
     * gets its characters as the lock screen sends them ("123456", "1-5-9-6"; the caller wipes them); [cancel] on «Отмена» or
     * Back, never while a code is being checked. */
    fun askPin(code: (ByteArray) -> Unit, cancel: () -> Unit) {
        dismiss()
        val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(ui.dp(20), ui.dp(4), ui.dp(20), 0) }
        val fail = ui.text("", 14f).apply { setTextColor(android.graphics.Color.parseColor("#FF8A80")); setPadding(0, 0, 0, ui.dp(8)) }
        var heading: TextView? = null
        val entry = NativeCodePad(activity, ui, if (pattern) NativeCodePad.Kind.PATTERN else NativeCodePad.Kind.PIN, activity.getString(R.string.wk_confirm),
            { kind -> fail.text = ""
                heading?.text = activity.getString(if (kind == NativeCodePad.Kind.PATTERN) R.string.unlock_pad_title_pattern else R.string.unlock_pad_title_pin)
            }, onSubmit@{ chars, kind ->
            try {
                if (busy) return@onSubmit
                if (kind == NativeCodePad.Kind.PATTERN && NativeCodePad.points(chars) < NativeCodePad.MIN_POINTS) {
                    fail.text = activity.getString(R.string.wk_connect_at_least_dots,NativeCodePad.MIN_POINTS); return@onSubmit
                }
                val bytes = ByteArray(chars.size) { chars[it].code.toByte() }
                busy(true); fail.text = ""
                code(bytes)
            } finally { chars.fill('\u0000') }
        })
        fail.gravity = android.view.Gravity.CENTER
        box.addView(fail)
        entry.steady = true
        entry.fixedAny(NativeCodePad.knownLengths(activity))
        box.addView(entry.view)
        // The lock screen's own look (NativeUnlockPad), not a small dialog - one PIN screen everywhere.
        val shown = com.skammessenger.history.NativeUnlockPad.screenWindow(activity, ui)
        val page = com.skammessenger.history.NativeUnlockPad.screenPage(activity, ui,
            activity.getString(if (pattern) R.string.unlock_pad_title_pattern else R.string.unlock_pad_title_pin), box)
        heading = page.findViewWithTag(com.skammessenger.history.NativeUnlockPad.HEADING)
        val link = ui.text(activity.getString(R.string.wk_cancel), 15f, secondary = true).apply {
            gravity = android.view.Gravity.CENTER; setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12)); isClickable = true
            setOnClickListener { if (!busy && dialog === shown) { dismiss(); cancel() } }
        }
        page.addView(link)
        shown.setContentView(page)
        shown.setCanceledOnTouchOutside(false)
        shown.setOnCancelListener { if (dialog === shown) { dismiss(); cancel() } }
        dialog = shown; pad = entry; error = fail; cancelLink = link
        shown.show()
    }

    /** The code was refused ([message]): the pad starts again for another try. */
    fun failed(message: String) {
        busy(false); error?.text = message; pad?.wrong()
    }

    /** While a code is checked nothing can be typed and the dialog cannot be cancelled (independent review 2026-10-18). */
    fun busy(on: Boolean) {
        busy = on
        pad?.setEnabled(!on)
        dialog?.setCancelable(!on)
        cancelLink?.isEnabled = !on; cancelLink?.alpha = if (on) 0.5f else 1f
    }

    /** This account's own wallet fingerprint key ([alias]) for [title]. [authorized] gets the cipher the prompt authorized;
     * [pin] on «Ввести ПИН-код» or when the prompt cannot run (the key is gone or a new fingerprint invalidated it); [cancel]
     * when the person closed it. */
    fun finger(title: String, alias: String, authorized: (Cipher) -> Unit, pin: () -> Unit, cancel: () -> Unit) {
        dismiss()
        val cipher = try { WalletFingerKey.decryptCipher(alias) } catch (_: Exception) { pin(); return }
        val signal = CancellationSignal(); prompt = signal
        var answered = false
        fun once(action: () -> Unit) { if (!answered && prompt === signal) { answered = true; prompt = null; action() } }
        try {
            BiometricPrompt.Builder(activity).setTitle(title).setSubtitle(activity.getString(R.string.wk_this_account_s_skam_2))
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .setNegativeButton(activity.getString(R.string.wk_enter_pin), activity.mainExecutor) { _, _ -> once(pin) }
                .build().authenticate(BiometricPrompt.CryptoObject(cipher), signal, activity.mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            val done = result.cryptoObject?.cipher
                            once { if (done != null) authorized(done) else pin() }
                        }
                        override fun onAuthenticationError(code: Int, message: CharSequence?) {
                            once {
                                if (code == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED || code == BiometricPrompt.BIOMETRIC_ERROR_CANCELED) cancel()
                                else pin()
                            }
                        }
                    })
        } catch (_: Exception) { once(pin) }
    }

    /** Closes whatever is shown (the visit ended, or the confirmation is done). */
    fun dismiss() {
        prompt?.let { prompt = null; try { it.cancel() } catch (_: Exception) {} }
        pad?.close()
        val shown = dialog; dialog = null; pad = null; error = null; cancelLink = null; busy = false
        try { shown?.dismiss() } catch (_: Exception) {}
    }
}
