import 'dart:async';

import 'package:flutter/services.dart';

import 'models.dart';

/// Result of a PackageInstaller session, reported by Android after `install`.
class InstallOutcome {
  const InstallOutcome({required this.package, required this.success, this.message = ''});

  final String package;
  final bool success;
  final String message;
}

/// What the store needs from Android. [MethodChannelPackages] is the real one;
/// tests plug in a fake through [Packages.bridge].
abstract class PackageBridge {
  Future<InstalledVersion?> installed(String package);
  Future<bool> canInstall();
  Future<void> openInstallSettings();

  /// Verifies (SHA-256 + signing key + package) and streams the APK at [path]
  /// into a PackageInstaller session. Returns false if it could not be started.
  /// Throws [PlatformException] with code `verify_failed` on integrity errors.
  Future<bool> install(String path, String package, {String? sha256, String? appName});
  Future<bool> launch(String package);
  Future<void> uninstall(String package);

  Future<AutoUpdateConfig> autoUpdateConfig();
  Future<AutoUpdateConfig> setAutoUpdateConfig({
    required bool enabled,
    required bool wifiOnly,
    required bool chargingOnly,
  });
  Future<bool> runAutoUpdateNow();

  /// Install outcomes (success or failure) pushed from the platform.
  Stream<InstallOutcome> get results;
}

/// Android implementation, backed by `MainActivity.kt`.
class MethodChannelPackages implements PackageBridge {
  MethodChannelPackages() {
    _channel.setMethodCallHandler((call) async {
      if (call.method != 'installResult') return;
      final m = Map<String, Object?>.from(call.arguments as Map);
      _results.add(InstallOutcome(
        package: m['package'] as String? ?? '',
        success: m['success'] as bool? ?? false,
        message: m['message'] as String? ?? '',
      ));
    });
  }

  static const _channel = MethodChannel('com.itsash.store/packages');
  final _results = StreamController<InstallOutcome>.broadcast();

  @override
  Stream<InstallOutcome> get results => _results.stream;

  @override
  Future<InstalledVersion?> installed(String package) async {
    final m = await _channel.invokeMapMethod<String, Object?>('installedVersion', {'package': package});
    if (m == null) return null;
    return InstalledVersion(m['versionName'] as String? ?? '', (m['versionCode'] as num?)?.toInt() ?? 0);
  }

  @override
  Future<bool> canInstall() async => await _channel.invokeMethod<bool>('canInstall') ?? false;

  @override
  Future<void> openInstallSettings() => _channel.invokeMethod('openInstallSettings');

  @override
  Future<bool> install(String path, String package, {String? sha256, String? appName}) async =>
      await _channel.invokeMethod<bool>('install', {
        'path': path,
        'package': package,
        'sha256': ?sha256,
        'appName': ?appName,
      }) ??
      false;

  @override
  Future<bool> launch(String package) async =>
      await _channel.invokeMethod<bool>('launch', {'package': package}) ?? false;

  @override
  Future<void> uninstall(String package) => _channel.invokeMethod('uninstall', {'package': package});

  @override
  Future<AutoUpdateConfig> autoUpdateConfig() async {
    final m = await _channel.invokeMapMethod<String, Object?>('getAutoUpdateConfig');
    return m == null ? const AutoUpdateConfig() : AutoUpdateConfig.fromMap(m);
  }

  @override
  Future<AutoUpdateConfig> setAutoUpdateConfig({
    required bool enabled,
    required bool wifiOnly,
    required bool chargingOnly,
  }) async {
    final m = await _channel.invokeMapMethod<String, Object?>('setAutoUpdateConfig', {
      'enabled': enabled,
      'wifiOnly': wifiOnly,
      'chargingOnly': chargingOnly,
    });
    return m == null
        ? AutoUpdateConfig(enabled: enabled, wifiOnly: wifiOnly, chargingOnly: chargingOnly)
        : AutoUpdateConfig.fromMap(m);
  }

  @override
  Future<bool> runAutoUpdateNow() async => await _channel.invokeMethod<bool>('runAutoUpdateNow') ?? false;
}

/// Static entry point used by the app. Swap [bridge] in tests.
class Packages {
  Packages._();

  static PackageBridge? _bridge;

  static PackageBridge get bridge => _bridge ??= MethodChannelPackages();
  static set bridge(PackageBridge value) => _bridge = value;

  static Future<InstalledVersion?> installed(String package) => bridge.installed(package);

  /// Whether "Install unknown apps" is allowed for the store.
  static Future<bool> canInstall() => bridge.canInstall();

  static Future<void> openInstallSettings() => bridge.openInstallSettings();

  /// Verifies and installs an APK from `<cache>/apks/` through a PackageInstaller session.
  static Future<bool> install(String path, String package, {String? sha256, String? appName}) =>
      bridge.install(path, package, sha256: sha256, appName: appName);

  static Future<bool> launch(String package) => bridge.launch(package);

  static Future<void> uninstall(String package) => bridge.uninstall(package);

  static Future<AutoUpdateConfig> autoUpdateConfig() => bridge.autoUpdateConfig();

  static Future<AutoUpdateConfig> setAutoUpdateConfig({
    required bool enabled,
    required bool wifiOnly,
    required bool chargingOnly,
  }) =>
      bridge.setAutoUpdateConfig(enabled: enabled, wifiOnly: wifiOnly, chargingOnly: chargingOnly);

  static Future<bool> runAutoUpdateNow() => bridge.runAutoUpdateNow();

  static Stream<InstallOutcome> get results => bridge.results;
}
