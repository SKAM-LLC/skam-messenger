package com.skammessenger.wallet

/** A local display label, never an account identifier or a payment destination. */
internal object WalletName {
    const val MAX_LENGTH = 60
    fun normalize(value:String):String {
        val name=value.trim()
        require(name.length in 1..MAX_LENGTH){"Название: от 1 до 60 символов"}
        require(name.none{it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' || it == '\u200e' || it == '\u200f' || it == '\u061c'}){"Название не должно содержать управляющие символы"}
        return name
    }
}
