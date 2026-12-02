package com.skammessenger.updates
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.security.MessageDigest

class UpdateRulesTest {
    private val bytes=ByteArray(90000){(it%251).toByte()}
    private fun hash(b:ByteArray)=MessageDigest.getInstance("SHA-256").digest(b).joinToString(""){"%02x".format(it.toInt() and 255)}
    private fun rejected(problem:UpdateProblem=UpdateProblem.VERIFY, action:()->Unit){try{action();fail("Must reject")}catch(e:UpdateFailure){assertEquals(problem,e.problem)}}
    @Test fun acceptsPinnedImmutableUrl(){assertEquals(UpdateRules.BASE+"release-1/SKAM.apk",UpdateRules.apkUrl(UpdateRules.BASE+"release-1/SKAM.apk"))}
    @Test fun rejectsOtherOriginsAndCredentials(){listOf("http://www.skammessenger.com/downloads/a.apk","https://skammessenger.com/downloads/a.apk","https://www.skammessenger.com.evil.test/downloads/a.apk","https://user@www.skammessenger.com/downloads/a.apk","https://www.skammessenger.com:443/downloads/a.apk").forEach{rejected{UpdateRules.apkUrl(it)}}}
    @Test fun rejectsAmbiguousPaths(){listOf("../a.apk","a/../b.apk","./a.apk","x//a.apk","%2e%2e/a.apk","a.apk?token=x","a.apk#frag","a.zip").forEach{rejected{UpdateRules.apkUrl(UpdateRules.BASE+it)}}}
    @Test fun copiesExactBytesAndReportsProgress(){val out=ByteArrayOutputStream();var progress=0L;UpdateRules.copyApk(bytes.inputStream(),out,bytes.size.toLong(),hash(bytes),{progress=it});assertArrayEquals(bytes,out.toByteArray());assertEquals(bytes.size.toLong(),progress)}
    @Test fun rejectsWrongHash(){rejected{UpdateRules.copyApk(bytes.inputStream(),ByteArrayOutputStream(),bytes.size.toLong(),"0".repeat(64),{})}}
    @Test fun rejectsTruncation(){rejected{UpdateRules.copyApk(bytes.copyOf(40).inputStream(),ByteArrayOutputStream(),bytes.size.toLong(),hash(bytes),{})}}
    @Test fun rejectsOverflowBeforeWritingExtraBytes(){val out=ByteArrayOutputStream();rejected{UpdateRules.copyApk(bytes.inputStream(),out,10,hash(bytes),{})};assertEquals(0,out.size())}
    @Test fun rejectsCancellation(){rejected(UpdateProblem.CANCELLED){UpdateRules.copyApk(bytes.inputStream(),ByteArrayOutputStream(),bytes.size.toLong(),hash(bytes),{},{true})}}
    @Test fun propagatesInterruptedRead(){val input=object:InputStream(){override fun read():Int=throw IOException("Interrupted")};try{UpdateRules.copyApk(input,ByteArrayOutputStream(),10,hash(bytes),{});fail()}catch(_:IOException){}}
    @Test fun propagatesStorageFailure(){val out=object:OutputStream(){override fun write(b:Int){throw IOException("ENOSPC")}};try{UpdateRules.copyApk(bytes.inputStream(),out,bytes.size.toLong(),hash(bytes),{});fail()}catch(_:IOException){}}
    @Test fun rejectsDeclaredSizeOutsideCap(){listOf(0L,-1,UpdateRules.APK_LIMIT+1).forEach{rejected{UpdateRules.copyApk(bytes.inputStream(),ByteArrayOutputStream(),it,hash(bytes),{})}}}
    @Test fun boundsManifestBeforeParsing(){assertEquals(8192,UpdateRules.bounded(ByteArray(8192).inputStream(),8192).size);rejected{UpdateRules.bounded(ByteArray(8193).inputStream(),8192)}}
}
