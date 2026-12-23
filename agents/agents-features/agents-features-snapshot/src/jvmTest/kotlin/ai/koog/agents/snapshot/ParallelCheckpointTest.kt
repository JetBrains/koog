package ai.koog.agents.snapshot

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.parallel
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.ollama.client.OllamaModels
import ai.koog.serialization.kotlinx.KotlinxSerializer
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ParallelCheckpointTest {
    private val serializer = KotlinxSerializer()

    @Test
    fun testParallelBranchesDoNotCreateCheckpoints() = runTest {
        val strategy = strategy<String, String>("parallel-checkpoint-test") {
            val branchA by node<String, String>("branchA") { "$it-a" }
            val branchB by node<String, String>("branchB") { "$it-b" }
            val branchC by node<String, String>("branchC") { "$it-c" }
            val merge by parallel(branchA, branchB, branchC, name = "parallelNode") {
                fold("") { acc, result -> acc + result }
            }
            nodeStart then merge then nodeFinish
        }

        val storage = InMemoryPersistenceStorageProvider()
        val agent = AIAgent(
            promptExecutor = getMockExecutor(serializer) {},
            strategy = strategy,
            agentConfig = AIAgentConfig(
                prompt = prompt("test") { system("test") },
                model = OllamaModels.Meta.LLAMA_3_2,
                maxAgentIterations = 10
            ),
        ) {
            install(Persistence) {
                this.storage = storage
            }
        }

        agent.run("x", "session")

        val checkpoints = storage.getCheckpoints("session")
        val paths = checkpoints.mapNotNull { it.graphProperties?.nodePath }
        assertTrue(paths.none { it.contains("branch") }, "Branch checkpoints found: $paths")
        assertTrue(paths.any { it.endsWith("parallelNode") }, "Parallel node checkpoint missing: $paths")
        assertEquals(checkpoints.size, checkpoints.map { it.version }.distinct().size)
    }
}
