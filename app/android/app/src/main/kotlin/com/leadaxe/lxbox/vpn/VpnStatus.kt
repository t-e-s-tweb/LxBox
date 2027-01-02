package com.leadaxe.lxbox.vpn

enum class VpnStatus {
    Stopped,
    Starting,
    Started,
    Stopping;

    val nativeName: String get() = name
}

/// Согласие на VPN, которое надо спросить перед стартом; `null` — не надо.
/// В режиме без TUN `prepare` не зовётся: он сам отбирает VPN у другого
/// приложения.
internal inline fun <T> vpnConsent(hasTun: Boolean, prepare: () -> T?): T? =
    if (hasTun) prepare() else null
