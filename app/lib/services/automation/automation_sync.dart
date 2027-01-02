import 'dart:io' show Platform;

import '../../models/direction.dart' show kDirectionAutoSuffix;
import '../../vpn/box_vpn_client.dart';
import '../pending_group_picks.dart';
import '../settings_storage.dart';
import '../home_widget_sync.dart';
import 'event_emitter.dart';

/// §605 — привести автоматизацию в соответствие с хранилищем: перечитать
/// emit-гейты и выставить receiver'ы (`setComponentEnabledSetting`) по
/// `automation_receive_enabled`.
///
/// Переменная приёма — обычная запись allowlist: восстановление бэкапа и
/// загрузка набора меняют её, минуя тумблер. Без синка набор «выкл» оставлял
/// приём включённым (и наоборот). Зовётся на старте приложения, после загрузки
/// набора и после восстановления бэкапа.
///
/// §721 — тем же проходом в native уходит `appfunctions_enabled` (зеркало
/// `boxvpn_boot` + состояние Android AppFunctions): полный ресинк на старте.
///
/// [setReceiver], [setAppFunctions] — inject-точки для тестов (по умолчанию
/// native-вызовы; AppFunctions — только на Android).
Future<void> syncAutomationFromStorage({
  Future<void> Function(bool enabled)? setReceiver,
  Future<void> Function(bool enabled)? setAppFunctions,
}) async {
  await AutomationEventEmitter.I.reload();
  final receive = await SettingsStorage.getAutomationReceiveEnabled();
  await (setReceiver ?? BoxVpnClient.I.setAutomationEnabled)(receive);
  final appFunctions =
      setAppFunctions ??
      (Platform.isAndroid ? BoxVpnClient.I.setAppFunctionsEnabled : null);
  if (appFunctions != null) {
    await appFunctions(await SettingsStorage.getAppFunctionsEnabled());
  }
}

/// Теги автогрупп Направлений — службе (`:bg`, `AutoSwitch.kt`): она ловит
/// автосмену узла для события `ACTIVE_NODE_CHANGED` с `reason=urltest` и
/// счётчика переключений Auto без окна. Пушится после успешной сборки
/// конфига и на старте. Не бросает.
Future<void> pushDirectionAutoTags() async {
  if (!Platform.isAndroid) return;
  try {
    final directions = await SettingsStorage.getDirections();
    // До перезапуска ядро знает переименованное Направление под прежним тегом.
    final former = await PendingGroupPicks.renamedLive();
    await BoxVpnClient.I.setDirectionAutoTags({
      for (final d in directions) d.autoTag,
      for (final t in former.keys) '$t$kDirectionAutoSuffix',
    }.toList());
    await pushDirectionLabels({for (final d in directions) d.tag: d.displayLabel});
  } catch (_) {}
}
