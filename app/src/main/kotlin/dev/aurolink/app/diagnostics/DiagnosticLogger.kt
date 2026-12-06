package dev.aurolink.app.diagnostics

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.core.content.FileProvider
import dev.aurolink.app.BuildConfig
import dev.aurolink.app.aa.PassthroughCircuitBreaker
import dev.aurolink.app.accessibility.HeadUnitServerLauncher
import dev.aurolink.app.connection.ConnectionStateHolder
import dev.aurolink.app.link.CarScreenInfo
import dev.aurolink.app.settings.AppSettings
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Writes timestamped lines to ONE shared, app-wide log file (no more
 * separate `aa-session-*.log` / `car-session-*.log` / `usb-sniff-*.log`
 * files that needed merging to read side by side) -- every subsystem's
 * [DiagnosticLogger] instance, whatever [tag] it's constructed with, writes
 * into the same rotating current file, each line prefixed with that tag.
 * Purely a diagnostic tool -- nothing it writes is consumed by the app
 * itself.
 */
class DiagnosticLogger(
    private val context: Context,
    private val tag: String,
    private val uriResolver: (File) -> Uri = { file ->
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    },
) {

    fun log(line: String) = write(context, System.currentTimeMillis(), "[$tag] $line")

    /** Synchronously writes and flushes a critical line (e.g. FATAL crash) bypassing async queue drops. */
    fun logSync(line: String) = writeSync(context, System.currentTimeMillis(), "[$tag] $line")

    /** Logs [bytes] as a classic hex+ASCII dump, [direction] e.g. "RX"/"TX". */
    fun logBytes(direction: String, bytes: ByteArray, length: Int) {
        val hex = StringBuilder()
        val ascii = StringBuilder()
        for (i in 0 until length) {
            val b = bytes[i]
            hex.append(String.format("%02X ", b))
            ascii.append(if (b in 0x20..0x7e) b.toInt().toChar() else '.')
        }
        log("$direction ($length bytes): $hex | $ascii")
    }

    fun latestLogFile(): File = flushedCurrentFile(context)

    /** Builds a share-sheet [Intent] for the current log file. */
    fun shareLatestIntent(): Intent = shareFileIntent(latestLogFile())

    enum class MessengerTarget(val packages: List<String>) {
        TELEGRAM(
            listOf(
                "org.telegram.messenger",
                "org.telegram.messenger.web",
                "org.thunderdog.challegram",
            ),
        ),
        MAX(listOf("ru.oneme.app")),
    }

    fun shareFileIntent(file: File, caption: String? = null): Intent {
        val uri: Uri = uriResolver(file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            if (!caption.isNullOrBlank()) {
                putExtra(Intent.EXTRA_TEXT, caption)
            }
            clipData = android.content.ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /**
     * Resolves an installed package for [target] that can receive `ACTION_SEND` (`text/plain`),
     * or null if the messenger is not installed on this device.
     */
    fun resolveMessengerPackage(target: MessengerTarget): String? {
        val pm = context.packageManager
        for (pkg in target.packages) {
            val probe = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                setPackage(pkg)
            }
            if (pm.resolveActivity(probe, 0) != null) {
                return pkg
            }
        }
        return null
    }

    /**
     * Builds a direct share [Intent] targeting [target] (Telegram or MAX) if installed,
     * returning `intent to true` for a direct match or `null` if not installed.
     */
    fun shareFileToMessengerIntent(file: File, target: MessengerTarget, caption: String? = null): Intent? {
        val pkg = resolveMessengerPackage(target) ?: return null
        return shareFileIntent(file, caption).apply {
            setPackage(pkg)
        }
    }

    /**
     * Copies [file] into the public Downloads collection via MediaStore --
     * no WRITE_EXTERNAL_STORAGE permission needed (scoped storage, API 29+,
     * same as this app's minSdk), and unlike the share-sheet export this
     * lands directly in the Downloads app/folder with nothing further to
     * tap. Returns the saved file's display name, or null on failure.
     */
    fun saveToDownloads(file: File): String? {
        val name = if (file.name.startsWith("aurolink-", ignoreCase = true)) {
            file.name
        } else {
            "AuroLink-${file.name}"
        }
        val resolver = context.contentResolver
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
            put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
        }
        val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        return runCatching {
            val stream = resolver.openOutputStream(uri) ?: error("openOutputStream returned null")
            stream.use { out -> file.inputStream().use { it.copyTo(out) } }
            name
        }.onFailure {
            runCatching { resolver.delete(uri, null, null) }
        }.getOrNull()
    }

    companion object {
        private const val MAX_BYTES_PER_FILE = 2L * 1024 * 1024 // 2 MiB, then roll over
        private const val MAX_LOG_FILES = 3
        private const val MAX_REPORT_FILES = 1
        private const val MAX_REPORT_LOG_BYTES = 3L * 1024 * 1024 // cap merged report to 3 MiB for fast sharing
        internal const val MAX_LOG_AGE_MS = 3L * 24 * 60 * 60 * 1000 // auto-expire logs older than 3 days
        internal const val MAX_REPORT_AGE_MS = 24L * 60 * 60 * 1000 // auto-expire exported reports older than 24h
        private const val MAX_QUEUE_CAPACITY = 4096
        private const val MAX_RING_LINES = 400
        private val TIMESTAMP_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)

        private data class PendingLog(val context: Context, val formatted: String)

        private val ringLock = Any()
        private val reportLock = Any()
        private val ioLock = Any()
        private val reportSequence = AtomicLong(0)
        private val recentBuffer = ArrayDeque<String>(MAX_RING_LINES)
        private val markerCounter = AtomicInteger(0)

        // Bounded queue + dedicated consumer thread keeps disk I/O off caller threads while allowing
        // flushedCurrentFile() to drain all pending entries directly under ioLock (never losing tail
        // lines to DiscardOldestPolicy evicting a flush task).
        private val pendingQueue = ArrayBlockingQueue<PendingLog>(MAX_QUEUE_CAPACITY)
        private val pruneExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "DiagnosticLogger-prune").apply { isDaemon = true }
        }
        @Suppress("unused")
        private val writerThread = Thread({
            while (true) {
                try {
                    val first = pendingQueue.take()
                    val rotated = synchronized(ioLock) {
                        var pruneTarget = writeEntryLocked(first)
                        var drained = 0
                        while (drained < 256) {
                            val next = pendingQueue.poll() ?: break
                            val nextPrune = writeEntryLocked(next)
                            if (nextPrune != null) pruneTarget = nextPrune
                            drained++
                        }
                        if (pendingQueue.isEmpty()) runCatching { out?.flush() }
                        pruneTarget
                    }
                    rotated?.let { (dir, keep) -> schedulePruneOldFiles(dir, keep) }
                } catch (_: InterruptedException) {
                    // Keep daemon consumer alive across accidental interrupts.
                } catch (_: Throwable) {
                }
            }
        }, "DiagnosticLogger").apply {
            isDaemon = true
            start()
        }

        @Volatile
        private var currentFileRef: File? = null
        private var out: Writer? = null
        private var bytesWritten = 0L
        private var fileSequence = 0L

        private fun enqueuePending(entry: PendingLog) {
            while (!pendingQueue.offer(entry)) {
                pendingQueue.poll()
            }
        }

        private fun schedulePruneOldFiles(dir: File, keep: File?) {
            runCatching {
                pruneExecutor.execute {
                    runCatching { pruneOldFiles(dir, keep) }
                }
            }
        }

        private fun logDir(context: Context): File {
            val base = context.filesDir ?: context.getExternalFilesDir(null)
            return File(base, "logs").apply { mkdirs() }
        }

        private fun pruneOldFiles(dir: File, keep: File?, nowMs: Long = System.currentTimeMillis()) = synchronized(reportLock) {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") } ?: return
            val remaining = mutableListOf<File>()
            for (file in files) {
                if (file != keep && nowMs - file.lastModified() > MAX_LOG_AGE_MS) {
                    runCatching { file.delete() }
                } else {
                    remaining += file
                }
            }
            if (remaining.size <= MAX_LOG_FILES) return
            remaining.sortedBy { it.lastModified() }
                .filter { it != keep }
                .take((remaining.size - MAX_LOG_FILES).coerceAtLeast(0))
                .forEach { runCatching { it.delete() } }
        }

        private fun pruneOldReports(dir: File, keep: File?, nowMs: Long = System.currentTimeMillis()) = synchronized(reportLock) {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".tmp") }
                ?.forEach { runCatching { it.delete() } }

            val reports = dir.listFiles { f ->
                f.isFile && f.name.startsWith("aurolink-report-") && f.name.endsWith(".txt")
            } ?: return
            val remaining = mutableListOf<File>()
            for (report in reports) {
                if (report != keep && nowMs - report.lastModified() > MAX_REPORT_AGE_MS) {
                    runCatching { report.delete() }
                } else {
                    remaining += report
                }
            }
            if (remaining.size <= MAX_REPORT_FILES) return
            remaining.sortedBy { it.lastModified() }
                .filter { it != keep }
                .take((remaining.size - MAX_REPORT_FILES).coerceAtLeast(0))
                .forEach { runCatching { it.delete() } }
        }

        /**
         * Asynchronously removes expired logs (>3 days), expired exported reports (>24h),
         * excess rotated files, and any orphaned temporary files so storage stays tightly bounded.
         */
        fun pruneStaleFiles(context: Context, nowMs: Long = System.currentTimeMillis()) {
            val appCtx = context.applicationContext ?: context
            runCatching {
                pruneExecutor.execute {
                    runCatching { pruneStaleFilesNow(appCtx, nowMs) }
                }
            }
        }

        internal fun pruneStaleFilesNow(context: Context, nowMs: Long = System.currentTimeMillis()) {
            val appCtx = context.applicationContext ?: context
            val dir = logDir(appCtx)
            synchronized(reportLock) {
                pruneOldFiles(dir, currentFileRef, nowMs)
                pruneOldReports(dir, keep = null, nowMs = nowMs)
            }
        }

        /**
         * Caller MUST hold [ioLock] and MUST NOT acquire [reportLock] inside [ioLock].
         * Returns `(file, pruneTarget)` where `pruneTarget` (if non-null) should be pruned
         * asynchronously after releasing [ioLock].
         */
        private fun currentFileLocked(context: Context): Pair<File, Pair<File, File>?> {
            val existing = currentFileRef
            if (existing != null && out != null && bytesWritten <= MAX_BYTES_PER_FILE) return existing to null
            runCatching { out?.close() }
            val dir = logDir(context)
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
            val seq = ++fileSequence
            val file = File(dir, "aurolink-$stamp-$seq.log")
            out = BufferedWriter(FileWriter(file, true))
            bytesWritten = file.length()
            currentFileRef = file
            return file to (dir to file)
        }

        /** Caller holds [ioLock]. */
        private fun writeEntryLocked(entry: PendingLog): Pair<File, File>? {
            var rotated: Pair<File, File>? = null
            runCatching {
                val (_, pruneTarget) = currentFileLocked(entry.context)
                rotated = pruneTarget
                val text = "${entry.formatted}\n"
                out?.write(text)
                bytesWritten += text.toByteArray(Charsets.UTF_8).size
            }
            return rotated
        }

        /** Caller holds [ioLock]. Drains all queued log entries up to current queue depth. */
        private fun drainPendingLocked(): Pair<File, File>? {
            var lastRotated: Pair<File, File>? = null
            var remaining = pendingQueue.size.coerceAtLeast(1)
            while (remaining-- > 0) {
                val entry = pendingQueue.poll() ?: break
                val rotated = writeEntryLocked(entry)
                if (rotated != null) lastRotated = rotated
            }
            return lastRotated
        }

        private fun write(context: Context, timeMs: Long, line: String) {
            val appCtx = context.applicationContext ?: context
            val formatted = "${synchronized(TIMESTAMP_FORMAT) { TIMESTAMP_FORMAT.format(Date(timeMs)) }}  $line"
            synchronized(ringLock) {
                if (recentBuffer.size >= MAX_RING_LINES) recentBuffer.removeFirst()
                recentBuffer.addLast(formatted)
            }
            enqueuePending(PendingLog(appCtx, formatted))
        }

        private fun writeSync(context: Context, timeMs: Long, line: String) {
            val appCtx = context.applicationContext ?: context
            val formatted = "${synchronized(TIMESTAMP_FORMAT) { TIMESTAMP_FORMAT.format(Date(timeMs)) }}  $line"
            synchronized(ringLock) {
                if (recentBuffer.size >= MAX_RING_LINES) recentBuffer.removeFirst()
                recentBuffer.addLast(formatted)
            }
            val rotated = synchronized(ioLock) {
                var pruneTarget = drainPendingLocked()
                val syncPrune = writeEntryLocked(PendingLog(appCtx, formatted))
                if (syncPrune != null) pruneTarget = syncPrune
                runCatching { out?.flush() }
                pruneTarget
            }
            rotated?.let { (dir, keep) -> schedulePruneOldFiles(dir, keep) }
        }

        /** Fast, non-blocking snapshot of the latest in-memory log lines for the live debug console. */
        fun recentLines(limit: Int = 250): List<String> = synchronized(ringLock) {
            if (recentBuffer.isEmpty()) return emptyList()
            val list = ArrayList<String>(recentBuffer.size)
            list.addAll(recentBuffer)
            if (list.size > limit) list.subList(list.size - limit, list.size).toList() else list
        }

        /** Writes a prominent numbered marker + live state snapshot into the log for post-drive analysis. */
        fun recordMarker(context: Context, note: String = ""): Int {
            val id = markerCounter.incrementAndGet()
            val snap = ConnectionStateHolder.snapshot
            val suffix = if (note.isNotBlank()) " note=$note" else ""
            val summary = "=== USER MARKER #$id$suffix === " +
                "phase=${snap.phase} mode=${PerfStats.activeVideoMode} car=${CarScreenInfo.width}x${CarScreenInfo.height} " +
                "mirror=${PerfStats.mirrorFps.toInt()}fps/${PerfStats.mirrorKbps.toInt()}kbps " +
                "aa=${PerfStats.aaFps.toInt()}fps/${PerfStats.aaKbps.toInt()}kbps " +
                "drops=${PerfStats.mirrorFramesDropped} rx=${snap.bytesRead} tx=${snap.bytesWritten} " +
                "err=${snap.lastError ?: "-"} safety=${PassthroughCircuitBreaker.statusSummary(context)}"
            write(context, System.currentTimeMillis(), "[marker] $summary")
            return id
        }

        /** Human-readable diagnostic header capturing device, build, settings, permissions, and live state. */
        fun buildDiagnosticSnapshot(context: Context): String {
            val appCtx = context.applicationContext ?: context
            val snap = ConnectionStateHolder.snapshot
            val now = synchronized(TIMESTAMP_FORMAT) { TIMESTAMP_FORMAT.format(Date()) }
            val a11y = runCatching { HeadUnitServerLauncher.isAccessibilityServiceEnabled(appCtx) }.getOrDefault(false)
            val battery = runCatching {
                appCtx.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(appCtx.packageName) == true
            }.getOrDefault(false)
            val mic = runCatching {
                appCtx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            val notify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || runCatching {
                appCtx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            val wifiDirectPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching {
                    appCtx.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
            } else {
                runCatching {
                    appCtx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
            }
            val usbSnapshot = runCatching {
                val um = appCtx.getSystemService(UsbManager::class.java)
                val list = um?.accessoryList
                if (list.isNullOrEmpty()) {
                    "none"
                } else {
                    list.joinToString(", ") { acc ->
                        val perm = runCatching { um.hasPermission(acc) }.getOrDefault(false)
                        "${acc.manufacturer}/${acc.model}(perm=$perm)"
                    }
                }
            }.getOrDefault("error")
            val btOutputs = runCatching {
                val am = appCtx.getSystemService(AudioManager::class.java)
                am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    ?.filter { dev ->
                        dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET || dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
                    }
                    ?.joinToString(", ") { "${it.productName}(type=${it.type})" }
                    ?.ifEmpty { "none" } ?: "unavailable"
            }.getOrDefault("error")

            return buildString {
                appendLine("================ AUROLINK DIAGNOSTIC REPORT ================")
                appendLine("generatedAt: $now")
                appendLine("app: versionName=${BuildConfig.VERSION_NAME} versionCode=${BuildConfig.VERSION_CODE} gitSha=${BuildConfig.GIT_SHA}")
                appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL} (device=${Build.DEVICE}, Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
                appendLine("locale: ${appCtx.resources.configuration.locales[0]}")
                appendLine("--- CONNECTION & RUNTIME ---")
                appendLine("phase: ${snap.phase} transport=${snap.transportMode}")
                appendLine("accessory: ${snap.accessoryManufacturer ?: "-"} / ${snap.accessoryModel ?: "-"}")
                appendLine("usbAccessories: $usbSnapshot")
                appendLine("wifiCar: name=${AppSettings.lastWifiCarName(appCtx) ?: "-"} addr=${AppSettings.lastWifiCarAddress(appCtx) ?: "-"}")
                appendLine("bytes: read=${snap.bytesRead} written=${snap.bytesWritten} reconnectAttempts=${snap.reconnectAttempts}")
                appendLine("lastError: ${snap.lastError ?: "-"}")
                appendLine("carScreenInfo: ${CarScreenInfo.width}x${CarScreenInfo.height} portrait=${CarScreenInfo.isPortrait} btMac=${CarScreenInfo.bluetoothAddress ?: "-"}")
                appendLine("videoPipeline: mode=${PerfStats.activeVideoMode} activeRes=${PerfStats.activeCarResolution}")
                appendLine("perf: mirror=${PerfStats.mirrorFps.toInt()}fps/${PerfStats.mirrorKbps.toInt()}kbps aa=${PerfStats.aaFps.toInt()}fps/${PerfStats.aaKbps.toInt()}kbps drops=${PerfStats.mirrorFramesDropped} aaReconnects=${PerfStats.aaReconnects}")
                appendLine("aaDecode: ${PerfStats.aaDecodeSummary(null)}")
                appendLine("huSafety: ${PassthroughCircuitBreaker.statusSummary(appCtx)}")
                appendLine("--- READINESS & AUDIO ---")
                appendLine("permissions: accessibility=$a11y batteryExempt=$battery mic=$mic notifications=$notify wifiDirect=$wifiDirectPerm")
                appendLine("network: ${dev.aurolink.app.wifi.WifiNetworkDiagnostics.summarizeActiveNetworks(appCtx)}")
                appendLine("btAudioOutputs: $btOutputs")
                appendLine("--- SETTINGS ---")
                appendLine("debugMode=${AppSettings.debugMode(appCtx)} verboseLogging=${AppSettings.verboseLogging(appCtx)} debugOverlay=${AppSettings.debugOverlay(appCtx)} autoSaveCrash=${AppSettings.autoSaveCrashLog(appCtx)}")
                appendLine("aaAutoLaunch=${AppSettings.aaAutoLaunch(appCtx)} transparentMode=${AppSettings.aaTransparentMode(appCtx)} directH264=${AppSettings.aaDirectH264(appCtx)}")
                appendLine("orientation=${AppSettings.carOrientation(appCtx)} resMode=${AppSettings.resolutionMode(appCtx)} customRes=${AppSettings.customResolution(appCtx)} force720p=${AppSettings.videoDownscale720p(appCtx)}")
                appendLine("fps=${AppSettings.frameRate(appCtx)} bitrateKbps=${AppSettings.videoBitrateKbps(appCtx)} dpiAuto=${AppSettings.videoDpiAuto(appCtx)} dpiManual=${AppSettings.manualVideoDpi(appCtx)}")
                appendLine("fillMode=${AppSettings.aaFillMode(appCtx)} autoCrop=${AppSettings.aaAutoCrop(appCtx)} audioRoute=${AppSettings.aaAudioRoute(appCtx)}")
                appendLine("autoStartServer=${AppSettings.autoStartHeadUnitServer(appCtx)} autoReconnectUsb=${AppSettings.autoReconnectUsb(appCtx)} carColor=${AppSettings.carBodyColor(appCtx).key}")
                appendLine("============================================================")
            }
        }

        /**
         * Creates a single self-contained report file combining the diagnostic snapshot header
         * and the chronologically merged recent log files (capped to [MAX_REPORT_LOG_BYTES]).
         */
        fun createFullReportFile(context: Context): File {
            val appCtx = context.applicationContext ?: context
            flushedCurrentFile(appCtx)
            return synchronized(reportLock) {
                val dir = logDir(appCtx)
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
                val report = File(dir, "aurolink-report-$stamp-${reportSequence.incrementAndGet()}.txt")
                val temporary = File(dir, ".${report.name}.tmp")
                try {
                    val logFiles = (dir.listFiles { f -> f.isFile && f.name.endsWith(".log") } ?: emptyArray())
                        .sortedBy { it.lastModified() }

                    var remainingBudget = MAX_REPORT_LOG_BYTES
                    val selected = ArrayDeque<Pair<File, Long>>()
                    for (i in logFiles.indices.reversed()) {
                        val f = logFiles[i]
                        val len = f.length()
                        if (len <= 0L) continue
                        if (len <= remainingBudget) {
                            selected.addFirst(f to 0L)
                            remainingBudget -= len
                        } else {
                            if (remainingBudget > 0L) selected.addFirst(f to (len - remainingBudget))
                            break
                        }
                    }

                    BufferedWriter(FileWriter(temporary, false)).use { writerOut ->
                        writerOut.write(buildDiagnosticSnapshot(appCtx))
                        writerOut.write("\n")
                        if (selected.isEmpty()) {
                            writerOut.write("--- LOGS (in-memory tail) ---\n")
                            for (line in recentLines(MAX_RING_LINES)) {
                                writerOut.write(line)
                                writerOut.write("\n")
                            }
                        } else {
                            for ((file, offset) in selected) {
                                writerOut.write("\n--- FILE: ${file.name} (${file.length()} bytes, offset=$offset) ---\n")
                                file.inputStream().use { input ->
                                    var toSkip = offset
                                    while (toSkip > 0L) {
                                        val skipped = input.skip(toSkip)
                                        if (skipped <= 0L) break
                                        toSkip -= skipped
                                    }
                                    if (offset > 0L) {
                                        while (true) {
                                            val byte = input.read()
                                            if (byte == -1 || byte == '\n'.code) break
                                        }
                                    }
                                    input.reader(Charsets.UTF_8).use { reader ->
                                        val buffer = CharArray(8192)
                                        while (true) {
                                            val read = reader.read(buffer)
                                            if (read <= 0) break
                                            writerOut.write(buffer, 0, read)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (!temporary.renameTo(report)) {
                        throw java.io.IOException("Could not publish diagnostic report ${report.name}")
                    }
                    pruneOldReports(dir, report)
                    report
                } finally {
                    if (temporary.exists()) temporary.delete()
                }
            }
        }

        private fun flushedCurrentFile(context: Context): File {
            val appCtx = context.applicationContext ?: context
            var rotated: Pair<File, File>? = null
            val file = runCatching {
                synchronized(ioLock) {
                    rotated = drainPendingLocked()
                    val (current, openedPrune) = currentFileLocked(appCtx)
                    if (openedPrune != null) rotated = openedPrune
                    out?.flush()
                    current
                }
            }.getOrElse { currentFileRef ?: File(logDir(appCtx), "aurolink.log") }
            rotated?.let { (dir, keep) -> schedulePruneOldFiles(dir, keep) }
            return file
        }

        /** Deletes every rolled-over log file and starts fresh on the next write. */
        fun clearAll(context: Context): Boolean {
            val appCtx = context.applicationContext ?: context
            return runCatching {
                synchronized(reportLock) {
                    synchronized(ioLock) {
                        pendingQueue.clear()
                        synchronized(ringLock) { recentBuffer.clear() }
                        markerCounter.set(0)
                        runCatching { out?.close() }
                        out = null
                        bytesWritten = 0L
                        currentFileRef = null
                        logDir(appCtx).listFiles()?.forEach { it.delete() }
                    }
                }
                true
            }.getOrDefault(false)
        }
    }
}
