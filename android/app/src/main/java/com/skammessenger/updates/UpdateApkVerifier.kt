package com.skammessenger.updates

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

internal object UpdateApkVerifier {
    fun verify(context:Context,update:VerifiedUpdate,file:File) {
        verify(file.isFile && file.length()==update.size && update.versionCode>UpdateEngine.code(context.packageManager.getPackageInfo(context.packageName,0)))
        file.inputStream().use { input->UpdateRules.copyApk(input,object:java.io.OutputStream(){override fun write(b:Int){};override fun write(b:ByteArray,o:Int,n:Int){}},update.size,update.sha256,{}) }
        val flags=if(Build.VERSION.SDK_INT>=28)PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive=context.packageManager.getPackageArchiveInfo(file.path,flags) ?: throw UpdateFailure(UpdateProblem.VERIFY)
        val current=context.packageManager.getPackageInfo(context.packageName,flags)
        verify(archive.packageName==context.packageName && UpdateEngine.code(archive)==update.versionCode && archive.versionName==update.versionName && archive.applicationInfo?.minSdkVersion==update.minSdk)
        fun certificates(info:PackageInfo):Set<String> {
            val sigs=if(Build.VERSION.SDK_INT>=28)info.signingInfo?.apkContentsSigners else info.signatures
            return (sigs ?: emptyArray()).map {MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString(""){b->"%02x".format(b.toInt() and 255)}}.toSet()
        }
        val expected=certificates(current);verify(expected.isNotEmpty() && certificates(archive)==expected)
    }
}
