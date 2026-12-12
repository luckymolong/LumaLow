package com.lumalow.brightness

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.Executors

class BrightnessActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_RESTORE = "com.lumalow.brightness.RESTORE"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != ACTION_RESTORE && action != BrightnessHoldService.ACTION_STOP) return
        val pending = goAsync()
        val appContext = context.applicationContext
        Executors.newSingleThreadExecutor().execute {
            try {
                val prefs = BrightnessHoldService.state(appContext)
                prefs.edit().putBoolean(BrightnessHoldService.KEY_HOLD, false).apply()
                if (action == ACTION_RESTORE) {
                    val target = BrightnessHoldService.targetFromState(appContext)
                    val baseline = prefs.getInt(BrightnessHoldService.KEY_BASELINE, -1)
                    if (target != null && baseline in 0..target.max) {
                        BrightnessEngine.write(appContext, target, baseline)
                    }
                }
                appContext.stopService(Intent(appContext, BrightnessHoldService::class.java))
            } finally {
                pending.finish()
            }
        }
    }
}
