package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Пламя»'s colour strength, held to the reference (drawn-bg.html, patternLayer). */
class FlameLookTest {
    @Test fun aLightGroundIsTheReferencesLight() {
        assertTrue(FlameLook.light(0xFFF6F5F1.toInt()))   // «Бумага»
        assertTrue(FlameLook.light(0xFFFFD400.toInt()))   // «Сигнал»
        assertFalse(FlameLook.light(0xFF141618.toInt()))  // «Мята»
        assertFalse(FlameLook.light(0xFF0D0A08.toInt()))  // «Оранжевый»
        assertFalse(FlameLook.light(0xFF1F3FBF.toInt()))  // «Синька»
    }
    @Test fun aGradientThemeDrawsAt18AndAFlatOneAt14Or17() {
        assertEquals(.18,FlameLook.strength(flat=false,light=false),0.0)
        assertEquals(.18,FlameLook.strength(flat=false,light=true),0.0)
        assertEquals(.14,FlameLook.strength(flat=true,light=false),0.0)
        assertEquals(.17,FlameLook.strength(flat=true,light=true),0.0)
    }
}
