package com.skammessenger.wallet

import android.app.Activity
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import javax.crypto.Cipher

/** System authentication bound to one cipher; has no "already unlocked" JS flag. */
@RequiresApi(30)
internal class WalletAuthorization(private val activity: Activity) {
    private var signal: CancellationSignal? = null
    private var generation = 0L
    fun cancel() { generation++;signal?.cancel();signal=null }
    fun request(title: String, cipher: Cipher, onSuccess: (Cipher) -> Unit, onCancel: () -> Unit) =
        requestCipher(title,cipher,true,onSuccess,onCancel)
    /** Slot custody always requires a genuine system CryptoObject result, including QA mode.
     * No automatic access marker or app unlock state can authorize this entry point. */
    fun requestSystem(title:String,cipher:Cipher,onSuccess:(Cipher)->Unit,onCancel:()->Unit) =
        requestCipher(title,cipher,false,onSuccess,onCancel)
    private fun requestCipher(title:String,cipher:Cipher,automatic:Boolean,onSuccess:(Cipher)->Unit,onCancel:()->Unit) {
        cancel()
        val epoch = generation
        if(automatic && com.skammessenger.QaAccessMode.consumeAutomatic(activity,cipher)){
            activity.mainExecutor.execute {
                if(epoch==generation&&!activity.isFinishing&&!activity.isDestroyed){generation++;onSuccess(cipher)}
            }
            return
        }
        val cancellation = CancellationSignal().also { signal=it }
        val prompt = BiometricPrompt.Builder(activity).setTitle(title)
            .setSubtitle("Кошелёк SKAM")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            .setConfirmationRequired(true).build()
        prompt.authenticate(BiometricPrompt.CryptoObject(cipher),cancellation,activity.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if(epoch!=generation || activity.isFinishing || activity.isDestroyed)return
                    generation++;signal=null
                    val authorized=result.cryptoObject?.cipher
                    if(authorized !== cipher) {onCancel();return}
                    onSuccess(authorized)
                }
                override fun onAuthenticationError(code: Int, text: CharSequence) {
                    
                    if(epoch!=generation || activity.isFinishing || activity.isDestroyed)return
                    generation++;signal=null;onCancel()
                }
            })
    }
}
