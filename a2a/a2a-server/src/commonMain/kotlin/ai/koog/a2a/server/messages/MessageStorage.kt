package ai.koog.a2a.server.messages

import ai.koog.a2a.model.Message
import ai.koog.a2a.server.exceptions.MessageOperationException
import ai.koog.a2a.transport.ServerCallContext

/**
 * Storage of the messages of a context, e.g. an agent's conversation memory. Agents bind and use it through
 * [ContextMessageStorage]; the server never reads or writes it.
 *
 * Scoping: a client can send any context id, so storages may partition the messages by the [ServerCallContext] of
 * the call the agent acts for, e.g. by an owner in [ServerCallContext.state] and by [ServerCallContext.tenant].
 *
 * Implementations must ensure concurrency safety. The server serializes turns per task, not per context, so
 * concurrent turns of one context may interleave writes, and a read followed by a replace can lose updates.
 *
 * Let a [kotlinx.coroutines.CancellationException] escape only for the caller's own cancellation; wrap an internal
 * timeout, e.g. of [kotlinx.coroutines.withTimeout], in an ordinary exception.
 */
public interface MessageStorage {
    /**
     * Saves [message] to its context.
     *
     * @throws MessageOperationException If the message can't be saved, e.g. it has no context id.
     */
    public suspend fun save(message: Message, callContext: ServerCallContext)

    /**
     * Returns the messages of [contextId] visible to [callContext], in the order they were saved.
     */
    public suspend fun getByContext(contextId: String, callContext: ServerCallContext): List<Message>

    /**
     * Deletes the messages of [contextId] visible to [callContext].
     *
     * @throws MessageOperationException If the messages can't be deleted.
     */
    public suspend fun deleteByContext(contextId: String, callContext: ServerCallContext)

    /**
     * Replaces the messages of [contextId] visible to [callContext] with [messages].
     *
     * @throws MessageOperationException If the messages can't be replaced, e.g. one has another context id.
     */
    public suspend fun replaceByContext(contextId: String, messages: List<Message>, callContext: ServerCallContext)
}

/**
 * A view of a [MessageStorage] bound to one context: checks the context id of the messages and passes [callContext]
 * to every [MessageStorage] call.
 *
 * @param contextId The context the storage is bound to.
 * @param callContext The call the agent acts for, see [MessageStorage].
 */
public class ContextMessageStorage(
    private val contextId: String,
    private val callContext: ServerCallContext,
    private val messageStorage: MessageStorage,
) {
    /**
     * Saves [message] to the context.
     *
     * @throws IllegalArgumentException If the message has another context id.
     */
    public suspend fun save(message: Message) {
        require(message.contextId == contextId) {
            "contextId of message must be same as current contextId"
        }

        messageStorage.save(message, callContext)
    }

    /**
     * Returns the messages of the context, in the order they were saved.
     */
    public suspend fun getAll(): List<Message> {
        return messageStorage.getByContext(contextId, callContext)
    }

    /**
     * Deletes the messages of the context.
     */
    public suspend fun deleteAll() {
        messageStorage.deleteByContext(contextId, callContext)
    }

    /**
     * Replaces the messages of the context with [messages].
     *
     * @throws IllegalArgumentException If a message has another context id.
     */
    public suspend fun replaceAll(messages: List<Message>) {
        require(messages.all { it.contextId == contextId }) {
            "contextId of messages must be same as current contextId"
        }

        messageStorage.replaceByContext(contextId, messages, callContext)
    }
}
