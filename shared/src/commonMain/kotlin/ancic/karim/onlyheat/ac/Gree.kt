package ancic.karim.onlyheat.ac

import ancic.karim.onlyheat.data.Log
import ancic.karim.onlyheat.data.Loose
import ancic.karim.onlyheat.data.LooseList
import ancic.karim.onlyheat.data.json
import com.russhwolf.settings.Settings
import org.koin.mp.KoinPlatform
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.BoundDatagramSocket
import io.ktor.network.sockets.Datagram
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.SocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.isClosed
import io.ktor.utils.io.core.buildPacket
import io.ktor.utils.io.core.readText
import io.ktor.utils.io.core.writeText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** AES-128-ECB without padding; [data] is a multiple of 16 bytes. */
internal expect fun aesEcb(key: ByteArray, data: ByteArray, encrypt: Boolean): ByteArray

private const val GENERIC_KEY = "a3K8Bx%2r8Y7#xDh"

@OptIn(ExperimentalEncodingApi::class)
internal fun greeEncrypt(json: String, key: String): String {
    val bytes = json.encodeToByteArray()
    val pad = 16 - bytes.size % 16 // PKCS#7
    return Base64.encode(aesEcb(key.encodeToByteArray(), bytes + ByteArray(pad) { pad.toByte() }, encrypt = true))
}

@OptIn(ExperimentalEncodingApi::class)
internal fun greeDecrypt(pack: String, key: String): String =
    aesEcb(key.encodeToByteArray(), Base64.decode(pack), encrypt = false).decodeToString().trimEnd { it < ' ' } // padding

private val selector by lazy { SelectorManager(Dispatchers.IO) }

// One long-lived socket (one source port) for every exchange, like Gree+, instead of a new port per request: a module
// seeing a new client every poll is the suspect (unproven) for it freezing until power-cycled. One reader hands each datagram
// to exchanges waiting on its sender and lets each exchange filter the reply.
private class Waiter<T : Any>(val hosts: Set<String>, val parse: (String) -> T?) {
    val replies = Channel<Pair<String, T>>(Channel.UNLIMITED)
    fun offer(from: String, text: String) { parse(text)?.let { replies.trySend(from to it) } }
}

private val udpLock = Mutex() // guards udpSocket and waiters; held only briefly, never across a wait or a parse
private var udpSocket: BoundDatagramSocket? = null
private val waiters = mutableListOf<Waiter<*>>()
private val udpScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

// The reader closes the socket when reception ends. The next exchange replaces a closed socket.
private suspend fun openSocket(): BoundDatagramSocket = udpLock.withLock {
    udpSocket?.takeUnless { it.isClosed } ?: aSocket(selector).udp().bind().also { socket ->
        udpSocket = socket
        udpScope.launch {
            runCatching {
                for (d in socket.incoming) {
                    val from = ipv4(d.address) ?: continue
                    val text = d.packet.readText()
                    udpLock.withLock { waiters.filter { from in it.hosts } }.forEach { it.offer(from, text) }
                }
            }
            socket.close()
        }
    }
}

/** The sender's raw IPv4 (never a reverse DNS lookup); an IPv4-mapped IPv6 address counts as its IPv4. */
internal fun ipv4(address: SocketAddress): String? {
    val b = (address as? InetSocketAddress)?.resolveAddress() ?: return null
    val mapped = b.size == 16 && (0..9).all { b[it] == 0.toByte() } && b[10] == (-1).toByte() && b[11] == (-1).toByte()
    val v4 = if (mapped) b.copyOfRange(12, 16) else b
    return if (v4.size == 4) v4.joinToString(".") { (it.toInt() and 0xFF).toString() } else null
}

