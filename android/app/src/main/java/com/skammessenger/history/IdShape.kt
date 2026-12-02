package com.skammessenger.history

/** The fixed shapes of ids, keys, digests and times checked on every received message,
 * without a regex. Each Regex.matches opened an ICU matcher (two mallocs, a text clone, frees) - about 5 % of the intake
 * thread on the emulator's profile. The answers are the same as the patterns named in each constant (IdShapeTest compares
 * them); the one difference is ISO, whose digits are ASCII only: ICU's \d took any decimal digit, which the vault then refused
 * to store - the wires check with ISO too, so such a card is dropped where it is read (review 2026-11-24). Immutable, shared
 * between threads. */
internal class IdShape private constructor(private val min:Int,private val max:Int,private val hex:Boolean,private val last:String?) {
    fun matches(input:CharSequence):Boolean {
        val n=input.length
        if(n<min || n>max)return false
        val body=if(last==null)n else n-1
        for(i in 0 until body) if(!(if(hex)hexChar(input[i]) else b64Char(input[i])))return false
        return last==null || last.indexOf(input[n-1])>=0
    }
    companion object {
        private fun b64Char(c:Char)=c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c=='_' || c=='-'
        private fun hexChar(c:Char)=c in '0'..'9' || c in 'a'..'f'
        /** [A-Za-z0-9_-]{count} */
        fun b64(count:Int)=IdShape(count,count,false,null)
        /** [A-Za-z0-9_-]{count}[last] */
        fun b64(count:Int,last:String)=IdShape(count+1,count+1,false,last)
        /** [A-Za-z0-9_-]{min,max} */
        fun b64(min:Int,max:Int)=IdShape(min,max,false,null)
        /** [0-9a-f]{count} */
        fun hex(count:Int)=IdShape(count,count,true,null)

        /** [A-Za-z0-9_-]{21}[AQgw]: a 16-byte id in base64url. */
        val ID_16=b64(21,"AQgw")
        /** [A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]: a 32-byte key in base64url. */
        val KEY_32=b64(42,"AEIMQUYcgkosw048")
        /** [A-Za-z0-9_-]{43} */
        val CHARS_43=b64(43)
        /** [A-Za-z0-9_-]{86}: a 64-byte signature in base64url. */
        val SIG_86=b64(86)
        /** [0-9a-f]{64}: a 32-byte digest in hex. */
        val HEX_32=hex(64)
        /** \d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z: a UTC time to the second. */
        val ISO=IsoUtc
    }
    object IsoUtc {
        fun matches(input:CharSequence):Boolean {
            if(input.length!=20)return false
            for(i in 0 until 20) {
                val c=input[i]
                val ok=when(i) { 4,7 -> c=='-'; 10 -> c=='T'; 13,16 -> c==':'; 19 -> c=='Z'; else -> c in '0'..'9' }
                if(!ok)return false
            }
            return true
        }
    }
}
