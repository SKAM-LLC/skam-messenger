package com.skammessenger.wallet
import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger
class WalletGiftAmountTest {
 private fun rejects(action:()->Unit){try{action();fail("Must reject")}catch(_:IllegalArgumentException){}catch(_:ArithmeticException){}}
 @Test fun dollarsAreConvertedWithoutBinaryRounding(){
  assertEquals(BigInteger("10000000000000000"),WalletGiftAmount.units("20",BigDecimal("2000"),18))
  assertEquals(BigInteger("20000000"),WalletGiftAmount.units("20",BigDecimal.ONE,6))
  assertEquals(BigInteger("20500000"),WalletGiftAmount.units("20,50",BigDecimal.ONE,6))
  assertEquals(BigInteger("666666"),WalletGiftAmount.units("20",BigDecimal("30"),6))
 }
 @Test fun malformedAndZeroAmountsFailClosed(){
  for(input in listOf("","0","0.00","-20","+20","2e1","NaN","20.001","20,000"," 20","20 ","01","２０","20\n"))rejects{WalletGiftAmount.units(input,BigDecimal.ONE,6)}
  rejects{WalletGiftAmount.units("20",BigDecimal.ZERO,6)}
  rejects{WalletGiftAmount.units("0.01",BigDecimal("100000000"),6)}
 }
}
