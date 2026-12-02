package com.skammessenger.wallet

import wallet.core.jni.CoinType
import wallet.core.jni.Derivation
import wallet.core.jni.HDWallet
import wallet.core.jni.Mnemonic

/** JNI adapter. Never expose WalletRecovery/HDWallet through the Capacitor bridge.
 * Upstream Java bindings reclaim native handles with their PhantomReference
 * finalizer. Owned byte buffers are cleared here; immediate JVM/native erasure
 * is not promised. The wallet UI uses a separate, non-exported Android process.
 */
internal object WalletNativeCore {
    private val loaded: Boolean by lazy { System.loadLibrary("TrustWalletCore"); true }
    private fun ready() { check(loaded) }
    fun create(): WalletRecovery {
        ready()
        // 256 bits of entropy straight from SecureRandom, as HDWallet(256, "") draws them,
        // without a native HDWallet that would keep the new phrase and seed until a GC reclaims it.
        val entropy = ByteArray(32).also(java.security.SecureRandom()::nextBytes)
        return try { WalletRecovery(entropy, "") } finally { entropy.fill(0) }
    }
    /** The production restore - the typed phrase as characters (never a String), decoded
     * and checksum-checked by WalletBip39; the entropy is all a wallet keeps. Wallet Core is not needed for it. */
    fun restore(words: CharArray, passphrase: String): WalletRecovery {
        val indices = WalletBip39.parse(words)
        val entropy = try { WalletBip39.entropy(indices) } finally { indices.fill(0) }
        return try { WalletRecovery(entropy, passphrase) } finally { entropy.fill(0) }
    }
    /** The word indices of this wallet's phrase, for the phrase screens (the words are WalletBip39.word); the caller wipes. */
    fun wordIndices(recovery: WalletRecovery): IntArray = recovery.useMaterial { entropy, _ -> WalletBip39.indices(entropy) }
    /** Wallet Core's own restore from a phrase String: the reference the device tests compare the production path with. */
    fun restore(words: String, passphrase: String): WalletRecovery {
        ready()
        val phrase = WalletRecoveryInput.words(words)
        require(Mnemonic.isValid(phrase)) { "Recovery phrase checksum is invalid" }
        val password = WalletRecoveryInput.passphrase(passphrase)
        val entropy = HDWallet(phrase, password).entropy()
        return try { WalletRecovery(entropy, password) } finally { entropy.fill(0) }
    }
    /** Wallet Core's own phrase String (device tests' reference); the screens use [wordIndices]. */
    fun words(recovery: WalletRecovery): String = withWallet(recovery) { it.mnemonic() }
    data class PublicAccounts(val ethereum: String, val bitcoin: String, val bitcoinTestnet: String, val tron: String, val bitcoinPublic: String)
    fun accounts(recovery: WalletRecovery): PublicAccounts = withWallet(recovery) {
        val a = PublicAccounts(it.getAddressForCoin(CoinType.ETHEREUM),
            it.getAddressForCoin(CoinType.BITCOIN),
            it.bitcoinTestnetAddress(), it.getAddressForCoin(CoinType.TRON), it.getExtendedPublicKey(wallet.core.jni.Purpose.BIP84,CoinType.BITCOIN,wallet.core.jni.HDVersion.ZPUB))
        if (it.account > 0) it.selfCheck(a)
        a
    }
    /** AnySigner.sign's exact steps (toByteArray, nativeSign, parseFrom) with the serialized
     * signing input - it holds the private key - wiped once signed. Build that input's key field with [keyField]. */
    internal fun <T : com.google.protobuf.MessageLite> signWiped(input: com.google.protobuf.MessageLite, coin: CoinType,
        parser: com.google.protobuf.Parser<T>): T {
        ready()
        val raw = input.toByteArray()
        try { return parser.parseFrom(wallet.core.java.AnySigner.nativeSign(raw, coin.value())) } finally { raw.fill(0) }
    }
    /** A private key field over the caller's array (no ByteString copy): wiping the array wipes the field. */
    internal fun keyField(key: ByteArray): com.google.protobuf.ByteString = com.google.protobuf.UnsafeByteOperations.unsafeWrap(key)
    internal fun <T> withWallet(recovery: WalletRecovery, action: (AccountWallet) -> T): T {
        ready()
        // Wallet Core takes the passphrase only as a String: this short-lived one is the only String of it (usually "").
        return recovery.useMaterial { entropy, phrase -> action(AccountWallet(HDWallet(entropy, String(phrase, Charsets.UTF_8)), recovery.account)) }
    }
    /** One phrase's wallet [account] - the standard BIP44 account
     * index, as Trust Wallet's and MetaMask's «Account 2»: m/44'/60'/n'/0/0 (Ethereum), m/44'/195'/n'/0/0 (Tron),
     * m/84'/0'/n'/… (Bitcoin). Account 0 is exactly the HDWallet's own defaults the wallet always used. */
    internal class AccountWallet(private val w: HDWallet, val account: Int) {
        init { require(account in 0..WalletRecovery.MAX_ACCOUNT) }
        fun mnemonic(): String = w.mnemonic()
        fun getKeyForCoin(coin: CoinType): wallet.core.jni.PrivateKey =
            if (account == 0) w.getKeyForCoin(coin) else w.getDerivedKey(coin, account, 0, 0)
        fun getAddressForCoin(coin: CoinType): String =
            if (account == 0) w.getAddressForCoin(coin) else coin.deriveAddress(getKeyForCoin(coin))
        /** A key by its full path (Bitcoin's change and address keys, a pot's role key): the caller's path names the account. */
        fun getKey(coin: CoinType, path: String): wallet.core.jni.PrivateKey = w.getKey(coin, path)
        fun getExtendedPublicKey(purpose: wallet.core.jni.Purpose, coin: CoinType, version: wallet.core.jni.HDVersion): String =
            if (account == 0) w.getExtendedPublicKey(purpose, coin, version)
            else w.getExtendedPublicKeyAccount(purpose, coin, Derivation.DEFAULT, version, account)
        /** A further wallet's addresses are what its signing keys give, on the standard paths (so «Account n+1» of any BIP44
         * wallet shows the same): Ethereum and Tron by their full paths, and Bitcoin's receive and change addresses from the
         * account's zpub equal to its own keys - otherwise coins received there could not be spent here. */
        fun selfCheck(a: PublicAccounts) {
            check(a.ethereum == CoinType.ETHEREUM.deriveAddress(w.getKey(CoinType.ETHEREUM, "m/44'/60'/$account'/0/0")))
            check(a.tron == CoinType.TRON.deriveAddress(w.getKey(CoinType.TRON, "m/44'/195'/$account'/0/0")))
            check(a.bitcoin == CoinType.BITCOIN.deriveAddress(w.getKey(CoinType.BITCOIN, WalletBitcoinKeys.path(0, 0, account))))
            for ((branch, index) in listOf(0 to 0, 0 to 7, 1 to 0, 1 to 3))
                check(WalletBitcoinKeys.address(a.bitcoinPublic, branch, index) ==
                    CoinType.BITCOIN.deriveAddress(w.getKey(CoinType.BITCOIN, WalletBitcoinKeys.path(branch, index, account))))
        }
        /** The testnet Bitcoin address of this account (BIP84, coin 1). */
        fun bitcoinTestnetAddress(): String =
            if (account == 0) w.getAddressDerivation(CoinType.BITCOIN, Derivation.BITCOINTESTNET)
            else wallet.core.jni.AnyAddress(w.getKey(CoinType.BITCOIN, "m/84'/1'/$account'/0/0").getPublicKeySecp256k1(true), CoinType.BITCOIN, "tb").description()
    }
}
