package ancic.karim.onlyheat.data

import ancic.karim.onlyheat.ac.clearAcSession
import com.russhwolf.settings.Settings
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.statement.bodyAsText
import io.ktor.util.sha256
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.io.encoding.Base64


// Reverse-engineered from TTO Advance 1.0.3 (com.thermotechnik.ttoadvanceapp).
// Cloud-only: every call is a multipart POST, every reply is {"status":"OK"|"ERROR","message":...}.
private const val BASE = "https://api.smart-heating.co/api-remote"

data class Room(
    val id: String,
    val name: String,
    val current: Double?,
    val target: Double?, // null = room switched off
    val humidity: Double?,
    val heating: Boolean, // valve open right now
    val smart: Boolean,
    val schedule: Boolean, // controller follows its own schedule and ignores manual setpoints
    val cooling: Boolean = false,
)

data class Home(
    val rooms: List<Room>, val outdoorTemp: Double?, val outdoorHum: Double?, val device: String?,
    val ip: String?, // the controller on its own Wi-Fi, e.g. 192.168.42.1
)

/** The server answered with status ERROR; [message] is the server's (English-only) text. */
open class ApiException(message: String) : Exception(message)

/** The saved auth key no longer works; the user has to log in again. */
class AuthExpired : ApiException(AUTH_EXPIRED)

private const val AUTH_EXPIRED = "Invalid authentication key" // exact server text (we always send lang=en)

// The key is missing (first) or no longer belongs to a device, e.g. after the API PIN was regenerated (second).
private val LOGGED_OUT = setOf(AUTH_EXPIRED, "No device found for requested authentication key")

internal fun apiError(message: String?) = if (message in LOGGED_OUT) AuthExpired() else ApiException(message ?: "Server error")

/** The saved session, or null when logged out. */
internal const val AUTH_KEY = "authKey"

internal fun savedAuthKey(s: Settings): String? = s.getStringOrNull(AUTH_KEY)

data class Pairing(val key: String, val serial: String?)

internal fun fingerprint(value: String) = Base64.UrlSafe.encode(sha256(value.encodeToByteArray()))

internal fun controllerSerialSetting(key: String) = "controllerSerial.${fingerprint(key)}"

internal fun savePairing(s: Settings, pairing: Pairing) {
    startNoticeSession(s)
    val setting = controllerSerialSetting(pairing.key)
    if (pairing.serial == null) s.remove(setting) else s.putString(setting, pairing.serial)
    s.putString(AUTH_KEY, pairing.key)
}

/**
 * Clear controller state before allowing the next login. Ignore logout callbacks from an old session.
 * Each part clears the keys it owns, next to where they are defined: a new per-session key goes there too.
 */
internal fun clearSession(s: Settings, key: String): Boolean {
    if (savedAuthKey(s) != key) return false
    s.clearControllerSession()
    s.remove(controllerSerialSetting(key))
    clearAwaySession(s)
    clearWatch(s)
    s.remove(AUTH_KEY)
    clearSessionNotices(s)
    s.clearAcSession()
    return true
}

/** No usable reply after retries (network down, timeouts, empty/garbled bodies). */
class ServerUnreachable(cause: Throwable?) : Exception(cause)

class HeatApi(private val http: HttpClient = HttpClient { install(HttpTimeout) { requestTimeoutMillis = 15_000 }; logHttp() }) {

    // The server relays each call to the controller and sometimes replies with an empty/non-JSON
    // body (seen right after a write). All calls set absolute values, so retrying is safe.
    private suspend inline fun <reified T> call(path: String, vararg params: Pair<String, String>): T =
        json.decodeFromJsonElement<T>(callJson(path, *params))

    private suspend fun callJson(path: String, vararg params: Pair<String, String>): JsonElement {
        var last: Exception? = null
        repeat(3) { attempt ->
            if (attempt > 0) delay(1500L * attempt)
            try {
                val body = http.submitFormWithBinaryData(BASE + path, formData {
                    params.forEach { [k, v] -> append(k, v) }
                    append("lang", "en")
                }).bodyAsText().let(json::parseToJsonElement)
                val status = json.decodeFromJsonElement<Status>(body)
                if (status.status != "OK") throw apiError(status.message)
                return body
            } catch (e: ApiException) {
                throw e // a real answer from the server, retrying won't change it
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.d("$path attempt ${attempt + 1}/3 failed: $e")
                last = e
            }
        }
        Log.w("$path gave up after 3 attempts", last)
        throw ServerUnreachable(last)
    }

