// Контракт 1.1.290 — копия лаунчера: российский пресет у него `russian`, у нас
// `ru-direct`. Ссылки на его серверы и наборы переводятся вместе с пресетом.
import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:lxbox/models/custom_rule.dart';
import 'package:lxbox/models/dns_ref.dart';
import 'package:lxbox/services/lx_backup/preset_refs.dart';
import 'package:lxbox/services/lx_backup_import.dart';
import 'package:lxbox/services/settings_storage.dart';
import 'package:lxbox/services/template_loader.dart';

import '../contract_paths.dart';
import 'assistant/assistant_fixtures.dart';

String _copy(String app) => jsonEncode({
      'lx_backup': 2,
      'exported_by': {'app': app, 'version': 'test'},
      'exported_at': '2026-12-29T00:00:00Z',
      'vars': {'dns_final': 'russian:yandex_udp'},
      'rules': [
        {
          'kind': 'preset',
          'ref': 'russian',
          'enabled': true,
          'vars': {'outbound': 'direct-out', 'use_dns_override': 'true'},
        },
        {
          'kind': 'inline',
          'name': 'sets',
          'enabled': true,
          'body': {
            'rule_set': ['russian:ru-domains', 'russian:gone'],
            'outbound': 'direct-out',
          },
        },
      ],
      'dns': {
        'servers': [
          {'kind': 'preset', 'ref': 'russian:yandex_doh', 'enabled': true},
        ],
        'rules': [
          {
            'kind': 'user',
            'name': 'mine',
            'enabled': true,
            'body': {
              'rule_set': 'russian:geoip-ru',
              'server': 'russian:yandex_doh',
            },
          },
        ],
        'final': 'russian:yandex_udp',
      },
    });

void main() {
  setUpAll(loadTestRegistry);
  setUp(setUpTempStorage);

  test('копия лаунчера: пресет, правила и DNS Final под своими именами',
      () async {
    const svc = LxBackupImportService();
    await svc.apply(await svc.prepare(_copy('launcher')));

    final rules = await SettingsStorage.getCustomRules();
    final preset = rules.whereType<CustomRulePreset>().single;
    expect([preset.presetId, preset.enabled], ['ru-direct', true]);
    final text = jsonEncode([
      for (final r in await SettingsStorage.dnsRecords('rules')) r,
    ]);
    expect(text, contains('"ru-direct:geoip-ru"'));
    expect(text, contains('"ru-direct:yandex_doh"'));
    final doc = await SettingsStorage.exportRaw();
    final sets = (doc['rules'] as List)
        .cast<Map>()
        .firstWhere((r) => r['name'] == 'sets')['body'] as Map;
    // Набора «gone» у пресета нет — ссылка осталась как в файле.
    expect(sets['rule_set'], ['ru-direct:ru-domains', 'russian:gone']);
    expect((await SettingsStorage.getAllVars())['dns_final'],
        'ru-direct:yandex_udp');
    expect([
      for (final s in await SettingsStorage.getDnsServers())
        if (s is DnsServerPreset) s.tag,
    ], contains('ru-direct:yandex_doh'));
  });

  test('миксин: имя переводится в условии цели и в значении, прочее как в файле',
      () async {
    final presets = (await TemplateLoader.load()).selectableRules;
    Map<String, dynamic> mixin(String target) => {
          'name': 'russian:yandex_doh',
          'enabled': true,
          'target': target,
          'op': 'merge',
          'value': {'russian:yandex_doh': 'russian:yandex_doh'},
        };
    const targets = {
      'dns.rules[server=russian:yandex_doh]':
          'dns.rules[server=ru-direct:yandex_doh]',
      'dns.rules[rule_set = russian:ru-domains , a.b=x].server':
          'dns.rules[rule_set = ru-direct:ru-domains , a.b=x].server',
      'a[x=1,tag=russian:yandex_doh].b[tag=russian:yandex_dot]':
          'a[x=1,tag=ru-direct:yandex_doh].b[tag=ru-direct:yandex_dot]',
      // Не значение условия целиком или тега нет у пресета.
      'dns.rules[server=russian:yandex_doh2]': null,
      'dns.rules[server=my-russian:yandex_doh]': null,
      'dns.rules[server=russian:gone]': null,
      'dns.rules[server=russian]': null,
      'dns.rules[russian:yandex_doh=x]': null,
      'dns.rules[a=b=russian:yandex_doh]': null,
      'dns.russian:yandex_doh.server': null,
      'russian:yandex_doh': null,
      'dns.rules[0]': null,
      '': null,
    };
    final out = jsonDecode(readPresetRefsAs(
        jsonEncode({
          'mixins': [for (final t in targets.keys) mixin(t)],
        }),
        presets)) as Map;
    expect(out['mixins'], [
      for (final e in targets.entries)
        {
          ...mixin(e.value ?? e.key),
          'value': {'russian:yandex_doh': 'ru-direct:yandex_doh'},
        },
    ]);
  });

  test('свои имена и пресет, который у приёмника есть, не меняются', () async {
    final presets = (await TemplateLoader.load()).selectableRules;
    const own = '{"server": "ru-direct:yandex_doh", "x": "cn-direct:geoip-cn"}';
    expect(readPresetRefsAs(own, presets), own);
    const table = {'ru-direct': (ref: 'cn-direct', vars: <String, String>{})};
    expect(readPresetRefsAs(own, presets, table: table), own);
  });
}
