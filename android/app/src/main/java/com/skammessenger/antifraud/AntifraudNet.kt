package com.skammessenger.antifraud

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * The
 * antifraud network's text features, the same ids as the trainer's (tools/features.py): the text in
 * lower case (full Unicode mapping), ё read as е, every decimal digit as 0; words are runs of letters and decimal digits
 * (at most 200 words of at most 30 code points); for each word "w:"+word and the 3-, 4- and 5-grams of "<word>" ("c:"),
 * for each pair of neighbours "b:"+a+" "+b, and "e:" for a text without words. Each is hashed with 32-bit FNV-1a over its
 * UTF-8 bytes, modulo the bucket count.
 */
internal object AntifraudFeatures {
    const val MAX_WORDS=200
    const val MAX_WORD=30

    fun words(text:String):List<String> {
        val t=text.lowercase(Locale.ROOT)
        val out=ArrayList<String>()
        val cur=StringBuilder();var curLen=0
        fun end() { if(cur.isNotEmpty()) { out.add(cur.toString());cur.setLength(0);curLen=0 } }
        var i=0
        while(i<t.length && out.size<MAX_WORDS) {
            var cp=t.codePointAt(i);i+=Character.charCount(cp)
            val type=Character.getType(cp)
            if(cp=='ё'.code)cp='е'.code
            else if(type==Character.DECIMAL_DIGIT_NUMBER.toInt())cp='0'.code
            val part=type==Character.DECIMAL_DIGIT_NUMBER.toInt() || type==Character.UPPERCASE_LETTER.toInt() ||
                type==Character.LOWERCASE_LETTER.toInt() || type==Character.TITLECASE_LETTER.toInt() ||
                type==Character.MODIFIER_LETTER.toInt() || type==Character.OTHER_LETTER.toInt()
            if(part) { if(curLen<MAX_WORD)cur.appendCodePoint(cp);curLen++ } else end()
        }
        if(out.size<MAX_WORDS)end()
        return out
    }

    fun strings(text:String):List<String> {
        val ws=words(text)
        val out=ArrayList<String>(ws.size*12)
        for(w in ws) {
            out.add("w:$w")
            val g="<$w>";val cps=g.codePoints().toArray()
            for(n in 3..5) { if(cps.size<n)continue
                for(s in 0..cps.size-n)out.add("c:"+String(cps,s,n)) }
        }
        for(k in 0 until ws.size-1)out.add("b:"+ws[k]+" "+ws[k+1])
        if(out.isEmpty())out.add("e:")
        return out
    }

    fun fnv1a(s:String):Int {
        var h=0x811C9DC5.toInt()
        for(b in s.toByteArray(Charsets.UTF_8)) { h=h xor (b.toInt() and 0xff);h*=0x01000193 }
        return h
    }

    fun ids(text:String,buckets:Int):IntArray=strings(text).map { Integer.remainderUnsigned(fnv1a(it),buckets) }.toIntArray()
}

/** The trained network (assets/antifraud.bin, written by train2.py): the features' int8 embeddings pooled as their mean and
 * (format 2) their per-dimension maximum, a ReLU layer, one output; [score] is the probability that a message is fraud,
 * [threshold] the point from which it is shown as one. */
internal class AntifraudNet private constructor(private val pools:Int,val buckets:Int,private val dim:Int,private val hidden:Int,private val scale:Float,
    val threshold:Float,private val embed:ByteArray,private val w1:FloatArray,private val b1:FloatArray,private val w2:FloatArray,
    private val b2:Float) {
    companion object {
        fun read(input:InputStream):AntifraudNet {
            val d=DataInputStream(input.buffered())
            val magic=ByteArray(4);d.readFully(magic)
            require(String(magic,Charsets.US_ASCII)=="SKAF") { "not an antifraud model" }
            val head=ByteArray(24);d.readFully(head)
            val h=ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
            val version=h.int;val buckets=h.int;val dim=h.int;val hidden=h.int;val scale=h.float;val threshold=h.float
            require(version in 1..2 && buckets in 1..(1 shl 22) && dim in 1..256 && hidden in 1..256) { "unknown antifraud model" }
            val embed=ByteArray(buckets*dim);d.readFully(embed)
            fun floats(n:Int):FloatArray { val b=ByteArray(n*4);d.readFully(b)
                val f=FloatArray(n);ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(f);return f }
            val w1=floats(version*dim*hidden);val b1=floats(hidden);val w2=floats(hidden);val b2=floats(1)[0]
            return AntifraudNet(version,buckets,dim,hidden,scale,threshold,embed,w1,b1,w2,b2)
        }
    }

    fun score(text:String):Float=score(AntifraudFeatures.ids(text,buckets))

    fun score(ids:IntArray):Float {
        // x: the mean of the features' embeddings, then (format 2) their maximum in each dimension.
        val x=FloatArray(pools*dim)
        if(pools==2)java.util.Arrays.fill(x,dim,2*dim,Float.NEGATIVE_INFINITY)
        for(id in ids) { val o=id*dim
            for(i in 0 until dim) { val e=embed[o+i]*scale;x[i]+=e;if(pools==2 && e>x[dim+i])x[dim+i]=e } }
        val n=ids.size.coerceAtLeast(1);for(i in 0 until dim)x[i]/=n
        var logit=b2
        for(j in 0 until hidden) {
            var a=b1[j];for(i in 0 until pools*dim)a+=x[i]*w1[i*hidden+j]
            if(a>0f)logit+=a*w2[j]
        }
        return (1.0/(1.0+Math.exp(-logit.toDouble()))).toFloat()
    }

    fun fraud(text:String)=score(text)>=threshold
}
