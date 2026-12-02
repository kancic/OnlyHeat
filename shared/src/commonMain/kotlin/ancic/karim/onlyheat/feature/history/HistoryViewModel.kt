package ancic.karim.onlyheat.feature.history

import ancic.karim.onlyheat.data.DaySummary
import ancic.karim.onlyheat.data.HeatRepository
import ancic.karim.onlyheat.data.Stored
import ancic.karim.onlyheat.data.attempt
import ancic.karim.onlyheat.ui.errorText
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import kotlin.time.Duration.Companion.minutes

/** The History tab's data. Outlives tab switches and room screens like [HomeViewModel], so coming back shows what
 *  was there while it refreshes, instead of loading from scratch. */
internal class HistoryViewModel(
    private val repo: HeatRepository, private val key: String,
) : ViewModel() {
    var days by mutableStateOf<List<DaySummary>?>(null) // the last 24 h, from the server
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var stored by mutableStateOf<Stored?>(null) // week/month, set in one go so it's never half set
        private set

    suspend fun loadDay() {
        error = null
        attempt { days = repo.last24h(key) }.onFailure { error = errorText(it) }
    }

    /** What this device has for [seconds] back, right away, then again once topped up from the server. */
    suspend fun loadStored(ids: List<String>, seconds: Long, bucket: Long) {
        suspend fun read() { stored = repo.stored(key, ids, seconds, bucket) }
        read()
        attempt { repo.syncHistory(key, every = 30.minutes) }.onSuccess { read() }
    }
}
