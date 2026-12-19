package ai.koog.a2a.exceptions

import ai.koog.a2a.serialization.ErrorDataSerializer
import ai.koog.a2a.serialization.GenericErrorDataSerializer
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Error data entry identified by a `@type` key.
 *
 * It is used in the data array of error responses, e.g. the `data` of a JSON-RPC error object, as per the
 * [A2A spec](https://a2a-protocol.org/v1.0.1/specification/#332-error-handling).
 */
@Serializable(with = ErrorDataSerializer::class)
public sealed interface ErrorData {
    /**
     * The `@type` discriminator for error data entry.
     */
    @SerialName(TYPE_KEY)
    public val type: String

    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public const val TYPE_KEY: String = "@type"
    }
}

/**
 * Representation of Google's [ErrorInfo](https://github.com/googleapis/googleapis/blob/591ae025072c1608bd7b38039feeb296f640605a/google/rpc/error_details.proto#L51)
 * gRPC object, according to the A2A protocol.
 *
 * @property reason The reason of the error, unique within the [domain].
 * @property domain The domain of the [reason]. [A2A_DOMAIN] identifies the reasons defined by the protocol; use your
 * own domain for custom ones. Always encoded.
 * @property metadata Additional structured details about the error.
 */
@Serializable
public data class ErrorInfo(
    public val reason: String,
    @EncodeDefault
    public val domain: String = A2A_DOMAIN,
    public val metadata: Map<String, String>? = null,
) : ErrorData {
    @EncodeDefault
    @SerialName(ErrorData.TYPE_KEY)
    override val type: String = TYPE

    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public const val TYPE: String = "type.googleapis.com/google.rpc.ErrorInfo"

        /**
         * The [domain] of the reasons defined by the A2A protocol, see [A2AErrorReasons].
         */
        public const val A2A_DOMAIN: String = "a2a-protocol.org"
    }
}

/**
 * Representation of Google's [BadRequest](https://github.com/googleapis/googleapis/blob/591ae025072c1608bd7b38039feeb296f640605a/google/rpc/error_details.proto#L236)
 * gRPC object, according to the A2A protocol.
 *
 * @property fieldViolations The violations of the request fields that made the request invalid.
 */
@Serializable
public data class BadRequest(
    public val fieldViolations: List<FieldViolation>,
) : ErrorData {
    @EncodeDefault
    @SerialName(ErrorData.TYPE_KEY)
    override val type: String = TYPE

    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public const val TYPE: String = "type.googleapis.com/google.rpc.BadRequest"
    }

    /**
     * A violation of a single request field.
     *
     * @property field The path of the invalid field within the request.
     * @property description What is wrong with the field value.
     * @property reason A machine-readable reason for the violation, unique within the domain of the error.
     */
    @Serializable
    public data class FieldViolation(
        public val field: String,
        public val description: String,
        public val reason: String? = null,
    )
}

/**
 * Generic error data entry for all other unknown and custom error types.
 *
 * @property raw The original raw JSON object representing error data.
 */
@Serializable(with = GenericErrorDataSerializer::class)
public data class GenericErrorData(
    public val raw: JsonObject,
    override val type: String,
) : ErrorData
