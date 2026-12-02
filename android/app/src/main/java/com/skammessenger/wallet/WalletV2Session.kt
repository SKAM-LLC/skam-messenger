package com.skammessenger.wallet

import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import org.json.JSONObject
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import java.io.Closeable
import java.util.concurrent.Executor

/** A v2 account's visit to SKAM's own wallet, wallet process side (core integration handoff 2026-10-08): the main lease of the
 * exact open slot ([WalletForegroundGrant]) kept alive by NativeWalletForegroundLifecycle while this screen is in front, and
 * ONE operation. The operation's whole work — signing, the record a gift keeps in the account's vault, saving the signed
 * transfer — runs inside the recovery's use, so the lease (and with it the open vault) lasts until that work is done, not
 * only until the signature. The lease ends with the operation (its channel closes): the next operation needs a new visit
 * from SKAM, never the old recovery. No v1/global wallet file is read. */
internal class WalletV2Session private constructor(
    private val foreground: NativeWalletForegroundLifecycle, private val worker: Executor,
    /** The account's own SKAM-sealed wallet: its operations ask the SKAM PIN or fingerprint. */
    private val sealed: Boolean = false, private val confirm: WalletSkamConfirm? = null,
) : Closeable {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var started = false // Written by UI; metadata worker rechecks.

    /** False once the visit ended: the screen then says so and offers only closing. */
    fun isOpen(): Boolean = foreground.isOpen()
    /** False once the visit's one operation has begun. */
    fun available(): Boolean = !started && isOpen()

    /** What an operation's work already did before a later step failed: once something is committed the outcome is never
     * «nothing happened». [refusal]: the words of a refusal before that (the recovery's use reports only a code). */
    class Progress { @Volatile var committed: Any? = null; @Volatile var refusal: String? = null }

    /** UI. The phone's own confirmation over the slot's wallet key, then [work] on a worker with the account's recovery while
     * the lease is alive; [done] on UI exactly once, with the result, or the failure and what [work] committed before it. */
    fun <T> operate(title: String, work: (WalletRecovery, Progress) -> T, done: (Result<T>, Progress) -> Unit) {
        check(Looper.myLooper() == Looper.getMainLooper())
        val progress = Progress()
        // LOCKED: the visit ended (a cancelled confirmation ends it too); CONFLICT: its one operation was already done.
        if (!available()) { done(Result.failure(VaultException(if (!isOpen()) VaultError.LOCKED else VaultError.CONFLICT)), progress); return }
        if (sealed) { operateSealed(title, work, done); return }
        started = true
        fun finish(result: Result<T>) = main.post { done(result, progress) }
        try {
            worker.execute {
                val ready = try { foreground.prepare() } catch (e: Exception) { finish(Result.failure(e)); return@execute }
                main.post {
                    foreground.authorize(title, ready, { operation, cipher ->
                        try {
                            worker.execute { finish(runCatching { operation.use(cipher) { recovery -> work(recovery, progress).also { moveToSkam(recovery) } } }) }
                        } catch (e: Exception) { operation.close(); finish(Result.failure(e)) }
                    }, { finish(Result.failure(VaultException(VaultError.LOCKED))) })
                }
            }
        } catch (e: Exception) { finish(Result.failure(e)) }
    }

    /** Worker, inside a linked wallet's phone-confirmed operation that succeeded: its recovery sealed as a copy goes into the
     * account (2026-10-18), so the next visit asks the SKAM PIN or fingerprint instead of the phone. Best effort:
     * a refusal (no PIN, already moved) or a failure changes nothing about the operation. */
    private fun moveToSkam(recovery: WalletRecovery) {
        try {
            WalletSealedCustody.seal(recovery).use { copy ->
                // The copy must open to this very recovery before it replaces the phone's confirmation (independent review).
                val opened = WalletSealedCustody.open(copy.seal, copy.envelope)
                val same = try { val expected = recovery.encode(); try { sameBytes(opened, expected) } finally { expected.fill(0) } }
                    finally { opened.fill(0) }
                if (same) foreground.reseal(copy.envelope, copy.seal)
            }
        } catch (_: Exception) { }
    }
    private fun sameBytes(a: ByteArray, b: ByteArray) = java.security.MessageDigest.isEqual(a, b)

    /** UI. A sealed wallet's operation: this account's SKAM fingerprint when it is on (its own prompt), else or on «Ввести
     * ПИН-код» the SKAM PIN; the main process checks either and only then gives the recovery's seal key. A wrong PIN or the
     * pause after wrong ones keeps the dialog for another try; a cancelled confirmation takes nothing and keeps the visit. */
    private fun <T> operateSealed(title: String, work: (WalletRecovery, Progress) -> T, done: (Result<T>, Progress) -> Unit) {
        val confirm = confirm ?: run { done(Result.failure(VaultException(VaultError.UNAVAILABLE)), Progress()); return }
        val progress = Progress()
        started = true
        var finished = false
        lateinit var watch: Runnable
        fun end(result: Result<T>, keepVisit: Boolean) {
            if (finished) return
            finished = true; main.removeCallbacks(watch); confirm.dismiss()
            if (keepVisit) started = false
            done(result, progress)
        }
        fun finish(result: Result<T>) = main.post { end(result, false) }
        watch = Runnable { if (!finished) { if (!isOpen()) end(Result.failure(VaultException(VaultError.LOCKED)), false) else main.postDelayed(watch, 1000) } }
        main.postDelayed(watch, 1000)
        fun cancelled() { progress.refusal = "Подтверждение отменено"; end(Result.failure(VaultException(VaultError.CONFLICT)), true) }
        /** Worker: [prepare] the operation; UI: hand it to [work] on a worker. A refusal goes to [refused] on UI. */
        /** [rejected]: the worker refused the task (the visit ended) - what [prepare] would have wiped is wiped there. */
        fun run(prepare: () -> NativeWalletPrepared, refused: (NativeWalletPresenceRefused) -> Unit, rejected: () -> Unit = {}) {
            try {
                worker.execute {
                    val ready = try { prepare() }
                        catch (e: NativeWalletPresenceRefused) { main.post { if (!finished) refused(e) }; return@execute }
                        catch (e: Exception) { finish(Result.failure(e)); return@execute }
                    main.post {
                        if (finished) { ready.operation.close(); return@post }
                        confirm.dismiss()
                        // From here the operation's own result decides: its end closes the visit before that result is posted.
                        main.removeCallbacks(watch)
                        val delivered = foreground.deliverSealed(ready) { operation, cipher ->
                            try { worker.execute { finish(runCatching { operation.use(cipher) { recovery -> work(recovery, progress) } }) } }
                            catch (e: Exception) { operation.close(); finish(Result.failure(e)) }
                        }
                        if (!delivered) end(Result.failure(VaultException(VaultError.LOCKED)), false)
                    }
                }
            } catch (e: Exception) { rejected(); finish(Result.failure(e)) }
        }
        fun askPin() {
            if (finished) return
            confirm.askPin({ code ->
                run({ try { foreground.prepareSealed(code, null) } finally { code.fill(0) } }, { refusal ->
                    confirm.failed(if (refusal.code == VaultError.BACKOFF) "Слишком много попыток. Подождите и попробуйте снова." else "Неверный ПИН-код")
                }) { code.fill(0) }
            }, { cancelled() })
        }
        fun askOwn() {
            try {
            worker.execute {
                val record = try { foreground.fingerRecord() } catch (e: Exception) { finish(Result.failure(e)); return@execute }
                main.post {
                    if (finished) { record?.second?.fill(0); return@post }
                    if (record == null || !foreground.beginOwnPrompt()) { record?.second?.fill(0); askPin(); return@post }
                    val (alias, wrapped) = record
                    fun promptEnded(): Boolean { wrapped.fill(0); return foreground.endOwnPrompt().also { if (!it) end(Result.failure(VaultException(VaultError.LOCKED)), false) } }
                    confirm.finger(title, alias, { authorized ->
                        val copy = wrapped.copyOf()
                        if (!promptEnded()) { copy.fill(0); return@finger }
                        run({
                            // The account's own fingerprint key unwraps the seal key; the main process checks it is that key.
                            val seal = try { authorized.doFinal(copy) }
                                catch (_: Exception) { throw NativeWalletPresenceRefused(VaultError.LOCKED) }
                                finally { copy.fill(0) }
                            try { foreground.prepareSealed(null, seal) } finally { seal.fill(0) }
                        }, { askPin() }) { copy.fill(0) } // A refusal (not this account's seal): the PIN.
                    }, { if (promptEnded()) askPin() }, { if (promptEnded()) cancelled() })
                }
            }
            } catch (e: Exception) { finish(Result.failure(e)) }
        }
        // First the PRESENT unseal - main hands the seal over without asking
        // only within 60 s of this account's PIN or fingerprint; its refusal keeps the visit and the usual prompt follows.
        run({ foreground.prepareSealed(null, null) }, { askOwn() })
    }

    /** UI. A creation visit's one CREATE: [wallet] - sealed here, in the wallet process - goes into
     * the account's slot; [done] on UI with the result. The caller closes [wallet]. */
    fun create(wallet: WalletSealedCustody.Sealed, done: (Result<Unit>) -> Unit) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!available()) { done(Result.failure(VaultException(VaultError.LOCKED))); return }
        started = true
        try { worker.execute { val result = runCatching { foreground.create(wallet.envelope, wallet.seal, wallet.accounts) }; main.post { done(result) } } }
        catch (e: Exception) { done(Result.failure(e)) }
    }

    /** UI. A creation visit's account phrase, once - [done] on UI owns and wipes
     * the 16 bytes. Not the visit's one operation: its CREATE follows. */
    fun phrase(done: (Result<ByteArray>) -> Unit) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!available()) { done(Result.failure(VaultException(VaultError.LOCKED))); return }
        try { worker.execute { val result = runCatching { foreground.phrase() }; main.post { done(result) } } }
        catch (e: Exception) { done(Result.failure(e)) }
    }

    /** UI copies public intent before enqueue, using this exact original lifecycle.
     * An admitted native write is not cancelled; stale UI completion is refused. */
    fun catalogue(request:JSONObject,ticket:NativeWalletCatalogueLifetime.Ticket,done:(Result<JSONObject>)->Unit) {
        check(Looper.myLooper()==Looper.getMainLooper())
        if(!available()||!ticket.current()){done(Result.failure(VaultException(VaultError.LOCKED)));return}
        val body=request.toString()
        fun finish(result:Result<JSONObject>) {main.post {
            if(!available()||!ticket.current())done(Result.failure(VaultException(VaultError.LOCKED)))else done(result)
        }}
        try {worker.execute {
            val result=runCatching {
                if(!available()||!ticket.current())throw VaultException(VaultError.LOCKED)
                foreground.catalogue(JSONObject(body),ticket::current)
            }
            finish(result)
        }}catch(error:Exception){finish(Result.failure(error))}
    }
    override fun close() { confirm?.dismiss(); foreground.close() }

    companion object {
        /** UI, with the visit's lease token from SKAM's main process. */
        /** [codeKind]: the account's code kind as SKAM's page knows it ("pattern" or the PIN), only where the pad starts. */
        fun attach(activity: ComponentActivity, token: String, worker: Executor, sealed: Boolean = false, codeKind: String? = null): WalletV2Session =
            WalletV2Session(NativeWalletForegroundLifecycle.attach(activity, token), worker, sealed,
                if (sealed) WalletSkamConfirm(activity, codeKind == "pattern") else null)
        internal fun fixture(foreground: NativeWalletForegroundLifecycle, worker: Executor) = WalletV2Session(foreground, worker)
    }
}

/** The public addresses a v2 account's wallet custody keeps (PUBLIC_ACCOUNTS: the v1 public-accounts JSON captured by its
 * association), checked like the v1 dashboard's: the Bitcoin address must be the first of its own extended public key. */
internal object WalletV2Accounts {
    fun parse(json: String): WalletNativeCore.PublicAccounts {
        require(json.length <= 4096)
        val data = JSONObject(json)
        val a = WalletNativeCore.PublicAccounts(data.getString("ethereum"), data.getString("bitcoin"), data.getString("bitcoinTestnet"),
            data.getString("tron"), data.getString("bitcoinPublic"))
        WalletEthereum.address(a.ethereum); WalletTronAddress.canonical(a.tron)
        require(a.bitcoinPublic.matches(Regex("zpub[1-9A-HJ-NP-Za-km-z]{107}")))
        require(WalletBitcoinKeys.address(a.bitcoinPublic, 0, 0) == a.bitcoin)
        return a
    }
}
