// ignore_for_file: depend_on_referenced_packages
import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lxbox/controllers/home_controller.dart';
import 'package:lxbox/controllers/subscription_controller.dart';
import 'package:lxbox/screens/settings_screen.dart';
import 'package:lxbox/services/l10n/locale_controller.dart';
import 'package:lxbox/services/settings_storage.dart';
import 'package:lxbox/services/template_loader.dart';
import 'package:path_provider_platform_interface/path_provider_platform_interface.dart';
import 'package:plugin_platform_interface/plugin_platform_interface.dart';

import '../parser/engine_test_setup.dart';
import 'real_io_pump.dart';

class _FakePathProvider extends PathProviderPlatform
    with MockPlatformInterfaceMixin {
  _FakePathProvider(this.root);
  final String root;
  @override
  Future<String?> getApplicationSupportPath() async => root;
  @override
  Future<String?> getApplicationDocumentsPath() async => root;
  @override
  Future<String?> getTemporaryPath() async => root;
}

/// VPN Settings по-русски и по-китайски: английских подписей нет ни на одной
/// вкладке, выбранный протокол прокси виден целиком.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channels = [
    MethodChannel('com.leadaxe.lxbox/methods'),
    MethodChannel('lxbox/cc/status'),
    MethodChannel('lxbox/cc/groups'),
  ];
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  final boundary = GlobalKey();
  late Directory tmp;

  setUpAll(loadEngineSections);
  tearDownAll(unloadEngineSections);

  setUp(() async {
    tmp = await Directory.systemTemp.createTemp('vpn_settings_labels_');
    PathProviderPlatform.instance = _FakePathProvider(tmp.path);
    SettingsStorage.resetCacheForTesting();
    for (final ch in channels) {
      messenger.setMockMethodCallHandler(ch, (call) async => null);
    }
  });

  tearDown(() async {
    for (final ch in channels) {
      messenger.setMockMethodCallHandler(ch, null);
    }
    LocaleController.I.resetForTesting();
    SettingsStorage.resetCacheForTesting();
    try {
      if (tmp.existsSync()) await tmp.delete(recursive: true);
    } on FileSystemException {
      // ignore
    }
  });

  Future<void> open(WidgetTester t, String lang, int tab, Size size) async {
    addTearDown(t.view.reset);
    t.view.physicalSize = size;
    t.view.devicePixelRatio = 1;
    await t.runAsync(() async {
      await LocaleController.I.bootstrap(lang);
      await TemplateLoader.load();
      await SettingsStorage.setVpnMode(const VpnModeConfig.defaults()
          .copyWith(mode: 'vpn_proxy', proxyAuthEnabled: true));
    });
    final home = HomeController();
    addTearDown(home.dispose);
    await t.pumpWidget(RepaintBoundary(
      key: boundary,
      child: MaterialApp(
        debugShowCheckedModeBanner: false,
        theme: ThemeData(fontFamilyFallback: const ['Fallback']),
        home: SettingsScreen(
          homeController: home,
          subController: SubscriptionController(),
          initialTab: tab,
        ),
      ),
    ));
    for (var i = 0; i < 8; i++) {
      await realIoStep(t, fakeTime: const Duration(milliseconds: 50));
    }
  }

  Future<void> close(WidgetTester t) async {
    await t.pumpWidget(const SizedBox());
    await t.pump(const Duration(seconds: 5));
  }

  // Имена и значения, одинаковые на всех языках.
  final sameEverywhere = RegExp(
      r'^[^A-Za-z]*$|^(VPN|VPN \+ Proxy|Proxy|WireGuard|QUIC|MTU|TUN|system|warn|go)$');
  final own = {
    'ru': RegExp(r'[А-Яа-яЁё]'),
    'zh': RegExp(r'[\u4e00-\u9fff]'),
  };

  for (final lang in own.keys) {
    for (var tab = 0; tab < 3; tab++) {
      testWidgets('$lang, вкладка $tab: подписи переведены', (t) async {
        await open(t, lang, tab, const Size(800, 9000));
        final english = <String>{
          for (final e in find.byType(Text).evaluate())
            if ((e.widget as Text).data case final String s
                when !own[lang]!.hasMatch(s) && !sameEverywhere.hasMatch(s))
              s,
          for (final e in find.byType(Tooltip).evaluate())
            if ((e.widget as Tooltip).message case final String s
                when !own[lang]!.hasMatch(s) && !sameEverywhere.hasMatch(s))
              s,
        };
        expect(english, isEmpty);
        await close(t);
      });
    }
  }

  testWidgets('выбранный протокол прокси виден целиком', (t) async {
    await open(t, 'ru', 2, const Size(360, 2400));
    final field = find
        .descendant(
            of: find.byType(DropdownMenu<String>).first,
            matching: find.byType(EditableText))
        .first;
    final text = t.widget<EditableText>(field).controller.text;
    expect(text, contains('HTTP + SOCKS5'));
    final box = t.renderObject<RenderEditable>(find.descendant(
        of: field, matching: find.byWidgetPredicate(
            (w) => w.runtimeType.toString() == '_Editable')));
    expect(box.maxScrollExtent, 0, reason: 'текст не помещается');
    await close(t);
  });

  // Снимки: VPN_SHOTS=<папка> ROBOTO=<папка со шрифтами>.
  final shots = Platform.environment['VPN_SHOTS'];
  testWidgets('снимки', (t) async {
    await t.runAsync(() async {
      for (final (family, file) in const [
        ('Roboto', 'Roboto-Regular.ttf'),
        ('MaterialIcons', 'MaterialIcons-Regular.otf'),
        // Стрелки «→»: в Roboto их нет (macOS).
        ('Fallback', '/System/Library/Fonts/Supplemental/Arial Unicode.ttf'),
      ]) {
        final b = File(file.startsWith('/')
                ? file
                : '${Platform.environment['ROBOTO']}/$file')
            .readAsBytesSync();
        await (FontLoader(family)
              ..addFont(Future.value(ByteData.sublistView(b))))
            .load();
      }
    });
    for (final (tab, name, h) in const [(0, 'system', 1000.0), (2, 'mode', 1250.0)]) {
      await open(t, 'ru', tab, Size(360, h));
      await t.runAsync(() async {
        final r = boundary.currentContext!.findRenderObject()!
            as RenderRepaintBoundary;
        final img = await r.toImage(pixelRatio: 3);
        final png = await img.toByteData(format: ui.ImageByteFormat.png);
        File('$shots/vpn-settings-$name-ru.png')
            .writeAsBytesSync(png!.buffer.asUint8List());
      });
      await close(t);
    }
  }, skip: shots == null);
}
