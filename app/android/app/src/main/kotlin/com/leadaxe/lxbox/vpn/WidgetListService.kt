package com.leadaxe.lxbox.vpn

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import android.widget.RemoteViewsService

/// Строки списка серверов: рабочий стол берёт их по мере прокрутки, поэтому
/// длина списка на виджет не влияет. Android 7–14; новее строки едут в самом
/// виде ([WidgetViews.ROWS_INLINE]).
class WidgetListService : RemoteViewsService() {
    // Пока рабочий стол привязан, процесс не завершает себя: система тут же
    // подняла бы его снова.
    override fun onCreate() {
        super.onCreate()
        BgLifecycle.hold()
    }

    override fun onDestroy() {
        BgLifecycle.release(applicationContext)
        super.onDestroy()
    }

    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        Rows(applicationContext, intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1))

    private class Rows(private val ctx: Context, private val id: Int) : RemoteViewsFactory {
        private var group: WidgetGroup? = null
        private var sha: String? = null

        override fun onCreate() = Unit
        override fun onDestroy() = Unit

        /// Поток привязки, не main: файлы и ядро можно.
        override fun onDataSetChanged() {
            val servers = VpnWidgets.servers(ctx)
            group = servers.group(NativeCache.widgetGroup(ctx, id))
            sha = servers.configSha
        }

        override fun getCount(): Int = group?.nodes?.size ?: 0

        override fun getViewAt(position: Int): RemoteViews? {
            val g = group ?: return null
            val node = g.nodes.getOrNull(position) ?: return null
            return WidgetViews.row(ctx, g, node, sha)
        }

        override fun getLoadingView(): RemoteViews? = WidgetViews.emptyRow(ctx)
        override fun getViewTypeCount(): Int = 2
        override fun getItemId(position: Int): Long = position.toLong()
        override fun hasStableIds(): Boolean = false
    }
}
