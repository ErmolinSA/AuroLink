package dev.aurolink.app.link

import java.util.Locale

/**
 * The head unit's real screen shape and optional Bluetooth MAC, learned from
 * its own `CONFIG_CAPTURE` and PXC `CLIENT_INFO`/`BT_INFO` messages.
 */
object CarScreenInfo {
    private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
    private const val ZERO_MAC = "00:00:00:00:00:00"

    @Volatile var isPortrait: Boolean? = null
        private set
    @Volatile var width: Int = 0
        private set
    @Volatile var height: Int = 0
        private set
    @Volatile var bluetoothAddress: String? = null
        private set

    fun update(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            isPortrait = height > width
            this.width = width
            this.height = height
        }
    }

    fun isValidBluetoothMac(mac: String?): Boolean {
        val trimmed = mac?.trim() ?: return false
        return MAC_REGEX.matches(trimmed) && trimmed != ZERO_MAC
    }

    fun updateBluetoothAddress(mac: String?) {
        val trimmed = mac?.trim() ?: return
        if (isValidBluetoothMac(trimmed)) {
            bluetoothAddress = trimmed.uppercase(Locale.US)
        }
    }

    fun clearBluetoothAddress() {
        bluetoothAddress = null
    }
}
