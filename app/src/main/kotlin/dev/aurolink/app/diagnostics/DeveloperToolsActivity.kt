package dev.aurolink.app.diagnostics

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import dev.aurolink.app.R
import dev.aurolink.app.aa.AaReconnectBus
import dev.aurolink.app.aa.PassthroughCircuitBreaker
import dev.aurolink.app.connection.ConnectionStateHolder
import dev.aurolink.app.connection.localizedName
import dev.aurolink.app.link.CarScreenInfo
import dev.aurolink.app.settings.AppSettings

/**
 * Flagship OLED Debug & Logs Console for post-drive analysis:
 * - One-tap Debug & Logging Mode toggles (telemetry without breaking Direct H.264,
 *   optional verbose hex protocol sniffer, optional on-screen HUD).
 * - Live telemetry card + "Drop marker in log" button.
 * - One-tap full report export directly to Telegram or MAX (plus generic Share & Downloads).
 * - Live filterable log tail viewer.
 */
class DeveloperToolsActivity : Activity() {

    private enum class LogFilter { ALL, ERRORS, AA, USB }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(dev.aurolink.app.RussianLocale.wrap(newBase))
        dev.aurolink.app.RussianLocale.applyToActivity(this)
    }

    companion object {
        private const val TAG = "DeveloperToolsActivity"
        private const val REFRESH_MS = 1_000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var telemetryView: TextView? = null
    private var resetSafetyBtn: MaterialButton? = null
    private var logView: TextView? = null
    private var pauseBtn: TextView? = null
    private val filterChips = mutableMapOf<LogFilter, TextView>()

    private var activeFilter = LogFilter.ALL
    private var logPaused = false

    private val refreshTick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            updateTelemetry()
            if (!logPaused) updateLogTail()
            mainHandler.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val oledBlack = Color.parseColor("#050608")
        val textPrimary = Color.parseColor("#F5F7FA")
        val textSecondary = Color.parseColor("#8C96A4")

        val pad = dp(20)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(18), pad, dp(28))
            setBackgroundColor(oledBlack)
        }

        // Header
        root.addView(TextView(this).apply {
            text = getString(R.string.pref_developer_tools_title)
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = getString(R.string.debug_console_subtitle)
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(16))
        })

        // Card 1: Debug & Logging switches
        val modesCard = buildCard(getString(R.string.debug_card_modes))
        modesCard.addView(
            buildSwitchRow(
                title = getString(R.string.pref_debug_mode_title),
                subtitle = getString(R.string.pref_debug_mode_summary),
                initial = AppSettings.debugMode(this),
            ) { checked ->
                AppSettings.setDebugMode(this, checked)
                DiagnosticLogger(this, "debug").log("debug_mode toggled -> $checked")
                if (checked) {
                    DiagnosticLogger(this, "debug").log(DiagnosticLogger.buildDiagnosticSnapshot(this))
                }
                updateLogTail()
            },
        )
        modesCard.addView(divider())
        modesCard.addView(
            buildSwitchRow(
                title = getString(R.string.debug_switch_verbose_short),
                subtitle = getString(R.string.pref_protocol_sniffer_summary),
                initial = AppSettings.verboseLogging(this),
            ) { checked ->
                AppSettings.setVerboseLogging(this, checked)
                DiagnosticLogger(this, "debug").log("debug_verbose_logging toggled -> $checked")
            },
        )
        modesCard.addView(divider())
        modesCard.addView(
            buildSwitchRow(
                title = getString(R.string.debug_switch_overlay_short),
                subtitle = getString(R.string.pref_debug_overlay_summary),
                initial = AppSettings.debugOverlay(this),
            ) { checked ->
                AppSettings.setDebugOverlay(this, checked)
                DiagnosticLogger(this, "debug").log("debug_overlay toggled -> $checked")
                AaReconnectBus.onVideoSettingsChanged?.let { reconnect ->
                    Toast.makeText(this, R.string.settings_reconnecting, Toast.LENGTH_SHORT).show()
                    reconnect()
                }
            },
        )
        modesCard.addView(divider())
        modesCard.addView(
            buildSwitchRow(
                title = getString(R.string.pref_auto_save_crash_title),
                subtitle = getString(R.string.pref_auto_save_crash_summary),
                initial = AppSettings.autoSaveCrashLog(this),
            ) { checked ->
                AppSettings.setAutoSaveCrashLog(this, checked)
                DiagnosticLogger(this, "debug").log("auto_save_crash_log toggled -> $checked")
            },
        )
        root.addView(modesCard)

        // Card 2: Live Telemetry + Marker
        val telemetryCard = buildCard(getString(R.string.debug_card_telemetry))
        telemetryView = TextView(this).apply {
            setTextColor(Color.parseColor("#DCE3EC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(2), 0, dp(10))
        }.also { telemetryCard.addView(it) }

        telemetryCard.addView(
            outlinedButton(getString(R.string.debug_mark_event), strokeHex = "#2A6B5C") {
                val id = DiagnosticLogger.recordMarker(this)
                Toast.makeText(this, getString(R.string.debug_marker_added, id), Toast.LENGTH_SHORT).show()
                updateLogTail()
            },
        )
        resetSafetyBtn = outlinedButton(getString(R.string.debug_reset_safety), strokeHex = "#8A5A1E") {
            PassthroughCircuitBreaker.reset(this)
            DiagnosticLogger(this, "debug").log("Head unit protection manually reset from debug console")
            Toast.makeText(this, R.string.debug_safety_reset_done, Toast.LENGTH_SHORT).show()
            updateTelemetry()
        }.also {
            it.visibility = View.GONE
            telemetryCard.addView(it)
        }
        root.addView(telemetryCard)

        // Card 3: Export for analysis (Telegram / MAX / Other / Downloads)
        val exportCard = buildCard(getString(R.string.debug_card_export))
        val messengerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        messengerRow.addView(
            primaryButton(getString(R.string.logs_send_telegram), bgHex = "#2AABEE", textHex = "#FFFFFF") {
                exportReportToMessenger(DiagnosticLogger.MessengerTarget.TELEGRAM, "Telegram")
            }.apply {
                minHeight = dp(48)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
            },
        )
        messengerRow.addView(
            primaryButton(getString(R.string.logs_send_max), bgHex = "#5A55F5", textHex = "#FFFFFF") {
                exportReportToMessenger(DiagnosticLogger.MessengerTarget.MAX, "MAX")
            }.apply {
                minHeight = dp(48)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) }
            },
        )
        exportCard.addView(messengerRow)

        exportCard.addView(outlinedButton(getString(R.string.logs_export)) { exportFullReportGeneric() })
        exportCard.addView(outlinedButton(getString(R.string.logs_save)) { saveReportToDownloads() })
        exportCard.addView(outlinedButton(getString(R.string.logs_clear), strokeHex = "#5A2A2E") { clearLogs() })
        root.addView(exportCard)

        // Card 4: Live Log Tail
        val logCard = buildCard(getString(R.string.debug_card_live_log))
        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val chipsContainer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            LogFilter.ALL to R.string.debug_filter_all,
            LogFilter.ERRORS to R.string.debug_filter_errors,
            LogFilter.AA to R.string.debug_filter_aa,
            LogFilter.USB to R.string.debug_filter_usb,
        ).forEach { (filter, resId) ->
            val chip = TextView(this).apply {
                text = getString(resId)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(11), dp(5), dp(11), dp(5))
                isClickable = true
                setOnClickListener {
                    activeFilter = filter
                    styleFilterChips()
                    updateLogTail()
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) }
            }
            filterChips[filter] = chip
            chipsContainer.addView(chip)
        }
        chipsScroll.addView(chipsContainer)
        controlsRow.addView(chipsScroll)

        pauseBtn = TextView(this).apply {
            text = getString(R.string.debug_pause_log)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#F5F7FA"))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#222630"))
            }
            isClickable = true
            setOnClickListener {
                logPaused = !logPaused
                text = getString(if (logPaused) R.string.debug_resume_log else R.string.debug_pause_log)
                if (!logPaused) updateLogTail()
            }
        }.also { controlsRow.addView(it) }
        logCard.addView(controlsRow)

        logView = TextView(this).apply {
            setTextColor(Color.parseColor("#B9C4D0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#0B0D11"))
                setStroke(dp(1), Color.parseColor("#1D222B"))
            }
            minLines = 10
        }.also { logCard.addView(it) }
        root.addView(logCard)

        // Car Preview shortcut at bottom
        root.addView(TextView(this).apply {
            text = getString(R.string.logs_preview_description)
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(4), dp(8), dp(4), dp(6))
        })
        root.addView(outlinedButton(getString(R.string.logs_preview)) {
            startActivity(Intent(this@DeveloperToolsActivity, dev.aurolink.app.aa.AaPreviewActivity::class.java))
        })

        setContentView(
            ScrollView(this).apply {
                setBackgroundColor(oledBlack)
                fitsSystemWindows = true
                addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            },
        )

        styleFilterChips()
        updateTelemetry()
        updateLogTail()
    }

    override fun onResume() {
        super.onResume()
        mainHandler.removeCallbacks(refreshTick)
        mainHandler.post(refreshTick)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(refreshTick)
        super.onPause()
    }

    private fun buildCard(title: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(Color.parseColor("#14161B"))
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
        addView(TextView(this@DeveloperToolsActivity).apply {
            text = title
            setTextColor(Color.parseColor("#8C96A4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, 0, 0, dp(10))
        })
    }

    private fun buildSwitchRow(
        title: String,
        subtitle: String,
        initial: Boolean,
        onToggle: (Boolean) -> Unit,
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
        }
        textCol.addView(TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#F5F7FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        textCol.addView(TextView(this).apply {
            text = subtitle
            setTextColor(Color.parseColor("#8C96A4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), 0, 0)
        })
        @Suppress("UseSwitchCompatOrMaterialCode")
        val toggle = Switch(this).apply {
            isChecked = initial
            setOnCheckedChangeListener { _, checked -> onToggle(checked) }
        }
        row.addView(textCol)
        row.addView(toggle)
        return row
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(Color.parseColor("#1F232B"))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(4)
            bottomMargin = dp(4)
        }
    }

    private fun primaryButton(label: String, bgHex: String, textHex: String, onClick: () -> Unit) =
        MaterialButton(this).apply {
            text = label
            isAllCaps = false
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            cornerRadius = dp(14)
            elevation = 0f
            setBackgroundColor(Color.parseColor(bgHex))
            setTextColor(Color.parseColor(textHex))
            setOnClickListener { onClick() }
        }

    private fun outlinedButton(label: String, strokeHex: String = "#2A303B", onClick: () -> Unit) =
        MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle,
        ).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(8)
            }
            cornerRadius = dp(14)
            setTextColor(Color.parseColor("#F2F5F7"))
            strokeColor = ColorStateList.valueOf(Color.parseColor(strokeHex))
            strokeWidth = dp(1)
            rippleColor = ColorStateList.valueOf(Color.parseColor("#33FFFFFF"))
        }

    private fun styleFilterChips() {
        for ((filter, chip) in filterChips) {
            val selected = filter == activeFilter
            chip.setTextColor(Color.parseColor(if (selected) "#090B0E" else "#B9C4D0"))
            chip.background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor(if (selected) "#F2F4F7" else "#1E222B"))
            }
        }
    }

    private fun updateTelemetry() {
        val snap = ConnectionStateHolder.snapshot
        val phaseLabel = snap.phase.localizedName(this).replaceFirstChar(Char::uppercase)
        val device = listOfNotNull(snap.accessoryManufacturer, snap.accessoryModel)
            .joinToString(" / ")
            .ifEmpty { "-" }
        val screen = if (CarScreenInfo.width > 0 && CarScreenInfo.height > 0) {
            "${CarScreenInfo.width}×${CarScreenInfo.height}"
        } else {
            PerfStats.activeCarResolution
        }
        val videoMode = when (PerfStats.activeVideoMode) {
            "AA_PASSTHROUGH" -> getString(R.string.debug_video_mode_passthrough)
            "ENCODER" -> getString(R.string.debug_video_mode_encoder)
            else -> getString(R.string.debug_video_mode_idle)
        }
        val streamSummary = PerfStats.summary(this)
        val safety = PassthroughCircuitBreaker.statusSummary(this)
        telemetryView?.text = getString(
            R.string.debug_telemetry_template,
            phaseLabel,
            device,
            screen,
            videoMode,
            streamSummary,
            snap.bytesRead,
            snap.bytesWritten,
            snap.reconnectAttempts,
            safety,
            snap.lastError ?: "-",
        )
        val safetyTripped = PassthroughCircuitBreaker.shouldSkipPassthrough() ||
            PassthroughCircuitBreaker.quickFailureCount(this) > 0
        resetSafetyBtn?.visibility = if (safetyTripped) View.VISIBLE else View.GONE
    }

    private fun updateLogTail() {
        val lines = DiagnosticLogger.recentLines(200)
        val filtered = when (activeFilter) {
            LogFilter.ALL -> lines
            LogFilter.ERRORS -> lines.filter { line ->
                line.contains(" E ", ignoreCase = false) ||
                    line.contains(" W ", ignoreCase = false) ||
                    line.contains("FATAL", ignoreCase = true) ||
                    line.contains("error", ignoreCase = true) ||
                    line.contains("fail", ignoreCase = true) ||
                    line.contains("exception", ignoreCase = true) ||
                    line.contains("rejected", ignoreCase = true) ||
                    line.contains("MARKER", ignoreCase = true)
            }
            LogFilter.AA -> lines.filter { line ->
                line.contains("[aa-", ignoreCase = true) ||
                    line.contains("passthrough", ignoreCase = true) ||
                    line.contains("AA ", ignoreCase = false) ||
                    line.contains("MARKER", ignoreCase = true)
            }
            LogFilter.USB -> lines.filter { line ->
                line.contains("usb", ignoreCase = true) ||
                    line.contains("wifi", ignoreCase = true) ||
                    line.contains("[service]", ignoreCase = true) ||
                    line.contains("adb", ignoreCase = true) ||
                    line.contains("pxc", ignoreCase = true) ||
                    line.contains("[car-session]", ignoreCase = true) ||
                    line.contains("[telemetry]", ignoreCase = true) ||
                    line.contains("MARKER", ignoreCase = true)
            }
        }
        val tail = filtered.takeLast(80)
        logView?.text = if (tail.isEmpty()) {
            getString(R.string.debug_log_empty)
        } else {
            tail.joinToString("\n")
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun exportReportToMessenger(target: DiagnosticLogger.MessengerTarget, displayName: String) {
        val appContext = applicationContext
        Thread({
            val report = runCatching { DiagnosticLogger.createFullReportFile(appContext) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (report == null || !report.exists() || report.length() == 0L) {
                    Toast.makeText(this, R.string.logs_none, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val logger = DiagnosticLogger(this, "app")
                val caption = getString(R.string.logs_report_caption, report.name)
                val direct = logger.shareFileToMessengerIntent(report, target, caption)
                if (direct != null) {
                    Log.i(TAG, "exportReportToMessenger($displayName): sharing ${report.name} (${report.length()} bytes)")
                    Toast.makeText(this, getString(R.string.logs_sharing, report.name), Toast.LENGTH_SHORT).show()
                    runCatching { startActivity(direct) }.onFailure {
                        startActivity(Intent.createChooser(logger.shareFileIntent(report, caption), getString(R.string.logs_share)))
                    }
                } else {
                    Toast.makeText(
                        this,
                        getString(R.string.logs_messenger_not_installed, displayName),
                        Toast.LENGTH_SHORT,
                    ).show()
                    startActivity(
                        Intent.createChooser(
                            logger.shareFileIntent(report, caption),
                            getString(R.string.logs_share),
                        ),
                    )
                }
            }
        }, "ExportReportMessenger").apply { isDaemon = true }.start()
    }

    private fun exportFullReportGeneric() {
        val appContext = applicationContext
        Thread({
            val report = runCatching { DiagnosticLogger.createFullReportFile(appContext) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (report == null || !report.exists() || report.length() == 0L) {
                    Toast.makeText(this, R.string.logs_none, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val logger = DiagnosticLogger(this, "app")
                val caption = getString(R.string.logs_report_caption, report.name)
                Log.i(TAG, "exportFullReportGeneric: sharing ${report.name} (${report.length()} bytes)")
                Toast.makeText(this, getString(R.string.logs_sharing, report.name), Toast.LENGTH_SHORT).show()
                startActivity(
                    Intent.createChooser(
                        logger.shareFileIntent(report, caption),
                        getString(R.string.logs_share),
                    ),
                )
            }
        }, "ExportReportGeneric").apply { isDaemon = true }.start()
    }

    private fun clearLogs() {
        val appContext = applicationContext
        Thread({
            val cleared = DiagnosticLogger.clearAll(appContext)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                updateLogTail()
                Toast.makeText(
                    this,
                    if (cleared) R.string.logs_cleared else R.string.logs_clear_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }, "ClearDiagnosticLogs").start()
    }

    private fun saveReportToDownloads() {
        val appContext = applicationContext
        val logger = DiagnosticLogger(appContext, "app")
        Thread({
            val report = runCatching { DiagnosticLogger.createFullReportFile(appContext) }.getOrNull()
            if (report == null || !report.exists() || report.length() == 0L) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, R.string.logs_none, Toast.LENGTH_LONG).show()
                    }
                }
                return@Thread
            }
            val name = logger.saveToDownloads(report)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(
                        this,
                        if (name != null) getString(R.string.logs_saved, name) else getString(R.string.logs_save_failed),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }, "SaveReportToDownloads").apply { isDaemon = true }.start()
    }
}
