package ai.koog.agents.example.a2a.simplejoke

import ai.koog.a2a.exceptions.A2AUnsupportedOperationException
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.messages.ContextMessageStorage
import ai.koog.a2a.server.messages.InMemoryMessageStorage
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.agents.a2a.core.MessageA2AMetadata
import ai.koog.agents.a2a.core.toA2AMessage
import ai.koog.agents.a2a.core.toKoogMessage
import ai.koog.agents.example.ApiKeyService
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.anthropic.AnthropicLLMClient
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels
import ai.koog.prompt.executor.clients.google.GoogleLLMClient
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.executor.llms.MultiLLMPromptExecutor
import ai.koog.prompt.llm.LLMProvider
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * This is a simple example of an agent executor that wraps LLM calls using prompt executor to generate jokes.
 */
class SimpleJokeAgentExecutor : AgentExecutor {
    private val promptExecutor = MultiLLMPromptExecutor(
        LLMProvider.OpenAI to OpenAILLMClient(ApiKeyService.openAIApiKey),
        LLMProvider.Anthropic to AnthropicLLMClient(ApiKeyService.anthropicApiKey),
        LLMProvider.Google to GoogleLLMClient(ApiKeyService.googleApiKey),
    )

    // Keeps the conversation history of every context across turns
    private val messageStorage = InMemoryMessageStorage()

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        val userMessage = context.params.message

        if (context.task != null || !userMessage.referenceTaskIds.isNullOrEmpty()) {
            throw A2AUnsupportedOperationException("This agent doesn't support tasks")
        }

        // Bind the storage to the context of the current turn
        val contextMessages = ContextMessageStorage(context.contextId, context.callContext, messageStorage)

        // Save incoming message to the current context
        contextMessages.save(userMessage)

        // Load all messages from the current context
        val history = contextMessages.getAll().map { it.toKoogMessage() }

        val prompt = prompt("joke-generation") {
            system {
                +"You are an assistant helping user to generate jokes"
            }

            // Append current message context
            messages(history)
        }

        // Get a response from the LLM
        val responseMessage = promptExecutor.execute(prompt, AnthropicModels.Sonnet_4)
            .toA2AMessage(
                a2aMetadata = MessageA2AMetadata(
                    messageId = Uuid.random().toString(),
                    contextId = context.contextId,
                )
            )

        // Save the response to the current context
        contextMessages.save(responseMessage)

        // Reply with message
        eventProcessor.sendMessage(responseMessage)
    }
}
