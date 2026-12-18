package com.manjugroups.m_connect.calls

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Android 14+: apps need the user's "full-screen notifications" grant to open
 * the incoming-call screen over the lock screen. Without it the system shows
 * the same call notification as a heads-up (still Answer / Decline), so the
 * settings page is offered once, not on every Dialer visit.
 */
object FullScreenIntentGate {
    private const val PREFS = "mms_calls"
    private const val KEY_OFFERED = "fsi_settings_offered"

    fun canUse(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
        val manager = context.getSystemService(NotificationManager::class.java) ?: return true
        return manager.canUseFullScreenIntent()
    }

    /** Shows the settings prompt the first time it is needed; no-op afterwards. */
    fun offerOnce(context: Context) {
        if (canUse(context)) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_OFFERED, false)) return
        prefs.edit().putBoolean(KEY_OFFERED, true).apply()

        MaterialAlertDialogBuilder(context)
            .setTitle("Allow incoming call screen")
            .setMessage(
                "Enable full-screen notifications so Mconnect calls can ring and open when this phone is locked. " +
                    "Until then, calls show as a notification at the top of the screen.",
            )
            .setNegativeButton("Not now", null)
            .setPositiveButton("Open settings") { _, _ -> openSettings(context) }
            .show()
    }

    fun openSettings(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_OFFERED, true).apply()
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                    data = Uri.parse("package:${context.packageName}")
                },
            )
        }.onFailure {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    },
                )
            }
        }
    }
}
