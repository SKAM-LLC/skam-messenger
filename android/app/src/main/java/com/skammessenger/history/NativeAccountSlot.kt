package com.skammessenger.history

import android.os.Looper
import com.skammessenger.CryptoPlugin
import com.skammessenger.NativeIdentitySession
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Explicit native account-key custody/preparation. No bridge or emergency execution. */
internal class NativeAccountSlot private constructor(
    internal val history:NativeHistoryStore,internal val session:HistorySession,
    internal val crypto:CryptoPlugin,internal val identity:NativeIdentitySession,
    private val subscription:Closeable,private val storeSubscription:Closeable,
    private val nativeClose:NativeAccountEntryCloseCapture.Record?=null,
    private val nativeRoot:CapturedSlot?=null,
):Closeable {
    init {nativeRoot?.bindPartial(this)}
    private val closed=AtomicBoolean(false)
    internal fun capturedBy(capture:NativeAccountEntryCloseCapture)=nativeClose?.belongsTo(capture)==true
    internal fun capturedBy(capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain)=
        nativeRoot?.matches(this,capture,drain)==true
    internal fun nativeEntryDrain(capture:NativeAccountEntryCloseCapture):NativeAccountEntryScopeDrain {
        val held=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(held.matches(this,capture,held.drain),VaultError.INVALID);return held.drain
    }
    /** Same immutable root for the Preparation's complete synchronous native
     * phase, including provider retention, postchecks and local compensation.
     * Describes no new owner/domain and grants no foreign disposal authority. */
    internal fun <T> useNativePreparation(capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,body:()->T):T = nativeRead {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(root.matches(this,capture,drain),VaultError.WRONG_SCOPE)
        root.capture.producing {
            try {body()}catch(original:Throwable) {root.nativeFailure(original);throw original}
        }
    }
    /** [faultOriginal] false only for an ordinary Net outcome (a lost socket, a server
     * refusal of the sign-in); every cleanup failure is still recorded. */
    internal fun compensateNativePreparation(capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,original:Throwable,actions:List<()->Unit>,faultOriginal:Boolean=true) {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(root.matches(this,capture,drain),VaultError.WRONG_SCOPE)
        root.compensate(original,actions,faultOriginal)
    }
    /** The same root admission and capture production as [useNativePreparation] for
     * an open entry's Net connect, WITHOUT recording the body's failure on the root: the Net lease records its real faults
     * itself, and a lost network is not one (it made the next lock end BLOCKED until a restart). */
    internal fun <T> useNativeReconnect(capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,body:()->T):T = nativeRead {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(root.matches(this,capture,drain),VaultError.WRONG_SCOPE)
        root.capture.producing {body()}
    }

    /** Exact Opening/Slot first cleanup. No await/seal/current lookup is hidden
     * in this request; the host closes its other actors and observes separately. */
    internal fun requestNativeClose(capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain) {
        worker();val held=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(held.matches(this,capture,drain),VaultError.INVALID)
        drain.requireWaitAllowed();held.port(this).await(0);capture.awaitFirstReturns(0)
        close()
    }
    /** Original old/new code verification and durable global attempt policy.
     * On success the original Store locks the old session; keep its exact first
     * cleanup inside this REQUEST before any success delivery. Wrong-code refusal
     * retains the original owner just as the existing changeCode path does. */
    internal fun changeCodeAndClose(oldCode:CharArray,newCode:CharArray,
        capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain) {
        worker();val held=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(held.matches(this,capture,drain),VaultError.INVALID)
        held.read {
            checkAccess()
            history.changeCode(session,account,oldCode,newCode)
            held.close()
        }
    }
    /** Native fresh enrollment belongs to exactly this captured Slot/root. The
     * opaque cipher is passed to the original OS prompt by the native adapter. */
    internal fun beginBiometricEnrollmentCaptured(capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain):BiometricEnrollmentCaptured=
        BiometricEnrollmentCaptured.create(this,capture,drain)
    internal fun disableBiometricUnlockCaptured(capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain)=nativeRead {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(root.matches(this,capture,drain),VaultError.INVALID);checkAccess()
        history.disableBiometricUnlockCaptured(session,account,root::nativeFailure)
        checkAccess()
    }

    /** Child custody of ONE fresh native alias, not an account/auth owner. A
     * close request during acquisition fences publication; the producing stack
     * retains every late return and settles its own exact cleanup afterwards. */
    internal class BiometricEnrollmentCaptured private constructor(
        private val slot:NativeAccountSlot,
        private val record:NativeAccountEntryCloseCapture.Record,
    ) {
        private val root=checkNotNull(slot.nativeRoot)
        private val acquiring=AtomicBoolean(true)
        private val closeRequested=AtomicBoolean(false)
        @Volatile private var published=false
        private var alias:String?=null
        private var cipher:javax.crypto.Cipher?=null
        private var enrollment:NativeHistoryStore.BiometricEnrollment?=null
        private fun matches(capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain,
            exactSlot:NativeAccountSlot)=slot===exactSlot && root.matches(slot,capture,drain)
        private fun retainAlias(value:String) {
            demand(alias==null,VaultError.CONFLICT)
            alias=value // Exact fresh absent alias, BEFORE metadata or key provider.
            root.describeBiometric(record,this,value)
        }
        private fun retainCipher(value:javax.crypto.Cipher) {
            demand(cipher==null,VaultError.CONFLICT)
            cipher=value // Returned reference BEFORE enrollment allocation/postcheck.
            root.describeBiometric(record,this,value)
        }
        private fun retainEnrollment(value:NativeHistoryStore.BiometricEnrollment) {
            demand(enrollment==null && value.alias==alias && value.cipher===cipher &&
                value.session===slot.session,VaultError.INVALID)
            enrollment=value
            root.describeBiometric(record,this,value)
        }
        /** No Store/identity monitor or IO on Main. Reading this opaque borrowed
         * reference cannot authorize a key; finish still requires the same cipher. */
        internal fun cipherForPrompt():javax.crypto.Cipher {
            demand(published && !closeRequested.get(),VaultError.LOCKED)
            return checkNotNull(cipher)
        }
        private fun requirePublished() {demand(published,VaultError.UNAVAILABLE)}
        private fun settle(body:()->Unit):Boolean=record.firstClose {
            closeRequested.set(true)
            var metadataReady=false
            root.biometricCleanup(listOf(
                {root.describeBiometric(record,this);record.retainClosing(this);metadataReady=true},
                {if(metadataReady)body()},
                {alias?.let {slot.history.abandonBiometricEnrollmentCaptured(it,enrollment)};Unit},
                {root.releaseBiometric(this);Unit}))
        }
        /** The exact Store producer calls this only after it has stopped issuing
         * key/cipher acquisitions. Cleanup occurs before the native Store throws,
         * while the outer REQUEST/capture producer is still actually running. */
        private fun failedBeforeReturn(original:Throwable) {
            acquiring.set(false);closeRequested.set(true)
            root.compensate(original,listOf({settle {};Unit}))
        }
        /** Parent close uses this same child first closer. During provider work
         * it only fences; no early delete followed by a late newly created key. */
        private fun closeFromOwner() {
            closeRequested.set(true)
            if(!acquiring.get())settle {}
        }
        internal fun closeFromNativeOwner(owner:Any) {
            demand(owner===root,VaultError.INVALID);closeFromOwner()
        }
        internal fun requestNativeClose(capture:NativeAccountEntryCloseCapture,
            drain:NativeAccountEntryScopeDrain,exactSlot:NativeAccountSlot) {
            worker();requirePublished();demand(matches(capture,drain,exactSlot),VaultError.INVALID)
            closeFromOwner()
        }
        /** Exactly one finish/cancel takes the existing FIRST close receipt. A
         * duplicate can never perform another seal/SQL write or key retirement. */
        internal fun finish(authorized:javax.crypto.Cipher,capture:NativeAccountEntryCloseCapture,
            drain:NativeAccountEntryScopeDrain,exactSlot:NativeAccountSlot) {
            worker();requirePublished();demand(matches(capture,drain,exactSlot),VaultError.INVALID)
            demand(authorized===cipher,VaultError.INVALID)
            root.read {
                slot.checkAccess();demand(!closeRequested.get(),VaultError.LOCKED)
                demand(settle {
                    slot.history.finishBiometricEnrollmentCaptured(slot.session,slot.account,
                        checkNotNull(enrollment),authorized,root::nativeFailure)
                    slot.checkAccess()
                },VaultError.LOCKED)
            }
        }
        companion object {
            internal fun create(slot:NativeAccountSlot,capture:NativeAccountEntryCloseCapture,
                drain:NativeAccountEntryScopeDrain):BiometricEnrollmentCaptured {
                worker();val root=slot.nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
                demand(root.matches(slot,capture,drain),VaultError.INVALID)
                return root.read {capture.producing {
                    val record=capture.reserve()
                    var pending:BiometricEnrollmentCaptured?=null
                    try {
                        slot.checkAccess()
                        val held=BiometricEnrollmentCaptured(slot,record);pending=held
                        root.registerBiometric(held)
                        root.describeBiometric(record,held)
                        val returned=slot.history.beginBiometricEnrollmentCaptured(slot.session,slot.account,
                            held::retainAlias,held::retainCipher,held::retainEnrollment,held::failedBeforeReturn)
                        demand(held.enrollment===returned,VaultError.INVALID)
                        slot.checkAccess();demand(!held.closeRequested.get(),VaultError.LOCKED)
                        held.published=true
                        held
                    } catch(original:Throwable) {
                        root.compensate(original,listOf({
                            val held=pending
                            if(held==null)record.firstClose {throw original}
                            else {held.acquiring.set(false);held.closeFromOwner()}
                            Unit
                        }))
                        throw original
                    } finally {
                        pending?.let {held->
                            held.acquiring.set(false)
                            if(held.closeRequested.get() || !held.published)held.closeFromOwner()
                        }
                    }
                }}
            }
        }
    }

    internal fun nativePort(capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain):NativeAccountEntryScopeDrain.Port {
        demand(capturedBy(capture,drain),VaultError.INVALID);return nativeRoot!!.port(this)
    }
    private fun <T> nativeRead(body:()->T):T {val held=nativeRoot;return if(held==null)body() else held.read(body)}
    val account:HistoryAccount get()=session.account
    private fun checkAccess() {
        worker();demand(!closed.get(),VaultError.LOCKED)
        demand(crypto.nativeIdentitySession()===identity,VaultError.LOCKED)
        try { identity.requireCurrent() } catch(_:IllegalStateException) { throw VaultException(VaultError.LOCKED) }
    }
    /** Native selected-key backup requires THIS Slot's code, with the Store's
     * existing global durable attempts/backoff/device policy. No no-code overload,
     * new session, account selector or legacy private-key fallback.
     * Caller keeps/wipes code; caller owns/closes the validated independent copy. */
    internal fun backupSelectedIdentity(code:CharArray):NativeAccountIdentity = nativeRead {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(root.matches(this,root.capture,root.drain),VaultError.INVALID)
        checkAccess()
        val owned=history.backupAccountIdentityVerified(session,account,code,root::nativeFailure)
        try {checkAccess();owned}
        catch(original:Throwable) {
            root.compensate(original,listOf({owned.close()}))
            throw original
        }
    }
    /** The same copy for the phone's one account without
     * an opening PIN, after the caller's native screen asked the phone's own screen lock (NativeIdentityBackupScreen). The
     * Store refuses CONFLICT unless this phone's device record opens exactly this slot. */
    internal fun backupDeviceIdentity():NativeAccountIdentity = nativeRead {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(root.matches(this,root.capture,root.drain),VaultError.INVALID)
        checkAccess()
        val owned=history.backupDeviceIdentityVerified(session,account,root::nativeFailure)
        try {checkAccess();owned}
        catch(original:Throwable) {
            root.compensate(original,listOf({owned.close()}))
            throw original
        }
    }
    /** What the recovery phrase screens open after the account's code - a 12-word
     * account's phrase, or an older account's key - as [backupSelectedIdentity] does. The caller closes it. */
    internal fun backupSelectedRecovery(code:CharArray):NativeAccountRecovery = nativeRead {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(root.matches(this,root.capture,root.drain),VaultError.INVALID)
        checkAccess()
        val owned=history.backupAccountRecoveryVerified(session,account,code,root::nativeFailure)
        try {checkAccess();owned}
        catch(original:Throwable) {
            root.compensate(original,listOf({owned.close()}))
            throw original
        }
    }
    /** The same for the phone's one account without an opening PIN, after the phone's screen lock ([backupDeviceIdentity]). */
    internal fun backupDeviceRecovery():NativeAccountRecovery = nativeRead {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(root.matches(this,root.capture,root.drain),VaultError.INVALID)
        checkAccess()
        val owned=history.backupDeviceRecoveryVerified(session,account,root::nativeFailure)
        try {checkAccess();owned}
        catch(original:Throwable) {
            root.compensate(original,listOf({owned.close()}))
            throw original
        }
    }
    /** Whether this account keeps a phrase of 12 words (nothing of it is read). */
    internal fun phraseKept():Boolean = nativeRead { checkAccess();history.accountPhraseKept(session,account) }
    /** Review P2-3: after this slot opened by its recovery phrase, a missing or dead device record is made again (Store
     * repairDevice); best effort for the caller. */
    internal fun repairDeviceAfterPhrase() = nativeRead { checkAccess();history.repairDevice(session,account) }
    /** This account's password-sealed
     * copy as kept at its first start (the caller wipes it), or null for an account made before that custody. */
    internal fun sealedCopy():ByteArray? = nativeRead { checkAccess();history.accountBackup(session,account) }
    /** Whether [password] opens this account's sealed copy to its own key; null when it keeps no copy. Off Main (the KDF).
     * Each try is a durably counted vault attempt (review P2-1): BACKOFF while paused, a right password resets the count. */
    internal fun keyPasswordOpens(password:CharArray):Boolean? = nativeRead {
        checkAccess()
        val sealed=history.accountBackup(session,account) ?: return@nativeRead null
        try {
            history.beginKeyPasswordAttempt(session,account)
            val opens=crypto.sealedOpens(sealed,password,java.util.Base64.getUrlDecoder().decode(account.account))
            if(opens) { checkAccess();history.keyPasswordSucceeded(session,account) }
            opens
        } finally { sealed.fill(0) }
    }
    /** One step of this account's kill-token registration against [remote] (the
     * server's kill_token_state): its registration and signature to send, or null when nothing is to be sent (registered,
     * or displaced by another installation). A first registration or an unfinished one is staged; a registered one is
     * only checked. */
    internal fun killTokenStep(remote:KillTokenServerState):Pair<ByteArray,ByteArray>? = nativeRead {
        checkAccess()
        val local=history.killTokenProgress(session,account)
        val progress=if(local==null || local.phase==KillTokenPhase.PREPARED || local.revision==0L) history.stageKillTokenRotation(session,account,remote)
            else history.observeKillTokenRegistration(session,account,remote)
        if(progress.phase!=KillTokenPhase.PREPARED)return@nativeRead null
        history.signPendingKillTokenRegistration(session,account) { request ->
            val signature=crypto.signDeviceIdentityForNative(com.skammessenger.ratchet.DeviceIdentitySigningRequest.ofKillToken(request,account.account,account.server),identity)
            java.util.Base64.getUrlDecoder().decode(signature)
        }
        history.signedKillTokenRegistration(session,account).let { it.registrationBytes() to it.signatureBytes() }
    }
    /** The server's answer to the registration (its new state): the journal moves on, or records the displacement. */
    internal fun killTokenObserve(remote:KillTokenServerState):KillTokenPhase = nativeRead { checkAccess();history.observeKillTokenRegistration(session,account,remote).phase }
    /** Whether a second account still fits on this phone. */
    internal fun roomForAccount():Boolean = nativeRead { checkAccess();history.roomForAccount() }
    /** Whether [code] opens this open account (read-only, counts as an attempt). */
    internal fun verifyOpenCode(code:CharArray):Boolean = nativeRead { checkAccess();history.verifyOpenCode(session,account,code) }
    /** The duress code of this account (it becomes the decoy). */
    internal fun configureDuress(code:CharArray) = nativeRead { checkAccess();history.configureDuress(session,account,code) }
    internal fun changeDuressCode(oldCode:CharArray,newCode:CharArray) = nativeRead { checkAccess();history.changeDuressCode(session,account,oldCode,newCode) }
    internal fun disableDuress(code:CharArray) = nativeRead { checkAccess();history.disableDuress(session,account,code) }
    internal fun setFailureWipe(code:CharArray,on:Boolean) = nativeRead { checkAccess();history.setFailureWipe(session,account,code,on) }
    /** «Скрыть аккаунт»'s offer - the 5th wrong code in a row erases the hidden accounts. */
    internal fun enableHiddenWipe() = nativeRead { checkAccess();history.enableHiddenWipe(session,account) }
    internal fun failureWipeOn():Boolean = nativeRead { checkAccess();history.failureWipeOn(session,account) }
    /** The hidden account's mark (see NativeHistoryStore.markHidden). */
    internal fun markHidden() = nativeRead { checkAccess();history.markHidden(session,account) }
    internal fun unmarkHidden() = nativeRead { checkAccess();history.unmarkHidden(session,account) }
    internal fun hidden():Boolean = nativeRead { checkAccess();history.accountHidden(session,account) }
    /** Whether this slot is the phone's account without an opening PIN. */
    internal fun deviceAccount():Boolean = nativeRead { checkAccess();history.deviceAccount(session,account) }
    internal fun deviceRecordAlias():String? = nativeRead { checkAccess();history.deviceRecordAlias() }

    /** Old preparation-only shortcut cannot prove return of Session/Net/SDK.
     * Keep the existing caller source-compatible but refuse BEFORE erase intent.
     * Use captureOwnedErasure, then original cleanup and commitAfterScopeReturns. */
    internal fun eraseOwnedAccount():Unit = nativeRead {
        checkAccess()
        throw VaultException(VaultError.UNAVAILABLE)
    }
    /** Capture THIS authenticated selected Slot BEFORE async cleanup. No erase,
     * close, SDK action, new authorization or other-account lookup occurs here.
     * The native caller retains this ticket through original source/use cleanup. */
    internal fun captureOwnedErasure(loan:NativeHistoryStore.EntryBorrow,preSession:Boolean=false):NativeHistoryStore.OwnedErasure = nativeRead {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(root.matches(this,loan.capture,loan.drain),VaultError.WRONG_SCOPE)
        checkAccess()
        val exact=history.captureOwnedErasure(this,loan,preSession)
        try {checkAccess();exact}
        catch(original:Throwable) {exact.close();throw original}
    }

    /** Trusted native journal actor, same exact root/capture/issuer. The arbitrary
     * use body runs outside Store unless it deliberately enters the bounded codec loan. */
    internal fun <T> withWalletPotJournalUse(use:()->T):T = nativeRead {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(root.matches(this,root.capture,root.drain),VaultError.INVALID)
        requireWalletOwner();val result=use();requireWalletOwner();result
    }
    /** Same captured selected Slot before/after the original controls read. No journal
     * fallback or wallet authorization; errors keep the existing root fault. */
    internal fun walletControlsConfigured():Boolean = withWalletPotJournalUse {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        history.walletControlsConfigured(session,account,root::nativeFailure)
    }
    /** Codec is synchronous and bounded; old frame borrowed, replacement owned by
     * Store immediately. No selectors, retry, fallback, remote lease or account drain. */
    internal fun <T> useWalletPotJournal(write:Boolean,use:(ByteArray)->Pair<ByteArray?,T>):T =
        withWalletPotJournalUse {
            val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
            history.useWalletPotJournal(session,account,write,root::nativeFailure,use)
        }

    /** Exact captured root REQUEST around catalogue reads/mutations; release and
     * revocation use the original Slot barriers, including the final owner check. */
    internal fun <T> useWalletCatalog(write:Boolean,use:(ByteArray)->Pair<ByteArray?,T>):T =
        withWalletPotJournalUse {
            val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
            history.useWalletCatalog(session,account,write,root::nativeFailure,use)
        }

    /** Existing root REQUEST surrounds the exact bounded outbox codec/Store transaction.
     * This is a native borrowed facade, not a remote authorization or physical drain. */
    internal fun <T> useWalletSignedOutbox(family:WalletControlFamily,write:Boolean,
        validate:(ByteArray)->Unit,use:(ByteArray)->Pair<ByteArray?,T>):T = withWalletPotJournalUse {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        history.useWalletSignedOutbox(session,account,family,write,root::nativeFailure,validate,use)
    }

    /** Fresh copied result stays owned through Store cleanup and the final exact
     * owner check. Failed-copy wiping finishes BEFORE this root REQUEST returns. */
    internal fun snapshotWalletSignedOutbox(family:WalletControlFamily,validate:(ByteArray)->Unit):ByteArray = nativeRead {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(root.matches(this,root.capture,root.drain),VaultError.INVALID)
        requireWalletOwner()
        var pending:ByteArray?=null
        try {
            val result=history.useWalletSignedOutbox(session,account,family,false,root::nativeFailure,validate) {raw->
                val copy=raw.copyOf();pending=copy;null to copy
            }
            requireWalletOwner();pending=null;result
        } finally {pending?.fill(0)}
    }

    /** Exact native wallet/control owner. A same-account replacement is still a new admission. */
    internal fun requireWalletOwner() {
        return nativeRead {requireWalletOwnerOwned()}
    }
    private fun requireWalletOwnerOwned() {
        checkAccess();history.requireControlAccess(session,account);checkAccess()
    }
    /** Native-only foreground handoff, scoped to this exact admission (not its account).
     * A lost or replaced identity cannot start or renew another slot's foreground window. */
    internal fun beginWalletForeground():HistoryRemoteAdmission {
        return nativeRead {beginWalletForegroundOwned()}
    }
    private fun beginWalletForegroundOwned():HistoryRemoteAdmission {
        requireWalletOwner()
        // The wallet's window keeps the account open while it pulses, up to
        // HistoryLockPolicy.WALLET_MAX_MS instead of two minutes (its lifecycle pulses only while STARTED, ends at STOP or screen off).
        val admission=history.beginRemoteAdmission(session,account,capped=false)
        try { requireWalletOwner();admission.requireCurrent();return admission }
        catch(error:Throwable) { admission.close();throw error }
    }
    /** A system picker the app itself launched on a person's tap (file, GIF, camera) is a native
     * foreground handoff of this exact admission, as the wallet's: the account stays open while that picker is in front, only
     * while its launcher pulses and at most the lock policy's two minutes. Never selectable by the page. */
    internal fun beginSystemPicker():HistoryRemoteAdmission {
        return nativeRead {beginSystemPickerOwned()}
    }
    private fun beginSystemPickerOwned():HistoryRemoteAdmission {
        checkAccess()
        val admission=history.beginRemoteAdmission(session,account)
        try { checkAccess();admission.requireCurrent();return admission }
        catch(error:Throwable) { admission.close();throw error }
    }
    internal fun <T> withWalletCiphertext(use:(NativeWalletCiphertext)->T):T {
        return nativeRead {withWalletCiphertextOwned(use)}
    }
    private fun <T> withWalletCiphertextOwned(use:(NativeWalletCiphertext)->T):T {
        requireWalletOwner()
        return history.withWalletCiphertext(session,account) { value ->
            requireWalletOwner();val result=use(value);requireWalletOwner();result
        }
    }
    /** This account's own SKAM-sealed wallet (see NativeHistoryStore.walletSeal). */
    internal fun walletPresent():Boolean = nativeRead { walletPresentOwned() }
    private fun walletPresentOwned():Boolean { requireWalletOwner();val result=history.walletPresent(session,account);requireWalletOwner();return result }
    internal fun walletSealed():Boolean = nativeRead { walletSealedOwned() }
    private fun walletSealedOwned():Boolean { requireWalletOwner();val result=history.walletSealed(session,account);requireWalletOwner();return result }
    internal fun storeSealedWallet(wallet:NativeWalletCiphertext,controls:NativeWalletControlCandidate,seal:ByteArray) =
        nativeRead { storeSealedWalletOwned(wallet,controls,seal) }
    private fun storeSealedWalletOwned(wallet:NativeWalletCiphertext,controls:NativeWalletControlCandidate,seal:ByteArray) {
        requireWalletOwner();history.storeSealedWalletCandidate(session,account,wallet,controls,seal);requireWalletOwner()
    }
    internal fun storeWalletReseal(expected:ByteArray,copy:ByteArray,seal:ByteArray) = nativeRead { storeWalletResealOwned(expected,copy,seal) }
    private fun storeWalletResealOwned(expected:ByteArray,copy:ByteArray,seal:ByteArray) {
        requireWalletOwner();history.storeWalletReseal(session,account,expected,copy,seal);requireWalletOwner()
    }
    internal fun <T> withWalletSealedEnvelope(use:(NativeWalletCiphertext)->T):T = nativeRead { withWalletSealedEnvelopeOwned(use) }
    private fun <T> withWalletSealedEnvelopeOwned(use:(NativeWalletCiphertext)->T):T {
        requireWalletOwner()
        return history.withWalletSealedEnvelope(session,account) { value -> requireWalletOwner();val result=use(value);requireWalletOwner();result }
    }
    internal fun unsealWalletWithCode(pin:CharArray):ByteArray = nativeRead { unsealWalletWithCodeOwned(pin) }
    private fun unsealWalletWithCodeOwned(pin:CharArray):ByteArray {
        requireWalletOwner();val seal=history.unsealWalletWithCode(session,account,pin)
        try { requireWalletOwner();return seal } catch(e:Throwable) { seal.fill(0);throw e }
    }
    internal fun walletFingerWrap():Pair<String,ByteArray> = nativeRead { walletFingerWrapOwned() }
    private fun walletFingerWrapOwned():Pair<String,ByteArray> {
        requireWalletOwner();val wrap=history.walletFingerWrap(session,account)
        try { requireWalletOwner();return wrap } catch(e:Throwable) { wrap.second.fill(0);throw e }
    }
    internal fun walletFingerWrapNeeded():Boolean = nativeRead { walletFingerWrapNeededOwned() }
    private fun walletFingerWrapNeededOwned():Boolean { requireWalletOwner();val r=history.walletFingerWrapNeeded(session,account);requireWalletOwner();return r }
    internal fun storeWalletFingerWrap(alias:String,wrapped:ByteArray):String? = nativeRead { storeWalletFingerWrapOwned(alias,wrapped) }
    private fun storeWalletFingerWrapOwned(alias:String,wrapped:ByteArray):String? {
        requireWalletOwner();val r=history.storeWalletFingerWrap(session,account,alias,wrapped);requireWalletOwner();return r
    }
    /** The seal after a fresh SKAM PIN or fingerprint (NativeWalletLeaseBroker checks the freshness, NativeHistoryStore.unsealWalletPresent). */
    internal fun unsealWalletPresent():ByteArray = nativeRead {
        requireWalletOwner();val seal=history.unsealWalletPresent(session,account)
        try { requireWalletOwner();seal } catch(e:Throwable) { seal.fill(0);throw e }
    }
    internal fun unsealWalletWithFinger(plain:ByteArray):ByteArray = nativeRead { unsealWalletWithFingerOwned(plain) }
    private fun unsealWalletWithFingerOwned(plain:ByteArray):ByteArray {
        requireWalletOwner();val seal=history.unsealWalletWithFinger(session,account,plain)
        try { requireWalletOwner();return seal } catch(e:Throwable) { seal.fill(0);throw e }
    }
    fun migrationProgress():HistoryMigrationProgress? {
        return nativeRead {migrationProgressOwned()}
    }
    private fun migrationProgressOwned():HistoryMigrationProgress? {
        checkAccess();val progress=history.localMigrationProgress(session,account);checkAccess();return progress
    }
    fun freshStartStatus():HistoryFreshStart? {
        return nativeRead {freshStartStatusOwned()}
    }
    private fun freshStartStatusOwned():HistoryFreshStart? {
        checkAccess();val status=history.freshStartStatus(session,account);checkAccess();return status
    }
    fun prepareFreshStart():HistoryFreshStart {
        return nativeRead {prepareFreshStartOwned()}
    }
    private fun prepareFreshStartOwned():HistoryFreshStart {
        checkAccess()
        // The session checked BEFORE the commit, without holding the vault monitor.
        // A failed preparation remains closed on this admission; code-based reopening rechecks durable policy.
        crypto.requireIdentityForNativeSlot(identity)
        try {
            val status=history.prepareFreshStart(session,account)
            checkAccess();return status
        } catch(failure:Throwable) {
            // A lost post-commit reply: the session is checked again (a revoked one is closed).
            try { if(history.freshStartStatus(session,account)!=null)crypto.requireIdentityForNativeSlot(identity) }
            catch(cleanup:Throwable) { crypto.revokeAccountForNativeSlot(identity);failure.addSuppressed(cleanup) }
            throw failure
        }
    }
    fun prepareHistoryNamespace():HistoryNamespace {
        return nativeRead {prepareHistoryNamespaceOwned()}
    }
    private fun prepareHistoryNamespaceOwned():HistoryNamespace {
        prepareFreshStart();val n=history.prepareHistoryNamespace(session,account);checkAccess();return n
    }
    fun openHistoryNamespace():HistoryNamespace {
        return nativeRead {openHistoryNamespaceOwned()}
    }
    private fun openHistoryNamespaceOwned():HistoryNamespace {
        checkAccess();val n=history.openHistoryNamespace(session,account);checkAccess();return n
    }
    /** Commit only after the exact borrowed Owner has retired its old source and the selected
     * namespace contains the original successful device/prekey publication. No disposal is granted. */
    internal fun completeV2Cutover(loan:NativeHistoryStore.EntryBorrow):HistoryFreshStart = nativeRead {
        val root=nativeRoot ?: throw VaultException(VaultError.UNAVAILABLE)
        try {
            checkAccess();loan.requireSourceRetiredFor(this)
            demand(root.matches(this,loan.capture,loan.drain),VaultError.WRONG_SCOPE)
            val namespace=history.openHistoryNamespace(session,account)
            // This identity is still the open session before any durable write.
            crypto.requireIdentityForNativeSlot(identity)
            checkAccess();loan.requireSourceRetiredFor(this)
            val status=history.completeV2Cutover(session,account,namespace)
            loan.requireSourceRetiredFor(this);checkAccess()
            history.requireV2Cutover(session,account,namespace)
            loan.requireSourceRetiredFor(this);checkAccess();status
        } catch(original:Throwable) {
            root.nativeFailure(original);throw original
        }
    }
    /** Neither VERIFIED chunks nor fresh-start preparation authorize traffic or source retirement.
     * [revoked]: the same policy for a phone another device removed (NativeHistoryStore.requireCutoverEnrollment). */
    internal fun requireV2Cutover(revoked:Boolean=false) {
        return nativeRead {requireV2CutoverOwned(revoked)}
    }
    private fun requireV2CutoverOwned(revoked:Boolean) {
        checkAccess()
        val namespace=history.openHistoryNamespace(session,account)
        history.requireV2Cutover(session,account,namespace,revoked)
        checkAccess()
    }
    override fun close() {
        nativeRoot?.let {it.closePublished(this);return}
        val receipt=nativeClose
        if(receipt!=null)receipt.firstClose {closeCaptured()} else closeOwned()
    }
    private fun closeOwned() {
        if(!closed.compareAndSet(false,true))return
        history.invalidateAccess(session)
        var failure:Throwable?=null
        // Exact identity first: callbacks only revoke atomic epochs, never wait for the vault.
        // Cleanup faults cannot leave keys loaded or prevent clearing the session's wrapped root.
        listOf<()->Unit>({ crypto.revokeAccountForNativeSlot(identity) },{ history.lockSession(session) },
            { subscription.close() },{ storeSubscription.close() }).forEach { cleanup ->
            try { cleanup() } catch(error:Throwable) {
                val previous=failure
                if(previous==null)failure=error else if(previous!==error)previous.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }
    private fun closeCaptured() {
        if(!closed.compareAndSet(false,true))return
        NativeAccountEntryCloseCapture.closeAll(listOf(
            {history.invalidateAccess(session)},{crypto.revokeAccountForNativeSlot(identity)},
            {history.lockSession(session)},{subscription.close()},{storeSubscription.close()}))
    }
    /** Native acquisition root, allocated BEFORE the selected Slot exists. The
     * immutable drain names THIS exact producer, never a current/account selector.
     * These ports cover synchronous Slot stacks only; SDK/physical providers remain
     * separate mandatory obligations. A partial this grants no external closer. */
    private class CapturedSlot(val receipt:NativeAccountEntryCloseCapture.Record,
        val history:NativeHistoryStore,val crypto:CryptoPlugin,
        val capture:NativeAccountEntryCloseCapture) {
        private val completion=NativeAccountEntryLifecycleCompletion()
        private var binding:NativeAccountEntryLifecycleCompletion.Binding?=null
        lateinit var drain:NativeAccountEntryScopeDrain;private set
        private var producer:NativeAccountEntryScopeDrain.Producer?=null
        private var session:HistorySession?=null
        private var identity:NativeIdentitySession?=null
        private var bootstrapIdentity:NativeAccountIdentity?=null
        @Volatile private var partial:NativeAccountSlot?=null
        @Volatile private var completed:NativeAccountSlot?=null
        private val codeRefusal=AtomicReference<Throwable?>(null)
        private fun noPublishedIdentity()=session==null && identity==null && bootstrapIdentity==null &&
            partial==null && completed==null && identitySubscription.get()==null && storeSubscription.get()==null
        fun codeRefused(error:Throwable) {
            demand(noPublishedIdentity() && error.suppressed.isEmpty(),VaultError.UNAVAILABLE)
            demand(codeRefusal.compareAndSet(null,error),VaultError.CONFLICT)
        }
        private fun expectedCodeRefusal(error:Throwable)=codeRefusal.get()===error &&
            noPublishedIdentity() && error.suppressed.isEmpty()
        /** A lock that stopped this open before it published anything (no session, no
         * identity, no subscription) is the ordinary end of a page open, not a lifecycle fault; its cleanup still runs and
         * any cleanup failure is still recorded. */
        fun stoppedBeforePublication(error:Throwable)=error is VaultException && error.code==VaultError.LOCKED &&
            noPublishedIdentity() && error.suppressed.isEmpty()
        fun codeRefusalReturned(error:Throwable):Boolean {
            val actual=completion.snapshot()
            return expectedCodeRefusal(error) && actual.state==NativeAccountEntryLifecycleCompletion.State.RETURNED && actual.failures.isEmpty()
        }
        private val biometricPending=AtomicReference<BiometricEnrollmentCaptured?>(null)
        private val identitySubscription=AtomicReference<CapturedSubscription?>(null)
        private val storeSubscription=AtomicReference<CapturedSubscription?>(null)
        fun initialize(waitAllowed:()->Boolean) {
            binding=completion.bind(this,history,receipt)
            drain=NativeAccountEntryScopeDrain(capture,this,waitAllowed)
            producer=drain.producer(receipt,this)
            owned(this);borrowed(history);borrowed(crypto)
        }
        /** SAME pre-authentication native loan/root issuer. Registration proves
         * issuer before metadata/auth acquisition; this never adopts a caller Slot. */
        fun initializeInScope(scope:NativeAccountEntryScopeDrain) {
            val exact=scope.producer(receipt,this)
            producer=exact;drain=scope
            binding=completion.bind(this,history,receipt)
            owned(this);borrowed(history);borrowed(crypto)
        }
        private fun ports(subject:Any):List<NativeAccountEntryScopeDrain.Port> {
            check(completion.boundTo(this,history,receipt)) {"Exact Slot root required"}
            fun observed(s:NativeAccountEntryLifecycleCompletion.Snapshot)=NativeAccountEntryScopeDrain.Observation(
                s.state==NativeAccountEntryLifecycleCompletion.State.RETURNED ||
                    s.state==NativeAccountEntryLifecycleCompletion.State.FAULTED,s.failures.toList())
            // No WRITER/SDK/physical executor evidence is manufactured here.
            return listOf(NativeAccountEntryScopeDrain.Kind.READS,NativeAccountEntryScopeDrain.Kind.LIFECYCLE).map {kind->
                drain.port(subject,this,kind,{_,ms->observed(completion.awaitReturns(ms))},{observed(completion.snapshot())})}
        }
        private fun owned(value:Any) {producer!!.owned(value,ports(value));receipt.retain(value)}
        fun bootstrap(value:NativeAccountIdentity) {
            demand(bootstrapIdentity==null,VaultError.CONFLICT)
            bootstrapIdentity=value // Exact owned native copy BEFORE any metadata/source postcheck.
            owned(value)
        }
        private fun borrowed(value:Any) {producer!!.borrowed(value);receipt.retain(value)}
        private fun ownedIn(record:NativeAccountEntryCloseCapture.Record,value:Any) {
            drain.producer(record,this).owned(value,ports(value));record.retain(value)
        }
        fun session(value:HistorySession) {
            demand(value.owner===history && (session==null || session===value),VaultError.INVALID)
            session=value // Exact native acquisition BEFORE metadata/postchecks.
            owned(value)
        }
        fun requireSession(value:HistorySession) {demand(session===value,VaultError.INVALID)}
        fun identity(value:NativeIdentitySession) {
            demand(identity==null || identity===value,VaultError.INVALID)
            identity=value;owned(value)
        }
        fun requireIdentity(value:NativeIdentitySession) {demand(identity===value,VaultError.INVALID)}
        fun bindPartial(value:NativeAccountSlot) {
            demand(partial==null && value.nativeRoot===this && value.nativeClose===receipt &&
                value.history===history && value.crypto===crypto && value.session===session && value.identity===identity,VaultError.INVALID)
            partial=value // BEFORE subsequent constructor field initializers.
            owned(value)
        }
        fun complete(value:NativeAccountSlot) {
            demand(value.nativeRoot===this && value.nativeClose===receipt && partial===value,VaultError.INVALID)
            completed=value // Constructor actually returned; exact close method is now valid.
            owned(value)
        }
        fun matches(value:NativeAccountSlot,issuer:NativeAccountEntryCloseCapture,scope:NativeAccountEntryScopeDrain)=
            completed===value && capture===issuer && drain===scope
        fun port(value:NativeAccountSlot):NativeAccountEntryScopeDrain.Port {
            demand(partial===value && value.nativeRoot===this,VaultError.INVALID)
            return ports(value).first()
        }
        fun nativeFailure(error:Throwable) {
            try {binding?.nativeFailure(error)} catch(recording:Throwable) {
                // Diagnostic insertion cannot interrupt exact independent cleanup.
                // Preserve its identity on the same original without a reciprocal edge.
                try {binding?.nativeFailure(recording)} catch(later:Throwable) {
                    if(later!==recording && !faultReaches(recording,later) && !faultReaches(later,recording))recording.addSuppressed(later)
                }
                if(recording!==error && !faultReaches(error,recording) && !faultReaches(recording,error))error.addSuppressed(recording)
            }
        }
        fun <T> produce(body:()->T):T {
            val actor=checkNotNull(binding).beginStart() ?: throw VaultException(VaultError.LOCKED)
            // Review 2026-10-13 (P2-1): a lock that stopped the open before it published anything is no fault here either.
            try {return body()} catch(error:Throwable) {if(!expectedCodeRefusal(error) && !stoppedBeforePublication(error))actor.fault(error);throw error}
            finally {try {actor.returned()} catch(error:Throwable) {nativeFailure(error);throw error}}
        }
        fun <T> read(body:()->T):T {
            val actor=checkNotNull(binding).beginRequest() ?: throw VaultException(VaultError.LOCKED)
            try {return body()} catch(error:Throwable) {error.suppressed.forEach(actor::fault);throw error}
            finally {actor.returned()}
        }
        /** Actual admitted atomic callback stays held through its return. A late
         * snapshot after fencing cannot re-enter private revocation work. Close
         * independently performs both exact revocations even if callbacks refuse. */
        fun callback(body:()->Unit) {
            val actor=checkNotNull(binding).beginRequest() ?: return
            checkNotNull(binding).fenceRequests()
            try {body()} catch(error:Throwable) {actor.fault(error);throw error}
            finally {actor.returned()}
        }
        private inner class CapturedSubscription(val record:NativeAccountEntryCloseCapture.Record):Closeable {
            private var value:Closeable?=null
            fun retain(selected:Closeable) {
                demand(value==null || value===selected,VaultError.INVALID)
                value=selected;ownedIn(record,selected)
            }
            fun requireReturned(selected:Closeable) {demand(value===selected,VaultError.INVALID)}
            override fun close() {record.firstClose {
                val actor=checkNotNull(binding).beginCleanup()
                try {value?.close()} catch(error:Throwable) {actor.fault(error);throw error}
                finally {actor.returned()}
            }}
        }
        private fun subscription(identity:Boolean,produce:((Closeable)->Unit)->Closeable):Closeable=capture.producing {
            val record=capture.reserve()
            var pending:CapturedSubscription?=null
            var actor:NativeAccountEntryLifecycleCompletion.Actor?=null
            try {
                actor=checkNotNull(binding).beginCleanup()
                val held=CapturedSubscription(record);pending=held;ownedIn(record,held)
                val returned=produce(held::retain);held.requireReturned(returned)
                val destination=if(identity)identitySubscription else storeSubscription
                demand(destination.compareAndSet(null,held),VaultError.CONFLICT)
                if(completion.snapshot().state!=NativeAccountEntryLifecycleCompletion.State.OPEN)held.close()
                held // Slot owns the wrapper, never a second raw closer.
            } catch(original:Throwable) {
                actor?.producerFault(original) // A lock that stopped the creation is no fault (points 32/33, source283).
                compensate(original,listOf({if(pending==null)record.firstClose {} else pending!!.close()}))
                throw original
            } finally {actor?.returned()}
        }
        fun registerBiometric(value:BiometricEnrollmentCaptured) {
            demand(biometricPending.compareAndSet(null,value),VaultError.CONFLICT)
        }
        fun releaseBiometric(value:BiometricEnrollmentCaptured) {biometricPending.compareAndSet(value,null)}
        fun describeBiometric(record:NativeAccountEntryCloseCapture.Record,value:BiometricEnrollmentCaptured,
            borrowed:Any?=null) {
            val exact=drain.producer(record,this)
            exact.owned(value,ports(value))
            exact.borrowed(history)
            completed?.let {exact.borrowed(it)}
            borrowed?.let {exact.borrowed(it)}
        }
        fun biometricCleanup(attempts:List<()->Unit>) {
            val actor=checkNotNull(binding).beginCleanup()
            try {closeAttempts(attempts)} catch(error:Throwable) {actor.fault(error);throw error}
            finally {actor.returned()}
        }
        fun identitySubscription(produce:((Closeable)->Unit)->Closeable)=subscription(true,produce)
        fun storeSubscription(produce:((Closeable)->Unit)->Closeable)=subscription(false,produce)
        fun closePublished(value:NativeAccountSlot) {
            demand(completed===value,VaultError.UNAVAILABLE) // Never dispose unfinished constructor metadata.
            close()
        }
        /** Exact creator's local compensation, including a partial constructor.
         * No borrowed store close/current owner lookup or executor policy change. */
        fun close() {receipt.firstClose {
            val actor=binding?.beginClose()
            check(binding==null || actor!=null) {"Lost exact Slot first closer"}
            try {closeAttempts(listOf(
                {bootstrapIdentity?.close();Unit},
                {producer?.owned(this,ports(this));receipt.retainClosing(this)},
                {partial?.let {producer?.owned(it,ports(it));receipt.retainClosing(it)};Unit},
                {completed?.closed?.set(true);Unit},
                {biometricPending.get()?.closeFromNativeOwner(this);Unit},
                {session?.let(history::invalidateAccess)},
                {identity?.let(crypto::revokeAccountForNativeSlot)},
                {session?.let(history::lockSession)},
                {identitySubscription.get()?.close();Unit},
                {storeSubscription.get()?.close();Unit}))}
            catch(error:Throwable) {actor?.fault(error);throw error}
            finally {actor?.returned()}
        }}
        private fun closeAttempts(attempts:List<()->Unit>) {
            var first:Throwable?=null
            attempts.forEach {attempt->try {attempt()} catch(error:Throwable) {
                nativeFailure(error)
                val previous=first
                if(previous==null)first=error
                else if(error!==previous && !faultReaches(previous,error) && !faultReaches(error,previous))previous.addSuppressed(error)
            }}
            first?.let {throw it}
        }
        fun compensate(original:Throwable,attempts:List<()->Unit>,faultOriginal:Boolean=true) {
            if(faultOriginal && !expectedCodeRefusal(original))nativeFailure(original)
            attempts.forEach {attempt->try {attempt()} catch(cleanup:Throwable) {
                nativeFailure(cleanup)
                if(cleanup!==original && !faultReaches(original,cleanup) && !faultReaches(cleanup,original))original.addSuppressed(cleanup)
            }}
        }
        private fun faultReaches(from:Throwable,target:Throwable):Boolean {
            val seen=java.util.IdentityHashMap<Throwable,Boolean>()
            fun visit(value:Throwable):Boolean {
                if(value===target)return true
                if(seen.put(value,true)!=null)return false
                return value.cause?.let(::visit)==true || value.suppressed.any(::visit)
            }
            return visit(from)
        }
    }

    companion object {
        /** Code selects the account with the original native attempt/KDF/device
         * policy. Caller retains its CharArray; no account hint or auth fallback. */
        internal fun openCodeOwned(history:NativeHistoryStore,crypto:CryptoPlugin,code:CharArray,
            capture:NativeAccountEntryCloseCapture,waitAllowed:()->Boolean):NativeAccountSlot {
            worker()
            return openSelectedOwned(history,crypto,capture,waitAllowed) {held->
                history.unlockCaptured(code,held::session,held::nativeFailure)
            }
        }
        /** Genuine chosen-slot system authorization; separate from code entry. */
        internal fun openBiometricOwned(history:NativeHistoryStore,crypto:CryptoPlugin,
            authorized:javax.crypto.Cipher,capture:NativeAccountEntryCloseCapture,
            waitAllowed:()->Boolean):NativeAccountSlot {
            worker()
            return openSelectedOwned(history,crypto,capture,waitAllowed) {held->
                history.unlockWithBiometricCaptured(authorized,held::session,held::nativeFailure)
            }
        }
        /** Fixed native source loan uses the original code/KDF/custody producer.
         * No current-owner/account selector or alternative auth policy. */
        internal fun openCodeOwnedInScope(history:NativeHistoryStore,crypto:CryptoPlugin,code:CharArray,
            capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain,
            codeRefused:((Throwable,Long,()->Boolean)->Unit)?=null,expectedCodeEpoch:Long?=null):NativeAccountSlot {
            worker();drain.forbidWaitFromMonitor(history);crypto.bindNativeSlotScopeWaitPolicy(drain)
            drain.requireWaitAllowed()
            return openSelectedOwned(history,crypto,capture,{drain.requireWaitAllowed();true},drain) {held->
                val refused:((Throwable,Long)->Unit)?=codeRefused?.let { report -> {error,witness ->
                    report(error,witness) {held.codeRefusalReturned(error)}
                    held.codeRefused(error)
                }}
                history.unlockCaptured(code,held::session,held::nativeFailure,refused,expectedCodeEpoch)
            }
        }
        /** First-start from the exact native source loan only. The original verified vacant Store
         * selects the position and atomically keeps its new identity under the user's confirmed CODE.
         * A lost post-commit reply must reopen that account by CODE; it never provisions again or wipes. */
        internal fun provisionNewCodeOwnedInScope(history:NativeHistoryStore,crypto:CryptoPlugin,code:CharArray,
            server:String,capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain,adding:Boolean=false,
            requireSourceCurrent:()->Unit):NativeAccountSlot {
            worker();demand(com.skammessenger.ratchet.DeviceIdentity.isServerOrigin(server),VaultError.INVALID)
            VaultFormat.code(code).fill(0)
            drain.forbidWaitFromMonitor(history);crypto.bindNativeSlotScopeWaitPolicy(drain);drain.requireWaitAllowed()
            return openSelectedOwned(history,crypto,capture,{drain.requireWaitAllowed();true},drain,lockBeforeUnlock=false) {held->
                // An added account goes beside the ones there while there is room (at most 3).
                requireSourceCurrent();demand(if(adding) history.roomForAccount() else !history.hasAccounts(),VaultError.CONFLICT)
                // Vacancy does NOT prove absence of an encrypted v1 identity. Preserve only the
                // already-authenticated exact original Crypto identity; never silently generate a replacement.
                val selected=crypto.nativeIdentitySession() ?: throw VaultException(VaultError.UNAVAILABLE)
                val material=crypto.captureAccountForNativeSlot(selected)
                try {
                    held.bootstrap(material);requireSourceCurrent()
                    demand(crypto.nativeIdentitySession()===selected,VaultError.LOCKED)
                    val account=material.useKeys {pk,_->HistoryAccount(server,com.skammessenger.ratchet.DmV2Wire.base64Url(pk))}
                    val phrase=NativePhrasePending.phraseFor(account.account)
                    try {
                        phrase?.requireIdentity(material)
                        val position=history.vacantSlot();requireSourceCurrent()
                        crypto.revokeAccountForNativeSlot(selected)
                        demand(crypto.nativeIdentitySession()==null,VaultError.LOCKED)
                        val created=history.createAccountWithIdentity(position,code,account,material,held::session,requireSourceCurrent,prepareV2=true,phrase=phrase)
                        NativePhrasePending.done(account.account)
                        keepSealedCopy(history,crypto,created,account,material)
                        held.requireSession(created);requireSourceCurrent();created
                    } finally { phrase?.close() }
                } finally {material.close()}
            }
        }
        /** Cipher must come from the genuine system-authorized selected volume.
         * This path neither starts a prompt nor substitutes code authorization. */
        internal fun openBiometricOwnedInScope(history:NativeHistoryStore,crypto:CryptoPlugin,
            authorized:javax.crypto.Cipher,capture:NativeAccountEntryCloseCapture,
            drain:NativeAccountEntryScopeDrain):NativeAccountSlot {
            worker();drain.forbidWaitFromMonitor(history);crypto.bindNativeSlotScopeWaitPolicy(drain)
            drain.requireWaitAllowed()
            return openSelectedOwned(history,crypto,capture,{drain.requireWaitAllowed();true},drain) {held->
                history.unlockWithBiometricCaptured(authorized,held::session,held::nativeFailure)
            }
        }
        /** The opening without a code from the exact
         * native source loan - the store's device record and its Keystore key select the slot; no code, prompt, account hint
         * or fallback. The same identity restore and checks as the code and the fingerprint. */
        internal fun openDeviceOwnedInScope(history:NativeHistoryStore,crypto:CryptoPlugin,
            capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain,
            deviceRefused:((Throwable,Long,()->Boolean)->Unit)?=null,expectedEpoch:Long?=null):NativeAccountSlot {
            worker();drain.forbidWaitFromMonitor(history);crypto.bindNativeSlotScopeWaitPolicy(drain)
            drain.requireWaitAllowed()
            return openSelectedOwned(history,crypto,capture,{drain.requireWaitAllowed();true},drain) {held->
                // The record's refusal is reported exactly like a wrong code's (openCodeOwnedInScope): a clean negative answer.
                val refused:((Throwable,Long)->Unit)?=deviceRefused?.let { report -> {error,witness ->
                    report(error,witness) {held.codeRefusalReturned(error)}
                    held.codeRefused(error)
                }}
                history.unlockWithDeviceCaptured(held::session,held::nativeFailure,refused,expectedEpoch)
            }
        }
        /** [provisionNewCodeOwnedInScope] without a code: the original
         * verified vacant Store selects the position and atomically keeps the new identity with its device record; the header
         * code is derived natively from that identity and never reaches the screen. A lost post-commit reply reopens by the
         * record; it never provisions again or wipes. */
        internal fun provisionNewDeviceOwnedInScope(history:NativeHistoryStore,crypto:CryptoPlugin,server:String,
            capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain,
            requireSourceCurrent:()->Unit):NativeAccountSlot {
            worker();demand(com.skammessenger.ratchet.DeviceIdentity.isServerOrigin(server),VaultError.INVALID)
            drain.forbidWaitFromMonitor(history);crypto.bindNativeSlotScopeWaitPolicy(drain);drain.requireWaitAllowed()
            return openSelectedOwned(history,crypto,capture,{drain.requireWaitAllowed();true},drain,lockBeforeUnlock=false) {held->
                requireSourceCurrent();demand(!history.hasAccounts(),VaultError.CONFLICT)
                // As the code's first start: only the already-authenticated exact original Crypto identity, never a new one.
                val selected=crypto.nativeIdentitySession() ?: throw VaultException(VaultError.UNAVAILABLE)
                val material=crypto.captureAccountForNativeSlot(selected)
                try {
                    held.bootstrap(material);requireSourceCurrent()
                    demand(crypto.nativeIdentitySession()===selected,VaultError.LOCKED)
                    val account=material.useKeys {pk,_->HistoryAccount(server,com.skammessenger.ratchet.DmV2Wire.base64Url(pk))}
                    val phrase=NativePhrasePending.phraseFor(account.account)
                    try {
                        phrase?.requireIdentity(material)
                        val position=history.vacantSlot();requireSourceCurrent()
                        crypto.revokeAccountForNativeSlot(selected)
                        demand(crypto.nativeIdentitySession()==null,VaultError.LOCKED)
                        val created=history.createDeviceAccountWithIdentity(position,account,material,held::session,requireSourceCurrent,phrase=phrase)
                        NativePhrasePending.done(account.account)
                        keepSealedCopy(history,crypto,created,account,material)
                        held.requireSession(created);requireSourceCurrent();created
                    } finally { phrase?.close() }
                } finally {material.close()}
            }
        }
        /** The
         * password-sealed copy made for exactly this key (registration or restore) goes into its new slot. Best effort: the
         * account stands without it (its phrase then asks the phone's screen lock). */
        private fun keepSealedCopy(history:NativeHistoryStore,crypto:CryptoPlugin,created:HistorySession,account:HistoryAccount,
            material:NativeAccountIdentity) {
            val sealed=material.useKeys {pk,_->crypto.takeSealedForNativeSlot(pk)} ?: return
            try { runCatching {history.storeAccountBackup(created,account,sealed)} } finally {sealed.fill(0)}
        }
        private fun openSelectedOwned(history:NativeHistoryStore,crypto:CryptoPlugin,
            capture:NativeAccountEntryCloseCapture,waitAllowed:()->Boolean,scope:NativeAccountEntryScopeDrain?=null,
            lockBeforeUnlock:Boolean=true,unlock:(CapturedSlot)->HistorySession):NativeAccountSlot =
            createOwnedCaptured(history,crypto,capture,{
                worker();!Thread.holdsLock(history) && crypto.nativeSlotWaitAllowed() && waitAllowed()
            },{held->
                if(lockBeforeUnlock)crypto.lockAccountForNativeSlot()
                val opened=unlock(held);held.requireSession(opened)
                lateinit var selected:NativeIdentitySession
                lateinit var subscription:Closeable;lateinit var storeSubscription:Closeable
                history.withAccountIdentity(opened,opened.account) {material->
                    selected=crypto.restoreAccountFromNativeSlotCaptured(material,held::identity,held::nativeFailure)
                    held.requireIdentity(selected)
                    subscription=held.identitySubscription {retain->selected.onRevokedCaptured(
                        {held.callback {history.invalidateAccess(opened)}},retain)}
                    storeSubscription=held.storeSubscription {retain->opened.onStoreLockedCaptured(
                        {held.callback {crypto.revokeAccountForNativeSlot(selected)}},retain,held::nativeFailure)}
                }
                NativeAccountSlot(history,opened,crypto,selected,subscription,storeSubscription,held.receipt,held)
            },{owner->
                if(owner.freshStartStatus()!=null)crypto.requireIdentityForNativeSlot(owner.identity)
                owner.migrationProgress();Unit
            },initialize={held->if(scope==null)held.initialize {
                worker();!Thread.holdsLock(history) && crypto.nativeSlotWaitAllowed() && waitAllowed()
            } else held.initializeInScope(scope)})
        private fun createOwnedCaptured(history:NativeHistoryStore,crypto:CryptoPlugin,
            capture:NativeAccountEntryCloseCapture,waitAllowed:()->Boolean,
            create:(CapturedSlot)->NativeAccountSlot,validate:(NativeAccountSlot)->Unit,
            allocate:(NativeAccountEntryCloseCapture.Record)->CapturedSlot={CapturedSlot(it,history,crypto,capture)},
            initialize:(CapturedSlot)->Unit={it.initialize(waitAllowed)}):NativeAccountSlot=capture.producing {
                val receipt=capture.reserve() // BEFORE root allocation, selection or any provider.
                var pending:CapturedSlot?=null
                try {
                    val held=allocate(receipt)
                    demand(held.receipt===receipt && held.history===history && held.crypto===crypto && held.capture===capture,VaultError.INVALID)
                    pending=held // Exact private creator BEFORE local compensation authority.
                    initialize(held)
                    held.produce {
                        try {val result=create(held);held.complete(result);validate(result);result}
                        catch(original:Throwable) {
                            held.compensate(original,listOf({held.close()}),faultOriginal=!held.stoppedBeforePublication(original));throw original
                        }
                    }
                } catch(original:Throwable) {
                    val held=pending
                    if(held==null) {
                        try {receipt.firstClose {throw original}} catch(cleanup:Throwable) {
                            if(cleanup!==original)original.addSuppressed(cleanup)
                        }
                    } else held.compensate(original,listOf({held.close()}),faultOriginal=!held.stoppedBeforePublication(original))
                    throw original
                }
            }

        private fun worker() { check(Looper.myLooper()!=Looper.getMainLooper()) { "Native slot work must run off the UI thread" } }
        private fun current(crypto:CryptoPlugin):NativeIdentitySession=crypto.nativeIdentitySession() ?: throw VaultException(VaultError.LOCKED)
        /** Explicit first start with an already-unlocked identity. Never replaces an occupied slot.
         * Header and key custody are one FULL commit; no old text, seed UI or wallet is consulted.
         * Consumes code on every outcome. A lost committed reply is recovered using open(code). */
        fun provision(history:NativeHistoryStore,crypto:CryptoPlugin,index:Int,code:CharArray,
                      account:HistoryAccount):NativeAccountSlot {
            var session:HistorySession?=null;var identity:NativeIdentitySession?=null
            var subscription:Closeable?=null;var storeSubscription:Closeable?=null
            var result:NativeAccountSlot?=null
            val revoked=AtomicBoolean(false);val owned=AtomicReference<HistorySession?>(null)
            try {
                worker();demand(index in 0 until VaultFormat.SLOTS,VaultError.INVALID)
                VaultFormat.code(code).fill(0) // Validate before custody capture or account/store revocation.
                val selected=current(crypto)
                demand(selected.account==account.account,VaultError.WRONG_SCOPE)
                identity=selected
                fun requireCurrent() {
                    demand(!revoked.get() && crypto.nativeIdentitySession()===selected,VaultError.LOCKED)
                    try { selected.requireCurrent() } catch(_:IllegalStateException) { throw VaultException(VaultError.LOCKED) }
                }
                subscription=selected.onRevoked { revoked.set(true);owned.get()?.let(history::invalidateAccess) }
                requireCurrent()
                crypto.captureAccountForNativeSlot(selected).use { material ->
                    val phrase=NativePhrasePending.phraseFor(account.account)
                    try {
                        phrase?.requireIdentity(material)
                        session=history.createAccountWithIdentity(index,code,account,material,
                            { owned.set(it) },::requireCurrent,phrase=phrase)
                        NativePhrasePending.done(account.account)
                    } finally { phrase?.close() }
                }
                val created=session!!
                storeSubscription=created.onStoreLocked { crypto.revokeAccountForNativeSlot(selected) }
                requireCurrent()
                result=NativeAccountSlot(history,created,crypto,selected,subscription,storeSubscription)
                result.migrationProgress();return result
            } catch(error:Throwable) {
                try {
                    if(result!=null)result.close() else identity?.let { crypto.revokeAccountForNativeSlot(it) }
                } catch(cleanup:Throwable) { if(cleanup!==error)error.addSuppressed(cleanup) }
                try { if(result==null)owned.get()?.let(history::lockSession) }
                catch(cleanup:Throwable) { if(cleanup!==error)error.addSuppressed(cleanup) }
                try { subscription?.close() } catch(cleanup:Throwable) { if(cleanup!==error)error.addSuppressed(cleanup) }
                try { storeSubscription?.close() } catch(cleanup:Throwable) { if(cleanup!==error)error.addSuppressed(cleanup) }
                throw error
            } finally { code.fill('\u0000') }
        }
        /** Captures the EXACT already-unlocked identity into an already-open slot; nothing is erased afterwards. */
        fun capture(history:NativeHistoryStore,session:HistorySession,crypto:CryptoPlugin) {
            worker();val identity=current(crypto)
            demand(identity.account==session.account.account,VaultError.WRONG_SCOPE)
            val subscription=identity.onRevoked { history.invalidateAccess(session) }
            try {
                crypto.captureAccountForNativeSlot(identity).use { history.storeAccountIdentity(session,session.account,it) }
                demand(crypto.nativeIdentitySession()===identity,VaultError.LOCKED)
            } finally { subscription.close() }
        }
        /** Code selects the slot/account. Do not consult SecureStore, LockCodeStore, a seed or a UI account hint. */
        fun open(history:NativeHistoryStore,crypto:CryptoPlugin,code:CharArray):NativeAccountSlot =
            openWith(history,crypto) { history.unlock(code) }
        /** The fingerprint of the one chosen slot (DURESS-LOCK-AND-VAULTS-SPEC §4) with the cipher its system
         * prompt authorized; the same identity restore and checks as the code. */
        fun openBiometric(history:NativeHistoryStore,crypto:CryptoPlugin,authorized:javax.crypto.Cipher):NativeAccountSlot =
            openWith(history,crypto) { history.unlockWithBiometric(authorized) }
        /** Native-only failure capture. Same unlock and access gates; no fallback.
         * Capture owns exact references before postchecks can lose them. */
        internal fun openBiometricCaptured(history:NativeHistoryStore,crypto:CryptoPlugin,
            authorized:javax.crypto.Cipher,capture:NativeAccountEntryCloseCapture):NativeAccountSlot =
            capture.producing {
                worker()
                val receipt=capture.reserve() // BEFORE lock/unlock/restore or any resource.
                receipt.retain(history);receipt.retain(crypto) // Borrowed creators: NEVER close the store.
                var session:HistorySession?=null;var identity:NativeIdentitySession?=null
                var subscription:Closeable?=null;var storeSubscription:Closeable?=null
                var result:NativeAccountSlot?=null
                try {
                    crypto.lockAccountForNativeSlot()
                    val opened=history.unlockWithBiometric(authorized);session=opened;receipt.retain(opened)
                    history.withAccountIdentity(opened,opened.account) {material->
                        val restored=crypto.restoreAccountFromNativeSlot(material)
                        identity=restored;receipt.retain(restored)
                        subscription=restored.onRevoked {history.invalidateAccess(opened)}
                        receipt.retain(subscription!!)
                        storeSubscription=opened.onStoreLocked {crypto.revokeAccountForNativeSlot(restored)}
                        receipt.retain(storeSubscription!!)
                    }
                    val owner=NativeAccountSlot(history,opened,crypto,identity!!,subscription!!,storeSubscription!!,receipt)
                    result=owner;receipt.retain(owner)
                    if(owner.freshStartStatus()!=null)crypto.requireIdentityForNativeSlot(identity!!)
                    owner.migrationProgress();owner
                } catch(error:Throwable) {
                    try {receipt.firstClose {
                        val owner=result
                        if(owner!=null)owner.closeCaptured()
                        else NativeAccountEntryCloseCapture.closeAll(listOf(
                            {session?.let(history::invalidateAccess)},
                            {identity?.let(crypto::revokeAccountForNativeSlot)},
                            {session?.let(history::lockSession)},
                            {subscription?.close()},{storeSubscription?.close()}))
                    }} catch(cleanup:Throwable) {if(cleanup!==error)error.addSuppressed(cleanup)}
                    throw error
                }
            }

        private fun openWith(history:NativeHistoryStore,crypto:CryptoPlugin,unlock:()->HistorySession):NativeAccountSlot {
            worker();crypto.lockAccountForNativeSlot()
            val session=unlock();var identity:NativeIdentitySession?=null;var subscription:Closeable?=null;var storeSubscription:Closeable?=null
            try {
                history.withAccountIdentity(session,session.account) { material ->
                    val restored=crypto.restoreAccountFromNativeSlot(material);identity=restored
                    subscription=restored.onRevoked { history.invalidateAccess(session) }
                    storeSubscription=session.onStoreLocked { crypto.revokeAccountForNativeSlot(restored) }
                }
                val result=NativeAccountSlot(history,session,crypto,identity!!,subscription!!,storeSubscription!!)
                try {
                    if(result.freshStartStatus()!=null)crypto.requireIdentityForNativeSlot(identity!!)
                    result.migrationProgress();return result
                } catch(e:Throwable) { result.close();throw e }
            } catch(e:Throwable) {
                subscription?.close();storeSubscription?.close();history.invalidateAccess(session);identity?.let { crypto.revokeAccountForNativeSlot(it) };throw e
            }
        }
    }
}
