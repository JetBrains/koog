package ai.koog.prompt.executor.clients.openai

import ai.koog.http.client.KoogHttpClient
import ai.koog.prompt.Prompt
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals

class OpenAIChatCompletionStreamingOrderTest {

    @Test
    fun testReasoningSharingAChunkWithContentIsEmittedFirst() = runTest {
        // vLLM sends the switch from reasoning to answering as one chunk carrying both fields.
        val events = listOf(
            """{"id":"c","object":"chat.completion.chunk","created":0,"model":"m","choices":[{"index":0,"delta":{"reasoning_content":"Let me think"}}]}""",
            """{"id":"c","object":"chat.completion.chunk","created":0,"model":"m","choices":[{"index":0,"delta":{"reasoning_content":".","content":"I"}}]}""",
            """{"id":"c","object":"chat.completion.chunk","created":0,"model":"m","choices":[{"index":0,"delta":{"content":" know."},"finish_reason":"stop"}]}""",
        )
        val client = OpenAILLMClient(
            settings = OpenAIClientSettings(baseUrl = "https://unused.test"),
            httpClient = SseReplayKoogHttpClient(events),
        )

        val frames = client.executeStreaming(
            prompt = Prompt(
                messages = listOf(Message.User("Hello?", RequestMetaInfo.Empty)),
                id = "test",
                params = OpenAIChatParams(),
            ),
            model = OpenAIModels.Chat.GPT4o,
        ).toList()

        assertEquals(
            listOf(
                "ReasoningDelta",
                "ReasoningDelta",
                "ReasoningComplete",
                "TextDelta",
                "TextDelta",
                "TextComplete",
                "End",
            ),
            frames.map { it::class.simpleName },
        )
        assertEquals(listOf("Let me think."), frames.filterIsInstance<StreamFrame.ReasoningComplete>().single().content)
        assertEquals("I know.", frames.filterIsInstance<StreamFrame.TextComplete>().single().text)
    }
}

/** Replays fixed SSE `data` payloads through the client's own decoding and stream processing. */
private class SseReplayKoogHttpClient(
    private val events: List<String>,
    override val clientName: String = "SseReplayKoogHttpClient",
) : KoogHttpClient {

    override suspend fun <R : Any> get(
        path: String,
        responseType: KClass<R>,
        parameters: Map<String, String>,
        headers: Map<String, String>,
    ): R = error("GET is not expected in this test")

    override suspend fun <T : Any, R : Any> post(
        path: String,
        requestBody: T,
        requestBodyType: KClass<T>,
        responseType: KClass<R>,
        parameters: Map<String, String>,
        headers: Map<String, String>,
    ): R = error("POST is not expected in this test")

    override fun <T : Any, R : Any, O : Any> sse(
        path: String,
        requestBody: T,
        requestBodyType: KClass<T>,
        dataFilter: (String?) -> Boolean,
        decodeStreamingResponse: (String) -> R,
        processStreamingChunk: (R) -> O?,
        parameters: Map<String, String>,
        headers: Map<String, String>,
    ): Flow<O> = flow {
        for (data in events) {
            if (dataFilter(data)) {
                processStreamingChunk(decodeStreamingResponse(data))?.let { emit(it) }
            }
        }
    }

    override fun <T : Any> lines(
        path: String,
        requestBody: T,
        requestBodyType: KClass<T>,
        parameters: Map<String, String>,
        headers: Map<String, String>,
    ): Flow<String> = error("lines is not expected in this test")

    override fun close(): Unit = Unit
}
