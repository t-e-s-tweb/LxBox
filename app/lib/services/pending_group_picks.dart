/// Выбор сервера группы, которого ядро не видит, — до ядра.
///
/// Ядро на старте и перезагрузке берёт выбранного члена селектора из
/// `cache.db` раньше `default` конфига, а `cache.db` пишет только выбор при
/// запущенном ядре. Выбор на экране ручной группы без VPN, «Selected server»
/// редактора группы и фильтр сервера по умолчанию Направления (два последних
/// — с VPN или без) доходят до настроек и до `default` следующей сборки, но
/// ядро остаётся на прежнем члене.
///
/// Окно пишет такие выборы в `pending_group_picks.json` рядом с конфигом
/// парами «тег группы в конфиге → тег члена в конфиге» с SHA-256 конфига на
/// диске, к которому пары относятся (`config_sha256`). Пустой член — станет
/// известен при сохранении конфига сборкой (член пишется, только если на
/// диске текст последней сборки и конфиг не закреплён). Перед каждым
/// сохранением конфига сборкой пары пересчитываются по его `default` и
/// получают его отпечаток ([configSaving]); сохранение чужого текста файл
/// удаляет, смена слота и восстановление бэкапа — тоже ([clear]).
///
/// Применяет пары служба VPN (`PendingGroupPicks.kt`, процесс `:bg`) после
/// старта и перезагрузки ядра; окно зовёт ту же функцию службы запасным
/// путём ([HomeController] при старте сессии ядра, если ядро крутит конфиг с
/// диска). Файл общий для двух процессов: каждое изменение — под
/// блокировкой `pending_group_picks.lock` (fcntl, её же берёт служба), с
/// чтением заново и записью через временный файл и переименование; ядро
/// служба зовёт без неё. Только для устройства: не в бэкапе и не в слоте.
library;

import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:isolate';

import 'package:crypto/crypto.dart';
import 'package:flutter/foundation.dart';

import '../config/consts.dart' show kBlockOutboundTag;
import 'app_log.dart';
import 'build_records_store.dart' show BuildRecordsStore;
import 'config_dirty_check.dart';
import 'home_widget_sync.dart' show renameWidgetDirections;
import 'settings_storage.dart';
import 'workspaces/workspace_store.dart';

class PendingGroupPicks {
  PendingGroupPicks._();

  static const fileName = 'pending_group_picks.json';
  static const lockFileName = 'pending_group_picks.lock';
  static const formatVersion = 1;
  static const _configFileName = 'singbox_config.json';

  /// Ключ файла: настройки заменены целиком, пары засеет ближайшая сборка
  /// ([settingsReplaced]). Значение — SHA-256 конфига на диске в тот момент
  /// (конфиг прежних настроек; `true` — без отпечатка). Служба по нему
  /// ничего не делает и не теряет его.
  static const replacedKey = 'settings_replaced';

  /// Ключ файла: группы, чей выбор сделан на виджете домашнего экрана при
  /// выключенном VPN (`PendingGroupPicks.queue` службы). Такого выбора нет в
  /// настройках, и `default` сборки его не знает: [configSaving] оставляет
  /// члена, пока он есть в группе.
  static const widgetKey = 'widget_groups';

  /// Ручные группы последней сборки с выбором в настройках — для посева
  /// после [settingsReplaced]; считаются, только когда посев нужен.
  static ({String config, Iterable<String> Function() groups})? _seeds;

  /// Последняя поставленная правка; `null` — очередь пуста. Готовый
  /// `Future` здесь не держим: его ожидание планируется в зоне, где он
  /// создан, а ждать могут из другой (виджет-тест с поддельным временем
  /// после закрытой зоны прошлого теста не дождётся никогда). Пустая
  /// очередь — ожидания нет вовсе.
  static Future<void>? _chain;
  static int _tmpSeq = 0;

  @visibleForTesting
  static void resetForTesting() {
    _chain = null;
    _seeds = null;
    _last = null;
    _hasRenamed = false;
  }

  /// Сборка выдала конфиг [config]; [groups] — её ручные группы с выбором в
  /// настройках (итоговые теги). Нужны, если сохранение этого текста застанет
  /// отметку [replacedKey].
  static void stageBuild(String config, Iterable<String> Function() groups) {
    _seeds = (config: config, groups: groups);
  }

