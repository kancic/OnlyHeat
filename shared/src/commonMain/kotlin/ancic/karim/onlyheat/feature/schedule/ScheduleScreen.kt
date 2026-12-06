package ancic.karim.onlyheat.feature.schedule

import ancic.karim.onlyheat.data.ScheduleEntry
import ancic.karim.onlyheat.res.*
import ancic.karim.onlyheat.ui.ArrowBack
import ancic.karim.onlyheat.ui.rememberLanControllerPicker
import ancic.karim.onlyheat.ui.Message
import ancic.karim.onlyheat.ui.OnlyHeatTheme
import ancic.karim.onlyheat.ui.PinField
import ancic.karim.onlyheat.ui.TempStepper
import ancic.karim.onlyheat.ui.cappedPadding
import ancic.karim.onlyheat.ui.collapsing
import ancic.karim.onlyheat.ui.collapsingBar
import ancic.karim.onlyheat.ui.errorText
import ancic.karim.onlyheat.ui.noBottom
import ancic.karim.onlyheat.ui.onCardTonal
import ancic.karim.onlyheat.ui.pinComplete
import ancic.karim.onlyheat.ui.shared
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalTime
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel

private val DAYS = listOf(
    "0" to Res.string.day_every, "Mon" to Res.string.day_mon, "Tue" to Res.string.day_tue,
    "Wed" to Res.string.day_wed, "Thu" to Res.string.day_thu, "Fri" to Res.string.day_fri,
    "Sat" to Res.string.day_sat, "Sun" to Res.string.day_sun,
)

/** Edits the controller's schedule through its local dashboard (reachable on its Wi-Fi or the home Wi-Fi). */
@Composable
fun ScheduleScreen(
    host: String, requestLocalNetwork: suspend () -> Boolean, onSaved: () -> Unit, onBack: () -> Unit,
) {
    val controllerPicker = rememberLanControllerPicker()
    val m = koinViewModel<ScheduleViewModel>()
    m.host = host
    val state = m.state
    val rooms = m.rooms
    val saved = m.saved
    val entries = m.entries
    var saving by remember { mutableStateOf(false) } // not in the model: a recreation cancels the save
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    suspend fun load() { if (!m.load(requestLocalNetwork, controllerPicker)) onBack() }

    LaunchedEffect(host, m.pin) { if (m.needsLoad) load() } // host: a load against the hotspot retries once the address arrives
    controllerPicker.Dialog(host)

    val scroll = collapsingBar()
    Scaffold(
        modifier = Modifier.shared("schedule").collapsing(scroll),
        topBar = {
            MediumFlexibleTopAppBar(
                title = { Text(stringResource(Res.string.schedule_title)) },
                subtitle = { Text(host) },
                navigationIcon = {
                    IconButton(onBack, shapes = IconButtonDefaults.shapes()) {
                        Icon(ArrowBack, contentDescription = stringResource(Res.string.back))
                    }
                },
                scrollBehavior = scroll,
            )
        },
        // Expressive floating toolbar: Save in a vibrant pill, Add as its attached FAB.
        floatingActionButton = {
            if (state == Load.Ready) HorizontalFloatingToolbar(
                expanded = true,
                colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
                floatingActionButton = {
                    if (rooms.isNotEmpty()) FloatingToolbarDefaults.VibrantFloatingActionButton(
                        onClick = { entries += ScheduleEntry(rooms.first().first, "0", "06:00", "22:00", 21.0) },
                    ) {
                        val label = stringResource(Res.string.add_entry)
                        Text("+", Modifier.semantics { contentDescription = label }, style = MaterialTheme.typography.headlineSmall)
                    }
                },
            ) {
                TextButton(
                    onClick = {
                        saving = true
                        scope.launch {
                            m.save(controllerPicker).onSuccess {
                                onSaved()
                                snackbar.showSnackbar(getString(Res.string.schedule_saved))
                            }.onFailure { snackbar.showSnackbar(errorText(it)) }
                            saving = false
                        }
                    },
                    enabled = !saving && entries.toList() != saved,
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current),
                ) { Text(stringResource(Res.string.save), style = MaterialTheme.typography.titleMedium) }
            }
        },
        floatingActionButtonPosition = FabPosition.Center,
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        // The loaded list scrolls under the nav bar (its bottom inset goes into contentPadding below);
        // the PIN prompt keeps it, so imePadding still lifts the field clear of the keyboard.
        // Consume only what's applied here, or imePadding would subtract the nav bar the list doesn't skip.
        val bottom = pad.calculateBottomPadding()
        val outer = if (state == Load.Ready) pad.noBottom() else pad
        BoxWithConstraints(Modifier.padding(outer).consumeWindowInsets(outer).imePadding().fillMaxSize()) {
            // The PIN prompt and messages scroll when the keyboard or a short screen leaves too little room.
            val formScroll = rememberScrollState()
            val fill = Modifier.verticalScroll(formScroll).heightIn(min = maxHeight)
            when (val s = state) {
                Load.Busy -> LoadingIndicator(Modifier.size(64.dp).align(Alignment.Center))
                Load.NeedPin -> PinPrompt(fill, m.wrongPin, m::enterPin)
                is Load.Failed -> Message("${s.message}\n${stringResource(Res.string.schedule_local_only)}", fill.fillMaxWidth()) {
                    scope.launch { load() }
                }
                Load.Ready -> LazyColumn(
                    contentPadding = cappedPadding(720.dp, bottom = 96.dp + bottom),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item {
                        Text(
                            stringResource(Res.string.schedule_desc),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (entries.isEmpty()) item { Text(stringResource(Res.string.schedule_empty)) }
                    itemsIndexed(entries) { i, e ->
                        EntryCard(e, rooms, onChange = { entries[i] = it }, onRemove = { entries.removeAt(i) })
                    }
                }
            }
        }
    }
}

@Composable
private fun EntryCard(
    e: ScheduleEntry, rooms: List<Pair<String, String>>,
    onChange: (ScheduleEntry) -> Unit, onRemove: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Choice(
                    rooms.find { it.first == e.roomId }?.second ?: e.roomId,
                    rooms, { onChange(e.copy(roomId = it)) }, Modifier.weight(1f),
                )
                TextButton(onRemove, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.remove)) }
            }
            Choice(
                stringResource(DAYS.find { it.first == e.day }?.second ?: Res.string.day_every),
                DAYS.map { [v, label] -> v to stringResource(label) }, { onChange(e.copy(day = it)) },
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TimeButton(Res.string.time_from, e.start) { onChange(e.copy(start = it)) }
                TimeButton(Res.string.time_to, e.end) { onChange(e.copy(end = it)) }
            }
            TempStepper(e.target, { onChange(e.copy(target = it)) }, buttonSize = 44.dp)
        }
    }
}

