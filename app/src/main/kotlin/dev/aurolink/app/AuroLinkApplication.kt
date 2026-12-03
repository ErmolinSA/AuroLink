package dev.aurolink.app

import android.app.Application
import android.os.Process
import android.util.Log
import dev.aurolink.app.diagnostics.DiagnosticLogger
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Starts a persistent, in-app logger the moment the process starts, so
 * diagnostic data stops depending on a live adb/wireless-debugging
 * connection staying up (that connection has repeatedly died mid-test this
 * session -- see claude/roadmap.md). Captures this process's own logcat
 * output, crashes included, to a rotating on-device file via
 * [DiagnosticLogger]. For now this overlaps with the USB sniffer's own
 * logging (both land in the same logs/ directory) rather than being fully
 * separate -- that's deliberate for now, not a final design.
 */
class AuroLinkApplication : Application() {

    private val logger by lazy { DiagnosticLogger(this, "app") }

    override fun attachBaseContext(base: android.content.Context) {
        super.attachBaseContext(RussianLocale.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        RussianLocale.applyApplicationLocale(this)
        DiagnosticLogger.pruneStaleFiles(this)
        dev.aurolink.app.update.UpdateChecker.pruneOldDownloads(this)
        installCrashLogger()
        startSelfLogcatCapture()
        // Carry a previous crash's full trace into THIS launch's own log
        // file (a new file per launch -- see DiagnosticLogger.currentFile())
        // rather than leaving it stuck in whatever old file was open when it
        // happened. Doesn't clear the marker -- MainActivity's
        // consumeLastCrash() still does that for the one-time Toast.
        dev.aurolink.app.diagnostics.CrashMarker.peekLastCrashTrace(this)?.let { trace ->
            logger.log("Previous run crashed -- carried forward from the crash marker:\n$trace")
        }
        // Confirmed necessary live: a log once showed behavior that didn't
        // match the current source at all, with no way to tell from the log
        // itself whether that was a real regression or just an install that
        // silently didn't take (older APK still running). Stamping the
        // exact build identity at startup removes that ambiguity for good.
        logger.log("AuroLinkApplication.onCreate build=${dev.aurolink.app.BuildConfig.GIT_SHA} versionName=${dev.aurolink.app.BuildConfig.VERSION_NAME}")
    }

    /**
     * Beyond logging the crash (which was already happening), this now also
     * leaves a one-shot marker so the *next* launch can tell the user it
     * crashed last time instead of that only being visible by digging
     * through an exported log (see [dev.aurolink.app.diagnostics.CrashMarker]).
     * Purely local -- no network upload, there's no backend to send it to.
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                logger.logSync("FATAL on ${thread.name}: ${Log.getStackTraceString(throwable)}")
            }
            runCatching { dev.aurolink.app.diagnostics.CrashMarker.recordCrash(this, thread.name, throwable) }
            // Owner asked for this directly: a crash log saved automatically,
            // not something to go dig out of Developer tools after the fact.
            // Runs synchronously here, before the default handler terminates
            // the process -- a single small file copy comfortably finishes
            // in that window.
            runCatching {
                if (dev.aurolink.app.settings.AppSettings.autoSaveCrashLog(this)) {
                    logger.saveToDownloads(logger.latestLogFile())
                }
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /**
     * Apps can read their own process's logcat output without any special
     * permission -- logd scopes what a non-system UID sees to itself. The
     * explicit --pid makes that intent clear rather than relying on it.
     */
    private fun startSelfLogcatCapture() {
        Thread({
            var process: java.lang.Process? = null
            try {
                val pid = Process.myPid().toString()
                process = ProcessBuilder("logcat", "-v", "threadtime", "--pid", pid)
                    .redirectErrorStream(true)
                    .start()
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (shouldPersistLogcatLine(line, dev.aurolink.app.settings.AppSettings.debugMode(this))) {
                            logger.log(line)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Self-logcat capture failed to start", e)
            } finally {
                runCatching { process?.destroy() }
            }
        }, "SelfLogcatCapture").apply { isDaemon = true }.start()
    }

    companion object {
        private const val TAG = "AuroLinkApplication"

        /**
         * In normal release usage (`debugMode == false`), skip noisy system V/D/I logcat chatter
         * (HWUI, gralloc, ViewRootImpl) and keep only warnings/errors/fatals so phone storage
         * stays clean. Structured [DiagnosticLogger.log] events and crashes are still recorded.
         * Toggling Debug Mode on immediately captures full threadtime logcat without restarting.
         */
        internal fun shouldPersistLogcatLine(line: String, debugMode: Boolean): Boolean {
            if (debugMode) return true
            val level = parseThreadtimeLevel(line) ?: return false
            return level == 'W' || level == 'E' || level == 'F' || level == 'A'
        }

        private fun parseThreadtimeLevel(line: String): Char? {
            // Format: "MM-DD HH:MM:SS.mmm  PID  TID L Tag: message"
            var index = 0
            val len = line.length
            var tokenIndex = 0
            while (index < len) {
                while (index < len && line[index] == ' ') index++
                if (index >= len) return null
                val start = index
                while (index < len && line[index] != ' ') index++
                if (tokenIndex == 4) {
                    return if (index - start == 1) line[start] else null
                }
                tokenIndex++
            }
            return null
        }
    }
}
