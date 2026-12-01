package dev.aurolink.app.diagnostics

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.TextView
import dev.aurolink.app.connection.ConnectionSnapshot
import dev.aurolink.app.R
import dev.aurolink.app.connection.ConnectionStateHolder
import dev.aurolink.app.connection.localizedName

/**
 * Live view of [ConnectionStateHolder] — phase, accessory identity, byte
 * counters, last error, reconnect attempts. Meant to be glanced at while
 * actually plugged into the car, instead of pulling adb logcat.
 */
class ConnectionDiagnosticsActivity : Activity() {

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(dev.aurolink.app.RussianLocale.wrap(newBase))
        dev.aurolink.app.RussianLocale.applyToActivity(this)
    }

    private lateinit var statusView: TextView
    private val mainHandler = Handler(Looper.getMainLooper())

    private val listener: (ConnectionSnapshot) -> Unit = { snapshot ->
        mainHandler.post { render(snapshot) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        statusView = TextView(this).apply {
            setTextColor(Color.parseColor("#F2F5F7"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setLineSpacing(dp(6).toFloat(), 1f)
        }
        val pad = dp(24)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#0E1116"))
            addView(TextView(this@ConnectionDiagnosticsActivity).apply {
                text = getString(R.string.main_connection_diagnostics)
                setTextColor(Color.parseColor("#F2F5F7"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                setPadding(0, 0, 0, dp(20))
            })
            addView(statusView)
        })
        render(ConnectionStateHolder.snapshot)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    override fun onResume() {
        super.onResume()
        ConnectionStateHolder.addListener(listener)
        render(ConnectionStateHolder.snapshot)
    }

    override fun onPause() {
        ConnectionStateHolder.removeListener(listener)
        super.onPause()
    }

    private fun render(snapshot: ConnectionSnapshot) {
        statusView.text = buildString {
            appendLine(getString(
                R.string.diagnostics_phase,
                snapshot.phase.localizedName(this@ConnectionDiagnosticsActivity).replaceFirstChar(Char::uppercase),
            ))
            appendLine(getString(
                R.string.diagnostics_accessory,
                snapshot.accessoryManufacturer ?: "-",
                snapshot.accessoryModel ?: "-",
            ))
            appendLine(getString(R.string.diagnostics_bytes_read, snapshot.bytesRead))
            appendLine(getString(R.string.diagnostics_bytes_written, snapshot.bytesWritten))
            appendLine(getString(R.string.diagnostics_reconnect_attempts, snapshot.reconnectAttempts))
            appendLine(getString(R.string.diagnostics_last_error, snapshot.lastError ?: "-"))
        }
    }
}