    /** Exchanges the device PIN for an auth key. */
    suspend fun login(pin: String): Pairing {
        val reply = call<KeyReply>("/getKey", "pin" to pin)
        return Pairing(reply.authKey ?: throw ApiException("No auth key in reply"), reply.serial)
    }

    suspend fun home(key: String): Home = parseHome(call<HomeReply>("/getRooms", "authKey" to key, "detailed" to "false"))

    suspend fun setTemp(key: String, roomId: String, target: Double?) {
        call<Status>("/setRoomTemp", "authKey" to key, "roomID" to roomId, "tempTarget" to fmt(target))
    }

    suspend fun setAll(key: String, target: Double) {
        call<Status>("/setRoomTemp4All", "authKey" to key, "tempTarget" to fmt(target))
    }

    /** ~25 h of readings at 5-minute intervals, oldest first. */
    suspend fun roomLog(key: String, roomId: String): List<Point> =
        call<RoomLogReply>("/getRoomLog", "authKey" to key, "roomID" to roomId).singleLogs.map(::parsePoint)

    /** Hourly history plus the controller's prediction for the rest of today, per room. */
    suspend fun last24h(key: String): List<DaySummary> =
        call<SmartLogsReply>("/getSmartRoomLogsLast24h", "authKey" to key).smartLogs.map(::parseDay)

    /** AccuWeather's current conditions for the controller's location (works since firmware 1.0.9.2.0). */
    suspend fun weather(key: String): Weather = parseWeather(call<ForecastReply>("/getSmartForecast", "authKey" to key))

    suspend fun smart(key: String, roomId: String): Smart {
        val o = call<SmartReply>("/getRoomSmart", "authKey" to key, "roomID" to roomId)
        return Smart(o.isSmart.bool(), o.smartTarget.num()) // smartTarget is `false` when off
    }

    suspend fun setSmart(key: String, roomId: String, on: Boolean, target: Double) {
        val p = mutableListOf("authKey" to key, "roomID" to roomId, "isSmart" to if (on) "1" else "0")
        if (on) p += "smartTarget" to fmt(target) // the original app only sends it when enabling
        call<Status>("/setRoomSmart", *p.toTypedArray())
    }
}

data class Point(
    val time: Long, val current: Double?, val target: Double?,
    val outside: Double? = null, // only in the 24 h call: AccuWeather, or the TS7 sensor
)

data class DaySummary(
    val roomId: String, val name: String,
    val points: List<Point>,
    val forecast: List<Point> = emptyList(), // the controller's hourly prediction for the next hours
)

data class Smart(val on: Boolean, val target: Double?)

// Lenient on purpose (Loose): the server mixes strings, numbers, booleans and nulls for the same kinds of values.
@Serializable internal class Status(val status: Loose = null, val message: Loose = null)
@Serializable internal class KeyReply(val authKey: Loose = null, val serial: Loose = null)
@Serializable internal class LogEntry(
    val dateTime: Loose = null, val currentTemp: Loose = null, val targetTemp: Loose = null, val outsideTemp: Loose = null,
    val predictedCurrentTemp: Loose = null, val predictedTargetTemp: Loose = null, val predictedOutsideTemp: Loose = null,
)
@Serializable internal class RoomLogReply(val singleLogs: Objects<LogEntry> = emptyList())
@Serializable internal class DayLog(val roomID: Loose = null, val roomName: Loose = null, val logs: Objects<JsonObject> = emptyList()) // JsonObject: parseDay looks at which keys are sent
@Serializable internal class SmartLogsReply(val smartLogs: Objects<DayLog> = emptyList())
@Serializable internal class SmartReply(val isSmart: Loose = null, val smartTarget: Loose = null)
@Serializable internal class ForecastEntry(val id: Loose = null, val image: Loose = null, val temperature: Loose = null)
@Serializable internal class ForecastReply(val dasboardForecast: Objects<ForecastEntry> = emptyList()) // the server's spelling
@Serializable internal class RoomEntry(
    val id: Loose = null, val title: Loose = null, val currentTemp: Loose = null, val targetTemp: Loose = null,
    val currentHum: Loose = null, val isWorking: Loose = null, val isSmart: Loose = null, val isSchedule: Loose = null,
    val isHeating: Loose = null,
)
@Serializable internal class HomeReply(
    val rooms: Objects<RoomEntry> = emptyList(), val s7Temp: Loose = null, val s7Hum: Loose = null,
    val globalDeviceName: Loose = null, val globalIpAddress: Loose = null,
)

