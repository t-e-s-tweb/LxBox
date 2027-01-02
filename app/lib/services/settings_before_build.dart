import 'dns/preset_full_names.dart';
import 'settings_storage.dart';
import 'template_loader.dart';

/// Переводы настроек прошлых версий, без которых конфиг собирать нельзя: окно
/// зовёт их на запуске, пересборка конфига без окна — перед сборкой. Каждый
/// делает своё один раз на хранилище. Язык приложения к этому времени
/// применён: имена, которые сеет шаблон, берутся на нём.
Future<void> migrateSettingsBeforeBuild() async {
  // §125 F0 — one-shot миграция enabled_groups[] → directions[] (seed состава
  // Направлений из template на первом запуске). Идемпотентна. ДО первого билда
  // конфига, чтобы билдер (после F1) читал directions[] как source-of-truth.
  // best-effort: ошибка не валит запуск (try выше).
  final directionsTemplate = await TemplateLoader.load();
  await SettingsStorage.migrateDirectionsIfNeeded(
    directionsTemplate.groupTemplates,
    // §327 — `@urltest_*` в шаблоне auto-Направления резолвятся по default_value.
    varDefaults: {
      for (final v in directionsTemplate.vars) v.name: v.defaultValue,
    },
  );
  // §644 — первый seed дефолтных пресетов шаблона (`default: true`), один
  // раз на установку, ДО первого билда: Connect без открытия Routing.
  await SettingsStorage.seedDefaultPresets(directionsTemplate);
  // §612 — one-shot: passive_check (§611) true/отсутствует → автовыбор
  // least_test становится failover. ПОСЛЕ seed Направлений (чистая
  // установка получает failover и у засеянных) и ДО первого билда.
  await SettingsStorage.migrateUrltestModeIfNeeded();
  // §143 §9 — one-shot: снятый тумблер interrupt-on-switch → галки
  // Направлений. ПОСЛЕ seed Направлений и ДО первого билда.
  await SettingsStorage.migrateInterruptOnSwitchIfNeeded();
  // §757 — one-shot: рукописные ссылки rule_set на прежние теги наборов
  // правил → теги контракта 1.1.182. ПОСЛЕ seed пресетов и ДО первого билда.
  await SettingsStorage.migrateRuleSetTagRefsIfNeeded(directionsTemplate);
  // One-shot: короткие имена серверов и наборов пресета → полные. ДО
  // первого билда: сборка коротких не понимает.
  await migratePresetNames();
  // 782 — one-shot: узлы автовыбора папок «все узлы» удаляются (решение
  // владельца 01.12.2026). ДО первого билда.
  await SettingsStorage.migrateFolderAllAutoNodesIfNeeded();
}
