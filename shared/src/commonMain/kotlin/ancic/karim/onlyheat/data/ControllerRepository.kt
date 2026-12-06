package ancic.karim.onlyheat.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.russhwolf.settings.Settings

/**
 * The controller's own dashboard ([LocalApi]) and finding it on the network. [pick] asks the user which controller
 * to use when the saved one doesn't answer; null = they cancelled.
 */
class ControllerRepository(private val settings: Settings) {
    // Bumped by writes here so Compose re-reads [pin]; login and logout write it before any screen shows it.
    private var pinRevision by mutableIntStateOf(0)

    /** The saved dashboard PIN, the same for every screen; a wrong one is forgotten as soon as the dashboard says so. */
    val pin: String? get() = pinRevision.let { savedPin(settings) }

    fun setPin(value: String?) {
        savePin(settings, value)
        pinRevision++
    }

    /** The controller whose dashboard is used, as last reached or picked; null until one is. */
    internal val savedController: DashboardTarget? get() = settings.savedLanTarget()

    /** See [Settings.rememberLanTarget]. */
    internal fun rememberController(target: DashboardTarget, hotspot: String) = settings.rememberLanTarget(target, hotspot)

    /** The Wi-Fi [device] was on at its last login, where its dashboard doesn't say. */
    internal fun knownWifiName(device: String?) = settings.knownWifiName(device)

    /** After cloud login: keeps the controller and dashboard PIN only if they gave the API PIN that was used. */
    internal fun saveLoginDashboard(submittedApiPin: String, pending: VerifiedDashboard?) {
        settings.saveLoginDashboard(submittedApiPin, pending)
        pinRevision++
    }

    /** The controller's firmware as last read; reading it in Compose recomposes when it changes. */
    internal val firmware: String? get() = firmwareRevision.let { settings.getStringOrNull(FIRMWARE) }

    /** The controller's firmware changed (from, to), until [closeFirmwareChange]. */
    internal val firmwareChange: Pair<String, String>? get() = firmwareRevision.let { firmwareChange(settings) }
    internal fun closeFirmwareChange() = settings.closeFirmwareChange()

    /** The controller's auto-update setting as last read, cached per controller [name]: another's would be wrong. */
    internal fun cachedAutoUpdate(name: String?): Boolean? =
        autoUpdateKey(name).let { if (settings.hasKey(it)) settings.getBoolean(it, true) else null }
    internal fun cacheAutoUpdate(name: String?, value: Boolean?) =
        autoUpdateKey(name).let { if (value == null) settings.remove(it) else settings.putBoolean(it, value) }
    private fun autoUpdateKey(name: String?) = "controllerAutoUpdate.$name"

    /** Callers check [pin] first. */
    private suspend fun <T> api(host: String, pick: suspend () -> DashboardTarget?, call: suspend LocalApi.() -> T): T =
        try {
            LocalApi(host, checkNotNull(pin) { "no dashboard PIN" }, settings, pick).call()
        } catch (e: WrongDashboardPin) {
            setPin(null)
            throw e
        }

    suspend fun schedule(host: String, pick: suspend () -> DashboardTarget?) = api(host, pick) { schedule() }
    suspend fun saveSchedule(host: String, entries: List<ScheduleEntry>, pick: suspend () -> DashboardTarget?) =
        api(host, pick) { save(entries) }
    suspend fun autoUpdate(host: String) = api(host, { null }) { autoUpdate() }
    suspend fun setAutoUpdate(host: String, on: Boolean, pick: suspend () -> DashboardTarget?) = api(host, pick) { setAutoUpdate(on) }
    suspend fun rebootAndWait(host: String, pick: suspend () -> DashboardTarget?, cloudUp: suspend () -> Boolean) =
        api(host, pick) { rebootAndWait(cloudUp) }

    /** Before cloud login: [selected]'s API PIN, read with its dashboard [pin]. Saves nothing. */
    internal suspend fun apiPin(selected: DashboardTarget, pin: String) = LocalApi(HOTSPOT, pin, settings) { null }.apiPin(selected)

    /** The saved controller or the hotspot, whichever answers as itself; [selected] instead when given. */
    internal suspend fun find(hotspot: String, selected: DashboardTarget? = null) =
        resolveDashboard(hotspot, settings, selected = selected)?.first

    /** Reaches the controller and notes its firmware: the Connection check. */
    internal suspend fun reachable(host: String) = resolveDashboard(host, settings)?.also { [target, connection] ->
        dashboardProbeClient(connection).use { it.firmwareOf(target.host) }?.let { settings.noteFirmware(it) }
    } != null

    /** Some controller's dashboard answers on this Wi-Fi, maybe not this one. */
    internal suspend fun anyOnLan(host: String) = dashboardProbeClient().use { it.findLanDashboard(host) } != null

    /** The controller whose own Wi-Fi the phone is on, by name; null when it isn't on one. */
    internal suspend fun onHotspot(hotspot: String) =
        dashboardProbeClient(currentLanConnection()).use { it.nameOf(hotspot) }?.let { DashboardTarget(hotspot, it) }

    /** Every named controller on this Wi-Fi as it answers, with its Wi-Fi name where readable. */
    internal suspend fun discover(found: (DashboardTarget, String?) -> Unit) {
        val connection = currentLanConnection()
        dashboardProbeClient(connection).use { client ->
            client.findNamedDashboards { target, wifi -> found(target.copy(connectionId = connection?.id), wifi) }
        }
    }
}
