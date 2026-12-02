package com.skammessenger.wallet

import android.os.SystemClock
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import okhttp3.Call

/** Display reads have one deadline across RPC steps, including the Bitcoin worker pool.
 * No context is installed around transaction preparation or broadcasting. */
internal object WalletReadBudget {
    const val DISPLAY_MS=15_000L
    private val current=ThreadLocal<Long?>()
    fun deadline():Long?=current.get()
    fun <T> within(milliseconds:Long,action:()->T):T {
        require(milliseconds>0)
        val end=SystemClock.elapsedRealtime()+milliseconds
        return withDeadline(current.get()?.let{minOf(it,end)}?:end,action)
    }
    fun <T> withDeadline(deadline:Long?,action:()->T):T {
        val previous=current.get();current.set(deadline)
        try{check();return action().also{check()}}finally{if(previous==null)current.remove()else current.set(previous)}
    }
    fun remaining():Long {
        if(Thread.currentThread().isInterrupted)throw InterruptedException("Запрос отменён")
        val end=current.get()?:return Long.MAX_VALUE
        return (end-SystemClock.elapsedRealtime()).also{if(it<=0)throw SocketTimeoutException("Сеть не ответила вовремя. Потяните вниз, чтобы повторить")}
    }
    fun check(){remaining()}
    fun limit(call:Call):Call {
        if(current.get()!=null)call.timeout().timeout(minOf(8_000L,remaining()),TimeUnit.MILLISECONDS)
        return call
    }
    fun pause(milliseconds:Long){
        if(milliseconds<=0){check();return}
        val allowed=minOf(milliseconds,remaining())
        Thread.sleep(allowed);check()
    }
}
