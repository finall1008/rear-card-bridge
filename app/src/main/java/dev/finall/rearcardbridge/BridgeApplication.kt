package dev.finall.rearcardbridge

import android.app.Application
import dev.finall.rearcardbridge.module.ModuleWebProfiles

/** Cleans up deferred module WebView profiles at cold start before any WebView loads them. */
class BridgeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ModuleWebProfiles.prunePendingDeletes(this)
    }
}
