package com.skammessenger.wallet

import java.math.BigInteger

/** Pinned native registry. JS/RPC metadata cannot substitute a chain or contract.
 * Sources: developers.circle.com/stablecoins/usdc-contract-addresses,
 * tether.to/en/supported-protocols/ (verified 2026-09-22).
 */
internal enum class WalletEvmNetwork(val chainId:BigInteger,val label:String,val rpc:String,val storage:String) {
    SEPOLIA(BigInteger.valueOf(11155111),"Ethereum Sepolia","https://ethereum-sepolia-rpc.publicnode.com","sepolia"),
    ETHEREUM(BigInteger.ONE,"Ethereum","https://ethereum-rpc.publicnode.com","ethereum")
}
internal enum class WalletEvmAsset(val network:WalletEvmNetwork,val symbol:String,val decimals:Int,val contract:String?) {
    SEPOLIA_ETH(WalletEvmNetwork.SEPOLIA,"tETH",18,null),
    ETH(WalletEvmNetwork.ETHEREUM,"ETH",18,null),
    USDT_ERC20(WalletEvmNetwork.ETHEREUM,"USDT",6,"0xdAC17F958D2ee523a2206206994597C13D831ec7"),
    USDC_ERC20(WalletEvmNetwork.ETHEREUM,"USDC",6,"0xA0b86991c6218b36c1d19D4a2e9Eb0cE3606eB48"),
    SEPOLIA_USDC(WalletEvmNetwork.SEPOLIA,"tUSDC",6,"0x1c7D4B196Cb0C7B01d743Fbc6116a902379C7238");
    val isToken get()=contract!=null
    val label get()=if(isToken)"$symbol · ERC-20" else symbol
    fun amount(value:BigInteger)=WalletAmount.format(value,decimals)+" "+symbol
    fun transferData(recipient:String,amount:BigInteger):String {
        require(isToken && amount.signum()>0 && amount<=WalletAmount.UINT256_MAX)
        return "0xa9059cbb"+WalletEthereum.address(recipient).drop(2).lowercase().padStart(64,'0')+amount.toString(16).padStart(64,'0')
    }
    companion object {
        fun native(network:WalletEvmNetwork)=if(network==WalletEvmNetwork.ETHEREUM)ETH else SEPOLIA_ETH
        fun abiNumber(value:String):BigInteger {
            require(value.matches(Regex("0x[0-9a-fA-F]{64}"))){"Некорректный ответ контракта"}
            return BigInteger(value.drop(2),16)
        }
    }
}
