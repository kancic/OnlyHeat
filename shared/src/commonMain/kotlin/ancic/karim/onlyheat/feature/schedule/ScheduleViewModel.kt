package ancic.karim.onlyheat.feature.schedule

import ancic.karim.onlyheat.data.ControllerRepository
import ancic.karim.onlyheat.data.HOTSPOT
import ancic.karim.onlyheat.data.Schedule
import ancic.karim.onlyheat.data.ScheduleEntry
import ancic.karim.onlyheat.data.WrongDashboardPin
import ancic.karim.onlyheat.data.attempt
import ancic.karim.onlyheat.res.Res
import ancic.karim.onlyheat.res.local_permission_denied
import ancic.karim.onlyheat.ui.LanControllerPicker
import ancic.karim.onlyheat.ui.errorText
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import org.jetbrains.compose.resources.getString

internal sealed interface Load {
    data object Busy : Load
    data object NeedPin : Load
    data class Failed(val message: String) : Load
    data object Ready : Load
}

/**
 * What the schedule editor shows, including unsaved edits, so a theme or language change keeps them.
 * Loading and saving run in the screen's scope (they need its permission prompt and controller picker),
 * so leaving the screen cancels them.
 */
internal class ScheduleViewModel(private val controllers: ControllerRepository) : ViewModel() {
    var host = HOTSPOT // set by the screen: it changes once the cloud reports the controller's address
    val pin get() = controllers.pin
    var state by mutableStateOf<Load>(Load.Busy)
        private set
    var rooms by mutableStateOf(emptyList<Pair<String, String>>())
        private set
    var saved by mutableStateOf(emptyList<ScheduleEntry>())
        private set
    val entries = mutableStateListOf<ScheduleEntry>()
    var wrongPin by mutableStateOf(false)
        private set
    private var needsRefresh = false
    val needsLoad get() = state != Load.Ready || needsRefresh

    fun enterPin(value: String) {
        controllers.setPin(value)
        wrongPin = false
    }

    private fun clearWrongPin() { // the repository already forgot it
        wrongPin = true
        state = Load.NeedPin
    }

    /** false: the user cancelled the controller picker, so the screen should close. */
    suspend fun load(requestLocalNetwork: suspend () -> Boolean, picker: LanControllerPicker): Boolean {
        // The controller was just reached: no need to look for it again. A PIN saved elsewhere (Settings) ends the prompt.
        if (wrongPin) {
            if (pin == null) { state = Load.NeedPin; return true }
            wrongPin = false
        }
        state = Load.Busy
        if (!requestLocalNetwork()) { state = Load.Failed(getString(Res.string.local_permission_denied)); return true }
        if (pin == null) {
            // The controller first, then its PIN.
            val found = attempt { picker.find(host) }.getOrElse { state = Load.Failed(errorText(it)); return true }
            if (found == null) return false
            state = Load.NeedPin
            return true
        }
        attempt { showSchedule(controllers.schedule(host) { picker.ask() }) }.onFailure {
            if (it is WrongDashboardPin) clearWrongPin() else state = Load.Failed(errorText(it))
        }
        return true
    }

    fun showSchedule(schedule: Schedule, keepEdits: Boolean = needsRefresh || entries.toList() != saved) {
        rooms = schedule.rooms
        saved = schedule.entries
        if (!keepEdits) {
            entries.clear()
            entries.addAll(schedule.entries)
        }
        needsRefresh = false
        state = Load.Ready
    }

    suspend fun save(picker: LanControllerPicker): Result<Unit> =
        save { controllers.saveSchedule(host, it) { picker.ask() } }
            .onFailure { if (it is WrongDashboardPin) clearWrongPin() }

    suspend fun save(store: suspend (List<ScheduleEntry>) -> Schedule?): Result<Unit> {
        needsRefresh = true
        val sent = entries.toList()
        return attempt {
            val schedule = store(sent)
            if (schedule != null) showSchedule(schedule, keepEdits = false)
            else saved = sent // stored, but the read-back failed
        }.also { needsRefresh = false } // attempt rethrows cancellation, leaving the refresh pending
    }
}
