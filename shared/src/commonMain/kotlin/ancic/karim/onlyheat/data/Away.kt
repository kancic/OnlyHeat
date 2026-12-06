package ancic.karim.onlyheat.data

import com.russhwolf.settings.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

// Away / I'm back and room boosts: targets that are only temporary and must go back to what the user had.
// What they save lives in Settings (Watch.kt), so the widget and the worker see it; the UI keeps only its busy
// flags, notices and messages. Ending boosts that ran out is [endExpiredBoosts], shared with the worker.

/** The controller's target range. */
const val MIN_T = 5.0
const val MAX_T = 30.0

/**
 * Lowers every heated room of [home] to [target], first saving what each had (a boost's restore value, not its
 * boosted target) so a crash mid-way can still come back. Returns the rooms lowered; rooms that are off stay off.
 * A failed write undoes what was lowered and forgets the saved targets, so Away can simply be retried, then throws.
 * Cancelled (logout) part-way, it undoes too: logout forgets the saved targets, so nothing could bring them back later.
 */
internal suspend fun HeatRepository.goAway(key: String, session: String?, home: Home, target: Double): List<Room> {
    awayTemp = target
    val boosted = boosts().associateBy { it.room }
    val saved = home.rooms.associate { it.id to (boosted[it.id]?.restore ?: it.target) }
    awaySaved = saved
    boosted.keys.forEach { removeBoost(it) }
    val heated = home.rooms.filter { saved[it.id] != null }
    val lowered = mutableListOf<Room>()
    try {
        heated.forEach { lowered += it; setTemp(key, it.id, target) }
    } catch (e: Exception) { // cancellation too
        // The failed room's write was rejected; a cancelled one may still have landed, so it's undone too.
        val undo = if (e is CancellationException) lowered else lowered.dropLast(1)
        withContext(NonCancellable) {
            runCatching { undo.forEach { setTemp(key, it.id, saved[it.id]) } } // else the thrown error covers it
        }
        if (isCurrent(key, session)) awaySaved = null
        throw e
    }
    return heated
}

/** "I'm back": puts every room back to what it had before [goAway]. Throws on a failed write; [saved] stays for a retry.
 *  Finishes even if logout cancels it meanwhile: logout forgets [saved], so the rooms not yet restored never would be. */
internal suspend fun HeatRepository.comeBack(key: String, saved: Map<String, Double?>) = withContext(NonCancellable) {
    saved.forEach { [id, t] -> if (t != null) setTemp(key, id, t) }
}

/** The rooms [fresh] shows at another target than [wanted] (room id -> target; null = not written): the controller kept its own. */
internal fun keptTargets(fresh: Home?, wanted: Map<String, Double?>): List<Room> =
    fresh?.rooms.orEmpty().filter { r -> wanted[r.id]?.let { it != r.target } == true }

/** +2° on top of the room's own target for [minutes], then back; a second boost just extends it. Saved; write its target. */
internal fun HeatRepository.startBoost(room: Room, minutes: Int): Boost {
    val existing = boosts().find { it.room == room.id }
    val restore = if (existing != null) existing.restore else room.target // null restore = was off, keep it
    val target = ((restore ?: lastTarget(room.id)) + 2).coerceAtMost(MAX_T)
    return Boost(room.id, nowSeconds() + minutes * 60L, target, restore).also { putBoost(it) }
}

/** Ends [roomId]'s boost and returns it (write its [Boost.restore]); null without one. */
internal fun HeatRepository.stopBoost(roomId: String): Boost? =
    boosts().find { it.room == roomId }?.also { removeBoost(roomId) }

// ---------- Saved in Settings ----------

private fun Double?.enc() = this?.let(::fmt) ?: "off"
private fun String.dec(): Double? = if (this == "off") null else toDoubleOrNull()

internal const val AWAY_TEMP = "away.temp"
internal const val ALL_TARGET = "allTarget"
internal const val LAST_TARGET = "lastTarget."

/** Targets to restore on "I'm back", or null when not away. */
internal fun awaySaved(s: Settings): Map<String, Double?>? = s.getStringOrNull("away.saved")?.let { v ->
    decodeMap(v).mapValues { it.value.dec() }
}

/** Logout: the away state, boosts and remembered targets all belong to the controller just unpaired. */
internal fun clearAwaySession(s: Settings) {
    s.remove(AWAY_TEMP)
    s.remove("away.saved")
    s.remove(ALL_TARGET)
    s.keys.filter { it.startsWith("boost.") || it.startsWith(LAST_TARGET) }.forEach(s::remove)
}

internal fun saveAway(s: Settings, saved: Map<String, Double?>?) {
    if (saved == null) s.remove("away.saved")
    else s.putString("away.saved", encodeMap(saved) { it.enc() })
}

// ---------- Boost ----------

/** [room] runs at [target] until [until] (epoch seconds), then goes back to [restore] (null = off). */
data class Boost(val room: String, val until: Long, val target: Double, val restore: Double?)

internal fun loadBoosts(s: Settings): List<Boost> = s.keys.filter { it.startsWith("boost.") }.mapNotNull { k ->
    val p = s.getStringOrNull(k)?.split('|') ?: return@mapNotNull null
    if (p.size != 3) return@mapNotNull null
    Boost(k.removePrefix("boost."), p[0].toLongOrNull() ?: return@mapNotNull null, p[1].toDoubleOrNull() ?: return@mapNotNull null, p[2].dec())
}

internal fun putBoost(s: Settings, b: Boost) = s.putString("boost.${b.room}", "${b.until}|${fmt(b.target)}|${b.restore.enc()}")
internal fun removeBoost(s: Settings, room: String) = s.remove("boost.$room")

/**
 * Ends boosts whose time is up: restores the old target, unless the user changed the target meanwhile.
 * Null [key] (logged out) does nothing. Safe to call from the app or Android worker. Throws if the cloud can't be reached, so callers retry.
 */
suspend fun HeatRepository.endExpiredBoosts(key: String? = savedKey) {
    key ?: return
    val due = boosts().filter { it.until <= nowSeconds() }
    if (due.isEmpty()) return
    val rooms = home(key).rooms.associateBy { it.id }
    // The app may extend or stop a boost while this runs: only touch the one that was loaded.
    fun unchanged(b: Boost) = boosts().find { it.room == b.room } == b
    for (b in due) {
        if (!unchanged(b)) continue
        if (rooms[b.room]?.target == b.target) setTemp(key, b.room, b.restore)
        if (unchanged(b)) removeBoost(b.room)
    }
}
