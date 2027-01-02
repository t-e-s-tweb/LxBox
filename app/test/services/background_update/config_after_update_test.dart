// Issue 266 — старт без окна на конфиге прошлой версии: служба VPN просит
// собрать его заново (пустой отказ). Настройки сначала переводятся, как на
// запуске окна; второй сборки рядом со сборкой окна не бывает.
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lxbox/controllers/home_controller.dart';
import 'package:lxbox/controllers/subscription_controller.dart';
import 'package:lxbox/services/background_update/background_pass.dart';
import 'package:lxbox/services/background_update/start_repair.dart';
import 'package:lxbox/services/debug/debug_registry.dart';
import 'package:lxbox/services/settings_storage.dart';
import 'package:lxbox/vpn/platform_channels.dart';
import 'package:path_provider/path_provider.dart';

import '../../parser/engine_test_setup.dart';
import '../assistant/assistant_fixtures.dart';

class _Sub extends SubscriptionController {
  var builds = 0;
  @override
  Future<void> get rehydrationDone => Future.value();
  @override
  Future<String?> generateConfig() async {
    builds++;
    return null;
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  const bg = MethodChannel(PlatformChannels.bgUpdate);

  group('без окна', () {
    setUpAll(loadEngineSections);

    late List<MethodCall> calls;

    setUp(() async {
      await setUpTempStorage();
      calls = [];
      messenger.setMockMethodCallHandler(bg, (c) async {
        calls.add(c);
        return switch (c.method) {
          'passReasons' => {'subs': false, 'usage': false, 'repair': ''},
          'checkConfig' => {'ok': true},
          'saveConfig' => {'ok': true, 'changed': true},
          _ => null,
        };
      });
      addTearDown(() => messenger.setMockMethodCallHandler(bg, null));
    });

    Future<void> settings(String json) async {
      final dir = await getApplicationDocumentsDirectory();
      await File('${dir.path}/lxbox_settings.json').writeAsString(json);
      SettingsStorage.resetCacheForTesting();
    }

    MethodCall? call(String name) =>
        calls.where((c) => c.method == name).firstOrNull;

    test('настройки переведены, собранный конфиг записан, старт повторить',
        () async {
      await settings('{"native_prefs":{}}');
      await runBackgroundUpdatePass();
      expect(await SettingsStorage.presetNamesFull(), isTrue);
      expect(await SettingsStorage.getDirections(), isNotEmpty);
      expect((call('saveConfig')?.arguments as Map?)?['config'],
          contains('outbounds'));
      expect((call('repairDone')!.arguments as Map)['ok'], isTrue);
      final order = [for (final c in calls) c.method];
      expect(order.indexOf('checkConfig'), lessThan(order.indexOf('saveConfig')));
    });

    test('часть настроек ещё у Android — конфиг не собирается, доделает окно',
        () async {
      await settings('{}');
      await runBackgroundUpdatePass();
      expect(call('saveConfig'), isNull);
      expect((call('repairDone')!.arguments as Map)['ok'], isFalse);
      expect(await SettingsStorage.presetNamesFull(), isFalse);
    });
  });

  group('окно живо', () {
    late _Sub sub;
    late HomeController home;

    setUp(() async {
      await setUpTempStorage();
      sub = _Sub();
      home = HomeController();
      DebugRegistry.I
        ..home = home
        ..sub = sub;
      addTearDown(() {
        DebugRegistry.I
          ..home = null
          ..sub = null;
        home.dispose();
      });
    });

    test('загрузка окна собирает конфиг сама — второй сборки нет', () async {
      final done = WindowStartRepair.I.bootstrapStarted();
      var stale = true;
      StartRepairResult? got;
      final run = WindowStartRepair.I
          .run('', stale: () async => stale)
          .then((r) => got = r);
      await Future<void>.delayed(const Duration(milliseconds: 250));
      expect(got, isNull);
      stale = false;
      done();
      await run;
      expect(got!.ok, isTrue);
      expect(sub.builds, 0);
    });

    test('конфиг остался старым — собирает починка, неудача — отказ', () async {
      final r = await WindowStartRepair.I.run('', stale: () async => true);
      expect(r.ok, isFalse);
      expect(sub.builds, 1);
    });
  });
}
