package io.github.zawa356.romlogger.ui

import io.github.zawa356.romlogger.core.i18n.Texts
import org.junit.rules.ExternalResource

/** Runs a test in another language than Japanese, the language of the other tests. */
class LanguageRule(private val language: String) : ExternalResource() {
    override fun before() = Texts.use(language)
    override fun after() = Texts.use(Texts.JAPANESE)
}