internal fun parsePoint(o: LogEntry) = Point(
    time = o.dateTime.num()?.toLong() ?: 0,
    current = o.currentTemp.num(),
    target = o.targetTemp.num(),
    outside = o.outsideTemp.num(),
)

internal fun parseDay(o: DayLog): DaySummary {
    // A prediction sends predictedCurrentTemp, even blank; older firmware only a predictedOutsideTemp.
    val logs = o.logs.map { it to json.decodeFromJsonElement<LogEntry>(it) }
    val [predictedLogs, observedLogs] = logs.partition { [raw, log] -> "predictedCurrentTemp" in raw || log.predictedOutsideTemp.num() != null }
    val predicted = predictedLogs.map { it.second }
    val points = observedLogs.map { parsePoint(it.second) }
    // Flat on firmware 1.0.7.0.8; a real prediction since 1.0.9.2.0 (AccuWeather works again).
    val forecast = predicted.map {
        Point(it.dateTime.num()?.toLong() ?: 0, it.predictedCurrentTemp.num(), it.predictedTargetTemp.num(), it.predictedOutsideTemp.num())
    }
    // ponytail: without AccuWeather or a TS7 (firmware 1.0.7.0.8) every outside value is 0; a real day of exactly
    // 0° all day would be hidden too.
    val noOutside = (points + forecast).all { it.outside == null || it.outside == 0.0 }
    fun List<Point>.clean() = if (noOutside) map { it.copy(outside = null) } else this
    return DaySummary(o.roomID ?: "", o.roomName ?: "Room", points.clean(), forecast.clean())
}

data class Weather(val temp: Double?, val emoji: String?)

// "daily" is Current Conditions; today, tomorrow and three more days follow. "dasboard" is the server's spelling.
internal fun parseWeather(o: ForecastReply): Weather {
    val now = o.dasboardForecast.find { it.id == "daily" } ?: return Weather(null, null)
    val icon = Regex("""icons/(\d+)""").find(now.image.orEmpty())?.groupValues?.get(1)?.toInt()
    return Weather(now.temperature.num(), icon?.let(::weatherEmoji))
}

// Same as JS number -> string: 21.0 -> "21", 21.5 -> "21.5", off -> "".
internal fun fmt(t: Double?) = when {
    t == null -> ""
    t % 1.0 == 0.0 -> t.toLong().toString()
    else -> t.toString()
}

internal fun parseHome(root: HomeReply): Home {
    val rooms = root.rooms.map { r ->
        val id = r.id ?: ""
        Room(
            id = id,
            name = r.title ?: "Room $id",
            current = r.currentTemp.num(),
            target = r.targetTemp.num(),
            humidity = r.currentHum.num(),
            heating = r.isWorking.bool(),
            smart = r.isSmart.bool(),
            schedule = r.isSchedule.bool(),
            cooling = r.isHeating == "cooling",
        )
    }
    return Home(rooms, root.s7Temp.num(), root.s7Hum.num(), root.globalDeviceName, root.globalIpAddress)
}

fun fmt1(t: Double): String {
    val tenths = kotlin.math.round(t * 10).toLong()
    val a = kotlin.math.abs(tenths)
    return (if (tenths < 0) "-" else "") + "${a / 10}.${a % 10}"
}

/** A temperature with one decimal and the degree sign, e.g. 21.5°. */
fun deg(t: Double) = "${fmt1(t)}°"
