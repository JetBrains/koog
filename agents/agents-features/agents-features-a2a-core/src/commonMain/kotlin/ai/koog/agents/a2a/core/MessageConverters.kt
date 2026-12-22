package ai.koog.agents.a2a.core

import ai.koog.a2a.model.DataPart
import ai.koog.a2a.model.FileBytesPart
import ai.koog.a2a.model.FileUrlPart
import ai.koog.a2a.model.Part
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.TextPart
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.AttachmentSource
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Alias to A2A message type, to avoid clashing with Koog's message type.
 * @see [ai.koog.a2a.model.Message]
 */
public typealias A2AMessage = ai.koog.a2a.model.Message

/**
 * Converts [A2AMessage] to Koog's [Message].
 * Returned message will contain [MessageA2AMetadata] at [MESSAGE_A2A_METADATA_KEY] in [ai.koog.prompt.message.MessageMetaInfo.metadata],
 * which can be retrieved with helper method [getA2AMetadata].
 *
 * ### Parts
 *
 * Parts are converted one to one and in order, see [Part.toKoogPart] for the mapping of each part type.
 * The per-part details that a Koog part can't hold are stored in [MessageA2AMetadata.parts], so that [toA2AMessage]
 * can restore them.
 *
 * @param clock The clock to use for the timestamp. Defaults to [Clock.System].
 * @throws IllegalArgumentException If the role of the message is [Role.ROLE_UNSPECIFIED].
 */
public fun A2AMessage.toKoogMessage(
    clock: Clock = Clock.System,
): Message {
    val partsMetadata = parts.map { it.toPartA2AMetadata() }

    // Create metadata
    val metadata = JsonObject(emptyMap()).withA2AMetadata(
        MessageA2AMetadata(
            messageId = messageId,
            contextId = contextId,
            taskId = taskId,
            referenceTaskIds = referenceTaskIds,
            metadata = metadata,
            extensions = extensions,
            parts = partsMetadata.takeIf { entries -> entries.any { it != null } },
        )
    )

    val parts = parts.map { it.toKoogPart() }

    return when (role) {
        Role.ROLE_USER -> Message.User(
            parts = parts,
            metaInfo = RequestMetaInfo(
                timestamp = clock.now(),
                metadata = metadata,
            ),
        )

        Role.ROLE_AGENT -> Message.Assistant(
            parts = parts,
            metaInfo = ResponseMetaInfo(
                timestamp = clock.now(),
                metadata = metadata,
            ),
        )

        Role.ROLE_UNSPECIFIED -> throw IllegalArgumentException(
            "A2A message '$messageId' has an unspecified role, expected ${Role.ROLE_USER} or ${Role.ROLE_AGENT}"
        )
    }
}

/**
 * Converts Koog's [Message] to [A2AMessage].
 * To fill A2A-specific fields, it will attempt to read [MessageA2AMetadata] from [ai.koog.prompt.message.MessageMetaInfo.metadata],
 * but it also can be overridden with [a2aMetadata]
 *
 * ### Parts
 *
 * Content parts are converted one to one and in order, see [MessagePart.ContentPart.toA2APart] for the mapping of each
 * part type.
 * The values stored in [MessageA2AMetadata.parts] are restored on the matching parts; where the Koog part has a value
 * of its own, it wins. If the number of content parts differs from the size of [MessageA2AMetadata.parts], the stored
 * per-part values are ignored.
 *
 * @param a2aMetadata The A2A-specific metadata to override exiting in this [Message].
 * @throws IllegalArgumentException If this message is neither [Message.User] nor [Message.Assistant].
 * @see ai.koog.a2a.model.Message
 */
@OptIn(ExperimentalUuidApi::class)
public fun Message.toA2AMessage(
    a2aMetadata: MessageA2AMetadata? = null,
): A2AMessage {
    val actualMetadata = a2aMetadata ?: metaInfo.getA2AMetadata()

    val role = when (this) {
        is Message.User -> Role.ROLE_USER
        is Message.Assistant -> Role.ROLE_AGENT
        else -> throw IllegalArgumentException("A2A can't handle this Koog message type: $this")
    }

    val contentParts = parts.filterIsInstance<MessagePart.ContentPart>()
    // Stored per-part values only make sense if they still line up with the content parts.
    val partsMetadata = actualMetadata?.parts?.takeIf { it.size == contentParts.size }

    val parts = contentParts.mapIndexed { index, part -> part.toA2APart(partsMetadata?.get(index)) }

    return A2AMessage(
        messageId = actualMetadata?.messageId ?: Uuid.random().toString(),
        role = role,
        parts = parts,
        extensions = actualMetadata?.extensions,
        taskId = actualMetadata?.taskId,
        referenceTaskIds = actualMetadata?.referenceTaskIds,
        contextId = actualMetadata?.contextId,
        metadata = actualMetadata?.metadata
    )
}

/**
 * Converts Koog [MessagePart.ContentPart] to A2A [Part].
 *
 * - [MessagePart.Text] becomes a [TextPart].
 * - An attachment with [AttachmentContent.PlainText] becomes a [TextPart] with the attachment's file name as `filename`
 *   and its MIME type as `mediaType`. Without a file name, [Part.toKoogPart] turns it back into [MessagePart.Text].
 * - An attachment with [AttachmentContent.Binary] becomes a [FileBytesPart].
 * - An attachment with [AttachmentContent.URL] becomes a [FileUrlPart].
 *
 * For files, the file name and MIME type of the attachment are used as `filename` and `mediaType`.
 */
public fun MessagePart.ContentPart.toA2APart(): Part = toA2APart(stored = null)

/**
 * Converts this part to A2A [Part] and restores [stored] values. A value of the Koog part wins over the stored one.
 */
