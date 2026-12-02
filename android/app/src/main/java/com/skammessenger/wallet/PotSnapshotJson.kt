package com.skammessenger.wallet

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import java.io.IOException
import java.io.StringReader
import java.math.BigDecimal
import java.math.BigInteger

/** Strict legacy control-source decoding, NOT a wire builder or protocol parser.
 * Full input consumption, decoded-name uniqueness at every object, bounded depth.
 * Numeric values are not rounded through Double; signed transaction strings stay
 * exact. Unsupported/too-deep records abort capture; originals remain untouched. */
internal object PotSnapshotJson {
    private fun corrupt():Nothing=throw VaultException(VaultError.CORRUPT)
    fun parse(text:String):JSONObject=try {
        lexical(text) // Android JsonReader's strict flag still permits several non-JSON tokens.
        JsonReader(StringReader(text)).use { reader ->
        reader.isLenient=false
        val result=value(reader,0) as? JSONObject ?: corrupt()
        if(reader.peek()!=JsonToken.END_DOCUMENT)corrupt()
        result
    } } catch(_:IOException) { corrupt() } // StringReader: this is malformed JSON, not storage I/O.
    private val number=Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
    private fun whitespace(c:Char)=c==' '||c=='\t'||c=='\r'||c=='\n'
    /** Lexical guard only; JsonReader still checks structure and decoded-name uniqueness. */
    private fun lexical(text:String) {
        var at=0
        fun boundary() {
            if(at<text.length && !whitespace(text[at]) && text[at] !in ",]}")corrupt()
        }
        while(at<text.length) {
            when(val c=text[at]) {
                ' ','\t','\r','\n','{','}','[',']',':',','->at++
                '"'->{
                    at++;var closed=false
                    while(at<text.length) {
                        val next=text[at++]
                        if(next=='"') { closed=true;break }
                        if(next.code<32)corrupt()
                        if(next=='\\') {
                            if(at==text.length)corrupt()
                            when(text[at++]) {
                                '"','\\','/','b','f','n','r','t'->Unit
                                'u'->{
                                    if(text.length-at<4)corrupt()
                                    repeat(4) { if(text[at++] !in "0123456789abcdefABCDEF")corrupt() }
                                }
                                else->corrupt()
                            }
                        }
                    }
                    if(!closed)corrupt()
                }
                't','f','n'->{
                    val literal=when(c) { 't'->"true";'f'->"false";else->"null" }
                    if(!text.startsWith(literal,at))corrupt()
                    at+=literal.length;boundary()
                }
                '-',in '0'..'9'->{
                    val match=number.find(text,at) ?: corrupt()
                    if(match.range.first!=at)corrupt()
                    at=match.range.last+1;boundary()
                }
                else->corrupt()
            }
        }
    }
    private fun value(reader:JsonReader,depth:Int):Any {
        if(depth>64)corrupt()
        return when(reader.peek()) {
            JsonToken.BEGIN_OBJECT->{
                val result=JSONObject();val names=HashSet<String>();reader.beginObject()
                while(reader.hasNext()) {
                    val name=reader.nextName()
                    if(!names.add(name))corrupt()
                    result.put(name,value(reader,depth+1))
                }
                reader.endObject();result
            }
            JsonToken.BEGIN_ARRAY->{
                val result=JSONArray();reader.beginArray()
                while(reader.hasNext())result.put(value(reader,depth+1))
                reader.endArray();result
            }
            JsonToken.STRING->reader.nextString()
            JsonToken.NUMBER->{
                val number=reader.nextString()
                if(number.any { it=='.'||it=='e'||it=='E' })BigDecimal(number) else BigInteger(number)
            }
            JsonToken.BOOLEAN->reader.nextBoolean()
            JsonToken.NULL->{reader.nextNull();JSONObject.NULL}
            else->corrupt()
        }
    }
}
