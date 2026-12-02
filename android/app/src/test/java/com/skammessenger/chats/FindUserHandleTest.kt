package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A nickname as typed in «Найти пользователя» (NativeFindUser.handleOf, as contacts.js contactHandle). */
class FindUserHandleTest {
    @Test fun atAndHashAndCaseAreDropped() {
        assertEquals("santam",NativeFindUser.handleOf("@Santam"))
        assertEquals("bak_ster",NativeFindUser.handleOf("  #bak_ster "))
    }
    @Test fun tooShortOrForeignIsNoHandle() {
        assertNull(NativeFindUser.handleOf("@abcd"))
        assertNull(NativeFindUser.handleOf("имя_пользователя"))
        assertNull(NativeFindUser.handleOf("with space"))
        assertNull(NativeFindUser.handleOf("a".repeat(33)))
    }
    @Test fun anAccountIdIsNotAHandle() = assertNull(NativeFindUser.handleOf("Ab2pV3abcdefghijklmnopqrstuvwxyz0123456789-_A"))

    /** A QR code read on «Добавить контакт» (NativeFindUser.scanned). */
    @Test fun aProfileQrGivesItsNicknameOrId() {
        assertEquals("K7M2QX",NativeFindUser.scanned("https://app.skammessenger.com/u/#K7M2QX"))
        assertEquals("santam",NativeFindUser.scanned(" https://app.skammessenger.com/u/#@santam\n"))
    }
    @Test fun aGroupInviteQrStaysWhole() {
        val link="https://app.skammessenger.com/g/#"+"A".repeat(42)+"E"
        assertEquals(link,NativeFindUser.scanned(link))
    }
    @Test fun anyOtherCodeIsRefused() {
        assertNull(NativeFindUser.scanned("https://example.com/u/#K7M2QX"))
        assertNull(NativeFindUser.scanned("https://app.skammessenger.com/u/#ab"))
        assertNull(NativeFindUser.scanned("https://app.skammessenger.com/u/#K7M2QX?x=<script>"))
        assertNull(NativeFindUser.scanned("skam-link:1:abc"))
        assertNull(NativeFindUser.scanned("bitcoin:bc1qxyz"))
    }
}
