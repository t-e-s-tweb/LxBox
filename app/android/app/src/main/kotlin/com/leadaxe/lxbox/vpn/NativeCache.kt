package com.leadaxe.lxbox.vpn

import android.content.Context
import android.content.SharedPreferences

/// Внутренний кэш Kotlin: то, что Kotlin выбрал или запомнил сам и чего
/// пользователь не настраивал (последний получатель окна Send, предохранитель
/// sticky-рестартов, зеркало запушенной локали). Пишет и читает только Kotlin,
/// Dart о нём не знает, в бэкап не идёт; пустой или битый файл = пустой кэш.
/// Настройки сюда не кладутся — их место `lxbox_settings.json` и зеркало
/// `boxvpn_boot` (ARCHITECTURE.md → «Persistent storage»). §707 итер. 9.
object NativeCache {
    private const val PREF_NAME = "lxbox_native_cache"

    private const val KEY_CLIP_TAG = "clip_tag"
    private const val KEY_CLIP_PEER = "clip_peer"
    private const val KEY_CLIP_NAME = "clip_name"
    private const val KEY_VPN_DESIRED = "vpn_desired"
    private const val KEY_STICKY_RESTART_COUNT = "sticky_restart_count"
    private const val KEY_STICKY_RESTART_WINDOW_START = "sticky_restart_window_start"
    private const val KEY_LAST_PUSHED_LOCALE = "last_pushed_locale"
    private const val KEY_SHORTCUT_RELABEL_PENDING = "shortcut_relabel_pending"
    private const val KEY_SHORTCUT_INTENT_REV = "shortcut_intent_rev"

    /// Ключи состояния, которые до итерации 9 лежали в зеркале `boxvpn_boot`.
    /// Состояние одного запуска: не переносятся, а удаляются оттуда один раз.
    private val LEGACY_BOOT_KEYS = listOf(
        KEY_VPN_DESIRED,
        KEY_STICKY_RESTART_COUNT,
        KEY_STICKY_RESTART_WINDOW_START,
        KEY_LAST_PUSHED_LOCALE,
        KEY_SHORTCUT_RELABEL_PENDING,
    )

    @Volatile private var legacyDropped = false

