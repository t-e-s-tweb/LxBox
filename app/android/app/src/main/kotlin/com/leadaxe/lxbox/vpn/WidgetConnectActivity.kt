package com.leadaxe.lxbox.vpn

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import com.leadaxe.lxbox.R

/// Включение VPN с виджета: окно без вида, его открывает нажатие человека.
/// Нужно разрешение — системный запрос появляется поверх рабочего стола.
/// Старт — тот же, что у плитки ([BoxVpnService.start]); главное окно не
/// открывается.
class WidgetConnectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return // ждём ответ на запрос
        try {
            val consent = vpnConsent(BootReceiver.hasTun(this)) { VpnService.prepare(this) }
            if (consent == null) connect() else startActivityForResult(consent, REQUEST_VPN)
        } catch (e: Exception) {
            Log.w(TAG, "consent request failed", e)
            close(R.string.widget_error)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_VPN) return
        if (resultCode == RESULT_OK) connect() else close(R.string.qc_consent_denied)
    }

    private fun connect() {
        // Пока висел запрос, VPN могли включить с другого места.
        if (VpnWidgets.status() == VpnStatus.Stopped) {
            try {
                BoxVpnService.start(applicationContext, StartSource.WIDGET)
                // Служба, которую система не создала, — снова «Отключено».
                VpnWidgets.refreshLater(this, BoxVpnService.START_WAY_MS + 500L)
            } catch (e: Exception) {
                Log.w(TAG, "start failed", e)
                BoxVpnService.startFailed()
                return close(R.string.widget_error)
            }
        }
        close()
    }

    private fun close(message: Int? = null) {
        if (message != null) Toast.makeText(this, L10n.str(this, message), Toast.LENGTH_SHORT).show()
        VpnWidgets.refresh(this)
        finish()
    }

    private companion object {
        const val TAG = "WidgetConnect"
        const val REQUEST_VPN = 1
    }
}
