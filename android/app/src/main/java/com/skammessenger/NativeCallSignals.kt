package com.skammessenger

import org.json.JSONObject
import org.json.JSONTokener

/** What the call-signal channel of a v2 account may carry: a call signal ({"call":true,"kind":…}) and nothing else, so
 * it can never become a second v1 message channel (DM-V2-CANARY-PLAN, calls in v2). */
internal object NativeCallSignals {
    /** An SDP offer with every codec and ICE line stays far below this; the server relay bounds ciphertext at 128 KiB. */
    const val MAX_CHARS=65536
    // Point 60 (2026-10-14): "restart", "restart-answer" and "restart-request" carry fresh paths of a call after a network change
    // (calls.js restartIce); without them the seal refused every one and a call never came back from a lost network.
    private val KINDS=setOf("invite","accept","reject","busy","end","rtc-ice","handled","restart","restart-answer","restart-request",
        // 2026-11-19: the person called is answering (Android asks for the microphone first).
        "answering",
        // «Пространства» (2026-10-20): a voice channel's signals (spaces/VoiceSignal, public/js/voice-channel.js).
        "voice-join","voice-leave","voice-offer","voice-answer","voice-ice")
    fun valid(text:String):Boolean {
        if(text.isEmpty() || text.length>MAX_CHARS)return false
        val tokener=JSONTokener(text)
        val value=try { tokener.nextValue() as? JSONObject } catch(_:Exception) { null } ?: return false
        if(tokener.more())return false // One JSON object, nothing after it.
        return value.opt("call")==true && (value.opt("kind") as? String) in KINDS
    }
}
