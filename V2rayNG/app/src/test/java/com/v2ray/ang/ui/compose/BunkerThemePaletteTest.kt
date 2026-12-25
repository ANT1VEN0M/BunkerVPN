package com.v2ray.ang.ui.compose

import com.v2ray.ang.AppConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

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
