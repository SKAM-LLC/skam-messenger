package com.skammessenger.wallet

import org.junit.Assert.assertEquals
import org.junit.Test

class WalletWordsTableTest {
    private val table=WalletWordsTable(
        arrayOf("Пустой ответ","Пустой ответ сети","Не хватает %1\$s","Узел сети недоступен (%1\$s)","%1\$s · %2\$s · адрес вручную","Другой","Скидка %1\$s%%",
            "Не хватает TRX: с учётом ресурсов нужно %1\$s TRX","Подарок на %1\$s","Tron · для комиссии"),
        arrayOf("Empty response","Empty network response","Not enough %1\$s","The network node is unavailable (%1\$s)","%2\$s, %1\$s (manual)","Other","Discount %1\$s%%",
            "Not enough TRX: with resources, %1\$s TRX is needed","Gift of %1\$s","Tron · for fees"))

    @Test fun exactSentences() {
        assertEquals("Empty response",table.shown("Пустой ответ"))
        assertEquals("Empty network response",table.shown("Пустой ответ сети"))
    }
    @Test fun formatsKeepTheirArgumentsInTheTargetOrder() {
        assertEquals("Not enough TRX",table.shown("Не хватает TRX"))
        assertEquals("The network node is unavailable (503)",table.shown("Узел сети недоступен (503)"))
        assertEquals("Other, Main (manual)",table.shown("Main · Другой · адрес вручную"))
        assertEquals("Discount 5%",table.shown("Скидка 5%"))
    }
    @Test fun theFormatWithMoreFixedWordsWins() {
        assertEquals("Not enough TRX: with resources, 12.5 TRX is needed",table.shown("Не хватает TRX: с учётом ресурсов нужно 12.5 TRX"))
    }
    @Test fun argumentsAreMappedOnlyAsLabels() {
        // A person's words inside an engine format stay theirs.
        assertEquals("Gift of юбилей",table.shown("Подарок на юбилей"))
        assertEquals("Not enough Tron · for fees",table.shown("Не хватает Tron · для комиссии"))
    }
    @Test fun sentencesInsideLongerTextLongestFirst() {
        assertEquals("Couldn't check: Empty network response",table.shown("Couldn't check: Пустой ответ сети"))
    }
    @Test fun labelsLeaveNamesAlone() {
        // The shared UI builder: a group or a contact named in Russian is never read as an engine sentence.
        assertEquals("Подарок на юбилей",table.label("Подарок на юбилей"))
        assertEquals("Другой",table.label("Другой"))
        assertEquals("Другой Саша",table.label("Другой Саша"))
        assertEquals("Empty network response",table.label("Пустой ответ сети"))
        assertEquals("Network: Tron · for fees",table.label("Network: Tron · для комиссии"))
    }
    @Test fun otherTextPassesUnchanged() {
        assertEquals("Ready",table.shown("Ready"))
        assertEquals("Неизвестное",table.shown("Неизвестное"))
    }
}
