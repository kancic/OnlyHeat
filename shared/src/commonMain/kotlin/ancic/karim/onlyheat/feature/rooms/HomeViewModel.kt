package ancic.karim.onlyheat.feature.rooms

import ancic.karim.onlyheat.PlatformHooks
import ancic.karim.onlyheat.data.AuthExpired
import ancic.karim.onlyheat.data.ControllerRepository
import ancic.karim.onlyheat.data.HeatRepository
import ancic.karim.onlyheat.data.Log
import ancic.karim.onlyheat.data.SETTLE
import ancic.karim.onlyheat.data.Home
import ancic.karim.onlyheat.data.OperationNotice
import ancic.karim.onlyheat.data.Room
import ancic.karim.onlyheat.data.WINDOW_MAX_GAP
import ancic.karim.onlyheat.data.WatchState
import ancic.karim.onlyheat.data.Weather
import ancic.karim.onlyheat.data.attempt
import ancic.karim.onlyheat.data.fmt1
import ancic.karim.onlyheat.data.nowSeconds
import ancic.karim.onlyheat.data.comeBack
import ancic.karim.onlyheat.data.endExpiredBoosts
import ancic.karim.onlyheat.data.goAway
import ancic.karim.onlyheat.data.keptTargets
import ancic.karim.onlyheat.data.startBoost
import ancic.karim.onlyheat.data.stopBoost
import ancic.karim.onlyheat.res.*
import ancic.karim.onlyheat.ui.errorText
import ancic.karim.onlyheat.ui.keptMessage
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.compose.resources.getString
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.collectLatest

/**
 * Room state and writes; outlives tab switches, pushed screens and activity recreation.
 * The callbacks come from the current composition (they hold the activity), so [Main] re-assigns them
 * on every composition instead of the model keeping the first activity's.
 */
