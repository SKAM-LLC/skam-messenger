package com.skammessenger.chats

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The page's account-settings.js keys and defaults as AccountUiSettings. */
class AccountUiSettingsTest {
    @Test fun defaultsWithoutSettings() {
        for(s in listOf(AccountUiSettings.of(null),AccountUiSettings.of("not json"),AccountUiSettings.of("{}"))) {
            assertTrue(s.showContent());assertTrue(s.messageSound());assertTrue(s.callSound());assertTrue(s.sendReceipts())
            assertNull(s.snoozeUntil());assertTrue(s.keepMedia());assertTrue(s.autoMedia())
            assertTrue(s.screenshots()) // Screenshots are allowed unless turned off.
            assertEquals(1.0,s.textScale(),0.0)
        }
    }
    @Test fun readsThePagesRawStrings() {
        val s=AccountUiSettings.of(JSONObject().put("sm_notif_settings","{\"showContent\":false,\"msgSound\":true}").put("sm_send_receipts","false")
            .put("sm_snooze_until","-1").put("sm_keep_media","0").put("sm_auto_media","0").put("sm_screen_protect","1").put("sm_text_scale","3").toString())
        assertFalse(s.showContent());assertTrue(s.messageSound());assertTrue(s.callSound())
        assertTrue(s.sendReceipts()) // Read receipts are always sent - an old "false" is not kept.
        assertEquals(-1L,s.snoozeUntil());assertFalse(s.keepMedia());assertFalse(s.autoMedia());assertFalse(s.screenshots());assertEquals(2.0,s.textScale(),0.0)
        assertNull(AccountUiSettings.of(JSONObject().put("sm_snooze_until","null").toString()).snoozeUntil())
        assertEquals(1761000000000L,AccountUiSettings.of(JSONObject().put("sm_snooze_until","1761000000000").toString()).snoozeUntil())
    }
    @Test fun dropsWhatThePageDoesNotKeep() {
        val s=AccountUiSettings.of(JSONObject().put("sm_lang","ru").put("other","x").put("sm_keep_media",JSONObject()).toString())
        assertEquals("ru",s.raw("sm_lang"));assertNull(s.raw("other"));assertNull(s.raw("sm_keep_media"))
    }
    @Test fun writesOnlyItsKeys() {
        assertNull(AccountUiSettings.changed("{}","unknown","1"))
        assertNull(AccountUiSettings.changed("{}","nk_group_links","{}"))
        assertEquals("0",JSONObject(AccountUiSettings.changed("{}","sm_keep_media","0")!!).getString("sm_keep_media"))
        assertEquals("1",JSONObject(AccountUiSettings.changed(null,"sm_error_reports","1")!!).getString("sm_error_reports"))
        val removed=AccountUiSettings.changed(JSONObject().put("sm_keep_media","0").toString(),"sm_keep_media",null)!!
        assertFalse(JSONObject(removed).has("sm_keep_media"))
    }
    // Review 2026-11-03: the native side's own keys (the group links' secrets, the incoming policy) survive a setting written.
    @Test fun keepsEverythingElse() {
        val links=JSONObject().put("7",JSONObject().put("secret","s"))
        val text=JSONObject().put("nk_group_links",links).put("nk_privacy",JSONObject().put("messages","all")).put("sm_lang","ru")
            .put("sm_fonts","[]").toString()
        val o=JSONObject(AccountUiSettings.changed(text,"sm_auto_media","0")!!)
        assertEquals("s",o.getJSONObject("nk_group_links").getJSONObject("7").getString("secret"))
        assertEquals("all",o.getJSONObject("nk_privacy").getString("messages"))
        assertEquals("ru",o.getString("sm_lang"));assertEquals("[]",o.getString("sm_fonts"));assertEquals("0",o.getString("sm_auto_media"))
    }
    @Test fun fontsGoFirstWhenTooBig() {
        val big="x".repeat(AccountUiSettings.MAX_BYTES)
        val text=AccountUiSettings.changed(JSONObject().put("sm_lang","ru").put("nk_privacy","p").toString(),"sm_fonts",big)!!
        val o=JSONObject(text);assertFalse(o.has("sm_fonts"));assertEquals("ru",o.getString("sm_lang"));assertEquals("p",o.getString("nk_privacy"))
    }
    @Test fun notificationChoice() {
        val n=JSONObject(AccountUiSettings.notificationChoice(null,"msgSound",false)!!)
        assertTrue(n.getBoolean("showContent"));assertFalse(n.getBoolean("msgSound"));assertTrue(n.getBoolean("callSound"))
        assertNull(AccountUiSettings.notificationChoice(null,"other",true))
        val again=JSONObject(AccountUiSettings.notificationChoice(n.toString(),"callSound",false)!!)
        assertFalse(again.getBoolean("msgSound"));assertFalse(again.getBoolean("callSound"))
        val text=AccountUiSettings.changed("{}","sm_notif_settings",again.toString())
        assertFalse(AccountUiSettings.of(text).messageSound());assertFalse(AccountUiSettings.of(text).callSound())
    }
    // group-join.js groupJoinMode / setGroupJoinMode, read and chosen natively (the page made native, step 1b).
    @Test fun groupJoinAsThePage() {
        assertEquals("auto",AccountUiSettings.groupJoinOf(null))
        assertEquals("contacts",AccountUiSettings.groupJoinOf("{\"mode\":\"contacts\",\"since\":5}"))
        assertEquals("auto",AccountUiSettings.groupJoinOf("{\"mode\":\"auto\",\"since\":0}"))
        for(bad in listOf("{\"mode\":\"invite\"}","{\"mode\":\"auto\"}","{\"mode\":\"auto\",\"since\":-1}","{\"mode\":\"auto\",\"since\":1.5}","x","[]"))
            assertEquals(bad,"invite",AccountUiSettings.groupJoinOf(bad))
        assertEquals("auto",AccountUiSettings.of(null).groupJoin())
        val raw="{\"mode\":\"contacts\",\"since\":7}"
        assertEquals(raw,AccountUiSettings.groupJoinChoice(raw,"contacts",99))
        assertEquals("invite",AccountUiSettings.groupJoinOf(AccountUiSettings.groupJoinChoice(raw,"invite",99)))
        val auto=JSONObject(AccountUiSettings.groupJoinChoice(raw,"auto",99)!!)
        assertEquals("auto",auto.getString("mode"));assertEquals(99L,auto.getLong("since"))
        assertNull(AccountUiSettings.groupJoinChoice(null,"auto",99))
    }
    @Test fun immediateKeys() {
        assertTrue(AccountUiSettings.immediate("sm_group_join"));assertTrue(AccountUiSettings.immediate("sm_send_receipts"))
        assertFalse(AccountUiSettings.immediate("sm_notif_settings"));assertFalse(AccountUiSettings.immediate("sm_text_scale"))
    }
}
