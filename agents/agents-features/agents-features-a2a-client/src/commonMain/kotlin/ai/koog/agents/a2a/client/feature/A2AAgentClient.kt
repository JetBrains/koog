package ai.koog.agents.a2a.client.feature

import ai.koog.a2a.client.A2AClient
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
 * Agent feature that keeps a registry of [A2AClient]s, reachable from any node of the agent.
 *
 * The feature adds no nodes: write the nodes your workflow needs, and get a client by the id it is registered with
 * through [withA2AAgentClient] and [a2aClientOrThrow].
 *
 * ### Example
 *
 * Install the feature with the clients of the remote agents:
 * ```kotlin
 * val agent = AIAgent(promptExecutor, strategy = strategy, llmModel = model) {
 *     install(A2AAgentClient) {
 *         a2aClients = mapOf("weather" to weatherClient)
 *     }
 * }
 * ```
 *
 * Then use the clients in a node, for example a node factory that asks a remote agent:
 * ```kotlin
 * fun nodeAskA2AAgent(agentId: String, name: String? = null): AIAgentNodeDelegate<String, String> =
 *     node(name) { question ->
 *         withA2AAgentClient {
 *             val request = SendMessageRequest(
 *                 message = Message(
 *                     messageId = Uuid.random().toString(),
 *                     role = Role.ROLE_USER,
 *                     parts = listOf(TextPart(question)),
 *                 )
 *             )
 *             val parts = when (val response = a2aClientOrThrow(agentId).sendMessage(request)) {
 *                 is Message -> response.parts
 *                 is Task -> response.status.message?.parts.orEmpty()
 *             }
 *             parts.filterIsInstance<TextPart>().joinToString("\n") { it.text }
 *         }
 *     }
 * ```
 *
 * @property a2aClients The A2A clients keyed by agent id.
 */
public class A2AAgentClient(
    public val a2aClients: Map<String, A2AClient>
) {
    /**
     * Configuration of the [A2AAgentClient] feature.
     */
    public class Config : FeatureConfig() {
        /**
         * The [A2AClient]s of the remote A2A agents, keyed by agent id.
         */
        public var a2aClients: Map<String, A2AClient> = mapOf()
    }

    /**
     * Companion object implementing agent feature, handling [A2AAgentClient] creation and installation.
     */
    public companion object Feature :
        AIAgentGraphFeature<Config, A2AAgentClient>,
        AIAgentFunctionalFeature<Config, A2AAgentClient>,
        AIAgentPlannerFeature<Config, A2AAgentClient> {

        override val key: AIAgentStorageKey<A2AAgentClient> =
            createStorageKey<A2AAgentClient>("agents-features-a2a-client")

        override fun createInitialConfig(
            agentConfig: AIAgentConfig
        ): Config = Config()

        /**
         * Creates a feature implementation using the provided configuration.
         */
        private fun createFeature(config: Config): A2AAgentClient =
            A2AAgentClient(config.a2aClients)

        override fun install(
            config: Config,
            pipeline: AIAgentGraphPipeline,
        ): A2AAgentClient {
            return createFeature(config)
        }

        override fun install(
            config: Config,
            pipeline: AIAgentFunctionalPipeline,
        ): A2AAgentClient {
            return createFeature(config)
        }

        override fun install(
            config: Config,
            pipeline: AIAgentPlannerPipeline,
        ): A2AAgentClient {
            return createFeature(config)
        }
    }
}

/**
 * Returns the [A2AAgentClient] feature installed in the agent.
 *
 * @throws IllegalStateException If the feature is not installed.
 */
public fun AIAgentContext.a2aAgentClient(): A2AAgentClient = featureOrThrow(A2AAgentClient)

/**
 * Runs [action] with the [A2AAgentClient] feature installed in the agent as the receiver, and returns its result.
 *
 * @throws IllegalStateException If the feature is not installed.
 */
@OptIn(ExperimentalContracts::class)
public inline fun <T> AIAgentContext.withA2AAgentClient(action: A2AAgentClient.() -> T): T {
    contract {
        callsInPlace(action, InvocationKind.AT_MOST_ONCE)
    }

    return a2aAgentClient().action()
}

/**
 * Returns the [A2AClient] registered with [agentId].
 *
 * @param agentId The id the client is registered with in [A2AAgentClient.a2aClients].
 * @throws NoSuchElementException If no client is registered with [agentId].
 */
public fun A2AAgentClient.a2aClientOrThrow(agentId: String): A2AClient =
    a2aClients[agentId]
        ?: throw NoSuchElementException("A2A agent with id $agentId not found in the current agent context. Make sure to register it in the A2AAgentClient feature.")
