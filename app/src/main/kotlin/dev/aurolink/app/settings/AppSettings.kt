package dev.aurolink.app.settings

import android.content.Context
import androidx.preference.PreferenceManager

/**
 * Typed reads over the preferences declared in res/xml/root_preferences.xml.
 * Keys here must stay in sync with root_preferences.xml.
 */
object AppSettings {

    enum class ResolutionMode { AUTO, CUSTOM }
    enum class AaAudioRoute { BT_PREFERRED, DEVICE_ONLY, PHONE_DIRECT }
    enum class CarOrientation { AUTO, LANDSCAPE, PORTRAIT }
    enum class AaFillMode { FIT, FILL }
    enum class UpdateChannel { STABLE, DEV }
    enum class CarBodyColor(val key: String, val swatchHex: String) {
        GRAPHITE("graphite", "#646B75"),
        BLACK("black", "#1B1E24"),
        WHITE("white", "#E8ECF0"),
        SILVER("silver", "#B8C0CA"),
        GREEN("green", "#1F6E5D"),
        BLUE("blue", "#1F4484"),
        RED("red", "#9B1C24");

        companion object {
            fun fromKey(key: String?): CarBodyColor =
                values().firstOrNull { it.key == key } ?: GRAPHITE
        }
    }

    private fun prefs(context: Context) =
        PreferenceManager.getDefaultSharedPreferences(context)

    fun resolutionMode(context: Context): ResolutionMode =
        when (prefs(context).getString("video_resolution_mode", "auto")) {
            "custom" -> ResolutionMode.CUSTOM
            else -> ResolutionMode.AUTO
        }

    /** Only meaningful when [resolutionMode] is CUSTOM; null falls back to AUTO behavior. */
    fun customResolution(context: Context): Pair<Int, Int>? {
        val w = prefs(context).getString("video_resolution_custom_width", null)?.toIntOrNull()
        val h = prefs(context).getString("video_resolution_custom_height", null)?.toIntOrNull()
        return if (w != null && h != null && w in 320..4096 && h in 240..4096) w to h else null
    }

    /**
     * Shape of the actual head unit panel -- picks which AA resolution set
     * is valid. Defaults to AUTO, which goes by what the car itself reported
     * in its `CONFIG_CAPTURE` ([dev.aurolink.app.link.CarScreenInfo]); the
     * manual landscape/portrait options stay for when that hasn't happened
     * yet (e.g. the on-phone preview before ever connecting to a car) or the
     * car is wrong/unavailable.
     */
    fun carOrientation(context: Context): CarOrientation =
        when (prefs(context).getString("car_orientation", "auto")) {
            "landscape" -> CarOrientation.LANDSCAPE
            "portrait" -> CarOrientation.PORTRAIT
            else -> CarOrientation.AUTO
        }

    fun frameRate(context: Context): Int =
        prefs(context).getString("video_frame_rate", "60")?.toIntOrNull() ?: 60

    fun videoBitrateKbps(context: Context): Int =
        (prefs(context).getString("video_bitrate_kbps", "6000")?.toIntOrNull() ?: 6000).coerceIn(800, 25_000)

    fun videoDpi(context: Context, width: Int, height: Int): Int {
        if (videoDpiAuto(context)) {
            return (minOf(width, height) / 720f * 213).toInt().coerceIn(120, 320)
        }
        return manualVideoDpi(context)
    }

    /** True if the auto-DPI formula is in use; false means a manual value was set. */
    fun videoDpiAuto(context: Context): Boolean = prefs(context).getBoolean("video_dpi_auto", true)

    fun manualVideoDpi(context: Context): Int =
        (prefs(context).getString("video_dpi_manual", "160")?.toIntOrNull() ?: 160).coerceIn(80, 640)

    /**
     * Read by `CarSession.openAndroidAuto()` when the AA tile is tapped and
     * the head unit server isn't already up: true (default) drives AA's
     * Settings via the accessibility service automatically; false just
     * notifies the owner to start it themselves, no accessibility
     * automation triggered. (This key existed before but was never
     * actually wired to anything -- fixed 2026-11-02.)
     */
    fun autoStartHeadUnitServer(context: Context): Boolean =
        prefs(context).getBoolean("auto_start_head_unit_server", true)

    fun autoReconnectUsb(context: Context): Boolean =
        prefs(context).getBoolean("auto_reconnect_usb", true)

    fun debugMode(context: Context): Boolean =
        prefs(context).getBoolean("debug_mode", dev.aurolink.app.BuildConfig.DEBUG)

    fun setDebugMode(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("debug_mode", enabled).apply()
    }

    fun verboseLogging(context: Context): Boolean =
        prefs(context).getBoolean("debug_verbose_logging", false)

    fun setVerboseLogging(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("debug_verbose_logging", enabled).apply()
    }

    fun debugOverlay(context: Context): Boolean =
        prefs(context).getBoolean("debug_overlay", false)

    fun setDebugOverlay(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("debug_overlay", enabled).apply()
    }