  /// Дождаться поставленных правок, если они есть.
  static Future<void> _drain() async {
    final pending = _chain;
    if (pending != null) await pending;
  }

  static String _sha(List<int> bytes) => sha256.convert(bytes).toString();

  /// Отпечаток конфига на диске (`''` — конфига нет), на месте: нужен
  /// только при смене настроек целиком и на старте с отметкой, а изолят
  /// стоит дороже самого хеша. Время и размер файла не годятся:
  /// `touchConfig` меняет время, не меняя содержимого.
  static String _configSha(Directory dir) {
    final f = File('${dir.path}/$_configFileName');
    try {
      return f.existsSync() ? _sha(f.readAsBytesSync()) : '';
    } on FileSystemException {
      return '';
    }
  }

  /// Есть ли ждущие пары. Ждёт поставленные в очередь правки: правка,
  /// отправленная без ожидания перед сборкой, уже на диске.
  static Future<bool> exists() async {
    await _drain();
    return File('${(await ConfigDirtyCheck.configDir()).path}/$fileName')
        .existsSync();
  }

  /// Конфиг на диске собран из прежних настроек: они заменены целиком
  /// ([settingsReplaced]), а конфиг с тех пор не переписан. Признак живёт в
  /// файле: флаг «конфиг устарел» в памяти теряется со смертью процесса, а
  /// сравнение времени изменения файлов его не ловит — смена слота
  /// выравнивает их в одну секунду. Без отметки — только проверка файла.
  static Future<bool> configPredatesSettings() async {
    await _drain();
    final dir = await ConfigDirtyCheck.configDir();
    final f = File('${dir.path}/$fileName');
    if (!f.existsSync()) return false;
    final on = _State.read(f).replacedOn;
    if (on == null) return false;
    if (on.isEmpty) return true;
    return _configSha(dir) == on;
  }

  /// Конфиг закреплён в Debug API, а окно стартует его, хотя настройки
  /// заменены ([configPredatesSettings]): закреплённый конфиг стартует, как
  /// задумано блокировкой. Отметка остаётся (посев ждёт сборки после снятия
  /// блокировки), но её отпечаток больше не совпадёт ни с одним конфигом:
  /// служба такой конфиг пускает, окно не считает его устаревшим.
  static Future<void> pinnedConfigStarts() => _edit((s, _) async {
        if (s.replacedOn == null) return false;
        s.replacedOn = _pinnedMark;
        return true;
      });

  /// Значение отметки после [pinnedConfigStarts]: не отпечаток, с SHA-256
  /// конфига не совпадает никогда.
  static const _pinnedMark = 'locked-config';

  /// Закрепление конфига (Debug API) снято. Отметка [_pinnedMark] больше не
  /// оправдана: конфиг на диске по-прежнему собран из прежних настроек и до
  /// сборки снова устаревший — отпечаток «неизвестен» (`''`), служба без
  /// окна его не запустит. Без файла или без такой отметки — ничего не
  /// пишется.
  static Future<void> configUnlocked() async {
    if (!await exists()) return;
    await _edit((s, _) async {
      if (s.replacedOn != _pinnedMark) return false;
      s.replacedOn = '';
      return true;
    });
  }

  /// Настройки переписаны целиком (слот Workspaces, восстановление или
  /// импорт бэкапа): прежние пары забываются, а выбор ручных групп в новых
  /// настройках ядро не видит (`cache.db` вне слота и бэкапа). Ставится
  /// отметка [replacedKey]: ближайшее сохранение сборки ([configSaving])
  /// ставит пару каждой ручной группе с выбором в настройках и снимает её.
  /// Отметка в файле переживает смерть процесса до сборки; пока на диске
  /// тот же конфиг, он считается устаревшим ([configPredatesSettings]).
  ///
  /// [workspace] — слот, чьи настройки сейчас лягут на сцену (по умолчанию
  /// текущий): загрузка слота ставит отметку до копирования.
  static Future<void> settingsReplaced({String? workspace}) =>
      _edit((s, dir) async {
        s.clearPicks();
        s.replacedOn = _configSha(dir);
        s.workspace = workspace ?? await WorkspaceStore.I.currentName();
        return true;
      });

