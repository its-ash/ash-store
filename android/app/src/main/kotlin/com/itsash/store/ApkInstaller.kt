package com.itsash.store

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.io.File
import java.security.MessageDigest

data class InstalledInfo(val versionName: String, val versionCode: Long)

sealed interface InstallStartResult {
    data object Started : InstallStartResult
    data class Failed(val reason: String) : InstallStartResult
}

/**
 * Shared PackageInstaller + cryptographic verification logic used by both
 * interactive installs ([MainActivity]) and background updates ([AutoUpdateWorker]).
 */
object ApkInstaller {
    private val hex64 = Regex("^[0-9a-fA-F]{64}$")

    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ctx.packageManager.canRequestPackageInstalls()

    fun installedVersion(ctx: Context, pkg: String): InstalledInfo? = try {
        val info = getPackageInfo(ctx.packageManager, pkg, 0)
        InstalledInfo(info.versionName ?: "", versionCodeOf(info))
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    /**
     * Compares dotted version strings numerically (`1.0.10` > `1.0.9`), ignoring
     * leading `v` and any `+build` or `-suffix`. Mirrors Dart `compareVersions`.
     */
    fun compareVersions(a: String, b: String): Int {
        fun parse(raw: String): List<Int> {
            var s = raw.trim()
            if (s.startsWith("v", ignoreCase = true)) s = s.substring(1)
            s = s.split(Regex("[+\\- ]")).first()
            return s.split('.').map { it.toIntOrNull() ?: 0 }
        }
        val x = parse(a)
        val y = parse(b)
        val n = maxOf(3, x.size, y.size)
        for (i in 0 until n) {
            val p = x.getOrElse(i) { 0 }
            val q = y.getOrElse(i) { 0 }
            if (p != q) return p.compareTo(q)
        }
        return 0
    }

    fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Verifies APK integrity (optional SHA-256), package name, signing certificate
     * lineage/match, and monotonic versionCode, then commits a PackageInstaller session.
     */
    fun verifyAndInstall(
        ctx: Context,
        file: File,
        pkg: String,
        expectedSha256: String? = null,
        appName: String? = null,
        background: Boolean = false,
    ): InstallStartResult {
        if (!file.exists() || file.length() <= 0L) {
            return InstallStartResult.Failed("Downloaded APK is missing or empty.")
        }
        if (!canInstall(ctx)) {
            return InstallStartResult.Failed("Install unknown apps permission is not granted.")
        }

        val cleanSha = expectedSha256?.trim()?.lowercase()?.takeIf { hex64.matches(it) }
        if (cleanSha != null) {
            val actual = computeSha256(file)
            if (actual != cleanSha) {
                return InstallStartResult.Failed("Checksum mismatch (SHA-256). The download may be corrupted.")
            }
        }

        val archiveInfo = getArchiveInfoWithSignatures(ctx.packageManager, file.absolutePath)
            ?: return InstallStartResult.Failed("Could not parse APK archive.")
        if (archiveInfo.packageName != pkg) {
            return InstallStartResult.Failed("APK package '${archiveInfo.packageName}' does not match expected '$pkg'.")
        }

        val archiveSigners = signerDigests(archiveInfo)
        if (archiveSigners.isEmpty()) {
            return InstallStartResult.Failed("APK has no readable signing certificate.")
        }

        val installed = installedVersion(ctx, pkg)
        if (installed != null) {
            val archiveCode = versionCodeOf(archiveInfo)
            if (archiveCode < installed.versionCode) {
                return InstallStartResult.Failed(
                    "APK version code ($archiveCode) is older than installed (${installed.versionCode}).",
                )
            }
            val installedSigners = installedSignerDigests(ctx.packageManager, pkg)
            if (installedSigners.isNotEmpty() && archiveSigners.intersect(installedSigners).isEmpty()) {
                return InstallStartResult.Failed(
                    "Signing key does not match the installed app. Uninstall the older copy first.",
                )
            }
        } else {
            val storeSigners = installedSignerDigests(ctx.packageManager, ctx.packageName)
            if (storeSigners.isNotEmpty() && archiveSigners.intersect(storeSigners).isEmpty()) {
                return InstallStartResult.Failed("APK signature does not match Ash Store's signing key.")
            }
        }

        return commitSession(ctx.applicationContext, file, pkg, appName ?: pkg, background)
    }

    private fun commitSession(
        ctx: Context,
        file: File,
        pkg: String,
        appName: String,
        background: Boolean,
    ): InstallStartResult {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg)
            setSize(file.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setRequestUpdateOwnership(true)
            }
        }
        val id = installer.createSession(params)
        val session = installer.openSession(id)
        try {
            file.inputStream().use { input ->
                session.openWrite("base.apk", 0, file.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            val intent = Intent(ctx, InstallResultReceiver::class.java)
                .setAction(MainActivity.ACTION_INSTALL_RESULT)
                .putExtra(MainActivity.EXTRA_PACKAGE, pkg)
                .putExtra(MainActivity.EXTRA_APP_NAME, appName)
                .putExtra(MainActivity.EXTRA_BACKGROUND, background)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                flags = flags or PendingIntent.FLAG_MUTABLE
            }
            val pending = PendingIntent.getBroadcast(ctx, id, intent, flags)
            session.commit(pending.intentSender)
        } catch (e: Exception) {
            session.abandon()
            return InstallStartResult.Failed(e.message ?: "Failed to commit PackageInstaller session.")
        } finally {
            session.close()
        }
        return InstallStartResult.Started
    }

    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }

    private fun getPackageInfo(pm: PackageManager, pkg: String, flags: Int): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, flags)
        }

    private fun getArchiveInfo(pm: PackageManager, path: String, flags: Int): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(path, flags)
        }

    private fun getArchiveInfoWithSignatures(pm: PackageManager, path: String): PackageInfo? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val modern = getArchiveInfo(pm, path, PackageManager.GET_SIGNING_CERTIFICATES)
            if (modern != null && signerDigests(modern).isNotEmpty()) return modern
        }
        @Suppress("DEPRECATION")
        return getArchiveInfo(pm, path, PackageManager.GET_SIGNATURES)
    }

    private fun installedSignerDigests(pm: PackageManager, pkg: String): Set<String> = try {
        val modern = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getPackageInfo(pm, pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            null
        }
        val fromModern = modern?.let(::signerDigests).orEmpty()
        if (fromModern.isNotEmpty()) {
            fromModern
        } else {
            @Suppress("DEPRECATION")
            signerDigests(getPackageInfo(pm, pkg, PackageManager.GET_SIGNATURES))
        }
    } catch (_: Exception) {
        emptySet()
    }

    private fun signerDigests(info: PackageInfo): Set<String> {
        val sigs: Array<Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && info.signingInfo != null) {
            val si = info.signingInfo!!
            (if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory) ?: emptyArray()
        } else {
            @Suppress("DEPRECATION")
            info.signatures ?: emptyArray()
        }
        if (sigs.isEmpty()) return emptySet()
        val md = MessageDigest.getInstance("SHA-256")
        return sigs.map { sig ->
            md.reset()
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }
}
