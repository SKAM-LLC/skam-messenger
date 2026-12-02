package com.skammessenger.history

import com.skammessenger.host.JSObject
import com.skammessenger.host.ModuleCall

/** The typed calls' ordinary answer: never used - each one answers through its own Work. */
internal object NativeEntryCalls {
    val UNANSWERABLE=object:ModuleCall.Answer {
        override fun resolved(data:JSObject?):Unit=throw VaultException(VaultError.UNAVAILABLE)
        override fun rejected(message:String?,code:String?,error:Exception?,data:JSObject?):Unit=throw VaultException(VaultError.UNAVAILABLE)
    }
}
