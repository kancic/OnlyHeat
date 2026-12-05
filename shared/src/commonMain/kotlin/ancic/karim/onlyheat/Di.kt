package ancic.karim.onlyheat

import ancic.karim.onlyheat.ac.AcRepository
import ancic.karim.onlyheat.ac.AcViewModel
import ancic.karim.onlyheat.data.ControllerRepository
import ancic.karim.onlyheat.data.HeatApi
import ancic.karim.onlyheat.data.HeatRepository
import ancic.karim.onlyheat.data.SonyTvRepository
import ancic.karim.onlyheat.data.historyDbBuilder
import ancic.karim.onlyheat.feature.history.HistoryViewModel
import ancic.karim.onlyheat.feature.login.LoginViewModel
import ancic.karim.onlyheat.feature.room.RoomViewModel
import ancic.karim.onlyheat.feature.rooms.HomeViewModel
import ancic.karim.onlyheat.feature.schedule.ScheduleViewModel
import ancic.karim.onlyheat.feature.settings.ControllerViewModel
import ancic.karim.onlyheat.tv.TvViewModel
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
    single { historyDbBuilder().setDriver(BundledSQLiteDriver()).build().readings() }
    viewModel { (key: String) -> HomeViewModel(get(), key, get()) }
    viewModel { (key: String) -> AcViewModel(get(), key, get()) }
    viewModel { (key: String) -> HistoryViewModel(get(), key) }
    viewModel { (key: String, roomId: String) -> RoomViewModel(get(), key, roomId) }
    viewModel { ScheduleViewModel(get()) }
    viewModel { (key: String) -> ControllerViewModel(get(), get(), get(), key) }
    viewModel { LoginViewModel(get(), get(), get()) }
    viewModel { TvViewModel(get()) }
}

/** Starts Koin once per process; later calls (iOS recreating its view controller) do nothing. */
fun initKoin(config: KoinAppDeclaration = {}) {
    if (KoinPlatform.getKoinOrNull() == null) startKoin { config(); modules(appModule) }
}
