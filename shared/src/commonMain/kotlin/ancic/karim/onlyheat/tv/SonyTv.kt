package ancic.karim.onlyheat.tv

import ancic.karim.onlyheat.data.*

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.russhwolf.settings.Settings
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.basicAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.setCookie
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Datagram
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.utils.io.core.buildPacket
import io.ktor.utils.io.core.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

// A Sony Bravia's IP control API (http://<tv>/sony/<service>, JSON-RPC), paired with the PIN the TV shows.
// Used to turn the TV on and switch it to the building's door camera channel.
// ponytail: Sony only; LG (webOS openChannel) is the next brand if anyone asks.

@Serializable
data class SonyTv(
    val host: String, val model: String = "", val mac: String? = null,
    val channelUri: String? = null, val channelName: String? = null,
)

data class TvChannel(val uri: String, val title: String, val number: String)

private fun SonyTv.encode() = json.encodeToString(this)

private fun decodeTv(value: String?) = value?.let { runCatching { json.decodeFromString<SonyTv>(it) }.getOrNull() }

// What the TV's methods answer; only the fields read here.
@Serializable private class InterfaceInfo(val productCategory: Loose = null, val productName: Loose = null, val modelName: Loose = null)
@Serializable private class Nic(val hwAddr: Loose = null, val ipAddrV4: Loose = null)
@Serializable private class Source(val source: Loose = null)
@Serializable private class Content(val uri: Loose = null, val title: Loose = null, val dispNum: Loose = null)
@Serializable private class PowerStatus(val status: Loose = null)
@Serializable private class RpcRequest(val method: String, val id: Int, val version: String, val params: JsonArray)
@Serializable private class RpcReply(val result: JsonArray? = null, val error: LooseList = null)

class TvUnreachable : Exception("TV did not answer")
class WrongTvPin : Exception("TV refused the PIN")
class TvNeedsPairing : Exception("TV forgot this phone")

private const val TV = "tv.sony"
private const val TV_AUTH = "tv.sony.auth" // the "auth" cookie; Sony keeps it 14 days and renews it on use
private const val TV_CLIENT = "tv.sony.client"
private const val TV_SPOTTED = "tv.sony.spotted" // kept, so the Rooms notice (and a close of it) outlasts the next launch's scan

class SonyTvRepository(private val settings: Settings) {
    var tv by mutableStateOf(decodeTv(settings.getStringOrNull(TV)))
        private set

    /** A Sony TV seen on this Wi-Fi while none is set up. */
    var spotted by mutableStateOf(decodeTv(settings.getStringOrNull(TV_SPOTTED)).takeIf { tv == null }) // older runs kept it after setup
        private set

    /** Looks for a TV once none is set up; a TV that's off now keeps the last one seen. */
    suspend fun spot(): SonyTv? {
        if (tv != null) return null
        return find().firstOrNull()?.also { settings.putString(TV_SPOTTED, it.encode()); spotted = it }
    }

    /** The saved TV answers on this Wi-Fi: on, or in standby with its network kept up. Looks it up again by
     *  its MAC if the router gave it a new address. */
    suspend fun responds(): Boolean {
        val host = tv?.host ?: return false
        return client(connectMs = 1_500) { power(host) != null } || relocate() != null
    }

    private var relocated = false

    /** The saved TV at a new address, found by its MAC, and saved there. Once per app run: it scans the whole subnet.
     *  ponytail: a TV without a saved MAC (paired before it was read) isn't looked for; setting it up again saves one. */
    private suspend fun relocate(): String? {
        if (relocated) return null
        val tv = tv ?: return null
        val mac = tv.mac ?: return null
        relocated = true
        val host = find().map { it.host }.filter { it != tv.host }
            .firstOrNull { client(connectMs = 1_500) { interfaces(it) }.any { [hw, _] -> sameMac(hw, mac) } } ?: return null
        Log.d("TV moved: ${tv.host} -> $host")
        Log.i("TV moved to a new address")
        settings.getStringOrNull(authKey(tv.host))?.let { settings.putString(authKey(host), it) }
        save(tv.copy(host = host))
        return host
    }

    private fun save(tv: SonyTv) {
        settings.putString(TV, tv.encode()); settings.remove(TV_SPOTTED)
        this.tv = tv; spotted = null
    }

    fun setChannel(tv: SonyTv, channel: TvChannel) = save(tv.copy(channelUri = channel.uri, channelName = channel.title))

    @OptIn(ExperimentalUuidApi::class)
    private val clientId get() = settings.getStringOrNull(TV_CLIENT)
        ?: "onlyheat:${Uuid.random()}".also { settings.putString(TV_CLIENT, it) }

    private suspend fun <T> client(connectMs: Long = 2_000, block: suspend HttpClient.() -> T): T =
        currentLanConnection().httpClient {
            expectSuccess = false // Sony answers errors in the body, with a matching HTTP status
            install(HttpTimeout) { connectTimeoutMillis = connectMs; requestTimeoutMillis = 8_000 }
        }.use { it.block() }

