package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/** ChatTime against the web's fmtChatTime rules (scripts/test-chat-time.mjs cases). */
class ChatTimeTest {
    private val zone=TimeZone.getTimeZone("Europe/Moscow")
    private val days=listOf("вс","пн","вт","ср","чт","пт","сб")
    private fun at(y:Int,m:Int,d:Int,h:Int,min:Int)=Calendar.getInstance(zone).apply { clear();set(y,m-1,d,h,min) }.timeInMillis
    private fun f(ts:Long,now:Long)=ChatTime.format(ts,now,zone,"вчера",days)

    @Test fun todayIsHours() = assertEquals("09:05",f(at(2026,10,19,9,5),at(2026,10,19,18,0)))
    @Test fun halfPastMidnightYesterdayIsYesterday() = assertEquals("вчера",f(at(2026,10,18,23,30),at(2026,10,19,0,30)))
    @Test fun thisWeekIsWeekday() = assertEquals("ср",f(at(2026,10,14,12,0),at(2026,10,19,12,0)))
    @Test fun olderIsDate() = assertEquals("12.10",f(at(2026,10,12,12,0),at(2026,10,19,12,0)))
    @Test fun acrossTheYear() = assertEquals("вчера",f(at(2025,12,31,22,0),at(2026,1,1,8,0)))
    @Test fun futureTodayIsHours() = assertEquals("20:00",f(at(2026,10,19,20,0),at(2026,10,19,18,0)))
    @Test fun nothingIsEmpty() = assertEquals("",f(0L,at(2026,10,19,18,0)))
}
