package ancic.karim.onlyheat.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.russhwolf.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** How long the controller takes to apply a write, before reading it back. */
internal val SETTLE = 4.seconds

/** Week/month readings stored on this device: per room, outside, and the oldest saved day. */
internal class Stored(val seconds: Long, val rooms: Map<String, List<Point>>, val outside: List<Point>, val since: Long?)

/**
 * The heating data behind the UI, the widget and the worker: the TTO cloud ([HeatApi]), this device's
 * history ([ReadingDao]), and the session, away, boost, notice and alert state saved on this device (Watch.kt).
 * Callers pass the session's key, so work left over from an old login can't use a new one.
 */
class HeatRepository(private val api: HeatApi, private val history: ReadingDao, private val settings: Settings) {
    suspend fun login(pin: String) = api.login(pin)
    suspend fun home(key: String) = api.home(key)
    suspend fun weather(key: String) = api.weather(key)
    suspend fun last24h(key: String) = api.last24h(key)
    suspend fun setAll(key: String, target: Double) = api.setAll(key, target)
    suspend fun setTemp(key: String, roomId: String, target: Double?) = api.setTemp(key, roomId, target)

    /** Writes, then waits for the controller to apply it; read back after: the server says OK even when it ignores the value. */
    suspend fun setTempAndSettle(key: String, roomId: String, target: Double?) {
        api.setTemp(key, roomId, target)
        delay(SETTLE)
    }

    /** The room's last 24 h from the cloud, saved to the history on the way. */
    suspend fun roomLog(key: String, roomId: String) = api.roomLog(key, roomId).also { history.store(roomId, it) }

    suspend fun smart(key: String, roomId: String) = api.smart(key, roomId)

    /** Writes, then reads back, like temperatures. */
    suspend fun setSmart(key: String, roomId: String, on: Boolean, target: Double): Smart {
        api.setSmart(key, roomId, on, target)
        return api.smart(key, roomId)
    }

    suspend fun syncHistory(key: String, every: Duration = 6.hours) = syncHistory(api, history, key, settings, every)

    /** What this device has stored for [seconds] back, averaged per [bucket]. */
    internal suspend fun stored(key: String, ids: List<String>, seconds: Long, bucket: Long): Stored {
        val from = nowSeconds() - seconds
        return Stored(
            seconds,
            ids.associateWith { id -> history.averaged(id, from, bucket).map { it.point() } },
            history.averaged(outsideId(key, settings), from, bucket).map { it.point() },
            history.oldest(ids),
        )
    }

    // Every write through here bumps [revision], so Compose re-reads what changed: the app, the widget and the
    // worker share this one instance. Reads are cached until the next write; a write that bypasses the repository
    // (the free functions in Watch.kt and Away.kt are its implementation) shows only after the next one.
    private var revision by mutableIntStateOf(0)
    private fun changed() { revision++ }

    /** [read] once per [revision]: cheap enough for every recomposition, e.g. once per room in a list. */
    private inner class Cached<T>(private val read: () -> T) {
        private var cache: Pair<Int, T>? = null // one reference: a reader on another thread sees both or neither
        operator fun invoke(): T {
            val at = revision
            cache?.let { [r, v] -> if (r == at) return v }
            return read().also { cache = at to it }
        }
    }

    // ---------- Session ----------

    /** The logged-in session's key, or null when logged out. */
    val savedKey: String? get() = savedAuthKey(settings)

    /** Changes with every login, so a write started before a logout and new login doesn't report into the new one. */
    val noticeSession: String? get() = noticeSession(settings)

    /** [key] and [session] are still the ones logged in. */
    fun isCurrent(key: String, session: String?) = savedKey == key && noticeSession == session

    internal fun savePairing(pairing: Pairing) = savePairing(settings, pairing).also { changed() }

    private var sessionJob = SupervisorJob()

    /** For the session's work that must outlive its screen (a write the user leaves right after): cancelled at logout,
     *  so nothing an old login started keeps writing. Take it once per login; logout replaces it. */
    val sessionScope: CoroutineScope get() = CoroutineScope(sessionJob + Dispatchers.Main)

