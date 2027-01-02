package com.leadaxe.lxbox.vpn

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.leadaxe.lxbox.R
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/// Круглая кнопка. Она же принимает нажатия всех трёх виджетов.
open class VpnWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        VpnWidgets.refresh(context, done = goAsync()::finish)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context, manager: AppWidgetManager, id: Int, options: Bundle,
    ) = Unit // размеры — дело разметки

    override fun onDeleted(context: Context, ids: IntArray) {
        for (id in ids) NativeCache.setWidgetGroup(context, id, null)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == VpnWidgets.PICK && intent.getBooleanExtra(VpnWidgets.EXTRA_OPEN, false)) {
            // Строка «остальные — в L×Box». Своего действия у строки списка
            // быть не может, а открыть окно отсюда система разрешает: нажатие
            // прислал рабочий стол, он на экране.
            context.startActivity(WidgetViews.openAppIntent(context))
            return
        }
        if (intent.action?.startsWith(VpnWidgets.ACTION) == true) {
            VpnWidgets.refresh(context, intent, goAsync()::finish)
        } else {
            super.onReceive(context, intent)
        }
    }
}

/// Полоса: кнопка, состояние и текущий сервер.
class BarWidgetProvider : VpnWidgetProvider()

/// Список серверов.
class ServerWidgetProvider : VpnWidgetProvider()

/// Виджеты домашнего экрана. Живут в процессе туннеля и рисуются по событиям:
/// смена состояния, выбор сервера, проверка группы, новый конфиг, нажатие.
/// Таймеров нет; время подключения считает сам рабочий стол (`Chronometer`),
/// светлый и тёмный вид — ресурсы, их выбирает тема телефона.
internal object VpnWidgets {
    private const val TAG = "VpnWidgets"
    const val ACTION = "com.leadaxe.lxbox.widget."
    const val STOP = ACTION + "stop"
    const val NEXT_GROUP = ACTION + "group"
    const val PICK = ACTION + "pick"

    /// Нажатие в списке — не выбор сервера, а открыть приложение.
    const val EXTRA_OPEN = "open"

    /// Ядро сразу после старта на список групп ещё не отвечает.
    private const val CORE_RETRY_MS = 1_500L
    private const val CORE_RETRIES = 4

    private val main = Handler(Looper.getMainLooper())

    /// Нажатия и перерисовки — по одному, файлы и вызовы ядра — вне main.
    private val worker = Executors.newSingleThreadExecutor()

    /// Перерисовка уже ждёт в очереди: события, пришедшие подряд, — одна.
    private val queued = AtomicBoolean(false)

    @Volatile
    private var delays: Map<String, Map<String, Int>> = emptyMap()

    private var coreRetries = 0

    /// Выбор записан в очередь до старта. Служба отдаёт её ядру один раз
    /// сразу после старта; выбор, сделанный во время подключения, мог
    /// опоздать — тогда его отдаёт первая перерисовка от ядра.
    private var queuedPick = false

    /// Последний нарисованный список — его же отдаёт [WidgetListService].
    @Volatile
    private var latest: WidgetServers? = null

    private data class Shown(val group: WidgetGroup?, val sha: String?)

    /// Что показано в списке виджета: строки перечитываются, только если
    /// изменились.
    private val shown = HashMap<Int, Shown>()

    /// Состояние для показа: отправленный старт — уже подключение.
    fun status(): VpnStatus =
        if (BoxVpnService.startOnItsWay) VpnStatus.Starting else TunnelState.status

    fun onProcessStart(ctx: Context) {
        val last = NativeCache.widgetStatus(ctx) ?: return
        if (last != VpnStatus.Stopped.name) refresh(ctx)
    }

    /// Замеры окна: Направление → узел → мс.
    fun setDelays(ctx: Context, raw: Map<*, *>) {
        delays = raw.entries.associate { (group, nodes) ->
            group.toString() to (nodes as? Map<*, *>).orEmpty().entries.mapNotNull { (k, v) ->
                (v as? Number)?.let { k.toString() to it.toInt() }
            }.toMap()
        }
        if (ids(ctx, ServerWidgetProvider::class.java).isNotEmpty()) refresh(ctx)
    }

    fun refresh(context: Context, tap: Intent? = null, done: (() -> Unit)? = null) {
        val app = context.applicationContext
        val plain = tap == null && done == null
        if (plain && !queued.compareAndSet(false, true)) return
        BgLifecycle.hold()
        worker.execute {
            if (plain) queued.set(false)
            try {
                update(app, tap)
            } catch (e: Exception) {
                Log.w(TAG, "widget update failed", e)
                if (tap != null) showError(app)
            } finally {
                done?.invoke()
                BgLifecycle.release(app)
            }
        }
    }

    fun refreshLater(ctx: Context, delayMs: Long) {
        val app = ctx.applicationContext
        main.postDelayed({ refresh(app) }, delayMs)
    }

    /// Серверы для строк списка: то, что уже нарисовано, или заново — если
    /// процесс подняла сама прокрутка.
    fun servers(ctx: Context): WidgetServers = latest ?: load(ctx, status())

    private fun ids(ctx: Context, provider: Class<*>): IntArray =
        runCatching {
            AppWidgetManager.getInstance(ctx)?.getAppWidgetIds(ComponentName(ctx, provider))
        }.getOrNull() ?: IntArray(0)

