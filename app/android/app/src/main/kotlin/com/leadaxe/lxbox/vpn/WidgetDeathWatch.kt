package com.leadaxe.lxbox.vpn

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi

/// Гибель процесса туннеля глазами виджетов. Перерисовать их из мёртвого
/// процесса некому, и «Подключено» висело бы до будильника сторожа
/// ([VpnWatchdog], 2–3,5 минуты). Поэтому, пока VPN включён и виджеты стоят,
/// системе оставлено задание «когда сеть приложения — не VPN»: туннель погиб
/// вместе с процессом, сетью снова стала обычная — система поднимает `:bg`,
/// и тот на старте рисует правду ([VpnWidgets.onProcessStart]). Пока туннель
/// жив, условие не выполняется: ни опроса, ни пробуждений.
///
/// Не действует — и тогда остаётся будильник: Android 7–8.1, режим без TUN,
/// L×Box сам исключён из туннеля, обычной сети нет.
internal object WidgetDeathWatch {
    private const val TAG = "WidgetDeathWatch"
    private const val JOB_ID = 829

    /// VPN становится сетью приложения не сразу после старта туннеля.
    private const val SETTLE_MS = 5_000L

    /// Задание сработало при живом туннеле: сеть приложения — не он. Повтор
    /// — через минуту и столько раз за запуск VPN, дальше не ставится.
    private const val AGAIN_MS = 60_000L
    private const val FALSE_ALARMS = 3

    private val main = Handler(Looper.getMainLooper())
    private var wanted = false
    private var falseAlarms = 0

    @Synchronized
    fun sync(ctx: Context, want: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val on = want && BootReceiver.hasTun(ctx)
        if (on == wanted) return
        wanted = on
        falseAlarms = 0
        if (on) later(ctx, SETTLE_MS) else cancel(ctx)
    }

    private fun cancel(ctx: Context) {
        runCatching { ctx.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID) }
    }

    private fun later(ctx: Context, delayMs: Long) {
        val app = ctx.applicationContext
        main.postDelayed({
            synchronized(this) { if (wanted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) schedule(app) }
        }, delayMs)
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun schedule(ctx: Context) {
        runCatching {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            fun job() = JobInfo.Builder(JOB_ID, ComponentName(ctx, WidgetDeathJobService::class.java))
                .setRequiredNetwork(
                    NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        .build(),
                )
            // Срочное: обычное система копит с другими заданиями минутами.
            val ok = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                js.schedule(job().setExpedited(true).build()) == JobScheduler.RESULT_SUCCESS
            if (!ok) js.schedule(job().build())
        }.onFailure { Log.w(TAG, "schedule failed: ${it.message}") }
    }

    /// Задание сработало. Процесс новый — виджеты уже перерисовывает его
    /// старт; процесс прежний — туннель жив.
    @Synchronized
    fun fired(ctx: Context) {
        VpnWidgets.refresh(ctx)
        if (!wanted) return
        falseAlarms++
        Log.i(TAG, "the app network is not the tunnel (#$falseAlarms)")
        if (falseAlarms < FALSE_ALARMS) later(ctx, AGAIN_MS)
    }
}

class WidgetDeathJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        WidgetDeathWatch.fired(applicationContext)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
