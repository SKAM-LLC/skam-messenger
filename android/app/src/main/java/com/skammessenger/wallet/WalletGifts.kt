package com.skammessenger.wallet

import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

internal object WalletGiftAmount {
    fun units(usd:String,price:BigDecimal,decimals:Int):BigInteger {
        require(usd.matches(Regex("(?:0|[1-9][0-9]{0,8})(?:[.,][0-9]{1,2})?"))) {"Введите сумму USD, например 20 или 20.50"}
        val amount=BigDecimal(usd.replace(',','.'));require(amount.signum()>0&&price.signum()>0)
        return amount.divide(price,decimals,RoundingMode.DOWN).movePointRight(decimals).toBigIntegerExact().also{require(it.signum()>0&&it<=WalletAmount.UINT256_MAX){"Сумма слишком мала или велика"}}
    }
    fun preview(usd:String,asset:WalletAsset):WalletGiftQuote {
        // Validate the user input before making a public price request.
        units(usd,BigDecimal.ONE,asset.decimals)
        val feeAsset=when(asset){WalletAsset.BTC->WalletAsset.BTC;WalletAsset.TRX,WalletAsset.USDT_TRON->WalletAsset.TRX;else->WalletAsset.ETH}
        val ids=listOf(asset.priceId,feeAsset.priceId).distinct().joinToString(",")
        val prices=JSONObject(WalletHttp.read("https://api.coingecko.com/api/v3/simple/price?ids="+ids+"&vs_currencies=usd&include_last_updated_at=true"))
        fun price(id:String):BigDecimal {
            val row=prices.getJSONObject(id);val age=System.currentTimeMillis()/1000-row.getLong("last_updated_at")
            require(age in -60..300){"Курс USD устарел. Повторите позже"}
            val value=BigDecimal(row.get("usd").toString())
            require(value.signum()>0&&value<BigDecimal("1000000000")&&value.scale() in -12..30)
            return value
        }
        val assetPrice=price(asset.priceId)
        val feePrice=if(asset.priceId==feeAsset.priceId)assetPrice else try{price(feeAsset.priceId)}catch(_:Exception){null}
        return WalletGiftQuote(usd,units(usd,assetPrice,asset.decimals),assetPrice,feePrice)
    }
    fun usdPrice(asset:WalletAsset):BigDecimal {
        val row=JSONObject(WalletHttp.read("https://api.coingecko.com/api/v3/simple/price?ids="+asset.priceId+"&vs_currencies=usd&include_last_updated_at=true")).getJSONObject(asset.priceId)
        val age=System.currentTimeMillis()/1000-row.getLong("last_updated_at")
        require(age in -60..300){"Курс USD устарел. Повторите позже"}
        val price=BigDecimal(row.get("usd").toString());require(price.signum()>0&&price<BigDecimal("1000000000")&&price.scale() in -12..30);return price
    }
}

/** Strict public profile schema at the native boundary; chain checksum is rechecked while preparing. */
object WalletGiftProfile {
 /** A new SKAM wallet takes gifts at once - a card with its USDT TRC-20 address alone ({payload}; the
  * caller signs it and publishes it only while the account's own card takes no gift yet). */
 @JvmStatic fun autoProfile(owner:String,tron:String):String {
  val address=WalletCatalog.canonical(WalletAsset.USDT_TRON,tron)
  val payload=JSONObject().put("v",1).put("owner",owner).put("updatedAt",System.currentTimeMillis())
   .put("assets",JSONObject().put(WalletAsset.USDT_TRON.name,address)).toString()
  validate(payload,owner);return payload
 }
 @JvmStatic fun validate(payload:String,owner:String):JSONObject {
  require(payload.toByteArray(Charsets.UTF_8).size<=2048)
  val p=JSONObject(payload)
  require(p.keys().asSequence().toSet()==setOf("v","owner","updatedAt","assets")&&p.get("v")==1&&p.getString("owner")==owner)
  require(p.get("updatedAt") is Long || p.get("updatedAt") is Int)
  require(p.getLong("updatedAt") in 1..9007199254740991L)
  val assets=p.getJSONObject("assets");require(assets.length()<=6)
  for(key in assets.keys()){
   val asset=WalletAsset.main.firstOrNull{it.name==key}?:error("Неподдерживаемая валюта подарка")
   require(assets.get(key) is String);val address=assets.getString(key)
   val pattern=when(asset){WalletAsset.BTC->"(?:bc1[ac-hj-np-z02-9]{11,87}|[13][1-9A-HJ-NP-Za-km-z]{25,34})";WalletAsset.TRX,WalletAsset.USDT_TRON->"T[1-9A-HJ-NP-Za-km-z]{33}";else->"0x[0-9a-fA-F]{40}"}
   require(address.matches(Regex(pattern))){"Некорректный адрес подарка"}
  }
  return p
 }
}
