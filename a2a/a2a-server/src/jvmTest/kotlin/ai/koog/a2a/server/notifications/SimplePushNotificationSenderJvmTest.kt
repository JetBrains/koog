package ai.koog.a2a.server.notifications

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

class SimplePushNotificationSenderJvmTest {
    /**
     * The sender's own client uses the default engine, the first one on the classpath.
     */
    @Test
    fun testOwnedHttpClientIsClosedWithItsEngine() = runTest {
        val sender = SimplePushNotificationSender()

        sender.close()

        // The engine shuts down in real time.
        withContext(Dispatchers.Default) {
            withTimeout(5.seconds) { sender.httpClient.engine.coroutineContext.job.join() }
        }
    }
}
