package com.lumalow.brightness

import android.app.Application

class LumaLowApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AdbBacklight.attach(this)
        ShizukuBacklight.attach(this)
    }
}