    /** Every Sony TV on this Wi-Fi, as it answers. */
    suspend fun find(): List<SonyTv> = client(connectMs = 1_500) {
        probeHosts(lanHosts()) { host ->
            attempt { rpc(host, "system", "getInterfaceInformation").result<InterfaceInfo>() }.getOrNull()
                ?.takeIf { it.productCategory == "tv" }
                ?.let { SonyTv(host, listOfNotNull(it.productName, it.modelName).joinToString(" ")) }
        }.filterNotNull()
    }

    /** Asks [host] to show a PIN. false: it paired without one (it already knew this phone). */
    suspend fun requestPin(host: String): Boolean = client {
        val reply = register(host)
        when {
            reply.code == 401 -> true
            reply.cookie != null -> { settings.putString(authKey(host), reply.cookie); false }
            else -> throw reply.failure()
        }
    }

    /** Finishes pairing [found] with the [pin] on its screen. The saved TV is saved at once, keeping its channel;
     *  another one is returned unsaved for [setChannel], so cancelling the channel list keeps the old TV. */
    suspend fun pair(found: SonyTv, pin: String?): SonyTv = client {
        if (pin != null) {
            val reply = register(found.host, pin)
            settings.putString(authKey(found.host), reply.cookie ?: throw if (reply.code == 401) WrongTvPin() else reply.failure())
        }
        // Its MAC for Wake-on-LAN (a TV in deep standby has its HTTP server off): the card with the address we reach it on.
        val nics = attempt { interfaces(found.host) }.getOrDefault(emptyList())
        val mac = (nics.firstOrNull { it.second == found.host } ?: nics.firstOrNull())?.first
        val old = tv?.takeIf { it.host == found.host }
        val paired = found.copy(mac = mac ?: old?.mac, channelUri = old?.channelUri, channelName = old?.channelName)
        if (old != null) save(paired)
        paired
    }

    /** Each network card of [host]: its MAC and IPv4 (none while unused). */
    private suspend fun HttpClient.interfaces(host: String) =
        rpc(host, "system", "getNetworkSettings", param = buildJsonObject { put("netif", "") })
            .results<Nic>().mapNotNull { n -> n.hwAddr?.let { it to n.ipAddrV4 } }

    /** The channels of each tuner (antenna, cable, satellite) in the TV's own order. */
    suspend fun channels(tv: SonyTv): List<TvChannel> = client {
        val host = tv.host
        val sources = rpc(host, "avContent", "getSourceList", param = buildJsonObject { put("scheme", "tv") })
            .orPairing().results<Source>().mapNotNull { it.source }
        sources.flatMap { source ->
            buildList {
                var start = 0 // counts every entry, also those without a uri that aren't kept
                while (true) { // pages of up to 200
                    val page = rpc(host, "avContent", "getContentList", "1.5",
                        param = buildJsonObject { put("uri", source); put("stIdx", start); put("cnt", 200) },
                    ).results<Content>()
                    start += page.size
                    page.forEach { c -> add(TvChannel(c.uri ?: return@forEach, c.title.orEmpty(), c.dispNum.orEmpty())) }
                    if (page.size < 200) break
                }
            }
        }
    }

    /** Turns the TV on (waking it over the network if it sleeps deeply) and switches to the saved channel. */
    suspend fun show() = client {
        var tv = checkNotNull(tv)
        val uri = checkNotNull(tv.channelUri)
        var power = power(tv.host)
        if (power == null) {
            tv.mac?.let { wakeOnLan(it) } ?: throw TvUnreachable()
            // The packet wakes it by MAC wherever it is; awake but not at the saved address, it got a new one.
            power = waitFor(20) { power(tv.host) }
                ?: relocate()?.let { host -> tv = tv.copy(host = host); power(host) }
                ?: throw TvUnreachable()
        }
        // An expired cookie: asking to register would put a PIN on the TV that nobody here can type. Ask the user instead.
        // (Off, the TV answers "illegal state", not 401/403.)
        val playing = rpc(tv.host, "avContent", "getPlayingContentInfo").orPairing()
        register(tv.host).cookie?.let { settings.putString(authKey(tv.host), it) } // renews the 14-day cookie
        val wasOn = power == "active"
        if (!wasOn) {
            rpc(tv.host, "system", "setPowerStatus", param = buildJsonObject { put("status", true) }).orPairing()
            waitFor(10) { power(tv.host)?.takeIf { it == "active" } } // the tuner refuses channels until it's on
        }
        // Waking up, or coming from an app or HDMI, the TV takes the channel but the tuner shows black: tune again
        // once it's settled. Seen on the KD-55XH9077: the first press was black, a second one showed the camera.
        // ponytail: fixed 3 s; lengthen if a slower TV still shows black.
        val tunerWarm = wasOn && attempt { playing.result<Source>().source?.startsWith("tv:") == true }.getOrDefault(false)
        repeat(if (tunerWarm) 1 else 2) { i ->
            if (i > 0) delay(3_000)
            rpc(tv.host, "avContent", "setPlayContent", param = buildJsonObject { put("uri", uri) }).orPairing().result<JsonElement>()
        }
    }

