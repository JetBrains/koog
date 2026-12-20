package ai.koog.agents.a2a.v0_3.client.feature

import ai.koog.a2a.v0_3.client.A2AClient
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
 * Agent feature that enables A2A client mode by providing access to registered A2A clients
 * from within agent strategies.
 *
 * This feature allows agents to communicate with other A2A-enabled agents by making
 * [A2AClient] instances available to agent nodes. When installed, it provides access to
 * a registry of A2A clients, allowing agent nodes to:
 * - Send messages to remote A2A agents
 * - Retrieve agent cards and capabilities
 * - Manage tasks on remote agents
 * - Subscribe to task events and streaming responses
 * - Configure push notifications
 *
 * The feature provides convenience nodes for common A2A client
 * operations like sending messages, retrieving tasks, and managing subscriptions.
 *
 * @property a2aClients Map of A2A clients keyed by agent ID
 *
 * @see ai.koog.a2a.v0_3.client.A2AClient
 */
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public class A2AAgentClient(
    public val a2aClients: Map<String, A2AClient>
) {
    /**
     * Configuration for the [A2AAgentClient] feature.
     */
    public class Config : FeatureConfig() {
        /**
         * Map of [A2AClient] instances keyed by agent ID for accessing remote A2A agents.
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
            createStorageKey<A2AAgentClient>("agents-features-a2a-v0_3-client")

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
 * Retrieves the [A2AAgentClient] feature from the agent context.
 *
 * @return The installed A2AAgentClient feature
 * @throws IllegalStateException if the feature is not installed
 */
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public fun AIAgentContext.a2aAgentClient(): A2AAgentClient = featureOrThrow(A2AAgentClient)

/**
 * Executes an action with the [A2AAgentClient] feature as the receiver.
 * This is a convenience function that retrieves the feature and provides it as the receiver for the action block.
 *
 * @param action The action to execute with A2AAgentClient as receiver
 * @return The result of the action
 * @throws IllegalStateException if the feature is not installed
 */
@OptIn(ExperimentalContracts::class)
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public inline fun <T> AIAgentContext.withA2AAgentClient(action: A2AAgentClient.() -> T): T {
    contract {
        callsInPlace(action, InvocationKind.AT_MOST_ONCE)
    }

    return a2aAgentClient().action()
}

/**
 * Retrieves an A2A client by agent ID or throws if not found.
 *
 * @param agentId The identifier of the A2A agent to retrieve
 * @return The A2AClient instance for the specified agent ID
 * @throws NoSuchElementException if no client is registered with the given agent ID
 */
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public fun A2AAgentClient.a2aClientOrThrow(agentId: String): A2AClient =
    a2aClients[agentId]
        ?: throw NoSuchElementException("A2A agent with id $agentId not found in the current agent context. Make sure to register it in the A2AAgentClient feature.")
