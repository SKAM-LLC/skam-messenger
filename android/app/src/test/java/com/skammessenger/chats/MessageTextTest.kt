package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageTextTest {
    private fun shown(text:String)=MessageText.links(text).map { text.substring(it.start,it.end) to it.href }

    @Test fun trailingPunctuationStaysText() {
        assertEquals(listOf("https://a.ru/x" to "https://a.ru/x"),shown("см. https://a.ru/x."))
        assertEquals(listOf("https://a.ru/x" to "https://a.ru/x"),shown("(https://a.ru/x)"))
        assertEquals(listOf("https://a.ru/(b)" to "https://a.ru/(b)"),shown("https://a.ru/(b)!"))
    }
    @Test fun wwwAndEmail() {
        assertEquals(listOf("www.ya.ru" to "https://www.ya.ru"),shown("зайди на www.ya.ru"))
        val mail=MessageText.links("пиши a.b@mail.ru, жду")
        assertEquals(1,mail.size);assertTrue(mail[0].email);assertEquals("mailto:a.b@mail.ru",mail[0].href)
    }
    @Test fun noDottedHostNoLink() {
        assertEquals(emptyList<Pair<String,String>>(),shown("https://localhost/x"))
        assertEquals(emptyList<Pair<String,String>>(),shown("https://"))
    }
    @Test fun theHostIsTheRealOne() {
        val l=MessageText.links("https://google.com@evil.com/login")
        assertEquals("evil.com",l.single().host)
        assertEquals("a.ru",MessageText.hostOf("https://A.ru:8443/x"))
    }
    @Test fun aLetterBeforeIsNoWordBoundaryOnlyInAscii() {
        assertEquals(listOf("https://a.ru" to "https://a.ru"),shown("приветhttps://a.ru"))
        assertEquals(emptyList<Pair<String,String>>(),shown("xhttps://a.ru").filter { it.second.startsWith("http") })
    }
    @Test fun lookAlikeHostsShowTheirPunycode() {
        val l=MessageText.links("вход: https://аррle.com/login").single()
        assertTrue(l.host.startsWith("xn--"))
        assertTrue(MessageText.links("https://пример.рф").single().host.startsWith("xn--"))
        // A host IDN refuses (a letter outside its table) is no link at all.
        assertEquals(emptyList<Pair<String,String>>(),shown("https://аррӏе.com/login"))
        assertEquals("https://ya.ru",MessageText.links("HTTPS://ya.ru").single().href)
        assertEquals(emptyList<Pair<String,String>>(),shown("https://a.ru/\u202Egpj.exe"))
        assertEquals(listOf("https://a.ru" to "https://a.ru"),shown("https://a.ru\u00A0next"))
    }
    @Test fun emojiOnly() {
        assertEquals(1,MessageText.standaloneEmojiCount("😀"))
        assertEquals(3,MessageText.standaloneEmojiCount(" 😀😀😀 "))
        assertEquals(0,MessageText.standaloneEmojiCount("😀😀😀😀"))
        assertEquals(2,MessageText.standaloneEmojiCount("😀 😀"))
        assertEquals(0,MessageText.standaloneEmojiCount("hi 😀"))
        assertEquals(1,MessageText.standaloneEmojiCount("👍🏻"))
        assertEquals(1,MessageText.standaloneEmojiCount("❤️"))
        assertEquals(1,MessageText.standaloneEmojiCount("👨‍👩‍👧"))
        assertEquals(1,MessageText.standaloneEmojiCount("🇷🇺"))
        assertEquals(0,MessageText.standaloneEmojiCount("🇷"))
        assertEquals(1,MessageText.standaloneEmojiCount("1️⃣"))
        assertEquals(0,MessageText.standaloneEmojiCount("1"))
        assertEquals(0,MessageText.standaloneEmojiCount(":)"))
        assertEquals(0,MessageText.standaloneEmojiCount(""))
    }
}
