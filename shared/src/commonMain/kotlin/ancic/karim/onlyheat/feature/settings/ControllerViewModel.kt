package ancic.karim.onlyheat.feature.settings

import ancic.karim.onlyheat.data.ControllerRepository
import ancic.karim.onlyheat.data.DashboardTarget
import ancic.karim.onlyheat.data.HOTSPOT
import ancic.karim.onlyheat.data.HeatRepository
import ancic.karim.onlyheat.data.Log
import ancic.karim.onlyheat.data.ServerUnreachable
import ancic.karim.onlyheat.data.WrongDashboardPin
import ancic.karim.onlyheat.data.attempt
import ancic.karim.onlyheat.data.rememberLanTarget
import ancic.karim.onlyheat.data.savedLanTarget
import ancic.karim.onlyheat.res.Res
import ancic.karim.onlyheat.res.local_permission_denied
import ancic.karim.onlyheat.res.restart_done
import ancic.karim.onlyheat.res.restart_timeout
import ancic.karim.onlyheat.ui.LanControllerPicker
import ancic.karim.onlyheat.ui.errorText
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import com.russhwolf.settings.Settings
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString

internal enum class Link { Unknown, Ok, Unverified, Down, NoInternet }

internal data class PinPrompt(
    val target: DashboardTarget? = null,
    val restartAfterSave: Boolean = false,
    val onSaved: () -> Unit = {},
)

/** The parts of a local-network action that live in the UI: the permission prompt, the controller picker, the snackbar. */
internal class LocalUi(
    val requestLocalNetwork: suspend () -> Boolean,
    val picker: LanControllerPicker,
    val show: suspend (String) -> Unit,
)

/**
 * The Settings tab's controller state: which controller and PIN are saved, the connection check, the restart and the
 * controller's auto-update setting. Actions run in the tab's scope (they need its permission prompt and picker),
 * so leaving the tab cancels them.
 */
