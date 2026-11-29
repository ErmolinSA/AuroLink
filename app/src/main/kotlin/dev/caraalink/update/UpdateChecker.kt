package dev.caraalink.update

import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import dev.caraalink.BuildConfig
import dev.caraalink.R
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.settings.AppSettings
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub for something newer than this install: a tagged Release
 * (Stable channel) or the rolling `dev` pre-release
 * (`.github/workflows/android-ci.yml`'s "Publish rolling dev pre-release"
 * step -- overwritten on every push to `main` with the latest debug APK).
 * Downloads the APK asset itself and hands it to the system installer --
 * previously this just opened the release page and left the user to find
 * and tap the asset themselves.
 */
object UpdateChecker {

    private const val OWNER = "ErmolinSA"
    private const val REPO = "AuroLink"
    private const val DEV_RELEASE_TAG = "dev"
    private const val CHANNEL_ID = "app_updates"
    private const val NOTIFICATION_ID = 4
    private const val NOTIFICATION_ID_INSTALL_READY = 5
    private const val PREF_LAST_AUTO_CHECK_MS = "update_last_auto_check_ms"
    private const val PREF_DOWNLOAD_ID = "update_download_id"
    private const val PREF_DOWNLOAD_PATH = "update_download_path"
    private const val PREF_DOWNLOAD_TITLE = "update_download_title"
    private const val AUTO_CHECK_COOLDOWN_MS = 6L * 60 * 60 * 1000 // 6 hours
    private const val STALE_APK_AGE_MS = 24L * 60 * 60 * 1000 // 24 hours
    const val EXTRA_CHECK_UPDATE = "dev.caraalink.extra.CHECK_UPDATE"
    const val EXTRA_INSTALL_DOWNLOADED_UPDATE = "dev.caraalink.extra.INSTALL_DOWNLOADED_UPDATE"

    /** Removes leftover downloaded update APKs so they don't linger in app storage after install. */
    fun pruneOldDownloads(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val appContext = context.applicationContext
        Thread({
            runCatching {
                val baseDir = appContext.getExternalFilesDir(null) ?: return@runCatching
                val dir = File(baseDir, "updates")
                if (!dir.isDirectory) return@runCatching
                val activePath = androidx.preference.PreferenceManager
                    .getDefaultSharedPreferences(appContext)
                    .getString(PREF_DOWNLOAD_PATH, null)
                dir.listFiles { f -> f.isFile && f.name.endsWith(".apk", ignoreCase = true) }
                    ?.forEach { file ->
                        val isActive = activePath != null && file.path == activePath
                        val isExpired = nowMs - file.lastModified() > STALE_APK_AGE_MS
                        if (!isActive || isExpired) {
                            runCatching { file.delete() }
                        }
                    }
            }
        }, "UpdatePrune").apply { isDaemon = true }.start()
    }

    @Volatile
    private var downloadInFlight = false
    private val observedDownloadIds = mutableSetOf<Long>()

    /** [apkUrl] is null if the release has no `.apk` asset attached (nothing to auto-download). */
    private data class UpdateInfo(val title: String, val htmlUrl: String, val apkUrl: String?)

    private fun logger(context: Context) = DiagnosticLogger(context.applicationContext, "update-checker")

    /** Called from MainActivity.onCreate() -- silent unless something newer actually exists. */
    fun checkIfDue(context: Context) {
        if (!AppSettings.updateAutoCheck(context)) return
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val lastCheck = prefs.getLong(PREF_LAST_AUTO_CHECK_MS, 0L)
        val now = System.currentTimeMillis()
        if (now - lastCheck < AUTO_CHECK_COOLDOWN_MS) return
        prefs.edit().putLong(PREF_LAST_AUTO_CHECK_MS, now).apply()
        checkNow(context, manual = false)
    }

