package com.skammessenger.updates

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.AtomicFile
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal data class UpdateState(val phase:String="idle",val update:VerifiedUpdate?=null,val downloaded:Long=0,val error:UpdateProblem?=null)
internal class UpdateEngine internal constructor(val context:Context, private val transport:UpdateTransport=UpdateTransport()) {
    private val executor=Executors.newSingleThreadExecutor()
    private val main=Handler(Looper.getMainLooper())
    private val listeners=CopyOnWriteArraySet<(UpdateState)->Unit>()
    private val prefs=context.getSharedPreferences("direct-update-state-v1",Context.MODE_PRIVATE)
    private val cancelled=AtomicBoolean(false)
    private val running=AtomicBoolean(false)
    private val dir=File(context.cacheDir,"direct-updates-v1").apply {mkdirs()}
    private val candidate=File(dir,"candidate.apk")
    private val partial=File(dir,"candidate.part")
    private val saved=AtomicFile(File(dir,"manifest.signed"))
    @Volatile var state=UpdateState();private set
    val installed:PackageInfo get()=context.packageManager.getPackageInfo(context.packageName,0)
    val installedCode:Long get()=code(installed)
    companion object {
        // Singleton holds only the application context; fixtures never enter this field.
        @android.annotation.SuppressLint("StaticFieldLeak")
        @Volatile private var instance:UpdateEngine?=null
        fun get(context:Context):UpdateEngine=instance ?: synchronized(this) {instance ?: UpdateEngine(context.applicationContext).also {instance=it}}
        fun code(info:PackageInfo)=if(Build.VERSION.SDK_INT>=28)info.longVersionCode else info.versionCode.toLong()
    }
    init {
        // Resume only authenticated metadata. Incomplete downloads are never reused.
        running.set(true)
        executor.execute {
            partial.delete()
            val update=try {readSaved()} catch(_:Exception) {cleanFiles(removeManifest=true);null}
            val id=prefs.getInt("session",-1)
            var awaitingInstaller=false
            if(id>=0) {
                val info=context.packageManager.packageInstaller.getSessionInfo(id)
                awaitingInstaller=info!=null && Build.VERSION.SDK_INT>=26 && info.isSealed
                if(!awaitingInstaller) {
                    if(info!=null)try {context.packageManager.packageInstaller.abandonSession(id)}catch(_:Exception){}
                    clearSession()
                }
            }
            running.set(false)
            change(if(awaitingInstaller)UpdateState("confirmation",update) else if(update!=null)UpdateState("available",update) else UpdateState())
            check()
        }
    }
    fun subscribe(listener:(UpdateState)->Unit) {listeners.add(listener);main.post {listener(state)}}
    fun unsubscribe(listener:(UpdateState)->Unit) {listeners.remove(listener)}
    private fun change(next:UpdateState) {state=next;main.post {listeners.forEach {it(next)}}}
    fun dismissed()=prefs.getLong("dismissedVersion",-1)==state.update?.versionCode
    fun dismiss() {state.update?.let {prefs.edit().putLong("dismissedVersion",it.versionCode).apply()};change(state)}
    private fun failure(e:Exception):UpdateProblem = when {
        e is UpdateFailure -> e.problem
        e is android.system.ErrnoException && e.errno==android.system.OsConstants.ENOSPC -> UpdateProblem.SPACE
        e is java.io.IOException && (e.message?.contains("ENOSPC")==true || e.message?.contains("No space")==true) -> UpdateProblem.SPACE
        e is java.io.IOException -> UpdateProblem.NETWORK
        else -> UpdateProblem.VERIFY
    }
    fun check(force:Boolean=false) {
        val now=System.currentTimeMillis();val last=prefs.getLong("lastCheck",0)
        if(!force && now>=last && now-last<6*60*60*1000L)return
        if(state.phase in setOf("downloading","verifying","permission","installing","confirmation","ready") || !running.compareAndSet(false,true))return
        prefs.edit().putLong("lastCheck",now).apply()
        val previous=state.update;change(UpdateState("checking",previous))
        executor.execute {
            var next:UpdateState
            try {
                val (raw,sig)=transport.manifest()
                val update=UpdateManifest.verifyAndParse(raw,sig,UpdateTrust.publicKey(),installedCode,Build.VERSION.SDK_INT,prefs.getLong("highestVersion",installedCode))
                verify(prefs.edit().putLong("highestVersion",update.versionCode).commit())
                persisted(update)
                next=UpdateState("available",update)
            } catch(e:Exception) {
                val reason=failure(e)
                next=if(reason==UpdateProblem.CURRENT)UpdateState("current") else UpdateState("error",previous,error=reason)
            } finally {running.set(false)}
            change(next)
        }
    }
    private fun persisted(update:VerifiedUpdate) {
        val out=saved.startWrite()
        try {out.write(update.signature);out.write(update.json);saved.finishWrite(out)}
        catch(e:Exception) {saved.failWrite(out);throw e}
    }
    private fun readSaved():VerifiedUpdate? {
        if(!saved.baseFile.isFile)return null
        val bytes=saved.openRead().use {UpdateRules.bounded(it,UpdateRules.MANIFEST_LIMIT+64)}
        verify(bytes.size>64)
        return UpdateManifest.verifyAndParse(bytes.copyOfRange(64,bytes.size),bytes.copyOfRange(0,64),UpdateTrust.publicKey(),installedCode,Build.VERSION.SDK_INT,prefs.getLong("highestVersion",installedCode))
    }
    fun begin() {
        if(!running.compareAndSet(false,true))return
        if(state.phase in setOf("installing","confirmation")) {running.set(false);return}
        cancelled.set(false)
        executor.execute {
            var update=state.update
            var next:UpdateState
            try {
                val restored=try {readSaved()} catch(_:Exception) {cleanFiles(removeManifest=true);null}
                if(restored!=null && (update==null || update.versionCode==restored.versionCode))update=restored
                val target=update ?: throw UpdateFailure(UpdateProblem.VERIFY)
                verify(target.versionCode>installedCode && target.versionCode>=prefs.getLong("highestVersion",installedCode))
                if(restored==null || !candidate.exists() || restored.versionCode!=target.versionCode) {
                    cleanFiles()
                    if(StatFs(dir.path).availableBytes<target.size*2+16*1024*1024)throw UpdateFailure(UpdateProblem.SPACE)
                    change(UpdateState("downloading",target))
                    var lastProgress=0L
                    transport.download(target,partial,cancelled) { count->
                        val now=android.os.SystemClock.elapsedRealtime()
                        if(now-lastProgress>=150 || count==target.size){lastProgress=now;change(UpdateState("downloading",target,count))}
                    }
                    if(cancelled.get())throw UpdateFailure(UpdateProblem.CANCELLED)
                    verify(partial.renameTo(candidate));persisted(target)
                }
                change(UpdateState("verifying",target,target.size));UpdateApkVerifier.verify(context,target,candidate)
                if(cancelled.get())throw UpdateFailure(UpdateProblem.CANCELLED)
                next=UpdateState("ready",target,target.size)
            } catch(e:Exception) {cleanFiles();next=UpdateState("error",update,error=if(cancelled.get())UpdateProblem.CANCELLED else failure(e))}
            finally {running.set(false)}
            change(next)
        }
    }
    fun canInstall()=Build.VERSION.SDK_INT<26 || context.packageManager.canRequestPackageInstalls()
    fun needPermission(){change(state.copy(phase="permission"))}
    fun cancel() {cancelled.set(true);transport.cancel();if(!running.get()){cleanFiles();change(state.copy(phase="available",error=null))}}
    fun stage() {
        val update=state.update ?: return
        if(state.phase!="ready" || !running.compareAndSet(false,true))return
        change(state.copy(phase="installing"))
        executor.execute {
            var sessionId=-1
            try {
                verify(canInstall());UpdateApkVerifier.verify(context,update,candidate)
                val installer=context.packageManager.packageInstaller
                val params=android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(context.packageName);params.setSize(update.size)
                if(Build.VERSION.SDK_INT>=31)params.setRequireUserAction(android.content.pm.PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                sessionId=installer.createSession(params)
                val token=java.util.UUID.randomUUID().toString()
                verify(prefs.edit().putInt("session",sessionId).putString("sessionToken",token).commit())
                installer.openSession(sessionId).use { session->
                    candidate.inputStream().use { input->session.openWrite("base.apk",0,update.size).use { out->
                        UpdateRules.copyApk(input,out,update.size,update.sha256,{}) {cancelled.get()};session.fsync(out)
                    } }
                    val intent=Intent(context,UpdateActivity::class.java).setData(android.net.Uri.parse("skam-update://session/$sessionId/$token"))
                    // Target 36: explicitly allow this system-delivered, nonce-bound installer callback.
                    val options=android.app.ActivityOptions.makeBasic()
                    if(Build.VERSION.SDK_INT>=35)options.setPendingIntentCreatorBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                    val flags=android.app.PendingIntent.FLAG_UPDATE_CURRENT or (if(Build.VERSION.SDK_INT>=31)android.app.PendingIntent.FLAG_MUTABLE else 0)
                    val pending=android.app.PendingIntent.getActivity(context,sessionId,intent,flags,options.toBundle())
                    session.commit(pending.intentSender)
                }
                cleanFiles() // Installer owns its private staged copy, even if our process is killed.
            } catch(e:Exception) {
                if(sessionId>=0)try {context.packageManager.packageInstaller.abandonSession(sessionId)} catch(_:Exception) {}
                clearSession();cleanFiles();change(state.copy(phase="error",error=if(e is UpdateFailure)e.problem else UpdateProblem.INSTALL))
            } finally {running.set(false)}
        }
    }
    private fun clearSession(){prefs.edit().remove("session").remove("sessionToken").commit()}
    fun installerResult(activity:UpdateActivity,intent:Intent):Boolean {
        val id=prefs.getInt("session",-1);val token=prefs.getString("sessionToken",null)
        if(id<0 || token==null || intent.data?.toString()!="skam-update://session/$id/$token")return false
        if(intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_SESSION_ID,-1)!=id)return false
        when(intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS,Int.MIN_VALUE)) {
            android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val confirm=intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if(confirm==null){rejectInstaller(id)}
                else try {change(state.copy(phase="confirmation"));activity.startActivity(confirm)} catch(_:Exception){rejectInstaller(id)}
            }
            android.content.pm.PackageInstaller.STATUS_SUCCESS -> {clearSession();cleanFiles();change(UpdateState("current"));activity.finish()}
            else -> {rejectInstaller(id)}
        };return true
    }
    private fun rejectInstaller(id:Int) {
        try {context.packageManager.packageInstaller.abandonSession(id)}catch(_:Exception){}
        clearSession();cleanFiles();change(state.copy(phase="error",error=UpdateProblem.INSTALL))
    }
    private fun cleanFiles(removeManifest:Boolean=false){
        partial.delete();candidate.delete()
        // Public authenticated release metadata survives cancellation/process death.
        // Only an invalid or already-installed manifest is discarded.
        if(removeManifest)saved.delete()
    }
}
