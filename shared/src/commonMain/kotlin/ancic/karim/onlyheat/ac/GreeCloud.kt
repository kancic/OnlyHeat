package ancic.karim.onlyheat.ac

import ancic.karim.onlyheat.data.Log
import ancic.karim.onlyheat.data.Loose
import ancic.karim.onlyheat.data.Objects
import ancic.karim.onlyheat.data.attempt
import ancic.karim.onlyheat.data.bool
import ancic.karim.onlyheat.data.json
import com.russhwolf.settings.Settings
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

// A Gree+ / EWPE Smart account reaches a paired AC away from home: the same "pack" messages as on the LAN, relayed
// by Gree's cloud. Protocol: docs/gree-cloud-api-1.27.3.3.md. Only the uid and token are kept, never the password.

internal expect fun md5(data: ByteArray): ByteArray

/** A blocking byte stream, available only inside [withCloudSocket]. */
internal interface CloudSocket {
    fun write(bytes: ByteArray)
    /** The next byte, or -1 at the end of the stream. */
    fun read(): Int
}

/** Runs blocking socket I/O off the caller thread and closes the connection on cancellation. */
internal expect suspend fun <T> withCloudSocket(host: String, port: Int, tls: Boolean, exchange: (CloudSocket) -> T): T?

/** ponytail: iOS has no cloud sockets yet (it'd need NWConnection); the account is hidden there. */
internal expect val cloudSockets: Boolean
internal expect fun <T> withGreeAccountLock(block: () -> T): T

private const val APP_ID = "4920681951525131286"
private const val APP_HASH = "0fa513124aa97781d1f3f40d61ca1a89"
private const val HTTP_KEY = "#G\$&^jgfujy6ujxt"
private const val GREE_CLOUD = "gree.cloud"
internal const val GREE_REGION = "eu"

/** One AC on the account. [module]: its Wi-Fi module's MAC, which the cloud addresses. [ver]: the module's protocol. */
@Serializable
internal data class CloudAc(val mac: String, val module: String, val key: String, val ver: String? = null)

/** Kept in settings as JSON. */
@Serializable
internal data class GreeAccount(
    val region: String, val user: String, val uid: JsonPrimitive, val token: String, val acs: List<CloudAc>,
    val sessionId: String? = null,
)

// The account API's replies (decrypted); only the fields read here.
@Serializable private class EncryptedReply(val enRes: Loose = null)
@Serializable private class AccountStatus(val r: Loose = null, val msg: Loose = null)
@Serializable private class LoginReply(val uid: JsonPrimitive? = null, val token: Loose = null, val data: JsonElement? = null)
@Serializable private class HomesReply(val home: Objects<HomeEntry> = emptyList())
@Serializable private class HomeEntry(val id: JsonPrimitive? = null)
@Serializable private class RoomsReply(val rooms: Objects<RoomDevs> = emptyList())
@Serializable private class RoomDevs(val devs: Objects<Dev> = emptyList())
@Serializable private class Dev(val mac: Loose = null, val pmac: Loose = null, val key: Loose = null, val ver: Loose = null)
@Serializable private class OnlineReply(val online: Objects<Online> = emptyList())
@Serializable private class Online(val mac: Loose = null, val svr: Loose = null, val isSSL: Loose = null)
@Serializable private class ApiBlock(val appId: String, val r: Long, val t: String, val vc: String)

/** One AC in /App/BindDev. */
@Serializable
internal class BindDev(
    val homeId: JsonElement, val mac: String, val key: String, val mid: String, val vender: String,
    val brand: String, val catalog: String, val name: String, val ver: String, val ssid: String,
)

/** The message around an encrypted pack on the LAN, fields in the order Gree+ sends them there. */
@Serializable
internal class Envelope(val cid: String, val i: Int, val t: String = "pack", val uid: JsonPrimitive, val tcid: String, val pack: String)

/** Only the encrypted pack of a reply. */
@Serializable internal class Packed(val pack: Loose = null)

class GreeCloudError(message: String) : Exception(message)

@OptIn(ExperimentalStdlibApi::class)
private fun md5Hex(s: String) = md5(s.encodeToByteArray()).toHexString()

