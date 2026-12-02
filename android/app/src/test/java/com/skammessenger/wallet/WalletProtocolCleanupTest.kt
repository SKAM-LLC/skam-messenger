package com.skammessenger.wallet

import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Actual token cleanup over finite private metadata holders. No native grant, SDK, signing or device admission. */
class WalletProtocolCleanupTest {
    @Suppress("UNCHECKED_CAST")
    private fun state(type:Class<*>):AtomicReference<Any?> =
        type.getDeclaredField("armed").apply {isAccessible=true}.get(null) as AtomicReference<Any?>
    private fun operation(type:Class<*>,token:String):Any {
        val holder=type.declaredClasses.single {it.simpleName=="Armed"}
        val ctor=holder.declaredConstructors.single().apply {isAccessible=true}
        val guard:()->Unit={throw AssertionError("Cleanup must never invoke a wallet operation")}
        return if(type==WalletGiftsV2::class.java) {
            val record:(com.skammessenger.ratchet.DmChatBody.Gift,String,Long)->Unit={_,_,_->throw AssertionError("No gift write")}
            ctor.newInstance("owner","peer",token,guard,record)
        }else {
            val journal:()->PotJournal={throw AssertionError("No pot journal")}
            ctor.newInstance("owner",token,guard,guard,journal)
        }
    }
    @After fun cleanup(){WalletGiftsV2.disarm();WalletPotsV2.disarm()}
    @Test fun giftExactTokenCanReleaseItsOwnOperation(){
        val state=state(WalletGiftsV2::class.java);state.set(operation(WalletGiftsV2::class.java,"old"))
        WalletGiftsV2.disarm("old");assertNull(state.get())
    }
    @Test fun giftOldRollbackCannotDeleteSuccessor(){
        val state=state(WalletGiftsV2::class.java);state.set(operation(WalletGiftsV2::class.java,"old"))
        val successor=operation(WalletGiftsV2::class.java,"new");state.set(successor)
        WalletGiftsV2.disarm("old");assertSame(successor,state.get())
    }
    @Test fun giftMissingTokenGivesNoGlobalCleanupAuthority(){
        val state=state(WalletGiftsV2::class.java);val successor=operation(WalletGiftsV2::class.java,"new");state.set(successor)
        WalletGiftsV2.disarm(null);assertSame(successor,state.get())
    }
    @Test fun potExactTokenCanReleaseItsOwnOperation(){
        val state=state(WalletPotsV2::class.java);state.set(operation(WalletPotsV2::class.java,"old"))
        WalletPotsV2.disarm("old");assertNull(state.get())
    }
    @Test fun potOldRollbackCannotDeleteSuccessor(){
        val state=state(WalletPotsV2::class.java);state.set(operation(WalletPotsV2::class.java,"old"))
        val successor=operation(WalletPotsV2::class.java,"new");state.set(successor)
        WalletPotsV2.disarm("old");assertSame(successor,state.get())
    }
    @Test fun potMissingTokenGivesNoGlobalCleanupAuthority(){
        val state=state(WalletPotsV2::class.java);val successor=operation(WalletPotsV2::class.java,"new");state.set(successor)
        WalletPotsV2.disarm(null);assertSame(successor,state.get())
    }
}
