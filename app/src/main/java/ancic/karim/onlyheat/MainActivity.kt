package ancic.karim.onlyheat

import ancic.karim.onlyheat.ac.AcWifiAccess
import ancic.karim.onlyheat.ac.canScanWifi
import ancic.karim.onlyheat.data.HeatRepository
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.core.view.WindowCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import org.koin.android.ext.android.get


internal const val SCHEDULE_TIP_EXTRA = "ancic.karim.onlyheat.SCHEDULE_TIP"

class MainActivity : ComponentActivity() {
    private val scheduleTipRequests = Channel<Unit>(Channel.CONFLATED)
    private val scheduleTips = scheduleTipRequests.receiveAsFlow()
    private var pending: CompletableDeferred<Boolean>? = null
    private val askLocalNetwork = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        pending?.complete(it)
    }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private var acWifiAnswer: CompletableDeferred<Unit>? = null
    private val askAcWifi = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        acWifiAnswer?.complete(Unit)
    }

    // Android 17 (API 37) gates LAN access behind a runtime permission; the schedule editor needs it.
    private suspend fun requestLocalNetwork(): Boolean {
        if (Build.VERSION.SDK_INT < 37) return true
        val permission = "android.permission.ACCESS_LOCAL_NETWORK"
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) return true
        // Concurrent callers share one dialog. After a recreation the old callers' scopes are cancelled anyway.
        val ask = pending?.takeIf { it.isActive }
            ?: CompletableDeferred<Boolean>().also { pending = it; askLocalNetwork.launch(permission) }
        return ask.await()
    }

    private fun hasLocalNetwork() = Build.VERSION.SDK_INT < 37 ||
        checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        // ponytail: leftover of the old one-time prompt; drop this line once everyone has updated.
        getSharedPreferences(MainActivity::class.java.simpleName, MODE_PRIVATE).edit().remove("askedNotifications").apply()
        scheduleHistorySync()
        scheduleAlerts(get<HeatRepository>().alertsEnabled)
        enableEdgeToEdge()
        noNavBarScrim()
        orientation = resources.configuration.orientation
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) requestScheduleTip(intent)
        setContent {
            App(
                ::requestLocalNetwork,
                backgroundAlerts = { on ->
                    scheduleAlerts(on)
                    if (on && Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                },
                dynamicScheme = { dark ->
                    if (Build.VERSION.SDK_INT < 31) null
                    else if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
                },
                statusBarOnDark = { onDark ->
                    // false restores what enableEdgeToEdge picked: dark icons in light mode, light in dark mode.
                    WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars =
                        !onDark && !resources.configuration.isNightModeActive
                },
                scheduleTipRequests = scheduleTips,
                hasLocalNetwork = ::hasLocalNetwork,
                acWifi = acWifi,
            )
        }
    }

    // No white scrim behind 3-button navigation: tabs have a bottom bar under it, and room and schedule content
    // scrolls under it, where the icons sit on the content itself like with gesture navigation.
    // Rotation doesn't recreate this activity (configChanges), and One UI turns the scrim back on then, so reapply.
    private fun noNavBarScrim() {
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
    }

    private var orientation = Configuration.ORIENTATION_UNDEFINED

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Only on rotation, where One UI does it and the rotation animation hides the one frame with the scrim.
        if (Build.VERSION.SDK_INT < 29 || newConfig.orientation == orientation.also { orientation = newConfig.orientation }) return
        // Setting false again is a no-op, so flip it, with false a frame later: both in one frame would cancel out.
        window.isNavigationBarContrastEnforced = true
        window.decorView.postOnAnimation(::noNavBarScrim)
    }

    private val acWifi by lazy { AcWifiAccess(get(), ::hasAcWifi, ::requestAcWifi) }

    // Spotting a reset AC by its own Wi-Fi: scan results need location, joining it needs Nearby devices.
    private fun hasAcWifi() = canScanWifi(this)

    // Asked from the Rooms notice or the Settings switch. After two denials Android stops showing the dialog and
    // answers at once; then this opens the app's system settings instead.
    // ponytail: "at once" is a timing guess (Android can't tell a dismissed dialog from a permanent denial).
    private suspend fun requestAcWifi() {
        // Concurrent callers (the notice and the switch) share one dialog, like requestLocalNetwork.
        val pending = acWifiAnswer?.takeIf { it.isActive }
        if (pending != null) return pending.await()
        val answer = CompletableDeferred<Unit>().also { acWifiAnswer = it }
        val asked = SystemClock.elapsedRealtime()
        askAcWifi.launch(listOfNotNull(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.NEARBY_WIFI_DEVICES.takeIf { Build.VERSION.SDK_INT >= 33 },
        ).toTypedArray())
        answer.await()
        if (!hasAcWifi() && SystemClock.elapsedRealtime() - asked < 500) {
            startActivity(Intent(ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        requestScheduleTip(intent)
    }

    // Recents relaunches with the widget's intent, and a request while logged out would wait for the next login.
    private fun requestScheduleTip(intent: Intent) {
        if (intent.getBooleanExtra(SCHEDULE_TIP_EXTRA, false) &&
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 &&
            get<HeatRepository>().savedKey != null
        ) scheduleTipRequests.trySend(Unit)
    }

    // Leaving the app: the widget should show what was just changed (or that we logged out).
    // GlobalScope: a short write that must survive the activity finishing right after onStop.
    @OptIn(DelicateCoroutinesApi::class)
    override fun onStop() {
        super.onStop()
        GlobalScope.launch { refreshWidgets(applicationContext) }
    }
}
