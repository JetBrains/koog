package ai.koog.agents.a2a.core

import ai.koog.prompt.message.MessageMetaInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * Key used to store [MessageA2AMetadata] in [ai.koog.prompt.message.MessageMetaInfo.metadata]
 */
public const val MESSAGE_A2A_METADATA_KEY: String = "a2a_metadata"

/**
 * Represents additional A2A-related message metadata stored in [ai.koog.prompt.message.MessageMetaInfo.metadata].
 * For more info on message-level fields, check [ai.koog.a2a.model.Message].
 *
 * @property messageId The ID of the A2A message.
 * @property contextId The context ID of the A2A message.
 * @property taskId The task ID of the A2A message.
 * @property referenceTaskIds IDs of the tasks this message references.
 * @property metadata The metadata of the A2A message.
 * @property extensions URIs of the extensions present in the A2A message.
 * @property parts Per-part details that Koog message parts can't hold, or `null` if no part has any.
 *
 * ### Parts
 *
 * `parts[i]` belongs to the i-th content part of the Koog message. The converters map parts one to one and in order.
 * Each entry holds only what the Koog part can't hold, and is `null` when there is nothing to store:
 * - for a text or data part, its `filename`, `mediaType` and `metadata`;
 * - for a part that becomes an attachment (a file part, or a text part with a `filename`), only its `metadata`, because
 *   the filename and media type live in the attachment's `fileName` and `mimeType`.
 *
 * When converting back with [toA2AMessage], the stored values are restored on the matching parts, and the Koog part
 * wins where both have a value. If the number of content parts differs from `parts.size`, for example because the
 * message was edited, `parts` is ignored entirely; the message-level fields are still used.
 *
 * A data part is stored as text, so it comes back as a text part with its stored `mediaType` and `metadata`. The
 * structure of its JSON data is not restored.
 */
@Serializable
public data class MessageA2AMetadata(
    val messageId: String,
    val contextId: String? = null,
    val taskId: String? = null,
    val referenceTaskIds: List<String>? = null,
    val metadata: JsonObject? = null,
    val extensions: List<String>? = null,
    val parts: List<PartA2AMetadata?>? = null,
)

/**
 * Per-part A2A details that a Koog message part can't hold, stored in [MessageA2AMetadata.parts].
 * For more info on each field, check [ai.koog.a2a.model.Part].
 *
 * @property filename The filename of the part.
 * @property mediaType The media type (MIME type) of the part.
 * @property metadata The metadata of the part.
 */
@Serializable
public data class PartA2AMetadata(
    val filename: String? = null,
    val mediaType: String? = null,
    val metadata: JsonObject? = null,
)

/**
 * Retrieves [MessageA2AMetadata] from [MessageMetaInfo.metadata], if [MESSAGE_A2A_METADATA_KEY] is present.
 */
public fun MessageMetaInfo.getA2AMetadata(): MessageA2AMetadata? {
    return metadata
        ?.get(MESSAGE_A2A_METADATA_KEY)
        ?.let { a2aMetadata ->
            A2AFeatureJson.decodeFromJsonElement<MessageA2AMetadata>(a2aMetadata)
        }
}

/**
 * Updates provided [JsonObject], overwriting [MESSAGE_A2A_METADATA_KEY] with [a2aMetadata].
 */
public fun JsonObject.withA2AMetadata(a2aMetadata: MessageA2AMetadata): JsonObject {
    return toMutableMap()
        .apply {
            put(MESSAGE_A2A_METADATA_KEY, A2AFeatureJson.encodeToJsonElement(a2aMetadata))
        }
        .let { JsonObject(it) }
}