internal fun loginHash(password: String, t: String) = md5Hex(md5Hex(md5Hex(password) + password) + t)

/** The account API's request time: UTC "yyyy-MM-dd HH:mm:ss". */
internal fun apiTime(epochSeconds: Long): String {
    val d = kotlin.time.Instant.fromEpochSeconds(epochSeconds).toLocalDateTime(TimeZone.UTC)
    fun two(n: Int) = n.toString().padStart(2, '0')
    return "${d.year}-${two(d.month.number)}-${two(d.day)} ${two(d.hour)}:${two(d.minute)}:${two(d.second)}"
}

/** The request body before encryption: [fields] plus the "api" block and the "datVc" digest over [signed]. */
internal fun accountBody(
    epochSeconds: Long, fields: (t: String) -> Map<String, JsonElement>, signed: List<String>, extra: List<String> = emptyList(),
): JsonObject {
    val t = apiTime(epochSeconds)
    val f = fields(t)
    fun text(e: JsonElement) = if (e is JsonArray) e.joinToString("_") { it.jsonPrimitive.content } else e.jsonPrimitive.content
    return buildJsonObject {
        put("api", json.encodeToJsonElement(ApiBlock(APP_ID, epochSeconds, t, md5Hex("${APP_ID}_${APP_HASH}_${t}_$epochSeconds"))))
        f.forEach { (k, v) -> put(k, v) }
        put("datVc", md5Hex(APP_HASH + "_" + (signed.map { text(f.getValue(it)) } + extra).joinToString("_")))
    }
}

private suspend inline fun <reified T> accountPost(
    region: String, path: String, signed: List<String>, extra: List<String> = emptyList(), noinline fields: (t: String) -> Map<String, JsonElement>,
): T = json.decodeFromJsonElement(accountPostJson(region, path, signed, extra, fields))

/** The decrypted reply, once its "r" isn't an error. */
private suspend fun accountPostJson(
    region: String, path: String, signed: List<String>, extra: List<String>, fields: (t: String) -> Map<String, JsonElement>,
): JsonElement {
    val body = accountBody(Clock.System.now().epochSeconds, fields, signed, extra)
    val reply = HttpClient().use { http ->
        http.post("https://${region}grih.gree.com$path") {
            header("Gaen1", "5ac2bdf935bcca70")
            header("Charset", "utf-8")
            setBody(TextContent(greeEncrypt(body.toString(), HTTP_KEY), ContentType.Application.FormUrlEncoded))
        }.bodyAsText()
    }
    val pack = json.decodeFromString<EncryptedReply>(reply).enRes ?: throw GreeCloudError("$path: no reply")
    val text = json.parseToJsonElement(greeDecrypt(pack, HTTP_KEY))
    val status = json.decodeFromJsonElement<AccountStatus>(text)
    val code = status.r?.toIntOrNull()
    if (code != null && code != 200) throw GreeCloudError("$path: $code ${status.msg.orEmpty()}")
    return text
}

/** Signs in and keeps the account's ACs. ponytail: Europe only (eugrih); add a region picker for accounts elsewhere. */
internal suspend fun greeSignIn(s: Settings, user: String, password: String, region: String = GREE_REGION) {
    val login = accountPost<LoginReply>(region, "/App/UserLoginV2", listOf("user", "psw", "t")) { t ->
        mapOf("user" to JsonPrimitive(user), "psw" to JsonPrimitive(loginHash(password, t)), "t" to JsonPrimitive(t))
    }
    val data = if (login.uid != null) login else (login.data as? JsonObject)?.let { json.decodeFromJsonElement<LoginReply>(it) } ?: login
    val uid = data.uid ?: throw GreeCloudError("login: no uid")
    val token = data.token ?: throw GreeCloudError("login: no token")
    val auth = mapOf("token" to JsonPrimitive(token), "uid" to uid)
    val homes = accountPost<HomesReply>(region, "/App/GetHomes", listOf("token", "uid")) { auth }.home
    val acs = homes.flatMap { home ->
        val homeId = home.id ?: return@flatMap emptyList()
        accountPost<RoomsReply>(region, "/App/GetDevsInRoomsOfHomeV2", listOf("token", "uid", "homeId")) { auth + ("homeId" to homeId) }
            .rooms.flatMap { it.devs }.mapNotNull { dev ->
                val mac = dev.mac ?: return@mapNotNull null
                CloudAc(mac, dev.pmac ?: mac, dev.key ?: return@mapNotNull null, dev.ver)
            }
    }
    Log.i("Gree account: ${acs.size} ACs, modules " + acs.joinToString { it.ver ?: "?" })
    withGreeAccountLock { s.save(GreeAccount(region, user, uid, token, acs, Uuid.random().toString())) }
}

