package com.v2ray.ang.ui.compose

import com.v2ray.ang.AppConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class BunkerThemePaletteTest {

    @Test
    fun legacyPurplePreferenceMigratesToAmoledBlack() {
        assertEquals(BunkerThemePalette.STEALTH_MONO, BunkerThemePalette.fromId("cyber_violet"))
        assertEquals("stealth_mono", AppConfig.DEFAULT_THEME_PALETTE)
    }

    @Test
    fun purplePaletteIsNotAvailableForSelection() {
        assertFalse(BunkerThemePalette.entries.any { it.id.equals("cyber_violet", ignoreCase = true) })
    }
}
