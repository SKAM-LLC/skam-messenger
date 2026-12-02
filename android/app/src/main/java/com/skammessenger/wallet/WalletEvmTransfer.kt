package com.skammessenger.wallet

import com.google.protobuf.ByteString
import java.math.BigInteger
import wallet.core.jni.AnyAddress
import wallet.core.jni.CoinType
import wallet.core.jni.Hash
import wallet.core.jni.proto.Ethereum

/** Address and exact encoding helpers; chain selection lives in the native registry. */
internal object WalletEthereum {
    fun address(input: String): String {
        System.loadLibrary("TrustWalletCore")
        val value = input.trim()
        require(value.matches(Regex("0x[0-9a-fA-F]{40}")) && CoinType.ETHEREUM.validate(value)) { "Неверный адрес Ethereum" }
        val checksum = AnyAddress(value, CoinType.ETHEREUM).description()
        val letters = value.drop(2).filter { it.isLetter() }
        require(letters == letters.lowercase() || letters == letters.uppercase() || value == checksum) { "Контрольная сумма адреса неверна" }
        require(value.drop(2).any { it != '0' }) { "Нулевой адрес не допускается" }
        return checksum
    }
    fun quantity(value: BigInteger): String {
        require(value.signum() >= 0 && value <= WalletAmount.UINT256_MAX)
        return "0x" + value.toString(16)
    }
    fun parseQuantity(value: String): BigInteger {
        require(value.matches(Regex("0x(?:0|[1-9a-fA-F][0-9a-fA-F]{0,63})"))) { "Некорректное число от узла сети" }
        return BigInteger(value.substring(2),16)
    }
    internal fun bytes(value: BigInteger): ByteString {
        require(value.signum() >= 0 && value <= WalletAmount.UINT256_MAX)
        val b = value.toByteArray()
        return ByteString.copyFrom(if (b.size > 1 && b[0].toInt() == 0) b.copyOfRange(1,b.size) else b)
    }
}

/** Public immutable review data. The screen renders these exact signed values. */
internal data class WalletEvmDraft(
    val from: String, val to: String, val amount: BigInteger, val nonce: BigInteger,
    val gasLimit: BigInteger, val maxFeePerGas: BigInteger, val priorityFeePerGas: BigInteger,
    val createdAtElapsed: Long, val asset:WalletEvmAsset, val availableNative:BigInteger?=null
) {
    val maximumFee: BigInteger get() = gasLimit.multiply(maxFeePerGas)
    val requiredNative:BigInteger get() = maximumFee.add(if(asset.isToken)BigInteger.ZERO else amount)
    val fundingGap:BigInteger get()=availableNative?.let{(requiredNative-it).max(BigInteger.ZERO)}?:BigInteger.ZERO
    init {
        require(from.matches(Regex("0x[0-9a-fA-F]{40}")) && to.matches(Regex("0x[0-9a-fA-F]{40}")))
        require(listOf(amount,nonce,gasLimit,maxFeePerGas,priorityFeePerGas).all { it.signum() >= 0 && it <= WalletAmount.UINT256_MAX })
        require(amount.signum()>0 && gasLimit >= BigInteger.valueOf(21000) && gasLimit <= BigInteger.valueOf(200_000))
        require(maxFeePerGas.signum()>0 && priorityFeePerGas<=maxFeePerGas && maximumFee<=WalletAmount.UINT256_MAX)
        require(maxFeePerGas<=BigInteger("500000000000") && priorityFeePerGas<=BigInteger("10000000000")) {"Ставка комиссии вне безопасного диапазона"}
        WalletFeePolicy.ethereum(amount,maximumFee,asset.isToken)
        require(availableNative==null || availableNative.signum()>=0)
        require(createdAtElapsed>=0)
    }
    fun requireCurrent(nowElapsed: Long) { check(nowElapsed >= createdAtElapsed && nowElapsed-createdAtElapsed <= 90_000) { "Расчёт комиссии устарел. Проверьте перевод ещё раз" } }
}

internal data class WalletSignedEvm(val raw: String, val hash: String) {
    fun requireValid() {
        require(raw.matches(Regex("0x[0-9a-f]{2,8192}")) && raw.length%2==0 && hash.matches(Regex("0x[0-9a-f]{64}")))
        System.loadLibrary("TrustWalletCore")
        val bytes=ByteArray((raw.length-2)/2){raw.substring(2+it*2,4+it*2).toInt(16).toByte()}
        require("0x"+Hash.keccak256(bytes).hex()==hash) { "Подпись в журнале повреждена" }
    }
}
internal object WalletEvmSigner {
    /** Call after native review and per-use Keystore authorization; never from JS. */
    fun sign(recovery: WalletRecovery, draft: WalletEvmDraft, nowElapsed: Long): WalletSignedEvm {
        draft.requireCurrent(nowElapsed)
        return WalletNativeCore.withWallet(recovery) { wallet ->
            check(wallet.getAddressForCoin(CoinType.ETHEREUM).equals(draft.from,ignoreCase=true)) { "Кошелёк изменился" }
            WalletEthereum.address(draft.to)
            val privateKey = wallet.getKeyForCoin(CoinType.ETHEREUM).data()
            try {
                val input = Ethereum.SigningInput.newBuilder()
                    .setChainId(WalletEthereum.bytes(draft.asset.network.chainId))
                    .setNonce(WalletEthereum.bytes(draft.nonce))
                    .setTxMode(Ethereum.TransactionMode.Enveloped)
                    .setGasLimit(WalletEthereum.bytes(draft.gasLimit))
                    .setMaxFeePerGas(WalletEthereum.bytes(draft.maxFeePerGas))
                    .setMaxInclusionFeePerGas(WalletEthereum.bytes(draft.priorityFeePerGas))
                    .setToAddress(draft.asset.contract?:draft.to).setPrivateKey(WalletNativeCore.keyField(privateKey))
                    .setTransaction(if(draft.asset.isToken)Ethereum.Transaction.newBuilder().setErc20Transfer(Ethereum.Transaction.ERC20Transfer.newBuilder().setTo(draft.to).setAmount(WalletEthereum.bytes(draft.amount)))
                        else Ethereum.Transaction.newBuilder().setTransfer(Ethereum.Transaction.Transfer.newBuilder().setAmount(WalletEthereum.bytes(draft.amount)))).build()
                val result = WalletNativeCore.signWiped(input,CoinType.ETHEREUM,Ethereum.SigningOutput.parser())
                check(result.errorValue == 0 && !result.encoded.isEmpty) { "Не удалось подписать перевод" }
                val encoded = result.encoded.toByteArray()
                WalletSignedEvm("0x"+encoded.hex(),"0x"+Hash.keccak256(encoded).hex())
            } finally { privateKey.fill(0) }
        }
    }
}
internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
