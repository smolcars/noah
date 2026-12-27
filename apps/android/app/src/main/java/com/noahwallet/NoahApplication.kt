package com.noahwallet

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.noahwallet.services.background.AppProcessState
import com.noahwallet.services.logging.AppTelemetry
import com.noahwallet.services.logging.BarkLog

class NoahApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(ProcessStateCallbacks)
        try {
            com.noahwallet.services.wallet.EsploraSettings(com.noahwallet.services.storage.SettingsStorage(this)).restoreLogPrivacy()
        } catch (_: Exception) { com.noahwallet.services.logging.EndpointLogPrivacy.failClosed() }
        BarkLog.install(this)
        AppTelemetry.start(this)
        com.noahwallet.services.nfc.PaymentTag.unregister(this)
    }

    private object ProcessStateCallbacks : ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = AppProcessState.onActivityCreated()
        override fun onActivityStarted(activity: Activity) = AppProcessState.onActivityStarted()
        override fun onActivityStopped(activity: Activity) = AppProcessState.onActivityStopped()
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