  /// Изменение файла под блокировкой обоих процессов. [change] получает
  /// прочитанное заново состояние и правит его; `false` — не писать.
  static Future<void> _edit(
      Future<bool> Function(_State s, Directory dir) change) {
    // Проба правки на копии настроек: файл — вместе с самой правкой.
    if (SettingsStorage.inDraft) {
      SettingsStorage.afterCommit(() => unawaited(_edit(change)));
      return Future.value();
    }
    final next = _drain().then((_) async {
      RandomAccessFile? lock;
      try {
        final dir = await ConfigDirtyCheck.configDir();
        lock = await File('${dir.path}/$lockFileName')
            .open(mode: FileMode.append);
        await lock.lock(FileLock.blockingExclusive);
        final f = File('${dir.path}/$fileName');
        final s = _State.read(f);
        if (!await change(s, dir)) return;
        if (s.picks.isEmpty && s.replacedOn == null) {
          if (f.existsSync()) f.deleteSync();
          return;
        }
        final tmp = File('${f.path}.$pid.${_tmpSeq++}.tmp');
        tmp.writeAsStringSync(
            jsonEncode({
              'format': formatVersion,
              'config_sha256': s.sha,
              'workspace': s.workspace,
              'picks': s.picks,
              if (s.renamed.isNotEmpty || s.carried.isNotEmpty) ...{
                'renamed': s.renamed,
                'carried': s.carried,
                'renamed_config': ?s.renamedOn,
              },
              if (s.created.any(s.picks.containsKey))
                'created': [...s.created.where(s.picks.containsKey)],
              replacedKey: ?s.replacedOn,
              if (s.widget.any(s.picks.containsKey))
                widgetKey: [...s.widget.where(s.picks.containsKey)],
            }),
            flush: true);
        tmp.renameSync(f.path);
      } catch (e) {
        AppLog.I.warning('pending group picks: not saved: $e');
      } finally {
        try {
          await lock?.unlock();
        } catch (_) {}
        await lock?.close();
      }
    });
    _chain = next;
    return next.whenComplete(() {
      if (identical(_chain, next)) _chain = null;
    });
  }

  /// Отпечаток конфига на диске (`''` — конфига нет) и признак «это текст
  /// последней сборки»: записи сборки ([BuildRecordsStore]) записаны под
  /// тот же отпечаток.
  static Future<({String sha, bool built})> _diskState(Directory dir) async {
    final path = '${dir.path}/$_configFileName';
    final records = '${dir.path}/${BuildRecordsStore.fileName}';
    return Isolate.run(() {
      final f = File(path);
      if (!f.existsSync()) return (sha: '', built: false);
      final sha = _sha(f.readAsBytesSync());
      var built = false;
      try {
        final r = File(records);
        if (r.existsSync()) {
          final j = jsonDecode(r.readAsStringSync());
          built = j is Map && j['config_sha256'] == sha;
        }
      } catch (_) {}
      return (sha: sha, built: built);
    });
  }

  /// Пары другого слота забываются; пары, записанные для другого конфига,
  /// теряют члена: он станет известен при следующем сохранении сборкой.
  /// `true` — на диске текст последней сборки, теги карты сборки к нему
  /// относятся.
  static Future<bool> _rebase(_State s, Directory dir) async {
    final current = await WorkspaceStore.I.currentName();
    // Пары другого слота сюда не относятся.
    if (s.workspace != null && s.workspace != current) s.clearPicks();
    s.workspace = current;
    final disk = await _diskState(dir);
    if (s.sha != disk.sha) {
      s.picks.updateAll((_, _) => '');
      s.sha = disk.sha;
    }
    return disk.built && !await SettingsStorage.getConfigLockedForDebug();
  }

  /// В группе [group] выбран [member] (итоговые теги карты последней
  /// сборки). Если на диске не текст последней сборки (импорт, редактор
  /// конфига, Debug API) или конфиг закреплён в Debug API, теги могут к
  /// нему не относиться: пара пишется без члена и ждёт сборки (выбор уже в
  /// настройках, сборка даст члена).
  static Future<void> picked(String group, String member) {
    onPick?.call(group);
    return _picked(group, member);
  }

