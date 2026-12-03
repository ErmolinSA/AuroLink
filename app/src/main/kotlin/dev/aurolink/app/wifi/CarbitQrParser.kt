package dev.aurolink.app.wifi

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * Parsed target information extracted from a CarbitLink / EasyConnection QR code
 * displayed on a car head unit screen, e.g.:
 * `http://www.carbit.com.cn/down5/227?modelid=39005&sn=gUaQ&action=8&name=Android_2a6d`
 */
data class CarbitQrTarget(
    val deviceName: String,
    val sessionSn: String? = null,
    val modelId: String? = null,
    val action: Int? = null,
    val wifiPassword: String? = null,
    val rawValue: String = "",
)

object CarbitQrParser {

    /**
     * Parses [raw] from a scanned QR code into a [CarbitQrTarget], or returns `null` if the
     * barcode does not represent a CarbitLink / EasyConnection wireless pairing code.
     */
    fun parse(raw: String?): CarbitQrTarget? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        // 1. Standard WIFI:T:WPA;S:<ssid>;P:<pass>;; format (used by some SoftAP head units)
        if (trimmed.startsWith("WIFI:", ignoreCase = true)) {
            return parseWifiQr(trimmed)
        }

        // 2. CarbitLink / EasyConnection HTTP(S) QR URL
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
        val password = firstNonBlank(params["pwd"], params["password"], params["psk"])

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
            wifiPassword = password,
            rawValue = trimmed,
        )
    }

    private fun parseWifiQr(raw: String): CarbitQrTarget? {
        val body = raw.substringAfter(":", "")
        var ssid: String? = null
        var password: String? = null
        val tokens = splitUnescaped(body, ';')
        for (token in tokens) {
            if (token.length < 2) continue
            val sep = token.indexOf(':')
            if (sep <= 0) continue
            val key = token.substring(0, sep).uppercase(Locale.US)
            val value = unescapeWifiValue(token.substring(sep + 1))
            when (key) {
                "S" -> ssid = value.trim().takeIf { it.isNotEmpty() }
                "P" -> password = value.takeIf { it.isNotEmpty() }
            }
        }
        val name = ssid ?: return null
        return CarbitQrTarget(
            deviceName = name,
            wifiPassword = password,
            rawValue = raw,
        )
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

    private fun splitUnescaped(input: String, delimiter: Char): List<String> {
        val out = ArrayList<String>()
        val current = StringBuilder()
        var escaped = false
        for (ch in input) {
            if (escaped) {
                current.append('\\').append(ch)
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else if (ch == delimiter) {
                out.add(current.toString())
                current.setLength(0)
            } else {
                current.append(ch)
            }
        }
        if (current.isNotEmpty()) out.add(current.toString())
        return out
    }

    private fun unescapeWifiValue(value: String): String {
        val out = StringBuilder(value.length)
        var escaped = false
        for (ch in value) {
            if (escaped) {
                out.append(ch)
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else {
                out.append(ch)
            }
        }
        return out.toString()
    }
}
