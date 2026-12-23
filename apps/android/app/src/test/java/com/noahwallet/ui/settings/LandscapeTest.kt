package com.noahwallet.ui.settings

import com.noahwallet.formatting.FiatCurrency
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LandscapeTest {
    /** A missing layer would crash the sheet. */
    @Test fun everyPickHasItsOwnCityAndArtwork() {
        assertEquals(FiatCurrency.supported.size, FiatCurrency.supported.map(LandscapeCity::currency).toSet().size)
        assertEquals(languageCodes.size, languageCodes.map(LandscapeCity::language).toSet().size)
        for (city in LandscapeCity.entries) for (dark in listOf(false, true)) for (name in Landscape.files(city, dark).values) {
            assertTrue(name, File("../../assets/landscapes/$name.webp").exists())
        }
    }
}