  /// Выбор в группе сейчас сменят (снапшоты запоминают прежний).
  static void Function(String group)? onPick;

  static Future<void> _picked(String group, String member) =>
      _edit((s, dir) async {
        final built = await _rebase(s, dir);
        s.carried.remove(group);
        s.widget.remove(group);
        s.created.remove(group);
        s.picks[group] = built ? member : '';
        return true;
      });

  /// Выбор группы [group] сменился в настройках, член станет известен при
  /// сохранении конфига сборкой.
  static Future<void> awaitBuild(String group) {
    onPick?.call(group);
    return _awaitBuild(group);
  }

  static Future<void> _awaitBuild(String group) => _edit((s, dir) async {
        await _rebase(s, dir);
        s.carried.remove(group);
        s.widget.remove(group);
        s.picks[group] = '';
        return true;
      });

  /// Направление [tag] только что создано. `cache.db` помнит выбор по имени:
  /// от удалённого тёзки новому достался бы его сервер. Ближайшая сборка даст
  /// паре свой `default`, для Направления с автовыбором — автовыбор.
  static Future<void> created(String tag) => _edit((s, dir) async {
        await _rebase(s, dir);
        s.markCreated(tag);
        return true;
      });

  // ── Переименованные Направления ──
  //
  // `cache.db` помнит выбор по тегу, у нового тега там пусто. Поэтому выбор
  // переносится парой: группа под новым тегом → её сервер. Переносится и
  // выбор групп, где стояло само Направление. Пара с переносом ждёт старта
  // ядра, как обычная, но члена берёт не из `default` сборки, а из переноса.
  // Под новым тегом в `cache.db` может лежать и запись прежнего его
  // владельца (тег вернули, заняли тег удалённого): пара её перебивает, а
  // если выбора не знаем — пишется, как у созданного Направления ([created]).
  //
  // Чьи теги у ядра, по именам не узнать (теги могли поменяться местами).
  // Поэтому файл помнит конфиг, лежавший на диске при переименовании
  // ([_State.renamedOn]): другой текст на диске собран уже под новые теги, и
  // старт ядра на нём заканчивает перенос.

  static const _lastFile = 'last_group_picks.json';

  /// Что выбрано в группах ядра, по последнему снимку. Живёт и в файле: при
  /// выключенном VPN спросить ядро нельзя. Как и `cache.db` — на устройстве,
  /// не в бэкапе и не в слоте.
  static Map<String, String>? _last;

  static Future<Map<String, String>> _lastPicks() async {
    if (_last case final known?) return known;
    try {
      final f =
          File('${(await ConfigDirtyCheck.configDir()).path}/$_lastFile');
      if (f.existsSync()) {
        final j = jsonDecode(f.readAsStringSync());
        if (j is Map) return _last ??= j.cast<String, String>();
      }
    } catch (_) {
      // Файла нет или он битый — выбор неизвестен.
    }
    return _last ??= {};
  }

  /// Выбор в группах работающего ядра (каждый снимок групп).
  static void noteLive(Map<String, String> picks) {
    if (picks.isEmpty || mapEquals(picks, _last)) return;
    _last = Map.of(picks);
    unawaited(_saveLast());
    if (!_hasRenamed) return;
    unawaited(_edit((s, _) async {
      if (s.renamed.isEmpty) {
        _hasRenamed = false;
        return false;
      }
      if (s.rebuilt) {
        // Снимок может быть и от нового ядра, раньше [coreOnDiskConfig]: в
        // нём есть тег, которого прежнее не знало. По обмену тегами не
        // отличить — выбор человека тогда приносит [pickedLive].
        final fresh =
            s.renamed.values.toSet().difference(s.renamed.keys.toSet());
        if (fresh.isEmpty || fresh.any(picks.containsKey)) return false;
      }
      _carry(s, picks);
      return true;
    }));
  }

  /// Ядро работает на конфиге с диска. Он собран после переименования —
  /// ядро знает новые теги, перенос закончен; пары с членом ждут службу.
  /// То же делает служба на старте ядра (`applyIn`, `fresh`).
  static Future<void> coreOnDiskConfig() => _edit((s, _) async {
        if (s.renamed.isEmpty && s.carried.isEmpty) return false;
        if (!s.rebuilt) return false;
        s.renamed.clear();
        s.carried.clear();
        s.renamedOn = null;
        return true;
      });