private fun Settings.save(a: GreeAccount) = putString(GREE_CLOUD, json.encodeToString(a))

/** The Gree server a module reports to; Gree+ hands it over with the home Wi-Fi. Matches every disHost in
 *  https://globalgrih.gree.com/App/GetRegion (2026-12-02). */
internal fun greeDispatcher(region: String) = if (region.isEmpty()) "dis.gree.com" else "$region.dis.gree.com"

/** The /App/BindDev device entry and its datVc tail, from the module's scan reply [dev] and its LAN [key]. */
internal fun bindDevEntry(homeId: JsonElement, mac: String, key: String, dev: GreeReply, ssid: String?): Pair<BindDev, List<String>> {
    val mid = dev.mid.orEmpty()
    val vender = dev.vender.orEmpty()
    val entry = BindDev(
        homeId, mac, key, mid, vender, dev.brand.orEmpty(), dev.catalog.orEmpty(), dev.name ?: mac, dev.ver.orEmpty(), ssid.orEmpty(),
    )
    return entry to listOf(mac, key, mid, vender)
}

/** Adds an AC to the signed-in account's first home. A reset gives the module a new key, so the MAC is registered again.
 *  ponytail: first home only; ask which home if an account ever has several. */
internal suspend fun greeRegister(s: Settings, account: GreeAccount, mac: String, key: String, dev: GreeReply, ssid: String?): Boolean {
    val current = currentGreeAccount(s, account) ?: return false
    if (current.ac(mac)?.key == key) return false
    val auth = mapOf("token" to JsonPrimitive(account.token), "uid" to account.uid)
    val homes = accountPost<HomesReply>(account.region, "/App/GetHomes", listOf("token", "uid")) { auth }.home
    val homeId = homes.firstOrNull()?.id ?: throw GreeCloudError("no home on the account")
    val (entry, signed) = bindDevEntry(homeId, mac, key, dev, ssid)
    if (currentGreeAccount(s, account) == null) return false
    accountPost<AccountStatus>(account.region, "/App/BindDev", listOf("token", "uid"), signed) { auth + ("devs" to json.encodeToJsonElement(listOf(entry))) }
    return saveGreeRegistration(s, account, mac, key, dev.ver).also { if (it) Log.d("Gree account: added $mac") }
}

internal fun saveGreeRegistration(
    s: Settings, account: GreeAccount, mac: String, key: String, ver: String?,
): Boolean = withGreeAccountLock {
    val current = currentGreeAccount(s, account) ?: return@withGreeAccountLock false
    // Keep the module MAC sign-in read (pmac): the cloud's MQTT topics use it. A new AC: its own MAC until next sign-in.
    val old = current.ac(mac)
    val added = CloudAc(mac, old?.module ?: mac, key, ver ?: old?.ver)
    s.save(current.copy(acs = current.acs.filterNot { it.mac.equals(mac, ignoreCase = true) } + added))
    true
}

private fun currentGreeAccount(s: Settings, account: GreeAccount): GreeAccount? =
    greeAccount(s)?.takeIf { it.copy(acs = account.acs) == account }

internal fun greeSignOut(s: Settings, account: GreeAccount? = null) = withGreeAccountLock {
    if (account == null || currentGreeAccount(s, account) != null) s.remove(GREE_CLOUD)
}

internal fun greeAccount(s: Settings): GreeAccount? =
    runCatching { json.decodeFromString<GreeAccount>(s.getStringOrNull(GREE_CLOUD) ?: return null) }.getOrNull()

