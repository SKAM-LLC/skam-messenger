package com.skammessenger.wallet

import org.json.JSONObject
import com.skammessenger.NativeTextPlugin
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import com.skammessenger.ratchet.DmChatBody
import com.skammessenger.ratchet.DmV2Wire
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

/** Gifts for a v2 account: the recipient's addresses come only from its encrypted profile card
 * (it gives them to the contacts it added), nothing about a gift reaches the server, and the record of a gift is a message
 * to the recipient kept in this account's vault — written here, in the main process, before the wallet process sends the
 * transfer. Sending needs the explicit «Подтвердить и отправить» and the phone's own confirmation in the wallet; the
 * wallet's signed operation is never sent again on its own (its history offers the same operation, never a new one). */
object WalletGiftsV2 {
    /** The open v2 account on this phone (native, never the page's word), or null. */
    @JvmStatic fun openAccount(text: NativeTextPlugin): String? =
        try { text.withWalletSlot { it.account.account } } catch (_: Exception) { null }
    /** Point 43: how a v2 wallet review names [peer] - the open account's own name for it, else the key's
     * first characters; never a label the page supplied. */
    @JvmStatic fun reviewName(text: NativeTextPlugin, owner: String, peer: String): String =
        text.walletContactName(owner, peer)?.take(80) ?: (peer.take(10) + "…")
    /** The one gift being sent: its account, recipient and one-time token, set while SKAM's wallet is open for it
     * (WalletPlugin hands the token to that activity only); [current] holds while the wallet visit that opened it does (the
     * same slot, still open, the same live lease); [kept] is the record it wrote, the only one it may write. */
    private class Armed(val owner: String, val peer: String, val token: String, val current: () -> Unit,
                        val record: (DmChatBody.Gift, String, Long) -> Unit) { @Volatile var kept: String? = null }
    private val armed = AtomicReference<Armed?>(null)
    /** Returns the opened gift's token. The record goes only into the vault of the slot [grant] leased, while its lease lives:
     * a gift opened before the account was opened again, or after its wallet visit ended, writes nothing. */
    @JvmStatic fun arm(text: NativeTextPlugin, owner: String, peer: String, grant: WalletForegroundGrant): String =
        arm(owner, peer, { grant.requireCurrent { text.withWalletSlot { it } } }) { gift, id, at -> text.prepareGift(owner, peer, gift, id, at) }
    internal fun arm(owner: String, peer: String, current: () -> Unit, record: (DmChatBody.Gift, String, Long) -> Unit): String {
        val token = DmV2Wire.base64Url(ByteArray(32).also { SecureRandom().nextBytes(it) })
        armed.set(Armed(owner, peer, token, current, record)); return token
    }
    @JvmStatic fun disarm() { armed.set(null) }
    /** Failed launch cleanup has authority over its own token only, never a successor visit. */
    @JvmStatic fun disarm(token:String?) {
        if(token==null)return
        while(true) {
            val exact=armed.get() ?: return
            if(exact.token!=token)return
            if(armed.compareAndSet(exact,null))return
        }
    }

    /** The record's id: one transfer always names one message, so a repeated request (a lost reply) adds nothing. */
    fun logicalId(asset: String, hash: String): String =
        DmV2Wire.base64Url(MessageDigest.getInstance("SHA-256").digest("SKAM-gift-v2:$asset:$hash".toByteArray(Charsets.UTF_8)).copyOf(16))

    private const val NOT_SENT = "Средства не отправлены"
    /** The wallet process's request just before it sends the transfer: {recipient, asset, address, amount, hash, createdAt,
     * token}. Returns once the record is in the vault (queued for the recipient's and this account's phones); throws
     * otherwise, and then the wallet sends nothing. Only for the opened gift's token, one transfer per opened gift (the same
     * one again is the same record); the address must be the one the recipient's newest card on this phone gives. */
    @JvmStatic fun keep(owner: String, request: JSONObject) {
        val op = armed.get() ?: error("Откройте подарок из чата заново. $NOT_SENT")
        val (fields, gift) = try {
            require(request.keys().asSequence().toSet() == setOf("recipient", "asset", "address", "amount", "hash", "createdAt", "token"))
            Triple(request.getString("recipient"), request.getLong("createdAt"), request.getString("token")) to
                DmChatBody.Gift(request.getString("asset"), request.getString("hash"), request.getString("address"), request.getString("amount"))
        } catch (_: Exception) { error("Не удалось проверить подарок. $NOT_SENT") }
        val (recipient, createdAt, token) = fields
        require(MessageDigest.isEqual(token.toByteArray(Charsets.UTF_8), op.token.toByteArray(Charsets.UTF_8))) { "Подарок открыт не на этом экране. $NOT_SENT" }
        require(op.owner == owner && recipient == op.peer) { "Подарок открыт для другого получателя. $NOT_SENT" }
        require(Math.abs(createdAt - System.currentTimeMillis()) < 10 * 60_000L) { "Проверьте дату и время на телефоне. $NOT_SENT" }
        val id = logicalId(gift.asset, gift.hash)
        op.kept?.let { require(it == id) { "Этот подарок уже записан. Откройте новый подарок из чата. $NOT_SENT" } }
        try { op.current() } catch (_: Exception) {
            error("SKAM закрылся или открыт заново, пока был открыт кошелёк. Откройте подарок из чата заново. $NOT_SENT")
        }
        try { op.record(gift, id, createdAt); op.kept = id }
        catch (e: VaultException) {
            error(when (e.code) {
                VaultError.LOCKED -> "SKAM закрылся, пока был открыт кошелёк. Откройте SKAM кодом и повторите подарок. $NOT_SENT"
                VaultError.INVALID -> "Адреса получателя изменились. Откройте подарок из чата заново. $NOT_SENT"
                VaultError.FULL -> "Освободите место на телефоне. $NOT_SENT"
                else -> "Не удалось сохранить запись о подарке. $NOT_SENT"
            })
        } catch (_: Exception) { error("Не удалось сохранить запись о подарке. Проверьте связь и повторите. $NOT_SENT") }
        // Checked again after the write: a visit that ended meanwhile may already hold the record, never a transfer.
        try { op.current() } catch (_: Exception) {
            error("SKAM закрылся, пока сохранялась запись о подарке: запись могла сохраниться. $NOT_SENT")
        }
    }
}
