import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lxbox/controllers/home_controller.dart';
import 'package:lxbox/controllers/subscription_controller.dart';
import 'package:lxbox/models/custom_rule.dart';
import 'package:lxbox/models/direction.dart';
import 'package:lxbox/models/home_state.dart';
import 'package:lxbox/models/link_group.dart';
import 'package:lxbox/models/mixin.dart';
import 'package:lxbox/models/node_link.dart';
import 'package:lxbox/models/server_list.dart';
import 'package:lxbox/models/source_chain.dart';
import 'package:lxbox/services/build_records_store.dart';
import 'package:lxbox/services/config_dirty_check.dart';
import 'package:lxbox/services/direction_mutations.dart';
import 'package:lxbox/services/pending_group_picks.dart';
import 'package:lxbox/services/settings_storage.dart';

import '../parser/engine_test_setup.dart';

/// Переименование тега Направления (issue 276): ссылки идут следом одной
/// записью, выбранный сервер переносится, отказ не меняет ничего.
void main() {
  late Directory tmp;
  const channel = MethodChannel('plugins.flutter.io/path_provider');

  setUpAll(loadEngineSections);
  tearDownAll(unloadEngineSections);

  setUp(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    tmp = await Directory.systemTemp.createTemp('lxbox_direction_rename_');
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (_) async => tmp.path);
    SettingsStorage.resetCacheForTesting();
    ConfigDirtyCheck.resetForTesting();
    PendingGroupPicks.resetForTesting();
    BuildRecordsStore.resetForTesting();
  });

  tearDown(() async {
    await PendingGroupPicks.read();
    await SettingsStorage.settleSavesForTesting();
    SettingsStorage.resetCacheForTesting();
    PendingGroupPicks.resetForTesting();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null);
    try {
      if (tmp.existsSync()) await tmp.delete(recursive: true);
    } on FileSystemException {
      // ignore
    }
  });

  Future<Direction> direction(String tag) async =>
      (await SettingsStorage.getDirections()).firstWhere((d) => d.tag == tag);

  Future<void> seed() async {
    await SettingsStorage.setDirections(const [
      Direction(tag: 'vpn-1', label: 'Main'),
      Direction(tag: 'vpn-5', label: 'Work', auto: DirectionAuto()),
      Direction(
          tag: 'vpn-2',
          label: 'Exit',
          include: ['vpn-1', 'vpn-5'],
          defaultFilter: r'^vpn-5$'),
    ]);
    await SettingsStorage.saveServerLists([
      SubscriptionServers(
        id: 's',
        name: 's',
        enabled: true,
        tagPrefix: '',
        detourPolicy: DetourPolicy.defaults
            .copyWith(overrideDetour: const NodeLink(tag: 'vpn-5')),
        url: 'https://s.example',
      ),
    ]);
    await SettingsStorage.createChain(const SourceChain(
        tag: 'chain-1',
        hops: [NodeLink(tag: 'vpn-5'), NodeLink(tag: 'vpn-2')]));
    await SettingsStorage.setLinkGroups([
      LinkGroup(tag: 'grp', members: [
        GroupMember(GroupMemberType.direction, const NodeLink(tag: 'vpn-5')),
      ]),
    ]);
    await SettingsStorage.saveRouteFinal('vpn-5');
    await SettingsStorage.saveCustomRules([
      CustomRuleTree.flat(
          name: 'r', domains: const ['x.example'], outbound: 'vpn-5'),
      CustomRuleJson(
          name: 'j',
          json: '{"domain":["y.example"],"outbound":"vpn-5"}'),
    ]);
    await SettingsStorage.setMixins([
      Mixin(target: 'route', op: 'merge', value: const {'final': 'vpn-55'}),
      Mixin(target: 'route', op: 'merge', value: const {'final': 'vpn-5-auto'}),
    ]);
    await SettingsStorage.setGroupPing('vpn-5', timeoutMs: 700);
    await SettingsStorage.setDirectionNodeSort('vpn-5', 'nameAsc', null);
    await SettingsStorage.setDirectionNodeSort(
        'vpn-2', 'manual', ['vpn-5', 'vpn-1']);
    await SettingsStorage.setHomeFilters({
      'directions': {
        'vpn-5': {'regex': 'de'},
      },
    });
    await SettingsStorage.setHomeDirection('vpn-5');
  }

  test('все ссылки идут за новым тегом, место и название прежние', () async {
    await seed();
    await DirectionMutations.save(
        'vpn-5', (await direction('vpn-5')).copyWith(tag: 'work'), null);

    expect(SettingsStorage.configDirty, isTrue);
    await SettingsStorage.settleSavesForTesting();
    SettingsStorage.resetCacheForTesting();
    final raw = jsonEncode((await SettingsStorage.exportRaw())
      ..remove('mixins')
      ..['rules'] = null);
    expect(raw, isNot(contains('"vpn-5')));

    final ds = await SettingsStorage.getDirections();
    expect(ds.map((d) => d.tag), ['vpn-1', 'work', 'vpn-2']);
    expect(ds[1].label, 'Work');
    expect(ds[2].include, ['vpn-1', 'work']);
    expect(ds[2].defaultFilter, r'^work$');
    expect(await SettingsStorage.getRouteFinal(), 'work');
    expect((await SettingsStorage.getCustomRules()).first.outbound, 'work');
    expect((await SettingsStorage.getChains()).single.hops.first.tag, 'work');
    expect((await SettingsStorage.getLinkGroups()).single.members.single.link,
        const NodeLink(tag: 'work'));
    expect(
        (await SettingsStorage.getServerLists())
            .single
            .detourPolicy
            .overrideDetour,
        const NodeLink(tag: 'work'));
    final sorts = await SettingsStorage.getDirectionNodeSorts();
    expect(sorts['work']?.mode, 'nameAsc');
    expect(sorts['vpn-2']?.order, ['work', 'vpn-1']);
    expect(
        ((await SettingsStorage.getPingOptions())['groups'] as Map).keys,
        ['work']);
    expect(await SettingsStorage.getHomeDirection(), 'work');
  });

  test('JSON руками не переписывается, упоминания сосчитаны', () async {
    await seed();
    expect(await SettingsStorage.directionTagJsonMentions('vpn-5'), 2);
    await DirectionMutations.save(
        'vpn-5', (await direction('vpn-5')).copyWith(tag: 'work'), null);
    final json = (await SettingsStorage.getCustomRules())
        .whereType<CustomRuleJson>()
        .single;
    expect(json.json, contains('"vpn-5"'));
  });

  test('названием служил тег — оно меняется вместе с ним', () async {
    await SettingsStorage.setDirections(const [
      Direction(tag: 'vpn-1', label: 'Main'),
      Direction(tag: 'ru', label: 'ru'),
    ]);
    await DirectionMutations.save(
        'ru', (await direction('ru')).copyWith(tag: 'eu'), null);
    expect((await direction('eu')).label, 'eu');
  });

  test('отказ: занятый, служебный тег и vpn-1 — хранение не тронуто', () async {
    await seed();
    final before = jsonEncode(await SettingsStorage.exportRaw());
    for (final (from, to) in [
      ('vpn-5', 'vpn-2'),
      ('vpn-5', 'chain-1'),
      ('vpn-5', 'grp'),
      ('vpn-5', 'direct-out'),
      ('vpn-5', 'vpn-2-auto'),
      ('vpn-5', ' '),
      ('vpn-1', 'main'),
    ]) {
      await expectLater(
          DirectionMutations.save(
              from, (await direction(from)).copyWith(tag: to, label: 'Z'), null),
          throwsStateError,
          reason: '$from → $to');
    }
    expect(jsonEncode(await SettingsStorage.exportRaw()), before);
  });

  test('сбой посередине: в памяти и на диске всё прежнее', () async {
    await seed();
    await SettingsStorage.settleSavesForTesting();
    // Порченая запись, на которой перепись падает после списка Направлений.
    final raw = await SettingsStorage.exportRaw();
    final file = File('${tmp.path}/lxbox_settings.json');
    final doc = jsonDecode(file.readAsStringSync()) as Map<String, dynamic>;
    doc['vars'] = 'broken';
    file.writeAsStringSync(jsonEncode(doc));
    SettingsStorage.resetCacheForTesting();
    final next = (await direction('vpn-5')).copyWith(tag: 'work');
    await expectLater(
        DirectionMutations.save('vpn-5', next, null), throwsA(anything));
    expect((await SettingsStorage.getDirections()).map((d) => d.tag),
        ['vpn-1', 'vpn-5', 'vpn-2']);
    expect(await SettingsStorage.getRouteFinal(), 'vpn-5');
    expect(raw['route_final'], 'vpn-5');
  });

  group('выбранный сервер', () {
    String config(Map<String, List<String>> groups) => jsonEncode({
          'outbounds': [
            for (final e in groups.entries)
              {'type': 'selector', 'tag': e.key, 'outbounds': e.value},
          ],
        });

    Future<void> disk(String text) async {
      final dir = (await ConfigDirtyCheck.configDir()).path;
      File('$dir/singbox_config.json').writeAsStringSync(text);
      File('$dir/${BuildRecordsStore.fileName}').writeAsStringSync(jsonEncode(
          {'config_sha256': sha256.convert(utf8.encode(text)).toString()}));
    }

    final before = config({
      'vpn-1': ['vpn-5', 'a'],
      'vpn-5': ['vpn-5-auto', 'a', 'b'],
    });
    final after = config({
      'vpn-1': ['work', 'a'],
      'work': ['work-auto', 'a', 'b'],
    });
    const moves = {'vpn-5': 'work', 'vpn-5-auto': 'work-auto'};

    test('VPN включён: выбор ждёт старта под новым тегом, и тот, что сделали '
        'до перезапуска', () async {
      await disk(before);
      PendingGroupPicks.noteLive({'vpn-1': 'vpn-5', 'vpn-5': 'b'});
      await PendingGroupPicks.renamed(moves);
      await PendingGroupPicks.configSaving(after, fromBuild: true);
      expect(await PendingGroupPicks.read(), {'vpn-1': 'work', 'work': 'b'});

      // Ядро ещё на прежнем конфиге, человек выбрал другой сервер.
      await PendingGroupPicks.pickedLive('vpn-5', 'vpn-5-auto');
      PendingGroupPicks.noteLive({'vpn-1': 'vpn-5', 'vpn-5': 'vpn-5-auto'});
      await PendingGroupPicks.configSaving(after, fromBuild: true);
      expect(await PendingGroupPicks.read(),
          {'vpn-1': 'work', 'work': 'work-auto'});
      expect(await PendingGroupPicks.renamedLive(), {'vpn-5': 'work'});

      // Перезапуск: перенос закончен.
      PendingGroupPicks.noteLive({'vpn-1': 'work', 'work': 'work-auto'});
      await PendingGroupPicks.coreOnDiskConfig();
      expect(await PendingGroupPicks.renamedLive(), isEmpty);
    });

    test('VPN выключен, приложение перезапускали: выбор известен из прошлого '
        'сеанса', () async {
      await disk(before);
      PendingGroupPicks.noteLive({'vpn-1': 'a', 'vpn-5': 'b'});
      await pumpEventQueue();
      PendingGroupPicks.resetForTesting();
      await PendingGroupPicks.renamed(moves);
      // Второе переименование до старта.
      await PendingGroupPicks.renamed(
          const {'work': 'w2', 'work-auto': 'w2-auto'});
      await PendingGroupPicks.configSaving(
          config({
            'vpn-1': ['w2', 'a'],
            'w2': ['a', 'b'],
          }),
          fromBuild: true);
      expect(await PendingGroupPicks.read(), {'w2': 'b'});
    });
  });

  group('вместе с выбором на виджете', () {
    String config(Map<String, List<String>> groups,
            {Map<String, String> defaults = const {}}) =>
        jsonEncode({
          'outbounds': [
            for (final e in groups.entries)
              {
                'type': 'selector',
                'tag': e.key,
                'outbounds': e.value,
                'default': ?defaults[e.key],
              },
          ],
        });
    final before = config({
      'vpn-1': ['vpn-5', 'a'],
      'vpn-5': ['a', 'b', 'c'],
    });
    final after = config({
      'vpn-1': ['work', 'a'],
      'work': ['a', 'b', 'c'],
    }, defaults: {
      'work': 'a',
    });
    const moves = {'vpn-5': 'work', 'vpn-5-auto': 'work-auto'};

    Future<String> path(String name) async =>
        '${(await ConfigDirtyCheck.configDir()).path}/$name';

    /// Файл, как его пишет служба после касания на виджете.
    Future<void> file(Map<String, Object> keys) async {
      File(await path('singbox_config.json')).writeAsStringSync(before);
      final sha = sha256.convert(utf8.encode(before)).toString();
      File(await path(BuildRecordsStore.fileName))
          .writeAsStringSync(jsonEncode({'config_sha256': sha}));
      File(await path(PendingGroupPicks.fileName)).writeAsStringSync(
          jsonEncode({'format': 1, 'config_sha256': sha, ...keys}));
    }

    Future<Map<String, String>> built(String text) async {
      await PendingGroupPicks.configSaving(text, fromBuild: true);
      return PendingGroupPicks.read();
    }

    test('выбор с виджета до смены тега: и для прежнего конфига, и для сборки',
        () async {
      await file({
        'picks': {'vpn-5': 'c'},
        PendingGroupPicks.widgetKey: ['vpn-5'],
      });
      await PendingGroupPicks.renamed(moves);
      expect(await PendingGroupPicks.read(), {'vpn-5': 'c', 'work': ''});
      expect(await built(after), {'work': 'c'});
      // И следующая сборка до старта.
      expect(await built('$after '), {'work': 'c'});
    });

    test('выбор с виджета после смены тега: перенесён, а не прежний', () async {
      await file({
        'picks': {'work': '', 'vpn-5': 'c'},
        PendingGroupPicks.widgetKey: ['vpn-5'],
        'renamed': moves,
        'carried': {'work': 'c'},
      });
      expect(await built(after), {'work': 'c'});
    });

    test('перенесённого узла больше нет: выбор с виджета, потом default',
        () async {
      Future<void> gone(String widget) => file({
            'picks': {'work': widget},
            PendingGroupPicks.widgetKey: ['work'],
            'renamed': moves,
            'carried': {'work': 'x'},
          });
      await gone('b');
      expect(await built(after), {'work': 'b'});
      await gone('y');
      expect(await built(after), {'work': 'a'});
    });

    test('новый выбор в окне снимает и отметку виджета, и перенос', () async {
      for (final pick in [
        () => PendingGroupPicks.picked('work', 'b'),
        () => PendingGroupPicks.awaitBuild('work'),
      ]) {
        await file({
          'picks': {'work': 'c'},
          PendingGroupPicks.widgetKey: ['work'],
          'renamed': moves,
          'carried': {'work': 'c'},
        });
        await pick();
        expect(await built(after), {'work': 'a'});
      }
    });

    test('выбор, который знает только служба (окно было закрыто)', () async {
      await file({'picks': <String, String>{}});
      addTearDown(() =>
          PendingGroupPicks.renameInService = (_) async => const {});
      PendingGroupPicks.renameInService = (m) async {
        expect(m, moves);
        return {'vpn-1': 'vpn-5', 'vpn-5': 'c'};
      };
      PendingGroupPicks.noteLive({'vpn-1': 'a', 'vpn-5': 'b'});
      await PendingGroupPicks.renamed(moves);
      expect(await built(after), {'vpn-1': 'work', 'work': 'c'});
    });

    test('тёзка прежнего тега не мешает узнать новый конфиг ядра', () async {
      await file({'picks': <String, String>{}});
      PendingGroupPicks.noteLive({'vpn-5': 'b'});
      await PendingGroupPicks.renamed(moves);
      await PendingGroupPicks.created('vpn-5');
      expect(
          await built(config({
            'vpn-5': ['a', 'b'],
            'work': ['a', 'b'],
          }, defaults: {
            'vpn-5': 'a',
          })),
          {'work': 'b', 'vpn-5': 'a'});
      await PendingGroupPicks.coreOnDiskConfig();
      expect(await PendingGroupPicks.renamedLive(), isEmpty);
    });
  });

  // Ядро с его памятью (`cache.db`: выбор по тегу, старше `default`) и служба,
  // которая на старте отдаёт ему ждущие пары и помнит последний выбор.
  group('память ядра под тегом, который уже был', () {
    late Map<String, String> cache, service;
    late Map<String, List<String>> disk, running;
    late Map<String, String> selected;

    String text(Map<String, List<String>> groups) => jsonEncode({
          'outbounds': [
            for (final e in groups.entries)
              {'type': 'selector', 'tag': e.key, 'outbounds': e.value},
          ],
        });

    void frame() {
      service.addAll(selected);
      PendingGroupPicks.noteLive(Map.of(selected));
    }

    Future<void> build(Map<String, List<String>> groups) async {
      await PendingGroupPicks.configSaving(text(groups), fromBuild: true);
      final dir = (await ConfigDirtyCheck.configDir()).path;
      File('$dir/singbox_config.json').writeAsStringSync(text(groups));
      disk = groups;
    }

    Future<void> start() async {
      running = disk;
      selected = {
        for (final e in running.entries)
          e.key: e.value.contains(cache[e.key])
              ? cache[e.key]!
              : e.value.first,
      };
      frame(); // снимок раньше службы
      for (final e in (await PendingGroupPicks.read()).entries) {
        if (running[e.key]?.contains(e.value) ?? false) {
          selected[e.key] = cache[e.key] = e.value;
          final dir = (await ConfigDirtyCheck.configDir()).path;
          final f = File('$dir/${PendingGroupPicks.fileName}');
          final j = jsonDecode(f.readAsStringSync()) as Map;
          (j['picks'] as Map).remove(e.key);
          f.writeAsStringSync(jsonEncode(j));
        }
      }
      await PendingGroupPicks.coreOnDiskConfig();
      frame();
      await PendingGroupPicks.read();
    }

    /// Выбор при включённом VPN; снимок групп приходит до или после него.
    Future<void> pick(String g, String m, {bool frameFirst = true}) async {
      selected = {...selected, g: m};
      cache[g] = m;
      if (frameFirst) frame();
      await PendingGroupPicks.pickedLive(g, m);
      if (!frameFirst) frame();
      await PendingGroupPicks.read();
    }

    Future<void> rename(String from, String to) => PendingGroupPicks.renamed(
        {from: to, '$from-auto': '$to-auto'});

    setUp(() async {
      cache = {};
      service = {};
      PendingGroupPicks.renameInService = (_) async => Map.of(service);
      addTearDown(
          () => PendingGroupPicks.renameInService = (_) async => const {});
      await build({
        'vpn-3': ['a', 'b', 'c'],
      });
      await start();
      await pick('vpn-3', 'b');
    });

    test('вернули прежний тег: остаётся последний выбор, а не память ядра',
        () async {
      await rename('vpn-3', 'gamma');
      await build({
        'gamma': ['a', 'b', 'c'],
      });
      await start();
      expect(selected, {'gamma': 'b'});
      await pick('gamma', 'c');
      await rename('gamma', 'vpn-3');
      await build({
        'vpn-3': ['a', 'b', 'c'],
      });
      await start();
      expect(selected, {'vpn-3': 'c'});
    });

    for (final frameFirst in [true, false]) {
      for (final rebuilt in [true, false]) {
        test('выбор между сменой тега и перезапуском: снимок '
            '${frameFirst ? 'до' : 'после'}, конфиг '
            '${rebuilt ? 'уже' : 'ещё не'} собран', () async {
          for (final (from, to, m) in [
            ('vpn-3', 'gamma', 'c'),
            ('gamma', 'vpn-3', 'a'),
            ('vpn-3', 'gamma', 'b'),
          ]) {
            final next = {
              to: ['a', 'b', 'c'],
            };
            await rename(from, to);
            if (rebuilt) await build(next);
            await pick(from, m, frameFirst: frameFirst);
            if (!rebuilt) await build(next);
            await start();
            expect(selected, {to: m}, reason: '$from → $to');
          }
        });
      }
    }

    test('тег вернули до перезапуска: выбор прежний и новый', () async {
      await rename('vpn-3', 'gamma');
      await build({
        'gamma': ['a', 'b', 'c'],
      });
      await rename('gamma', 'vpn-3');
      await pick('vpn-3', 'c');
      await build({
        'vpn-3': ['a', 'b', 'c'],
      });
      await start();
      expect(selected, {'vpn-3': 'c'});
    });

    test('новое Направление с тегом удалённого: его выбора не берёт, и после '
        'второй сборки до старта', () async {
      await build({});
      await start();
      await PendingGroupPicks.created('vpn-3');
      await build({
        'vpn-3': ['a', 'b', 'c'],
      });
      await build({
        'vpn-3': ['a', 'b', 'c', 'd'],
      });
      await start();
      expect(selected, {'vpn-3': 'a'});
    });

    test('тег удалённого занял тот, чей выбор неизвестен', () async {
      await build({});
      await start();
      await rename('never-ran', 'vpn-3');
      await build({
        'vpn-3': ['a', 'b', 'c'],
      });
      await start();
      expect(selected, {'vpn-3': 'a'});
    });

    for (final step in ['без перезапусков', 'с перезапуском на каждом шаге']) {
      test('два Направления поменялись тегами через третий, $step', () async {
        const all = ['a', 'b', 'c', 'd'];
        await build({'vpn-3': all, 'vpn-4': all});
        await start();
        await pick('vpn-4', 'd');
        final restart = step != 'без перезапусков';
        for (final (from, to, tags) in [
          ('vpn-3', 'tmp', ['tmp', 'vpn-4']),
          ('vpn-4', 'vpn-3', ['tmp', 'vpn-3']),
          ('tmp', 'vpn-4', ['vpn-4', 'vpn-3']),
        ]) {
          await rename(from, to);
          await build({for (final t in tags) t: all});
          if (restart) await start();
        }
        if (!restart) {
          // Бывший vpn-4 у ядра ещё под прежним тегом.
          await pick('vpn-4', 'c');
          await start();
        }
        expect(selected, {'vpn-4': 'b', 'vpn-3': restart ? 'd' : 'c'});
        // Теперь теги настоящие: новый выбор не переносится.
        await pick('vpn-3', 'a');
        await start();
        expect(selected, {'vpn-4': 'b', 'vpn-3': 'a'});
      });
    }
  });

  test('до перезапуска VPN прежний тег ядра живёт с новым названием, своей '
      'сортировкой и новым местом в хранении', () async {
    for (final name in [
      'com.leadaxe.lxbox/methods',
      'lxbox/cc/status',
      'lxbox/cc/groups',
    ]) {
      final ch = MethodChannel(name);
      final m = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      m.setMockMethodCallHandler(ch, (_) async => null);
      addTearDown(() => m.setMockMethodCallHandler(ch, null));
    }
    await seed();
    final home = HomeController();
    addTearDown(home.dispose);
    await home.init();
    home.setSelectedGroup('vpn-5');
    final sub = SubscriptionController();
    addTearDown(sub.dispose);
    await DirectionMutations.save('vpn-5',
        (await direction('vpn-5')).copyWith(tag: 'work', label: 'New'), sub);
    await home.refreshDirectionLabels();

    expect(home.storedDirection('vpn-5'), 'work');
    expect(home.state.groupLabelOf('vpn-5'), 'New');
    expect(home.state.groupLabels.keys,
        ['vpn-1', 'work', 'vpn-5', 'vpn-2']);
    home.setSortMode(NodeSortMode.defaultOrder);
    await SettingsStorage.settleSavesForTesting();
    final sorts = await SettingsStorage.getDirectionNodeSorts();
    expect(sorts['work']?.mode, 'defaultOrder');
    expect(sorts.containsKey('vpn-5'), isFalse);
  });
}
