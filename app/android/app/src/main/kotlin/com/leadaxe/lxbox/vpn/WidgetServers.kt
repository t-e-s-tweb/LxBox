package com.leadaxe.lxbox.vpn

import android.content.Context
import org.json.JSONObject

/// Серверы для виджетов домашнего экрана: Направления, их узлы, выбранный
/// сервер и задержки. VPN включён — от ядра; выключен (и приложение убито) —
/// из сохранённого конфига, ждущих выборов и последнего выбора ядра.

internal enum class WidgetNodeKind { NODE, AUTO, DIRECT, BLOCK }

/// Узел строкой списка. [flag] — флаг из начала имени (`null` — нет),
/// [name] — имя без него.
internal data class WidgetNode(
    val tag: String,
    val kind: WidgetNodeKind,
    val name: String,
    val flag: String?,
    /// мс; -1 — ошибка; `null` — не мерили.
    val delay: Int?,
)

internal data class WidgetGroup(
    val tag: String,
    val title: String,
    val nodes: List<WidgetNode>,
    val selected: String?,
    /// Сервер, через который Направление идёт сейчас: при выбранном Auto —
    /// узел, который выбрала автогруппа.
    val now: WidgetNode?,
)

/// Группы сохранённого конфига: порядок, состав, типы. Разбирается один раз
/// на текст.
internal class WidgetConfig(config: String) {
    data class Selector(val tag: String, val members: List<String>, val default: String?)

    val sha: String = PendingGroupPicks.sha256Hex(config.toByteArray())
    val types = HashMap<String, String>()
    val selectors: List<Selector>
    val final: String?

    init {
        val root = runCatching { JSONObject(config) }.getOrElse { JSONObject() }
        final = root.optJSONObject("route")?.optString("final")?.takeIf { it.isNotEmpty() }
        val found = ArrayList<Selector>()
        for (section in listOf("outbounds", "endpoints")) {
            val items = root.optJSONArray(section) ?: continue
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                val tag = o.optString("tag")
                if (tag.isEmpty()) continue
                types[tag] = o.optString("type")
                if (o.optString("type") != "selector") continue
                val m = o.optJSONArray("outbounds") ?: continue
                val members = (0 until m.length()).mapNotNull { m.opt(it) as? String }.filter { it.isNotBlank() }
                if (members.isNotEmpty()) {
                    found += Selector(tag, members, o.optString("default").takeIf { it in members })
                }
            }
        }
        selectors = found
    }
}

