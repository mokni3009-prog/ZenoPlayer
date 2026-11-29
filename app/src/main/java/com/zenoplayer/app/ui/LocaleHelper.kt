package com.zenoplayer.app.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import java.util.Locale

/**
 * Zeno Player UI is French (the family's default language, same as
 * Zeno Play). The locale is forced to French so the French strings are
 * used on every device, whatever the system language is.
 */
object LocaleHelper {

    private val APP_LOCALE = Locale.FRENCH

    fun wrapContext(context: Context): Context {
        val config = Configuration(context.resources.configuration)
        config.setLocale(APP_LOCALE)
        config.setLayoutDirection(APP_LOCALE)
        return context.createConfigurationContext(config)
    }

    @Suppress("unused")
    class WrappedContext(base: Context) : ContextWrapper(base)
}
