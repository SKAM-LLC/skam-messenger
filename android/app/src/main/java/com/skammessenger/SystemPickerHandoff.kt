package com.skammessenger

import android.os.Handler
import android.os.Looper
import com.skammessenger.history.HistoryRemoteAdmission
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner

/** With the default auto-lock "Immediately" a system picker used to lock a v2 account and the
 * person's pick was lost. A picker a module opens on a person's tap (avatar and group photo, chat photo, the save dialog) begins
 * the open account's native foreground handoff (HistoryLockPolicy remote marker, as the wallet's) BEFORE the picker starts; this
 * process pulses it while the result is pending and ends it with the result, a refusal or the policy's two-minute cap. No v2
 * account open (v1, locked): the picker opens exactly as before. (The WebView's own file chooser went with the WebView,
 * 2026-11-13.) */
object SystemPickerHandoff {
    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "skam-picker-handoff").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private const val PULSE_MS = 1_000L
    private const val MAX_MS = 120_000L

    /** The handoff a plugin's own system activity holds; end() is idempotent. */
    fun interface Ending { fun end() }
    private val NONE = Ending { }

    /** Main. [start] runs on Main exactly once, after the handoff began (or at once when none
     * is possible: v1, a locked account, the activity not started), and launches the activity; the module calls end() from its
     * activity result or a failed launch. The policy's two-minute cap still ends it. Any thread: a module may call it from the
     * modules' worker, and noteWindowVisible must run on Main (review F1, 2026-10-12), so everything starts with a post to Main.
     * Only a person's tap opens these pickers; the handoff never outlives the result or the cap. */
    @JvmStatic fun begin(text: NativeTextPlugin?, activity: android.app.Activity, start: (Ending) -> Unit) {
        main.post { beginOnMain(text, activity, start) }
    }
    private fun beginOnMain(text: NativeTextPlugin?, activity: android.app.Activity, start: (Ending) -> Unit) {
        if (text == null || !started(activity)) { start(NONE); return }
        try { text.noteWindowVisible(activity) } catch (_: Throwable) { }
        worker.execute {
            val admission = try { text.beginSystemPickerHandoff() } catch (error: Throwable) {
                android.util.Log.w("SkamPicker", "picker handoff unavailable: " + ((error as? com.skammessenger.history.VaultException)?.code ?: error.javaClass.simpleName)); null
            }
            android.util.Log.i("SkamPicker", "plugin picker handoff " + if (admission != null) "begun" else "none")
            main.post {
                when {
                    admission == null -> start(NONE)
                    // Stopped meanwhile (as F2 above): no handoff for a launch from the background.
                    !started(activity) -> { worker.execute { try { admission.close() } catch (_: Throwable) { } }; start(NONE) }
                    else -> start(hold(admission))
                }
            }
        }
    }

    private fun hold(admission: HistoryRemoteAdmission): Ending {
        val done = AtomicBoolean(false)
        val pulses = AtomicReference<ScheduledFuture<*>?>(null)
        val ending = Ending {
            if (done.compareAndSet(false, true)) {
                pulses.get()?.cancel(false)
                worker.execute { try { admission.close() } catch (_: Throwable) { } }
            }
        }
        val born = System.nanoTime()
        pulses.set(worker.scheduleWithFixedDelay({
            val alive = !done.get() && TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - born) < MAX_MS &&
                try { admission.pulse(); true } catch (_: Throwable) { false }
            if (!alive) { try { admission.close() } catch (_: Throwable) { }; throw CancellationException("picker handoff ended") }
        }, PULSE_MS, PULSE_MS, TimeUnit.MILLISECONDS))
        if (done.get()) pulses.get()?.cancel(false)
        return ending
    }

    private fun started(activity: android.app.Activity) = !activity.isFinishing &&
        (activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true
}
