package ancic.karim.onlyheat.ac

import ancic.karim.onlyheat.data.decodeSet
import ancic.karim.onlyheat.data.savedAuthKey
import com.russhwolf.settings.Settings

/**
 * The ACs behind the UI and the AC tip: each brand's LAN protocol ([AcProtocol]), its cloud account, and the room
 * pairings and AC preferences saved on this device. Callers pass the session's key, as with [ancic.karim.onlyheat.data.HeatRepository].
 */
class AcRepository(private val settings: Settings) {
    internal suspend fun scan(force: Boolean = false) = scanAcs(force)
    internal suspend fun bind(ac: FoundAc) = ac.bind()
    internal suspend fun joinWifi(ac: FoundAc, ssid: String, password: String) = ac.joinWifi(ssid, password)
    internal suspend fun status(ac: LinkedAc) = ac.status()
    internal suspend fun apply(ac: LinkedAc, change: AcChange, isCurrent: () -> Boolean) = ac.apply(change, isCurrent)

    internal fun linked(key: String) = settings.linkedAcs(key)
    internal fun linked(key: String, roomId: String) = settings.linkedAc(key, roomId)
    internal fun link(key: String, roomId: String, ac: LinkedAc?) = settings.linkAc(key, roomId, ac)

    /** Runs [block] on the room's AC wherever it answers now: see [Settings.withAc]. */
    internal suspend fun <T> withAc(key: String, roomId: String, linkId: String, block: suspend (LinkedAc) -> T) =
        settings.withAc(key, roomId, linkId, block = block)

    internal fun cloudAccount() = greeAccount(settings)
    internal suspend fun cloudSignIn(user: String, password: String) = greeSignIn(settings, user, password)
    internal fun cloudSignOut() = greeSignOut(settings)
    internal fun remote(ac: LinkedAc) = ac.remote()
    internal suspend fun addToCloud(ac: LinkedAc) = ac.addToCloud()

    /** The AC tip's "Turn on": see [coolRooms]. */
    suspend fun coolRooms(linkIds: List<String>) = coolRooms(settings, linkIds)

    /** [key] is still the logged-in session. */
    internal fun isCurrent(key: String) = savedAuthKey(settings) == key

    /** The found card shrunk to one row. */
    internal var minimized: Boolean
        get() = settings.getBoolean(AC_MINIMIZED, true)
        set(value) = settings.putBoolean(AC_MINIMIZED, value)

    /** The pairing ids Away turned off; empty clears it. */
    internal var awayPairings: Set<String>
        get() {
            settings.remove("away.ac") // old snapshots stored room IDs, which cannot identify the original AC
            return decodeSet(settings.getString(AC_AWAY, ""))
        }
        set(value) = if (value.isEmpty()) settings.remove(AC_AWAY) else settings.putString(AC_AWAY, value.joinToString(","))
}

private const val AC_MINIMIZED = "ac.minimized2" // renamed so everyone starts minimized
