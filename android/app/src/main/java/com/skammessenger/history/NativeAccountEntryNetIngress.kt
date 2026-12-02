package com.skammessenger.history

/** What is left of the page's Net ingress: the refusal in Net's own words that the
 * native session reads. */
internal object NativeAccountEntryNetIngress {
    internal class PublicNetFailure(val publicMessage:String,val code:String?):IllegalStateException(publicMessage)
}
