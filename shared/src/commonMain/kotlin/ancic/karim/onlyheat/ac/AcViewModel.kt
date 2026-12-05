package ancic.karim.onlyheat.ac

import ancic.karim.onlyheat.data.Log
import ancic.karim.onlyheat.data.attempt
import ancic.karim.onlyheat.data.decodeSet
import ancic.karim.onlyheat.data.nowSeconds
import ancic.karim.onlyheat.data.savedAuthKey
import ancic.karim.onlyheat.res.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.russhwolf.settings.Settings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.compose.resources.getString

private const val AC_MINIMIZED = "ac.minimized2" // renamed so everyone starts minimized
private const val AC_AWAY = "away.acPairings" // under "away.": logout clears it with the rest of Away

/** AC state for the Rooms tab. Outlives tab switches like [HomeViewModel]. */
internal class AcViewModel(
    private val settings: Settings,
    private val key: String,
    private val acs: AcRepository,
    private val registerAc: suspend (LinkedAc) -> Boolean = acs::addToCloud,
) : ViewModel() {
    var linked by mutableStateOf(acs.linked(key))
        private set
    /** Room id -> state; null = didn't answer (away from home). No entry yet = still asking. */
    val states = mutableStateMapOf<String, AcState?>()
    var found by mutableStateOf<List<FoundAc>>(emptyList())
        private set
    var binding by mutableStateOf(false)
        private set
    var discovering by mutableStateOf(false)
        private set
    var lanScanSucceeded by mutableStateOf(false)
        private set
    /** The nearby Wi-Fi an AC can join (2.4 GHz, not an AC's own), strongest first; from the last [refresh]'s scan. */
    var homeWifi by mutableStateOf(emptyList<NearbyWifi>())
        private set
    private var discoveryEnabled = false
    private var scanWifi = false // from the last [refresh]
    /** The found card shrunk to one row. It can't be hidden: an unpaired AC stays on offer. */
    var minimized by mutableStateOf(settings.getBoolean(AC_MINIMIZED, true))
        private set
    var snackbar: SnackbarHostState? = null
    /** The room's AC; null without one. */
    fun room(roomId: String) = if (roomId in linked) AcView(states[roomId], roomId in states) else null
    /** Every paired AC's state, for the Rooms header. */
    val linkedStates get() = linked.keys.map { states[it] }
    private val pending = mutableMapOf<String, Job>()
    private val queued = mutableMapOf<String, AcChange>()
    private val revisions = mutableMapOf<String, Long>()
    private val awayRooms = mutableStateSetOf<String>()
    private val wifiSent = mutableMapOf<String, Long>() // MAC -> when it was given the home Wi-Fi (epoch seconds)
    private var lastReport: String? = null
    private var rescan = false // after a Wi-Fi send: the cached LAN scan may still hold the AC at its own Wi-Fi's address
    private val reading = Mutex() // the poll and a pull to refresh take turns, so an AC never gets two status requests at once
    /** Away or I'm back is switching this room's AC, so [set] ignores changes until it's done. */
    fun busy(roomId: String) = roomId in awayRooms

    private fun bump(id: String) {
        revisions[id] = (revisions[id] ?: 0L) + 1
    }

    private suspend fun updateFound(force: Boolean = false) {
        val fresh = force || rescan
        val nearby = acs.scan(fresh)
        if (fresh) rescan = false
        if (nearby.isNotEmpty()) lanScanSucceeded = true
        val taken = linked.values.map { it.protocol to it.mac }.toSet()
        val wifi = if (scanWifi) attempt { nearbyWifi() }.getOrDefault(emptyList()) else emptyList()
        val now = nowSeconds()
        // ponytail: neighbours' ACs drop into setup mode too, at -80 dBm and weaker; one being set up here is near.
        // Lower the cutoff if a reset AC across a large home gets missed. A paired one is in this home at any signal.
        val seen = wifi.mapNotNull { w ->
            // One sent the home Wi-Fi stays off the list until a scan sees its own Wi-Fi again after that.
            hotspotOf(w.ssid, w.bssid)?.takeIf {
                w.seenAt > (wifiSent[it.mac] ?: 0L) && (w.dbm >= -75 || (it.protocol to it.mac) in taken)
            }?.let { w to it }
        }
        val hotspots = seen.map { it.second }
        // Logged when which ACs are found changes, not every refresh (signal and age vary): why an AC card or the
        // Wi-Fi notice shows up.
        val report = "on the network: " + nearby.joinToString { "${it.mac} at ${it.host}" }.ifEmpty { "none" } +
            "; on its own Wi-Fi: " + seen.joinToString { (w) -> "${w.ssid} (${w.bssid})" }.ifEmpty { "none" }
        if (report != lastReport) {
            lastReport = report
            Log.d("ACs $report" + seen.joinToString("") { (w) -> "; ${w.bssid}: ${w.dbm} dBm, seen ${now - w.seenAt} s ago" })
        }
        homeWifi = wifi.homeWifiNetworks()
        // A paired AC that was reset needs its Wi-Fi again too. Already on its Wi-Fi: the scan's own entry comes first.
        found = (nearby + hotspots).distinctBy { it.protocol to it.mac }.filter { it.needsWifi || (it.protocol to it.mac) !in taken }
    }

    fun discover(requestAccess: suspend () -> Boolean) {
        if (discovering) return
        viewModelScope.launch {
            discovering = true
            try {
                if (requestAccess()) {
                    discoveryEnabled = true
                    updateFound(force = true)
                }
            } finally {
                discovering = false
            }
            if (found.isEmpty()) snackbar?.showSnackbar(getString(Res.string.ac_discovery_empty))
        }
    }

    /** [canScan] is null where access can't be checked. There, resume automatic scans after a user starts discovery.
     *  [scanWifi]: also look for reset ACs by their own Wi-Fi ([AcWifiAccess.active]). [forceScan]: skip the cached LAN scan.
     *  Returns true if registration failed. */
    suspend fun refresh(
        canScan: Boolean?, scanWifi: Boolean = false, forceScan: Boolean = false,
        read: suspend (LinkedAc) -> AcState = acs::status,
    ): Boolean {
        val onLan = mutableListOf<LinkedAc>() // answered at home: their keys are the modules' current ones
        reading.withLock { coroutineScope {
            this@AcViewModel.scanWifi = scanWifi
            if ((canScan ?: discoveryEnabled) && !binding && !discovering) launch { updateFound(force = forceScan) }
            linked.forEach { (id, ac) ->
                val revision = revisions[id]
                if (id in awayRooms || pending[id]?.isActive == true) return@forEach
                launch {
                    val state = attempt {
                        acs.withAc(key, id, ac.id) { unit -> read(unit).also { if (!unit.viaCloud) onLan += unit } }
                    }.getOrNull()
                    if (revisions[id] == revision) states[id] = state
                }
            }
        } }
        linked = acs.linked(key) // an address may have moved, or a reset AC was paired again (withAc)
        cloudUser = acs.cloudAccount()?.user // a refused token signs out
        // Missing from the account or under an old key (a reset, wherever it was paired again): register it. A failure
        // retries next refresh. ponytail: every refresh while it fails; back off if Gree ever minds.
        return cloudUser != null && addToCloud(onLan, reportFailure = false)
    }

    /** A pull to refresh: scans the LAN afresh, and finishes even if the screen that asked goes away. */
    fun refreshNow(canScan: Boolean?, scanWifi: Boolean) {
        viewModelScope.launch { refresh(canScan, scanWifi, forceScan = true) }
    }

    fun assign(ac: FoundAc, roomId: String) = viewModelScope.launch {
        if (binding) return@launch
        binding = true
        try {
            // A module that just joined the home Wi-Fi can skip a few seconds of replies: ask it again.
            val bound = attempt { acs.bind(ac) }.let { if (it.isFailure && ac.mac in wifiSent) attempt { acs.bind(ac) } else it }.getOrElse {
                Log.d("AC bind to ${ac.mac} at ${ac.host} failed")
                Log.w("AC bind failed", it)
                updateFound(force = true)
                launch { snackbar?.showSnackbar(getString(Res.string.ac_bind_failed)) }
                return@launch
            }
            if (savedAuthKey(settings) == key) {
                linked[roomId]?.let { old -> found += old.asFound() } // replaced: offer it again
                invalidate(roomId)
                acs.link(key, roomId, bound)
                linked = acs.linked(key)
                found = found.filterNot { it.protocol == bound.protocol && it.mac == bound.mac }
                val revision = revisions[roomId]
                val state = attempt { acs.status(bound) }.getOrNull()
                if (revisions[roomId] == revision) states[roomId] = state
                // Put it on the brand's account too, as its own app would have; a reset AC has a new key the account lacks.
                if (cloudUser != null) launch { addToCloud(listOf(bound), reportFailure = true) }
            }
        } finally {
            binding = false
        }
    }

    /** Gives a reset AC (on its own Wi-Fi) the home Wi-Fi. It shows up as found again once the phone is back home. */
    fun joinWifi(ac: FoundAc, ssid: String, password: String) = viewModelScope.launch {
        if (binding) return@launch
        binding = true
        val sent = try {
            attempt { acs.joinWifi(ac, ssid, password) }.onFailure { Log.w("AC Wi-Fi setup failed", it) }.isSuccess
        } finally {
            binding = false
        }
        if (sent) {
            Log.d("AC ${ac.mac}: sent the home Wi-Fi $ssid")
            wifiSent[ac.mac] = nowSeconds()
            rescan = true
            found -= ac
        }
        snackbar?.showSnackbar(getString(if (sent) Res.string.ac_wifi_sent else Res.string.ac_failed))
    }

    /** The Gree+ / EWPE Smart account that reaches the ACs away from home; null when signed out (or on iOS). */
    var cloudUser by mutableStateOf(acs.cloudAccount()?.user)
        private set
    var signingIn by mutableStateOf(false)
        private set
    val cloudAvailable get() = cloudSockets

    fun cloudSignIn(user: String, password: String) = viewModelScope.launch {
        if (signingIn) return@launch
        signingIn = true
        val ok = try {
            attempt { acs.cloudSignIn(user.trim(), password) }.onFailure { Log.w("Gree sign-in failed", it) }.isSuccess
        } finally {
            signingIn = false
        }
        cloudUser = acs.cloudAccount()?.user
        if (!ok) {
            snackbar?.showSnackbar(getString(Res.string.ac_cloud_failed))
            return@launch
        }
        // Refresh registers units that answer at home. Membership alone cannot tell whether a key update failed.
        val registrationFailed = refresh(canScan = false)
        if (cloudUser != null && (registrationFailed || linked.values.any { !acs.remote(it) })) {
            snackbar?.showSnackbar(getString(Res.string.ac_cloud_add_failed))
        }
    }

    private val adding = mutableMapOf<Pair<String?, String>, CompletableDeferred<Boolean>>()

    /** Puts [units] on the signed-in account under their keys where it lacks them; says when that's done. */
    private suspend fun addToCloud(units: Collection<LinkedAc>, reportFailure: Boolean): Boolean {
        var added = 0
        var failed = false
        for (ac in units) {
            val account = acs.cloudAccount() ?: break
            val registration = account.sessionId to ac.mac.lowercase()
            val inFlight = adding[registration]
            if (inFlight != null) {
                if (inFlight.await()) failed = true
                continue
            }
            val result = CompletableDeferred<Boolean>()
            adding[registration] = result
            var registrationFailed = false
            try {
                registrationFailed = attempt { registerAc(ac) }
                    .onSuccess { if (it) added++ }
                    .onFailure { Log.d("Adding ${ac.mac} to the cloud account failed"); Log.w("Adding an AC to the cloud account failed", it) }
                    .isFailure
                if (registrationFailed) failed = true
            } finally {
                adding.remove(registration)
                result.complete(registrationFailed)
            }
        }
        val message = if (failed && reportFailure) Res.string.ac_cloud_add_failed else if (added > 0) Res.string.ac_cloud_added else return failed
        viewModelScope.launch { snackbar?.showSnackbar(getString(message)) }
        return failed
    }

    fun cloudSignOut() {
        acs.cloudSignOut()
        cloudUser = null
    }

    fun minimize(on: Boolean) {
        minimized = on
        settings.putBoolean(AC_MINIMIZED, on)
    }

    fun unlink(roomId: String) {
        val ac = linked[roomId] ?: return
        invalidate(roomId)
        acs.link(key, roomId, null)
        linked = acs.linked(key)
        found = listOf(ac.asFound()) + found // offer it again right away, first
    }

    private fun invalidate(roomId: String) {
        bump(roomId)
        pending.remove(roomId)?.cancel()
        queued.remove(roomId)
        states.remove(roomId)
    }

    fun endSession() {
        viewModelScope.coroutineContext.cancelChildren()
        linked.keys.forEach(::invalidate)
        linked = emptyMap()
        found = emptyList()
        lastReport = null
        lanScanSucceeded = false
        discoveryEnabled = false
    }

    /** Runs in the floor's write scope so the commands can finish after the activity closes. */
    suspend fun setAway(
        away: Boolean,
        read: suspend (LinkedAc) -> AcState = acs::status,
        write: suspend (LinkedAc, AcChange, () -> Boolean) -> AcState? = { unit, change, current ->
            acs.apply(unit, change, current)
        },
    ): Set<String> {
        if (savedAuthKey(settings) != key) return emptySet()
        settings.remove("away.ac") // old snapshots stored room IDs, which cannot identify the original AC
        val saved = decodeSet(settings.getString(AC_AWAY, "")).toMutableSet()
        if (away) {
            saved.clear()
            settings.remove(AC_AWAY)
        }
        val failed = mutableSetOf<String>()
        coroutineScope {
            for ((room, ac) in acs.linked(key)) {
                if (!away && ac.id !in saved) continue
                awayRooms += room
                launch {
                    try {
                        pending[room]?.join()
                        bump(room)
                        val result = attempt {
                            acs.withAc(key, room, ac.id) { unit ->
                                val before = read(unit)
                                val change = AcChange(power = !away)
                                if (before.power == !away) before to false
                                else (write(unit, change) { acs.linked(key, room) == unit }
                                    ?: change.on(before)) to true
                            }
                        }
                        if (acs.linked(key, room)?.id != ac.id) return@launch
                        result.onSuccess { (state, changed) ->
                            states[room] = state
                            if (away && changed) {
                                saved += ac.id
                                settings.putString(AC_AWAY, saved.joinToString(","))
                            }
                        }.onFailure {
                            states[room] = (it as? AcUnreachable)?.actual
                            Log.w("AC change failed", it)
                            failed += room
                        }
                    } finally {
                        awayRooms -= room
                    }
                }
            }
        }
        // shortcut: return tries once, revisit if the UI offers an explicit retry for unreachable units.
        if (!away && savedAuthKey(settings) == key) settings.remove(AC_AWAY)
        linked = acs.linked(key)
        return failed
    }

    fun set(roomId: String, change: AcChange) {
        if (roomId in awayRooms) return
        val ac = linked[roomId] ?: return
        val previous = states[roomId] ?: return
        val state = change.on(previous)
        if (previous == state) return
        queued[roomId] = queued[roomId]?.plus(change) ?: change
        bump(roomId)
        states[roomId] = state
        if (pending[roomId]?.isActive == true) return
        pending[roomId] = viewModelScope.launch {
            var confirmed: AcState? = previous
            while (roomId in queued) {
                val revision = revisions[roomId]
                delay(500) // wait for the user to stop tapping
                if (revisions[roomId] != revision) continue
                val requested = queued.remove(roomId) ?: break
                val change = confirmed?.let { it.changeTo(requested.on(it)) } ?: requested
                confirmed = attempt {
                    acs.withAc(key, roomId, ac.id) { unit ->
                        acs.apply(unit, change) { acs.linked(key, roomId) == unit }
                            ?: confirmed?.let(change::on) ?: acs.status(unit)
                    }
                }.getOrElse {
                    Log.w("AC change failed", it)
                    viewModelScope.launch { snackbar?.showSnackbar(getString(Res.string.ac_failed)) }
                    if (it is AcUnreachable) it.actual
                    else attempt { acs.withAc(key, roomId, ac.id, acs::status) }.getOrNull()
                }
                if (revisions[roomId] == revision) states[roomId] = confirmed
            }
        }
    }
}
