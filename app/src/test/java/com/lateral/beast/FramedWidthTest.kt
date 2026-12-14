package com.lateral.beast

import org.junit.Assert.assertEquals
import org.junit.Test

class FramedWidthTest {
    @Test fun acceptsFramedValuesAndIgnoresFullscreenOrCorruptValues() {
        assertEquals(PresentationMode.PHONE, framedWidthOrDefault("PHONE", PresentationMode.TABLET))
        assertEquals(PresentationMode.TABLET, framedWidthOrDefault("TABLET", PresentationMode.PHONE))
        for (value in listOf(null, "", "wide", "FULLSCREEN")) {
            assertEquals(PresentationMode.PHONE, framedWidthOrDefault(value, PresentationMode.PHONE))
            assertEquals(PresentationMode.TABLET, framedWidthOrDefault(value, PresentationMode.TABLET))
        }
    }
}