  static bool _hasRenamed = false;

  static Future<void> _saveLast() async {
    try {
      final path = '${(await ConfigDirtyCheck.configDir()).path}/$_lastFile';
      final tmp = File('$path.$pid.${_tmpSeq++}.tmp')
        ..writeAsStringSync(jsonEncode(_last));
      tmp.renameSync(path);
    } catch (e) {
      AppLog.I.warning('last group picks: not saved: $e');
    }
  }

  /// Направление переименовано: [moves] — прежний тег → новый, вместе с
  /// двойником автовыбора. Служба переносит к себе Направление виджетов и
  /// отвечает выбором, который ядро приняло при закрытом окне.
  static Future<void> renamed(Map<String, String> moves) async {
    if (SettingsStorage.inDraft) {
      SettingsStorage.afterCommit(() => unawaited(renamed(moves)));
      return;
    }
    final last = {...await _lastPicks(), ...await renameInService(moves)};
    String to(String t) => moves[t] ?? t;
    await _edit((s, dir) async {
      await _rebase(s, dir);
      // Новый тег в настройках был свободен: запись под ним, если ядро не
      // знает так другое Направление, — от прежнего владельца.
      for (final t in moves.values) {
        if (!s.renamed.containsKey(t)) last.remove(t);
      }
      final diskRenamed = s.rebuilt ? const {} : Map.of(s.renamed);
      s.renamed
        ..updateAll((_, now) => to(now))
        ..addAll({
          for (final m in moves.entries)
            if (!s.renamed.containsKey(m.key)) m.key: m.value,
        });
      // Вернули тег, под которым Направление знает и ядро.
      final back = {
        for (final e in s.renamed.entries)
          if (e.key == e.value) e.key,
      };
      s.renamed.removeWhere((from, now) => from == now);
      s.renamedOn = s.sha;
      final created = s.created.map(to).toSet();
      s.created
        ..clear()
        ..addAll(created);
      String now(String t) => to(diskRenamed[t] ?? t);

      final pairs = Map.of(s.picks);
      final carried = {
        for (final e in s.carried.entries)
          if (pairs.containsKey(e.key)) to(e.key): to(e.value),
      };
      s.picks.clear();
      s.carried.clear();
      _carry(s, last);
      // Уже перенесённое новее снимка: туда же пишет виджет.
      for (final e in carried.entries) {
        s.carried[e.key] = e.value;
        s.picks[e.key] ??= '';
      }
      pairs.forEach((group, member) {
        if (member.isEmpty) {
          // Пара без члена — уже под тегом настроек. Члена даст сборка; без
          // переноса это новая правка человека.
          final g = to(group);
          if (!carried.containsKey(g)) s.carried.remove(g);
          s.picks[g] ??= '';
          return;
        }
        // Пара с членом — для конфига на диске, в нём теги прежние: без
        // новой сборки VPN запустится на нём. Для сборки — перенос.
        final g = now(group), m = now(member);
        s.picks[group] = member;
        if (g == group && m == member) {
          s.carried.remove(g);
        } else {
          s.carried[g] = m;
          s.picks[g] ??= '';
        }
      });
      // Выбор неизвестен: чужой записи под новым тегом не брать.
      for (final t in moves.values) {
        if (!t.endsWith('-auto') &&
            !back.contains(t) &&
            !s.picks.containsKey(t)) {
          s.markCreated(t);
        }
      }
      _hasRenamed = true;
      return true;
    });
  }

  /// Сообщить службе о новых тегах; ответ — последний выбор групп, принятый
  /// ядром, под прежними тегами.
  @visibleForTesting
  static Future<Map<String, String>> Function(Map<String, String> moves)
      renameInService = renameWidgetDirections;

  /// Перенести выбор [live] (теги ядра) под нынешние теги. Ждущая пара с
  /// членом и пара без переноса — более новый выбор: остаются.
  static void _carry(_State s, Map<String, String> live) {
    live.forEach((group, member) {
      final g = s.renamed[group] ?? group;
      if (!s.rebuilt && (s.picks[group] ?? '').isNotEmpty) return;
      if (s.picks.containsKey(g) && !s.carried.containsKey(g)) return;
      _carryOne(s, group, member);
    });
  }

