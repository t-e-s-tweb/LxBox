import 'dart:io';

import 'package:flutter_test/flutter_test.dart';

/// Вызов Dart доходит до Kotlin: метод принимает `VpnPlugin`, а
/// пересылаемый в `:bg` — ещё и `BgMethods` / `BgCcMethods`. Пропущенный даёт
/// `MissingPluginException`, его глотают, и функция молча не работает.
void main() {
  const kotlin = 'android/app/src/main/kotlin/com/leadaxe/lxbox/vpn';

  /// Их зовёт Kotlin, а не Dart.
  const fromNative = {'assistantCall', 'automationAction'};

  String read(String path) => File(path).readAsStringSync();

  final arm = RegExp(r'((?:"\w+"\s*,\s*)*"\w+")\s*->\s*(toBg\()?');
  final quoted = RegExp(r'"(\w+)"');

  /// Ветки `when` без комментариев: метод → пересылается ли в `:bg`.
  Map<String, bool> arms(String source) => {
        for (final m in arm
            .allMatches(source.replaceAll(RegExp(r'//[^\n]*'), '')))
          for (final q in quoted.allMatches(m[1]!)) q[1]!: m[2] != null,
      };

  /// Имена из списков констант и вызовы строкой на том же канале.
  Set<String> dartMethods() {
    final names = <String>{};
    final constant = RegExp(r"static const \w+\s*=\s*'(\w+)'");
    for (final f in [
      'lib/vpn/box_vpn_client/method_names.dart',
      'lib/vpn/cc_channel/method_names.dart',
    ]) {
      final found = constant.allMatches(read(f)).map((m) => m[1]!).toSet();
      expect(found, isNotEmpty, reason: f);
      names.addAll(found);
    }
    final literal = RegExp(r"invokeMethod(?:<[^(]*>)?\(\s*'(\w+)'");
    for (final f in Directory('lib').listSync(recursive: true)) {
      if (f is! File || !f.path.endsWith('.dart')) continue;
      final text = f.readAsStringSync();
      // Файл с несколькими каналами проверить по тексту нельзя.
      if (!text.contains('PlatformChannels.methods') ||
          RegExp(r'PlatformChannels\.(?!methods\b)\w+').hasMatch(text)) {
        continue;
      }
      names.addAll(literal.allMatches(text).map((m) => m[1]!));
    }
    return names.difference(fromNative);
  }

  Map<String, bool> plugin() {
    final text = read('$kotlin/VpnPlugin.kt');
    final from = text.indexOf('override fun onMethodCall');
    final to = text.indexOf('else -> result.notImplemented()', from);
    expect(from >= 0 && to > from, isTrue, reason: 'onMethodCall не найден');
    return arms(text.substring(from, to));
  }

  test('каждый метод Dart принимает VpnPlugin', () {
    expect(dartMethods().difference(plugin().keys.toSet()), isEmpty,
        reason: 'нет ветки в VpnPlugin.onMethodCall');
  });

  test('каждый пересылаемый метод исполняет :bg', () {
    final forwarded = {
      for (final e in plugin().entries)
        if (e.value) e.key,
    };
    expect(forwarded.length, greaterThan(100));
    final bg = {
      ...arms(read('$kotlin/BgMethods.kt')).keys,
      ...arms(read('$kotlin/BgCcMethods.kt')).keys,
    };
    expect(forwarded.difference(bg), isEmpty,
        reason: 'нет ветки в BgMethods / BgCcMethods');
  });

  test('разбор веток не принимает комментарий за метод', () {
    final found = arms('''
      "a", "b",
      // "c" -> старый метод
      "d" -> toBg(call, result)
      "e" -> result.success(true)
    ''');
    expect(found, {'a': true, 'b': true, 'd': true, 'e': false});
  });
}
