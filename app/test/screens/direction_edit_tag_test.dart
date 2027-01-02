import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lxbox/models/direction.dart';
import 'package:lxbox/screens/direction_edit_screen.dart';

/// Поле Tag в редакторе Направления (issue 276).
void main() {
  Future<void> open(WidgetTester tester, Direction d,
      {int mentions = 0, Set<String>? taken}) async {
    tester.view.physicalSize = const Size(900, 3000);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(MaterialApp(
      home: DirectionEditScreen(
        initial: d,
        canDelete: !d.isRequired,
        nodePool: Future.value(const []),
        takenTags: () async => {...?taken, 'vpn-1', 'chain-1'},
        jsonMentions: () async => mentions,
      ),
    ));
    await tester.pumpAndSettle();
  }

  final tagField = find.byWidgetPredicate(
      (w) => w is TextField && w.decoration?.labelText == 'Tag');
  IconButton save(WidgetTester tester) => tester.widget<IconButton>(
      find.ancestor(of: find.byIcon(Icons.check), matching: find.byType(IconButton)));
  String? error(WidgetTester tester) =>
      tester.widget<TextField>(tagField).decoration?.errorText;

  testWidgets('у vpn-1 поля нет', (tester) async {
    await open(tester, const Direction(tag: 'vpn-1', label: 'Main'));
    expect(tagField, findsNothing);
    expect(find.text('vpn-1'), findsOneWidget);
  });

  testWidgets('занятый и служебный тег не сохранить, прежний и новый — можно',
      (tester) async {
    await open(tester, const Direction(tag: 'vpn-5', label: 'Work'));
    for (final bad in ['chain-1', 'block', 'vpn-1-auto', '']) {
      await tester.enterText(tagField, bad);
      await tester.pump();
      expect(error(tester), isNotNull, reason: bad);
      expect(save(tester).onPressed, isNull, reason: bad);
    }
    for (final ok in ['vpn-5', 'work']) {
      await tester.enterText(tagField, ok);
      await tester.pump();
      expect(error(tester), isNull, reason: ok);
      expect(save(tester).onPressed, isNotNull, reason: ok);
    }
  });

  testWidgets('имя заняли при открытой форме: она остаётся и называет причину',
      (tester) async {
    final taken = <String>{};
    await open(tester, const Direction(tag: 'vpn-5', label: 'Work'),
        taken: taken);
    await tester.enterText(tagField, 'work');
    await tester.pump();
    taken.add('work');
    await tester.tap(find.byIcon(Icons.check));
    await tester.pumpAndSettle();
    expect(find.byType(DirectionEditScreen), findsOneWidget);
    expect(error(tester), isNotNull);
  });

  testWidgets('упоминания в своём JSON — с числом', (tester) async {
    await open(tester, const Direction(tag: 'vpn-5', label: 'Work'),
        mentions: 3);
    expect(find.textContaining('with this tag: 3'), findsOneWidget);
  });
}
