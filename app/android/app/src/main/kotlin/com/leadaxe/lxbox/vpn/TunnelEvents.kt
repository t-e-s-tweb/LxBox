package com.leadaxe.lxbox.vpn

import android.content.Context

/// События автоматизации о самом туннеле: `VPN_CONNECTED`, `VPN_DISCONNECTED`,
/// `VPN_ERROR(tunnel_error)`, `VPN_REVOKED`. Шлёт их только служба, есть окно
/// или нет: источник один, поэтому окно, открытое или закрытое посреди
/// подключения, не теряет событие и не повторяет его. Гейт — «Lifecycle» в
/// App Settings → Automation ([BootReceiver.isAutomationEmitLifecycle]).
object TunnelEvents {
    /// Событие: имя и поля.
    internal data class Event(val name: String, val extras: Map<String, String> = emptyMap())

    /// Переход статуса [was] → [now]; [was] — статус до перехода.
    fun onStatus(ctx: Context, was: VpnStatus, now: VpnStatus, error: String? = null, revoked: Boolean = false) {
        NativeCache.setTunnelOpen(ctx, now != VpnStatus.Stopped)
        send(ctx, of(was, now, error, revoked))
    }

    /// Старт отклонён раньше, чем статус сменился.
    fun refused(ctx: Context, message: String) = send(ctx, listOf(error(message)))

    /// Новый процесс VPN: прежний погиб с поднятым (или поднимавшимся)
    /// туннелем и сообщить об этом не успел.
    fun onProcessStart(ctx: Context) {
        if (!NativeCache.isTunnelOpen(ctx)) return
        NativeCache.setTunnelOpen(ctx, false)
        send(ctx, listOf(disconnected("error")))
    }

    internal fun of(was: VpnStatus, now: VpnStatus, error: String?, revoked: Boolean): List<Event> = when {
        was == now -> emptyList()
        now == VpnStatus.Started -> listOf(Event("VPN_CONNECTED"))
        now != VpnStatus.Stopped -> emptyList()
        revoked -> listOf(Event("VPN_REVOKED"), disconnected("revoked"))
        error != null -> listOf(error(error), disconnected("error"))
        else -> listOf(disconnected("user"))
    }

    private fun disconnected(reason: String) = Event("VPN_DISCONNECTED", mapOf("reason" to reason))

    private fun error(message: String) =
        Event("VPN_ERROR", mapOf("code" to "tunnel_error", "message" to maskAddresses(message)))

    private fun send(ctx: Context, events: List<Event>) {
        if (events.isEmpty() || !BootReceiver.isAutomationEmitLifecycle(ctx)) return
        for (e in events) {
            sendAutomationEvent(ctx, e.name, e.extras)
            BgEventPipe.appLine("[automation] emit ${e.name}${e.extras.entries.joinToString("") { " ${it.key}=${it.value}" }} → ok")
        }
    }

    /// То же, что `maskNetworkAddresses` окна: IPv4, IPv6 и имена хостов → `***`.
    fun maskAddresses(raw: String): String = raw
        .replace(BRACKET_V6, "[***]")
        .replace(BARE_V6) { m ->
            val t = m.value
            // Время `12:34:56` — не адрес.
            if (t.contains("::") || t.count { it == ':' } >= 3) "***" else t
        }
        .replace(V4, "***")
        .replace(HOST, "***")

    private val BRACKET_V6 = Regex("""\[[0-9A-Za-z:.%]*:[0-9A-Za-z:.%]*\]""")
    private val BARE_V6 = Regex("""(?<![\w:.])(?:[0-9A-Fa-f]{0,4}:){2,7}[0-9A-Fa-f]{0,4}(?![\w:])""")
    private val V4 = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val HOST = Regex("""\b(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z]{2,63}\b""")
}
