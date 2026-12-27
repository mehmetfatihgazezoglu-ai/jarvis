package com.jarvis.agent

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/**
 * Cihaz yeniden başlatıldığında kullanıcı "Jarvis Uyan" özelliğini açık bıraktıysa
 * arka plan uyandırma servisini otomatik olarak yeniden başlatır.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        if (!WakeWordService.isEnabledInPrefs(context)) return

        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) return

        val serviceIntent = Intent(context, WakeWordService::class.java)
        runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
        }
    }
}