    private fun prefs(ctx: Context): SharedPreferences {
        val app = ctx.applicationContext ?: ctx
        if (!legacyDropped) dropLegacyBootKeys(app)
        return app.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    @Synchronized
    private fun dropLegacyBootKeys(app: Context) {
        if (legacyDropped) return
        val boot = BootReceiver.prefs(app)
        if (LEGACY_BOOT_KEYS.any { boot.contains(it) }) {
            val e = boot.edit()
            for (k in LEGACY_BOOT_KEYS) e.remove(k)
            e.apply()
        }
        legacyDropped = true
    }

    // ─────────────── последний получатель окна Send ───────────────

    /// (тег, ID, имя) или `null`.
    fun clipTarget(ctx: Context): Triple<String, String, String>? {
        val p = prefs(ctx)
        val tag = p.getString(KEY_CLIP_TAG, null) ?: return null
        val peer = p.getString(KEY_CLIP_PEER, null) ?: return null
        return Triple(tag, peer, p.getString(KEY_CLIP_NAME, "") ?: "")
    }

    fun setClipTarget(ctx: Context, tag: String, peerId: String, name: String) {
        prefs(ctx).edit()
            .putString(KEY_CLIP_TAG, tag)
            .putString(KEY_CLIP_PEER, peerId)
            .putString(KEY_CLIP_NAME, name)
            .apply()
    }

    // ─────────────── §428 «туннель желателен» и sticky-рестарты ───────────────

    // §747 — версия ядра, запомненная на установленную сборку приложения
    // ([stamp] — время последнего обновления пакета): строку показывают и без
    // туннеля, а ядро в `:bg` грузится лениво.
    fun coreVersion(ctx: Context, stamp: Long): String? {
        val p = prefs(ctx)
        if (p.getLong("core_version_stamp", -1L) != stamp) return null
        return p.getString("core_version", null)?.takeIf { it.isNotEmpty() }
    }

    fun setCoreVersion(ctx: Context, stamp: Long, version: String) {
        prefs(ctx).edit()
            .putLong("core_version_stamp", stamp)
            .putString("core_version", version)
            .apply()
    }

    // §747 — метка §276 «последний Stopped пришёл из onRevoke» («Taken by
    // another VPN»). Состояние туннеля живёт в памяти `:bg`, а процесс после
    // остановки завершается или перезапускается; без записи новый процесс
    // отдавал бы revoked=false, и окно на resume показывало бы обычный
    // Disconnected. Снимается стартом туннеля.
    fun isTunnelRevoked(ctx: Context): Boolean = prefs(ctx).getBoolean("tunnel_revoked", false)

    fun setTunnelRevoked(ctx: Context, revoked: Boolean) {
        val p = prefs(ctx)
        if (p.getBoolean("tunnel_revoked", false) == revoked) return
        p.edit().putBoolean("tunnel_revoked", revoked).apply()
    }

    /// Туннель поднят или поднимается: метка гибели процесса посреди работы
    /// ([TunnelEvents.onProcessStart]).
    fun isTunnelOpen(ctx: Context): Boolean = prefs(ctx).getBoolean("tunnel_open", false)

    fun setTunnelOpen(ctx: Context, open: Boolean) {
        val p = prefs(ctx)
        if (p.getBoolean("tunnel_open", false) != open) p.edit().putBoolean("tunnel_open", open).apply()
    }

    /// §747 — см. `BootReceiver.flushPrefs`.
    fun flush(ctx: Context) {
        prefs(ctx).edit().commit()
    }

    // §747 — ручки quic-go (§341): применяются к ядру процесса `:bg` при его
    // загрузке, а не только вызовом окна (ядро грузится лениво и заново в
    // каждом новом процессе `:bg`).
    fun quicKnobDisabled(ctx: Context, knob: String): Boolean =
        prefs(ctx).getBoolean("quic_${knob}_disabled", false)

    fun setQuicKnobDisabled(ctx: Context, knob: String, disabled: Boolean) {
        prefs(ctx).edit().putBoolean("quic_${knob}_disabled", disabled).apply()
    }

    fun isVpnDesired(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_VPN_DESIRED, false)

    fun setVpnDesired(ctx: Context, desired: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_VPN_DESIRED, desired).apply()
    }

    fun stickyRestartCount(ctx: Context): Int = prefs(ctx).getInt(KEY_STICKY_RESTART_COUNT, 0)

    fun stickyRestartWindowStart(ctx: Context): Long =
        prefs(ctx).getLong(KEY_STICKY_RESTART_WINDOW_START, 0L)

    fun setStickyRestarts(ctx: Context, count: Int, windowStart: Long) {
        prefs(ctx).edit()
            .putInt(KEY_STICKY_RESTART_COUNT, count)
            .putLong(KEY_STICKY_RESTART_WINDOW_START, windowStart)
            .apply()
    }

    fun resetStickyRestarts(ctx: Context) {
        prefs(ctx).edit()
            .remove(KEY_STICKY_RESTART_COUNT)
            .remove(KEY_STICKY_RESTART_WINDOW_START)
            .apply()
    }

    // ─────────────── виджеты домашнего экрана ───────────────

    /// Направление, открытое в списке серверов виджета [id]; `null` — главное.
    fun widgetGroup(ctx: Context, id: Int): String? = prefs(ctx).getString("widget_group_$id", null)

    fun setWidgetGroup(ctx: Context, id: Int, group: String?) {
        prefs(ctx).edit().putString("widget_group_$id", group).apply()
    }

    /// Прежний тег Направления → нынешний. До перезапуска VPN ядро, а до сборки
    /// и конфиг знают Направление под прежним.
    fun renamedDirections(ctx: Context): Map<String, String> =
        decodePairs(prefs(ctx).getString("direction_renames", null))

