package ancic.karim.onlyheat

import ancic.karim.onlyheat.ac.AcRepository
import ancic.karim.onlyheat.feature.ac.AcViewModel
import ancic.karim.onlyheat.data.AppUpdates
import ancic.karim.onlyheat.data.ControllerRepository
import ancic.karim.onlyheat.data.HeatApi
import ancic.karim.onlyheat.data.HeatRepository
import ancic.karim.onlyheat.tv.SonyTvRepository
import ancic.karim.onlyheat.data.Update
import ancic.karim.onlyheat.data.historyDbBuilder
import ancic.karim.onlyheat.feature.history.HistoryViewModel
import ancic.karim.onlyheat.feature.login.LoginViewModel
import ancic.karim.onlyheat.feature.room.RoomViewModel
import ancic.karim.onlyheat.feature.rooms.HomeViewModel
import ancic.karim.onlyheat.feature.schedule.ScheduleViewModel
import ancic.karim.onlyheat.feature.settings.ControllerViewModel
import ancic.karim.onlyheat.feature.tv.TvViewModel
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.russhwolf.settings.Settings
import org.koin.core.context.startKoin
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.KoinAppDeclaration
import org.koin.dsl.module
import org.koin.mp.KoinPlatform


/** One of each for the whole process: UI, widget and worker share the HTTP client and the database. */
val appModule = module {
    single { HeatRepository(HeatApi(), get(), get()) } // the only way in: nothing asks for HeatApi itself
    single { ControllerRepository(get()) }
    single { AcRepository(get()) }
    single { SonyTvRepository(get()) }
    single { Settings() }
    single { AppUpdates(get(), get()) }
    single { historyDbBuilder().setDriver(BundledSQLiteDriver()).build().readings() }
    viewModel { (key: String) -> HomeViewModel(get(), get(), get(), key) }
    viewModel { (key: String) -> AcViewModel(key, get()) }
    viewModel { (key: String) -> HistoryViewModel(get(), key) }
    viewModel { (key: String, roomId: String) -> RoomViewModel(get(), get(), key, roomId) }
    viewModel { ScheduleViewModel(get()) }
    viewModel { (key: String) -> ControllerViewModel(get(), get(), key) }
    viewModel { LoginViewModel(get(), get()) }
    viewModel { TvViewModel(get()) }
}

/**
 * What a platform does outside any screen, given once per process to [initKoin].
 * [notify] posts a system notification: a change rejected after the user left the app (the notice stays too).
 * [wakeAt] runs [ancic.karim.onlyheat.data.endExpiredBoosts] at that time (epoch ms) even with the app closed;
 * without it, boosts end while the app is visible or when it next starts.
 * [notificationsAllowed] says whether alerts can be posted; while Alerts is on and they can't, a notice offers
 * [openNotificationSettings]. Checked whenever the app resumes (the permission dialog and settings pause it).
 * [appVersion]: when it returns one (release builds; asked only when updates are checked), a newer GitHub release is offered as a Rooms notice that runs [installUpdate].
 */
class PlatformHooks(
    val notify: (suspend (String) -> Unit)? = null,
    val wakeAt: ((Long) -> Unit)? = null,
    val notificationsAllowed: () -> Boolean = { true },
    val openNotificationSettings: () -> Unit = {},
    val appVersion: () -> String? = { null },
    val installUpdate: suspend (Update, onProgress: (Float) -> Unit) -> Unit = { _, _ -> },
)

/** Starts Koin once per process; later calls (iOS recreating its view controller) do nothing. */
fun initKoin(hooks: PlatformHooks = PlatformHooks(), config: KoinAppDeclaration = {}) {
    if (KoinPlatform.getKoinOrNull() == null) startKoin { config(); modules(appModule, module { single { hooks } }) }
}
