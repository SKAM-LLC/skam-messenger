package com.skammessenger.wallet
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger
class PotPolicyTest {
 private fun rejected(block:()->Unit){try{block();fail("Expected rejection")}catch(_:IllegalArgumentException){}catch(_:IllegalStateException){}}
 private val members=(1..3).map{"41"+it.toString(16).padStart(40,'0')}
 private fun raw():ByteArray=PotTransaction.raw(PotTransaction.contract(31,"TriggerSmartContract",PotTransaction.transferBody(members[0],members[1],members[2],BigInteger.valueOf(123)),2),100,"0000000000000064"+"12345678".repeat(6),1_800_000_000_000,30_000_000)
 @Test fun thresholds(){for(n in 0..7)for(m in 0..8){if(n in 3..5&&m in 2 until n)PotPolicy.threshold(n,m)else rejected{PotPolicy.threshold(n,m)}}}
 @Test fun amounts(){assertEquals(BigInteger.valueOf(20000001),PotPolicy.amount("20.000001"));for(s in listOf("0","-1","1e6","1.1234567"," 2","01","NaN","1,2"))rejected{PotPolicy.amount(s)}}
 @Test fun pathsAreStableAndSeparated(){val h="a1".repeat(32);assertEquals(PotPolicy.path(h),PotPolicy.path(h));assertNotEquals(PotPolicy.path(h),PotPolicy.path(h,1));assertNotEquals(PotPolicy.path(h),PotPolicy.path("b1".repeat(32)));assertTrue(PotPolicy.path(h).startsWith("m/44'/195'/2147483000'/"))}
 @Test fun permissionsCannotLeaveAnOwnerOrExtraActive(){
  val keys=members.map{it to 1L};val owner=PotPermission(0,0,2,keys);val active=PotPermission(2,2,2,keys,PotPolicy.OPERATIONS)
  PotPermissions.validate(members.toSet(),2,owner,listOf(active))
  rejected{PotPermissions.validate(members.toSet(),2,owner.copy(threshold=1),listOf(active))}
  rejected{PotPermissions.validate(members.toSet(),2,owner,listOf(active,active.copy(id=3)))}
  rejected{PotPermissions.validate(members.toSet(),2,owner.copy(keys=keys.map{it.first to 2L}),listOf(active))}
  rejected{PotPermissions.validate(members.toSet(),2,owner,listOf(active.copy(operations="ff".repeat(32))))}
  rejected{PotPermissions.validate(members.toSet(),2,owner,listOf(active),true)}
 }
 @Test fun rawBytesAreTheSourceOfTruth(){val bytes=raw();val hash=PotPolicy.hex(PotPolicy.hash(bytes));PotTransaction.validate(bytes,hash,members[0],members[1],BigInteger.valueOf(123),members[2],1_800_000_000_001)
  rejected{PotTransaction.validate(bytes,hash,members[0],members[0],BigInteger.valueOf(123),members[2],1_800_000_000_001)}
  rejected{PotTransaction.validate(bytes,"0".repeat(64),members[0],members[1],BigInteger.valueOf(123),members[2],1_800_000_000_001)}
  rejected{PotTransaction.validate(bytes,hash,members[0],members[1],BigInteger.valueOf(123),members[2],1_800_000_000_000+PotPolicy.LIFETIME)}
 }
 @Test fun rejectsDuplicateUnknownAndTruncatedWire(){val r=raw();rejected{PotTransaction.parse(r+PotWire.encode(14 to PotWire.Number(1)))};rejected{PotTransaction.parse(r+PotWire.encode(19 to PotWire.Number(1)))};try{PotTransaction.parse(r.copyOf(r.size-1));fail()}catch(_:Exception){} }
 @Test fun rejectsOwnerPermissionAndOtherMethods(){val contract=PotTransaction.contract(31,"TriggerSmartContract",PotTransaction.transferBody(members[0],members[1],members[2],BigInteger.ONE),0);rejected{PotTransaction.parse(PotTransaction.raw(contract,100,"0000000000000064"+"12345678".repeat(6),1_800_000_000_000,30_000_000))}}
 @Test fun activationCannotRetainBootstrapKey(){rejected{PotTransaction.permissionUpdate(members[0],members,2)}}
 /** The vectors scripts/test-pots.mjs checks in JavaScript: a v1 pot's hash is unchanged, a v2 group's pot (2026-10-08) hashes
  * under its own version (its JSON form: PotConfigJsonTest on a device, org.json is Android's). */
 @Test fun configVersionIsPartOfTheHash(){
  val keys=listOf("A","B","C").map{it.repeat(43)}
  val v1=PotConfig("p".repeat(22),7,"Касса 7",keys[0],keys,2);val v2=v1.copy(version=2)
  assertEquals("8480a8f853b95e6000e3f621b9cd50bc48c1523c51ecc332d0626d4bad9cc5ca",v1.hash)
  assertEquals("306cbc025c8cd7a1b7eaa2d9e39ec26205a8716ce97ae9c45deaeb919341f128",v2.hash)
  rejected{v1.copy(version=3)};rejected{v1.copy(version=0)}
 }
}
