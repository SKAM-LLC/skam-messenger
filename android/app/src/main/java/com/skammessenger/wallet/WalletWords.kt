package com.skammessenger.wallet

import android.content.Context
import android.content.res.Configuration
import com.skammessenger.R
import java.util.Locale

/** Kotlin port stage 7: the wallet engine keeps its Russian sentences (the page's routes and WalletPlugin.publicWords read
 * them, and its tests check them); a native wallet screen shows them in the app's language. wallet_errors.xml holds each
 * sentence as a format whose values-ru text is the engine's own, and wx_index lists them, so reading that list in Russian
 * and in the app's language maps a sentence to this language's words (WalletWordsTable). Text in the app's own language,
 * and every text while the app speaks Russian, passes unchanged. */
internal object WalletWords {
    @Volatile private var cached:Pair<Locale,WalletWordsTable>?=null

    fun shown(context:Context,text:String?):String? = if(text==null)null else shown(context,text)
    @JvmName("shownText") fun shown(context:Context,text:String):String {
        val locale=context.resources.configuration.locales[0]
        if(locale.language=="ru" || !WalletWordsTable.russian(text))return text
        return table(context,locale).shown(text)
    }
    /** Text the shared UI builder draws (WalletUi.text and its buttons) - names and labels of people too, so only an engine
     * label passes into the app's language: a whole one, or a network label inside a line (review 2026-10-25: a group
     * «Подарок на юбилей» read «Gift of юбилей» when every text went through [shown]). */
    fun label(context:Context,text:String):String {
        val locale=context.resources.configuration.locales[0]
        if(locale.language=="ru" || !WalletWordsTable.russian(text))return text
        return table(context,locale).label(text)
    }

    private fun table(context:Context,locale:Locale):WalletWordsTable {
        cached?.let { (at,table) -> if(at==locale)return table }
        val own=context.resources.getStringArray(R.array.wx_index)
        val ru=context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale("ru")) })
            .resources.getStringArray(R.array.wx_index)
        return WalletWordsTable(ru,own).also { cached=locale to it }
    }
}

/** The Russian sentences [ru] and the same sentences in another language [own], index by index (formats with %N$s, %% for a
 * percent sign). A whole sentence maps exactly or by its format - the one with the most fixed words first (review
 * 2026-10-25: «Не хватает %1$s» took «Не хватает TRX: с учётом ресурсов нужно …») - each %N$s matched as any text and
 * mapped once more as a label («Подарок на %1$s» around an amount); a known sentence inside a longer text maps in place,
 * the longest first. [label] is the narrow mode for text that may be a person's own words. */
internal class WalletWordsTable(ru:Array<String>,own:Array<String>) {
    private class Row(val ru:String,val pattern:Regex?,val order:List<Int>,val shown:String)
    private val exact=HashMap<String,String>()
    private val formats=ArrayList<Row>()
    private val parts=ArrayList<Row>()
    private val labels:List<Row>
    init {
        for(i in ru.indices) {
            val source=ru[i];val target=own.getOrNull(i) ?: continue
            if(!TOKEN.containsMatchIn(source)) { exact[source]=target;parts+=Row(source,null,emptyList(),target);continue }
            val order=ArrayList<Int>();val pattern=StringBuilder("^");var last=0
            for(m in TOKEN.findAll(source)) {
                pattern.append(Regex.escape(source.substring(last,m.range.first)))
                if(m.value=="%%")pattern.append("%") else { order+=m.groupValues[1].toInt();pattern.append("(.+?)") }
                last=m.range.last+1
            }
            pattern.append(Regex.escape(source.substring(last))).append("$")
            formats+=Row(source,Regex(pattern.toString(),RegexOption.DOT_MATCHES_ALL),order,target)
        }
        formats.sortByDescending { TOKEN.replace(it.ru,"").length }
        parts.sortByDescending { it.ru.length }
        labels=parts.filter { it.ru.contains(" · ") }
    }

    /** A whole engine label (not a short word a name could be), or a network label («Tron · для комиссии») in a line. */
    fun label(text:String):String {
        if(!russian(text))return text
        if(text.length>=LABEL_MIN)exact[text]?.let { return it }
        var out=text
        for(row in labels)if(out.contains(row.ru))out=out.replace(row.ru,row.shown)
        return out
    }

    fun shown(text:String):String {
        if(!russian(text))return text
        exact[text]?.let { return it }
        for(row in formats) {
            val match=row.pattern!!.matchEntire(text) ?: continue
            val args=match.groupValues.drop(1).map { exact[it] ?: label(it) }
            return TOKEN.replace(row.shown) { m -> if(m.value=="%%")"%" else args.getOrElse(row.order.indexOf(m.groupValues[1].toInt())) { "" } }
        }
        var out=text
        for(row in parts)if(out.contains(row.ru))out=out.replace(row.ru,row.shown)
        return out
    }

    companion object {
        private val CYRILLIC=Regex("[А-Яа-яЁё]")
        private val TOKEN=Regex("%(\\d+)\\$[sd]|%%")
        private const val LABEL_MIN=12
        fun russian(text:String)=CYRILLIC.containsMatchIn(text)
    }
}
