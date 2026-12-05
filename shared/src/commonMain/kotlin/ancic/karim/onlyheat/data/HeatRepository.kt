package ancic.karim.onlyheat.data

import com.russhwolf.settings.Settings
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** How long the controller takes to apply a write, before reading it back. */
internal val SETTLE = 4.seconds

/** Week/month readings stored on this device: per room, outside, and the oldest saved day. */
internal class Stored(val seconds: Long, val rooms: Map<String, List<Point>>, val outside: List<Point>, val since: Long?)

/**
 * The heating data behind the UI, the widget and the worker: the TTO cloud ([HeatApi]) and this device's
 * history ([ReadingDao]). Callers pass the session's key, so work left over from an old login can't use a new one.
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
}
