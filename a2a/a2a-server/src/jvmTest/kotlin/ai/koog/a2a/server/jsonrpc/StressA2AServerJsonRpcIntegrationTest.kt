package ai.koog.a2a.server.jsonrpc

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import kotlin.time.Duration.Companion.seconds

/**
 * Stress-tests the event-stream requests: events must be processed correctly under high load.
 * Many repetitions also help to expose flaky behavior such as race conditions.
 *
 * Opt-in because it adds about 10 seconds to every `jvmTest`. Run it with:
 * ```
 * A2A_STRESS_TESTS=true ../gradlew :a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.jsonrpc.StressA2AServerJsonRpcIntegrationTest"
 * ```
 * Append `.methodName` to run one method. Gradle doesn't track environment variables, so add `--rerun` if the task is
 * reported up to date.
 */
@EnabledIfEnvironmentVariable(named = "A2A_STRESS_TESTS", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.SAME_THREAD, reason = "Working with the same instance of test server.")
class StressA2AServerJsonRpcIntegrationTest : BaseA2AServerJsonRpcTest() {
    override val testTimeout = 10.seconds

    @BeforeAll
    override fun setup() {
        super.setup()
    }

    @AfterAll
    override fun tearDown() {
        super.tearDown()
    }

    /*
     * Races CancelTask against the teardown of the turn over real HTTP: the blocking SendMessage returns when the
     * turn's view completes, before the turn leaves the registry.
     */
    @RepeatedTest(300, name = "{currentRepetition}/{totalRepetitions}")
    fun `stress test cancel task`() = super.`test cancel task`()

    /*
     * Guards against flakiness seen before the A2A 1.0 rewrite. Kept for now to catch regressions; may be removed
     * later.
     */
    @RepeatedTest(300, name = "{currentRepetition}/{totalRepetitions}")
    fun `stress test send message`() = super.`test send message`()

    /*
     * Guards against flakiness seen before the A2A 1.0 rewrite. Kept for now to catch regressions; may be removed
     * later. A long test, so fewer repetitions.
     */
    @RepeatedTest(10, name = "{currentRepetition}/{totalRepetitions}")
    fun `stress test subscribe to task`() = super.`test subscribe to task`()
}