@Composable
private fun Choice(
    current: String, options: List<Pair<String, String>>, onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton({ open = true }, shapes = ButtonDefaults.shapes()) { Text("$current  ▾") }
        DropdownMenu(open, { open = false }) {
            options.forEach { [value, label] ->
                DropdownMenuItem(text = { Text(label) }, onClick = { onPick(value); open = false })
            }
        }
    }
}

@Composable
private fun TimeButton(label: StringResource, time: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    FilledTonalButton({ open = true }, shapes = ButtonDefaults.shapes(), colors = onCardTonal()) {
        Text("${stringResource(label)} $time")
    }
    if (open) {
        val [h, m] = time.split(":").map { it.toIntOrNull() ?: 0 }.let { it.getOrElse(0) { 6 } to it.getOrElse(1) { 0 } }
        val picker = rememberTimePickerState(h, m, is24Hour = true)
        AlertDialog(
            onDismissRequest = { open = false },
            confirmButton = {
                TextButton({
                    onPick(LocalTime(picker.hour, picker.minute).toString())
                    open = false
                }) { Text(stringResource(Res.string.ok)) }
            },
            dismissButton = { TextButton({ open = false }) { Text(stringResource(Res.string.cancel)) } },
            text = { TimePicker(picker) },
        )
    }
}

@Composable
private fun PinPrompt(modifier: Modifier, wrong: Boolean, onPin: (String) -> Unit) {
    var value by remember { mutableStateOf("") }
    Column(modifier.fillMaxWidth().padding(24.dp), Arrangement.Center) {
        Text(stringResource(Res.string.dashboard_pin), style = MaterialTheme.typography.titleLargeEmphasized)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(Res.string.dashboard_pin_desc))
        Spacer(Modifier.height(16.dp))
        PinField(
            value, { value = it }, Modifier.fillMaxWidth(),
            error = if (wrong) stringResource(Res.string.wrong_dashboard_pin) else null,
            onDone = { if (pinComplete(value)) onPin(value) },
        )
        Spacer(Modifier.height(16.dp))
        Button(
            { onPin(value) }, enabled = pinComplete(value), shapes = ButtonDefaults.shapes(),
            modifier = Modifier.fillMaxWidth().height(ButtonDefaults.MediumContainerHeight),
        ) { Text(stringResource(Res.string.connect)) }
    }
}

@Preview
@Composable
private fun EntryCardPreview() = OnlyHeatTheme {
    EntryCard(ScheduleEntry("3", "Mon", "06:00", "22:00", 21.5), listOf("3" to "Bedroom", "1" to "Bathroom"), {}, {})
}
