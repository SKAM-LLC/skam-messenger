package com.skammessenger.wallet

import org.json.JSONObject
import com.google.protobuf.ByteString
import wallet.core.jni.CoinType
import wallet.core.jni.DataVector
import wallet.core.jni.TransactionCompiler
import wallet.core.jni.proto.Tron

/** No secret key inputs: the exact unsigned Tron transfer, for the bandwidth estimate of a draft. */
internal object WalletTronUnsigned {
    fun tronUnsigned(draft:WalletTronDraft):JSONObject {
        System.loadLibrary("TrustWalletCore")
        val tx=Tron.Transaction.newBuilder().setBlockHeader(draft.header).setTimestamp(draft.header.timestamp)
            .setExpiration(draft.header.timestamp+300_000).setFeeLimit(draft.energyLimit)
        if(draft.token)tx.setTriggerSmartContract(Tron.TriggerSmartContract.newBuilder().setOwnerAddress(draft.from)
            .setContractAddress(draft.usdt).setCallValue(0)
            .setData(ByteString.copyFrom(("a9059cbb"+WalletTronAddress.word(draft.to)+draft.amount.toString(16).padStart(64,'0')).hexBytes())))
        else tx.setTransfer(Tron.TransferContract.newBuilder().setOwnerAddress(draft.from).setToAddress(draft.to).setAmount(WalletAmount.toLongExact(draft.amount)))
        val input=Tron.SigningInput.newBuilder().setTransaction(tx).build().toByteArray()
        // Compile with an empty placeholder only to obtain canonical JSON; it is removed before dispatch.
        val output=Tron.SigningOutput.parseFrom(TransactionCompiler.compileWithSignatures(CoinType.TRON,input,DataVector(ByteArray(0)),DataVector()))
        require(output.errorValue==0&&!output.id.isEmpty){"Не удалось собрать запрос Tron"}
        val json=JSONObject(output.json);json.remove("signature")
        require(json.toString().length<8192)
        require(json.getString("txID")==output.id.toByteArray().hex())
        return json
    }
}
