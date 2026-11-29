package dev.caraalink.video

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import dev.caraalink.R
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

/**
 * Current temperature + conditions for the car home screen, from Open-Meteo
 * (no API key) at the phone's last known coarse location. Returns null when
 * location permission or a fix isn't available, or the network fails.
 */
object WeatherProvider {

    fun lastLocation(context: Context): Location? {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val lm = context.getSystemService(LocationManager::class.java) ?: return null
        return lm.getProviders(true)
            .mapNotNull { provider -> runCatching { lm.getLastKnownLocation(provider) }.getOrNull() }
            .maxByOrNull { it.time }
    }

    fun fetch(context: Context): String? {
        val loc = lastLocation(context) ?: return null
        val url = URL(
            "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f&current=temperature_2m,weather_code"
                .format(java.util.Locale.US, loc.latitude, loc.longitude)
        )
        return runCatching {
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
            }
            try {
                if (conn.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
                val body = conn.inputStream.use { stream ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(1024)
                    var total = 0
                    while (total < 16 * 1024) {
                        val n = stream.read(buf, 0, minOf(buf.size, 16 * 1024 - total))
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                    out.toString(Charsets.UTF_8.name())
                }
                val current = JSONObject(body).getJSONObject("current")
                val temp = current.getDouble("temperature_2m").roundToInt()
                val desc = describe(context, current.getInt("weather_code"))
                context.getString(R.string.weather_temperature, temp, desc).trim()
            } finally {
                conn.disconnect()
            }
        }.onFailure { android.util.Log.w("WeatherProvider", "weather fetch failed", it) }.getOrNull()
    }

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