    /** [manual] controls whether a "you're up to date" / error Toast shows; a found update always prompts. */
    fun checkNow(context: Context, manual: Boolean) {
        val appContext = context.applicationContext
        Thread({
            val result = runCatching {
                when (AppSettings.updateChannel(appContext)) {
                    AppSettings.UpdateChannel.STABLE -> checkStable(appContext)
                    AppSettings.UpdateChannel.DEV -> checkDev(appContext)
                }
            }
            val outcome = result.getOrNull()
            logger(appContext).log("update check (${AppSettings.updateChannel(appContext)}): ${result.exceptionOrNull() ?: outcome ?: "up to date"}")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                when {
                    result.isFailure -> if (manual) {
                        val err = result.exceptionOrNull()
                        val detail = err?.message?.takeIf { it.isNotBlank() } ?: err?.javaClass?.simpleName ?: "?"
                        toast(appContext, appContext.getString(R.string.update_check_failed, detail))
                    }
                    outcome != null -> promptUpdate(context, outcome)
                    manual -> {
                        val channel = if (AppSettings.updateChannel(appContext) == AppSettings.UpdateChannel.DEV) {
                            R.string.update_dev_build
                        } else {
                            R.string.update_release
                        }
                        toast(appContext, appContext.getString(R.string.update_latest, appContext.getString(channel)))
                    }
                }
            }
        }, "UpdateChecker").apply { isDaemon = true }.start()
    }

    /**
     * Returns info for a newer tagged release, else null. `/releases/latest`
     * is a hard 404 (not an empty list) when the repo has never had a single
     * Release published -- the owner cuts those manually, so a dev build
     * like this one will hit that until the first one ever exists. That's
     * "nothing to compare against", not a failure -- treated as up to date,
     * no error surfaced.
     */
    /** Dotted version numbers compared part by part, so 1.10 beats 1.9; missing parts count as 0. */
    internal fun isNewer(latest: String, installed: String): Boolean {
        fun parts(version: String) = version.removePrefix("v").split('.').map { part ->
            part.takeWhile(Char::isDigit).toIntOrNull() ?: 0
        }
        val latestParts = parts(latest)
        val installedParts = parts(installed)
        for (i in 0 until maxOf(latestParts.size, installedParts.size)) {
            val latestPart = latestParts.getOrElse(i) { 0 }
            val installedPart = installedParts.getOrElse(i) { 0 }
            if (latestPart != installedPart) return latestPart > installedPart
        }
        return false
    }

    private fun checkStable(context: Context): UpdateInfo? {
        val body = get("https://api.github.com/repos/$OWNER/$REPO/releases/latest") ?: return null
        val json = JSONObject(body)
        val tag = json.getString("tag_name").removePrefix("v")
        if (!isNewer(tag, BuildConfig.VERSION_NAME)) return null
        return UpdateInfo(context.getString(R.string.update_available, tag), json.getString("html_url"), apkAssetUrl(json))
    }

    /**
     * Returns info for the rolling `dev` pre-release's build if it's newer
     * than this install, else null. Two calls: the Release itself (for its
     * APK asset + page URL) and the git ref the `dev` tag actually points at
     * (to resolve it to a commit, since the Release API's own JSON doesn't
     * include that). No Release published under that tag yet -> nothing to
     * compare against, same as Stable's no-releases-yet case.
     */
    private fun checkDev(context: Context): UpdateInfo? {
        val releaseBody = get("https://api.github.com/repos/$OWNER/$REPO/releases/tags/$DEV_RELEASE_TAG") ?: return null
        val release = JSONObject(releaseBody)
        val refBody = get("https://api.github.com/repos/$OWNER/$REPO/git/ref/tags/$DEV_RELEASE_TAG") ?: return null
        val sha = JSONObject(refBody).getJSONObject("object").getString("sha").take(BuildConfig.GIT_SHA.length)
        if (sha == BuildConfig.GIT_SHA || BuildConfig.GIT_SHA == "unknown") return null
        return UpdateInfo(context.getString(R.string.update_dev_updated, sha), release.getString("html_url"), apkAssetUrl(release))
    }

    /** First `.apk` asset's direct download URL, or null if the release has none attached. */
    private fun apkAssetUrl(release: JSONObject): String? {
        val assets = release.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            if (asset.getString("name").endsWith(".apk")) return asset.getString("browser_download_url")
        }
        return null
    }

    /** null on a 404 (nothing there to compare against); throws on any other non-2xx. */
    private fun get(url: String): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "CarAALink/${BuildConfig.VERSION_NAME}")
        }
        return try {
            when (conn.responseCode) {
                in 200..299 -> conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                404 -> null
                else -> error("HTTP ${conn.responseCode}")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun toast(context: Context, text: String) =
        Toast.makeText(context.applicationContext, text, Toast.LENGTH_LONG).show()

    private fun isSafeHttpsUrl(url: String?): Boolean =
        url != null && url.startsWith("https://", ignoreCase = true)

    private fun promptUpdate(context: Context, info: UpdateInfo) {
        notify(context.applicationContext, info)
        val activity = context as? android.app.Activity ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        val hasSafeApk = isSafeHttpsUrl(info.apkUrl)
        AlertDialog.Builder(activity)
            .setTitle(info.title)
            .setMessage(
                activity.getString(if (hasSafeApk) R.string.update_install_now else R.string.update_no_apk),
            )
            .setPositiveButton(R.string.update_download) { _, _ ->
                if (hasSafeApk) {
                    downloadAndInstall(activity, info.apkUrl!!, info.title)
                } else if (isSafeHttpsUrl(info.htmlUrl)) {
                    openPage(activity, info.htmlUrl)
                }
            }
            .setNegativeButton(R.string.update_later, null)
            .show()
    }

    private fun openPage(context: Context, url: String) {
        if (!isSafeHttpsUrl(url)) return
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun downloadAndInstall(context: Context, apkUrl: String, title: String) {
        if (!isSafeHttpsUrl(apkUrl)) return
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !appContext.packageManager.canRequestPackageInstalls()) {
            toast(appContext, appContext.getString(R.string.update_allow_unknown_sources))
            runCatching {
                context.startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${appContext.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return
        }
        if (resumePendingDownload(context)) return
        if (downloadInFlight) {
            toast(appContext, appContext.getString(R.string.update_downloading))
            return
        }
        val baseDir = appContext.getExternalFilesDir(null) ?: run {
            toast(appContext, appContext.getString(R.string.update_download_failed))
            return
        }
        val dir = File(baseDir, "updates").apply { mkdirs() }
        val dest = File(dir, "update-${System.currentTimeMillis()}.apk")
        val request = DownloadManager.Request(Uri.parse(apkUrl))
            .setTitle(title)
            .setDescription(appContext.getString(R.string.update_downloading))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationUri(Uri.fromFile(dest))
        val manager = appContext.getSystemService(DownloadManager::class.java) ?: run {
            toast(appContext, appContext.getString(R.string.update_download_failed))
            return
        }
        downloadInFlight = true
        val id = runCatching { manager.enqueue(request) }.getOrElse {
            downloadInFlight = false
            toast(appContext, appContext.getString(R.string.update_download_failed))
            return
        }
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(appContext).edit()
            .putLong(PREF_DOWNLOAD_ID, id)
            .putString(PREF_DOWNLOAD_PATH, dest.path)
            .putString(PREF_DOWNLOAD_TITLE, title)
            .commit()
        registerDownloadReceiver(appContext, id)
        logger(appContext).log("downloading update APK from $apkUrl (id=$id, dest=${dest.name})")
    }

    fun resumePendingDownload(context: Context): Boolean {
        val appContext = context.applicationContext
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(appContext)
        val id = prefs.getLong(PREF_DOWNLOAD_ID, -1L)
        if (id < 0L) return false
        val path = prefs.getString(PREF_DOWNLOAD_PATH, null)
        if (path.isNullOrBlank()) {
            clearPendingDownload(appContext)
            return false
        }
        val dest = File(path)
        val title = prefs.getString(PREF_DOWNLOAD_TITLE, null) ?: appContext.getString(R.string.app_name)
        val manager = appContext.getSystemService(DownloadManager::class.java) ?: return true
        when (queryDownloadStatus(manager, id)) {
            DownloadManager.STATUS_SUCCESSFUL -> {
                if (!dest.exists() || dest.length() == 0L) {
                    clearPendingDownload(appContext)
                    return false
                }
                downloadInFlight = false
                val activity = context as? android.app.Activity
                if (activity != null && !activity.isFinishing && !activity.isDestroyed &&
                    launchDownloadedInstall(activity, dest)
                ) {
                    clearPendingDownload(appContext)
                } else {
                    notifyInstallReady(appContext, title)
                }
                return true
            }
            DownloadManager.STATUS_PENDING,
            DownloadManager.STATUS_PAUSED,
            DownloadManager.STATUS_RUNNING -> {
                downloadInFlight = true
                registerDownloadReceiver(appContext, id)
                return true
            }
            else -> {
                dest.delete()
                clearPendingDownload(appContext)
                return false
            }
        }
    }

    private fun clearPendingDownload(context: Context) {
        downloadInFlight = false
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit()
            .remove(PREF_DOWNLOAD_ID)
            .remove(PREF_DOWNLOAD_PATH)
            .remove(PREF_DOWNLOAD_TITLE)
            .apply()
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID_INSTALL_READY)
    }

    private fun launchDownloadedInstall(context: Context, dest: File): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", dest)
        val install = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(install)
        true
    }.getOrDefault(false)

    private fun registerDownloadReceiver(context: Context, id: Long) {
        synchronized(observedDownloadIds) {
            if (!observedDownloadIds.add(id)) return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != id) return
                runCatching { context.unregisterReceiver(this) }
                synchronized(observedDownloadIds) { observedDownloadIds.remove(id) }
                resumePendingDownload(context)
            }
        }
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
            )
        }.onFailure {
            synchronized(observedDownloadIds) { observedDownloadIds.remove(id) }
            logger(context).log("could not register update completion receiver: $it")
        }
    }

    private fun queryDownloadStatus(manager: DownloadManager, downloadId: Long): Int? =
        runCatching {
            manager.query(DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                if (index >= 0) cursor.getInt(index) else null
            }
        }.getOrNull()

    private fun ensureChannel(context: Context): NotificationManager? {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.update_channel_name), NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        return manager
    }

    private fun notifyInstallReady(context: Context, title: String) {
        val manager = ensureChannel(context) ?: return
        val intent = Intent(context, dev.caraalink.MainActivity::class.java)
            .putExtra(EXTRA_INSTALL_DOWNLOADED_UPDATE, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_INSTALL_READY,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(dev.caraalink.R.drawable.ic_tile_settings)
            .setContentTitle(title)
            .setContentText(context.getString(R.string.update_tap_to_install))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID_INSTALL_READY, notification)
    }

    private fun notify(context: Context, info: UpdateInfo) {
        val manager = ensureChannel(context) ?: return
        val intent = Intent(context, dev.caraalink.MainActivity::class.java)
            .putExtra(EXTRA_CHECK_UPDATE, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(dev.caraalink.R.drawable.ic_tile_settings)
            .setContentTitle(info.title)
            .setContentText(context.getString(R.string.update_tap_to_download))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }
}
