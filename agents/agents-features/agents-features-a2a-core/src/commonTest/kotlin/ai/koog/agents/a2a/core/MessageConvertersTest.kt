package ai.koog.agents.a2a.core

import ai.koog.a2a.model.DataPart
import ai.koog.a2a.model.FileBytesPart
import ai.koog.a2a.model.FileUrlPart
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.TextPart
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.AttachmentSource
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Clock
import kotlin.time.Instant

class MessageConvertersTest {
    private val fixedInstant: Instant = Instant.parse("2024-01-01T00:00:00Z")
    private val fixedClock: Clock = object : Clock {
        override fun now(): Instant = fixedInstant
    }

    private val prettyJson = Json { prettyPrint = true }

    private val bytes = byteArrayOf(1, 2, 3)

    private fun a2aMetadataOf(metadata: MessageA2AMetadata): JsonObject =
        JsonObject(mapOf(MESSAGE_A2A_METADATA_KEY to Json.encodeToJsonElement(metadata)))

    private fun userMessage(vararg parts: ai.koog.a2a.model.Part, messageId: String = "m1") = A2AMessage(
        messageId = messageId,
        role = Role.ROLE_USER,
        parts = parts.toList(),
    )

    private fun koogUser(vararg parts: MessagePart.RequestPart, metadata: JsonObject? = null) = Message.User(
        parts = parts.toList(),
        metaInfo = RequestMetaInfo(timestamp = fixedInstant, metadata = metadata),
    )

    private fun koogAttachment(source: AttachmentSource) = MessagePart.Attachment(source)

    /** Converts a single A2A part and returns the resulting Koog part. */
    private fun convertPart(part: ai.koog.a2a.model.Part): MessagePart =
        userMessage(part).toKoogMessage(fixedClock).parts.single()

    // region A2A -> Koog: roles and message-level fields

    @Test
    fun testA2AtoKoog_User() {
        val a2a = A2AMessage(
            messageId = "m1",
            role = Role.ROLE_USER,
            parts = listOf(TextPart("Hello")),
            contextId = "ctx-123",
            taskId = "task-1",
            referenceTaskIds = listOf("ref-1", "ref-2"),
            extensions = listOf("ext:a"),
            metadata = buildJsonObject { put("k", "v") },
        )

        val expected = Message.User(
            parts = listOf(MessagePart.Text("Hello")),
            metaInfo = RequestMetaInfo(
                timestamp = fixedInstant,
                metadata = a2aMetadataOf(
                    MessageA2AMetadata(
                        messageId = "m1",
                        contextId = "ctx-123",
                        taskId = "task-1",
                        referenceTaskIds = listOf("ref-1", "ref-2"),
                        metadata = buildJsonObject { put("k", "v") },
                        extensions = listOf("ext:a"),
                    )
                ),
            ),
        )

        assertEquals(expected, a2a.toKoogMessage(clock = fixedClock))
    }

    @Test
    fun testA2AtoKoog_Agent() {
        val a2a = A2AMessage(
            messageId = "m2",
            role = Role.ROLE_AGENT,
            parts = listOf(TextPart("Agent says hi")),
        )

        val expected = Message.Assistant(
            content = "Agent says hi",
            metaInfo = ResponseMetaInfo(
                timestamp = fixedInstant,
                metadata = a2aMetadataOf(MessageA2AMetadata(messageId = "m2")),
            ),
        )

        assertEquals(expected, a2a.toKoogMessage(clock = fixedClock))
    }

    @Test
    fun testA2AtoKoog_unspecifiedRoleThrows() {
        val a2a = A2AMessage(
            messageId = "m3",
            role = Role.ROLE_UNSPECIFIED,
            parts = listOf(TextPart("Hello")),
        )

        assertFailsWith<IllegalArgumentException> {
            a2a.toKoogMessage(clock = fixedClock)
        }
    }

    // endregion

    // region A2A -> Koog: part types

    @Test
    fun testA2AtoKoog_textPart() {
        assertEquals(MessagePart.Text("Hello"), convertPart(TextPart("Hello")))
    }

