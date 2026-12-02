package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Test

/** The same index as the web's avatarTone for the same ids (values computed with the page's own hash). */
class AvatarToneTest {
    @Test fun matchesTheWebHash() {
        assertEquals(0,AvatarTone.index(""))
        assertEquals(WEB.size,WEB.count { (id,i) -> AvatarTone.index(id)==i })
    }
    companion object {
        // node -e: for(const id of [...]){let h=0;for(const c of id)h=(h*31+c.charCodeAt(0))>>>0;console.log(id,h%6)}
        val WEB=listOf("a" to 1, "Bob" to 5, "group:42" to 3, "aCrgBqhIRXc9HnC9vqkL1njjuwePdq8fiKaq0gUsc0A" to 3, "Ника" to 3, "x".repeat(80) to 2)
    }
}
