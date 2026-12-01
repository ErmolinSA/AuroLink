package dev.aurolink.app.video

import android.content.Context
import android.location.Location
import dev.aurolink.app.R

/**
 * Minimal weather-code formatter kept for compatibility. Location permissions and external
 * weather network lookups were removed to keep AuroLink's permission footprint minimal.
 */
object WeatherProvider {

    fun lastLocation(@Suppress("UNUSED_PARAMETER") context: Context): Location? = null

    fun fetch(@Suppress("UNUSED_PARAMETER") context: Context): String? = null

    /** WMO weather interpretation codes, as documented by Open-Meteo. */
    private fun describe(context: Context, code: Int) = when (code) {
        0 -> R.string.weather_clear
        1, 2 -> R.string.weather_partly_cloudy
        3 -> R.string.weather_cloudy
        45, 48 -> R.string.weather_fog
        in 51..57 -> R.string.weather_drizzle
        in 61..67, in 80..82 -> R.string.weather_rain
        in 71..77, 85, 86 -> R.string.weather_snow
        in 95..99 -> R.string.weather_thunderstorm
        else -> null
    }?.let(context::getString).orEmpty()
}
