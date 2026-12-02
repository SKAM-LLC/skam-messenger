package com.skammessenger.chats

import java.util.Calendar
import java.util.TimeZone

/** The time of a chat row's last message (public/js/chat-time.js fmtChatTime, natively): today as hours, yesterday as a
 * word, this week as a weekday, older as a date. Calendar days are compared, not hours (at 00:30 a message of an hour ago
 * is yesterday's); a message from the future today (the phone's clock behind) is shown as today's. Pure: [now], the zone
 * and the words are passed in, so a test can stand at any moment. */
internal object ChatTime {
    /** The time of day as the phone shows it - 12 or 24 hours, Android's own setting -
     * in [locale]'s order («14:05», «2:05 PM»). */
    fun clock(context:android.content.Context,locale:java.util.Locale=java.util.Locale.getDefault(),zone:TimeZone=TimeZone.getDefault()):java.text.SimpleDateFormat {
        val h24=runCatching { android.text.format.DateFormat.is24HourFormat(context) }.getOrDefault(true)
        val pattern=runCatching { android.text.format.DateFormat.getBestDateTimePattern(locale,if(h24)"Hm" else "hm") }.getOrNull()
            ?: if(h24)"HH:mm" else "h:mm a"
        return java.text.SimpleDateFormat(pattern,locale).apply { timeZone=zone }
    }
    /** [days]: Sunday first, as the web's DAYS; [clock]: today's time (the phone's 12 or 24 hours, [clock]). */
    fun format(ts:Long,now:Long,zone:TimeZone,yesterday:String,days:List<String>,clock:((Long)->String)?=null):String {
        if(ts<=0L)return ""
        val d=Calendar.getInstance(zone).apply { timeInMillis=ts }
        val n=Calendar.getInstance(zone).apply { timeInMillis=now }
        fun p2(v:Int)=v.toString().padStart(2,'0')
        fun same(a:Calendar,b:Calendar)=a.get(Calendar.YEAR)==b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR)==b.get(Calendar.DAY_OF_YEAR)
        if(same(d,n))return clock?.invoke(ts) ?: (p2(d.get(Calendar.HOUR_OF_DAY))+":"+p2(d.get(Calendar.MINUTE)))
        val y=(n.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR,-1) }
        if(same(d,y))return yesterday
        fun midnight(c:Calendar)=(c.clone() as Calendar).apply { set(Calendar.HOUR_OF_DAY,0);set(Calendar.MINUTE,0);set(Calendar.SECOND,0);set(Calendar.MILLISECOND,0) }
        // Whole calendar days between the two midnights (a DST day is 23 or 25 hours: rounded).
        val daysAgo=Math.round((midnight(n).timeInMillis-midnight(d).timeInMillis)/86_400_000.0)
        if(daysAgo in 0..6 && days.size==7)return days[d.get(Calendar.DAY_OF_WEEK)-1]
        return p2(d.get(Calendar.DAY_OF_MONTH))+"."+p2(d.get(Calendar.MONTH)+1)
    }
}