    private fun update(ctx: Context, tap: Intent?) {
        if (tap?.action == STOP) stop(ctx)
        val state = TunnelState.snapshot
        val status = status()
        val buttons = ids(ctx, VpnWidgetProvider::class.java)
        val bars = ids(ctx, BarWidgetProvider::class.java)
        val lists = ids(ctx, ServerWidgetProvider::class.java)
        val any = buttons.isNotEmpty() || bars.isNotEmpty() || lists.isNotEmpty()
        WidgetDeathWatch.sync(ctx, any && state.status == VpnStatus.Started)
        if (!any) {
            NativeCache.setWidgetStatus(ctx, null)
            latest = null
            // Выбор ядра запоминается и без виджетов: поставленный при
            // выключенном VPN виджет должен показать его, а не `default`.
            if (state.status == VpnStatus.Started) rememberSelected(ctx)
            return
        }

        var servers = load(ctx, status)
        if (tap?.action == PICK) {
            if (!pick(ctx, status, servers, tap)) showError(ctx)
            servers = load(ctx, status)
        }
        val core = CoreSession.client
        if (queuedPick && servers.live && core != null) {
            queuedPick = false
            val applied = PendingGroupPicks.applyIn(ctx.filesDir, PendingGroupPicks.coreOf(core), fresh = false)
            if (applied > 0) servers = load(ctx, status)
        }
        val tapped = tap?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1) ?: -1
        if (tap?.action == NEXT_GROUP && tapped in lists) {
            NativeCache.setWidgetGroup(ctx, tapped, servers.next(NativeCache.widgetGroup(ctx, tapped)))
        }
        latest = servers

        val manager = AppWidgetManager.getInstance(ctx) ?: return
        val views = WidgetViews(ctx, status, state.startedElapsedMs)
        if (buttons.isNotEmpty()) manager.updateAppWidget(buttons, views.button())
        if (bars.isNotEmpty()) manager.updateAppWidget(bars, views.bar(servers.main))
        shown.keys.retainAll(lists.toSet())
        for (id in lists) {
            val now = Shown(servers.group(NativeCache.widgetGroup(ctx, id)), servers.configSha)
            val before = shown.put(id, now)
            val moved = before?.group?.tag != now.group?.tag
            manager.updateAppWidget(id, views.list(id, servers, now.group, scroll = moved, lists = lists.size))
            if (before != now && !WidgetViews.ROWS_INLINE) {
                @Suppress("DEPRECATION")
                manager.notifyAppWidgetViewDataChanged(id, R.id.widget_list)
            }
        }
        NativeCache.setWidgetStatus(ctx, status.name)
    }

    private fun load(ctx: Context, status: VpnStatus): WidgetServers {
        val servers = runCatching { WidgetServers.load(ctx, status, delays) }.getOrElse {
            Log.w(TAG, "cannot read the server list: $it")
            WidgetServers(emptyList())
        }
        if (status != VpnStatus.Started) {
            coreRetries = 0
        } else if (coreAnswered(ctx, servers.live)) {
            remember(ctx, servers.groups.associate { it.tag to it.selected })
        }
        return servers
    }

    /// Без виджетов: только выбор групп.
    private fun rememberSelected(ctx: Context) {
        val groups = CoreSession.client?.groups()
        if (!coreAnswered(ctx, !groups.isNullOrEmpty())) return
        remember(ctx, groups.orEmpty().filter { it["selectable"] == true }
            .associate { it["tag"].toString() to it["selected"] as? String })
    }

    private fun remember(ctx: Context, picks: Map<String, String?>) {
        val known = picks.entries.mapNotNull { (k, v) -> v?.takeIf { it.isNotEmpty() }?.let { k to it } }
        NativeCache.setLastSelected(ctx, NativeCache.lastSelected(ctx) + known)
    }

    private fun coreAnswered(ctx: Context, answered: Boolean): Boolean {
        if (answered) {
            coreRetries = 0
        } else if (coreRetries++ < CORE_RETRIES) {
            refreshLater(ctx, CORE_RETRY_MS)
        }
        return answered
    }

    /// Остановка и отмена подключения — тем же путём, что плитка.
    private fun stop(ctx: Context) {
        if (TunnelState.status == VpnStatus.Stopped && !BoxVpnService.startOnItsWay) {
            // Процесс погиб при включённом VPN, и сторож собрался поднять его
            // снова: человек нажал «отключить» — не поднимать.
            if (BootReceiver.isVpnDesired(ctx)) {
                BootReceiver.setVpnDesired(ctx, false)
                VpnWatchdog.disarm(ctx)
            }
            return
        }
        if (TunnelState.status != VpnStatus.Stopping) BoxVpnService.stop(ctx)
    }

    private fun pick(ctx: Context, status: VpnStatus, servers: WidgetServers, tap: Intent): Boolean {
        val group = tap.getStringExtra("group") ?: return false
        val member = tap.getStringExtra("member") ?: return false
        if (!servers.contains(group, member)) return false
        if (servers.group(group)?.selected == member) return true
        if (status != VpnStatus.Started) {
            val sha = tap.getStringExtra("config") ?: return false
            return PendingGroupPicks.queue(ctx.filesDir, sha, group, member).also { if (it) queuedPick = true }
        }
        val client = CoreSession.client ?: return false
        if (client.selectOutbound(group, member) != null) return false
        PendingGroupPicks.forget(ctx.filesDir, group, member) { tag -> servers.groups.any { it.tag == tag } }
        ScreenCoreSession.client?.pushGroupsSnapshot()
        return true
    }

    private fun showError(ctx: Context) {
        main.post { Toast.makeText(ctx, L10n.str(ctx, R.string.widget_error), Toast.LENGTH_SHORT).show() }
    }
}
