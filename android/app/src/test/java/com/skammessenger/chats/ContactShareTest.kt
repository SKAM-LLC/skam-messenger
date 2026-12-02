package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContactShareTest {
    @Test fun aSharedContactReadsBack() {
        val text=ContactShare.text("Анна  Ли","https://app.skammessenger.com/u/#K7M2QX")
        assertEquals("👤 Анна  Ли\nhttps://app.skammessenger.com/u/#K7M2QX",text)
        assertEquals("Анна  Ли" to "K7M2QX",ContactShare.parse(text))
    }
    @Test fun aNameIsOneLineAndShort() {
        val text=ContactShare.text("Иван\nПетров"+"x".repeat(80),"https://app.skammessenger.com/u/#ivan_p")
        assertEquals(1,text.substringBefore("\nhttps").lines().size)
        assertEquals("ivan_p",ContactShare.parse(text)?.second)
    }
    @Test fun otherTextsAreNoContacts() {
        assertNull(ContactShare.parse("https://app.skammessenger.com/u/#K7M2QX"))
        assertNull(ContactShare.parse("👤 Анна\nhttps://evil.example/u/#K7M2QX"))
        assertNull(ContactShare.parse("👤 Анна\nhttps://app.skammessenger.com/u/#K7M2QX and more"))
        assertNull(ContactShare.parse("👤 Анна\nhttps://app.skammessenger.com/u/#ab"))
        assertNull(ContactShare.parse(null))
    }
    @Test fun aProfileLinkGivesItsCode() {
        assertEquals("K7M2QX",ContactShare.code("https://app.skammessenger.com/u/#K7M2QX"))
        assertNull(ContactShare.code("https://app.skammessenger.com/g/#K7M2QX"))
        assertNull(ContactShare.code("https://app.skammessenger.com/u/#a b"))
    }
}
