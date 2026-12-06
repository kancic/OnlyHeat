package ancic.karim.onlyheat.data

import com.russhwolf.settings.Settings
import kotlin.uuid.Uuid

// A temperature change the controller ignored or that failed, per room, from the app or the widget. Kept in
// settings so it waits for the user without the notification permission; gone when closed or the room is changed.
private const val WRITE_NOTICE = "notice.write."
private const val OPERATION_NOTICE = "notice.operation."
private const val NOTICE_SESSION = "noticeSession"
internal const val CLOSED_NOTICES = "notices.closed" // kept through logout: forgotten once their condition is gone
private const val TIP = "tip." // first-time tips seen, kept through logout

internal enum class OperationNotice { AwayFailed, BackFailed, AwayKept, AcOff, AcOn, AllFailed }

internal fun noticeSession(settings: Settings) = settings.getStringOrNull(NOTICE_SESSION)

internal fun startNoticeSession(settings: Settings) {
    clearSessionNotices(settings)
    settings.putString(NOTICE_SESSION, Uuid.random().toString())
}

internal fun clearSessionNotices(settings: Settings) {
    settings.remove(NOTICE_SESSION)
    settings.keys.filter { it.startsWith(WRITE_NOTICE) || it.startsWith(OPERATION_NOTICE) }.forEach(settings::remove)
}

internal fun saveWriteNotice(settings: Settings, roomId: String, text: String?) =
    if (text == null) settings.remove(WRITE_NOTICE + roomId) else settings.putString(WRITE_NOTICE + roomId, text)

internal fun loadWriteNotices(settings: Settings): Map<String, String> =
    settings.keys.filter { it.startsWith(WRITE_NOTICE) }.associate { it.removePrefix(WRITE_NOTICE) to settings.getString(it, "") }

internal fun saveOperationNotice(settings: Settings, notice: OperationNotice, text: String?) {
    val key = OPERATION_NOTICE + notice.name
    if (text == null) settings.remove(key) else settings.putString(key, text)
}

internal fun loadOperationNotices(settings: Settings) = OperationNotice.entries.mapNotNull { notice ->
    settings.getStringOrNull(OPERATION_NOTICE + notice.name)?.let { notice to it }
}.toMap()

/** The tip pages in [ids] not shown yet, in order. */
internal fun unseenTips(s: Settings, ids: List<String>) = ids.filterNot { s.getBoolean(TIP + it, false) }

internal fun markTipsSeen(s: Settings, ids: List<String>) = ids.forEach { s.putBoolean(TIP + it, true) }

/** Shows the tour again the next time the Rooms tab opens. */
internal fun resetTips(s: Settings) = s.keys.filter { it.startsWith(TIP) }.forEach(s::remove)