  static void _carryOne(_State s, String group, String member) {
    final g = s.renamed[group] ?? group;
    final m = s.renamed[member] ?? member;
    if (g == group && m == member) {
      if (s.carried.remove(g) != null) s.picks.remove(g);
      return;
    }
    s.carried[g] = m;
    if (s.rebuilt) {
      // VPN может запуститься и без новой сборки: пара — сразу с членом.
      s.picks[g] = m;
    } else {
      // Члена поставит ближайшая сборка: конфиг на диске ещё прежний.
      s.picks[g] ??= '';
    }
  }

  /// Переименованные Направления, которых ядро под новым тегом ещё не
  /// видело: прежний тег → новый.
  static Future<Map<String, String>> renamedLive() async {
    await _drain();
    try {
      final dir = await ConfigDirtyCheck.configDir();
      final s = _State.read(File('${dir.path}/$fileName'));
      _hasRenamed = s.renamed.isNotEmpty;
      return {
        for (final e in s.renamed.entries)
          if (!e.key.endsWith('-auto')) e.key: e.value,
      };
    } catch (_) {
      return const {};
    }
  }

  /// В группе ядра [group] человек выбрал [member]: пара снимается. Группу
  /// или члена переименовали, а ядро ещё на прежних тегах, — выбор
  /// переносится: в `cache.db` он под прежним.
  static Future<void> pickedLive(String group, String member) =>
      _edit((s, _) async {
        if (s.picks.isEmpty) return false;
        final g = s.renamed[group] ?? group;
        final moved = g != group || (s.renamed[member] ?? member) != member;
        if (!moved) return _drop(s, g);
        // Ждущая пара под прежним тегом отменена этим выбором.
        if (!s.rebuilt) s.picks.remove(group);
        s.widget.remove(g);
        s.created.remove(g);
        _carryOne(s, group, member);
        return true;
      });

  /// Выбора в группе [group] больше нет: пара снимается, ядро остаётся на
  /// своём члене. Перенесённый выбор и есть этот член — он остаётся.
  static Future<void> forget(String group) => _edit(
      (s, _) async => !s.carried.containsKey(group) && _drop(s, group));

  static bool _drop(_State s, String group) {
    final carried = s.carried.remove(group) != null;
    return s.picks.remove(group) != null || carried;
  }

  /// Фильтр сервера по умолчанию Направления [tag] сменился с [from] на
  /// [to] (с VPN или без): член станет известен при сборке ([awaitBuild]),
  /// служба отдаст его ядру после старта или перезагрузки. Пустой фильтр —
  /// выбора нет: пара снимается, ядро остаётся на своём члене.
  static Future<void> defaultFilterEdited(String tag, String from, String to) {
    if (from == to) return Future<void>.value();
    return to.isEmpty ? forget(tag) : awaitBuild(tag);
  }

