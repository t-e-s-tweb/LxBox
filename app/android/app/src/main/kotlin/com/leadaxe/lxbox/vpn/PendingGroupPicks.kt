package com.leadaxe.lxbox.vpn

import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/// Выбор сервера группы, которого ядро не видит (экран ручной группы без
/// VPN; «Selected server» редактора группы и сервер по умолчанию Направления
/// — с VPN или без), — ядру после его старта или перезагрузки.
///
/// Ядро на старте берёт выбранного члена селектора из `cache.db` раньше
/// `default` конфига, а `cache.db` пишет только выбор при запущенном ядре.
/// Окно записывает такие выборы в `files/pending_group_picks.json` парами
/// «тег группы в конфиге → тег члена в конфиге» вместе с SHA-256 конфига на
/// диске, к которому пары относятся. Служба после старта и перезагрузки ядра
/// отдаёт их ядру тем же `selectOutbound`, что и выбор при запущенном VPN
/// ([applyIn]); окно зовёт тот же [applyIn] запасным путём.
///
/// Файл читают и пишут оба процесса: каждое чтение и изменение — под
/// блокировкой `pending_group_picks.lock` (fcntl, её же берёт окно), запись
/// во временный файл и переименование. Ядро зовётся без неё (у вызова нет
/// срока, зависшее ядро держало бы запись конфига окном): пары читаются под
/// блокировкой, после вызовов под ней же перечитываются, и снимаются только
/// те, чьё значение с момента чтения не изменилось. Оба применяющих (служба
/// и запасной путь окна) исполняются здесь, в `:bg`: от двойного применения
/// хватает монитора [applying].
///
/// Ключ [REPLACED_KEY] — отметка окна «настройки заменены целиком» (смена
/// слота, восстановление бэкапа): пары засеет ближайшая сборка. Служба по
/// ней ничего не делает, но и не теряет её: файл с отметкой не удаляется,
/// когда пар не осталось.
internal object PendingGroupPicks {
    const val FILE = "pending_group_picks.json"
    const val LOCK_FILE = "pending_group_picks.lock"
    const val FORMAT = 1
    private const val CONFIG_FILE = "singbox_config.json"
    const val REPLACED_KEY = "settings_replaced"

    /// Группы, чей выбор сделан на виджете ([queue]).
    const val WIDGET_KEY = "widget_groups"

    /// Переименованные Направления, пишет окно: тег в ядре → тег в настройках
    /// и выбор под новыми тегами для ближайшей сборки (группа → член).
    const val RENAMED_KEY = "renamed"
    const val CARRIED_KEY = "carried"

    /// Отпечаток конфига, лежавшего на диске при переименовании.
    const val RENAMED_CONFIG_KEY = "renamed_config"

    /// Ядро ещё не отвечает на список групп — повторить позже.
    const val NOT_READY = -1

    enum class Action { KEEP, DROP, SELECT }

    /// Группа ядра: [members] — полный состав (`null` — неизвестен).
    data class CoreGroup(val selectable: Boolean, val selected: String, val members: List<String>?)

    /// Решение по паре «группа → [member]»:
    /// - член ещё не известен (пустой: станет известен при сохранении
    ///   конфига) — пара ждёт;
    /// - группу прочитать не удалось ([group] `null` при [listed]) — ждёт;
    /// - ядро уже на члене — снимается без вызова;
    /// - группы нет у ядра ([listed] ложно), не селектор или члена в группе
    ///   нет — снимается без вызова, но только в проходе сразу после старта
    ///   или перезагрузки ядра ([fresh]): тогда ядро крутит конфиг с диска,
    ///   к которому относятся пары. Запасной проход окна может застать ядро
    ///   на прежнем конфиге (сборка сохранена без перезапуска) — пара ждёт;
    /// - иначе — выбрать.
    fun decide(member: String, listed: Boolean, group: CoreGroup?, fresh: Boolean): Action {
        val gone = if (fresh) Action.DROP else Action.KEEP
        return when {
            member.isEmpty() -> Action.KEEP
            !listed -> gone
            group == null -> Action.KEEP
            group.selected == member -> Action.DROP
            !group.selectable -> gone
            group.members != null && member !in group.members -> gone
            else -> Action.SELECT
        }
    }

    data class Picks(val configSha: String, val picks: LinkedHashMap<String, String>)