internal fun GreeAccount.ac(mac: String) = acs.firstOrNull { it.mac.equals(mac, ignoreCase = true) }

/** Modules before protocol 3.2 talk through a per-device gateway; newer ones and unknown versions through MQTT. */
internal fun usesMqtt(ver: String?): Boolean {
    val (major, minor) = Regex("""(\d+)\.(\d+)""").find(ver?.substringAfterLast('V') ?: return true)?.destructured ?: return true
    return major.toInt() > 3 || (major.toInt() == 3 && minor.toInt() >= 2)
}

internal fun CloudAc.matchesReply(reply: GreeReply): Boolean {
    // Some V3.2 modules send their internal ID in "mac" and the cloud MAC in "cid".
    val ids = listOfNotNull(reply.mac, reply.sub, reply.cid)
    return ids.isEmpty() || ids.any { it.equals(mac, ignoreCase = true) }
}

/** [inner] sent to the AC [mac] through the cloud; its decrypted reply ("dat" for a status, "res" for a command). */
internal suspend fun greeCloudRequest(s: Settings, mac: String, inner: JsonObject, isCurrent: () -> Boolean): GreeReply {
    val account = greeAccount(s) ?: throw AcUnreachable()
    val ac = account.ac(mac) ?: throw AcUnreachable()
    val want = greeReplyType(inner)
    val pack = greeEncrypt(inner.toString(), ac.key)
    // By hand: the cloud's key order differs from the LAN's (Envelope).
    fun envelope(cid: String) = buildJsonObject {
        put("t", "pack"); put("i", 0); put("uid", account.uid); put("cid", cid); put("tcid", ac.mac); put("pack", pack)
    }.toString()
    fun open(reply: String?) = reply?.let { Gree.unpack(it, ac.key) }
        ?.takeIf { it.t == want && ac.matchesReply(it) }
    val mqtt = suspend {
        val cid = Random.nextLong(1_000_000_000, 10_000_000_000).toString()
        mqttExchange(s, account, ac, envelope(cid), isCurrent, ::open)
    }
    val gateway = suspend {
        gatewayServer(account, ac)?.let { (host, port, tls) -> open(lineExchange(host, port, tls, envelope("app"), isCurrent)) }
    }
    // The reference client tries the other way too when the first doesn't answer.
    val ways = if (usesMqtt(ac.ver)) listOf("MQTT" to mqtt, "gateway" to gateway) else listOf("gateway" to gateway, "MQTT" to mqtt)
    for ((name, way) in ways) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) throw AcUnreachable()
        val reply = attempt { way() }.onFailure {
            currentCoroutineContext().ensureActive()
            Log.w("Gree cloud $name failed", it)
        }.getOrNull()
        if (reply != null) return reply
    }
    throw AcUnreachable()
}

private suspend fun gatewayServer(account: GreeAccount, ac: CloudAc): Triple<String, Int, Boolean>? {
    val online = accountPost<OnlineReply>(account.region, "/App/QueryOnline", listOf("token", "uid", "macs")) {
        mapOf("token" to JsonPrimitive(account.token), "uid" to account.uid, "macs" to JsonArray(listOf(JsonPrimitive(ac.mac))))
    }.online
    val entry = online.firstOrNull { it.mac.equals(ac.mac, ignoreCase = true) } ?: return null
    val svr = entry.svr?.takeIf { ':' in it } ?: return null
    val tls = entry.isSSL.bool()
    return Triple(svr.substringBeforeLast(':'), svr.substringAfterLast(':').toInt(), tls)
}

/** One newline-terminated JSON line out, one back. */
internal suspend fun lineExchange(host: String, port: Int, tls: Boolean, message: String, isCurrent: () -> Boolean): String? =
    withCloudSocket(host, port, tls) { socket ->
        if (!isCurrent()) throw AcUnreachable()
        socket.write((message + "\n").encodeToByteArray())
        val line = ArrayList<Byte>()
        while (true) {
            val b = socket.read()
            if (b == -1 || b == '\n'.code) break
            line += b.toByte()
        }
        line.toByteArray().decodeToString().ifBlank { null }
    }