    @Test
    fun testA2AtoKoog_dataPartBecomesPrettyPrintedText() {
        val json = buildJsonObject { put("k", "v") }

        assertEquals(MessagePart.Text(prettyJson.encodeToString(json)), convertPart(DataPart(json)))
    }

    @Test
    fun testA2AtoKoog_dataPartWithNonObjectValue() {
        assertEquals(MessagePart.Text("42"), convertPart(DataPart(JsonPrimitive(42))))
    }

    @Test
    fun testA2AtoKoog_fileBytesPart() {
        val actual = convertPart(FileBytesPart(raw = bytes, filename = "file.bin", mediaType = "application/pdf"))

        val expected = koogAttachment(
            AttachmentSource.File(
                content = AttachmentContent.Binary.Bytes(bytes),
                format = "bin",
                mimeType = "application/pdf",
                fileName = "file.bin",
            )
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testA2AtoKoog_fileUrlPart() {
        val actual = convertPart(
            FileUrlPart(url = "https://example.com/doc.pdf", filename = "doc.pdf", mediaType = "application/pdf")
        )

        val expected = koogAttachment(
            AttachmentSource.File(
                content = AttachmentContent.URL("https://example.com/doc.pdf"),
                format = "pdf",
                mimeType = "application/pdf",
                fileName = "doc.pdf",
            )
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testA2AtoKoog_fileWithoutMediaTypeIsOctetStream() {
        val actual = convertPart(FileBytesPart(raw = bytes, filename = "file.bin"))

        val expected = koogAttachment(
            AttachmentSource.File(
                content = AttachmentContent.Binary.Bytes(bytes),
                format = "bin",
                mimeType = "application/octet-stream",
                fileName = "file.bin",
            )
        )
        assertEquals(expected, actual)
    }

    // endregion

    // region A2A -> Koog: attachment source type and format

    @Test
    fun testA2AtoKoog_imageFileBecomesImageSource() {
        val actual = convertPart(FileUrlPart(url = "https://example.com/a", mediaType = "image/png"))

        val expected = koogAttachment(
            AttachmentSource.Image(
                content = AttachmentContent.URL("https://example.com/a"),
                format = "png",
                mimeType = "image/png",
            )
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testA2AtoKoog_audioFileBecomesAudioSource() {
        val actual = convertPart(FileBytesPart(raw = bytes, mediaType = "audio/mpeg"))

        val expected = koogAttachment(
            AttachmentSource.Audio(
                content = AttachmentContent.Binary.Bytes(bytes),
                format = "mpeg",
                mimeType = "audio/mpeg",
            )
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testA2AtoKoog_videoFileBecomesVideoSource() {
        val actual = convertPart(FileBytesPart(raw = bytes, mediaType = "video/mp4"))

        val expected = koogAttachment(
            AttachmentSource.Video(
                content = AttachmentContent.Binary.Bytes(bytes),
                format = "mp4",
                mimeType = "video/mp4",
            )
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testA2AtoKoog_otherFileBecomesFileSource() {
        val actual = convertPart(FileBytesPart(raw = bytes, mediaType = "application/pdf"))

        val expected = koogAttachment(
            AttachmentSource.File(
                content = AttachmentContent.Binary.Bytes(bytes),
                format = "pdf",
                mimeType = "application/pdf",
            )
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testA2AtoKoog_formatIsFilenameExtensionWhenPresent() {
        val actual = convertPart(FileBytesPart(raw = bytes, filename = "photo.final.jpg", mediaType = "image/png"))

        val expected = koogAttachment(
            AttachmentSource.Image(
                content = AttachmentContent.Binary.Bytes(bytes),
                format = "jpg",
                mimeType = "image/png",
                fileName = "photo.final.jpg",
            )
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testA2AtoKoog_formatIsMimeSubtypeWhenFilenameHasNoExtension() {
        val actual = convertPart(FileBytesPart(raw = bytes, filename = "photo", mediaType = "image/png"))

        val expected = koogAttachment(
            AttachmentSource.Image(
                content = AttachmentContent.Binary.Bytes(bytes),
                format = "png",
                mimeType = "image/png",
                fileName = "photo",
            )
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testA2AtoKoog_formatIgnoresLeadingDotOfFileNameInPath() {
        val actual = convertPart(FileBytesPart(raw = bytes, filename = "dir/.gitignore", mediaType = "image/png"))

        val expected = koogAttachment(
            AttachmentSource.Image(
                content = AttachmentContent.Binary.Bytes(bytes),
                format = "png",
                mimeType = "image/png",
                fileName = "dir/.gitignore",
            )
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testA2AtoKoog_formatIgnoresDotsInDirectoryNames() {
        val actual = convertPart(FileBytesPart(raw = bytes, filename = "v1.0/readme", mediaType = "image/png"))

        val expected = koogAttachment(
            AttachmentSource.Image(
                content = AttachmentContent.Binary.Bytes(bytes),
                format = "png",
                mimeType = "image/png",
                fileName = "v1.0/readme",
            )
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testA2AtoKoog_formatIgnoresMimeParameters() {
        val actual = convertPart(FileBytesPart(raw = bytes, mediaType = "application/json; charset=utf-8"))

        val expected = koogAttachment(
            AttachmentSource.File(
                content = AttachmentContent.Binary.Bytes(bytes),
                format = "json",
                mimeType = "application/json; charset=utf-8",
            )
        )
        assertEquals(expected, actual)
    }

    // endregion

    // region A2A -> Koog: text files

    @Test
    fun testA2AtoKoog_textPartWithFilenameBecomesPlainTextAttachment() {
        val actual = convertPart(TextPart("abc", filename = "note.md", mediaType = "text/markdown"))

        val expected = koogAttachment(
            AttachmentSource.File(
                content = AttachmentContent.PlainText("abc"),
                format = "md",
                mimeType = "text/markdown",
                fileName = "note.md",
            )
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testA2AtoKoog_textPartWithFilenameDefaultsToTextPlain() {
        val actual = convertPart(TextPart("abc", filename = "note"))

        val expected = koogAttachment(
            AttachmentSource.File(
                content = AttachmentContent.PlainText("abc"),
                format = "plain",
                mimeType = "text/plain",
                fileName = "note",
            )
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testA2AtoKoog_textPartWithMediaTypeOnlyStaysText() {
        assertEquals(MessagePart.Text("abc"), convertPart(TextPart("abc", mediaType = "text/markdown")))
    }

    // endregion

    // region A2A -> Koog: stored part details

    @Test
    fun testA2AtoKoog_noPartsMetadataWhenNothingToStore() {
        val a2a = userMessage(
            TextPart("Hello"),
            FileBytesPart(raw = bytes, filename = "file.bin", mediaType = "application/pdf"),
            FileUrlPart(url = "https://example.com/a.png", filename = "a.png", mediaType = "image/png"),
            TextPart("abc", filename = "note.txt", mediaType = "text/plain"),
        )

        val expectedMetadata = buildJsonObject {
            put(MESSAGE_A2A_METADATA_KEY, buildJsonObject { put("messageId", "m1") })
        }

        assertEquals(expectedMetadata, a2a.toKoogMessage(fixedClock).metaInfo.metadata)
    }

    @Test
    fun testA2AtoKoog_storesTextPartDetails() {
        val partMetadata = buildJsonObject { put("p", "q") }
        val a2a = userMessage(TextPart("Hello", mediaType = "text/markdown", metadata = partMetadata))

        val expected = a2aMetadataOf(
            MessageA2AMetadata(
                messageId = "m1",
                parts = listOf(PartA2AMetadata(mediaType = "text/markdown", metadata = partMetadata)),
            )
        )

        assertEquals(expected, a2a.toKoogMessage(fixedClock).metaInfo.metadata)
    }

    @Test
    fun testA2AtoKoog_storesDataPartDetails() {
        val partMetadata = buildJsonObject { put("p", "q") }
        val a2a = userMessage(
            DataPart(
                data = buildJsonObject { put("k", "v") },
                filename = "data.json",
                mediaType = "application/json",
                metadata = partMetadata,
            )
        )

        val expected = a2aMetadataOf(
            MessageA2AMetadata(
                messageId = "m1",
                parts = listOf(
                    PartA2AMetadata(filename = "data.json", mediaType = "application/json", metadata = partMetadata)
                ),
            )
        )

        assertEquals(expected, a2a.toKoogMessage(fixedClock).metaInfo.metadata)
    }

    @Test
    fun testA2AtoKoog_storesOnlyMetadataOfParts_thatBecomeAttachments() {
        val partMetadata = buildJsonObject { put("p", "q") }
        val a2a = userMessage(
            FileBytesPart(raw = bytes, filename = "file.bin", mediaType = "application/pdf", metadata = partMetadata),
            FileUrlPart(url = "https://example.com/a", filename = "a", mediaType = "image/png", metadata = partMetadata),
            TextPart("abc", filename = "note.txt", mediaType = "text/plain", metadata = partMetadata),
        )

        val expected = a2aMetadataOf(
            MessageA2AMetadata(
                messageId = "m1",
                parts = List(3) { PartA2AMetadata(metadata = partMetadata) },
            )
        )

        assertEquals(expected, a2a.toKoogMessage(fixedClock).metaInfo.metadata)
    }

    @Test
    fun testA2AtoKoog_partsMetadataStaysAlignedWithNullEntries() {
        val a2a = userMessage(
            TextPart("one"),
            TextPart("two", mediaType = "text/markdown"),
            TextPart("three"),
        )

        val expected = a2aMetadataOf(
            MessageA2AMetadata(
                messageId = "m1",
                parts = listOf(null, PartA2AMetadata(mediaType = "text/markdown"), null),
            )
        )

        assertEquals(expected, a2a.toKoogMessage(fixedClock).metaInfo.metadata)
    }

    // endregion

    // region Koog -> A2A: part types

    private fun koogToA2APart(part: MessagePart.ContentPart) =
        koogUser(part).toA2AMessage(MessageA2AMetadata(messageId = "m1")).parts.single()

    @Test
    fun testKoogToA2A_textPart() {
        assertEquals(TextPart("Hi"), koogToA2APart(MessagePart.Text("Hi")))
    }

    @Test
    fun testKoogToA2A_binaryAttachmentBecomesFileBytesPart() {
        val part = koogAttachment(
            AttachmentSource.File(
                content = AttachmentContent.Binary.Bytes(bytes),
                format = "bin",
                mimeType = "application/octet-stream",
                fileName = "bytes.bin",
            )
        )

        val expected = FileBytesPart(raw = bytes, filename = "bytes.bin", mediaType = "application/octet-stream")
        assertEquals(expected, koogToA2APart(part))
    }

    @Test
    fun testKoogToA2A_base64AttachmentBecomesFileBytesPart() {
        val part = koogAttachment(
            AttachmentSource.Image(
                content = AttachmentContent.Binary.Base64(AttachmentContent.Binary.Bytes(bytes).asBase64()),
                format = "png",
            )
        )

        assertEquals(FileBytesPart(raw = bytes, mediaType = "image/png"), koogToA2APart(part))
    }

    @Test
    fun testKoogToA2A_urlAttachmentBecomesFileUrlPart() {
        val part = koogAttachment(
            AttachmentSource.Image(
                content = AttachmentContent.URL("https://example.com/a.png"),
                format = "png",
                mimeType = "image/png",
                fileName = "a.png",
            )
        )

        val expected = FileUrlPart(url = "https://example.com/a.png", filename = "a.png", mediaType = "image/png")
        assertEquals(expected, koogToA2APart(part))
    }

    @Test
    fun testKoogToA2A_plainTextAttachmentBecomesTextPartWithFilename() {
        val part = koogAttachment(
            AttachmentSource.File(
                content = AttachmentContent.PlainText("abc"),
                format = "txt",
                mimeType = "text/plain",
                fileName = "note.txt",
            )
        )

        assertEquals(TextPart("abc", filename = "note.txt", mediaType = "text/plain"), koogToA2APart(part))
    }

    @Test
    fun testKoogToA2A_Assistant() {
        val koog: Message = Message.Assistant(
            content = "Answer",
            metaInfo = ResponseMetaInfo(timestamp = fixedInstant),
        )

        val expected = A2AMessage(
            messageId = "m3",
            role = Role.ROLE_AGENT,
            parts = listOf(TextPart("Answer")),
        )

        assertEquals(expected, koog.toA2AMessage(MessageA2AMetadata(messageId = "m3")))
    }

    @Test
    fun testKoogToA2A_messageLevelFieldsFromMetadata() {
        val koog = koogUser(MessagePart.Text("Hi"))

        val actual = koog.toA2AMessage(
            MessageA2AMetadata(
                messageId = "mid",
                contextId = "ctx",
                taskId = "task",
                referenceTaskIds = listOf("r1"),
                metadata = buildJsonObject { put("k", "v") },
                extensions = listOf("ext:a"),
            )
        )

        val expected = A2AMessage(
            messageId = "mid",
            role = Role.ROLE_USER,
            parts = listOf(TextPart("Hi")),
            contextId = "ctx",
            taskId = "task",
            referenceTaskIds = listOf("r1"),
            metadata = buildJsonObject { put("k", "v") },
            extensions = listOf("ext:a"),
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testKoogToA2A_readsMetadataFromMessageMetaInfo() {
        val koog = koogUser(
            MessagePart.Text("Hi"),
            metadata = a2aMetadataOf(MessageA2AMetadata(messageId = "stored", contextId = "ctx")),
        )

        val expected = A2AMessage(
            messageId = "stored",
            role = Role.ROLE_USER,
            parts = listOf(TextPart("Hi")),
            contextId = "ctx",
        )
        assertEquals(expected, koog.toA2AMessage())
    }

    @Test
    fun testKoogToA2A_unsupportedKoogMessageThrows() {
        val sys: Message = Message.System(
            content = "system",
            metaInfo = RequestMetaInfo(timestamp = fixedInstant)
        )
        assertFailsWith<IllegalArgumentException> {
            sys.toA2AMessage()
        }
    }

    // endregion

    // region Koog -> A2A: restoring stored part details

    @Test
    fun testKoogToA2A_restoresStoredDetailsOfTextPart() {
        val partMetadata = buildJsonObject { put("p", "q") }
        val koog = koogUser(MessagePart.Text("Hello"))

        val actual = koog.toA2AMessage(
            MessageA2AMetadata(
                messageId = "m1",
                parts = listOf(PartA2AMetadata(filename = "a.md", mediaType = "text/markdown", metadata = partMetadata)),
            )
        )

        val expected = userMessage(
            TextPart("Hello", filename = "a.md", mediaType = "text/markdown", metadata = partMetadata)
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testKoogToA2A_restoresStoredMetadataOfAttachments() {
        val partMetadata = buildJsonObject { put("p", "q") }
        val koog = koogUser(
            koogAttachment(
                AttachmentSource.File(
                    content = AttachmentContent.Binary.Bytes(bytes),
                    format = "pdf",
                    mimeType = "application/pdf",
                    fileName = "a.pdf",
                )
            ),
            koogAttachment(
                AttachmentSource.File(
                    content = AttachmentContent.PlainText("abc"),
                    format = "txt",
                    mimeType = "text/plain",
                    fileName = "note.txt",
                )
            ),
        )

        val actual = koog.toA2AMessage(
            MessageA2AMetadata(messageId = "m1", parts = List(2) { PartA2AMetadata(metadata = partMetadata) })
        )

        val expected = userMessage(
            FileBytesPart(raw = bytes, filename = "a.pdf", mediaType = "application/pdf", metadata = partMetadata),
            TextPart("abc", filename = "note.txt", mediaType = "text/plain", metadata = partMetadata),
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testKoogToA2A_koogPartWinsOverStoredDetails() {
        val koog = koogUser(
            koogAttachment(
                AttachmentSource.File(
                    content = AttachmentContent.Binary.Bytes(bytes),
                    format = "pdf",
                    mimeType = "application/pdf",
                    fileName = "a.pdf",
                )
            ),
        )

        val actual = koog.toA2AMessage(
            MessageA2AMetadata(
                messageId = "m1",
                parts = listOf(PartA2AMetadata(filename = "stored.txt", mediaType = "text/plain")),
            )
        )

        val expected = userMessage(FileBytesPart(raw = bytes, filename = "a.pdf", mediaType = "application/pdf"))
        assertEquals(expected, actual)
    }

    @Test
    fun testKoogToA2A_partsMetadataIgnoredWhenCountDiffers() {
        val koog = koogUser(MessagePart.Text("one"), MessagePart.Text("two"))

        val actual = koog.toA2AMessage(
            MessageA2AMetadata(
                messageId = "m1",
                contextId = "ctx",
                parts = listOf(PartA2AMetadata(mediaType = "text/markdown")),
            )
        )

        val expected = A2AMessage(
            messageId = "m1",
            role = Role.ROLE_USER,
            parts = listOf(TextPart("one"), TextPart("two")),
            contextId = "ctx",
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testKoogToA2A_nullEntryRestoresNothing() {
        val koog = koogUser(MessagePart.Text("one"), MessagePart.Text("two"))

        val actual = koog.toA2AMessage(
            MessageA2AMetadata(messageId = "m1", parts = listOf(null, PartA2AMetadata(mediaType = "text/markdown")))
        )

        val expected = userMessage(TextPart("one"), TextPart("two", mediaType = "text/markdown"))
        assertEquals(expected, actual)
    }

    // endregion

    // region Round trip

    @Test
    fun testRoundTrip_A2AToKoogToA2A() {
        val partMetadata = buildJsonObject { put("p", "q") }
        val original = A2AMessage(
            messageId = "m1",
            role = Role.ROLE_AGENT,
            parts = listOf(
                TextPart("plain"),
                TextPart("styled", mediaType = "text/markdown", metadata = partMetadata),
                TextPart("abc", filename = "note.txt", mediaType = "text/plain", metadata = partMetadata),
                FileBytesPart(raw = bytes, filename = "a.pdf", mediaType = "application/pdf", metadata = partMetadata),
                FileUrlPart(url = "https://example.com/a.png", filename = "a.png", mediaType = "image/png"),
                DataPart(
                    data = buildJsonObject { put("k", "v") },
                    mediaType = "application/json",
                    metadata = partMetadata,
                ),
            ),
            contextId = "ctx",
            taskId = "task",
            referenceTaskIds = listOf("ref"),
            extensions = listOf("ext:a"),
            metadata = buildJsonObject { put("k", "v") },
        )

        val actual = original.toKoogMessage(fixedClock).toA2AMessage()

        // The data part comes back as a text part with the pretty-printed JSON; its structure is not restored.
        val expected = original.copy(
            parts = original.parts.dropLast(1) + TextPart(
                text = prettyJson.encodeToString(buildJsonObject { put("k", "v") }),
                mediaType = "application/json",
                metadata = partMetadata,
            ),
        )
        assertEquals(expected, actual)
    }

    @Test
    fun testRoundTrip_KoogToA2AToKoog() {
        val koog = Message.User(
            parts = listOf(
                MessagePart.Text("Hi"),
                koogAttachment(
                    AttachmentSource.Image(
                        content = AttachmentContent.URL("https://example.com/a.png"),
                        format = "png",
                        mimeType = "image/png",
                        fileName = "a.png",
                    )
                ),
                koogAttachment(
                    AttachmentSource.File(
                        content = AttachmentContent.PlainText("abc"),
                        format = "txt",
                        mimeType = "text/plain",
                        fileName = "note.txt",
                    )
                ),
            ),
            metaInfo = RequestMetaInfo(timestamp = fixedInstant, metadata = null),
        )

        val actual = koog.toA2AMessage(MessageA2AMetadata(messageId = "m1")).toKoogMessage(fixedClock)

        val expected = koog.copy(
            metaInfo = RequestMetaInfo(
                timestamp = fixedInstant,
                metadata = a2aMetadataOf(MessageA2AMetadata(messageId = "m1")),
            )
        )
        assertEquals(expected, actual)
    }

    // endregion
}
