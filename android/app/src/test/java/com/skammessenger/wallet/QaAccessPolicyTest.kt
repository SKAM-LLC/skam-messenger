package com.skammessenger.wallet
import org.junit.Test
import org.junit.Assert.*
import com.skammessenger.QaAccessMode
class QaAccessPolicyTest {
 @Test fun requiresEveryIsolationCondition(){
  val local="ws://127.0.0.1:18151";val testApp="com.skammessenger.securitytest"
  assertTrue(QaAccessMode.allowed(true,true,true,testApp,local))
  assertFalse(QaAccessMode.allowed(false,true,true,testApp,local))
  assertFalse(QaAccessMode.allowed(true,false,true,testApp,local))
  assertFalse(QaAccessMode.allowed(true,true,false,testApp,local))
  for(app in listOf("com.skammessenger.app","com.skammessenger.qa","other"))assertFalse(QaAccessMode.allowed(true,true,true,app,local))
  for(url in listOf("wss://app.skammessenger.com","wss://app.skammessenger.com:8443","ws://127.0.0.1:9999"))assertFalse(QaAccessMode.allowed(true,true,true,testApp,url))
 }
}
