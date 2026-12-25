package io.github.zawa356.romlogger

import androidx.test.core.app.ApplicationProvider
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.ui.LanguageRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The app follows the language of the device: Japanese, or English for every other language. */
@RunWith(RobolectricTestRunner::class)
class AppLanguageTest {
    @get:Rule val back = LanguageRule("ja")

    private fun settings(): String {
        useLanguageOf(ApplicationProvider.getApplicationContext<android.content.Context>().resources.configuration)
        return tr("設定")
    }

    @Config(qualifiers = "ja") @Test fun japanese() = assertEquals("設定", settings())
    @Config(qualifiers = "en-rUS") @Test fun english() = assertEquals("Settings", settings())
    @Config(qualifiers = "de") @Test fun otherLanguage() = assertEquals("Settings", settings())
}
