package com.skammessenger.wallet
import wallet.core.jni.*

/** All private material remains inside :wallet. There is no arbitrary signing bridge. */
internal object PotNativeKeys {
    fun address(recovery:WalletRecovery,c:PotConfig,role:Int=0)=WalletNativeCore.withWallet(recovery){w->AnyAddress(w.getKey(CoinType.TRON,PotPolicy.path(c.hash,role)).getPublicKeySecp256k1(false),CoinType.TRON).description()}
    fun sign(recovery:WalletRecovery,c:PotConfig,digest:ByteArray,role:Int=0):String {
        require(digest.size==32)
        return WalletNativeCore.withWallet(recovery){w->
            // The derived key signs itself - no byte copy and no second native PrivateKey.
            val sig=w.getKey(CoinType.TRON,PotPolicy.path(c.hash,role)).sign(digest,Curve.SECP256K1)
            require(sig.size==65&&sig[64].toInt() in 0..1);PotPolicy.hex(sig)
        }
    }
    fun signPersonalDeposit(recovery:WalletRecovery,raw:ByteArray,from:String,to:String):String {
        val tx=PotTransaction.parse(raw,0)
        require(tx.from==WalletTronAddress.hex(from)&&tx.to==WalletTronAddress.hex(to)&&tx.token==WalletTronAddress.hex(PotPolicy.TOKEN))
        return WalletNativeCore.withWallet(recovery){w->
            require(w.getAddressForCoin(CoinType.TRON)==from)
            val sig=w.getKeyForCoin(CoinType.TRON).sign(PotPolicy.hash(raw),Curve.SECP256K1)
            require(sig.size==65&&sig[64].toInt() in 0..1);PotPolicy.hex(sig)
        }
    }
    fun signer(hash:ByteArray,signature:String):String {
        System.loadLibrary("TrustWalletCore");require(hash.size==32&&signature.matches(Regex("[0-9a-f]{130}")))
        val sig=signature.hexBytes();require(sig[64].toInt() in 0..1)
        val key=PublicKey.recover(sig,hash)?:error("Invalid Tron signature")
        require(key.verify(sig,hash));return AnyAddress(key,CoinType.TRON).description()
    }
    fun proof(c:PotConfig,actor:String,address:String)=PotPolicy.hash(("SKAM-pot-possession-v1:"+c.hash+":"+actor+":"+address).toByteArray(Charsets.UTF_8))
}
