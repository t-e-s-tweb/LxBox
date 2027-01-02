import 'package:flutter_test/flutter_test.dart';
import 'package:lxbox/models/home_state.dart';
import 'package:lxbox/services/home_widget_sync.dart';

/// Замеры окна для виджета со списком серверов.
void main() {
  HomeState up(Map<String, Map<String, int>> delays) =>
      HomeState(tunnel: TunnelStatus.connected, delayByDirection: delays);

  test('замеры уходят раз на изменение, без замеров ядра', () {
    final sent = <Map<String, Map<String, int>>>[];
    final sync = HomeWidgetDelays(push: (d) async => sent.add(d));
    final own = {'A': 50};
    final first = up({'vpn-1': own, HomeState.coreDirection: {'A': 70}});
    sync
      ..changed(first)
      ..flush()
      ..changed(first)
      ..flush();
    expect(sent, [
      {
        'vpn-1': {'A': 50},
      },
    ]);
    // Сменились только замеры ядра.
    sync
      ..changed(up({'vpn-1': own, HomeState.coreDirection: {'A': 80}}))
      ..flush();
    expect(sent, hasLength(1));
    // Остановка и новый запуск VPN — снова.
    sync
      ..changed(HomeState())
      ..changed(first)
      ..flush();
    expect(sent, hasLength(2));
  });
}
