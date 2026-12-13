import 'dart:convert';

import 'package:ash_store/src/catalog.dart';
import 'package:ash_store/src/models.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';

void main() {
  test('compareVersions orders numerically and ignores v and +build', () {
    expect(compareVersions('v1.0.10', '1.0.9'), greaterThan(0));
    expect(compareVersions('1.0.3', '1.0.3+7'), 0);
    expect(compareVersions('1.2', '1.2.0'), 0);
    expect(compareVersions('0.9.9', 'v1.0.0'), lessThan(0));
  });

  test('release prefers <id>.apk, captures sha256Url and round-trips apkSha256', () {
    Map<String, dynamic> asset(String name) =>
        {'name': name, 'browser_download_url': 'https://x/$name', 'size': 10};
    final json = {
      'tag_name': 'v1.2.3',
      'published_at': '2026-01-01T00:00:00Z',
      'assets': [asset('app-release.apk'), asset('linkdrop.apk'), asset('linkdrop.apk.sha256')],
    };
    final r = StoreRelease.fromGitHub(json, 'linkdrop');
    expect(r.version, '1.2.3');
    expect(r.apkName, 'linkdrop.apk');
    expect(r.sha256Url, 'https://x/linkdrop.apk.sha256');
    expect(StoreRelease.fromGitHub(json, 'other').apkName, 'app-release.apk');
    expect(StoreRelease.fromGitHub({...json, 'assets': []}, 'x').apkUrl, isNull);

    final withSha = StoreRelease.fromJson({...r.toJson(), 'apkSha256': 'a' * 64});
    expect(withSha.apkSha256, 'a' * 64);
    expect(StoreRelease.fromJson(withSha.toJson()).apkSha256, 'a' * 64);
  });

  test('manifest round-trips and icon resolves to raw GitHub URL', () {
    final app = StoreApp(
      repo: 'linkdrop',
      branch: 'main',
      htmlUrl: 'https://github.com/its-ash/linkdrop',
      manifest: StoreManifest.fromJson({
        'id': 'linkdrop',
        'name': 'LinkDrop',
        'package': 'com.itsash.linkdrop',
        'icon': 'assets/icon/icon.png',
      }),
    );
    expect(app.iconUrl, 'https://raw.githubusercontent.com/its-ash/linkdrop/main/assets/icon/icon.png');
    expect(StoreApp.fromJson(app.toJson()).manifest.package, 'com.itsash.linkdrop');
  });

  test('AutoUpdateConfig parses platform map with defaults', () {
    final cfg = AutoUpdateConfig.fromMap({
      'enabled': true,
      'wifiOnly': false,
      'chargingOnly': true,
      'lastRunAt': 1700000000000,
      'lastUpdatedCount': 2,
      'lastError': null,
    });
    expect(cfg.enabled, isTrue);
    expect(cfg.wifiOnly, isFalse);
    expect(cfg.chargingOnly, isTrue);
    expect(cfg.lastRunAt, DateTime.fromMillisecondsSinceEpoch(1700000000000));
    expect(cfg.lastUpdatedCount, 2);
  });

  test('CatalogService prefers static catalog.json and handles 304 Not Modified', () async {
    var calls = 0;
    final payload = jsonEncode({
      'schemaVersion': 1,
      'fetchedAt': '2026-12-13T10:00:00Z',
      'apps': [
        {
          'repo': 'linkdrop',
          'branch': 'main',
          'htmlUrl': 'https://github.com/its-ash/linkdrop',
          'stars': 3,
          'manifest': {'id': 'linkdrop', 'name': 'LinkDrop', 'package': 'com.itsash.linkdrop'},
          'release': {
            'tag': 'v1.0.6',
            'notes': '',
            'publishedAt': '2026-12-01T00:00:00Z',
            'htmlUrl': 'https://github.com/its-ash/linkdrop/releases/tag/v1.0.6',
            'apkName': 'linkdrop.apk',
            'apkUrl': 'https://github.com/its-ash/linkdrop/releases/download/v1.0.6/linkdrop.apk',
            'apkSize': 1234,
            'apkSha256': 'b' * 64,
          },
        },
      ],
    });
    final client = MockClient((req) async {
      calls++;
      expect(req.url.toString(), 'https://store.itsash.in/catalog.json');
      return calls == 1
          ? http.Response(payload, 200, headers: {'etag': '"v1"'})
          : http.Response('', 304);
    });
    final svc = CatalogService(client: client);
    final first = await svc.fetch();
    expect(first.apps, hasLength(1));
    expect(first.apps.first.release?.apkSha256, 'b' * 64);

    final second = await svc.fetch(cached: first);
    expect(second.apps.first.id, 'linkdrop');
  });

  test('CatalogService falls back to GitHub API when static catalog returns 404', () async {
    final client = MockClient((req) async {
      if (req.url.host == 'store.itsash.in') return http.Response('not found', 404);
      if (req.url.path == '/search/repositories') {
        return http.Response(
          jsonEncode({
            'items': [
              {'name': 'linkdrop', 'default_branch': 'main', 'html_url': 'https://github.com/its-ash/linkdrop', 'stars': 0},
            ],
          }),
          200,
        );
      }
      if (req.url.host == 'raw.githubusercontent.com') {
        return http.Response(jsonEncode({'id': 'linkdrop', 'name': 'LinkDrop', 'package': 'com.itsash.linkdrop'}), 200);
      }
      return http.Response('', 404);
    });
    final catalog = await CatalogService(client: client).fetch();
    expect(catalog.apps.map((a) => a.id), ['linkdrop']);
  });
}