internal class WidgetServers(
    val groups: List<WidgetGroup>,
    /// Главное Направление — куда идёт трафик без правил.
    private val primary: String? = null,
    val configSha: String? = null,
    /// Конфиг на диске — от прежних настроек: список соберёт окно.
    val outdated: Boolean = false,
    /// Список от работающего ядра.
    val live: Boolean = false,
    /// Переименованные Направления: прежний тег → нынешний.
    private val renamed: Map<String, String> = emptyMap(),
) {
    val main: WidgetGroup? get() = groups.find { it.tag == primary } ?: groups.firstOrNull()

    /// [tag] — нынешний тег; в списке Направление может быть ещё под прежним.
    fun group(tag: String?): WidgetGroup? =
        groups.find { it.tag == tag } ?: groups.find { tag != null && renamed[it.tag] == tag } ?: main

    /// Следующее Направление после показанного по [tag]; ответ — нынешний тег.
    fun next(tag: String?): String? {
        val i = groups.indexOf(group(tag) ?: return null)
        val next = groups[(i + 1) % groups.size].tag
        return renamed[next]?.takeIf { now -> groups.none { it.tag == now } } ?: next
    }

    fun contains(group: String, member: String): Boolean =
        groups.any { g -> g.tag == group && g.nodes.any { it.tag == member } }

    companion object {
        /// Без VPN: [pending] — ждущие выборы, [last] — последний выбор ядра
        /// (`cache.db` помнит его по имени группы и ставит выше `default`).
        fun saved(
            config: WidgetConfig,
            pending: PendingGroupPicks.Picks?,
            last: Map<String, String>,
            labels: Map<String, String>,
            renamed: Map<String, String> = emptyMap(),
        ): WidgetServers {
            val picks = pending?.takeIf { it.configSha == config.sha }?.picks.orEmpty()
            return build(config, labels, config.selectors.map { s ->
                val pick = picks[s.tag]
                val selected = pick?.takeIf { it in s.members }
                    // Пустая пара: выбор сменён, член даст `default`.
                    ?: last[s.tag]?.takeIf { pick != "" && it in s.members }
                    ?: s.default ?: s.members.first()
                Live(s.tag, s.members, selected)
            }, emptyMap(), renamed) { _, _ -> null }
        }

        /// Ядро работает: [groups] — его группы, [fullGroup] — группа целиком
        /// (в списке ядро даёт не больше 10 узлов), [delays] — замеры окна
        /// «Направление → узел → мс».
        fun fromCore(
            config: WidgetConfig,
            groups: List<Map<String, Any>>,
            labels: Map<String, String>,
            delays: Map<String, Map<String, Int>>,
            renamed: Map<String, String> = emptyMap(),
            fullGroup: (String) -> Map<String, Any>?,
        ): WidgetServers {
            val core = HashMap<String, Int>()
            val selected = groups.associate { it["tag"].toString() to (it["selected"] as? String).orEmpty() }
            val live = groups.filter { it["selectable"] == true }.mapNotNull { summary ->
                val tag = summary["tag"] as? String ?: return@mapNotNull null
                val total = (summary["itemsTotal"] as? Number)?.toInt() ?: 0
                val short = summary["items"] as? List<*> ?: return@mapNotNull null
                val items = if (short.size < total) fullGroup(tag)?.get("items") as? List<*> ?: short else short
                val members = items.mapNotNull { item ->
                    val m = item as? Map<*, *> ?: return@mapNotNull null
                    val node = m["tag"] as? String ?: return@mapNotNull null
                    val at = (m["urlTestTime"] as? Number)?.toLong() ?: 0L
                    val ms = (m["urlTestDelay"] as? Number)?.toInt() ?: 0
                    if (at > 0L || ms > 0) core[node] = if (ms > 0) ms else -1
                    node
                }
                if (members.isEmpty()) null else Live(tag, members, summary["selected"] as? String)
            }
            return build(config, labels, live, selected, renamed, fromCore = true) { group, node ->
                // Как в окне: свой замер, потом другого Направления, потом ядра.
                delays[group]?.get(node)
                    ?: delays.values.firstNotNullOfOrNull { it[node] }
                    ?: core[node]
            }
        }

        private class Live(val tag: String, val members: List<String>, val selected: String?)

        private fun build(
            config: WidgetConfig,
            names: Map<String, String>,
            live: List<Live>,
            autoNow: Map<String, String>,
            renamed: Map<String, String>,
            fromCore: Boolean = false,
            delay: (group: String, node: String) -> Int?,
        ): WidgetServers {
            val labels = withFormer(names, renamed)
            val groups = directions(live, labels).map { g ->
                fun node(tag: String): WidgetNode {
                    val kind = when {
                        tag == g.tag + AutoSwitch.AUTO_SUFFIX -> WidgetNodeKind.AUTO
                        config.types[tag] == "direct" -> WidgetNodeKind.DIRECT
                        config.types[tag] == "block" -> WidgetNodeKind.BLOCK
                        else -> WidgetNodeKind.NODE
                    }
                    val (flag, name) = splitFlag(labels[tag] ?: tag)
                    return WidgetNode(tag, kind, name, flag, delay(g.tag, tag))
                }
                val nodes = g.members.map(::node).sortedByDescending { it.kind == WidgetNodeKind.AUTO }
                val selected = nodes.find { it.tag == g.selected }
                val through = selected?.takeIf { it.kind == WidgetNodeKind.AUTO }
                    ?.let { autoNow[it.tag] }?.takeIf { it.isNotEmpty() }
                WidgetGroup(g.tag, title(g.tag, labels), nodes, selected?.tag, through?.let(::node) ?: selected)
            }
            return WidgetServers(groups, config.final, config.sha, live = fromCore, renamed = renamed)
        }

        /// Прежний тег — под именем и на месте своего Направления: конфиг или
        /// ядро ещё знают его так. Имени не было, им служил тег — тег и виден.
        fun withFormer(labels: Map<String, String>, renamed: Map<String, String>): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for ((tag, label) in labels) {
                out[tag] = label
                for ((from, now) in renamed) {
                    if (now == tag && from !in labels) out[from] = if (label == tag) from else label
                }
            }
            return out
        }

        /// Направления по порядку главного экрана. Ручные группы виджет не
        /// показывает: их выбор живёт в настройках окна. Имён ещё нет (после
        /// обновления приложение не открывали) — селекторы с двойником Auto.
        private fun directions(all: List<Live>, labels: Map<String, String>): List<Live> {
            val named = labels.keys.mapNotNull { tag -> all.find { it.tag == tag } }
            if (named.isNotEmpty()) return named
            return all.filter { it.tag + AutoSwitch.AUTO_SUFFIX in it.members }.ifEmpty { all }
        }

        private fun title(tag: String, labels: Map<String, String>): String =
            labels[tag]?.takeIf { it.isNotBlank() } ?: when (val n = tag.removePrefix("vpn-").toIntOrNull()) {
                in 1..10 -> "VPN ${'\u2460' + (n!! - 1)}"
                else -> tag
            }

        /// Флаг (пара региональных букв) в начале имени — отдельно от имени.
        /// Имя из одного флага остаётся как есть.
        fun splitFlag(raw: String): Pair<String?, String> {
            val s = raw.trimStart()
            fun regional(at: Int) = at < s.length && s.codePointAt(at) in 0x1F1E6..0x1F1FF
            if (!regional(0) || !regional(2)) return null to raw
            val name = s.substring(4).trimStart { it.isWhitespace() || it in "|-–—·:_" }
            return s.substring(0, 4) to name.ifEmpty { raw }
        }

        @Volatile
        private var parsed: Pair<String, WidgetConfig>? = null

        private fun config(): WidgetConfig {
            val text = ConfigManager.load()
            parsed?.let { if (it.first === text) return it.second }
            return WidgetConfig(text).also { parsed = text to it }
        }

        /// Список на сейчас. Блокирует: файлы и вызов ядра — вне main.
        fun load(ctx: Context, status: VpnStatus, delays: Map<String, Map<String, Int>>): WidgetServers {
            val config = config()
            val labels = NativeCache.directionLabels(ctx)
            val renamed = NativeCache.renamedDirections(ctx)
            val client = if (status == VpnStatus.Started) CoreSession.client else null
            val core = client?.groups()
            if (core != null) return fromCore(config, core, labels, delays, renamed) { client.group(it) }
            if (PendingGroupPicks.configPredatesSettings(ctx.filesDir)) {
                return WidgetServers(emptyList(), outdated = true)
            }
            return saved(config, PendingGroupPicks.parse(PendingGroupPicks.read(ctx.filesDir)), NativeCache.lastSelected(ctx), labels, renamed)
        }
    }
}