/** Sends one datagram to each host on [port] and collects the replies from those hosts that [parse] takes within [wait]. */
internal suspend fun <T : Any> udpExchange(
    hosts: List<String>, port: Int, message: String, wait: Duration, first: Boolean = false,
    isCurrent: () -> Boolean = { true }, parse: (String) -> T?,
): List<Pair<String, T>> {
    if (!isCurrent()) throw AcUnreachable()
    val socket = openSocket()
    val waiter = Waiter(hosts.toSet(), parse)
    udpLock.withLock { waiters += waiter } // before sending, so even an instant reply finds it
    try {
        var sent = false
        var sendFailure: IOException? = null
        for (host in hosts) {
            try {
                socket.send(Datagram(buildPacket { writeText(message) }, InetSocketAddress(host, port)))
                sent = true
            } catch (e: IOException) {
                if (socket.isClosed) throw e
                sendFailure = e
            }
        }
        if (!sent) sendFailure?.let { throw it }
        val replies = mutableListOf<Pair<String, T>>()
        withTimeoutOrNull(wait) {
            for (r in waiter.replies) {
                replies += r
                if (first) break
            }
        }
        return replies
    } finally {
        withContext(NonCancellable) { udpLock.withLock { waiters -= waiter } }
    }
}


/** A module's decrypted reply: dev (scan), bindok, dat (status) or res (cmd). Loose: modules differ in types. */
@Serializable
internal data class GreeReply(
    val t: Loose = null, val r: Loose = null, val mac: Loose = null, val sub: Loose = null, val cid: Loose = null,
    val key: Loose = null, val name: Loose = null, val ver: Loose = null,
    val mid: Loose = null, val vender: Loose = null, val brand: Loose = null, val catalog: Loose = null,
    val dat: LooseList = null, val opt: LooseList = null, val p: LooseList = null,
    @SerialName("val") val values: LooseList = null,
)

/** Joins a reset module to the home Wi-Fi, sent on its own Wi-Fi. */
@Serializable private class WlanRequest(val psw: String, val ssid: String, val t: String = "wlan", val host: String)

/** The "t" of the module's reply to [request]: scan → dev, bind → bindok, status → dat, cmd → res. */
internal fun greeReplyType(request: JsonObject) = when ((request["t"] as? JsonPrimitive)?.content) {
    "scan" -> "dev"
    "bind" -> "bindok"
    "status" -> "dat"
    else -> "res"
}

/**
 * Gree Wi-Fi modules (Gree, Sinclair, … — what the EWPE Smart app talks to at home): JSON over UDP 7000, AES-128-ECB.
 * Scan and bind use a key every unit shares; binding returns the unit's own key.
 * ponytail: ECB only (module firmware before ~1.21). Newer modules use AES-GCM and just won't bind; add it when one shows up.
 */
internal object Gree : AcProtocol {
    override val id = "gree"
    private const val PORT = 7000
    private val modes = mapOf(AcMode.Auto to 0, AcMode.Cool to 1, AcMode.Dry to 2, AcMode.Fan to 3, AcMode.Heat to 4)
    private val fans = mapOf(AcFan.Auto to 0, AcFan.Low to 1, AcFan.Medium to 3, AcFan.High to 5) // Gree has 5 speeds

    private fun packFor(mac: String, pack: JsonObject, key: String) = json.encodeToString(
        Envelope(cid = "app", i = if (key == GENERIC_KEY) 1 else 0, uid = JsonPrimitive(0), tcid = mac, pack = greeEncrypt(pack.toString(), key)),
    )

    internal fun unpack(reply: String, key: String): GreeReply? = runCatching {
        json.decodeFromString<GreeReply>(greeDecrypt(json.decodeFromString<Packed>(reply).pack!!, key))
    }.getOrNull()

    // UDP: a request or its reply can get lost. Every message here is safe to repeat (commands set absolute values).
    // Filter by reply type and any additional checks the caller supplies.
    private suspend fun request(
        host: String, mac: String, key: String, pack: JsonObject,
        accept: (GreeReply) -> Boolean = { true }, isCurrent: () -> Boolean = { true },
    ): GreeReply {
        val message = packFor(mac, pack, key)
        val want = greeReplyType(pack)
        repeat(2) {
            val reply = try {
                udpExchange(listOf(host), PORT, message, 2.seconds, first = true, isCurrent = isCurrent) { r ->
                    unpack(r, key)?.takeIf { it.t == want && accept(it) }
                }.firstOrNull()?.second
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw AcUnreachable(cause = e)
            }
            reply?.let { return it }
        }
        throw AcUnreachable()
    }

