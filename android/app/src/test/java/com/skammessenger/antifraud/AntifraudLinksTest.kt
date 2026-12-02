package com.skammessenger.antifraud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.skammessenger.antifraud.AntifraudLinks.Reason

class AntifraudLinksTest {
    private fun reasons(text:String)=AntifraudLinks.links(text).map { it.reason }

    @Test fun realSitesAreQuiet() {
        for(t in listOf("Оплатил на https://privatbank.ua/ok", "глянь https://www.youtube.com/watch?v=abc", "трек на novaposhta.ua",
                "https://t.me/skam_official", "docs.google.com/document/d/1", "skammessenger.com/privacy", "olx.ua/d/obyavlenie/x",
                "https://next.privat24.ua/payments", "сайт diia.gov.ua", "файл фото.jpg и отчёт.docx", "т.е. завтра",
                "toolxpert.com норм магазин"))
            assertEquals(t,emptyList<Reason>(),reasons(t))
    }

    @Test fun lookAlikesAreCaught() {
        assertEquals(listOf(Reason.LOOKALIKE),reasons("Получите выплату: privat-24-bonus.top/pay"))
        assertEquals(listOf(Reason.LOOKALIKE),reasons("https://monobank-ua.help/verify"))
        assertEquals(listOf(Reason.LOOKALIKE),reasons("nova-poshta.cash/track?id=1"))
        assertEquals(listOf(Reason.LOOKALIKE),reasons("olx-delivery.site/pay"))
        assertEquals(listOf(Reason.LOOKALIKE),reasons("https://privatbnk.com/login"))
        assertEquals("ПриватБанк",AntifraudLinks.links("privat24-online.com").single().pretends)
    }

    @Test fun disguisedHostsAreCaught() {
        assertEquals(listOf(Reason.PUNYCODE),reasons("https://xn--80ak6aa92e.com/x"))
        assertEquals(listOf(Reason.MIXED_SCRIPT),reasons("https://рrivatbank.ua/login")) // Cyrillic «р»
        assertEquals(listOf(Reason.SHORTENER),reasons("жми bit.ly/3xYz12"))
        assertEquals(listOf(Reason.IP_HOST),reasons("http://45.13.22.8/login"))
        assertEquals(listOf(Reason.APK_LINK),reasons("скачай https://get-app.site/track.apk"))
    }

    @Test fun programFiles() {
        assertTrue(AntifraudLinks.file("Фото.jpg.apk")?.reason==Reason.PROGRAM_FILE)
        assertTrue(AntifraudLinks.file("setup.EXE")?.reason==Reason.PROGRAM_FILE)
        assertNull(AntifraudLinks.file("отчёт.pdf"))
        assertNull(AntifraudLinks.file("photo.jpg"))
    }
}
