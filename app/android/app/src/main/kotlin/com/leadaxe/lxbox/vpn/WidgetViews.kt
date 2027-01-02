package com.leadaxe.lxbox.vpn

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Parcel
import android.os.Parcelable
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
import com.leadaxe.lxbox.MainActivity
import com.leadaxe.lxbox.R

/// Вид виджетов. Цвета — только ресурсами (`values`, `values-night`): их
/// выбирает рабочий стол по теме телефона, и смена темы нас не будит.
internal class WidgetViews(
    private val ctx: Context,
    private val status: VpnStatus,
    private val startedElapsedMs: Long,
) {
    private val strings = L10n.ctx(ctx)
    private val statusText = strings.getString(when (status) {
        VpnStatus.Stopped -> R.string.tile_status_disconnected
        VpnStatus.Starting -> R.string.tile_status_connecting
        VpnStatus.Started -> R.string.status_connected
        VpnStatus.Stopping -> R.string.tile_status_stopping
    })

    private fun broadcast(action: String, id: Int): PendingIntent = PendingIntent.getBroadcast(
        ctx, id, tapIntent(ctx, action, id),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /// Включение — окно без вида: системе нужно действие человека, чтобы
    /// спросить разрешение VPN и запустить службу.
    private fun connect(): PendingIntent = PendingIntent.getActivity(
        ctx, 0,
        Intent(ctx, WidgetConnectActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        ctx, 1, openAppIntent(ctx),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /// Кнопка питания: [target] — что нажимают, [off] — вид выключенной.
    private fun RemoteViews.power(target: Int, off: Int) {
        val label = when (status) {
            VpnStatus.Stopped -> R.string.qc_connect_label
            VpnStatus.Starting -> R.string.widget_cancel
            VpnStatus.Started -> R.string.qc_disconnect_label
            VpnStatus.Stopping -> null
        }
        setOnClickPendingIntent(target, when (status) {
            VpnStatus.Stopped -> connect()
            VpnStatus.Starting, VpnStatus.Started -> broadcast(VpnWidgets.STOP, 0)
            VpnStatus.Stopping -> null
        })
        setContentDescription(target, if (label == null) statusText else "$statusText. ${strings.getString(label)}")
        setImageViewResource(R.id.widget_power, when (status) {
            VpnStatus.Stopped -> off
            VpnStatus.Starting -> R.drawable.widget_connecting
            VpnStatus.Started -> R.drawable.widget_on
            VpnStatus.Stopping -> R.drawable.widget_stopping
        })
        val busy = status == VpnStatus.Starting || status == VpnStatus.Stopping
        setViewVisibility(R.id.widget_progress, if (busy) View.VISIBLE else View.GONE)
    }

    fun button(): RemoteViews = RemoteViews(ctx.packageName, R.layout.widget_button).apply {
        power(R.id.widget_button, R.drawable.widget_off)
    }

    /// Полоса: [main] — главное Направление.
    fun bar(main: WidgetGroup?): RemoteViews = RemoteViews(ctx.packageName, R.layout.widget_bar).apply {
        power(R.id.widget_bar, R.drawable.widget_off_tonal)
        setTextViewText(R.id.widget_status, statusText)
        val server = main?.now
        setTextViewText(R.id.widget_server, when {
            status == VpnStatus.Starting -> strings.getString(R.string.widget_cancel)
            server == null -> strings.getString(R.string.app_name)
            else -> listOfNotNull(server.flag, title(strings, server)).joinToString(" ")
        })
    }

    fun list(id: Int, servers: WidgetServers, group: WidgetGroup?, scroll: Boolean, lists: Int): RemoteViews =
        RemoteViews(ctx.packageName, R.layout.widget_servers).apply {
            power(R.id.widget_power, R.drawable.widget_off_tonal)
            setTextViewText(R.id.widget_status, statusText)
            val timed = status == VpnStatus.Started && startedElapsedMs > 0L
            setChronometer(R.id.widget_time, startedElapsedMs, null, timed)
            setViewVisibility(R.id.widget_time, if (timed) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.widget_app, if (timed) View.GONE else View.VISIBLE)

            val many = servers.groups.size > 1
            setViewVisibility(R.id.widget_group, if (group == null) View.GONE else View.VISIBLE)
            setTextViewText(R.id.widget_group_name, group?.title.orEmpty())
            setViewVisibility(R.id.widget_group_next, if (many) View.VISIBLE else View.GONE)
            setContentDescription(R.id.widget_group,
                if (many) strings.getString(R.string.widget_group, group?.title) else group?.title)
            setOnClickPendingIntent(R.id.widget_group, if (many) broadcast(VpnWidgets.NEXT_GROUP, id) else null)

            setViewVisibility(R.id.widget_empty, if (group == null) View.VISIBLE else View.GONE)
            setViewVisibility(R.id.widget_list, if (group == null) View.GONE else View.VISIBLE)
            setTextViewText(R.id.widget_empty,
                strings.getString(if (servers.outdated) R.string.widget_outdated else R.string.widget_empty))
            setOnClickPendingIntent(R.id.widget_empty, openApp())

            var at = group?.nodes?.indexOfFirst { it.tag == group.selected } ?: -1
            val template = tapIntent(ctx, VpnWidgets.PICK, id)
            if (ROWS_INLINE) {
                val nodes = group?.nodes.orEmpty()
                val limit = ROWS_MAX_BYTES / lists.coerceAtLeast(1)
                val (items, kept) = rows(ctx, group, nodes, at, limit)
                at = kept.indexOf(at)
                setRemoteAdapter(R.id.widget_list, items)
                // Направление и конфиг — в шаблоне, а не в каждой строке: строка
                // легче. Адрес делает шаблоны разных Направлений разными
                // `PendingIntent`: запоздалое нажатие не уйдёт в другое.
                template.putExtra("group", group?.tag).putExtra("config", servers.configSha)
                    .setData(Uri.fromParts("widget", "${servers.configSha}/${group?.tag}", null))
            } else {
                val rows = Intent(ctx, WidgetListService::class.java)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                // Список различают по адресу, а не по extras.
                rows.data = Uri.parse(rows.toUri(Intent.URI_INTENT_SCHEME))
                @Suppress("DEPRECATION")
                setRemoteAdapter(R.id.widget_list, rows)
            }
            // Узел подставляет строка, поэтому шаблон изменяемый; получатель
            // назван явно и закрыт для других приложений.
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            setPendingIntentTemplate(R.id.widget_list, PendingIntent.getBroadcast(
                ctx, id, template, PendingIntent.FLAG_UPDATE_CURRENT or mutable,
            ))
            if (scroll && at >= 0) setScrollPosition(R.id.widget_list, at)
            // Посылка целиком, как она уйдёт рабочему столу.
            if (ROWS_INLINE) Log.d(TAG, "server list: the view takes ${bytes(this)} bytes, rows up to ${ROWS_MAX_BYTES / lists}")
        }

    companion object {
        private const val TAG = "VpnWidgets"

        /// Android 15+: строки едут в самом виде, одной посылкой с шапкой. Со
        /// службой ([WidgetListService]) эти версии собирают список сами и
        /// по отдельности: по «список изменился» они берут прежний вид и кладут
        /// его поверх нового — чип оставался «VPN ①» над списком VPN ②.
        val ROWS_INLINE = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM

        /// Потолок строк всех списков вместе. Рабочему столу вид уходит
        /// oneway-вызовом, а под такие у его процесса половина буфера Binder —
        /// 520 КБ на всех отправителей. Не влезло — система считает рабочий
        /// стол погибшим, и на нём замирают виджеты всех приложений. Берём
        /// меньше половины: две перерисовки подряд тоже проходят.
        private const val ROWS_MAX_BYTES = 240_000

        /// Строки, которые помещаются в [max] байт: начало списка и [selected],
        /// где бы он ни был (-1 — не выбран). Список обрезан — место есть и
        /// для строки «остальные» размером [more]. [size] — размер строки.
        fun fit(count: Int, selected: Int, max: Int, more: Int, size: (Int) -> Int): List<Int> {
            fun take(room: Int): List<Int> {
                val out = ArrayList<Int>()
                var left = room - if (selected in 0 until count) size(selected) else 0
                for (i in 0 until count) {
                    if (i != selected) {
                        left -= size(i)
                        if (left < 0) break
                    }
                    out += i
                }
                if (selected in out.size until count) out += selected
                return out
            }
            return take(max).takeIf { it.size == count } ?: take(max - more)
        }

        /// Строки списка, уложенные в [limit] байт, и номера показанных узлов.
        @RequiresApi(Build.VERSION_CODES.S)
        private fun rows(
            ctx: Context, group: WidgetGroup?, nodes: List<WidgetNode>, selected: Int, limit: Int,
        ): Pair<RemoteViews.RemoteCollectionItems, List<Int>> {
            // Обычная и выбранная строки — две разметки, даже если выбранной нет.
            fun pack(rows: List<Pair<Int, RemoteViews>>) = RemoteViews.RemoteCollectionItems.Builder()
                .setHasStableIds(false).setViewTypeCount(2)
                .apply { for ((id, row) in rows) addItem(id.toLong(), row) }.build()

            // Строка, записанная отдельно, несёт описание приложения (2–3 КБ), а
            // в списке оно одно на всех. Лишнее — разница: строка отдельно
            // минус то, что она добавляет к списку из такой же.
            val sample = moreRow(ctx, nodes.size)
            val alone = bytes(sample)
            val one = bytes(pack(listOf(0 to moreRow(ctx, nodes.size))))
            val two = bytes(pack(listOf(0 to moreRow(ctx, nodes.size), 1 to moreRow(ctx, nodes.size))))
            val more = two - one
            val shared = alone - more

            val built = HashMap<Int, RemoteViews>()
            val sizes = HashMap<Int, Int>()
            val kept = fit(nodes.size, selected, limit - (one - more), more) { i ->
                sizes.getOrPut(i) { bytes(row(ctx, group!!, nodes[i], null).also { built[i] = it }) - shared }
            }
            val rows = kept.map { it to built.getValue(it) }
            val hidden = nodes.size - kept.size
            val items = pack(if (hidden > 0) rows + (nodes.size to moreRow(ctx, hidden)) else rows)
            val each = if (kept.isEmpty()) 0 else kept.sumOf { sizes.getValue(it) } / kept.size
            Log.d(TAG, "server list: ${kept.size} of ${nodes.size} rows, $each bytes a row, $shared shared")
            return items to kept
        }

        private fun bytes(p: Parcelable): Int {
            val parcel = Parcel.obtain()
            return try {
                p.writeToParcel(parcel, 0)
                parcel.dataSize()
            } finally {
                parcel.recycle()
            }
        }

        /// Последняя строка обрезанного списка: сколько серверов не поместилось.
        private fun moreRow(ctx: Context, hidden: Int): RemoteViews =
            RemoteViews(ctx.packageName, R.layout.widget_row).apply {
                val text = L10n.ctx(ctx).getString(R.string.widget_more, hidden)
                for ((cell, value) in moreTexts(text)) setTextViewText(cell, value)
                setImageViewResource(R.id.widget_icon, R.drawable.widget_more)
                setOnClickFillInIntent(R.id.widget_row, Intent().putExtra(VpnWidgets.EXTRA_OPEN, true))
            }

        /// Те же ячейки, что у [rowTexts]: строка ложится и на вид другой.
        fun moreTexts(text: String): Map<Int, String> =
            rowTexts(WidgetNode("", WidgetNodeKind.NODE, text, null, null), text)

        fun openAppIntent(ctx: Context): Intent =
            Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        private fun tapIntent(ctx: Context, action: String, id: Int) =
            Intent(ctx, VpnWidgetProvider::class.java).setAction(action)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)

        private fun title(strings: Context, node: WidgetNode): String = when (node.kind) {
            WidgetNodeKind.AUTO -> strings.getString(R.string.widget_auto)
            WidgetNodeKind.DIRECT -> strings.getString(R.string.widget_direct)
            WidgetNodeKind.BLOCK -> strings.getString(R.string.widget_block)
            WidgetNodeKind.NODE -> node.name
        }

        /// Строка списка. Действий поменьше: новые версии Android передают
        /// весь список одной посылкой с потолком размера.
        fun row(ctx: Context, group: WidgetGroup, node: WidgetNode, sha: String?): RemoteViews {
            val strings = L10n.ctx(ctx)
            val selected = node.tag == group.selected
            val name = title(strings, node)
            val layout = if (selected) R.layout.widget_row_selected else R.layout.widget_row
            return RemoteViews(ctx.packageName, layout).apply {
                for ((cell, text) in rowTexts(node, name)) setTextViewText(cell, text)
                setImageViewResource(R.id.widget_icon, rowIcon(node))
                // Своя разметка у выбранной: к обычным строкам не попадает.
                if (selected) {
                    setContentDescription(R.id.widget_name, strings.getString(R.string.widget_selected, name))
                }
                setOnClickFillInIntent(R.id.widget_row, Intent().putExtra("member", node.tag).apply {
                    // Без [sha] Направление и конфиг несёт шаблон списка.
                    if (sha != null) putExtra("group", group.tag).putExtra("config", sha)
                })
            }
        }

        /// Тексты строки — всегда все ячейки: рабочий стол накладывает строку
        /// на вид другой, и незаданное осталось бы от неё. Пустая ячейка места
        /// не занимает, поэтому видимость не трогаем.
        fun rowTexts(node: WidgetNode, name: String): Map<Int, String> {
            // Замер у «Block» смысла не имеет, как и в окне.
            val ms = node.delay?.takeIf { node.kind != WidgetNodeKind.BLOCK }
            val delay = when {
                ms == null -> ""
                ms < 0 -> "ERR"
                else -> "$ms ms"
            }
            val shown = ms?.let(::delayCell)
            val cells = listOf(R.id.widget_delay_good, R.id.widget_delay_fair, R.id.widget_delay_bad)
            return cells.associateWith { if (it == shown) delay else "" } + mapOf(
                R.id.widget_name to name,
                R.id.widget_flag to if (rowIcon(node) == 0) node.flag.orEmpty() else "",
            )
        }

        /// Значок на месте флага; 0 — у строки флаг, значка нет.
        fun rowIcon(node: WidgetNode): Int = when (node.kind) {
            WidgetNodeKind.AUTO -> R.drawable.widget_auto
            WidgetNodeKind.DIRECT -> R.drawable.widget_direct
            WidgetNodeKind.BLOCK -> R.drawable.widget_block
            WidgetNodeKind.NODE -> if (node.flag != null) 0 else R.drawable.widget_node
        }

        fun emptyRow(ctx: Context) = RemoteViews(ctx.packageName, R.layout.widget_row)

        /// Пороги цвета — как в списке узлов окна.
        fun delayCell(ms: Int): Int = when {
            ms < 0 || ms >= 500 -> R.id.widget_delay_bad
            ms < 200 -> R.id.widget_delay_good
            else -> R.id.widget_delay_fair
        }
    }
}