    /** [ac] on the home network, or through the Gree+ account once [withAc] gave up on that. */
    private suspend fun request(
        ac: LinkedAc, pack: JsonObject, accept: (GreeReply) -> Boolean = { true }, isCurrent: () -> Boolean = { true },
    ): GreeReply =
        if (ac.viaCloud) greeCloudRequest(cloudSettings, ac.mac, pack, isCurrent).takeIf(accept) ?: throw AcUnreachable()
        else request(ac.host, ac.mac, ac.secret, pack, accept, isCurrent)

    // The app's one Settings: the Gree+ account is saved there by [AcRepository], and logout clears it there.
    // ponytail: without Koin (tests) it falls back to the default store; pass AcRepository's Settings through
    // AcProtocol if a test ever needs the cloud path with its own.
    private val cloudSettings: Settings get() = KoinPlatform.getKoinOrNull()?.get() ?: defaultSettings
    private val defaultSettings by lazy { Settings() }

    // The cloud path encrypts with the account's own key, so being on the account is enough; [addToCloud] fixes a stale one.
    override fun remote(ac: LinkedAc) = cloudSockets && greeAccount(cloudSettings)?.ac(ac.mac) != null

    private val logged = mutableSetOf<String>()

    internal fun discoveryReply(reply: String, expectedMac: String? = null): GreeReply? =
        unpack(reply, GENERIC_KEY)?.takeIf {
            it.t == "dev" && (expectedMac == null || it.mac.equals(expectedMac, ignoreCase = true))
        }

    // Asks each address directly: some units ignore broadcast scans.
    override suspend fun scan(hosts: List<String>): List<FoundAc> {
        val wifi = currentWifi()
        val replies = udpExchange(hosts, PORT, """{"t":"scan"}""", 3.seconds) { r ->
            discoveryReply(r)?.let { dev -> dev.mac?.let { dev to it } }
        }
        val ap = wifi?.takeIf { it == currentWifi() }?.let { [ssid, bssid] -> hotspot(ssid, bssid) }
        return replies.map { [host, reply] ->
            val [dev, mac] = reply
            if (logged.add(mac)) Log.d("Gree scan reply from $host: $mac, firmware ${dev.ver}")
            discovered(host, mac, dev.name ?: mac, ap)
        }
    }

    internal fun discovered(host: String, mac: String, name: String, connectedHotspot: FoundAc?): FoundAc =
        connectedHotspot?.takeIf { it.host == host && it.mac.equals(mac, ignoreCase = true) }
            ?: FoundAc(id, mac, host, name)

    /** A reset module (MODE + WiFi on the remote) runs its own Wi-Fi and sits at [AP_HOST] on it. */
    const val AP_HOST = "192.168.1.1"

    override suspend fun joinWifi(found: FoundAc, ssid: String, password: String) {
        if (!found.needsWifi || found.ssid == null || found.bssid == null) throw AcUnreachable()
        // The module may leave its hotspot before its reply goes out.
        val message = json.encodeToString(WlanRequest(
            psw = password, ssid = ssid,
            // Without a dispatcher the module never comes online in the Gree cloud, and only a reset fixes that.
            // Signed out: Europe, the only region sign-in uses, so signing in later still works.
            host = greeDispatcher(greeAccount(cloudSettings)?.region ?: GREE_REGION),
        ))
        val reply = exchangeOnWifi(found, AP_PASSWORD, PORT, message)
        if (reply != null && !wifiAccepted(reply)) throw AcUnreachable()
    }

    /** A module's own Wi-Fi is named after the end of its MAC (BSSID f4:91:1e:d4:54:bb: "1ed454bb"). Not a secret:
     *  every Gree Wi-Fi module ships with this password for its setup hotspot (see docs/gree-lan-1.27.3.3.md). */
    private const val AP_PASSWORD = "12345678"

