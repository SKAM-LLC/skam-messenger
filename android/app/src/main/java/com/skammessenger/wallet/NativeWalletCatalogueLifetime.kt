package com.skammessenger.wallet

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** UI admission only, never account/lease authorization. A pause advances an epoch;
 * resume permits a new click, never a previous callback or queued producer. */
internal class NativeWalletCatalogueLifetime(visible:Boolean=false) {
    private val ended=AtomicBoolean(false)
    private val foreground=AtomicBoolean(visible)
    private val epoch=AtomicLong(0)
    fun resume(){if(!ended.get())foreground.set(true)}
    fun pause(){foreground.set(false);epoch.incrementAndGet()}
    fun close(){ended.set(true);foreground.set(false);epoch.incrementAndGet()}
    fun capture()=Ticket(this,epoch.get())
    class Ticket internal constructor(private val owner:NativeWalletCatalogueLifetime,private val epoch:Long) {
        fun current()=!owner.ended.get()&&owner.foreground.get()&&owner.epoch.get()==epoch
    }
}
