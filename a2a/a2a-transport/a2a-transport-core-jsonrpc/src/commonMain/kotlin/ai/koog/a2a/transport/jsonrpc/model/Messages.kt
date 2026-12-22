@file:Suppress("MissingKDocForPublicAPI")

package ai.koog.a2a.transport.jsonrpc.model

import ai.koog.a2a.transport.jsonrpc.serialization.JsonRpcErrorResponseSerializer
import ai.koog.a2a.transport.jsonrpc.serialization.JsonRpcMessageSerializer
import ai.koog.a2a.transport.jsonrpc.serialization.JsonRpcResponseSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/**
 * Default JSON-RPC version.
 */
public const val JSONRPC_VERSION: String = "2.0"

@Serializable(with = JsonRpcMessageSerializer::class)
public sealed interface JsonRpcMessage {
    public val jsonrpc: String
}

@Serializable(with = JsonRpcResponseSerializer::class)
public sealed interface JsonRpcResponse : JsonRpcMessage

@Serializable
public data class JsonRpcRequest(
    public val id: RequestId,
    val method: String,
    val params: JsonElement = JsonNull,
    override val jsonrpc: String,
) : JsonRpcMessage

@Serializable
public data class JsonRpcNotification(
    val method: String,
    val params: JsonElement = JsonNull,
    override val jsonrpc: String,
) : JsonRpcMessage

@Serializable
public data class JsonRpcSuccessResponse(
    public val id: RequestId,
    public val result: JsonElement = JsonNull,
    override val jsonrpc: String,
) : JsonRpcResponse

@Serializable
public data class JsonRpcError(
    val code: Int,
    val message: String,
    val data: JsonElement = JsonNull,
)

@Serializable(with = JsonRpcErrorResponseSerializer::class)
public data class JsonRpcErrorResponse(
    public val id: RequestId?,
    public val error: JsonRpcError,
    override val jsonrpc: String,
) : JsonRpcResponse
