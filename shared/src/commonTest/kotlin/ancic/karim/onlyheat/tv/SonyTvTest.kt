package ancic.karim.onlyheat.tv

import ancic.karim.onlyheat.data.*

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SonyTvTest {
    @Test
    fun magicPacketIsSixFfThenMacSixteenTimes() {
        val p = magicPacket("64:FF:0A:89:63:16")
        assertEquals(102, p.size)
        assertEquals(List(6) { -1 }, p.take(6).map { it.toInt() })
        assertEquals(listOf(0x64, 0xFF, 0x0A, 0x89, 0x63, 0x16), p.takeLast(6).map { it.toInt() and 0xFF })
    }

    @Test
    fun broadcastAddress() {
        assertEquals("192.168.100.255", broadcastOf("192.168.100.31", 24))
        assertEquals("10.0.3.255", broadcastOf("10.0.1.7", 22))
    }

    @Test
    fun sameMacIgnoresCaseAndSeparator() {
        assertTrue(sameMac("64:ff:0a:89:63:16", "64-FF-0A-89-63-16"))
        assertFalse(sameMac("64:ff:0a:89:63:16", "64:ff:0a:89:63:17"))
    }
}
