package com.skammessenger.wallet

import com.skammessenger.R
import com.skammessenger.NativeTextPlugin
import com.skammessenger.history.NativeAccountSlot
import com.skammessenger.history.NativeWalletLeaseBroker
import com.skammessenger.history.NativeWalletLeaseEndpoint
import com.skammessenger.history.VaultError
import com.skammessenger.history.WalletControlFamily
import com.skammessenger.history.demand

/** A v2 account's visit to SKAM's own wallet (core integration handoff 2026-10-08), main process side: one bounded foreground
 * lease of the EXACT open slot (NativeWalletLeaseBroker.issueForeground — the wallet process keeps it alive with its pulses,
 * so the account's vault stays open while that screen is in front even with «lock immediately», for two minutes at most),
 * and the slot's own public wallet addresses for the screen. The wallet's recovery comes only from this slot's custody
 * through the lease, never from the phone's global v1 wallet. A record the visit writes in the vault (a gift) is accepted
 * only while [requireCurrent] holds: the same slot, still the open one and its owner, the same live lease. The lease is no
 * spending permission: every operation still needs the phone's own confirmation in the wallet. */
class WalletForegroundGrant private constructor(
    /** For the wallet activity only (a non-exported activity of this app): never the page. */
    val token: String,
    /** The slot's PUBLIC_ACCOUNTS (the v1 public-accounts JSON its association captured), or null when it has none. */
    val accounts: String?,
    private val slot: NativeAccountSlot, private val broker: NativeWalletLeaseBroker,
    /** The account's own SKAM-sealed wallet: its operations ask the SKAM PIN or fingerprint. */
    val sealed: Boolean = false,
    /** A creation visit: the account has no wallet yet and may create one (one CREATE, nothing else). */
    val creation: Boolean = false,
) {
    /** Worker. Throws unless the slot is still the open one ([open]) and its owner, and the lease is live and taken. */
    internal fun requireCurrent(open: () -> NativeAccountSlot) {
        demand(open() === slot, VaultError.LOCKED)
        slot.requireWalletOwner()
        broker.check(token)
    }
    /** Worker. Like [requireCurrent] for a request that needs no key (a read, a status mark, a row composed from signed
     * events) while the visit is in front, before or without its operation: the same slot, still open and its owner, the
     * same live lease (pulsed, not taken). */
    internal fun requireLive(open: () -> NativeAccountSlot) {
        demand(open() === slot, VaultError.LOCKED)
        slot.requireWalletOwner()
        broker.pulse(token)
    }
    /** Worker; idempotent. The wallet process releases it too when its visit ends. */
    fun release() { try { broker.release(token) } catch (_: Exception) { } }
    /** Worker. While SKAM's own window is still in front and the wallet process is starting (a cold start can take longer
     * than the store's three-second watchdog), the main process keeps the lease alive; once that window stops, only the
     * wallet's own pulses count. False once the lease is gone. */
    fun pulse(): Boolean = try { broker.pulse(token); true } catch (_: Exception) { false }

    /** UI handoff only: no database/key access and no new admission. The original identity must still live. */
    fun requireCurrentIdentity() { slot.identity.requireCurrent() }

    /** Borrowed metadata only. Never closes the slot; one attempt can issue only from this exact source. */
    class Captured internal constructor(slot: NativeAccountSlot) {
        private val source=java.util.concurrent.atomic.AtomicReference<NativeAccountSlot?>(slot)
        private val identity=slot.identity
        fun requireCurrentIdentity() { identity.requireCurrent() }
        fun issue():WalletForegroundGrant {
            val slot=source.getAndSet(null) ?: throw com.skammessenger.history.VaultException(VaultError.LOCKED)
            slot.requireWalletOwner()
            return issueFor(slot)
        }
        /** Worker: whether this account keeps a wallet; false means it may create one. */
        fun hasWallet():Boolean {
            val slot=source.get() ?: throw com.skammessenger.history.VaultException(VaultError.LOCKED)
            slot.requireWalletOwner();return slot.walletPresent()
        }
        /** Worker: whether this account keeps its 12-word phrase. */
        fun phraseKept():Boolean {
            val slot=source.get() ?: throw com.skammessenger.history.VaultException(VaultError.LOCKED)
            slot.requireWalletOwner();return slot.phraseKept()
        }
        /** Worker: the creation visit's grant from this exact source (it is consumed, as [issue] consumes it). */
        fun issueCreation():WalletForegroundGrant {
            val slot=source.getAndSet(null) ?: throw com.skammessenger.history.VaultException(VaultError.LOCKED)
            slot.requireWalletOwner()
            return creationFor(slot)
        }
    }

    companion object {
        /** Worker, BEFORE queueing or prompting. No SDK, lease, spending approval, or selected-slot relookup later. */
        @JvmStatic fun capture(text:NativeTextPlugin,owner:String):Captured = text.withWalletSlot {
            demand(it.account.account==owner,VaultError.WRONG_SCOPE)
            it.requireWalletOwner()
            Captured(it)
        }

        /** Worker, while the app's own window is in front (a lease begins only then). Throws when no v2 account is open, it is
         * not [owner], or it has no wallet in its custody (nothing is issued then). */
        @JvmStatic fun issue(text: NativeTextPlugin, owner: String): WalletForegroundGrant = text.withWalletSlot {
            demand(it.account.account == owner, VaultError.WRONG_SCOPE); issueFor(it)
        }
        /** The words for a refused issue. */
        @JvmStatic fun refusal(error: Exception): String = when ((error as? com.skammessenger.history.VaultException)?.code) {
            // A v2 account creates its own wallet in «Кошелёк» (there is nothing to link).
            VaultError.UNAVAILABLE -> "У этого аккаунта ещё нет кошелька. Создайте его в разделе «Кошелёк» и повторите."
            VaultError.CORRUPT -> "Не удалось прочитать кошелёк этого аккаунта. Откройте SKAM заново и повторите."
            VaultError.LOCKED, VaultError.WRONG_SCOPE, VaultError.STALE -> "Аккаунт закрылся или сменился. Откройте SKAM кодом и повторите."
            VaultError.FULL -> "Закройте открытый кошелёк и повторите."
            else -> "Не удалось открыть кошелёк этого аккаунта. Повторите."
        }
        internal fun issueFor(slot: NativeAccountSlot, broker: NativeWalletLeaseBroker = NativeWalletLeaseEndpoint.broker): WalletForegroundGrant {
            val accounts = publicAccounts(slot) // A missing custody issues nothing.
            val sealed = slot.walletSealed()
            val token = broker.issueForeground(slot)
            return WalletForegroundGrant(token, accounts, slot, broker, sealed)
        }
        internal fun creationFor(slot: NativeAccountSlot, broker: NativeWalletLeaseBroker = NativeWalletLeaseEndpoint.broker): WalletForegroundGrant =
            WalletForegroundGrant(broker.issueCreation(slot), null, slot, broker, sealed = true, creation = true)
        /** The slot's public addresses, read under its owner check; never the global wallet files. */
        private fun publicAccounts(slot: NativeAccountSlot): String? {
            slot.requireWalletOwner()
            val json = slot.history.withWalletControlFamily(slot.session, slot.account, WalletControlFamily.PUBLIC_ACCOUNTS) {
                if (it.isEmpty()) null else String(it, Charsets.UTF_8)
            }
            slot.requireWalletOwner()
            return json
        }
    }
}