  /// Конфиг [text] сейчас запишется на диск. Текст сборки ([fromBuild]) —
  /// пары пересчитываются по его `default` (группы нет или `default` не
  /// выбор — пара снимается) и получают его отпечаток; любой другой текст —
  /// файл удаляется. Ждать до записи конфига: служба, стартуя на новом
  /// конфиге, должна видеть уже его отпечаток.
  static Future<void> configSaving(String text, {required bool fromBuild}) async {
    if (!await exists()) return;
    await _edit((s, _) async {
      final current = await WorkspaceStore.I.currentName();
      var changed = false;
      if (s.workspace != null && s.workspace != current && s.picks.isNotEmpty) {
        s.clearPicks();
        changed = true;
      }
      // Настройки заменены целиком: ручным группам с выбором в настройках —
      // пары, члена даст `default` этого текста. Только текст сборки: у
      // другого текста карты групп нет, отметка ждёт сборки.
      var seeded = false;
      final seeds = _seeds;
      if (fromBuild &&
          s.replacedOn != null &&
          seeds != null &&
          (identical(seeds.config, text) || seeds.config == text)) {
        for (final g in seeds.groups()) {
          s.picks.putIfAbsent(g, () => '');
        }
        s.replacedOn = null;
        seeded = true;
      }
      if (s.picks.isEmpty) return changed || seeded;
      if (!fromBuild) {
        s.clearPicks();
        return true;
      }
      s.workspace = current;
      final groups = s.picks.keys.toList();
      final fresh = s.created.intersection(groups.toSet());
      final carried = Map.of(s.carried);
      // Выбор с виджета остаётся, если новая сборка сохранила узел.
      final kept = {
        for (final g in groups)
          if (s.widget.contains(g) && s.picks[g]!.isNotEmpty) g: s.picks[g],
      };
      final r = await Isolate.run(() {
        Object? cfg;
        try {
          cfg = jsonDecode(text);
        } catch (_) {}
        return (
          sha: _sha(utf8.encode(text)),
          defaults: {
            for (final g in groups)
              g: switch ((carried[g], kept[g])) {
                // Перенос хранит и выбор с виджета, сделанный после смены
                // тега: служба пишет его туда же. Пара виджета при нём — для
                // прежнего конфига.
                (final String m, _) when _carriedPick(cfg, g, m) != null =>
                  _carriedPick(cfg, g, m),
                (_, final String m) when _hasMember(cfg, g, m) => m,
                _ => pickedDefault(cfg, g, created: fresh.contains(g)),
              },
          },
        );
      });
      s.sha = r.sha;
      for (final g in groups) {
        final m = r.defaults[g];
        if (m == null) {
          s.picks.remove(g);
        } else {
          s.picks[g] = m;
        }
      }
      return true;
    });
  }

  /// Ждущие пары (для тестов и диагностики).
  /// Содержимое файла для снапшота; `null` — файла нет.
  static Future<Map<String, Object?>?> exportState() async {
    await _drain();
    final f = File('${(await ConfigDirtyCheck.configDir()).path}/$fileName');
    try {
      if (!f.existsSync()) return null;
      final j = jsonDecode(f.readAsStringSync());
      return j is Map<String, dynamic> ? j : null;
    } catch (_) {
      return null;
    }
  }

  /// Вернуть состояние снапшота: прежние ждущие пары [raw] и выбор групп
  /// [picks], сделанный при работавшем ядре. Конфиг снапшота уже на диске.
  static Future<void> restoreState(
    Map<String, Object?>? raw, {
    required Map<String, String> picks,
    required String workspace,
  }) =>
      _edit((s, dir) async {
        final old = _State.from(raw);
        s.clearPicks();
        s.picks.addAll(old.picks);
        // Ждущий выбор новее того, что стояло в ядре.
        for (final e in picks.entries) {
          if ((s.picks[e.key] ?? '').isEmpty) s.picks[e.key] = e.value;
        }
        s.widget
          ..clear()
          ..addAll(old.widget);
        s.replacedOn = old.replacedOn;
        s.workspace = workspace;
        s.sha = _configSha(dir);
        return true;
      });

  static Future<Map<String, String>> read() async {
    await _drain();
    final dir = await ConfigDirtyCheck.configDir();
    return _State.read(File('${dir.path}/$fileName')).picks;
  }

  /// Отпечаток, под которым записаны пары (для тестов).
  @visibleForTesting
  static Future<String> readSha() async {
    await _drain();
    final dir = await ConfigDirtyCheck.configDir();
    return _State.read(File('${dir.path}/$fileName')).sha;
  }
}

/// Член группы [group], ставший `default` конфига [config] по выбору
/// человека; `null` — группы-селектора нет, `default` нет (ядро берёт
/// первого члена) или это не выбор: двойник автовыбора `<group>-auto` или
/// `block` (Направление, чей фильтр ничего не поймал, или пустое).
///
/// [created] — запись группы в `cache.db` чужая: берётся то, на чём ядро
/// стояло бы без неё, — любой `default`, а без него первый член.
String? pickedDefault(Object? config, String group, {bool created = false}) {
  if (config is! Map) return null;
  final outbounds = config['outbounds'];
  if (outbounds is! List) return null;
  for (final o in outbounds) {
    if (o is! Map || o['tag'] != group) continue;
    if (o['type'] != 'selector') return null;
    final d = o['default'];
    if (created) {
      if (d is String && d.isNotEmpty) return d;
      final members = o['outbounds'];
      return members is List && members.isNotEmpty ? '${members.first}' : null;
    }
    if (d is! String || d.isEmpty) return null;
    if (d == '$group-auto' || d == kBlockOutboundTag) return null;
    return d;
  }
  return null;
}

