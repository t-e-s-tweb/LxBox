/// Виджеты домашнего экрана рисует служба VPN (`VpnWidgets.kt`, процесс
/// `:bg`): окно даёт ей то, чего она не знает сама, — имена Направлений и
/// замеры узлов.
library;

import 'dart:async';
import 'dart:io' show Platform;

import 'package:flutter/foundation.dart' show mapEquals, visibleForTesting;

import '../models/home_state.dart';
import '../vpn/box_vpn_client.dart';

/// Имена Направлений по порядку главного экрана. Не бросает.
Future<void> pushDirectionLabels(Map<String, String> labels) async {
  if (!Platform.isAndroid) return;
  try {
    await BoxVpnClient.I.setDirectionLabels(labels);
  } catch (_) {}
}

/// Направления переименованы: виджеты остаются на своих. Ответ — последний
/// выбор групп, принятый ядром (служба помнит его и без окна). Не бросает.
Future<Map<String, String>> renameWidgetDirections(
    Map<String, String> moves) async {
  if (!Platform.isAndroid) return const {};
  try {
    return await BoxVpnClient.I.renameDirections(moves);
  } catch (_) {
    return const {};
  }
}

/// Замеры окна — службе: при включённом VPN и только когда они изменились,
/// не чаще раза в [pause] (массовый пинг меняет их десятки раз подряд).
class HomeWidgetDelays {
  HomeWidgetDelays({
    Future<void> Function(Map<String, Map<String, int>>)? push,
    this.pause = const Duration(seconds: 2),
  }) : _push = push;

  static final I = HomeWidgetDelays(
    push: Platform.isAndroid ? BoxVpnClient.I.setNodeDelays : null,
  );

  final Future<void> Function(Map<String, Map<String, int>>)? _push;
  final Duration pause;

  Map<String, Map<String, int>>? _sent;
  Map<String, Map<String, int>>? _next;
  Timer? _timer;

  void changed(HomeState s) {
    if (_push == null) return;
    // Новый запуск VPN — новый процесс службы: замеры нужны ей заново.
    if (!s.tunnelUp) {
      _sent = null;
      _next = null;
      return;
    }
    if (identical(s.delayByDirection, _next ?? _sent)) return;
    _next = s.delayByDirection;
    _timer ??= Timer(pause, flush);
  }

  @visibleForTesting
  void flush() {
    _timer?.cancel();
    _timer = null;
    final next = _next;
    if (next == null) return;
    _next = null;
    final before = _sent;
    _sent = next;
    final delays = forService(next);
    // Сменились только замеры ядра — службе нового нет.
    if (before != null && mapEquals(delays, forService(before))) return;
    unawaited(_push!(delays).catchError((_) {}));
  }

  /// Замеры ядра служба берёт у ядра сама.
  static Map<String, Map<String, int>> forService(
          Map<String, Map<String, int>> delays) =>
      {
        for (final e in delays.entries)
          if (e.key != HomeState.coreDirection && e.value.isNotEmpty)
            e.key: e.value,
      };
}
