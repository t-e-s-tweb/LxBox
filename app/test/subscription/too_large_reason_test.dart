// ignore_for_file: depend_on_referenced_packages
import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lxbox/controllers/subscription_controller.dart';
import 'package:lxbox/models/server_list.dart';
import 'package:lxbox/models/ui_msg.dart';
import 'package:lxbox/screens/subscriptions_screen/widgets/subscription_entry_subtitle.dart';
import 'package:lxbox/services/l10n/locale_controller.dart';

/// Ответ подписки больше предела: причина видна прямо в списке источников.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final boundary = GlobalKey();
  tearDown(LocaleController.I.resetForTesting);

  SubscriptionEntry entry(UiMsg? status, {int nodes = 120}) =>
      SubscriptionEntry(
        list: SubscriptionServers(
          id: 's1',
          name: 'Big list',
          enabled: true,
          tagPrefix: '',
          detourPolicy: DetourPolicy.defaults,
          url: 'https://example.com/sub',
          lastNodeCount: nodes,
          lastUpdateStatus: UpdateStatus.failed,
          lastUpdated: DateTime.now().subtract(const Duration(hours: 3)),
          consecutiveFails: 1,
        ),
        nodeCount: nodes,
      )..status = status;

  Future<void> show(WidgetTester t, SubscriptionEntry e) =>
      t.pumpWidget(RepaintBoundary(
        key: boundary,
        child: MaterialApp(
          debugShowCheckedModeBanner: false,
          home: Scaffold(
            body: Builder(
              builder: (c) => ListTile(
                title: Text(e.name),
                subtitle: buildSubscriptionEntrySubtitle(
                    c, e, SubscriptionController()),
              ),
            ),
          ),
        ),
      ));

  const tooLarge = ErrMsg(ErrKey.responseTooLarge);
  final reason = find.byKey(const ValueKey('entry-too-large'));

  testWidgets('причина рядом со счётчиком неудач; у других сбоев её нет',
      (t) async {
    await show(t, entry(const SubStatusUpdateFailed(120, reason: tooLarge)));
    expect(t.widget<Text>(reason).data, contains('10 MB'));
    await show(
        t,
        entry(const SubStatusUpdateFailed(120,
            reason: ErrMsg(ErrKey.noConnection))));
    expect(reason, findsNothing);
  });

  // Снимок: LARGE_SHOTS=<папка> ROBOTO=<папка со шрифтами>.
  final shots = Platform.environment['LARGE_SHOTS'];
  testWidgets('снимок', (t) async {
    await t.runAsync(() async {
      for (final (family, file) in const [
        ('Roboto', 'Roboto-Regular.ttf'),
        ('MaterialIcons', 'MaterialIcons-Regular.otf'),
      ]) {
        final b =
            File('${Platform.environment['ROBOTO']}/$file').readAsBytesSync();
        await (FontLoader(family)
              ..addFont(Future.value(ByteData.sublistView(b))))
            .load();
      }
      await LocaleController.I.bootstrap('ru');
    });
    addTearDown(t.view.reset);
    t.view.physicalSize = const Size(360, 120);
    t.view.devicePixelRatio = 1;
    await show(t, entry(const SubStatusUpdateFailed(120, reason: tooLarge)));
    await t.runAsync(() async {
      final r = boundary.currentContext!.findRenderObject()!
          as RenderRepaintBoundary;
      final img = await r.toImage(pixelRatio: 3);
      final png = await img.toByteData(format: ui.ImageByteFormat.png);
      File('$shots/too-large-ru.png')
          .writeAsBytesSync(png!.buffer.asUint8List());
    });
  }, skip: shots == null);
}
