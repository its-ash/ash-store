package com.itsash.store

import android.content.Context
import android.content.SharedPreferences
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

data class AutoUpdateConfig(
    val enabled: Boolean,
    val wifiOnly: Boolean,
    val chargingOnly: Boolean,
    val lastRunAt: Long,
    val lastUpdatedCount: Int,
    val lastError: String?,
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "enabled" to enabled,
        "wifiOnly" to wifiOnly,
        "chargingOnly" to chargingOnly,
        "lastRunAt" to lastRunAt,
        "lastUpdatedCount" to lastUpdatedCount,
        "lastError" to lastError,
    )
}

object AutoUpdatePrefs {
    private const val PREFS = "ash_store_auto_update"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_WIFI_ONLY = "wifi_only"
    private const val KEY_CHARGING_ONLY = "charging_only"
    private const val KEY_LAST_RUN_AT = "last_run_at"
    private const val KEY_LAST_UPDATED_COUNT = "last_updated_count"
    private const val KEY_LAST_ERROR = "last_error"

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun read(ctx: Context): AutoUpdateConfig {
        val p = prefs(ctx)
        return AutoUpdateConfig(
            enabled = p.getBoolean(KEY_ENABLED, true),
            wifiOnly = p.getBoolean(KEY_WIFI_ONLY, true),
            chargingOnly = p.getBoolean(KEY_CHARGING_ONLY, false),
            lastRunAt = p.getLong(KEY_LAST_RUN_AT, 0L),
            lastUpdatedCount = p.getInt(KEY_LAST_UPDATED_COUNT, 0),
            lastError = p.getString(KEY_LAST_ERROR, null),
        )
    }

    fun writeSettings(ctx: Context, enabled: Boolean, wifiOnly: Boolean, chargingOnly: Boolean) {
        prefs(ctx).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .putBoolean(KEY_WIFI_ONLY, wifiOnly)
            .putBoolean(KEY_CHARGING_ONLY, chargingOnly)
            .apply()
    }

    fun recordRun(ctx: Context, updatedCount: Int, error: String?) {
        prefs(ctx).edit()
            .putLong(KEY_LAST_RUN_AT, System.currentTimeMillis())
            .putInt(KEY_LAST_UPDATED_COUNT, updatedCount)
            .putString(KEY_LAST_ERROR, error)
            .apply()
    }
}

object AutoUpdateScheduler {
    private const val PERIODIC_NAME = "ash_store_auto_update_periodic"
    private const val NOW_NAME = "ash_store_auto_update_now"
    private const val INTERVAL_HOURS = 12L

