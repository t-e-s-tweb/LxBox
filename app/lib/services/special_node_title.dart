import 'template_loader.dart';

/// Роль служебной ноды в `group_templates.magic_nodes` по outbound-[type]
/// sing-box; `null` — обычная прокси-нода.
String? specialNodeRole(String? type) => switch (type) {
      'urltest' => 'auto',
      'direct' => 'direct',
      'block' => 'block',
      _ => null,
    };

/// Имя, которым служебная нода подписана в списке вместо тега. Титул — из
/// локализованного шаблона (§279), запасной — на холодный кэш.
String? specialNodeTitle(String? type) {
  final role = specialNodeRole(type);
  if (role == null) return null;
  final title = TemplateLoader.cachedOrNull()
      ?.groupTemplates
      .magicNodes[role]
      ?.title;
  if (title != null && title.isNotEmpty) return title;
  return switch (role) {
    'auto' => 'Auto', // l10n-exempt: запасное имя до загрузки шаблона
    'direct' => 'Direct', // l10n-exempt: то же
    _ => 'Block', // l10n-exempt: то же
  };
}
