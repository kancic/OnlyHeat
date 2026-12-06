package ancic.karim.onlyheat.feature.room

import ancic.karim.onlyheat.data.ControllerRepository
import ancic.karim.onlyheat.data.HeatRepository
import ancic.karim.onlyheat.data.Point
import ancic.karim.onlyheat.data.Room
import ancic.karim.onlyheat.data.Smart
import ancic.karim.onlyheat.data.attempt
import ancic.karim.onlyheat.data.hasThermalIntelligence
import ancic.karim.onlyheat.ui.errorText
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** One room screen's chart and smart-heating state, kept across recreation (theme, language, rotation). */
internal class RoomViewModel(
    private val repo: HeatRepository, private val controllers: ControllerRepository,
    private val key: String, private val roomId: String,
) : ViewModel() {
    fun isCold(room: Room) = repo.isCold(room)
    val thermalIntelligence get() = hasThermalIntelligence(controllers.firmware)

    var log by mutableStateOf<List<Point>?>(null)
        private set
    var logError by mutableStateOf<String?>(null)
        private set
    var smart by mutableStateOf<Smart?>(null)
        private set
    var smartError by mutableStateOf<String?>(null)
        private set

    private var refreshedAt: TimeMark? = null

    /**
     * Reloads at the log's 5-minute pace while called. [waitOut]: a recreation (theme, language, rotation) waits out
     * the interval; coming back to the foreground reloads at once.
     */
    suspend fun keepFresh(waitOut: Boolean) {
        var first = waitOut
        while (true) {
            val wait = refreshedAt?.takeIf { first }?.let { 5.minutes - it.elapsedNow() }
            first = true
            if (wait != null && wait.isPositive()) delay(wait)
            refresh()
            refreshedAt = TimeSource.Monotonic.markNow()
        }
    }

    private suspend fun refresh() = coroutineScope {
        launch {
            attempt { repo.roomLog(key, roomId) }
                .onSuccess { log = it; logError = null }.onFailure { logError = errorText(it) }
        }
        launch {
            attempt { repo.smart(key, roomId) }
                .onSuccess { smart = it; smartError = null }.onFailure { smartError = errorText(it) }
        }
    }

    suspend fun setSmart(on: Boolean, target: Double): Smart = repo.setSmart(key, roomId, on, target).also { smart = it }
}
