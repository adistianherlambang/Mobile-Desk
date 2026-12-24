package id.mobiledesk.app

import android.app.Application
import android.content.res.Configuration

class MobileDeskApp : Application() {
    lateinit var sessionManager: RemoteSessionManager
        private set

    override fun onCreate() {
        super.onCreate()
        sessionManager = RemoteSessionManager(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        sessionManager.onConfigurationChanged()
    }
}
