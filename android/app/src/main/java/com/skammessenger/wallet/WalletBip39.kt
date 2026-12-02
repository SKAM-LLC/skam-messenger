package com.skammessenger.wallet

import java.security.MessageDigest

/** BIP39 between a wallet's entropy and its English word indices, so the recovery phrase
 * never has to be a String: Wallet Core takes a phrase only as one (HDWallet(String,String), Mnemonic.isValid). The words
 * themselves are the public standard list ([WalletBip39Words]); what is secret is the choice of them - index arrays and
 * typed characters - which the callers wipe. Typed input: ASCII letters in any case, separated by any whitespace, as
 * WalletRecoveryInput.words accepted it. The checksum is checked here, as Wallet Core's Mnemonic.isValid did. */
internal object WalletBip39 {
    private val WORDS get()=WalletBip39Words.LIST
    private val COUNTS=setOf(12,15,18,21,24)
    fun word(index:Int):String=WORDS[index]
    /** The word indices of [entropy] (16, 20, 24, 28 or 32 bytes) with its checksum; the caller wipes them. */
    fun indices(entropy:ByteArray):IntArray {
        require(entropy.size in setOf(16,20,24,28,32))
        val bits=entropy.size*8;val count=(bits+bits/32)/11
        val hash=MessageDigest.getInstance("SHA-256").digest(entropy)
        try {
            return IntArray(count) {i->
                var value=0
                for(b in 0 until 11) {val at=i*11+b;value=(value shl 1) or (if(at<bits)bit(entropy,at) else bit(hash,at-bits))}
                value
            }
        } finally { hash.fill(0) }
    }
    /** The entropy of [indices] (12, 15, 18, 21 or 24 words); IllegalArgumentException when the checksum does not match.
     * The caller wipes the result. */
    fun entropy(indices:IntArray):ByteArray {
        require(indices.size in COUNTS && indices.all {it in 0..2047}) {"Invalid recovery phrase"}
        val total=indices.size*11;val bits=total*32/33
        val entropy=ByteArray(bits/8)
        var ok=false
        try {
            for(at in 0 until bits)if(bitOf(indices,at)==1)entropy[at/8]=(entropy[at/8].toInt() or (0x80 ushr (at%8))).toByte()
            val hash=MessageDigest.getInstance("SHA-256").digest(entropy)
            try { for(at in bits until total)require(bitOf(indices,at)==bit(hash,at-bits)) {"Recovery phrase checksum is invalid"} }
            finally { hash.fill(0) }
            ok=true;return entropy
        } finally { if(!ok)entropy.fill(0) }
    }
    /** The word indices typed in [chars], read in place (no String of them); IllegalArgumentException for anything that is
     * not 12-24 known English words. The caller wipes [chars] and the result. */
    fun parse(chars:CharArray):IntArray {
        require(chars.size<=512) {"Invalid recovery phrase"}
        val found=IntArray(24);var count=0;var at=0
        try {
            while(true) {
                while(at<chars.size && chars[at].isWhitespace())at++
                if(at==chars.size)break
                val start=at
                while(at<chars.size && !chars[at].isWhitespace())at++
                require(count<24) {"Enter a valid English BIP39 recovery phrase"}
                found[count++]=lookup(chars,start,at)
            }
            require(count in COUNTS) {"Enter a valid English BIP39 recovery phrase"}
            return found.copyOf(count)
        } finally { found.fill(0) }
    }
    /** Whether the word typed in [chars] (surrounding whitespace and letter case aside) is the word at [index]. */
    fun matches(chars:CharArray,index:Int):Boolean {
        var start=0;var end=chars.size
        while(start<end && chars[start].isWhitespace())start++
        while(end>start && chars[end-1].isWhitespace())end--
        return runCatching {lookup(chars,start,end)}.getOrNull()==index
    }
    /** A typed letter as the lowercase ASCII letter it stands for, or 0: A-Z and the full-width Latin letters a CJK keyboard
     * types (the old String path's NFKD folded those too). */
    private fun fold(c:Char):Char = when(c) {
        in 'a'..'z'->c
        in 'A'..'Z'->c+32
        in '\uFF41'..'\uFF5A'->'a'+(c-'\uFF41')
        in '\uFF21'..'\uFF3A'->'a'+(c-'\uFF21')
        else->'\u0000'
    }
    /** Binary search of the sorted standard list for chars[start, end), Latin letters only, any case or width. */
    private fun lookup(chars:CharArray,start:Int,end:Int):Int {
        require(end-start in 3..8 && (start until end).all {fold(chars[it])!='\u0000'}) {"Enter a valid English BIP39 recovery phrase"}
        var low=0;var high=WORDS.size-1
        while(low<=high) {
            val mid=(low+high) ushr 1;val c=compare(WORDS[mid],chars,start,end)
            if(c==0)return mid
            if(c<0)low=mid+1 else high=mid-1
        }
        throw IllegalArgumentException("Enter a valid English BIP39 recovery phrase")
    }
    private fun compare(word:String,chars:CharArray,start:Int,end:Int):Int {
        val length=end-start
        for(i in 0 until minOf(word.length,length)) {
            val typed=fold(chars[start+i])
            if(word[i]!=typed)return word[i]-typed
        }
        return word.length-length
    }
    private fun bit(bytes:ByteArray,at:Int)=(bytes[at/8].toInt() ushr (7-at%8)) and 1
    private fun bitOf(indices:IntArray,at:Int)=(indices[at/11] ushr (10-at%11)) and 1
}
