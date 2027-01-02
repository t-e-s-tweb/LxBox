package com.leadaxe.lxbox.vpn

import android.content.Context

/// Событие автоматизации `VPN_ERROR` от службы — когда окна нет. Окно шлёт его
/// само по событию статуса (`HomeController`), поэтому при живом окне служба
/// молчит. Гейт тот же: «Lifecycle» в App Settings → Automation
/// ([BootReceiver.isAutomationEmitLifecycle]).
object ServiceErrorEvent {
    fun send(ctx: Context, message: String) {
        if (!due(UiPresence.isAttached, BootReceiver.isAutomationEmitLifecycle(ctx))) return
        sendAutomationEvent(
            ctx, "VPN_ERROR", mapOf("code" to "tunnel_error", "message" to maskAddresses(message)),
        )
    }

    internal fun due(window: Boolean, enabled: Boolean): Boolean = enabled && !window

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
