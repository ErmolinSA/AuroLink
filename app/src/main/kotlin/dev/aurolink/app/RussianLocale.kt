package dev.aurolink.app

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import android.view.ContextThemeWrapper
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

/**
 * Forces the app UI (Activities, foreground service notifications, and
 * CarDisplay presentations) to Russian regardless of the phone's OS language.
 */
object RussianLocale {
    val RU: Locale = Locale("ru")
    private val RU_LIST: LocaleListCompat = LocaleListCompat.forLanguageTags("ru")

    fun wrap(base: Context): Context {
        Locale.setDefault(RU)
        val config = Configuration(base.resources.configuration).apply {
            setLocale(RU)
            setLocales(LocaleList(RU))
        }
        return base.createConfigurationContext(config)
    }

    /**
     * Applies Russian locale directly to an Activity's own Resources via
     * [ContextThemeWrapper.applyOverrideConfiguration]. Safe on both plain
     * [android.app.Activity] and [androidx.appcompat.app.AppCompatActivity].
     */
    fun applyToActivity(activity: ContextThemeWrapper) {
        Locale.setDefault(RU)
        val overrideConfig = Configuration().apply {
            setLocale(RU)
            setLocales(LocaleList(RU))
        }
        runCatching { activity.applyOverrideConfiguration(overrideConfig) }
    }

    /**
     * Ensures non-Activity contexts (Application, ForegroundService, CarDisplay
     * Presentations) resolve Russian strings even on API 29-32 or when the OS
     * language is not Russian.
     */
    @Suppress("DEPRECATION")
    fun applyToResources(context: Context) {
        Locale.setDefault(RU)
        val res = context.resources
        val config = Configuration(res.configuration).apply {
            setLocale(RU)
            setLocales(LocaleList(RU))
        }
        res.updateConfiguration(config, res.displayMetrics)
    }

    fun applyApplicationLocale(applicationContext: Context? = null) {
        Locale.setDefault(RU)
        applicationContext?.let { applyToResources(it) }
        runCatching {
            val current = AppCompatDelegate.getApplicationLocales()
            if (current.isEmpty || current[0]?.language != "ru") {
                AppCompatDelegate.setApplicationLocales(RU_LIST)
            }
        }
    }
}
