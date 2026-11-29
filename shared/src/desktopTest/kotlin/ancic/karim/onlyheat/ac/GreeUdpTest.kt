package ancic.karim.onlyheat.ac

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class GreeUdpTest {
    private val localhost = InetAddress.getByName("127.0.0.1")

    @Test
    fun oneSourcePortAndLateRepliesIgnored() = runBlocking<Unit> {
        DatagramSocket(0, localhost).use { ac ->
            val ports = Collections.synchronizedList(mutableListOf<Int>())
            val ac2 = thread(isDaemon = true) {
                val buf = ByteArray(512)
                repeat(3) {
                    val p = DatagramPacket(buf, buf.size).also(ac::receive)
                    ports += p.port
                    // The previous request's reply, arriving late: must not answer this one.
                    if (it > 0) "r${it - 1}".encodeToByteArray().let { r -> ac.send(DatagramPacket(r, r.size, p.socketAddress)) }
                    "r$it".encodeToByteArray().let { r -> ac.send(DatagramPacket(r, r.size, p.socketAddress)) }
                }
            }
            val replies = (0..2).map { i ->
                udpExchange(listOf("127.0.0.1"), ac.localPort, "q$i", 2.seconds, first = true) { r -> r.takeIf { it == "r$i" } }.single().second
            }
            ac2.join()
            assertEquals(listOf("r0", "r1", "r2"), replies)
            assertEquals(1, ports.toSet().size, "source ports: $ports")
        }
    }

    @Test
    fun aSilentHostDoesNotHoldUpAnother() = runBlocking<Unit> {
        DatagramSocket(0, localhost).use { silent ->
            DatagramSocket(0, localhost).use { ac ->
                thread(isDaemon = true) {
                    val p = DatagramPacket(ByteArray(64), 64).also(ac::receive)
                    ac.send(DatagramPacket("ok".encodeToByteArray(), 2, p.socketAddress))
                }
                val stuck = async {
                    udpExchange(listOf("127.0.0.1"), silent.localPort, "x", 3.seconds, first = true) { r ->
                        r.takeIf { it == "silent" }
                    }
                }
                withContext(Dispatchers.IO) { silent.receiveRequest() }
                val took = measureTime {
                    assertEquals("ok", udpExchange(listOf("127.0.0.1"), ac.localPort, "y", 3.seconds, first = true) { it }.single().second)
                }
                assertTrue(took < 2.seconds, "waited $took behind the silent host")
                assertTrue(stuck.await().isEmpty())
            }
        }
    }

    @Test
    fun sendFailureLeavesOtherExchangeWaitingForItsReply() = runBlocking<Unit> {
        DatagramSocket(0, localhost).use { ac ->
            val active = async {
                udpExchange(listOf("127.0.0.1"), ac.localPort, "query", 3.seconds, first = true) { it }
            }
            val request = withContext(Dispatchers.IO) { ac.receiveRequest() }
            // Port zero is a valid bind request but an invalid UDP destination.
            assertFailsWith<IOException> {
                udpExchange(listOf("127.0.0.1"), 0, "query", 1.seconds) { it }
            }
            ac.sendReply(request, "ok")
            assertEquals("ok", active.await().single().second)
        }
    }

    @Test
    fun lanCommandChecksStateAfterMatchingAcknowledgment() = runBlocking<Unit> {
        DatagramSocket(7000, localhost).use { ac ->
            val linked = LinkedAc(Gree.id, "f4911ed454bb", "127.0.0.1", "0123456789abcdef")
            fun packed(payload: String) = """{"pack":"${greeEncrypt(payload, linked.secret)}"}"""
            val device = async(Dispatchers.IO) {
                val command = ac.receiveRequest()
                ac.sendReply(command, packed("""{"t":"res","r":200,"opt":["Pow"],"val":[1]}"""))
                val status = ac.receiveRequest()
                ac.sendReply(status, packed("""{"t":"dat","dat":[0,1,24,1]}"""))
            }
            val failure = assertFailsWith<AcUnreachable> { linked.apply(AcChange(power = true)) { true } }
            assertEquals(AcState(false, AcMode.Cool, 24, AcFan.Low), failure.actual)
            device.await()
        }
    }

    private fun DatagramSocket.receiveRequest(): DatagramPacket {
        soTimeout = 5_000
        return DatagramPacket(ByteArray(512), 512).also(::receive)
    }

    private fun DatagramSocket.sendReply(request: DatagramPacket, text: String) {
        val bytes = text.encodeToByteArray()
        send(DatagramPacket(bytes, bytes.size, request.socketAddress))
    }
}
