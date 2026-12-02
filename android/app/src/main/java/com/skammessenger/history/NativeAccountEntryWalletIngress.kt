package com.skammessenger.history

/** What is left of the page's Wallet ingress: the wallet's refusal in its own words and
 * its two fixed sentences, which the native wallet calls use. */
internal object NativeAccountEntryWalletIngress {
    /** A Wallet refusal: native words (WalletPlugin's sentences, or an exception's own text only when it is one) and an
     * optional fixed code (NO_SCREEN_LOCK, CANCELLED, GIFT_*, ACCOUNT_CHANGED). */
    internal class PublicWalletFailure(message:String?,val code:String?):IllegalStateException(message ?: UNAVAILABLE) {
        val publicMessage:String=message ?: UNAVAILABLE
    }
    internal const val UNAVAILABLE="Кошелёк недоступен. Повторите."
    internal const val ACCOUNT_CHANGED="Аккаунт закрылся или сменился. Повторите."
}
