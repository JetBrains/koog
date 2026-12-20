@file:Suppress("MissingKDocForPublicAPI")

package ai.koog.a2a.v0_3.transport.jsonrpc.model

import ai.koog.a2a.v0_3.transport.RequestId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/**
 * Default JSON-RPC version.
 */
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public const val JSONRPC_VERSION: String = "2.0"

@Serializable(with = JSONRPCMessageSerializer::class)
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public sealed interface JSONRPCMessage {
    public val jsonrpc: String
}

@Serializable(with = JSONRPCResponseSerializer::class)
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public sealed interface JSONRPCResponse : JSONRPCMessage

@Serializable
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public data class JSONRPCRequest(
    public val id: RequestId,
    val method: String,
    val params: JsonElement = JsonNull,
    override val jsonrpc: String,
) : JSONRPCMessage

@Serializable
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public data class JSONRPCNotification(
    val method: String,
    val params: JsonElement = JsonNull,
    override val jsonrpc: String,
) : JSONRPCMessage

@Serializable
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public data class JSONRPCSuccessResponse(
    public val id: RequestId,
    public val result: JsonElement = JsonNull,
    override val jsonrpc: String,
) : JSONRPCResponse

@Serializable
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public data class JSONRPCError(
    val code: Int,
    val message: String,
    val data: JsonElement = JsonNull,
)

@Serializable
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public data class JSONRPCErrorResponse(
    public val id: RequestId?,
    public val error: JSONRPCError,
    override val jsonrpc: String,
) : JSONRPCResponse
