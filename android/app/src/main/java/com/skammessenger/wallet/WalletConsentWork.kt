package com.skammessenger.wallet

/** Commit on a worker, settle only the original view, act only on a resumed UI.
 * A paused/stale completion never replays the action on the next resume. */
internal class WalletConsentWork(private val worker:(()->Unit)->Unit,private val ui:(()->Unit)->Unit){
    fun submit(persist:()->Unit,owned:()->Boolean,ready:()->Boolean,settled:()->Unit,
        accepted:()->Unit,failed:(Exception)->Unit){
        worker{
            val failure=try{persist();null}catch(e:Exception){e}
            ui{
                if(!owned())return@ui
                settled()
                if(!ready())return@ui
                if(failure!=null)failed(failure)
                else try{accepted()}catch(e:Exception){failed(e)}
            }
        }
    }
}
