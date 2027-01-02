[English](outbound-events.md) · [Русский](outbound-events.ru.md)

# Outbound events — broadcasts about the tunnel, nodes and subscriptions

Each event category is off until the user enables it.

| Field | Value |
|-------|-------|
| Feature | [014-AUTOMATION](../FEATURE.md) |
| Promises | P7, P8, P9, P10, P13, P14 |
| State | ✅ written from code, 2026-09-28 |

## What it does

Tells the outside world what happened in the app: the tunnel came up or went
down, the node or group changed, a subscription was updated, a new version was
released. An automation app subscribes to the event ("Event → Intent
Received") and can wait for it as the answer to its command.

## Parameters

| Category (App Settings → Automation → Outbound events) | Default |
|---------------------------------------------------------|---------|
| Lifecycle | off |
| State | off |
| Subscription | off |

The first enable of any category goes through an explanatory dialog (once).

Events (prefix `com.leadaxe.lxbox.event.`):

| Event | Extras | Category | When |
|-------|--------|----------|------|
| `VPN_CONNECTED` | — | Lifecycle | the tunnel came up |
| `VPN_DISCONNECTED` | `reason`: `user` / `error` / `revoked` | Lifecycle | the tunnel went down |
| `VPN_ERROR` | `code`, `message` | Lifecycle | the tunnel failed (`tunnel_error`) or a command failed (`bad_request`, `conflict`, `not_found`, `switch_failed`, …, `error`) |
| `VPN_REVOKED` | — | Lifecycle | another app took the VPN slot |
| `UPDATE_AVAILABLE` | `version`, `url` | Lifecycle | a new version was found |
| `ACTIVE_NODE_CHANGED` | `old_tag`, `new_tag`, `group`, `reason` | State | a node was selected explicitly (in the app or by command) |
| `NODE_ALREADY_ACTIVE` | `tag`, `group` | State | `SWITCH_NODE` on the already active node |
| `ACTIVE_GROUP_CHANGED` | `old_group`, `new_group`, `reason` | State | a different group was selected |
| `SUB_REFRESHED` | `sub_id`, `nodes_count`, `delta_count` | Subscription | a subscription was updated |
| `SUB_REFRESH_FAILED` | `sub_id`, `error` | Subscription | a subscription failed to update or yielded 0 nodes |

## Inputs / Outputs

**Inputs:** tunnel status and the stop reason; an explicit node/group change;
subscription update results; the update check; command failures.
**Outputs:** an open broadcast event; the log line
`[automation] emit <EVENT> <extras> → ok` or `→ throttled`.

## Rules and invariants

- A disabled category — the event is not sent at all (not an "empty" one).
- A stop on error yields the pair `VPN_ERROR(tunnel_error)` +
  `VPN_DISCONNECTED(error)`; a slot takeover — `VPN_REVOKED` +
  `VPN_DISCONNECTED(revoked)`; a normal stop — `VPN_DISCONNECTED(user)`.
- `message` of `VPN_ERROR(tunnel_error)` is the core error text with IP
  addresses and host names replaced by `***`; the port and the rest of the
  text stay (owner's decision 2026-10-13, §638).
- The events of the tunnel (`VPN_CONNECTED`, `VPN_DISCONNECTED`,
  `VPN_REVOKED`, `VPN_ERROR(tunnel_error)`) are sent by the VPN service, with
  the app UI or without it, and for any source of the start, always-on
  included. There is one sender, so each comes once; opening or closing the
  app while the VPN connects neither loses nor repeats an event, and opening
  it over a running VPN sends nothing.
- A VPN restart is `VPN_DISCONNECTED(user)` + `VPN_CONNECTED`. A reload of the
  core that keeps the VPN up sends nothing.
- A start refused before the service took it (Android did not allow it, the
  previous process is exiting, too many restarts in a row) gives only
  `VPN_ERROR(tunnel_error)`: there was no tunnel to go down.
- Request-response: a command's success arrives in State
  (`ACTIVE_NODE_CHANGED` / `NODE_ALREADY_ACTIVE` / `ACTIVE_GROUP_CHANGED`), a
  failure — `VPN_ERROR` in Lifecycle. The settings explicitly suggest enabling
  both.
- `ACTIVE_GROUP_CHANGED` — only on a real group change, not on re-selecting
  the same one.
- `old_tag` / `old_group` are absent if there is no previous value (the first
  switch after launch); empty values are not sent.
- `reason` for an explicit node or group change is always `user`; for a switch
  inside the auto group of a Direction it is `urltest`.
- `SUB_REFRESH_FAILED` — no more than once a minute per subscription; other
  events have no rate limit.
- `sub_id` — the masked subscription address, without the token; the
  `message` of a command failure is a controlled text, an internal error →
  `internal error`.
- The event is open to any app on the device; it carries no secrets.

## Boundaries

- Health (`HEARTBEAT_FAILED`, `LATENCY_DEGRADED`, `UNATTRIBUTED_BURST`) and
  `PERMISSION_NEEDED` — reserved, there is no source; the Health category
  has no toggle.
- If the VPN process dies (Android killed it, the core crashed, the phone was
  rebooted), nobody is left to send `VPN_DISCONNECTED`. The next VPN process
  sends it late, with `reason=error`; if there is none, the event never comes.
- Events other than those of the tunnel are sent by the app UI; while it is
  not loaded, they do not go out. The exception is `ACTIVE_NODE_CHANGED` with
  `reason=urltest`: it comes from the VPN service.
- Depends on OS capabilities: delivery of broadcast events to the subscriber.

## Revisions

| # | Revision | Status | Summary |
|---|----------|--------|---------|
| 1 | [047F](../../../tasks/047F-public-intent-api/spec.md) | Implemented (2026-06-21) | Events by category, off by default, a limit for subscription failures |
| 2 | [036F](../../../tasks/036F-update-check/spec.md) | Released (v1.5.0) | The source of `UPDATE_AVAILABLE` |
| 3 | [157](../../../tasks/157-automation-drop-require-permission.md) | Done | Events are open to all subscribers, without a receiver filter |
| 4 | [042F](../../../tasks/042F-health-watchdog/spec.md) | 🚫 Won't-fix | Health events remain reserved without a source |
| 5 | [219](../../../tasks/219-deep-audit-2026-07.md) | Done (audit) | The rate-limit unit does not check the exact one-minute boundary |
| 6 | [290](../../../tasks/290-automation-node-switch-gaps.md) | complete | `NODE_ALREADY_ACTIVE`, `VPN_ERROR` on command failure, the "enable both categories" hint |
| 7 | [605](../../../tasks/605-service-live-automation-workspaces-bugs.md) | Implemented | The dead Health toggle removed; `switch_failed` code |
| 8 | [638](../../../tasks/638-audit-591-four-defects.md) | Done | `VPN_ERROR(tunnel_error)` masks addresses in `message` (P14) |
