package com.skammessenger.history

/**
 * The server took the removed phone off the
 * account's list at once, but the phone itself learned it only from its next request with its device, and acted on it only at
 * the next start - the account stayed open. Now the moment this phone learns that another device removed it (a refused key
 * check, the account's own signed list), [listener] is told once, off Main; the app ends the open account there.
 */
internal object DeviceRevokedSignal {
    @Volatile var listener:(()->Unit)?=null
    fun noticed() { runCatching { listener?.invoke() } }
}
