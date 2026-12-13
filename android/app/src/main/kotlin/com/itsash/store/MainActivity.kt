package com.itsash.store

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.util.concurrent.Executors

/**
 * Bridge for the parts of a store that need the Android package manager:
 * installed versions, the "install unknown apps" permission, verified
 * PackageInstaller installs, launching/uninstalling apps, and periodic
 * background auto-update scheduling.
 */
class MainActivity : FlutterActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    companion object {
        const val ACTION_INSTALL_RESULT = "com.itsash.store.INSTALL_RESULT"
        const val EXTRA_PACKAGE = "com.itsash.store.PACKAGE"
        const val EXTRA_APP_NAME = "com.itsash.store.APP_NAME"
        const val EXTRA_BACKGROUND = "com.itsash.store.BACKGROUND"

        /** Set while the Flutter engine is alive; install results are forwarded to Dart. */
        @Volatile
        var channel: MethodChannel? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AutoUpdateScheduler.sync(applicationContext, replace = false)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val ch = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "com.itsash.store/packages")
        channel = ch
        ch.setMethodCallHandler { call, result ->
            try {
                when (call.method) {
                    "installedVersion" -> {
                        val pkg = call.argument<String>("package")!!
                        val info = ApkInstaller.installedVersion(this, pkg)
                        result.success(info?.let { mapOf("versionName" to it.versionName, "versionCode" to it.versionCode) })
                    }
                    "canInstall" -> result.success(ApkInstaller.canInstall(this))
                    "openInstallSettings" -> {
                        openInstallSettings()
                        result.success(null)
                    }
                    "install" -> {
                        val path = call.argument<String>("path")!!
                        val pkg = call.argument<String>("package")!!
                        val sha256 = call.argument<String>("sha256")
                        val appName = call.argument<String>("appName")
                        io.execute {
                            try {
                                when (val res = ApkInstaller.verifyAndInstall(this, File(path), pkg, sha256, appName, background = false)) {
                                    InstallStartResult.Started -> ui.post { result.success(true) }
                                    is InstallStartResult.Failed -> ui.post { result.error("verify_failed", res.reason, null) }
                                }
                            } catch (e: Exception) {
                                ui.post { result.error("package_error", e.message, null) }
                            }
                        }
                    }
                    "launch" -> result.success(launch(call.argument<String>("package")!!))
                    "uninstall" -> result.success(uninstall(call.argument<String>("package")!!))
                    "getAutoUpdateConfig" -> result.success(AutoUpdatePrefs.read(this).toMap())
                    "setAutoUpdateConfig" -> {
                        val enabled = call.argument<Boolean>("enabled") ?: true
                        val wifiOnly = call.argument<Boolean>("wifiOnly") ?: true
                        val chargingOnly = call.argument<Boolean>("chargingOnly") ?: false
                        AutoUpdatePrefs.writeSettings(this, enabled, wifiOnly, chargingOnly)
                        AutoUpdateScheduler.sync(this, replace = true)
                        result.success(AutoUpdatePrefs.read(this).toMap())
                    }
                    "runAutoUpdateNow" -> {
                        AutoUpdateScheduler.runNow(this)
                        result.success(true)
                    }
                    else -> result.notImplemented()
                }
            } catch (e: Exception) {
                result.error("package_error", e.message, null)
            }
        }
    }

    override fun onDestroy() {
        channel = null
        io.shutdown()
        super.onDestroy()
    }

    private fun openInstallSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
        startActivity(intent)
    }

    private fun launch(pkg: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        startActivity(intent)
        return true
    }

    private fun uninstall(pkg: String): Boolean {
        val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg"))
        startActivity(intent)
        return true
    }
}

/** Receives PackageInstaller session results for foreground and background installs. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val pkg = intent.getStringExtra(MainActivity.EXTRA_PACKAGE) ?: ""
        val appName = intent.getStringExtra(MainActivity.EXTRA_APP_NAME) ?: pkg
        val background = intent.getBooleanExtra(MainActivity.EXTRA_BACKGROUND, false)

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            if (background) {
                // Respect Android 14-16 Background Activity Launch (BAL) restrictions.
                UpdateNotifications.notifyActionNeeded(context, appName, pkg)
                return
            }
            @Suppress("DEPRECATION")
            val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            }
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (runCatching { context.startActivity(confirm) }.isSuccess) return
            }
        }

        if (background && status == PackageInstaller.STATUS_SUCCESS) {
            UpdateNotifications.notifyUpdated(context, appName, pkg)
        }

        val rawMsg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val message = rawMsg.ifEmpty {
            when (status) {
                PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough free storage space to install."
                PackageInstaller.STATUS_FAILURE_CONFLICT -> "Conflicts with an existing app or signing key."
                PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "This APK is not compatible with this device."
                PackageInstaller.STATUS_FAILURE_INVALID -> "The downloaded APK is invalid or corrupted."
                PackageInstaller.STATUS_FAILURE_BLOCKED -> "Installation was blocked by Android."
                PackageInstaller.STATUS_FAILURE_ABORTED -> "Installation aborted."
                else -> ""
            }
        }

        val args = mapOf(
            "package" to pkg,
            "success" to (status == PackageInstaller.STATUS_SUCCESS),
            "status" to status,
            "message" to message,
        )
        Handler(Looper.getMainLooper()).post { MainActivity.channel?.invokeMethod("installResult", args) }
    }
}