    override fun hotspot(ssid: String, bssid: String): FoundAc? {
        val mac = bssid.replace(":", "").lowercase()
        if (ssid.length != 8 || mac.length != 12 || !mac.endsWith(ssid.lowercase())) return null
        return FoundAc(id, mac, AP_HOST, ssid, ssid, needsWifi = true, bssid = bssid.lowercase())
    }

    /** The module answers {"t":"ret","r":200,…}; a reply without "r" counts as accepted. */
    internal fun wifiAccepted(reply: String) = runCatching {
        json.decodeFromString<GreeReply>(reply).r?.toIntOrNull()?.let { it == 200 } ?: true
    }.getOrDefault(false)

    override suspend fun bind(found: FoundAc): LinkedAc {
        val r = request(found.host, found.mac, GENERIC_KEY, buildJsonObject { put("mac", found.mac); put("t", "bind"); put("uid", 0) })
        return LinkedAc(id, found.mac, found.host, r.key ?: throw AcUnreachable())
    }

    override suspend fun addToCloud(ac: LinkedAc): Boolean {
        val account = greeAccount(cloudSettings) ?: return false
        if (account.ac(ac.mac)?.key == ac.secret) return false
        val dev = udpExchange(listOf(ac.host), PORT, """{"t":"scan"}""", 3.seconds, first = true) {
            discoveryReply(it, ac.mac)
        }.firstOrNull()?.second ?: throw AcUnreachable()
        return greeRegister(cloudSettings, account, ac.mac, ac.secret, dev, currentWifi()?.first)
    }

    override suspend fun status(ac: LinkedAc): AcState {
        val r = request(ac, buildJsonObject {
            put("t", "status"); put("mac", ac.mac); putJsonArray("cols") { listOf("Pow", "Mod", "SetTem", "WdSpd").forEach { add(it) } }
        })
        // An odd reply counts as no reply, so withAc and apply's read-back still recover.
        val v = r.dat?.map { it?.toIntOrNull() ?: throw AcUnreachable() }
            ?.takeIf { it.size >= 4 } ?: throw AcUnreachable()
        if (v[0] !in 0..1 || v[3] !in 0..5) throw AcUnreachable()
        return AcState(
            v[0] == 1,
            modes.entries.firstOrNull { it.value == v[1] }?.key ?: throw AcUnreachable(),
            v[2],
            // 2 and 4 (between the speeds we show) round down.
            fanSpeed(v[3]),
        )
    }

    internal fun fanSpeed(speed: Int) = fans.entries.lastOrNull { it.value <= speed }?.key ?: AcFan.Auto

    internal fun commandValues(change: AcChange) = buildMap {
        change.power?.let { put("Pow", if (it) 1 else 0) }
        change.mode?.let { put("Mod", modes.getValue(it)) }
        change.target?.let { put("SetTem", it) } // SetTem is in Celsius even when the display uses Fahrenheit.
        change.fan?.let { put("WdSpd", fans.getValue(it)) }
    }

    internal fun confirms(reply: GreeReply, sent: Map<String, Int>): Boolean {
        if (reply.t != "res" || reply.r?.toIntOrNull() != 200) return false
        val options = reply.opt ?: return false
        val values = reply.values ?: reply.p ?: return false
        if (options.size != values.size) return false
        val actual = options.zip(values).associate { [option, value] -> option to value?.toIntOrNull() }
        return sent.all { [key, value] -> actual[key] == value }
    }

    override suspend fun apply(ac: LinkedAc, change: AcChange, isCurrent: () -> Boolean): Boolean {
        val values = commandValues(change)
        request(ac, buildJsonObject {
            put("t", "cmd")
            putJsonArray("opt") { values.keys.forEach { add(it) } }
            putJsonArray("p") { values.values.forEach { add(it) } }
        }, accept = { confirms(it, values) }, isCurrent)
        // The shared LAN port can receive an identical acknowledgment from an earlier command.
        return ac.viaCloud
    }
}