    private suspend fun HttpClient.power(host: String) =
        attempt { rpc(host, "system", "getPowerStatus").result<PowerStatus>().status }.getOrNull()

    private suspend fun <T : Any> waitFor(seconds: Int, check: suspend () -> T?): T? {
        val end = TimeSource.Monotonic.markNow() + seconds.seconds
        while (end.hasNotPassedNow()) { check()?.let { return it }; delay(1_000) }
        return null
    }

    private suspend fun HttpClient.register(host: String, pin: String? = null): Reply {
        val params = buildJsonArray {
            add(buildJsonObject { put("clientid", clientId); put("nickname", "OnlyHeat"); put("level", "private") })
            add(buildJsonArray { add(buildJsonObject { put("value", "yes"); put("function", "WOL") }) })
        }
        return rpc(host, "accessControl", "actRegister", params = params, pin = pin)
    }

    private class Reply(val code: Int?, val body: String, val result: JsonArray?, val cookie: String?)

    private suspend fun HttpClient.rpc(
        host: String, service: String, method: String, version: String = "1.0",
        param: JsonObject? = null, pin: String? = null,
        params: JsonArray = JsonArray(listOfNotNull(param)),
    ): Reply {
        val response = post("http://$host/sony/$service") {
            if (pin != null) basicAuth("", pin)
            else (settings.getStringOrNull(authKey(host)) ?: settings.getStringOrNull(TV_AUTH))?.let { header(HttpHeaders.Cookie, "auth=$it") }
            setBody(json.encodeToString(RpcRequest(method, 1, version, params)))
        }
        val body = response.bodyAsText()
        val reply = json.decodeFromString<RpcReply>(body)
        val code = reply.error?.firstOrNull()?.toIntOrNull() // [code, "message"]
        return Reply(code, body, reply.result, response.setCookie().firstOrNull { it.name == "auth" }?.value)
    }

    // Per TV, so pairing another one that's then cancelled keeps the saved TV's cookie. TV_AUTH: from before, one for all.
    private fun authKey(host: String) = "$TV_AUTH.$host"

    private fun Reply.failure() = Exception("TV error $code: $body")
    private fun Reply.orPairing() = apply { if (code == 401 || code == 403) throw TvNeedsPairing() }
    // "result" is [ ] (nothing), [ {…} ] (one object: getPowerStatus) or [ [ {…}, … ] ] (a list: getContentList).
    private fun Reply.first() = (result ?: throw failure()).firstOrNull()
    private inline fun <reified T> Reply.results(): List<T> = json.decodeFromJsonElement(ObjectsSerializer(serializer<T>()), first() ?: JsonNull)
    private inline fun <reified T> Reply.result(): T = json.decodeFromJsonElement(first() ?: JsonObject(emptyMap()))
}

/** The magic packet: six 0xFF, then the MAC sixteen times. */
internal fun magicPacket(mac: String): ByteArray {
    val bytes = mac.split(':', '-').map { it.toInt(16).toByte() }
    require(bytes.size == 6) { "not a MAC: $mac" }
    return ByteArray(6) { -1 } + List(16) { bytes }.flatten()
}

/** One MAC written either way: aa:bb:… or AA-BB-…. */
internal fun sameMac(a: String, b: String) = a.replace('-', ':').equals(b.replace('-', ':'), ignoreCase = true)

/** The broadcast address of [ip]/[prefix]; null for what isn't an IPv4. */
internal fun broadcastOf(ip: String, prefix: Int): String? {
    val n = (ipv4Octets(ip) ?: return null).fold(0L) { acc, o -> acc shl 8 or o.toLong() }
    val b = n or ((1L shl (32 - prefix)) - 1)
    return (3 downTo 0).joinToString(".") { (b shr (it * 8) and 0xFF).toString() }
}

// iOS refuses broadcasts without the multicast entitlement: logged, and show() then says the TV didn't answer.
private suspend fun wakeOnLan(mac: String) = attempt {
    val packet = magicPacket(mac)
    val targets = localIpv4s().mapNotNull { [ip, prefix] -> broadcastOf(ip, prefix) } + "255.255.255.255"
    SelectorManager(Dispatchers.IO).use { selector ->
        aSocket(selector).udp().bind { broadcast = true }.use { socket ->
            repeat(3) { // UDP: a lost packet is only resent
                targets.distinct().forEach { socket.send(Datagram(buildPacket { writeFully(packet) }, InetSocketAddress(it, 9))) }
                delay(200)
            }
        }
    }
}.onFailure { Log.w("Wake-on-LAN failed", it) }
