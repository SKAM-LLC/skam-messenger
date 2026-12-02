package com.skammessenger.history

/** Typed, canonical native request. There is deliberately no raw-JSON or JavaScript constructor. */
internal class KillTokenSigningRequest private constructor(
    val scope:HistoryAccount, val incarnation:String, val previousRevision:Long,
    val hash:String, val requestId:String, private val exact:ByteArray
) {
    fun confirmedState()=KillTokenServerState(scope,incarnation,previousRevision+1,hash,requestId)
    fun registrationBytes():ByteArray = exact.copyOf()
    fun signingInput():ByteArray = KillTokenWire.signingInput(exact)
    companion object {
        fun pending(scope:HistoryAccount,incarnation:String,prev:Long,hash:String,requestId:String) =
            KillTokenSigningRequest(scope,incarnation,prev,hash,requestId,
                KillTokenWire.registration(scope.server,scope.account,incarnation,prev,hash,requestId))
    }
}

/** Public signature material only. Transport must separately authorize a current native session. */
internal class SignedKillTokenRegistration internal constructor(private val request:KillTokenSigningRequest,signature:ByteArray) {
    val scope:HistoryAccount get()=request.scope
    private val exact=request.registrationBytes()
    fun confirmedState():KillTokenServerState=request.confirmedState()
    private val signed=signature.copyOf()
    init { demand(exact.size in 1..1024 && signed.size==64,VaultError.INVALID) }
    fun registrationBytes():ByteArray=exact.copyOf()
    fun signatureBytes():ByteArray=signed.copyOf()
    // Duress setup and its authenticated decoy binding are not integrated yet.
    val serverRegistrationAllowed:Boolean get()=false
}
