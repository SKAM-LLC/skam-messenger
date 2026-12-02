package com.skammessenger.history

import android.content.Context
import com.skammessenger.R
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher

/** Native platform port, NOT installed NativeText integration. No JS options,
 * credential fallback, auth retry or synthesized success. Each instance launches
 * a fresh prompt with the exact captured cipher/signal and native Main executor.
 * Android's negative listener is a DISMISSED dialog event, not a local button
 * gesture; it is terminal without requiring a second AuthenticationError.
 */
internal class NativeAccountEntryBiometricPlatform private constructor(
    private val available:()->Boolean,
    private val executor:Executor,
    private val backend:Backend,
    private val failed:(Throwable)->Unit
) {
    private val fault=AtomicReference<Throwable?>()
    fun scopeFailure():Throwable?=fault.get()
    /** [words]: the prompt's title in the app's language (Kotlin port, stage 7); [title] is the same words in Russian. */
    internal enum class Purpose(val title:String,val words:Int) {
        OPEN("Вход в SKAM",R.string.biometric_title_entry), ENROLL("Вход по отпечатку",R.string.biometric_title_enroll)
    }
    internal data class Policy(val title:String,val negative:String="Ввести код",
                               val authenticators:Int=BiometricManager.Authenticators.BIOMETRIC_STRONG,
                               val titleWords:Int?=null,val negativeWords:Int?=R.string.biometric_enter_code)
    internal interface Events {
        fun succeeded(cipher:Cipher?)
        fun error()
        fun dismissedNegative()
    }
    internal fun interface Prepared {
        fun authenticate(cipher:Cipher,signal:CancellationSignal,executor:Executor)
    }
    internal fun interface Backend {
        /** No authenticate/service call until the returned Prepared is invoked.
         * A throw here is proven prestart refusal. Events are exact prompt-local. */
        fun prepare(policy:Policy,executor:Executor,events:Events):Prepared
    }

    fun start(purpose:Purpose,cipher:Cipher,signal:CancellationSignal,
              done:(Cipher?)->Unit):NativeAccountEntryBiometricPrompt.Launch {
        demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
        val events=object:Events {
            override fun succeeded(cipher:Cipher?)=done(cipher)
            override fun error()=done(null)
            // AOSP Android15 dispatches this from onDialogDismissed(NEGATIVE).
            // Never wait for an error callback which may never follow it.
            override fun dismissedNegative()=done(null)
        }
        val prepared=try {
            if(!available() || signal.isCanceled)return NativeAccountEntryBiometricPrompt.Launch.REFUSED_BEFORE_START
            val created=backend.prepare(Policy(purpose.title,titleWords=purpose.words),executor,events)
            if(!available() || signal.isCanceled)return NativeAccountEntryBiometricPrompt.Launch.REFUSED_BEFORE_START
            created
        } catch(error:Throwable) {
            if(!fault.compareAndSet(null,error))fault.get()?.let {if(it!==error)it.addSuppressed(error)}
            try {failed(error)} catch(report:Throwable) {if(report!==error)error.addSuppressed(report)}
            return NativeAccountEntryBiometricPrompt.Launch.REFUSED_BEFORE_START
        }
        // prepare may reenter lifecycle/cancel. Cancellation before authenticate
        // is known prestart; source/ticket is checked again by the native adapter.
        prepared.authenticate(cipher,signal,executor) // throw is possible-start: actor retains
        return NativeAccountEntryBiometricPrompt.Launch.STARTED
    }

    companion object {
        fun create(context:Context,active:()->Boolean,failed:(Throwable)->Unit):NativeAccountEntryBiometricPlatform =
            NativeAccountEntryBiometricPlatform({Build.VERSION.SDK_INT>=30 && active()},Executor {task->
                demand(Handler(Looper.getMainLooper()).post(task),VaultError.UNAVAILABLE)
            },
                Backend {policy,executor,events->prepareAndroid(context,policy,executor,events)},failed)

        /** Synthetic backend entry for fault tests, never used by production auth. */
        internal fun fixture(active:()->Boolean,executor:Executor,backend:Backend,failed:(Throwable)->Unit={})=
            NativeAccountEntryBiometricPlatform(active,executor,backend,failed)

        @RequiresApi(30)
        internal fun prepareAndroid(context:Context,policy:Policy,executor:Executor,events:Events):AndroidPrepared {
            demand(policy.authenticators==BiometricManager.Authenticators.BIOMETRIC_STRONG,VaultError.INVALID)
            val prompt=BiometricPrompt.Builder(context).setTitle(policy.titleWords?.let(context::getString) ?: policy.title)
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .setNegativeButton(policy.negativeWords?.let(context::getString) ?: policy.negative,executor) {_,_->events.dismissedNegative()}.build()
            val callback=object:BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result:BiometricPrompt.AuthenticationResult) {
                    events.succeeded(result.cryptoObject?.cipher)
                }
                override fun onAuthenticationError(errorCode:Int,errString:CharSequence) {events.error()}
                // onAuthenticationFailed/help are recoverable, not terminal proof.
            }
            return AndroidPrepared(prompt,callback)
        }
    }

    @RequiresApi(30)
    internal class AndroidPrepared(val prompt:BiometricPrompt,
                                   private val callback:BiometricPrompt.AuthenticationCallback):Prepared {
        override fun authenticate(cipher:Cipher,signal:CancellationSignal,executor:Executor) {
            prompt.authenticate(BiometricPrompt.CryptoObject(cipher),signal,executor,callback)
        }
    }
}