    /// Теги сменились ([moves]: прежний → новый): виджеты остаются на своих
    /// Направлениях. [lastSelected] не трогаем: он повторяет `cache.db` ядра,
    /// а под новым тегом там пусто — выбор ждёт парой (`PendingGroupPicks`).
    fun renameDirections(ctx: Context, moves: Map<String, String>) {
        putPairs(ctx, "direction_renames", composeRenames(renamedDirections(ctx), moves))
        val p = prefs(ctx)
        val edit = p.edit()
        for ((key, tag) in p.all) {
            if (key.startsWith("widget_group_")) (tag as? String)?.let(moves::get)?.let { edit.putString(key, it) }
        }
        edit.apply()
    }

    fun composeRenames(known: Map<String, String>, moves: Map<String, String>): Map<String, String> =
        (known.mapValues { moves[it.value] ?: it.value } + moves).filter { it.key != it.value }

    /// Состояние, с которым виджеты нарисованы последний раз: новый процесс
    /// `:bg` перерисовывает их, только если оно уже неправда.
    fun widgetStatus(ctx: Context): String? = prefs(ctx).getString("widget_status", null)

    fun setWidgetStatus(ctx: Context, status: String?) {
        val p = prefs(ctx)
        if (p.getString("widget_status", null) != status) p.edit().putString("widget_status", status).apply()
    }

    /// Имена Направлений от окна, по порядку главного экрана: JSON `[[тег, имя], …]`.
    fun directionLabels(ctx: Context): Map<String, String> =
        decodePairs(prefs(ctx).getString("direction_labels", null))

    /// `true` — имена или порядок изменились.
    fun setDirectionLabels(ctx: Context, labels: Map<String, String>): Boolean =
        putPairs(ctx, "direction_labels", labels)

    /// Последний выбор групп, принятый ядром: без VPN его знает только
    /// `cache.db` ядра, а список серверов виджета рисуется и тогда.
    fun lastSelected(ctx: Context): Map<String, String> =
        decodePairs(prefs(ctx).getString("last_selected", null))

    fun setLastSelected(ctx: Context, picks: Map<String, String>): Boolean =
        putPairs(ctx, "last_selected", picks)

    private fun putPairs(ctx: Context, key: String, pairs: Map<String, String>): Boolean {
        val text = org.json.JSONArray(pairs.map { (k, v) -> org.json.JSONArray(listOf(k, v)) }).toString()
        val p = prefs(ctx)
        if (p.getString(key, null) == text) return false
        p.edit().putString(key, text).apply()
        return true
    }

    private fun decodePairs(text: String?): Map<String, String> = runCatching {
        val a = org.json.JSONArray(text ?: return emptyMap())
        (0 until a.length()).associate { a.getJSONArray(it).run { getString(0) to getString(1) } }
    }.getOrDefault(emptyMap())

    // ─────────────── §279 локаль и ярлыки ───────────────

    /// `null` = ещё не пушили.
    fun lastPushedLocale(ctx: Context): String? = prefs(ctx).getString(KEY_LAST_PUSHED_LOCALE, null)

    fun setLastPushedLocale(ctx: Context, value: String) {
        prefs(ctx).edit().putString(KEY_LAST_PUSHED_LOCALE, value).apply()
    }

    fun isShortcutRelabelPending(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_SHORTCUT_RELABEL_PENDING, false)

    fun setShortcutRelabelPending(ctx: Context, pending: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_SHORTCUT_RELABEL_PENDING, pending).apply()
    }

    /// Поколение интента, с которым ярлыки лаунчера переписаны последний раз
    /// (`QuickShortcuts.INTENT_REV`); 0 — версией без поколений.
    fun shortcutIntentRev(ctx: Context): Int =
        prefs(ctx).getInt(KEY_SHORTCUT_INTENT_REV, 0)

    fun setShortcutIntentRev(ctx: Context, rev: Int) {
        prefs(ctx).edit().putInt(KEY_SHORTCUT_INTENT_REV, rev).apply()
    }
}