    fun sync(ctx: Context, replace: Boolean = false) {
        val appCtx = ctx.applicationContext
        val wm = WorkManager.getInstance(appCtx)
        val cfg = AutoUpdatePrefs.read(appCtx)
        if (!cfg.enabled) {
            wm.cancelUniqueWork(PERIODIC_NAME)
            return
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (cfg.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .setRequiresCharging(cfg.chargingOnly)
            .build()
        val req = PeriodicWorkRequestBuilder<AutoUpdateWorker>(INTERVAL_HOURS, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        val policy = if (replace) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP
        wm.enqueueUniquePeriodicWork(PERIODIC_NAME, policy, req)
    }

    fun runNow(ctx: Context) {
        val appCtx = ctx.applicationContext
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val req = OneTimeWorkRequestBuilder<AutoUpdateWorker>()
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(appCtx).enqueueUniqueWork(NOW_NAME, ExistingWorkPolicy.REPLACE, req)
    }
}

/**
 * Periodically checks `https://store.itsash.in/catalog.json` via ETag, downloads
 * changed APKs for already-installed suite apps, verifies SHA-256 + signing key,
 * and commits silent Android 12+ PackageInstaller sessions.
 */
class AutoUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : Worker(appContext, params) {

    companion object {
        private const val CATALOG_URL = "https://store.itsash.in/catalog.json"
        private const val SELF_PACKAGE = "com.itsash.store"
        private const val MAX_APK_BYTES = 250L * 1024L * 1024L
        private val HEX64 = Regex("\\b([0-9a-fA-F]{64})\\b")
    }

    override fun doWork(): Result {
        val ctx = applicationContext
        if (!ApkInstaller.canInstall(ctx)) {
            AutoUpdatePrefs.recordRun(ctx, 0, "Install permission not granted")
            return Result.success()
        }

        val catalogJson = try {
            fetchCatalogJson(ctx)
        } catch (e: IOException) {
            AutoUpdatePrefs.recordRun(ctx, 0, e.message ?: "Network error")
            return if (runAttemptCount < 3) Result.retry() else Result.success()
        } catch (e: Exception) {
            AutoUpdatePrefs.recordRun(ctx, 0, e.message ?: "Could not load catalog")
            return Result.success()
        }

        val apps = catalogJson.optJSONArray("apps") ?: run {
            AutoUpdatePrefs.recordRun(ctx, 0, "Catalog has no apps")
            return Result.success()
        }

        val dir = File(ctx.cacheDir, "bg_apks").apply { mkdirs() }
        var updated = 0
        var firstError: String? = null
        var selfUpdateVersion: String? = null

        for (i in 0 until apps.length()) {
            val item = apps.optJSONObject(i) ?: continue
            val manifest = item.optJSONObject("manifest") ?: continue
            val release = item.optJSONObject("release") ?: continue

            val id = manifest.optString("id", "").trim()
            val name = manifest.optString("name", id).trim()
            val pkg = manifest.optString("package", "").trim()
            val tag = release.optString("tag", "").trim()
            val apkUrl = release.optString("apkUrl", "").trim()
            if (id.isEmpty() || pkg.isEmpty() || tag.isEmpty() || !apkUrl.startsWith("https://")) continue

            val installed = ApkInstaller.installedVersion(ctx, pkg) ?: continue
            val releaseVersion = tag.removePrefix("v").removePrefix("V")
            if (ApkInstaller.compareVersions(releaseVersion, installed.versionName) <= 0) continue

            if (pkg == SELF_PACKAGE) {
                selfUpdateVersion = releaseVersion
                continue
            }

            val apkFile = File(dir, "$id-$tag.apk")
            try {
                val expectedSha = release.optString("apkSha256", "").trim().ifEmpty {
                    val shaUrl = release.optString("sha256Url", "").trim()
                    if (shaUrl.startsWith("https://")) fetchSha256(shaUrl) else null
                }
                downloadFile(apkUrl, apkFile)
                when (val res = ApkInstaller.verifyAndInstall(ctx, apkFile, pkg, expectedSha, name, background = true)) {
                    InstallStartResult.Started -> updated++
                    is InstallStartResult.Failed -> {
                        if (firstError == null) firstError = "$name: ${res.reason}"
                    }
                }
            } catch (e: Exception) {
                if (firstError == null) firstError = "$name: ${e.message ?: "download failed"}"
            } finally {
                apkFile.delete()
            }
        }

        if (selfUpdateVersion != null) {
            UpdateNotifications.notifyActionNeeded(
                ctx,
                "Ash Store",
                SELF_PACKAGE,
                "Version $selfUpdateVersion is ready. Tap to update Ash Store.",
            )
        }

        AutoUpdatePrefs.recordRun(ctx, updated, firstError)
        return Result.success()
    }

    private fun fetchCatalogJson(ctx: Context): JSONObject {
        val cacheFile = File(ctx.filesDir, "bg_catalog.json")
        val etagFile = File(ctx.filesDir, "bg_catalog.etag")
        val conn = (URL(CATALOG_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ash-store-auto-updater")
            setRequestProperty("Accept", "application/json")
            if (cacheFile.exists() && etagFile.exists()) {
                val etag = etagFile.readText().trim()
                if (etag.isNotEmpty()) setRequestProperty("If-None-Match", etag)
            }
        }
        try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED && cacheFile.exists()) {
                return JSONObject(cacheFile.readText())
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("Catalog HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val parsed = JSONObject(body)
            cacheFile.writeText(body)
            conn.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() }?.let { etagFile.writeText(it) }
            return parsed
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchSha256(url: String): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ash-store-auto-updater")
        }
        return try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            HEX64.find(text)?.groupValues?.get(1)?.lowercase()
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadFile(url: String, dest: File) {
        val part = File("${dest.absolutePath}.part")
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ash-store-auto-updater")
        }
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("Download HTTP ${conn.responseCode}")
            }
            val finalUrl = conn.url?.protocol
            if (finalUrl != null && !finalUrl.equals("https", ignoreCase = true)) {
                throw IOException("Refused non-HTTPS redirect")
            }
            var total = 0L
            val buf = ByteArray(64 * 1024)
            conn.inputStream.use { input ->
                part.outputStream().use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_APK_BYTES) throw IOException("APK exceeds size limit")
                        out.write(buf, 0, n)
                    }
                }
            }
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
        } catch (e: Exception) {
            part.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }
}