private fun MessagePart.ContentPart.toA2APart(stored: PartA2AMetadata?): Part = when (this) {
    is MessagePart.Text -> TextPart(
        text = text,
        filename = stored?.filename,
        mediaType = stored?.mediaType,
        metadata = stored?.metadata,
    )

    is MessagePart.Attachment -> {
        val filename = source.fileName ?: stored?.filename
        val mediaType = source.mimeType
        val metadata = stored?.metadata

        when (val content = source.content) {
            is AttachmentContent.PlainText -> TextPart(
                text = content.text,
                filename = filename,
                mediaType = mediaType,
                metadata = metadata,
            )

            is AttachmentContent.Binary -> FileBytesPart(
                raw = content.asBytes(),
                filename = filename,
                mediaType = mediaType,
                metadata = metadata,
            )

            is AttachmentContent.URL -> FileUrlPart(
                url = content.url,
                filename = filename,
                mediaType = mediaType,
                metadata = metadata,
            )
        }
    }
}

/**
 * Converts A2A [Part] to Koog [MessagePart.ContentPart].
 *
 * - [TextPart] without a `filename` becomes [MessagePart.Text].
 * - [TextPart] with a `filename` becomes an attachment with [AttachmentContent.PlainText]. Its MIME type is the
 *   `mediaType`, or `text/plain` if there is none.
 * - [DataPart] becomes [MessagePart.Text] with the pretty-printed JSON, Koog has no structured data type.
 * - [FileBytesPart] becomes an attachment with [AttachmentContent.Binary.Bytes].
 * - [FileUrlPart] becomes an attachment with [AttachmentContent.URL].
 *
 * For files, the MIME type is the `mediaType`, or `application/octet-stream` if there is none.
 *
 * ### Attachment type
 *
 * The type of an attachment source follows the MIME type:
 * - a MIME type starting with `image/` becomes [AttachmentSource.Image];
 * - a MIME type starting with `video/` becomes [AttachmentSource.Video];
 * - a MIME type starting with `audio/` becomes [AttachmentSource.Audio];
 * - anything else becomes [AttachmentSource.File].
 *
 * The attachment's `format` is the extension of the `filename` if it has one, otherwise the MIME subtype
 * (`image/png` gives `png`).
 *
 * ### Lost details
 *
 * Koog parts can't hold the `metadata` of a part, nor the `filename` and `mediaType` of a [MessagePart.Text].
 * They are lost here; [A2AMessage.toKoogMessage] keeps them in [MessageA2AMetadata.parts].
 * The structure of the JSON of a [DataPart] is lost in any case.
 */
public fun Part.toKoogPart(): MessagePart.ContentPart = when (this) {
    is TextPart ->
        if (filename == null) {
            MessagePart.Text(text)
        } else {
            attachment(
                content = AttachmentContent.PlainText(text),
                mediaType = mediaType ?: "text/plain",
            )
        }

    // Koog doesn't support structured data as a separate type, treat it as a content part.
    is DataPart -> MessagePart.Text(A2AFeatureJson.encodeToString(data))

    is FileBytesPart -> attachment(
        content = AttachmentContent.Binary.Bytes(raw),
        // if no mime type is provided, assume it's arbitrary binary data
        mediaType = mediaType ?: "application/octet-stream",
    )

    is FileUrlPart -> attachment(
        content = AttachmentContent.URL(url),
        mediaType = mediaType ?: "application/octet-stream",
    )
}

/**
 * Builds a Koog attachment for this part, choosing the [AttachmentSource] type by [mediaType].
 */
private fun Part.attachment(content: AttachmentContent, mediaType: String): MessagePart.Attachment {
    val format = filename?.fileExtension() ?: mediaType.mimeSubtype()
    val source = when {
        // Image, video and audio sources don't accept plain text, so text files stay generic files.
        content is AttachmentContent.PlainText -> AttachmentSource.File(content, format, mediaType, filename)

        else -> when (mediaType.substringBefore('/').lowercase()) {
            "image" -> AttachmentSource.Image(content, format, mediaType, filename)
            "video" -> AttachmentSource.Video(content, format, mediaType, filename)
            "audio" -> AttachmentSource.Audio(content, format, mediaType, filename)
            else -> AttachmentSource.File(content, format, mediaType, filename)
        }
    }

    return MessagePart.Attachment(source)
}

/**
 * Returns the extension of the file name, or `null` if it has none (a leading dot doesn't count). Directories in a path
 * are ignored.
 */
private fun String.fileExtension(): String? {
    val name = substringAfterLast('/')

    return name.substringAfterLast('.', missingDelimiterValue = "")
        .takeIf { it.isNotEmpty() && name.lastIndexOf('.') > 0 }
}

/**
 * Returns the subtype of this MIME type without parameters: `image/png` gives `png`, `text/plain; charset=utf-8` gives
 * `plain`.
 */
private fun String.mimeSubtype(): String =
    substringAfter('/', missingDelimiterValue = "").substringBefore(';').trim()

/**
 * Returns what a Koog part can't hold of this A2A part, or `null` if there is nothing to store.
 * A part that becomes an attachment keeps its `filename` and `mediaType` in the attachment, so only `metadata` is stored.
 */
private fun Part.toPartA2AMetadata(): PartA2AMetadata? {
    val becomesAttachment = when (this) {
        is TextPart -> filename != null
        is DataPart -> false
        is FileBytesPart, is FileUrlPart -> true
    }

    val stored = if (becomesAttachment) {
        PartA2AMetadata(metadata = metadata)
    } else {
        PartA2AMetadata(filename = filename, mediaType = mediaType, metadata = metadata)
    }

    return stored.takeIf { it != PartA2AMetadata() }
}