    /// Содержимое файла; `null` — не тот формат или не JSON.
    fun parse(text: String): Picks? = runCatching {
        val j = JSONObject(text)
        if (j.optInt("format", 0) != FORMAT) return@runCatching null
        val out = LinkedHashMap<String, String>()
        val p = j.optJSONObject("picks") ?: JSONObject()
        for (k in p.keys()) out[k] = p.optString(k, "")
        Picks(j.optString("config_sha256", ""), out)
    }.getOrNull()

    /// Текст файла для [p]; остальные поля исходного [base] (их пишет окно)
    /// сохраняются.
    fun encode(base: String, p: Picks): String {
        val j = runCatching { JSONObject(base) }.getOrElse { JSONObject() }
        j.put("format", FORMAT)
        j.put("config_sha256", p.configSha)
        val picks = JSONObject()
        for ((k, v) in p.picks) picks.put(k, v)
        j.put("picks", picks)
        return j.toString()
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /// Доступ к ядру для [applyIn].
    interface Core {
        /// Теги групп ядра; `null` — ядро ещё не отвечает.
        fun groupTags(): Set<String>?
        /// Группа целиком; `null` — прочитать не удалось.
        fun group(tag: String): CoreGroup?
        /// `true` — ядро приняло выбор.
        fun select(group: String, member: String): Boolean
    }

    /// Файл в этом процессе — по одному (fcntl между потоками одного
    /// процесса не исключает, а повторный `lock` в одной JVM бросает).
    private val inProcess = Any()

    /// Применение — по одному: служба и запасной путь окна (оба в `:bg`).
    private val applying = Any()

    private fun <T> locked(dir: File, block: () -> T): T = synchronized(inProcess) {
        RandomAccessFile(File(dir, LOCK_FILE), "rw").use { raf ->
            raf.channel.lock().use { block() }
        }
    }

    /// В тексте файла [base] стоит отметка окна [REPLACED_KEY] (отпечаток
    /// конфига строкой или `true`).
    private fun replacedIn(base: String): Boolean = runCatching {
        val v = JSONObject(base).opt(REPLACED_KEY)
        v != null && v != JSONObject.NULL && v != false
    }.getOrDefault(false)

    private fun write(dir: File, base: String, p: Picks): Boolean {
        val f = File(dir, FILE)
        if (p.picks.isEmpty() && !replacedIn(base)) {
            return f.delete()
        }
        val tmp = File(dir, "$FILE.bg.tmp")
        try {
            tmp.writeText(encode(base, p))
            return tmp.renameTo(f)
        } finally {
            tmp.delete()
        }
    }

    /// Файл пар как есть; `""` — файла нет.
    fun read(dir: File): String = locked(dir) {
        File(dir, FILE).let { if (it.exists()) it.readText() else "" }
    }

    /// Выбор с виджета при выключенном VPN: служба отдаст его ядру после
    /// старта. [configSha] — конфиг, из которого нарисован список: нажатие,
    /// пережившее смену конфига или рабочего пространства, не принимается.
    /// Группа отмечается в [WIDGET_KEY]: выбора нет в настройках, и окно при
    /// следующей сборке оставит его, а не заменит на `default`.
    fun queue(dir: File, configSha: String, group: String, member: String): Boolean = locked(dir) {
        val cfg = File(dir, CONFIG_FILE)
        if (!cfg.exists() || sha256Hex(cfg.readBytes()) != configSha) return@locked false
        // Настройки уже другие, конфиг ещё прежний: выбор относился бы не к ним.
        if (predates(dir)) return@locked false
        val file = File(dir, FILE)
        val base = if (file.exists()) file.readText() else ""
        val old = if (base.isEmpty()) Picks(configSha, linkedMapOf()) else parse(base) ?: return@locked false
        // Как в окне: пары под другой конфиг ждут сборки без члена.
        if (old.configSha != configSha) old.picks.replaceAll { _, _ -> "" }
        old.picks[group] = member
        val marked = (if (base.isEmpty()) JSONObject() else JSONObject(base)).apply {
            // Пара — для конфига на диске, перенос — для сборки под новые теги.
            // Конфиг уже под новые теги — переносить нечего.
            if (!rebuilt(this, configSha)) carry(this, old.picks, group, member, rebuilt = false)
            else optJSONObject(CARRIED_KEY)?.remove(group)
            val groups = optJSONArray(WIDGET_KEY)
            val tags = (0 until (groups?.length() ?: 0)).mapTo(linkedSetOf()) { groups!!.optString(it) }
            put(WIDGET_KEY, org.json.JSONArray(tags + group))
        }
        write(dir, marked.toString(), Picks(configSha, old.picks))
    }

    /// Ядро или конфиг ещё под прежними тегами Направлений: выбор [member] в
    /// [group] записывается и под новыми, иначе старт вернул бы перенесённый
    /// раньше или запись `cache.db`. [rebuilt] — конфиг на диске уже под новые
    /// теги: пара сразу с членом. `true` — записан.
    private fun carry(
        file: JSONObject,
        picks: MutableMap<String, String>,
        group: String,
        member: String,
        rebuilt: Boolean,
    ): Boolean {
        val renamed = file.optJSONObject(RENAMED_KEY)
        fun now(tag: String) = renamed?.optString(tag)?.takeIf { it.isNotEmpty() } ?: tag
        val g = now(group)
        val m = now(member)
        val carried = file.optJSONObject(CARRIED_KEY)
        if (g == group && m == member) {
            carried?.remove(group)
            return false
        }
        file.put(CARRIED_KEY, (carried ?: JSONObject()).put(g, m))
        if (rebuilt) picks[g] = m else if (g !in picks) picks[g] = ""
        return true
    }

    /// Конфиг с отпечатком [sha] собран после переименования.
    private fun rebuilt(file: JSONObject, sha: String): Boolean =
        file.optString(RENAMED_CONFIG_KEY) != sha

    /// Ядро запустилось на конфиге, собранном под новые теги: перенос
    /// закончен, прежние теги уже ничьи или чужие.
    private fun finishRename(dir: File, text: String, p: Picks): Boolean {
        val j = JSONObject(text)
        if (!j.has(RENAMED_KEY) && !j.has(CARRIED_KEY)) return false
        val cfg = File(dir, CONFIG_FILE)
        if (!cfg.exists() || sha256Hex(cfg.readBytes()) != p.configSha || !rebuilt(j, p.configSha)) return false
        for (key in listOf(RENAMED_KEY, CARRIED_KEY, RENAMED_CONFIG_KEY)) j.remove(key)
        return write(dir, j.toString(), p)
    }

    /// Под блокировкой: снять из файла пары [done] (группа → значение на
    /// момент чтения), если с тех пор не изменились ни значение, ни
    /// отпечаток конфига [configSha] (окно пересчитало пары под новую
    /// сборку — они относятся уже к ней).
    private fun removeUnchanged(dir: File, configSha: String, done: Map<String, String>) {
        if (done.isEmpty()) return
        val f = File(dir, FILE)
        locked(dir) {
            if (!f.exists()) return@locked
            val text = f.readText()
            val now = parse(text) ?: return@locked
            if (now.configSha != configSha) return@locked
            val left = LinkedHashMap(now.picks)
            for ((g, m) in done) if (left[g] == m) left.remove(g)
            if (left != now.picks) write(dir, text, Picks(now.configSha, left))
        }
    }

    /// Отдать ядру пары файла в каталоге [dir]. [fresh] — проход сразу после
    /// старта или перезагрузки ядра (служба); `false` — запасной проход
    /// окна (см. [decide]). Пары, записанные для другого конфига (отпечаток
    /// не совпал с `singbox_config.json`), не трогаются. Возвращает число
    /// выборов, принятых ядром, или [NOT_READY].
    fun applyIn(dir: File, core: Core, fresh: Boolean, log: (String) -> Unit = {}): Int {
        synchronized(applying) {
            return applyLocked(dir, core, fresh, log)
        }
    }

    private fun applyLocked(dir: File, core: Core, fresh: Boolean, log: (String) -> Unit): Int {
        val f = File(dir, FILE)
        if (!f.exists()) return 0
        val read = locked<Picks?>(dir) {
            if (!f.exists()) return@locked null
            val text = f.readText()
            val p = parse(text)
            if (p == null) f.delete() else if (fresh) finishRename(dir, text, p)
            p
        } ?: return 0
        if (read.picks.values.all { it.isEmpty() }) return 0
        val cfg = File(dir, CONFIG_FILE)
        if (!cfg.exists() || sha256Hex(cfg.readBytes()) != read.configSha) return 0
        val tags = core.groupTags() ?: return NOT_READY
        val done = LinkedHashMap<String, String>()
        var applied = 0
        for ((g, m) in read.picks) {
            val listed = g in tags
            val group = if (m.isNotEmpty() && listed) core.group(g) else null
            when (decide(m, listed, group, fresh)) {
                Action.KEEP -> Unit
                Action.DROP -> {
                    done[g] = m
                    // Ядро уже на члене — переключать нечего; строка отличает
                    // это от переключения.
                    if (group?.selected == m) log("pending group pick already in effect: $g → $m")
                }
                Action.SELECT -> if (core.select(g, m)) {
                    done[g] = m
                    applied++
                    log("pending group pick applied: $g → $m")
                } else {
                    log("pending group pick not applied yet: $g → $m")
                }
            }
        }
        removeUnchanged(dir, read.configSha, done)
        return applied
    }

    /// Конфиг на диске собран из прежних настроек: стоит отметка окна
    /// [REPLACED_KEY] (настройки заменены целиком), а конфиг с тех пор не
    /// переписан — отметка `true` или пустая строка (отпечаток неизвестен),
    /// либо её отпечаток равен SHA-256 файла конфига. То же решение, что
    /// `PendingGroupPicks.configPredatesSettings` окна. Нет файла пар —
    /// одна проверка его наличия, хеш считается только при отметке.
    fun configPredatesSettings(dir: File): Boolean {
        val f = File(dir, FILE)
        if (!f.exists()) return false
        return runCatching { locked(dir) { predates(dir) } }.getOrDefault(false)
    }

    /// Под блокировкой.
    private fun predates(dir: File): Boolean {
        val f = File(dir, FILE)
        return runCatching {
            if (!f.exists()) return@runCatching false
            val j = JSONObject(f.readText())
            if (j.optInt("format", 0) != FORMAT) return@runCatching false
            val mark = j.opt(REPLACED_KEY)
            if (mark == null || mark == JSONObject.NULL || mark == false) return@runCatching false
            val sha = mark as? String ?: return@runCatching true
            if (sha.isEmpty()) return@runCatching true
            val cfg = File(dir, CONFIG_FILE)
            sha == (if (cfg.exists()) sha256Hex(cfg.readBytes()) else "")
        }.getOrDefault(false)
    }

    /// В группе [group] при запущенном ядре выбран [member] (ассистент, виджет):
    /// пара группы снимается, а у переименованной — переносится ([carry]).
    /// Сбой молча: пара применится на следующем старте.
    fun forget(dir: File, group: String, member: String) {
        val f = File(dir, FILE)
        if (!f.exists()) return
        runCatching {
            locked(dir) {
                if (!f.exists()) return@locked
                val text = f.readText()
                val p = parse(text) ?: return@locked
                val j = JSONObject(text)
                val left = LinkedHashMap(p.picks)
                val rebuilt = j.has(RENAMED_KEY) && rebuilt(j, p.configSha)
                // Под прежними тегами пары — только у конфига прежней сборки.
                if (!rebuilt) left.remove(group)
                if (!carry(j, left, group, member, rebuilt)) {
                    left.remove(group)
                    if (!p.picks.containsKey(group)) return@locked
                }
                write(dir, j.toString(), Picks(p.configSha, left))
            }
        }
    }

    /// [Core] поверх сервисного клиента ядра.
    fun coreOf(cc: ServiceCommandClient): Core = object : Core {
        override fun groupTags(): Set<String>? =
            cc.groups()?.mapNotNullTo(HashSet<String>()) { it["tag"] as? String }

        override fun group(tag: String): CoreGroup? {
            val g = cc.group(tag) ?: return null
            @Suppress("UNCHECKED_CAST")
            val items = (g["items"] as? List<Map<String, Any>>)?.mapNotNull { it["tag"] as? String }
            val total = (g["itemsTotal"] as? Number)?.toInt() ?: items?.size ?: 0
            return CoreGroup(
                selectable = g["selectable"] as? Boolean ?: false,
                selected = g["selected"] as? String ?: "",
                members = items?.takeIf { it.size >= total },
            )
        }

        override fun select(group: String, member: String): Boolean =
            cc.selectOutbound(group, member) == null
    }
}
