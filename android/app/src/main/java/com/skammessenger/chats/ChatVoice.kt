package com.skammessenger.chats

import kotlin.math.sqrt

/** A recorded voice message's limits and bars (the page's MAX_VOICE_MS and analyzeVoice, natively). Pure. */
internal object ChatVoice {
    const val MAX_MS=5*60*1000
    /** A recorder peak (0..32767) below which a recording counts as quiet: speech close to the phone peaks well above it. */
    const val QUIET=3000
    /** The peak a live bar is full at while recording: a fixed scale, so a bar keeps its height as the take goes on. */
    private const val LIVE_TOP=12000.0
    /** One recorder peak as a live bar of 0..255 (the same square-root curve as [waveform]). */
    fun live(level:Int):Int=(sqrt(level.coerceAtLeast(0)/LIVE_TOP)*255).toInt().coerceIn(0,255)
    /** [levels] (the recorder's peak amplitude every 100 ms) as [bars] bars of 0..255: each the loudest of its share,
     * against the loudest of all, on a square-root curve so quiet speech still shows. V2 takes 32..48 bars. The loudest is
     * taken as at least [QUIET] (emulator 2026-11-09: a silent recording drew every bar full, its faint noise scaled up). */
    fun waveform(levels:List<Int>,bars:Int=40):List<Int> {
        require(bars in 32..48)
        if(levels.isEmpty())return List(bars) { 0 }
        val top=levels.maxOrNull()?.coerceAtLeast(QUIET) ?: QUIET
        return List(bars) { i ->
            val from=i*levels.size/bars;val to=maxOf(from+1,(i+1)*levels.size/bars).coerceAtMost(levels.size)
            val peak=if(from<levels.size)levels.subList(from,to).maxOrNull() ?: 0 else 0
            (sqrt(peak.coerceAtLeast(0).toDouble()/top)*255).toInt().coerceIn(0,255)
        }
    }
}
