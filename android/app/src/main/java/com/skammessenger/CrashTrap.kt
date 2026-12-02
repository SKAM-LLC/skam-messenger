package com.skammessenger

import android.content.Context
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/** A real crash of the app (DiagnosticsPlugin's trap, kept when the page went - 2026-11-13): the native part's crash
 * kills the whole process, so its trace is written to the disk in the handler itself and taken at the next start. Only the
 * stack - class and method names - goes into the file: no messages or contact names can be there by its nature. */
object CrashTrap {
    private const val FILE = "last-crash.txt"
    private const val TAG = "SKAM-Diag"

    /** As early as possible (MainActivity). The previous handler runs after it: without it the system shows no «app has
     * stopped» and writes nothing of its own, and the process may hang. */
    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                val text = "падение в потоке " + thread.name + "\n" + sw.toString()
                File(app.filesDir, FILE).writeText(text.take(8000), Charsets.UTF_8)
            } catch (e: Throwable) {
                Log.w(TAG, "не удалось записать след падения: " + e.message)
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** The last crash's trace, forgotten once taken (a report sends it). */
    fun take(context: Context): String? {
        val f = File(context.applicationContext.filesDir, FILE)
        return try {
            if (!f.exists()) null else f.readText(Charsets.UTF_8).also { f.delete() }
        } catch (e: Exception) {
            Log.w(TAG, "не удалось прочитать след падения: " + e.message); null
        }
    }
}
