package com.skammessenger

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The WebView plan's S4: the native start takes only the page's own device route (app.js), read from the vault's status. */
class NativeStartRouteTest {
    private fun card(signedOut:Boolean=false)=JSONObject().put("id","a1").put("name","A").put("handle","").put("signedOut",signedOut).put("device",true)
    private fun status(device:Boolean,cards:List<JSONObject>,signedOut:Any?=JSONObject.NULL)=
        JSONObject().put("failures",0).put("waitMs",0).put("biometric",false).put("device",device).put("signedOut",signedOut).put("accounts",JSONArray(cards))

    @Test fun theOneAccountWithoutACode() {
        assertTrue(NativeStartRoute.device(status(true,listOf(card()))))
        // No visible card but a device open (the page's device branch too: its hidden-only branch needs device false).
        assertTrue(NativeStartRoute.device(status(true,emptyList())))
    }
    @Test fun everythingElseIsThePagesOwn() {
        assertFalse("a code",NativeStartRoute.device(status(false,listOf(card()))))
        assertFalse("only a hidden account",NativeStartRoute.device(status(false,emptyList())))
        assertFalse("two cards: the accounts page",NativeStartRoute.device(status(true,listOf(card(),card()))))
        assertFalse("a signed-out card",NativeStartRoute.device(status(true,listOf(card(signedOut=true)))))
        assertFalse("the phone signed out",NativeStartRoute.device(status(true,listOf(card()),signedOut=JSONObject().put("id","a1"))))
        assertFalse("no device flag",NativeStartRoute.device(JSONObject().put("accounts",JSONArray())))
    }

    @Test fun thePlainCodeStart() {
        val pin=JSONObject().put("id","a1").put("name","A").put("handle","").put("signedOut",false).put("device",false)
        assertTrue(NativeStartRoute.code(status(false,listOf(pin))))
        assertFalse("the device key",NativeStartRoute.code(status(true,listOf(pin))))
        assertFalse("no visible card (none, or only a hidden one)",NativeStartRoute.code(status(false,emptyList())))
        assertFalse("two cards",NativeStartRoute.code(status(false,listOf(pin,pin))))
        assertFalse("signed out",NativeStartRoute.code(status(false,listOf(pin),signedOut=JSONObject().put("id","a1"))))
        assertTrue("the fingerprint first (S5b)",NativeStartRoute.code(status(false,listOf(pin)).put("biometric",true)))
    }
}
