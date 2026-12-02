package com.skammessenger

import android.app.Service
import android.content.Intent
import android.os.*
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Non-exported, main-process IPC endpoint for the wallet processes: the records the wallet keeps in the account's vault (a
 * gift's record, a pot action's journal rows, a signed transfer before it is sent). */
class GiftAuthorizationService:Service(){
    private val worker=ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,ArrayBlockingQueue<Runnable>(8))
    private val endpoint=Messenger(object:Handler(Looper.getMainLooper()){
        override fun handleMessage(message:Message){
            if((message.what!=3&&message.what!=4&&message.what!=5)||message.sendingUid!=android.os.Process.myUid())return
            val reply=message.replyTo?:return
            fun finish(error:String?=null,row:String?=null){runCatching{reply.send(Message.obtain(null,if(error==null)1 else 2).apply{data=Bundle().apply{if(error!=null)putString("error",error);if(row!=null)putString("row",row)}})}}
            try{
                val owner=message.data.getString("owner")?:error("Нет аккаунта")
                val raw=message.data.getString("request")?:error("Нет запроса")
                require(owner.matches(Regex("[A-Za-z0-9_-]{43}"))&&raw.length<=(if(message.what==4||message.what==5)400_000 else 2048))
                val request=JSONObject(raw)
                if(message.what==5){
                    // v2 transfers: the slot's own outboxes, for the visit's token (a signed transfer is kept before it is sent).
                    worker.execute{
                        try{finish(row=com.skammessenger.wallet.WalletOutboxesV2.keep(owner,request).toString())}
                        catch(e:Exception){finish(e.message?:"Не удалось сохранить операцию. Средства не отправлены")}
                    }
                    return
                }
                if(message.what==4){
                    // v2 pots: a journal row of the opened pot action goes into (or comes from) the account's own POT_JOURNAL.
                    worker.execute{
                        try{finish(row=com.skammessenger.wallet.WalletPotsV2.keep(owner,request)?.toString())}
                        catch(e:Exception){finish(e.message?:"Не удалось сохранить запись кассы")}
                    }
                    return
                }
                // what==3: the record of the gift goes into the account's vault, nothing to the server.
                worker.execute{
                    try{com.skammessenger.wallet.WalletGiftsV2.keep(owner,request);finish()}
                    catch(e:Exception){finish(e.message?:"Не удалось сохранить запись о подарке. Средства не отправлены")}
                }
            }catch(_:Exception){finish("Не удалось проверить запрос подарка")}
        }
    })
    override fun onBind(intent:Intent)=endpoint.binder
    override fun onDestroy(){worker.shutdownNow();super.onDestroy()}
}
