package com.skammessenger.wallet
import org.junit.Test
import org.junit.Assert.*
import com.skammessenger.ScreenCapturePolicy
class ScreenCapturePolicyTest {
 @Test fun localOverrideAndSecretsAlwaysWin(){
  for(global in listOf(false,true))for(chat in listOf<Boolean?>(null,false,true)){
   assertTrue(ScreenCapturePolicy.shouldProtect(global,chat,true))
   assertEquals(!(chat?:global),ScreenCapturePolicy.shouldProtect(global,chat,false))
  }
 }
}
