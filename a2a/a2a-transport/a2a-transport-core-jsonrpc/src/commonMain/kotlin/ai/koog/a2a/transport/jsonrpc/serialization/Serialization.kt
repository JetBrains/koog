@file:Suppress("MissingKDocForPublicAPI")

package ai.koog.a2a.transport.jsonrpc.serialization

import ai.koog.a2a.transport.jsonrpc.model.JsonRpcError
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcErrorResponse
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcMessage
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcNotification
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcRequest
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcResponse
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcSuccessResponse
import ai.koog.a2a.transport.jsonrpc.model.RequestId
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonContentPolymorphicSerializer
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

public val JSONRPCJson: Json = Json {
    explicitNulls = false
    encodeDefaults = false
    ignoreUnknownKeys = true
}

public object JsonRpcMessageSerializer : JsonContentPolymorphicSerializer<JsonRpcMessage>(JsonRpcMessage::class) {
    override fun selectDeserializer(element: JsonElement): DeserializationStrategy<JsonRpcMessage> {
        val jsonObject = element.jsonObject

        return when {
            "method" in jsonObject -> when {
                "id" in jsonObject -> JsonRpcRequest.serializer()
                else -> JsonRpcNotification.serializer()
            }

            else -> JsonRpcResponseSerializer
        }
    }
}

public object JsonRpcResponseSerializer : JsonContentPolymorphicSerializer<JsonRpcResponse>(JsonRpcResponse::class) {
    override fun selectDeserializer(element: JsonElement): DeserializationStrategy<JsonRpcResponse> {
        val jsonObject = element.jsonObject

        return when {
            "error" in jsonObject -> JsonRpcErrorResponse.serializer()
            else -> JsonRpcSuccessResponse.serializer()
        }
    }
}

/**
 * Serializer for [JsonRpcErrorResponse] that always encodes `id`, as `null` when the request id is unknown, as
 * JSON-RPC 2.0 requires.
 *
 * The generated serializer would drop it, because [JSONRPCJson] has `explicitNulls = false`.
 */
public object JsonRpcErrorResponseSerializer : KSerializer<JsonRpcErrorResponse> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("JsonRpcErrorResponse") {
        element("id", RequestIdSerializer.descriptor.nullable)
        element("error", JsonRpcError.serializer().descriptor)
        element<String>("jsonrpc")
    }

    override fun deserialize(decoder: Decoder): JsonRpcErrorResponse {
        val jsonDecoder = decoder as? JsonDecoder ?: throw SerializationException("Can only deserialize JSON")
        val json = jsonDecoder.json
        val jsonObject = jsonDecoder.decodeJsonElement().jsonObject

        return JsonRpcErrorResponse(
            id = jsonObject["id"]
                ?.takeIf { it !is JsonNull }
                ?.let { json.decodeFromJsonElement(RequestIdSerializer, it) },
            error = jsonObject["error"]
                ?.let { json.decodeFromJsonElement(JsonRpcError.serializer(), it) }
                ?: throw SerializationException("Missing 'error' in JSON-RPC error response"),
            jsonrpc = (jsonObject["jsonrpc"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?: throw SerializationException("Missing 'jsonrpc' in JSON-RPC error response"),
        )
    }

    override fun serialize(encoder: Encoder, value: JsonRpcErrorResponse) {
        val jsonEncoder = encoder as? JsonEncoder ?: throw SerializationException("Can only serialize JSON")
        val json = jsonEncoder.json

        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put(
                    "id",
                    when (val id = value.id) {
                        is RequestId.StringId -> JsonPrimitive(id.value)
                        is RequestId.NumberId -> JsonPrimitive(id.value)
                        null -> JsonNull
                    }
                )
                put("error", json.encodeToJsonElement(JsonRpcError.serializer(), value.error))
                put("jsonrpc", value.jsonrpc)
            }
        )
    }
}

public object RequestIdSerializer : KSerializer<RequestId> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("RequestId")

    override fun deserialize(decoder: Decoder): RequestId {
        val jsonDecoder = decoder as? JsonDecoder ?: error("Can only deserialize JSON")

        return when (val element = jsonDecoder.decodeJsonElement()) {
            is JsonPrimitive -> when {
                element.isString -> RequestId.StringId(element.content)
                element.longOrNull != null -> RequestId.NumberId(element.long)
                else -> throw SerializationException("Invalid RequestId type")
            }

            else -> throw SerializationException("Invalid RequestId format")
        }
    }

    override fun serialize(encoder: Encoder, value: RequestId) {
        val jsonEncoder = encoder as? JsonEncoder ?: throw SerializationException("Can only serialize JSON")
        when (value) {
            is RequestId.StringId -> jsonEncoder.encodeString(value.value)
            is RequestId.NumberId -> jsonEncoder.encodeLong(value.value)
        }
    }
}
