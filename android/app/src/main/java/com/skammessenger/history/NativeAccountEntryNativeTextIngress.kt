package com.skammessenger.history

/** What is left of the page's NativeText ingress: the public outcomes of its code and
 * window routes, which the native session reads. */
internal object NativeAccountEntryNativeTextIngress {
    internal enum class PublicOutcome { WRONG_CODE, CANCELLED }
    internal class PublicFailure(val outcome:PublicOutcome):IllegalStateException(outcome.name)
}
