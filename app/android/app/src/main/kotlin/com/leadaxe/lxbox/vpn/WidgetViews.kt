package com.leadaxe.lxbox.vpn

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Parcel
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
        ctx, 1,
        Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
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

    fun list(id: Int, servers: WidgetServers, group: WidgetGroup?, scroll: Boolean): RemoteViews =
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

            if (ROWS_INLINE) {
                setRemoteAdapter(R.id.widget_list, rows(ctx, group, servers.configSha))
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
                ctx, id, tapIntent(ctx, VpnWidgets.PICK, id), PendingIntent.FLAG_UPDATE_CURRENT or mutable,
            ))
            val at = group?.nodes?.indexOfFirst { it.tag == group.selected } ?: -1
            if (scroll && at >= 0) setScrollPosition(R.id.widget_list, at)
        }

    companion object {
        /// Android 15+: строки едут в самом виде, одной посылкой с шапкой. Со
        /// службой ([WidgetListService]) эти версии собирают список сами и
        /// по отдельности: по «список изменился» они берут прежний вид и кладут
        /// его поверх нового — чип оставался «VPN ①» над списком VPN ②.
        val ROWS_INLINE = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM

        /// Потолок строк в посылке: у неё около 1 МБ на всё, система берёт
        /// столько же. Это больше тысячи строк.
        private const val ROWS_MAX_BYTES = 800_000

        @RequiresApi(Build.VERSION_CODES.S)
        private fun rows(ctx: Context, group: WidgetGroup?, sha: String?): RemoteViews.RemoteCollectionItems {
            // Обычная и выбранная строки — две разметки, даже если выбранной нет.
            val items = RemoteViews.RemoteCollectionItems.Builder().setHasStableIds(false).setViewTypeCount(2)
            val size = Parcel.obtain()
            try {
                for ((i, node) in group?.nodes.orEmpty().withIndex()) {
                    val row = row(ctx, group!!, node, sha)
                    row.writeToParcel(size, 0)
                    if (size.dataSize() > ROWS_MAX_BYTES) break
                    items.addItem(i.toLong(), row)
                }
            } finally {
                size.recycle()
            }
            return items.build()
        }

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
                setOnClickFillInIntent(R.id.widget_row, Intent()
                    .putExtra("group", group.tag)
                    .putExtra("member", node.tag)
                    .putExtra("config", sha))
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
