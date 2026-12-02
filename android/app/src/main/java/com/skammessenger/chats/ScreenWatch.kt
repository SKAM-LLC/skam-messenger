package com.skammessenger.chats

import android.os.Handler
import android.os.Looper

/** TECH-AUDIT-2026-11-24 A (owner's pick «События вместо опроса»): the screens' «is the account still open?» checks on one
 * beat - four a second while SKAM is in front (a lock still ends every screen within a quarter second), one a second behind
 * it. Each screen kept a timer of its own before, four wakes a second each, also with SKAM behind. Main thread. */
internal object ScreenWatch {
    private const val FRONT_MS=250L
    private const val BEHIND_MS=1000L
    private val main=Handler(Looper.getMainLooper())
    private val checks=LinkedHashSet<Runnable>()
    private var beating=false
    private val beat=object:Runnable { override fun run() {
        beating=false
        if(checks.isEmpty())return
        for(c in checks.toList())runCatching { c.run() }
        if(checks.isEmpty())return
        beating=true;main.postDelayed(this,if(com.skammessenger.MainActivity.isInForeground())FRONT_MS else BEHIND_MS)
    } }
    /** [check] runs on every beat from the next frame on, until the returned closer runs. */
    fun add(check:Runnable):()->Unit {
        checks.add(check)
        if(!beating) { beating=true;main.post(beat) }
        return { checks.remove(check) }
    }
}
