package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** ChatLayout against the web rules: day labels, series within 5 minutes from one sender, arrival order. */
class ChatLayoutTest {
    private val zone=TimeZone.getTimeZone("Europe/Moscow")
    private fun at(d:Int,h:Int,m:Int,y:Int=2026)=Calendar.getInstance(zone).apply { clear();set(y,9,d,h,m) }.timeInMillis
    private data class M(val id:String,val from:String,val ts:Long,val plain:Boolean=true)
    private fun place(list:List<M>,arrival:Boolean=true)=ChatLayout.place(list,{it.ts},{it.from},{it.plain},arrival,{"day"},zone)
        .joinToString(" ") { when(it) { is ChatLayout.Placed.Day -> "|"; is ChatLayout.Placed.Item -> it.value.id+(if(it.seriesStart)"<" else "")+(if(it.seriesEnd)">" else "") } }

    @Test fun seriesWithinFiveMinutes() = assertEquals("| a<> b< c> d<>",
        place(listOf(M("a","x",at(19,10,0)),M("b","y",at(19,10,1)),M("c","y",at(19,10,4)),M("d","y",at(19,10,10)))))
    @Test fun aCallBreaksTheSeries() = assertEquals("| a<> b<> c<>",
        place(listOf(M("a","x",at(19,10,0)),M("b","x",at(19,10,1),plain=false),M("c","x",at(19,10,2)))))
    @Test fun newDayNewLabel() = assertEquals("| a<> | b<>", place(listOf(M("a","x",at(18,23,58)),M("b","x",at(19,0,1)))))
    @Test fun arrivalKeepsTheDay() = assertEquals("| a<> b<>", place(listOf(M("a","x",at(19,10,0)),M("b","y",at(18,9,0)))))
    @Test fun labels() {
        val now=at(19,12,0);val ru=Locale.forLanguageTag("ru")
        assertEquals("Сегодня",ChatLayout.dayLabel(at(19,1,0),now,zone,"Сегодня","Вчера",ru))
        assertEquals("Вчера",ChatLayout.dayLabel(at(18,23,0),now,zone,"Сегодня","Вчера",ru))
        assertEquals("12 октября",ChatLayout.dayLabel(at(12,9,0),now,zone,"Сегодня","Вчера",ru))
        assertEquals("12 октября 2025",ChatLayout.dayLabel(at(12,9,0,2025),now,zone,"Сегодня","Вчера",ru))
    }
    @Test fun labelsInTheLanguagesOwnOrder() {
        val now=at(19,12,0);val de=Locale.GERMAN;val de2=("d. MMMM" to "d. MMMM y")
        assertEquals("12. Oktober",ChatLayout.dayLabel(at(12,9,0),now,zone,"Heute","Gestern",de,de2))
        assertEquals("12. Oktober 2025",ChatLayout.dayLabel(at(12,9,0,2025),now,zone,"Heute","Gestern",de,de2))
        assertEquals("Heute",ChatLayout.dayLabel(at(19,1,0),now,zone,"Heute","Gestern",de,de2))
    }
}
