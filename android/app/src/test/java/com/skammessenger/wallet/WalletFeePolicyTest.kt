package com.skammessenger.wallet
import java.math.BigInteger
import org.junit.Assert.*
import org.junit.Test
class WalletFeePolicyTest {
    private fun n(value:String)=BigInteger(value)
    private fun rejects(block:()->Unit){try{block();fail("Unsafe fee accepted")}catch(_:IllegalArgumentException){}}
    @Test fun ethereumAbsoluteAndRelativeCaps(){
        WalletFeePolicy.ethereum(n("1000000000000000000"),WalletFeePolicy.ETH_ABSOLUTE,false)
        rejects{WalletFeePolicy.ethereum(n("1000000000000000000"),WalletFeePolicy.ETH_ABSOLUTE+BigInteger.ONE,false)}
        rejects{WalletFeePolicy.ethereum(n("1000000000000000"),n("500000000000001"),false)}
        WalletFeePolicy.ethereum(BigInteger.ONE,n("500000000000000"),false)
        rejects{WalletFeePolicy.ethereum(BigInteger.ONE,WalletFeePolicy.ETH_ABSOLUTE+BigInteger.ONE,true)}
        assertTrue(WalletFeePolicy.highEthereum(n("1000000000000000"),n("500000000000000"),false))
    }
    @Test fun bitcoinAbsoluteAndRelativeCaps(){
        WalletFeePolicy.bitcoin(1_000_000,100_000)
        rejects{WalletFeePolicy.bitcoin(1_000_000,100_001)}
        rejects{WalletFeePolicy.bitcoin(10_000,2_001)}
        WalletFeePolicy.bitcoin(10_000,2_000)
        rejects{WalletFeePolicy.bitcoin(1_000,1_001)}
        rejects{WalletFeePolicy.bitcoin(1_000,-1)}
        assertTrue(WalletFeePolicy.highBitcoin(10_000,1_000))
    }
}
