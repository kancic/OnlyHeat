package ancic.karim.onlyheat.data

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock

/** Every API here: replies carry more than we read; nulls aren't sent, defaults (like "t") are. */
internal val json = Json { ignoreUnknownKeys = true; explicitNulls = false; coerceInputValues = true; encodeDefaults = true }

/** Any JSON value as text: "21.5", 21.5 and true read as text; null, "", "null", objects and arrays as null.
 *  The TTO server mixes strings, numbers, booleans and nulls for the same kinds of values; Gree modules leave fields blank. */
internal typealias Loose = @Serializable(LooseSerializer::class) String?

internal object LooseSerializer : KSerializer<String?> {
    override val descriptor = PrimitiveSerialDescriptor("Loose", PrimitiveKind.STRING).nullable
    override fun deserialize(decoder: Decoder): String? = (decoder as JsonDecoder).decodeJsonElement().looseText()
    override fun serialize(encoder: Encoder, value: String?) = if (value == null) encoder.encodeNull() else encoder.encodeString(value)
}

private fun JsonElement.looseText() = (this as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() && it != "null" }

internal fun Loose.num() = this?.toDoubleOrNull()
internal fun Loose.bool() = this?.lowercase() in setOf("1", "true")

/** A list of objects that never fails the reply around it: anything but an array reads as empty, and entries that
 *  aren't objects (or don't fit [T]) are skipped. The servers here send false, "" or null where a list is empty. */
internal typealias Objects<T> = @Serializable(ObjectsSerializer::class) List<T>

internal class ObjectsSerializer<T>(private val element: KSerializer<T>) : KSerializer<List<T>> {
    private val list = ListSerializer(element)
    override val descriptor = list.descriptor
    override fun deserialize(decoder: Decoder): List<T> {
        val d = decoder as JsonDecoder
        return (d.decodeJsonElement() as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .mapNotNull { runCatching { d.json.decodeFromJsonElement(element, it) }.getOrNull() }
    }
    override fun serialize(encoder: Encoder, value: List<T>) = list.serialize(encoder, value)
}

/** A list of Loose values; anything but an array reads as null, so one odd field doesn't drop a Gree module's reply. */
internal typealias LooseList = @Serializable(LooseListSerializer::class) List<String?>?

internal object LooseListSerializer : KSerializer<List<String?>?> {
    private val list = ListSerializer(LooseSerializer)
    override val descriptor = list.descriptor.nullable
    override fun deserialize(decoder: Decoder): List<String?>? =
        ((decoder as JsonDecoder).decodeJsonElement() as? JsonArray)?.map { it.looseText() }
    override fun serialize(encoder: Encoder, value: List<String?>?) = if (value == null) encoder.encodeNull() else list.serialize(encoder, value)
}

internal fun nowSeconds() = Clock.System.now().epochSeconds

// Settings only hold strings: maps as "k=v,k=v", sets as "a,b".
internal fun <V> encodeMap(m: Map<String, V>, enc: (V) -> String) = m.entries.joinToString(",") { "${it.key}=${enc(it.value)}" }
internal fun decodeMap(v: String) = v.split(',').filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
internal fun decodeSet(v: String) = v.split(',').filter { it.isNotEmpty() }.toSet()
