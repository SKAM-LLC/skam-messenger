package com.skammessenger.wallet

import org.junit.Assert.*
import org.junit.Test

class WalletTronResourcesTest {
    private val policy=WalletTronResourcePolicy
    private fun quote(resources:WalletTronResources)=policy.quote(125_000,100,350,1_000,resources)
    private fun rejects(block:()->Unit){try{block();fail("Unsafe resource calculation accepted")}catch(_:IllegalArgumentException){}}

    @Test fun noResourcesReservesFullEnergyAndActualBandwidth(){
        val q=quote(WalletTronResources())
        assertEquals(12_500_000L,q.feeLimit)
        assertEquals(350_000L,q.bandwidthReserve)
        assertEquals(12_850_000L,q.reserve)
    }
    @Test fun enoughResourcesNeedsNoTrxButKeepsFullExecutionLimit(){
        val q=quote(WalletTronResources(125_000,0,600))
        assertEquals(0L,q.reserve)
        assertEquals(12_500_000L,q.feeLimit)
    }
    @Test fun partialEnergyOnlyChargesUncoveredUnits(){
        val q=quote(WalletTronResources(100_000,350,0))
        assertEquals(2_500_000L,q.reserve)
        assertEquals(12_500_000L,q.feeLimit)
    }
    @Test fun cannotCombineTwoInsufficientBandwidthPools(){
        assertEquals(350_000L,quote(WalletTronResources(125_000,200,200)).reserve)
    }
    @Test fun insufficientBandwidthChargesWholeTransaction(){
        assertEquals(350_000L,quote(WalletTronResources(125_000,349,349)).reserve)
    }
    @Test fun eitherBandwidthPoolCanCoverWholeTransaction(){
        assertEquals(0L,quote(WalletTronResources(125_000,350,0)).reserve)
        assertEquals(0L,quote(WalletTronResources(125_000,0,350)).reserve)
    }
    @Test fun usedResourcesNeverProduceNegativeAvailability(){
        assertEquals(0L,policy.remaining(100,101))
        assertEquals(0L,policy.remaining(100,100))
        assertEquals(99L,policy.remaining(100,1))
        assertEquals(0L,policy.remaining(0,Long.MAX_VALUE))
    }
    @Test fun extraResourcesNeverCreateNegativeFees(){
        assertEquals(0L,quote(WalletTronResources(Long.MAX_VALUE,Long.MAX_VALUE,0)).reserve)
    }
    @Test fun safetyMarginRoundsUpWholeEnergyUnits(){
        assertEquals(2L,policy.energyBudget(1))
        assertEquals(80_357L,policy.energyBudget(64_285))
        assertEquals(125_000L,policy.energyBudget(100_000))
    }
    @Test fun protobufSizeIncludesSignatureAndResultAndLengthPrefix(){
        assertEquals(260,policy.bandwidthBytes(127))
        assertEquals(262,policy.bandwidthBytes(128))
        assertEquals(345,policy.bandwidthBytes(211))
    }
    @Test fun accountActivationDoesNotUseFreeBandwidth(){
        val q=policy.quote(0,100,350,1000,WalletTronResources(0,0,10_000),1_000_000,100_000,3,true)
        assertEquals(1_100_000L,q.reserve)
    }
    @Test fun activationUsesStakedBandwidthOnlyWhenRatioIsCovered(){
        val insufficient=policy.quote(0,100,350,1000,WalletTronResources(0,1049,0),1_000_000,100_000,3,true)
        val sufficient=policy.quote(0,100,350,1000,WalletTronResources(0,1050,0),1_000_000,100_000,3,true)
        assertEquals(1_100_000L,insufficient.reserve)
        assertEquals(1_000_000L,sufficient.reserve)
    }
    @Test fun rejectsInvalidOrUnboundedResourceInputs(){
        rejects{WalletTronResources(-1,0,0)}
        rejects{policy.remaining(-1,0)}
        rejects{policy.remaining(1,-1)}
        for(n in listOf(0L,-1L,5_000_001L,Long.MAX_VALUE))rejects{policy.energyBudget(n)}
        for(n in listOf(0,-1,4097))rejects{policy.bandwidthBytes(n)}
        rejects{policy.quote(1,100,1001,1000,WalletTronResources())}
        rejects{policy.quote(1,0,350,1000,WalletTronResources())}
        rejects{policy.quote(1,100,350,0,WalletTronResources())}
        rejects{policy.quote(6_250_000,100_000,350,1000,WalletTronResources())}
    }
    @Test fun malformedQuoteCannotHideLargerEnergyBurn(){
        rejects{WalletTronResourceQuote(1,100,350,101,0)}
        rejects{WalletTronResourceQuote(1,100,350,-1,0)}
    }
}
