package ai.koog.agents.a2a.server.feature

import ai.koog.a2a.model.Message
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.sendStatusUpdate
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.context.AIAgentContext
import ai.koog.agents.core.agent.context.featureOrThrow
import ai.koog.agents.core.agent.entity.AIAgentStorageKey
import ai.koog.agents.core.agent.entity.createStorageKey
import ai.koog.agents.core.feature.AIAgentFunctionalFeature
import ai.koog.agents.core.feature.AIAgentGraphFeature
import ai.koog.agents.core.feature.AIAgentPlannerFeature
import ai.koog.agents.core.feature.config.FeatureConfig
import ai.koog.agents.core.feature.pipeline.AIAgentFunctionalPipeline
import ai.koog.agents.core.feature.pipeline.AIAgentGraphPipeline
import ai.koog.agents.core.feature.pipeline.AIAgentPlannerPipeline
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/**
 * Agent feature that gives every node of the agent access to the current A2A turn: the [RequestContext] of the
 * request and the [TurnEventProcessor] the events are sent to.
 *
 * The feature adds no nodes: write the nodes your workflow needs, and read the turn through [withA2AAgentServer].
 * Install it from an [AgentExecutor], which creates the agent for each turn.
 *
 * ### Turn rules
 *
 * The rules are owned by [AgentExecutor.execute] and [TurnEventProcessor]. In short:
 * - The turn ends when [AgentExecutor.execute] returns, so the executor must run the agent to completion.
 * - Before the agent finishes, send a terminal or an interrupted task status, e.g. with [sendStatusUpdate].
 * - A [Message] reply closes the turn, and is allowed only for a turn that doesn't continue a task.
 *
 * ### Message storage
 *
 * The feature has no message storage: bind your own, e.g.
 * `ContextMessageStorage(context.contextId, context.callContext, storage)`.
 *
 * ### Example
 *
 * Install the feature in an executor:
 * ```kotlin
 * class MyAgentExecutor : AgentExecutor {
 *     override suspend fun execute(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor) {
 *         val agent = AIAgent(promptExecutor, strategy = strategy, llmModel = model) {
 *             install(A2AAgentServer) {
 *                 this.context = context
 *                 this.eventProcessor = eventProcessor
 *             }
 *         }
 *         agent.run(context.params.message.parts.filterIsInstance<TextPart>().joinToString("\n") { it.text })
 *     }
 * }
 * ```
 *
 * Then use the turn in a node, for example a node factory that completes the task with the agent's answer:
 * ```kotlin
 * fun nodeCompleteA2ATask(name: String? = null): AIAgentNodeDelegate<String, String> =
 *     node(name) { answer ->
 *         withA2AAgentServer {
 *             eventProcessor.sendTask(TaskState.TASK_STATE_WORKING)
 *             eventProcessor.sendStatusUpdate(
 *                 TaskState.TASK_STATE_COMPLETED,
 *                 eventProcessor.agentMessage(listOf(TextPart(answer))),
 *             )
 *         }
 *         answer
 *     }
 * ```
 *
 * @property context The [RequestContext] passed to [AgentExecutor.execute].
 * @property eventProcessor The [TurnEventProcessor] passed to [AgentExecutor.execute].
 */
public class A2AAgentServer(
    public val context: RequestContext<SendMessageRequest>,
    public val eventProcessor: TurnEventProcessor
) {
    /**
     * Configuration of the [A2AAgentServer] feature; both properties must be set.
     */
    public class Config : FeatureConfig() {
        /**
         * The [RequestContext] passed to [AgentExecutor.execute].
         */
        public lateinit var context: RequestContext<SendMessageRequest>

        /**
         * The [TurnEventProcessor] passed to [AgentExecutor.execute].
         */
        public lateinit var eventProcessor: TurnEventProcessor
    }

    /**
     * Companion object implementing agent feature, handling [A2AAgentServer] creation and installation.
     */
    public companion object Feature :
        AIAgentGraphFeature<Config, A2AAgentServer>,
        AIAgentFunctionalFeature<Config, A2AAgentServer>,
        AIAgentPlannerFeature<Config, A2AAgentServer> {

        override val key: AIAgentStorageKey<A2AAgentServer> =
            createStorageKey<A2AAgentServer>("agents-features-a2a-server")

        override fun createInitialConfig(
            agentConfig: AIAgentConfig
        ): Config = Config()

        /**
         * Creates a feature implementation using the provided configuration.
         */
        private fun createFeature(config: Config): A2AAgentServer =
            A2AAgentServer(config.context, config.eventProcessor)

        override fun install(
            config: Config,
            pipeline: AIAgentGraphPipeline,
        ): A2AAgentServer {
            return createFeature(config)
        }

        override fun install(
            config: Config,
            pipeline: AIAgentFunctionalPipeline,
        ): A2AAgentServer {
            return createFeature(config)
        }

        override fun install(
            config: Config,
            pipeline: AIAgentPlannerPipeline,
        ): A2AAgentServer {
            return createFeature(config)
        }
    }
}

/**
 * Returns the [A2AAgentServer] feature installed in the agent.
 *
 * @throws IllegalStateException If the feature is not installed.
 */
public fun AIAgentContext.a2aAgentServer(): A2AAgentServer = featureOrThrow(A2AAgentServer.Feature)

/**
 * Runs [action] with the [A2AAgentServer] feature installed in the agent as the receiver, and returns its result.
 *
 * @throws IllegalStateException If the feature is not installed.
 */
@OptIn(ExperimentalContracts::class)
public inline fun <T> AIAgentContext.withA2AAgentServer(action: A2AAgentServer.() -> T): T {
    contract {
        callsInPlace(action, InvocationKind.AT_MOST_ONCE)
    }

    return a2aAgentServer().action()
}
