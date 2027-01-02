import 'package:flutter/material.dart';

import '../../services/special_node_title.dart';

/// §125/§267 — отображение служебных нод (direct / auto / block) человекочитаемым
/// label'ом + иконкой вместо голого tag'а.
///
/// Тип берётся ТОЧНО из сохранённого конфига (`ParsedConfig.byTag[tag].type`),
/// а не по маске имени. Так теги auto-двойников (`vpn-1-auto`, ...) и `direct-out`
/// подменяются надёжно, без зависимости от их конкретного имени.
///
/// §267 — служебная нода описана в шаблоне (`group_templates.magic_nodes`) по
/// role-ключу. Здесь ветвимся по role (см. `specialNodeRole` — маппинг
/// sing-box outbound-type → role). `label` — зеркало `magic_nodes.*.title`
/// (`Auto`/`Direct`/`Block`); иконка остаётся в коде (IconData не сериализуется
/// в шаблон и тришейкается компилятором).
class SpecialNodeDisplay {
  const SpecialNodeDisplay({required this.label, required this.icon});

  final String label;
  final IconData icon;
}

/// Возвращает display-подмену для служебной ноды по её outbound-[type] из
/// конфига, либо `null` для обычной прокси-ноды (показывается её tag как есть).
///
/// - `direct`  → «Direct» (прямой выход наружу).
/// - `urltest` → «Auto» (latency-test группа, авто-выбор быстрейшего).
/// - `block`   → «Block» (дроп трафика, §201).
SpecialNodeDisplay? specialNodeDisplayForType(String? outboundType) {
  final label = specialNodeTitle(outboundType);
  if (label == null) return null;
  return SpecialNodeDisplay(
    label: label,
    icon: switch (specialNodeRole(outboundType)) {
      'direct' => Icons.public,
      // ✨ — узнаваемая иконка auto (как был эмодзи в старом теге '✨auto').
      'auto' => Icons.auto_awesome,
      _ => Icons.block,
    },
  );
}
