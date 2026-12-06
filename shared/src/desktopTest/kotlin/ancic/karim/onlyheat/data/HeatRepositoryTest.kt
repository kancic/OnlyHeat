package ancic.karim.onlyheat.data

import com.russhwolf.settings.PreferencesSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.isActive
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class HeatRepositoryTest {
    @Test
    fun aFailedAwayWriteUndoesTheRoomsAlreadyLoweredAndForgetsTheSavedTargets() = runTest {
        val writes = mutableListOf<Pair<String, String>>() // room id to target, as sent
        val client = HttpClient(OkHttp) {
            engine {
                config {
                    addInterceptor { chain ->
                        val request = chain.request()
                        val form = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                        fun field(name: String) = Regex("""name="$name"\s+(?:Content-Length: \d+\s+)?(\S+)""").find(form)!!.groupValues[1]
                        val room = field("roomID")
                        val target = field("tempTarget")
                        writes += room to target
                        val body = if (room == "b" && target == "16") """{"status":"ERROR","message":"Room busy"}""" else """{"status":"OK"}"""
                        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(200).message("OK").body(body.toResponseBody()).build()
                    }
                }
            }
        }
        val node = Preferences.userRoot().node("onlyheat-test-${UUID.randomUUID()}")
        try {
            val settings = PreferencesSettings(node)
            savePairing(settings, Pairing("first", null))
            val history = object : ReadingDao {
                override suspend fun insert(readings: List<Reading>) = error("unexpected history write")
                override suspend fun averaged(roomId: String, from: Long, bucket: Long) = error("unexpected history read")
                override suspend fun oldest(roomIds: List<String>) = error("unexpected history read")
            }
            val repo = HeatRepository(HeatApi(client), history, settings)
            fun room(id: String, target: Double?) = Room(id, id, null, target, null, heating = false, smart = false, schedule = false)
            val home = Home(listOf(room("a", 21.0), room("b", 20.0), room("off", null)), null, null, null, null)

            assertFailsWith<ApiException> { repo.goAway("first", repo.noticeSession, home, 16.0) }

            assertEquals(listOf("a" to "16", "b" to "16", "a" to "21"), writes) // the room that is off is never written
            assertNull(repo.awaySaved)
        } finally {
            node.removeNode()
            client.close()
        }
    }

    @Test
    fun awayCancelledPartWayUndoesTheRoomsItLowered() = runTest {
        val writes = mutableListOf<Pair<String, String>>()
        var job: kotlinx.coroutines.Job? = null
        val client = HttpClient(OkHttp) {
            engine {
                config {
                    addInterceptor { chain ->
                        val request = chain.request()
                        val form = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                        fun field(name: String) = Regex("""name="$name"\s+(?:Content-Length: \d+\s+)?(\S+)""").find(form)!!.groupValues[1]
                        val room = field("roomID")
                        val target = field("tempTarget")
                        synchronized(writes) { writes += room to target }
                        if (room == "b" && target == "16") job!!.cancel() // logout while b's write is in flight
                        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(200).message("OK").body("""{"status":"OK"}""".toResponseBody()).build()
                    }
                }
            }
        }
        val node = Preferences.userRoot().node("onlyheat-test-${UUID.randomUUID()}")
        try {
            val settings = PreferencesSettings(node)
            savePairing(settings, Pairing("first", null))
            val history = object : ReadingDao {
                override suspend fun insert(readings: List<Reading>) = error("unexpected history write")
                override suspend fun averaged(roomId: String, from: Long, bucket: Long) = error("unexpected history read")
                override suspend fun oldest(roomIds: List<String>) = error("unexpected history read")
            }
            val repo = HeatRepository(HeatApi(client), history, settings)
            fun room(id: String, target: Double?) = Room(id, id, null, target, null, heating = false, smart = false, schedule = false)
            val home = Home(listOf(room("a", 21.0), room("b", 20.0), room("c", 19.0)), null, null, null, null)

            job = kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                repo.goAway("first", repo.noticeSession, home, 16.0)
            }
            job.join()

            // c is never lowered; a and b (whose write may have landed) go back.
            assertEquals(listOf("a" to "16", "b" to "16", "a" to "21", "b" to "20"), writes)
        } finally {
            node.removeNode()
            client.close()
        }
    }

    @Test
    fun logoutCancelsTheSessionsWorkAndTheNextLoginGetsAFreshScope() {
        val node = Preferences.userRoot().node("onlyheat-test-${UUID.randomUUID()}")
        try {
            val settings = PreferencesSettings(node)
            savePairing(settings, Pairing("first", null))
            val history = object : ReadingDao {
                override suspend fun insert(readings: List<Reading>) = error("unexpected history write")
                override suspend fun averaged(roomId: String, from: Long, bucket: Long) = error("unexpected history read")
                override suspend fun oldest(roomIds: List<String>) = error("unexpected history read")
            }
            val repo = HeatRepository(HeatApi(HttpClient()), history, settings)
            val old = repo.sessionScope
            assertFalse(repo.clearSession("other")) // not the session: nothing stops
            assertTrue(old.isActive)
            assertTrue(repo.clearSession("first"))
            assertFalse(old.isActive)
            assertTrue(repo.sessionScope.isActive)
        } finally {
            node.removeNode()
        }
    }
}