/// Перенесённый выбор [member] группы [group] в конфиге [config]: он сам, если
/// член на месте; `''` — группы нет (Направление выключено), пара ждёт;
/// `null` — такого члена больше нет.
String? _carriedPick(Object? config, String group, String member) {
  final outbounds = config is Map ? config['outbounds'] : null;
  if (outbounds is! List) return null;
  for (final o in outbounds) {
    if (o is! Map || o['tag'] != group) continue;
    final members = o['outbounds'];
    return members is List && members.contains(member) ? member : null;
  }
  return '';
}

/// В селекторе [group] конфига [config] есть член [member].
bool _hasMember(Object? config, String group, String member) {
  final outbounds = config is Map ? config['outbounds'] : null;
  if (outbounds is! List) return false;
  return outbounds.any((o) =>
      o is Map &&
      o['tag'] == group &&
      o['type'] == 'selector' &&
      o['outbounds'] is List &&
      (o['outbounds'] as List).contains(member));
}

class _State {
  _State(this.sha, this.picks, this.workspace,
      [this.replacedOn, Set<String>? widget])
      : widget = widget ?? {};

  /// Переименованные Направления: тег в ядре → тег в настройках.
  final Map<String, String> renamed = {};

  /// Выбор, перенесённый под новые теги: группа → член.
  final Map<String, String> carried = {};

  /// Отпечаток конфига, лежавшего на диске при последнем переименовании.
  String? renamedOn;

  /// Конфиг, к которому относятся пары, собран уже под новые теги.
  bool get rebuilt => renamedOn != sha;

  /// Направления, под чьим тегом в `cache.db` может быть чужая запись: пока
  /// пара ждёт, члена даёт `default` сборки, каким бы он ни был.
  final Set<String> created = {};

  void markCreated(String tag) {
    created.add(tag);
    carried.remove(tag);
    widget.remove(tag);
    picks[tag] = '';
  }

  void clearPicks() {
    picks.clear();
    renamed.clear();
    carried.clear();
    created.clear();
    renamedOn = null;
  }

  String sha;
  final Map<String, String> picks;
  String? workspace;

  /// Отметка [PendingGroupPicks.replacedKey]: отпечаток конфига прежних
  /// настроек (`''` — неизвестен); `null` — отметки нет.
  String? replacedOn;

  /// Группы [PendingGroupPicks.widgetKey].
  final Set<String> widget;

  static _State read(File f) {
    try {
      if (f.existsSync()) return from(jsonDecode(f.readAsStringSync()));
    } catch (_) {
      // Битый файл — ждущих пар нет.
    }
    return _State('', {}, null);
  }

  static _State from(Object? j) {
    if (j is Map && j['format'] == PendingGroupPicks.formatVersion) {
      final p = j['picks'];
      return _State(
        j['config_sha256'] is String ? j['config_sha256'] as String : '',
        {
          if (p is Map)
            for (final e in p.entries)
              if (e.key is String && e.value is String)
                e.key as String: e.value as String,
        },
        j['workspace'] is String ? j['workspace'] as String : null,
        switch (j[PendingGroupPicks.replacedKey]) {
          final String sha => sha,
          true => '',
          _ => null,
        },
        {
          if (j[PendingGroupPicks.widgetKey] case final List<dynamic> tags)
            ...tags.whereType<String>(),
        },
      )
        ..renamed.addAll(_strings(j['renamed']))
        ..carried.addAll(_strings(j['carried']))
        ..renamedOn = switch (j['renamed_config']) {
          final String sha => sha,
          _ => null,
        }
        ..created.addAll([
          if (j['created'] case final List<dynamic> tags)
            ...tags.whereType<String>(),
        ]);
    }
    return _State('', {}, null);
  }

  static Map<String, String> _strings(Object? m) => {
        if (m is Map)
          for (final e in m.entries)
            if (e.key is String && e.value is String)
              e.key as String: e.value as String,
      };
}