internal class ControllerViewModel(
    private val controllers: ControllerRepository, private val settings: Settings,
    private val repo: HeatRepository, private val key: String,
) : ViewModel() {
    var host = HOTSPOT // set by the tab: it changes once the cloud reports the controller's address
    val pin get() = controllers.pin
    var savedController by mutableStateOf(settings.savedLanTarget()?.name)
        private set
    var pinPrompt by mutableStateOf<PinPrompt?>(null)
    private var choosing by mutableStateOf(false)
    var restarting by mutableStateOf(false)
        private set
    val localAccessBusy get() = choosing || restarting || pinPrompt != null

    var cloud by mutableStateOf(Link.Unknown)
        private set
    var local by mutableStateOf(Link.Unknown)
        private set
    var checking by mutableStateOf(false)
        private set

    // Cached per controller: another controller's value would be wrong.
    private val autoUpdateKey get() = "controllerAutoUpdate.$savedController"
    var autoUpdate by mutableStateOf(cachedAutoUpdate())
        private set
    var autoUpdateBusy by mutableStateOf(false)
        private set
    private var autoUpdateTouched = false // flipped here: a read that started earlier is stale

    /** null when the cloud can reach the controller right now. */
    private suspend fun cloudStatus() = attempt { repo.home(key) }.exceptionOrNull()

    private fun cachedAutoUpdate() = if (settings.hasKey(autoUpdateKey)) settings.getBoolean(autoUpdateKey, true) else null

    /**
     * Re-reads the saved controller: other screens (Schedule's picker) and dashboard calls that fall back to another
     * controller change it too. The tab calls this when it opens; the actions here after each call.
     */
    fun syncController() {
        val name = settings.savedLanTarget()?.name
        if (name == savedController) return
        savedController = name
        autoUpdate = cachedAutoUpdate()
        autoUpdateTouched = false
    }

    /** Saves the PIN typed into [prompt], and the controller it was asked for. */
    fun enterPin(prompt: PinPrompt, value: String) {
        prompt.target?.let { settings.rememberLanTarget(it, host) }
        syncController()
        controllers.setPin(value)
        pinPrompt = null
        prompt.onSaved()
    }

    /** Stages the verified controller for PIN entry. null: the user cancelled discovery; false: it didn't answer. */
    suspend fun chooseController(ui: LocalUi, onSaved: () -> Unit = {}, onEditPin: (() -> Unit)? = null): Boolean? {
        choosing = true
        return try {
            if (!ui.requestLocalNetwork()) {
                if (onEditPin != null) onEditPin()
                else ui.show(getString(Res.string.local_permission_denied))
                null
            } else {
                attempt { ui.picker.find(host, change = true, save = false, onEditPin = onEditPin) }.fold(
                    { target -> target?.let { pinPrompt = PinPrompt(it, onSaved = onSaved); true } },
                    { false },
                )
            }
        } finally {
            choosing = false
        }
    }

    /** Restarts the controller and waits until the cloud reaches it again; without a PIN, finds the controller and asks for it first. */
    suspend fun restart(ui: LocalUi, onRestarted: () -> Unit) {
        restarting = true
        try {
            if (!ui.requestLocalNetwork()) { ui.show(getString(Res.string.local_permission_denied)); return }
            if (pin == null) {
                // The controller first, then its PIN.
                attempt { ui.picker.find(host, save = false) }
                    .onSuccess { if (it != null) pinPrompt = PinPrompt(it, restartAfterSave = true) }
                    .onFailure { ui.show(errorText(it)) }
                return
            }
            attempt { controllers.rebootAndWait(host, { ui.picker.ask() }) { cloudStatus() == null } }
                .onSuccess { back ->
                    if (back) onRestarted()
                    ui.show(getString(if (back) Res.string.restart_done else Res.string.restart_timeout))
                }
                .onFailure { ui.show(errorText(it)) }
        } finally {
            syncController()
            restarting = false
        }
    }

    /** The connection check: the cloud and the local dashboard, both at once (the cloud alone can take ~50 s with retries). */
    suspend fun check(requestLocalNetwork: suspend () -> Boolean) {
        checking = true
        try {
            coroutineScope {
                launch {
                    cloud = when (cloudStatus()) {
                        null -> Link.Ok
                        is ServerUnreachable -> Link.NoInternet // the phone cannot reach the TTO cloud at all
                        else -> Link.Down
                    }
                }
                launch {
                    local = when {
                        !requestLocalNetwork() -> Link.Down
                        controllers.reachable(host) -> Link.Ok
                        controllers.anyOnLan(host) -> Link.Unverified
                        else -> Link.Down
                    }
                }
            }
            Log.d("diagnostics host: $host")
            Log.i("diagnostics: cloud=$cloud local=$local")
        } finally {
            checking = false
        }
    }

    /** Some dashboard answered but not as the saved controller: let the user say which one it is. */
    suspend fun pickController(ui: LocalUi) {
        checking = true
        try {
            if (chooseController(ui, onSaved = { local = Link.Ok }) == false) local = Link.Down
        } finally {
            checking = false
        }
    }

    /** Reads the controller's auto-update setting without asking for anything: no permission dialog, no picker. */
    suspend fun readAutoUpdate(hasLocalNetwork: () -> Boolean?, show: suspend (String) -> Unit) {
        if (pin == null || hasLocalNetwork() != true) return
        autoUpdateTouched = false
        val asked = savedController
        attempt { controllers.autoUpdate(host) }.onSuccess { value ->
            if (autoUpdateTouched || asked != savedController) return@onSuccess
            autoUpdate = value
            if (value == null) settings.remove(autoUpdateKey) else settings.putBoolean(autoUpdateKey, value)
        }.onFailure {
            // Unreachable: keep the last known value quietly.
            if (it is WrongDashboardPin) show(errorText(it))
        }
    }

    suspend fun setAutoUpdate(ui: LocalUi, wanted: Boolean) {
        if (pin == null) return
        autoUpdateTouched = true
        autoUpdateBusy = true
        autoUpdate = wanted
        try {
            if (!ui.requestLocalNetwork()) {
                autoUpdate = !wanted
                ui.show(getString(Res.string.local_permission_denied))
                return
            }
            attempt { controllers.setAutoUpdate(host, wanted) { ui.picker.ask() } }
                // The picker may have switched controllers: the value belongs to the one it reached.
                .onSuccess { syncController(); autoUpdate = wanted; settings.putBoolean(autoUpdateKey, wanted) }
                .onFailure {
                    autoUpdate = !wanted
                    syncController()
                    ui.show(errorText(it))
                }
        } finally {
            autoUpdateBusy = false
        }
    }
}