    /** Logout: forgets everything tied to [key]'s controller and stops its [sessionScope]. False when [key] already
     *  isn't the session. */
    internal fun clearSession(key: String): Boolean {
        val cleared = clearSession(settings, key)
        if (cleared) {
            sessionJob.cancel()
            sessionJob = SupervisorJob()
        }
        changed()
        return cleared
    }

    // ---------- Away, boosts, targets ----------

    /** Targets to restore on "I'm back", or null when not away. */
    private val awaySavedCache = Cached { awaySaved(settings) }
    internal var awaySaved: Map<String, Double?>?
        get() = awaySavedCache()
        set(value) { saveAway(settings, value); changed() }

    internal var awayTemp: Double
        get() = settings.getDouble(AWAY_TEMP, 16.0)
        set(value) { settings.putDouble(AWAY_TEMP, value); changed() }

    /** The "All rooms" stepper. */
    internal var allTarget: Double
        get() = settings.getDouble(ALL_TARGET, 21.0)
        set(value) { settings.putDouble(ALL_TARGET, value); changed() }

    /** What the room's switch turns it back on to: the last target it had. */
    internal fun lastTarget(roomId: String) = settings.getDouble(LAST_TARGET + roomId, 21.0)
    internal fun rememberTarget(roomId: String, t: Double) {
        if (settings.getDoubleOrNull(LAST_TARGET + roomId) != t) { settings.putDouble(LAST_TARGET + roomId, t); changed() }
    }

    private val boostsCache = Cached { loadBoosts(settings) }
    internal fun boosts() = boostsCache()
    internal fun putBoost(b: Boost) { putBoost(settings, b); changed() }
    internal fun removeBoost(roomId: String) { removeBoost(settings, roomId); changed() }

    // ---------- Notices ----------

    /** Rejected or failed temperature changes per room id, from the app or the widget. */
    private val writeNoticesCache = Cached { loadWriteNotices(settings) }
    internal fun writeNotices() = writeNoticesCache()
    fun saveWriteNotice(roomId: String, text: String?) {
        if (text == null && roomId !in writeNotices()) return // every stepper tap clears: skip the no-op
        saveWriteNotice(settings, roomId, text)
        changed()
    }
    private val operationNoticesCache = Cached { loadOperationNotices(settings) }
    internal fun operationNotices() = operationNoticesCache()
    internal fun saveOperationNotice(notice: OperationNotice, text: String?) { saveOperationNotice(settings, notice, text); changed() }

    /** Notices the user closed; forgotten once their condition is gone. */
    private val closedCache = Cached { decodeSet(settings.getString(CLOSED_NOTICES, "")) }
    internal var closedNotices: Set<String>
        get() = closedCache()
        set(value) { settings.putString(CLOSED_NOTICES, value.joinToString(",")); changed() }

    // ---------- Alerts ----------

    var alertsEnabled: Boolean
        get() = revision.let { alertsEnabled(settings) }
        set(value) { settings.putBoolean(ALERTS_ON, value); changed() }

    internal var coldLimit: Double
        get() = revision.let { coldSetting(settings) }
        set(value) { settings.putDouble(ALERTS_COLD, value); changed() }

    /** "Too warm above": also drives the AC tip and caps the AC's cooling. */
    internal var warmAbove: Double
        get() = revision.let { warmSetting(settings) }
        set(value) { settings.putDouble(ALERTS_WARM, value); changed() }

    internal fun isCold(room: Room) = revision.let { isCold(room, settings) }

    /** What the last background check saw. */
    internal fun watched() = loadWatch(settings)

    /** One background check: see [checkAlerts]. */
    suspend fun checkAlerts() = checkAlerts(this, settings).also { changed() }

    /** A firmware [AlertNote] was posted for [version]: don't offer it again. */
    fun markFirmwareNotified(version: String) { markFirmwareNotified(settings, version); changed() }

    // ---------- Tips ----------

    internal fun unseenTips(ids: List<String>) = unseenTips(settings, ids)
    internal fun markTipsSeen(ids: List<String>) { markTipsSeen(settings, ids); changed() }
    internal fun resetTips() { resetTips(settings); changed() }
}
