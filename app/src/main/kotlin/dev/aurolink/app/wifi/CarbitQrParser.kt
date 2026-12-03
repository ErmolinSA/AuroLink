package dev.aurolink.app.wifi

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * Parsed target information extracted from a CarbitLink / EasyConnection QR code
 * displayed on a car head unit screen, e.g.:
 * `http://www.carbit.com.cn/down5/227?modelid=39005&sn=gUaQ&action=8&name=Android_2a6d`
 *
 * Plain SoftAP `WIFI:T:WPA;...` QR codes are intentionally rejected until dedicated
 * `WifiNetworkSpecifier` SoftAP support exists, so users never hit a silent P2P timeout.
 */
data class CarbitQrTarget(
    val deviceName: String,
    val sessionSn: String? = null,
    val modelId: String? = null,
    val action: Int? = null,
    val rawValue: String = "",
)

object CarbitQrParser {

    private val SENSITIVE_QUERY_KEYS = setOf("pwd", "password", "psk", "pass", "secret", "token", "key")
    private val SENSITIVE_QUERY_REGEX = Regex(
        """(?i)([?&](?:pwd|password|psk|pass|secret|token|key)=)([^&#]*)""",
    )
    private val WIFI_PASSWORD_REGEX = Regex("""(?i)(;P:)((?:\\.|[^;])*)""")

    /**
     * Parses [raw] from a scanned QR code into a [CarbitQrTarget], or returns `null` if the
     * barcode does not represent a supported CarbitLink / EasyConnection Wi-Fi Direct code.
     */
    fun parse(raw: String?): CarbitQrTarget? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        // SoftAP Wi-Fi credentials QR (WIFI:T:WPA;...) is not handled by WifiDirectConnector.
        if (trimmed.startsWith("WIFI:", ignoreCase = true)) {
            return null
        }

        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US)
        if (scheme != "http" && scheme != "https" && scheme != "easyconn" && scheme != "carbit") {
            return null
        }

        val params = parseQueryParams(uri.rawQuery)
        val host = uri.host?.lowercase(Locale.US).orEmpty()
        val isCarbitHost = host.contains("carbit") || host.contains("easyconn") || scheme == "easyconn" || scheme == "carbit"

        val deviceName = firstNonBlank(
            params["name"],
            params["huname"],
            params["device"],
            params["devicename"],
            params["ssid"],
        )
        val sn = firstNonBlank(params["sn"], params["uuid"])
        val modelId = firstNonBlank(params["modelid"], params["channel"])
        val action = params["action"]?.toIntOrNull()

        if (deviceName == null) return null

        // Accept Carbit/EasyConn URLs unconditionally when a device name is present,
        // or generic URLs that also carry Carbit-specific pairing params (sn/modelid/action).
        val hasCarbitParams = sn != null || modelId != null || action != null
        if (!isCarbitHost && !hasCarbitParams) return null

        return CarbitQrTarget(
            deviceName = deviceName,
            sessionSn = sn,
            modelId = modelId,
            action = action,
            rawValue = sanitizeForLog(trimmed),
        )
    }

    /** Redacts any secret-bearing parameters (`pwd`, `password`, `psk`, `P:`, etc.) before logging. */
    fun sanitizeForLog(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        val redactedQuery = SENSITIVE_QUERY_REGEX.replace(text) { m -> "${m.groupValues[1]}***" }
        return WIFI_PASSWORD_REGEX.replace(redactedQuery) { m -> "${m.groupValues[1]}***" }
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (part in rawQuery.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val rawKey = if (eq >= 0) part.substring(0, eq) else part
            val rawVal = if (eq >= 0) part.substring(eq + 1) else ""
            val key = decodeComponent(rawKey).trim().lowercase(Locale.US)
            if (key in SENSITIVE_QUERY_KEYS) continue
            val value = decodeComponent(rawVal).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                map[key] = value
            }
        }
        return map
    }

    private fun decodeComponent(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }?.trim()
}