// ---------- MQTT 3.1.1: just enough for one request and its reply ----------

internal fun mqttLength(n: Int): ByteArray {
    val out = ArrayList<Byte>()
    var x = n
    do {
        var b = x % 128
        x /= 128
        if (x > 0) b = b or 0x80
        out += b.toByte()
    } while (x > 0)
    return out.toByteArray()
}

internal fun mqttString(s: String) = s.encodeToByteArray().let { byteArrayOf((it.size shr 8).toByte(), it.size.toByte()) + it }

internal fun mqttPacket(type: Int, body: ByteArray) = byteArrayOf(type.toByte()) + mqttLength(body.size) + body

internal fun mqttConnect(clientId: String, user: String, password: String) = mqttPacket(
    0x10,
    mqttString("MQTT") + byteArrayOf(4, 0xC2.toByte(), 0, 60) + // level 4, user + password + clean session, keepalive 60 s
        mqttString(clientId) + mqttString(user) + mqttString(password),
)

/** A PUBLISH packet's topic and payload; [body] is everything after the fixed header. */
internal fun mqttPublished(header: Int, body: ByteArray): Pair<String, ByteArray> {
    val topicLength = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
    val qos = (header shr 1) and 3
    val start = 2 + topicLength + (if (qos > 0) 2 else 0)
    return body.copyOfRange(2, 2 + topicLength).decodeToString() to body.copyOfRange(start, body.size)
}

private fun CloudSocket.readPacket(): Pair<Int, ByteArray> {
    val header = read().takeIf { it >= 0 } ?: throw AcUnreachable()
    var length = 0
    var shift = 0
    do {
        val b = read().takeIf { it >= 0 } ?: throw AcUnreachable()
        length = length or ((b and 0x7F) shl shift)
        shift += 7
    } while (b and 0x80 != 0)
    return header to ByteArray(length) { read().takeIf { b -> b >= 0 }?.toByte() ?: throw AcUnreachable() }
}

/** Publishes [message] for [ac]'s module and returns the first reply on its response topic that [accept]s, within 10 s. */
private suspend fun <T> mqttExchange(
    s: Settings, account: GreeAccount, ac: CloudAc, message: String, isCurrent: () -> Boolean, accept: (String) -> T?,
): T? {
    val host = if (account.region.isEmpty()) "mqtt.gree.com" else "mqtt-${account.region}.gree.com"
    val response = "response/${ac.module}"
    return withCloudSocket(host, 1984, tls = true) { socket ->
        socket.write(mqttConnect("app_" + Random.nextLong().toULong().toString(16).padStart(16, '0'), account.uid.content, account.token))
        val (type, ack) = socket.readPacket()
        if (type != 0x20 || ack.size < 2) throw AcUnreachable()
        if (ack[1].toInt() == 4 || ack[1].toInt() == 5) { // bad user name or password: the token ran out
            Log.i("Gree cloud: token refused, signing out")
            greeSignOut(s, account)
            throw AcUnreachable()
        }
        if (ack[1].toInt() != 0) throw AcUnreachable()
        socket.write(mqttPacket(0x82, byteArrayOf(0, 1) + mqttString("$response/#") + byteArrayOf(1)))
        if (!isCurrent()) throw AcUnreachable()
        socket.write(mqttPacket(0x32, mqttString("request/${ac.module}") + byteArrayOf(0, 2) + message.encodeToByteArray()))
        val deadline = TimeSource.Monotonic.markNow() + 10.seconds
        while (deadline.hasNotPassedNow()) {
            val (header, body) = socket.readPacket()
            if (header shr 4 != 3) continue // SUBACK, PUBACK
            if ((header shr 1) and 3 > 0) { // QoS 1: acknowledge it
                val topicLength = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
                socket.write(byteArrayOf(0x40, 2, body[2 + topicLength], body[3 + topicLength]))
            }
            val (topic, payload) = mqttPublished(header, body)
            if (topic == response || topic.startsWith("$response/")) {
                accept(payload.decodeToString())?.let { return@withCloudSocket it }
            }
        }
        null
    }
}
