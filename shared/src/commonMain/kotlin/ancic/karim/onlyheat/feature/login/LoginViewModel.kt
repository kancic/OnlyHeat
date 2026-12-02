package ancic.karim.onlyheat.feature.login

import ancic.karim.onlyheat.data.ApiException
import ancic.karim.onlyheat.data.ControllerRepository
import ancic.karim.onlyheat.data.ControllerUnreachable
import ancic.karim.onlyheat.data.DashboardTarget
import ancic.karim.onlyheat.data.HOTSPOT
import ancic.karim.onlyheat.data.HeatRepository
import ancic.karim.onlyheat.data.Pairing
import ancic.karim.onlyheat.data.VerifiedDashboard
import ancic.karim.onlyheat.data.attempt
import ancic.karim.onlyheat.data.saveLoginDashboard
import ancic.karim.onlyheat.res.Res
import ancic.karim.onlyheat.res.local_permission_denied
import ancic.karim.onlyheat.res.pin_wrong
import ancic.karim.onlyheat.ui.LanControllerPicker
import ancic.karim.onlyheat.ui.errorText
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import com.russhwolf.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString

/**
 * The login form: the cloud API PIN typed in, or read from the controller's dashboard first.
 * Actions run in the screen's [CoroutineScope] (they need its permission prompt, picker and [onKey]),
 * and are ignored while one is already running.
 */
internal class LoginViewModel(
    private val repo: HeatRepository, private val controllers: ControllerRepository, private val settings: Settings,
) : ViewModel() {
    var pin by mutableStateOf("")
        private set
    var dashboardPin by mutableStateOf("")
        private set
    var controller by mutableStateOf<DashboardTarget?>(null)
        private set
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
        private set
    private var pendingDashboard: VerifiedDashboard? = null

    fun typePin(value: String) { pin = value.trim(); error = null }
    fun typeDashboardPin(value: String) { dashboardPin = value; error = null }

    private fun run(scope: CoroutineScope, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { block() } finally { busy = false }
        }
    }

    private suspend fun login(submittedPin: String, onKey: (Pairing) -> Unit) {
        attempt { repo.login(submittedPin) }
            .onSuccess {
                settings.saveLoginDashboard(submittedPin, pendingDashboard)
                // The model outlives the login screen: the next login (after logout) starts empty.
                pin = ""; dashboardPin = ""; controller = null; pendingDashboard = null; error = null
                onKey(it)
            }
            .onFailure {
                error =
                    if (it is ApiException && it.message?.contains("PIN") == true) getString(Res.string.pin_wrong)
                    else errorText(it)
            }
    }

    fun connect(scope: CoroutineScope, onKey: (Pairing) -> Unit) {
        val submittedPin = pin
        run(scope) { login(submittedPin, onKey) }
    }

    // The other way in: pick the controller (its own Wi-Fi or the home Wi-Fi), then read the API PIN from its dashboard.
    private fun onLan(scope: CoroutineScope, requestLocalNetwork: suspend () -> Boolean, block: suspend () -> Unit) {
        if (busy) return
        error = null
        run(scope) {
            if (!requestLocalNetwork()) error = getString(Res.string.local_permission_denied)
            else attempt { block() }.onFailure { error = errorText(it) }
        }
    }

    fun findController(
        scope: CoroutineScope, requestLocalNetwork: suspend () -> Boolean, picker: LanControllerPicker, change: Boolean,
    ) = onLan(scope, requestLocalNetwork) {
        picker.find(HOTSPOT, change, save = false)?.let {
            if (it != controller) dashboardPin = ""
            controller = it
        }
    }

    /** [onCloudError]: the API PIN was read but the cloud refused it, so the form can show it beside the PIN. */
    fun fromController(
        scope: CoroutineScope, requestLocalNetwork: suspend () -> Boolean, onKey: (Pairing) -> Unit, onCloudError: () -> Unit,
    ) {
        val selected = controller ?: return
        val submittedPin = dashboardPin
        onLan(scope, requestLocalNetwork) {
            val verified = try {
                controllers.apiPin(selected, submittedPin)
            } catch (e: ControllerUnreachable) {
                controller = null
                dashboardPin = ""
                throw e
            }
            pendingDashboard = verified
            pin = verified.apiPin
            login(verified.apiPin, onKey)
            if (error != null) onCloudError()
        }
    }
}