    fun autoSaveCrashLog(context: Context): Boolean =
        prefs(context).getBoolean("auto_save_crash_log", true)

    fun setAutoSaveCrashLog(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("auto_save_crash_log", enabled).apply()
    }

    /**
     * When on (default), `AaServiceDiscovery.configFromSettings()` computes
     * `width_margin`/`height_margin` automatically from the car's real
     * reported screen size (CarScreenInfo) vs. the chosen AA resolution's
     * aspect ratio, instead of leaving it at 0 (plain letterbox/pillarbox).
     * Margins are total pixels per axis and are split evenly on both sides.
     */
    fun aaAutoCrop(context: Context): Boolean =
        prefs(context).getBoolean("aa_auto_crop", true)

    fun aaAutoLaunch(context: Context): Boolean =
        prefs(context).getBoolean("aa_auto_launch", true)

    fun aaTransparentMode(context: Context): Boolean =
        prefs(context).getBoolean("aa_transparent_mode", true)

    fun aaDirectH264(context: Context): Boolean =
        prefs(context).getBoolean("aa_direct_h264", true)

    /**
     * Separate from Custom resolution (which is an exact owner-typed WxH):
     * force a 720p tier even when the panel-fit Auto policy would otherwise
     * choose 1080p. Auto already chooses 720p for a known 1920x720 ultrawide
     * panel. Custom resolution still wins outright when set.
     */
    fun videoDownscale720p(context: Context): Boolean =
        prefs(context).getBoolean("video_downscale_720p", false)

    /**
     * AA only offers 9 fixed resolutions (see AaServiceDiscovery), none of
     * which matches CarbitLink's own 2.67:1 panel (confirmed: 1920x720) --
     * so AA's video can never exactly fill that screen no matter which of
     * the 9 is picked. FIT (default) letterboxes/pillarboxes so nothing is
     * ever cropped; FILL scales up to cover the whole panel at the cost of
     * clipping some of AA's UI off the top/bottom or sides.
     */
    fun aaFillMode(context: Context): AaFillMode =
        when (prefs(context).getString("aa_fill_mode", "fit")) {
            "fill" -> AaFillMode.FILL
            else -> AaFillMode.FIT
        }

    fun aaAudioRoute(context: Context): AaAudioRoute =
        when (prefs(context).getString("aa_audio_route", "bt_preferred")) {
            "device_only" -> AaAudioRoute.DEVICE_ONLY
            "phone_direct" -> AaAudioRoute.PHONE_DIRECT
            else -> AaAudioRoute.BT_PREFERRED
        }

    fun updateChannel(context: Context): UpdateChannel =
        when (prefs(context).getString("update_channel", "stable")) {
            "dev" -> UpdateChannel.DEV
            else -> UpdateChannel.STABLE
        }

    fun updateAutoCheck(context: Context): Boolean =
        prefs(context).getBoolean("update_auto_check", true)

    fun carBodyColor(context: Context): CarBodyColor =
        CarBodyColor.fromKey(prefs(context).getString("car_body_color", CarBodyColor.GRAPHITE.key))

    fun setCarBodyColor(context: Context, color: CarBodyColor) {
        prefs(context).edit().putString("car_body_color", color.key).apply()
    }

    fun lastWifiCarName(context: Context): String? =
        prefs(context).getString("wifi_last_car_name", null)?.takeIf { it.isNotBlank() }

    fun lastWifiCarAddress(context: Context): String? =
        prefs(context).getString("wifi_last_car_address", null)?.takeIf { it.isNotBlank() }

    fun lastWifiCarIp(context: Context): String? =
        prefs(context).getString("wifi_last_car_ip", null)?.takeIf { it.isNotBlank() }

    fun saveLastWifiCar(context: Context, name: String?, address: String?) {
        val prefs = prefs(context)
        val trimmedName = name?.trim()?.takeIf { it.isNotEmpty() }
        val prevName = prefs.getString("wifi_last_car_name", null)?.trim()
        val editor = prefs.edit()
        if (trimmedName != null) {
            if (!prevName.isNullOrEmpty() && !prevName.equals(trimmedName, ignoreCase = true)) {
                // Switching to a different head unit: clear previous vehicle's MAC and cached IP.
                editor.remove("wifi_last_car_address")
                editor.remove("wifi_last_car_ip")
            }
            editor.putString("wifi_last_car_name", trimmedName)
        }
        if (!address.isNullOrBlank()) editor.putString("wifi_last_car_address", address.trim())
        editor.apply()
    }

    fun saveLastWifiCarIp(context: Context, carName: String?, ip: String?) {
        val trimmedIp = ip?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val editor = prefs(context).edit()
        if (!carName.isNullOrBlank()) editor.putString("wifi_last_car_name", carName.trim())
        editor.putString("wifi_last_car_ip", trimmedIp)
        editor.apply()
    }

    fun clearLastWifiCarIp(context: Context) {
        prefs(context).edit().remove("wifi_last_car_ip").apply()
    }
}
