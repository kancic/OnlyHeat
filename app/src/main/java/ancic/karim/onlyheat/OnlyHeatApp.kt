package ancic.karim.onlyheat

import ancic.karim.onlyheat.data.verboseHttpLogs
import android.app.Application
import android.content.Intent
import android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS
import android.provider.Settings.EXTRA_APP_PACKAGE
import android.content.pm.ApplicationInfo
import org.koin.android.ext.koin.androidContext


/** Starts Sentry and Koin, with what Android does outside any screen, before any entry point (activity, widget,
 * worker) can ask for a dependency. */
class OnlyHeatApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val debug = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        initSentry(debug)
        verboseHttpLogs = debug // before HeatApi is built
        initKoin(PlatformHooks(
            notify = { notifyHeat(it) },
            wakeAt = { wakeAt(it) },
            notificationsAllowed = ::notificationsAllowed,
            // A new task: there is no activity here; Back still returns to the app.
            openNotificationSettings = {
                startActivity(Intent(ACTION_APP_NOTIFICATION_SETTINGS).putExtra(EXTRA_APP_PACKAGE, packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            },
            appVersion = { updatableVersion() },
            installUpdate = { u, onProgress -> installUpdate(u, onProgress) },
        )) { androidContext(this@OnlyHeatApp) }
    }
}
