package com.skammessenger.wallet

/** Native monotonic window only; no UI/JS unlock flag. START/STOP refer to the exact
 * observed Activity. A genuine system prompt can cover its stop, never screen-off/death.
 * Pause is deliberately not an event (permissions and multi-window must not revoke). */
internal class WalletForegroundPolicy(private val now:()->Long) {
    private var ended=false
    private var started=false
    private var observed:Long?=null
    private var promptDeadline:Long?=null
    private var promptUsed=false
    private fun sample():Long? {
        if(ended)return null
        val at=now()
        if(at<0 || observed?.let { at<it }==true || promptDeadline?.let { at>=it }==true) {
            close();return null
        }
        observed=at;return at
    }
    @Synchronized fun eligible():Boolean=sample()!=null && (started || promptDeadline!=null)
    @Synchronized fun visible():Boolean=sample()!=null && started
    @Synchronized fun started():Boolean {
        if(sample()==null)return false
        started=true;return true
    }
    @Synchronized fun stopped():Boolean {
        if(sample()==null)return false
        started=false
        if(promptDeadline==null){close();return false}
        return true
    }
    @Synchronized fun beginPrompt():Boolean {
        val at=sample() ?: return false
        if(!started || promptUsed)return false
        if(at>Long.MAX_VALUE-PROMPT_MS){close();return false}
        promptUsed=true;promptDeadline=at+PROMPT_MS;return true
    }
    @Synchronized fun endPrompt():Boolean {
        if(sample()==null || !started || promptDeadline==null){close();return false}
        promptDeadline=null;return true
    }
    @Synchronized fun close() { ended=true;started=false;promptDeadline=null }
    companion object { const val PROMPT_MS=90_000L }
}
