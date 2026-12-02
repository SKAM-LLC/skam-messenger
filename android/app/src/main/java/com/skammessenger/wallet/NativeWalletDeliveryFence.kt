package com.skammessenger.wallet

import java.util.concurrent.atomic.AtomicInteger

/** Single ordering point for authorization delivery vs cancellation. A delivered
 * result is NOT a persistent unlock: a later close still fences every material
 * loan. No callback/provider work is done while claiming the atomic state. */
internal class NativeWalletDeliveryFence {
    private val state=AtomicInteger(OPEN)
    fun isClosed():Boolean=state.get()==CLOSED
    fun accept():Boolean=state.compareAndSet(OPEN,DELIVERED)
    /** True for the first close, including one after accepted delivery. */
    fun close():Boolean=state.getAndSet(CLOSED)!=CLOSED
    private companion object {
        const val OPEN=0
        const val DELIVERED=1
        const val CLOSED=2
    }
}
