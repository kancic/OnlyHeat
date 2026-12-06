package ancic.karim.onlyheat

import ancic.karim.onlyheat.ac.AcRepository
import ancic.karim.onlyheat.feature.ac.AcViewModel
import ancic.karim.onlyheat.data.ControllerRepository
import ancic.karim.onlyheat.data.HeatRepository
import ancic.karim.onlyheat.data.Reading
import ancic.karim.onlyheat.data.ReadingDao
import ancic.karim.onlyheat.feature.history.HistoryViewModel
import ancic.karim.onlyheat.feature.login.LoginViewModel
import ancic.karim.onlyheat.feature.room.RoomViewModel
import ancic.karim.onlyheat.feature.rooms.HomeViewModel
import ancic.karim.onlyheat.feature.schedule.ScheduleViewModel
import ancic.karim.onlyheat.feature.settings.ControllerViewModel
import com.russhwolf.settings.Settings
import org.koin.core.parameter.parametersOf
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.Test


class DiTest {
    /** Koin only finds a missing binding at runtime: resolve everything the app asks for. */
    @Test
    fun everyDependencyResolves() {
        val noDb = module { // the real one writes a file in the home directory
            single<ReadingDao> {
                object : ReadingDao {
                    override suspend fun insert(readings: List<Reading>) {}
                    override suspend fun averaged(roomId: String, from: Long, bucket: Long) = emptyList<Reading>()
                    override suspend fun oldest(roomIds: List<String>): Long? = null
                }
            }
        }
        val koin = koinApplication { modules(appModule, noDb, module { single { PlatformHooks() } }) }.koin
        koin.get<HeatRepository>()
        koin.get<Settings>()
        koin.get<ControllerRepository>()
        koin.get<AcRepository>()
        koin.get<AcViewModel> { parametersOf("key") }
        koin.get<HomeViewModel> { parametersOf("key") }
        koin.get<HistoryViewModel> { parametersOf("key") }
        koin.get<RoomViewModel> { parametersOf("key", "room") }
        koin.get<ScheduleViewModel>()
        koin.get<ControllerViewModel> { parametersOf("key") }
        koin.get<LoginViewModel>()
        koin.get<ancic.karim.onlyheat.data.AppUpdates>()
        koin.close()
    }
}
