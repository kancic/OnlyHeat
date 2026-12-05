package ancic.karim.onlyheat.tv

import ancic.karim.onlyheat.data.Log
import ancic.karim.onlyheat.data.SonyTv
import ancic.karim.onlyheat.data.SonyTvRepository
import ancic.karim.onlyheat.data.TvChannel
import ancic.karim.onlyheat.data.TvUnreachable
import ancic.karim.onlyheat.data.WrongTvPin
import ancic.karim.onlyheat.data.attempt
import ancic.karim.onlyheat.res.*
import ancic.karim.onlyheat.ui.PinField
import ancic.karim.onlyheat.ui.pinComplete
import ancic.karim.onlyheat.ui.Section
import ancic.karim.onlyheat.ui.TvIcon
import ancic.karim.onlyheat.ui.errorText
import ancic.karim.onlyheat.ui.onCardTonal
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

/** Setup (Settings tab) and the door button (Rooms tab) for the TV that shows the building's door camera channel. */
internal class TvViewModel(private val repo: SonyTvRepository) : ViewModel() {
    val tv get() = repo.tv
    val ready get() = tv?.channelUri != null

    var busy by mutableStateOf(false)
        private set
    var found by mutableStateOf<List<SonyTv>?>(null) // more than one TV: pick
    var pinFor by mutableStateOf<SonyTv?>(null)
    var pinWrong by mutableStateOf(false)
        private set
    var channels by mutableStateOf<List<TvChannel>?>(null)
    private var paired: SonyTv? = null // the TV the channel list is for; saved only once a channel is picked

    /** The TV answers right now: the Door card, the Settings card and the found notice show only then.
     *  Away from home, or with the TV off at the wall, they're hidden. */
    var responding by mutableStateOf(false)
        private set

    /** A TV on this Wi-Fi to suggest while none is set up; kept, so a close of its notice sticks. */
    val spotted get() = repo.spotted
    private var spotting = false
    private var spottedNow = false
    private var checking = false

    /** The saved TV: one quick request. None yet: the whole-subnet scan, once per app run. Only once the local
     *  network is usable: looking must never bring up its permission prompt (iOS). */
    fun check() {
        if (checking) return
        checking = true
        viewModelScope.launch { try { responding = answers() } finally { checking = false } }
    }

    private suspend fun answers(): Boolean =
        if (tv != null) attempt { repo.responds() }.getOrDefault(false) else {
            if (!spotting) {
                spotting = true
                val found = attempt { repo.spot() }.onFailure { Log.w("TV scan failed", it) }.getOrNull()
                spottedNow = found != null
                Log.d("TV scan: ${found ?: "none"}")
                Log.i("TV scan: ${found?.model?.ifEmpty { "found" } ?: "none"}")
            }
            spottedNow
        }

    /** Runs [block] busy, its failure shown; with [requestLocalNetwork], only once the local network is allowed. */
    private suspend fun step(show: suspend (String) -> Unit, requestLocalNetwork: (suspend () -> Boolean)? = null, block: suspend () -> Unit) {
        busy = true
        try {
            if (requestLocalNetwork?.invoke() == false) show(getString(Res.string.local_permission_denied))
            else attempt { block() }.onFailure { show(errorText(it)) }
        } finally {
            busy = false
        }
    }

    suspend fun setup(requestLocalNetwork: suspend () -> Boolean, show: suspend (String) -> Unit) = step(show, requestLocalNetwork) {
        val tvs = repo.find()
        when (tvs.size) {
            0 -> show(getString(Res.string.tv_none))
            1 -> pick(tvs[0], show)
            else -> found = tvs
        }
    }

    suspend fun pick(tv: SonyTv, show: suspend (String) -> Unit) = step(show) {
        found = null
        if (repo.requestPin(tv.host)) { pinWrong = false; pinFor = tv } else { loadChannels(repo.pair(tv, null)) }
    }

    suspend fun enterPin(pin: String, show: suspend (String) -> Unit) = step(show) {
        val tv = pinFor ?: return@step
        val paired = try {
            repo.pair(tv, pin)
        } catch (e: WrongTvPin) {
            pinWrong = true
            return@step
        }
        pinFor = null
        loadChannels(paired)
    }

    private suspend fun loadChannels(tv: SonyTv) { paired = tv; channels = repo.channels(tv) }

    fun pickChannel(channel: TvChannel) { repo.setChannel(checkNotNull(paired), channel); channels = null }

    suspend fun showDoor(requestLocalNetwork: suspend () -> Boolean, show: suspend (String) -> Unit) = step(show, requestLocalNetwork) {
        try {
            repo.show()
        } catch (e: TvUnreachable) {
            responding = false // the card goes; the next check brings it back
            throw e
        }
    }
}

/** Settings: which TV and channel, and the button that (re)does the setup. */
@Composable
internal fun TvCard(modifier: Modifier, m: TvViewModel, requestLocalNetwork: suspend () -> Boolean, show: suspend (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val tv = m.tv
    val desc = if (tv == null) stringResource(Res.string.tv_desc)
    else listOfNotNull(tv.model, tv.channelName?.let { stringResource(Res.string.tv_channel, it) }).joinToString("\n")
    Section(stringResource(Res.string.tv_title), desc, TvIcon, MaterialShapes.Cookie12Sided, accent = 2, modifier = modifier) {
        if (m.busy) LoadingIndicator(Modifier.size(40.dp))
        else FilledTonalButton({ scope.launch { m.setup(requestLocalNetwork, show) } }, shapes = ButtonDefaults.shapes(), colors = onCardTonal()) {
            Text(stringResource(if (tv == null) Res.string.tv_set_up else Res.string.change))
        }
    }
}

/** Shown once, above the tabs: both start a setup, and both stay on screen during the fade between them. */
@Composable
internal fun TvDialogs(m: TvViewModel, show: suspend (String) -> Unit) {
    val scope = rememberCoroutineScope()
    m.found?.let { tvs ->
        ListDialog(stringResource(Res.string.tv_pick), tvs, { "${it.model}\n${it.host}" }, { m.found = null }) {
            scope.launch { m.pick(it, show) }
        }
    }
    m.pinFor?.let {
        var pin by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { m.pinFor = null },
            title = { Text(stringResource(Res.string.tv_pin_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(Res.string.tv_pin_desc))
                    PinField(pin, { pin = it }, error = if (m.pinWrong) stringResource(Res.string.tv_pin_wrong) else null,
                        onDone = { if (pinComplete(pin) && !m.busy) scope.launch { m.enterPin(pin, show) } })
                }
            },
            confirmButton = {
                TextButton({ scope.launch { m.enterPin(pin, show) } }, enabled = pinComplete(pin) && !m.busy) { Text(stringResource(Res.string.ok)) }
            },
            dismissButton = { TextButton({ m.pinFor = null }) { Text(stringResource(Res.string.cancel)) } },
        )
    }
    m.channels?.let { list ->
        ListDialog(stringResource(Res.string.tv_channel_pick), list, { "${it.number.trimStart('0')}  ${it.title}" }, { m.channels = null }) {
            m.pickChannel(it)
        }
    }
}

@Composable
private fun <T> ListDialog(title: String, items: List<T>, label: (T) -> String, onDismiss: () -> Unit, onPick: (T) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn {
                items(items) { item ->
                    Text(label(item), Modifier.fillMaxWidth().clickable { onPick(item) }.padding(vertical = 12.dp),
                        style = MaterialTheme.typography.bodyLarge)
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}
