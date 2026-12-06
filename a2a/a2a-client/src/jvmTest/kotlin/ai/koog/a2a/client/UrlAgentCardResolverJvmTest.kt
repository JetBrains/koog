package ai.koog.a2a.client

import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

// Needs the default engine, which only the JVM test classpath provides
class UrlAgentCardResolverJvmTest {
    @Test
    fun testOwnedHttpClientIsClosedWithItsEngine() = runTest {
        val resolver = UrlAgentCardResolver(baseUrl = "http://agent.example.com")

        resolver.close()

        resolver.httpClient.engine.coroutineContext.job.join()
    }
}
