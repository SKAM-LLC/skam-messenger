package com.skammessenger

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.*
import org.json.JSONObject
import com.skammessenger.wallet.WalletAsset
import java.math.BigInteger
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The wallet lives in another process; no account key or session crosses this boundary. */
internal object GiftAuthorization {
    /** v2: nothing about the gift goes to the server. Just before the wallet sends the signed
     * transfer, the main process keeps the record of the gift in the account's vault, as a message to the recipient
     * (WalletGiftsV2.keep); without it nothing is sent. [address] in its canonical form (ethereum in lower case), [hash] the
     * signed transfer's id, [createdAt] chosen once, so a repeated request names the same record. */
    fun keepV2(context:Context,owner:String,peer:String,asset:WalletAsset,address:String,amount:BigInteger,hash:String,createdAt:Long,token:String) {
        check(Looper.myLooper()!=Looper.getMainLooper()) {"Gift records must be kept off the UI thread"}
        require(owner.matches(Regex("[A-Za-z0-9_-]{43}")) && peer.matches(Regex("[A-Za-z0-9_-]{43}")) && owner!=peer && amount.signum()>0)
        val request=JSONObject().put("recipient",peer).put("asset",asset.name).put("address",address)
            .put("amount",amount.toString()).put("hash",hash).put("createdAt",createdAt).put("token",token)
        ask(context,3,owner,request,"Запись о подарке не сохранена. Средства не отправлены","SKAM не подтвердил запись о подарке. Средства не отправлены")
    }
    /** v2 pots: a journal row of the opened pot action, kept in (or read from) the account's own POT_JOURNAL by the main
     * process for that action's token (WalletPotsV2.keep). Returns the row read, or null. Off the UI thread. */
    fun potJournal(context:Context,owner:String,request:JSONObject):JSONObject? {
        check(Looper.myLooper()!=Looper.getMainLooper()) {"Pot journal requests must run off the UI thread"}
        require(owner.matches(Regex("[A-Za-z0-9_-]{43}")))
        return ask(context,4,owner,request,"Запись кассы не сохранена","SKAM не подтвердил запись кассы")?.let { JSONObject(it) }
    }
    /** v2 transfers: a request about the account's own outboxes for this visit's token (WalletOutboxesV2.keep in the main
     * process): keep a signed transfer before it is sent, mark its status, read the history. Off the UI thread. */
    fun walletOutbox(context:Context,owner:String,request:JSONObject):JSONObject? {
        check(Looper.myLooper()!=Looper.getMainLooper()) {"Wallet outbox requests must run off the UI thread"}
        require(owner.matches(Regex("[A-Za-z0-9_-]{43}")))
        return ask(context,5,owner,request,"Операция не сохранена. Средства не отправлены","SKAM не подтвердил сохранение операции. Средства не отправлены")?.let { JSONObject(it) }
    }
    private fun ask(context:Context,what:Int,owner:String,request:JSONObject,refused:String,timeout:String):String? {
        val app=context.applicationContext
        val result=CompletableFuture<String?>()
        val callback=Messenger(object:Handler(Looper.getMainLooper()){
            override fun handleMessage(message:Message){
                if(message.sendingUid!=android.os.Process.myUid())return
                if(message.what==1)result.complete(message.data.getString("row"))
                else result.completeExceptionally(IllegalStateException(message.data.getString("error")?:refused))
            }
        })
        val connection=object:ServiceConnection{
            override fun onServiceConnected(name:ComponentName,binder:IBinder){
                if(result.isDone)return
                try{Messenger(binder).send(Message.obtain(null,what).apply{
                    data=Bundle().apply{putString("owner",owner);putString("request",request.toString())};replyTo=callback
                })}catch(_:Exception){result.completeExceptionally(IllegalStateException("Не удалось связаться с SKAM"))}
            }
            override fun onServiceDisconnected(name:ComponentName){result.completeExceptionally(IllegalStateException("Соединение с SKAM потеряно"))}
            override fun onNullBinding(name:ComponentName){result.completeExceptionally(IllegalStateException("Соединение с SKAM недоступно"))}
            override fun onBindingDied(name:ComponentName){result.completeExceptionally(IllegalStateException("Соединение с SKAM потеряно"))}
        }
        check(app.bindService(Intent(app,GiftAuthorizationService::class.java),connection,Context.BIND_AUTO_CREATE)){"Не удалось связаться с SKAM"}
        try{return result.get(20,TimeUnit.SECONDS)}
        catch(e:java.util.concurrent.ExecutionException){throw IllegalStateException(e.cause?.message?:refused)}
        catch(_:java.util.concurrent.TimeoutException){throw IllegalStateException(timeout)}
        finally{result.cancel(false);app.unbindService(connection)}
    }
}
