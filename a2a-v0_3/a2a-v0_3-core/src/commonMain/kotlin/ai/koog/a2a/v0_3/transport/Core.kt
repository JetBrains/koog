package ai.koog.a2a.v0_3.transport

import kotlinx.serialization.Serializable
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * A uniquely identifying ID for a request.
 */
@Serializable(with = RequestIdSerializer::class)
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public sealed interface RequestId {
    /**
     * A string representation of the ID.
     */
    @Serializable
    public data class StringId(val value: String) : RequestId

    /**
     * A numeric representation of the ID.
     */
    @Serializable
    public data class NumberId(val value: Long) : RequestId
}

/**
 * Represents a request containing a unique identifier.
 *
 * @property id The unique identifier for the request.
 * @property data The data payload of the request.
 */
@OptIn(ExperimentalUuidApi::class)
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public class Request<T>(
    public val data: T,
    public val id: RequestId = RequestId.StringId(Uuid.random().toString()),
)

/**
 * Represents a response associated with a request identifier.
 *
 * @property id The unique identifier for the request associated with this response.
 * @property data The response data payload.
 */
@OptIn(ExperimentalUuidApi::class)
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public class Response<T>(
    public val data: T,
    public val id: RequestId = RequestId.StringId(Uuid.random().toString()),
)
