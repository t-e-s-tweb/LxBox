package com.leadaxe.lxbox.vpn

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/// Откуда пришла команда старта VPN — для [StartJournal].
object StartSource {
    const val WINDOW = "window"
    /// Debug API, чат, снимок состояния: старт без экрана, но процессом окна.
    const val WINDOW_API = "window_api"
    const val TILE = "tile"
    const val WIDGET = "widget"
    const val NOTIFICATION = "notification"
    const val AUTOMATION = "automation"
    const val ASSISTANT = "assistant"
    const val BOOT = "boot"
    const val WATCHDOG = "watchdog"
    const val ALWAYS_ON = "always_on"
    /// Система подняла службу после гибели процесса (`START_STICKY`).
    const val SYSTEM_RESTART = "system_restart"
}

/// Последние [SIZE] стартов VPN: откуда команда, чем кончилась, почему отказ,
/// сколько заняло. Журнал приложения без окна строк службы не получает, а
/// процесс VPN после неудачного старта завершается — этот файл остаётся.
///
/// `files/start_journal.json`, старые впереди. Пишет только процесс VPN:
/// запись появляется, когда команда принята, итог дописывается в неё. Старт,
/// чей процесс погиб, закрывает следующий процесс (`died`).
///
/// Отчёт с этим файлом люди пересылают, поэтому текста ядра здесь нет (в нём
/// бывают имена серверов и адреса): только слова из этого файла и тип узла.
object StartJournal {
    private const val TAG = "StartJournal"
    private const val FILE = "start_journal.json"
    const val SIZE = 20

    const val STARTING = "starting"
    const val STARTED = "started"
    const val REFUSED = "refused"
    /// Остановлен до того, как поднялся.
    const val CANCELLED = "cancelled"
    /// VPN уже работал, запускался или останавливался.
    const val IGNORED = "ignored"
    const val DIED = "died"

    // Причины отказа — коды для отчёта, не текст интерфейса.
    const val CORE_INIT_FAILED = "core_init_failed"
    const val NO_CONFIG = "no_config"
    const val CONFIG_OF_OTHER_VERSION = "config_of_other_version"
    const val CONFIG_OF_REPLACED_SETTINGS = "config_of_replaced_settings"
    const val NO_LOCATION_PERMISSION = "no_location_permission"
    const val OTHER = "error"
    private const val NO_VPN_PERMISSION = "no_vpn_permission"

    /// Команда принята. Возвращает номер записи для [finish].
    fun begin(ctx: Context, source: String): Int = begin(
        ctx.filesDir, source, Process.myPid(), System.currentTimeMillis(), SystemClock.elapsedRealtime(),
    )

    fun finish(ctx: Context, id: Int, result: String, reason: String? = null, detail: String? = null) =
        finish(ctx.filesDir, id, Process.myPid(), SystemClock.elapsedRealtime(), result, reason, detail)

    /// Новый процесс VPN: старты прежнего, оставшиеся без итога, закрыть.
    fun onProcessStart(ctx: Context) = change(ctx.filesDir) { closeDead(it, Process.myPid()) }

    /// Для отчёта и Debug API: читает и процесс окна.
    fun read(ctx: Context): List<Map<String, Any?>> = load(ctx.filesDir).map { o ->
        o.keys().asSequence().filter { it != ELAPSED }.associateWith { o.get(it) }
    }

    private const val ELAPSED = "elapsed"
    private var seq = 0

    @Synchronized
    internal fun begin(dir: File, source: String, pid: Int, atMs: Long, elapsedMs: Long): Int {
        val id = ++seq
        change(dir) { list ->
            closeDead(list, pid) + JSONObject()
                .put("timestamp", atMs)
                .put("source", source)
                .put("result", STARTING)
                .put("pid", pid)
                .put("id", id)
                .put(ELAPSED, elapsedMs)
        }
        return id
    }

    /// Итог пишется один раз: поздний (остановка после отказа) не меняет его.
    internal fun finish(
        dir: File, id: Int, pid: Int, elapsedMs: Long, result: String, reason: String?, detail: String?,
    ) = change(dir) { list ->
        list.firstOrNull { it.optInt("pid") == pid && it.optInt("id") == id && open(it) }?.let {
            it.put("result", result).put("duration_ms", elapsedMs - it.optLong(ELAPSED))
            if (reason != null) it.put("reason", reason)
            if (!detail.isNullOrEmpty()) it.put("detail", detail)
        }
        list
    }

    private fun open(o: JSONObject) = o.optString("result") == STARTING

    private fun closeDead(list: List<JSONObject>, pid: Int): List<JSONObject> {
        list.forEach { if (open(it) && it.optInt("pid") != pid) it.put("result", DIED) }
        return list
    }

    internal fun load(dir: File): List<JSONObject> = runCatching {
        val arr = JSONArray(File(dir, FILE).readText())
        (0 until arr.length()).map { arr.getJSONObject(it) }
    }.getOrDefault(emptyList())

    @Synchronized
    private fun change(dir: File, body: (List<JSONObject>) -> List<JSONObject>) {
        runCatching {
            val before = load(dir)
            val was = JSONArray(before).toString()
            val now = JSONArray(body(before).takeLast(SIZE)).toString()
            if (now == was) return
            val f = File(dir, FILE)
            val tmp = File(dir, "$FILE.tmp")
            tmp.writeText(now)
            if (!tmp.renameTo(f)) f.writeText(now)
        }.onFailure { Log.w(TAG, "start journal not written: ${it.message}") }
    }

    /// Система не дала поднять службу: код причины и текст `VPN_ERROR`. Без
    /// разрешения на VPN ([noPermission]) Android не пускает службу из фона
    /// именно поэтому; текст — как у отказа при создании туннеля.
    fun serviceRefusal(noPermission: Boolean): Pair<String, String> =
        if (noPermission) {
            NO_VPN_PERMISSION to "android: missing vpn permission"
        } else {
            "background_start_not_allowed" to "Android did not allow the VPN service to start"
        }

    /// Отказ ядра словами этого файла: причина и подробность. Сам текст ядра не
    /// пишется; из него берётся вид узла (`outbound vless`) — без имени.
    fun coreReason(core: String): Pair<String, String> {
        if (core.contains("missing vpn permission") || core.contains("not prepared or is revoked")) {
            return NO_VPN_PERMISSION to ""
        }
        val part = PART.find(core)?.let { m ->
            listOf(m.groupValues[1], m.groupValues[2]).filter { it.isNotEmpty() }.joinToString(" ")
        }
        val why = KNOWN.firstOrNull { (text, _) -> core.contains(text, ignoreCase = true) }?.second
        return "core_refused" to listOfNotNull(part, why).joinToString(": ")
    }

    private val PART = Regex("""\b(outbound|endpoint|inbound|service|dns-transport)\[\d+\](?: ([a-z0-9-]{1,24})\[)?""")

    private val KNOWN = listOf(
        "address already in use" to "address already in use",
        "initialize cache-file" to "cache file",
        "decode config" to "config not readable",
        "deadline exceeded" to "timeout",
        "timeout" to "timeout",
        "no such host" to "name not found",
        "network is unreachable" to "network unreachable",
        "no available network interface" to "no network",
        "permission denied" to "permission denied",
        "VPN is stopping" to "stopped",
    )
}
