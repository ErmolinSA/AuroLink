package dev.aurolink.app.aa

import android.content.Context
import android.content.res.Configuration
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Day/night for AA's night-mode sensor, following the phone's system dark theme (no GPS needed). */
object NightMode {

    /** Mirrors Android's own system night mode so AA matches day/night without location permission. */
    fun current(context: Context): Boolean? {
        val mask = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return when (mask) {
            Configuration.UI_MODE_NIGHT_YES -> true
            Configuration.UI_MODE_NIGHT_NO -> false
            else -> null
        }
    }

    /** Sun below the standard sunset altitude (-0.833°). Low-precision Astronomical Almanac formula. */
    fun isNight(latitude: Double, longitude: Double, epochMillis: Long): Boolean {
        val n = epochMillis / 86_400_000.0 + 2440587.5 - 2451545.0
        val meanLongitude = 280.460 + 0.9856474 * n
        val anomaly = Math.toRadians(357.528 + 0.9856003 * n)
        val eclipticLongitude = Math.toRadians(meanLongitude + 1.915 * sin(anomaly) + 0.020 * sin(2 * anomaly))
        val obliquity = Math.toRadians(23.439 - 0.0000004 * n)
        val declination = asin(sin(obliquity) * sin(eclipticLongitude))
        val rightAscension = Math.toDegrees(atan2(cos(obliquity) * sin(eclipticLongitude), cos(eclipticLongitude)))
        val siderealDegrees = (18.697374558 + 24.06570982441908 * n) * 15
        val hourAngle = Math.toRadians(siderealDegrees + longitude - rightAscension)
        val lat = Math.toRadians(latitude)
        val sinAltitude = (sin(lat) * sin(declination) + cos(lat) * cos(declination) * cos(hourAngle))
            .coerceIn(-1.0, 1.0)
        val altitude = Math.toDegrees(asin(sinAltitude))
        return altitude < -0.833
    }
}
