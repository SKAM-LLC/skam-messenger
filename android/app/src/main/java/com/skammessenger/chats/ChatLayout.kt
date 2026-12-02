package com.skammessenger.chats

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** How a chat's messages are laid out (public/js/messages.js renderMessages and message-presentation.js dayLabel,
 * natively): one day label per calendar day, and series - messages in a row from the same sender, both plain messages
 * (no call), within 5 minutes and on the same day; a series rounds only its outer corners. In arrival order (V2) a message
 * dated earlier by its sender's clock stays under the day already shown: the day only moves forward. Pure. */
internal object ChatLayout {
    sealed class Placed<out T> {
        data class Day(val key:String,val label:String):Placed<Nothing>()
        data class Item<T>(val value:T,val seriesStart:Boolean,var seriesEnd:Boolean):Placed<T>()
    }
    private const val SERIES_MS=5*60*1000L

    fun dayKey(ts:Long,zone:TimeZone):String {
        val c=Calendar.getInstance(zone).apply { timeInMillis=ts }
        return "${c.get(Calendar.YEAR)}-${c.get(Calendar.MONTH)}-${c.get(Calendar.DAY_OF_MONTH)}"
    }
    /** «Сегодня», «Вчера», or the date («19 октября», with the year when it is not this year). [patterns]: the language's own
     * day-and-month and day-month-year patterns («28. Oktober», «28 de octubre», «október 28.»; the web's Intl does the same);
     * without them «d MMMM». */
    fun dayLabel(ts:Long,now:Long,zone:TimeZone,today:String,yesterday:String,locale:Locale,patterns:Pair<String,String>?=null):String {
        val y=Calendar.getInstance(zone).apply { timeInMillis=now;add(Calendar.DAY_OF_YEAR,-1) }
        return when(dayKey(ts,zone)) {
            dayKey(now,zone) -> today
            dayKey(y.timeInMillis,zone) -> yesterday
            else -> {
                val sameYear=Calendar.getInstance(zone).apply { timeInMillis=ts }.get(Calendar.YEAR)==Calendar.getInstance(zone).apply { timeInMillis=now }.get(Calendar.YEAR)
                val pattern=if(sameYear)patterns?.first ?: "d MMMM" else patterns?.second ?: "d MMMM yyyy"
                SimpleDateFormat(pattern,locale).apply { timeZone=zone }.format(Date(ts))
            }
        }
    }
    /** [items] in display order; [plain]: a message that can join a series (not a call, a gift or a pot event). */
    fun <T> place(items:List<T>,ts:(T)->Long,sender:(T)->String,plain:(T)->Boolean,arrival:Boolean,
                  label:(Long)->String,zone:TimeZone):List<Placed<T>> {
        val out=ArrayList<Placed<T>>()
        var previousDay="";var dayTs=Long.MIN_VALUE
        var previous:T?=null;var previousItem:Placed.Item<T>?=null
        for(m in items) {
            dayTs=if(arrival)maxOf(dayTs,ts(m)) else ts(m)
            val day=dayKey(dayTs,zone)
            if(day!=previousDay)out.add(Placed.Day(day,label(dayTs)))
            val p=previous
            val same=p!=null && plain(m) && plain(p) && day==previousDay && sender(m)==sender(p) && ts(m)>=ts(p) && ts(m)-ts(p)<SERIES_MS
            if(same)previousItem?.seriesEnd=false
            val item=Placed.Item(m,!same,true)
            out.add(item)
            previousDay=day
            if(plain(m)) { previous=m;previousItem=item } else { previous=null;previousItem=null }
        }
        return out
    }
}
