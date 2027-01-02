import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lxbox/services/exit_info_reader.dart';
import 'package:lxbox/vpn/platform_channels.dart';

/// Журнал стартов VPN: записи приходят от native как есть, без канала — пусто.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel(PlatformChannels.methods);
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  test('старты VPN читаются, без канала список пуст', () async {
    expect(await ExitInfoReader.readStartJournal(), isEmpty);
    messenger.setMockMethodCallHandler(channel, (call) async {
      expect(call.method, 'getStartJournal');
      return [
        {'source': 'boot', 'result': 'refused', 'reason': 'no_config'},
      ];
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    expect(await ExitInfoReader.readStartJournal(), [
      {'source': 'boot', 'result': 'refused', 'reason': 'no_config'},
    ]);
  });
}
