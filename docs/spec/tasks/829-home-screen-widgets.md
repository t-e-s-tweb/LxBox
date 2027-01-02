# 829 — Home screen widgets: VPN button, button with status, server list

| Field | Value |
|---|---|
| Status | Implemented in the branch `claude/android-widgets`, emulator check pending |
| Start date | 2026-12-27 |
| Related | [Issue 269](https://github.com/Leadaxe/LxBox/issues/269), [PR 271](https://github.com/Leadaxe/LxBox/pull/271) by depocoder (the base), [Quick toggle](../features/014-AUTOMATION/FUNCTIONS/quick-toggle.md) |
| Owner decision | The look is approved by picture, 2027-01-02 |

In PR 271 this spec was numbered 823; the number was already taken by
`823-quick-actions-own-app-only.md`.

## Problem

Turning the VPN on or picking a server needs the shade or the app. The request:
do both from the home screen.

## What the person gets

Three widgets in the Android widget picker.

1. **Button** (1×1): off, connecting (a tap cancels), on.
2. **Button with status** (2×1): the same button, the state and the current
   server of the main Direction; with Auto selected — the server Auto uses now.
3. **Servers** (4×4, resizable): the state, connection time, the Direction chip
   (a tap shows the next Direction), the power button and a scrolling
   one-column list: flag, name, delay, mark of the selected server.

Light and dark looks follow the phone theme. The colours are the default ones of
the app; “System colors” of the app does not change them.

## Solution

Everything lives in `:bg`, next to the tunnel: `VpnWidgets` (events and taps),
`WidgetServers` (the data), `WidgetViews` (the look), `WidgetListService` (list
rows), `WidgetConnectActivity` (turning on), `WidgetDeathWatch`.

- **Start** is the one of the tile, `BoxVpnService.start`. The invisible window
  exists so that Android lets us ask for the VPN permission right over the home
  screen; the main window is not opened. In the mode without TUN permission is
  not asked. From the tap on, the widget shows connecting.
- **Cancel and stop** — `BoxVpnService.stop`, as from the tile; a start that has
  not reached the service yet is cancelled too. In Stopping there is nothing to
  tap.
- **VPN on**: groups, members, the selection and delays come from the core.
  Delays measured in the window are newer, the window passes them
  (`HomeWidgetDelays`, at most once in 2 s, only when changed).
- **VPN off, the app killed**: members come from the saved config; the selection
  is, in order, the pending pick, the last selection the core accepted (kept in
  `NativeCache`, the core keeps the same in `cache.db`), `default`.
- **A pick with the VPN off** goes to `pending_group_picks.json`, the service
  hands it to the core after the start. The group is marked in `widget_groups`:
  the settings know nothing of this pick, so the next build keeps the member
  while it is in the group instead of taking `default`.
- **Direction names and order** come from the window (`setDirectionLabels`) and
  are stored. Manual groups are not offered: their choice lives in the settings
  of the window.
- **A tag change of a Direction** keeps the widget on it. The window tells the
  service the new tag (`renameDirections`): the Direction open in the list is
  stored under the new tag and is found under the old one while the config or
  the core still use it, with the current title. A pick made in between is
  written twice: a pair for the config on disk and `carried` for the next build.
- **Workspace switched, the config not rebuilt yet**: the old list would belong
  to other settings, so the widget asks to open L×Box.
- **No servers**: the text opens L×Box.
- **200+ servers**: up to Android 14 the home screen asks for rows while scrolling
  (`WidgetListService`). From Android 15 the rows go inside the widget view, in one
  parcel with the header: with the service these versions collect the list on
  their own, and “the list changed” took the previous view and put it over the new
  one (the chip stayed “VPN ①” over the list of VPN ②).
  The system hands the view to the home screen by a oneway call, and for those the
  Binder buffer of a process is halved: 520 kB for all senders. On overflow the
  system takes the home screen for dead and the widgets of all apps on it freeze.
  So the rows of all lists together are limited to 240 kB, two redraws in a row
  fit. A row written alone also carries the description of the app, 2–3 kB; in a
  list it is written once for all rows, so it is taken off the size of a row (the
  first version did not, and only 70 servers were shown). By calculation from the
  Android 16 sources a row takes 500–700 bytes: 300 servers with names up to 60
  characters fit, with usual names about 450. The real size is in logcat, tag
  `VpnWidgets`, “server list”. With two lists on the home screen each gets half. The selected server is
  always in the list, even beyond the limit. A cut list ends with the row
  “560 more in L×Box”, a tap opens the app.

### The process died with the VPN on

The PR drew widgets from the living process only. If it was killed, “Connected”
stayed until the watchdog alarm (`VpnWatchdog`, 2 minutes plus the system window
of up to 75 %). Now, while the VPN is on and there are widgets, a job is left
with the system: “when the network of the app is not a VPN”. The tunnel dies with
the process, the condition comes true, the system starts `:bg`, and its start
redraws the widgets. Nothing is polled while the tunnel lives. A tap on
“Disconnect” in that state also takes off the watchdog restart.

The alarm remains the only way on Android 7–8.1, in the mode without TUN, when
L×Box itself is excluded from the tunnel and when there is no other network.
After “Force stop” Android runs nothing of the app, the widget is updated at the
next launch (Android 15 and later greys it out).

### Battery

`updatePeriodMillis=0`, no timers. Redraws: state change, selection, a finished
group check, a new config or names, a tap, a language change. Time is counted by
the home screen (`Chronometer`), so is the connecting animation. Without widgets
only the selection is remembered.

## Changed against the PR

- connecting can be cancelled; the state after the process death is true;
- colours are resources with a night set, they were fixed dark;
- three widgets instead of two, one column with scrolling instead of pages;
- Direction names and “Auto” instead of raw tags (`vpn-1`, `vpn-1-auto`);
- the selection shown with the VPN off is the one the core will start with;
- the Windows branch in `PendingGroupPicks` is removed.

## Security

No new permissions and no network calls. All components are not exported; the list
service is open to the system only (`BIND_REMOTEVIEWS`). The row template
is a mutable `PendingIntent` with an explicit private receiver. Server names are
visible on the home screen: that is the choice of the person who put the widget.

## Checks

JVM: `VpnWidgetTest`, `PendingGroupPicksTest`. Dart:
`home_widget_sync_test.dart`, `pending_group_picks_test.dart`.

On the emulator:

1. Put all three widgets, light and dark phone theme, the sizes.
2. VPN permission not granted: tap, decline, tap again, accept.
3. Start, cancel during connecting, start, stop; the tile and the app show the same.
4. Pick a server with the VPN on and off (then start), switch the Direction.
5. `kill -9` of `:bg` with the VPN on: how soon “Connected” goes away.
6. Reboot; an app without subscriptions; 200+ servers; workspace switch.
