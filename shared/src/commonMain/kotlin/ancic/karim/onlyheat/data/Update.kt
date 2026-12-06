package ancic.karim.onlyheat.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.russhwolf.settings.Settings
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

// Releases are built by .github/workflows/release.yml when a v* tag is pushed.
private const val LATEST = "https://api.github.com/repos/kancic/OnlyHeat/releases/latest"

/** A GitHub release newer than the running app; [urls] are its files (OnlyHeat.apk, OnlyHeat-x.y.z.dmg). */
data class Update(val version: String, val urls: List<String>)

/** The latest release if it's newer than [current] (e.g. "1.2.0"), else null. Throws when GitHub can't be reached. */
suspend fun checkUpdate(current: String): Update? = HttpClient().use { http ->
    val release = json.decodeFromString<Release>(http.get(LATEST).bodyAsText())
    val version = release.tag_name.removePrefix("v")
    if (!isNewer(version, current)) return null
    Update(version, release.assets.map { it.browser_download_url })
}

@Suppress("PropertyName") // GitHub's names
@Serializable private class Release(val tag_name: String, val assets: List<Asset>) {
    @Serializable class Asset(val browser_download_url: String)
}

internal fun isNewer(version: String, than: String): Boolean {
    val a = version.split('.').map { it.toIntOrNull() ?: 0 }
    val b = than.split('.').map { it.toIntOrNull() ?: 0 }
    for (i in 0 until maxOf(a.size, b.size)) {
        val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
        if (d != 0) return d > 0
    }
    return false
}

/**
 * A newer release offered as a Rooms notice, and its download. One per process: the download finishes even if the
 * user leaves the screen or logs out meanwhile, and a new login doesn't ask GitHub again.
 */
class AppUpdates(private val hooks: ancic.karim.onlyheat.PlatformHooks, private val settings: Settings) {
    // ponytail: never cancelled, lives as long as the process; fine for one download.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var offer by mutableStateOf<Update?>(null)
        private set

    /** The download's 0..1 while it runs; null brings the button back (done, or failed so it can be retried). */
    var progress by mutableStateOf<Float?>(null)
        private set

    private var checked = false // set while one runs too, so two quick calls ask once; a failure clears it

    /** Looks for a release newer than this one (release builds only), once per process unless it failed. */
    suspend fun check() {
        if (checked) return
        val current = hooks.appVersion() ?: return
        checked = true
        try {
            offer = checkUpdate(current)
        } catch (e: Exception) {
            checked = false // asks again next time; also when a rotation cancelled it
            if (e is CancellationException) throw e
        }
    }

    fun start(u: Update) {
        if (progress != null) return
        progress = 0f
        scope.launch {
            attempt { hooks.installUpdate(u) { progress = it } }.onFailure { Log.w("update download failed", it) }
            progress = null
        }
    }

    /** The Android worker's background install: each version is tried once, the Rooms notice offers it again. */
    suspend fun installQuietly() {
        val current = hooks.appVersion() ?: return
        val update = attempt { checkUpdate(current) }.getOrNull() ?: return
        if (settings.getStringOrNull(UPDATE_TRIED) == update.version) return
        settings.putString(UPDATE_TRIED, update.version)
        attempt { hooks.installUpdate(update) {} }.onFailure { Log.w("update failed", it) }
    }
}

private const val UPDATE_TRIED = "updateTried" // the device's, not the session's: kept through logout
