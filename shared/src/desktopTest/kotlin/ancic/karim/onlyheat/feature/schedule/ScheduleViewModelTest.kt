package ancic.karim.onlyheat.feature.schedule

import ancic.karim.onlyheat.data.ControllerRepository
import ancic.karim.onlyheat.data.Schedule
import ancic.karim.onlyheat.data.ScheduleEntry
import com.russhwolf.settings.PreferencesSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue


class ScheduleViewModelTest {
    @Test fun interruptedSaveRefreshesBaselineAndKeepsRevertedDraft() = runTest {
        val node = Preferences.userRoot().node("onlyheat-test-${UUID.randomUUID()}")
        try {
            val settings = PreferencesSettings(node)
            val original = Schedule(
                listOf("3" to "Bedroom", "1" to "Bathroom"),
                listOf(ScheduleEntry("3", "0", "06:00", "23:00", 23.0), ScheduleEntry("1", "0", "06:00", "23:00", 22.0)),
            )
            val editor = ScheduleViewModel(ControllerRepository(settings))
            editor.showSchedule(original)
            assertFalse(editor.needsLoad)
            editor.entries[0] = editor.entries[0].copy(target = 24.0)

            val stored = CompletableDeferred<Schedule>()
            val save = launch {
                editor.save { sent ->
                    stored.complete(original.copy(entries = sent))
                    awaitCancellation()
                }
            }
            val controllerSchedule = stored.await()
            editor.entries[0] = original.entries[0]
            save.cancelAndJoin()

            assertTrue(editor.needsLoad)
            editor.showSchedule(controllerSchedule)
            assertFalse(editor.needsLoad)
            assertEquals(controllerSchedule.entries, editor.saved)
            assertEquals(original.entries, editor.entries.toList())
        } finally {
            node.removeNode()
        }
    }
}