internal class HomeViewModel(
    private val repo: HeatRepository,
    private val controllers: ControllerRepository,
    private val hooks: PlatformHooks,
    private val key: String,
    private val weatherClock: TimeSource = TimeSource.Monotonic,
) : ViewModel() {
    // Writes must finish even if the user leaves right after tapping (Back within the 700 ms debounce), so not
    // viewModelScope, which is cancelled when the activity finishes: the session's, cancelled at logout.
    private val scope = repo.sessionScope
    val snackbar = SnackbarHostState()
    var visible: () -> Boolean = { true }
    var notificationsAllowed by mutableStateOf(hooks.notificationsAllowed())
        private set
    /** On resume: the permission dialog and the system settings pause the app. */
    fun recheckNotifications() { notificationsAllowed = hooks.notificationsAllowed() }
    fun openNotificationSettings() = hooks.openNotificationSettings()
    val alertsOn get() = repo.alertsEnabled // read on every composition: the switch is on another tab
    var onLoggedOut: () -> Unit = {}
    var away by mutableStateOf(repo.awaySaved != null)
    var awayBusy by mutableStateOf(false) // Away / I'm back writing; the cards switch once it's done
        private set
    var awayTemp by mutableStateOf(repo.awayTemp)
    val boosts get() = repo.boosts()
    var home by mutableStateOf<Home?>(null)
    var allTarget by mutableStateOf(repo.allTarget) // "All rooms" stepper
    var error by mutableStateOf<String?>(null)
    var refreshing by mutableStateOf(false)
    var weather by mutableStateOf<Weather?>(null) // AccuWeather from the cloud; a TS7 reading wins for the temperature
        private set
    val outside get() = home?.outdoorTemp ?: weather?.temp
    private val weatherLock = Mutex()
    private var weatherAt: TimeMark? = null
    private val pending = mutableMapOf<String, Job>() // debounced writes per room id
    private var allRevision = 0
    private val session = repo.noticeSession
    private fun sessionActive() = repo.isCurrent(key, session)
    /** The background check's state, for the window and not-warming notices; null when alerts are off or the
     *  last check is older than two of its runs (the phone may have kept the worker from running). */
    var watched by mutableStateOf<WatchState?>(null)
        private set
    val warmAbove get() = repo.warmAbove
    /** Room notice keys shown last time, so they clear half a degree past where they appeared (no flapping). */
    var shownIssues by mutableStateOf(emptySet<String>())
    /** Notices the user closed (Notices.kt); forgotten once their condition is gone. */
    val closed get() = repo.closedNotices

    /** Rejected or failed temperature changes per room id (Notices.kt); the widget adds them too. */
    val writeNotices get() = repo.writeNotices()
    private fun writeNotice(roomId: String, text: String?) {
        if (sessionActive()) repo.saveWriteNotice(roomId, text)
    }

    val operationNotices get() = repo.operationNotices()
    private fun operationNotice(notice: OperationNotice, text: String?) {
        if (sessionActive()) repo.saveOperationNotice(notice, text)
    }

    /** The controller's firmware changed (from, to), until closed here. */
    val firmwareChange get() = controllers.firmwareChange

    fun close(key: String) {
        when {
            key == "firmware" -> controllers.closeFirmwareChange()
            key.startsWith("write-") -> writeNotice(key.removePrefix("write-"), null)
            key.startsWith("operation-") -> operationNotice(OperationNotice.valueOf(key.removePrefix("operation-")), null)
            else -> repo.closedNotices = closed + key
        }
    }
    fun forgetClosed(active: Set<String>) {
        val kept = closed intersect active
        if (kept != closed) repo.closedNotices = kept
    }

    suspend fun load(readBackRoom: String? = null): Home? {
        if (!sessionActive()) return null
        // Also on failure: a phone offline for hours mustn't keep showing an old window warning.
        watched = if (repo.alertsEnabled) repo.watched().takeIf { nowSeconds() - it.lastAt <= WINDOW_MAX_GAP } else null
        val result = attempt { repo.home(key) }
        coroutineContext.ensureActive()
        if (!sessionActive()) return null
        val fresh = result.getOrElse {
            if (it is AuthExpired) onLoggedOut()
            error = errorText(it)
            return null
        }
        // Don't let a refresh overwrite a value the user is still adjusting.
        val local = home?.rooms?.associateBy { it.id }.orEmpty()
        home = fresh.copy(rooms = fresh.rooms.map { r ->
            if (r.id != readBackRoom && pending[r.id]?.isActive == true) r.copy(target = local[r.id]?.target) else r
        })
        error = null
        // Away and boost temperatures are temporary: don't make them what the switch restores.
        if (!awayBusy) fresh.rooms.filterNot { temporary(it.id) }
            .forEach { r -> r.target?.let { repo.rememberTarget(r.id, it) } }
        return fresh
    }

    suspend fun refreshOnResume() {
        syncOnResume()
        pollRooms()
    }

    /** While the Rooms tab is on screen and resumed: fresh at once, then a slow poll. */
    suspend fun keepRoomsFresh() {
        refreshOnResume()
        while (true) { delay(2.minutes); pollRooms() }
    }

    /** Another tab resumed: ended boosts and the away flag, and the rooms History needs (leaving Rooms may have
     *  cancelled their load). */
    suspend fun syncForOtherTabs() {
        syncOnResume()
        if (home == null) reloadRooms().join()
    }

    /** Ended boosts and the away flag: every tab needs them on resume, not only Rooms. */
    suspend fun syncOnResume() {
        restoreExpiredBoosts()
        if (!awayBusy) away = repo.awaySaved != null // goAway saves first, but shows away only once done
    }

    /** Away or a boost set this room's target: not what the room's switch restores. */
    private fun temporary(roomId: String) = away || boosts.any { it.room == roomId }

    private val restoreLock = Mutex()

    /** True when there is nothing left to retry: restored, or logged out. */
    private suspend fun restoreExpiredBoosts(): Boolean = restoreLock.withLock {
        val result = attempt { repo.endExpiredBoosts(key) }
        val expired = result.exceptionOrNull() is AuthExpired
        if (expired) onLoggedOut()
        result.isSuccess || expired
    }

    suspend fun watchBoostExpiry() {
        snapshotFlow { boosts.minOfOrNull { it.until } }.collectLatest { until ->
            if (until == null) return@collectLatest
            delay((until - nowSeconds()).coerceAtLeast(0).seconds)
            // Retry a few times, then wait for the next resume or worker run
            var tries = 0
            while (!restoreExpiredBoosts() && ++tries < 5) delay(1.minutes)
            refreshRooms()
        }
    }

    suspend fun pollRooms() {
        load()
        loadWeather(force = false)
    }

    suspend fun syncHistoryWhileStarted() {
        // Give the initial screen loads time to finish on the slow controller.
        delay(30.seconds)
        while (true) {
            val result = attempt { repo.syncHistory(key) }
            delay(if (result.isSuccess) 6.hours else 1.hours)
        }
    }

    // Share the weather limit across polling and resume, and discard an expired reading before retrying.
    private suspend fun loadWeather(force: Boolean) = weatherLock.withLock {
        val recent = weatherAt?.elapsedNow()?.let { it < 15.minutes } == true
        if (!force && recent) return@withLock
        if (!recent) weather = null
        weather = attempt { repo.weather(key) }
            .onFailure { Log.w("weather failed", it) }
            .getOrNull()
        weatherAt = weatherClock.markNow()
    }

    fun retryAway(updateAc: suspend () -> Set<String>) = goAway(repo.awayTemp, updateAc)

    /** Away: see [ancic.karim.onlyheat.data.goAway]. [updateAc] turns the ACs off and returns the rooms it couldn't. */
    fun goAway(target: Double = awayTemp, updateAc: suspend () -> Set<String>) = scope.launch {
        if (awayBusy || !sessionActive()) return@launch
        awayBusy = true
        val h = home ?: load()
        if (h == null) {
            awayBusy = false
            return@launch
        }
        operationNotice(OperationNotice.AwayFailed, null)
        val lowered = attempt { repo.goAway(key, session, h, target) }.getOrElse {
            operationNotice(OperationNotice.AwayFailed, errorText(it))
            load()
            awayBusy = false
            return@launch
        }
        operationNotice(OperationNotice.AcOn, null)
        reportAwayAc(updateAc(), h, goingAway = true)
        delay(SETTLE) // read back, like single rooms
        val fresh = load()
        if (!sessionActive()) return@launch
        val kept = keptTargets(fresh, lowered.associate { it.id to target })
        if (kept.isNotEmpty()) {
            operationNotice(OperationNotice.AwayKept, getString(Res.string.away_kept, kept.joinToString { it.name }))
        }
        awayTemp = target
        away = true; awayBusy = false
        if (fresh != null && kept.isEmpty()) snackbar.showSnackbar(getString(Res.string.away_set, fmt1(target)), duration = SnackbarDuration.Long)
    }

    /** "I'm back": see [ancic.karim.onlyheat.data.comeBack]. [updateAc] turns the ACs back on. */
    fun comeBack(updateAc: suspend () -> Set<String>) = scope.launch {
        val saved = repo.awaySaved ?: return@launch
        if (awayBusy || !sessionActive()) return@launch
        awayBusy = true
        operationNotice(OperationNotice.BackFailed, null)
        attempt { repo.comeBack(key, saved) }.onFailure {
            operationNotice(OperationNotice.BackFailed, errorText(it))
            load()
            awayBusy = false
            return@launch
        }
        reportAwayAc(updateAc(), home, goingAway = false)
        delay(SETTLE) // read back, like goAway
        val fresh = load()
        if (!sessionActive()) return@launch
        val kept = keptTargets(fresh, saved)
        if (fresh == null || kept.isNotEmpty()) {
            val text = if (kept.isNotEmpty()) getString(Res.string.back_kept, kept.joinToString { it.name })
                else error ?: getString(Res.string.failed)
            operationNotice(OperationNotice.BackFailed, text)
            awayBusy = false
            return@launch
        }
        repo.awaySaved = null
        operationNotice(OperationNotice.AwayKept, null)
        operationNotice(OperationNotice.AcOff, null)
        away = false; awayBusy = false
        snackbar.showSnackbar(getString(Res.string.back_done))
    }

    private suspend fun reportAwayAc(failed: Set<String>, home: Home?, goingAway: Boolean) {
        if (failed.isEmpty()) return
        val names = home?.rooms.orEmpty().associate { it.id to it.name }
        val rooms = failed.joinToString { names[it] ?: it }
        val notice = if (goingAway) OperationNotice.AcOff else OperationNotice.AcOn
        val message = if (goingAway) Res.string.away_ac_off_failed else Res.string.back_ac_on_failed
        operationNotice(notice, getString(message, rooms))
    }

    /** See [ancic.karim.onlyheat.data.startBoost]; [PlatformHooks.wakeAt] ends it on time even with the app closed. */
    fun boost(room: Room, minutes: Int) {
        val b = repo.startBoost(room, minutes)
        hooks.wakeAt?.invoke(b.until * 1000)
        setTarget(room, b.target)
    }

    fun stopBoost(room: Room) {
        val b = repo.stopBoost(room.id) ?: return
        setTarget(room, b.restore)
    }

    /** What the room's switch turns it back on to: the last target it had. */
    fun lastTarget(roomId: String) = repo.lastTarget(roomId)

    fun refresh() =
        scope.launch { refreshing = true; load(); refreshing = false; loadWeather(force = true) }

    private var roomsLoad: Job? = null

    /** History's rooms load and its Retry share one request; refreshing hides the last error meanwhile. */
    fun reloadRooms(): Job = roomsLoad?.takeIf { it.isActive } ?: scope.launch {
        refreshing = true
        try {
            if (load() == null && error == null) onLoggedOut() // the session ended elsewhere: don't spin forever
        } finally {
            refreshing = false
        }
    }.also { roomsLoad = it }

    fun refreshRooms() {
        // Give the cloud a moment to apply the change, or the reload brings back the old state.
        scope.launch { delay(2.seconds); load() }
    }

    fun setTarget(room: Room, target: Double?): Job? {
        if (!sessionActive()) return null
        home =
            home?.let { h -> h.copy(rooms = h.rooms.map { if (it.id == room.id) it.copy(target = target) else it }) }
        if (!temporary(room.id)) target?.let { repo.rememberTarget(room.id, it) }
        writeNotice(room.id, null) // a new try replaces what the last one left
        pending[room.id]?.cancel()
        val write = scope.launch {
            val job = coroutineContext.job
            try {
                delay(700) // wait for the user to stop tapping
                if (!sessionActive()) return@launch
                val result = attempt { repo.setTempAndSettle(key, room.id, target) }
                val kept = load(readBackRoom = room.id)?.rooms?.find { it.id == room.id }
                val failure = result.exceptionOrNull()
                val text = when {
                    failure != null -> "${room.name}: ${errorText(failure)}"
                    kept != null && kept.target != target -> keptMessage(kept)
                    else -> return@launch
                }
                if (pending[room.id] == job && sessionActive()) {
                    writeNotice(room.id, text)
                    if (!visible()) hooks.notify?.invoke(text)
                }
            } finally {
                if (pending[room.id] == job) pending.remove(room.id)
            }
        }
        pending[room.id] = write
        return write
    }

    fun setAll(t: Double) = scope.launch {
        if (!sessionActive()) return@launch
        val revision = ++allRevision
        val previousWarnings = repo.writeNotices()
        operationNotice(OperationNotice.AllFailed, null)
        repo.allTarget = t
        val result = attempt { repo.setAll(key, t) }
        val failure = result.exceptionOrNull()
        if (failure != null) {
            val text = errorText(failure)
            if (revision == allRevision) operationNotice(OperationNotice.AllFailed, text)
        } else delay(SETTLE) // give the controller time to apply the bulk set before clearing warnings
        val fresh = load()
        if (!sessionActive() || revision != allRevision || failure != null) return@launch
        val warnings = repo.writeNotices()
        fresh?.rooms.orEmpty().filter { r ->
            r.target == t && r.id !in pending && r.id in previousWarnings && previousWarnings[r.id] == warnings[r.id]
        }.forEach { repo.saveWriteNotice(it.id, null) }
        snackbar.showSnackbar(getString(Res.string.all_set, fmt1(t)))
    }
}

/** The AC card's "Turn heating off": a scheduled room can't be switched by hand, so explain why ([onLocked]). */
internal fun HomeViewModel.heatingOff(room: Room, onLocked: () -> Unit) {
    if (room.schedule) onLocked() else setTarget(room, null)
}
