// ignore_for_file: depend_on_referenced_packages

import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lxbox/controllers/home_controller.dart';
import 'package:lxbox/models/direction.dart';
import 'package:lxbox/models/home_state.dart';
import 'package:lxbox/services/haptic_service.dart';
import 'package:lxbox/services/settings_storage.dart';
import 'package:path_provider_platform_interface/path_provider_platform_interface.dart';
import 'package:plugin_platform_interface/plugin_platform_interface.dart';

class _FakePathProvider extends PathProviderPlatform
    with MockPlatformInterfaceMixin {
  _FakePathProvider(this.tempRoot);
  final String tempRoot;
  @override
  Future<String?> getApplicationDocumentsPath() async => tempRoot;
  @override
  Future<String?> getApplicationSupportPath() async => tempRoot;
}

/// P9 (007-NODE_LIST / FEATURE.md) — «non-config savers (sort/ping) do NOT
/// raise the flag»: смена режима сортировки (`setSortMode`/`cycleSortMode`)
/// и фиксация ручного порядка (`commitManualReorder`) — чисто UI-состояние
/// (persisted в `lxbox_settings.json`, не в конфиг ядра) и НЕ должны
/// выставлять `configChangedNeedRestart`. Свидетель отсутствовал
/// (`no witness`, task 591 §007, строка 293).
///
/// Мутация, под которую тест обязан падать: если сортировка/ручной порядок
/// начнут звать `markConfigChangedNeedRestart()` (или иначе выставлять
/// `configChangedNeedRestart: true`) — тест поймает `isTrue` там, где
/// ожидается `isFalse`.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  const methods = MethodChannel('com.leadaxe.lxbox/methods');
  const ccStatus = MethodChannel('lxbox/cc/status');
  const ccGroups = MethodChannel('lxbox/cc/groups');

  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  late Directory tempDir;
  late HomeController controller;

  setUp(() async {
    SettingsStorage.resetCacheForTesting();
    tempDir = await Directory.systemTemp.createTemp('node_sort_no_dirty_');
    PathProviderPlatform.instance = _FakePathProvider(tempDir.path);
    HapticService.I.enabled = false;
    messenger.setMockMethodCallHandler(methods, (call) async => null);
    for (final ch in [ccStatus, ccGroups]) {
      messenger.setMockMethodCallHandler(ch, (call) async => null);
    }
    controller = HomeController();
  });

  tearDown(() async {
    controller.dispose();
    // §751 — `_persistSort` пишет настройки fire-and-forget; дождаться всех
    // начатых записей, иначе их `rename` упадёт на уже удалённой tempDir
    // (PathNotFoundException «after test completion» на CI).
    await SettingsStorage.settleSavesForTesting();
    for (final ch in [methods, ccStatus, ccGroups]) {
      messenger.setMockMethodCallHandler(ch, null);
    }
    if (await tempDir.exists()) await tempDir.delete(recursive: true);
  });

  test('setSortMode с туннелем up НЕ поднимает configChangedNeedRestart',
      () async {
    controller.debugSeedNodeState(group: 'vpn-1', activeNode: '🇫🇮node');
    expect(controller.state.configChangedNeedRestart, isFalse);

    controller.setSortMode(NodeSortMode.nameAsc);

    expect(controller.state.sortMode, NodeSortMode.nameAsc);
    expect(controller.state.configChangedNeedRestart, isFalse,
        reason: 'смена режима сортировки — не config-significant (§100)');
  });

  test('cycleSortMode с туннелем up НЕ поднимает configChangedNeedRestart',
      () async {
    controller.debugSeedNodeState(group: 'vpn-1', activeNode: '🇫🇮node');

    controller.cycleSortMode();
    controller.cycleSortMode();
    controller.cycleSortMode();

    expect(controller.state.configChangedNeedRestart, isFalse);
  });

  test(
      'commitManualReorder с туннелем up НЕ поднимает configChangedNeedRestart '
      'и персистит mode+order (переживает рестарт приложения)', () async {
    controller.debugSeedNodeState(
        group: 'vpn-1',
        activeNode: '🇫🇮node',
        groups: const ['vpn-1', 'a', 'b', 'c']);

    controller.commitManualReorder(const ['c', 'a', 'b']);

    expect(controller.state.sortMode, NodeSortMode.manual);
    expect(controller.state.manualOrder, ['c', 'a', 'b']);
    expect(controller.state.configChangedNeedRestart, isFalse,
        reason: 'ручной порядок — UI-состояние, не идёт в конфиг ядра');

    // Персист в lxbox_settings.json — восстановление после рестарта.
    final persisted = (await SettingsStorage.getDirectionNodeSorts())['vpn-1'];
    expect(persisted?.mode, 'manual');
    expect(persisted?.order, ['c', 'a', 'b']);
  });

  group('своя сортировка Направления (issue 277)', () {
    test('выбор остаётся у своего Направления, остальные берут общий',
        () async {
      await SettingsStorage.setNodeSort('nameAsc', const ['x', 'y']);
      await controller.reloadNodeSort();
      controller.setSelectedGroup('vpn-1');
      expect(controller.state.sortMode, NodeSortMode.nameAsc);

      controller.setSortMode(NodeSortMode.defaultOrder);
      controller.setSelectedGroup('vpn-2');
      expect(controller.state.sortMode, NodeSortMode.nameAsc);
      controller.commitManualReorder(const ['b', 'a']);

      controller.setSelectedGroup('vpn-1');
      expect(controller.state.sortMode, NodeSortMode.defaultOrder);
      expect(controller.state.manualOrder, ['x', 'y'],
          reason: 'своего порядка нет — прежний общий');
      controller.setSelectedGroup('vpn-2');
      expect(controller.state.sortMode, NodeSortMode.manual);
      expect(controller.state.manualOrder, ['b', 'a']);

      // Общая не тронута, после перезапуска всё на месте.
      await SettingsStorage.settleSavesForTesting();
      expect((await SettingsStorage.getNodeSort()).mode, 'nameAsc');
      final next = HomeController();
      addTearDown(next.dispose);
      await next.reloadNodeSort();
      next.setSelectedGroup('vpn-2');
      expect(next.state.manualOrder, ['b', 'a']);
      next.setSelectedGroup('vpn-3');
      expect(next.state.sortMode, NodeSortMode.nameAsc);
    });

    test('удаление Направления снимает его сортировку', () async {
      await SettingsStorage.setDirections([
        Direction(tag: 'vpn-1', label: 'Main'),
        Direction(tag: 'vpn-2', label: 'Aux'),
      ]);
      await SettingsStorage.setDirectionNodeSort('vpn-1', 'nameAsc', null);
      await SettingsStorage.setDirectionNodeSort('vpn-2', 'manual', ['a']);
      await SettingsStorage.deleteDirection('vpn-2');
      expect(
          (await SettingsStorage.getDirectionNodeSorts()).keys, ['vpn-1']);
    });
  });
}
