import 'package:flutter/material.dart';
import 'package:theme/theme.dart';

import 'config.dart';
import 'models.dart';
import 'store_controller.dart';
import 'widgets.dart';

/// Settings tab: store info, silent background auto-updates, appearance, then
/// updates for Ash Store itself and developer info (the last two groups).
class SettingsScreen extends StatelessWidget {
  const SettingsScreen({super.key});

  String _autoUpdateStatus(AutoUpdateConfig cfg) {
    if (cfg.lastError != null && cfg.lastError!.isNotEmpty) return 'Last check: ${cfg.lastError}';
    if (cfg.lastRunAt == null) return 'Checks every 12 hours when enabled';
    final ago = UiFormat.relativeTime(cfg.lastRunAt!);
    return cfg.lastUpdatedCount > 0 ? 'Last check $ago · ${cfg.lastUpdatedCount} updated' : 'Last check $ago';
  }

  @override
  Widget build(BuildContext context) {
    final store = StoreScope.of(context);
    final cfg = store.autoUpdate;
    return Scaffold(
      backgroundColor: context.colors.surface,
      appBar: UiAppBar(title: 'Settings', backgroundColor: context.colors.surface),
      body: ListView(
        padding: const EdgeInsets.symmetric(vertical: UiSpace.lg),
        children: [
          UiListGroup(
            header: 'Store',
            children: [
              UiListTile(
                'Refresh app list',
                icon: Icons.refresh_rounded,
                trailing: store.loading ? const UiSpinner() : null,
                onTap: store.loading ? null : () => store.refresh(force: true),
              ),
              UiListTile('Website', icon: Icons.public_rounded, chevron: true, onTap: () => openUrl(StoreConfig.website)),
              UiListTile(
                'Open-source licences',
                icon: Icons.description_rounded,
                chevron: true,
                onTap: () => showLicensePage(context: context, applicationName: 'Ash Store'),
              ),
            ],
          ),
          const SizedBox(height: UiSpace.lg),
          UiListGroup(
            header: 'Auto-updates',
            footer: 'Verifies SHA-256 and signing key before installing. On Android 12+, updates of apps installed via Ash Store apply silently.',
            children: [
              UiSwitchTile(
                'Auto-update apps',
                subtitle: 'Check and install updates in the background',
                icon: Icons.autorenew_rounded,
                value: cfg.enabled,
                onChanged: (v) => store.setAutoUpdate(enabled: v),
              ),
              if (cfg.enabled) ...[
                UiSwitchTile(
                  'Wi-Fi only',
                  subtitle: 'Wait for an unmetered network',
                  icon: Icons.wifi_rounded,
                  value: cfg.wifiOnly,
                  onChanged: (v) => store.setAutoUpdate(wifiOnly: v),
                ),
                UiSwitchTile(
                  'Only while charging',
                  subtitle: 'Avoid interrupting apps during use',
                  icon: Icons.battery_charging_full_rounded,
                  value: cfg.chargingOnly,
                  onChanged: (v) => store.setAutoUpdate(chargingOnly: v),
                ),
              ],
              UiListTile(
                'Run background check now',
                subtitle: _autoUpdateStatus(cfg),
                icon: Icons.schedule_rounded,
                chevron: true,
                onTap: () async {
                  final ok = await store.runAutoUpdateNow();
                  if (!context.mounted) return;
                  context.showToast(
                    ok ? 'Background update check queued.' : 'Background checks only run on Android.',
                    status: ok ? UiStatus.success : UiStatus.warning,
                  );
                },
              ),
            ],
          ),
          const SizedBox(height: UiSpace.lg),
          const UiAppearanceSection(),
          const SizedBox(height: UiSpace.lg),
          const UiUpdateSection(storeId: 'ash-store'),
          const SizedBox(height: UiSpace.lg),
          const UiDeveloperSection(),
        ],
      ),
    );
  }
}
