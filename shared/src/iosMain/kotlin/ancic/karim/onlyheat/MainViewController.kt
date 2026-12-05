package ancic.karim.onlyheat

import ancic.karim.onlyheat.data.FIRMWARE
import androidx.compose.ui.window.ComposeUIViewController
import com.russhwolf.settings.Settings
import org.koin.mp.KoinPlatform
import kotlin.experimental.ExperimentalNativeApi


// Host this from an Xcode SwiftUI/UIKit project via the `Shared` framework.
// iOS can't tell whether local-network access is granted without asking. A firmware version read from the controller's
// own dashboard means a local request already got through, so the AC scan won't pop the prompt.
@OptIn(ExperimentalNativeApi::class)
fun MainViewController() = run {
    initSentry(Platform.isDebugBinary)
    initKoin()
    ComposeUIViewController {
        App(hasLocalNetwork = { true.takeIf { KoinPlatform.getKoin().get<Settings>().hasKey(FIRMWARE) } })
    }
}
