package ai.koog.a2a.client

import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.output.Slf4jLogConsumer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import kotlin.io.path.Path
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * The Python A2A test server in a Testcontainers container, shared by the client integration tests.
 *
 * The image is built from the Dockerfile in `../test-python-a2a-server`. The server is started once, and its host and
 * mapped port are read after the start to configure the test client.
 */
object TestA2AServerContainer {

    private const val EXPOSED_PORT = 9999
    private val STARTUP_TIMEOUT = 20.seconds.toJavaDuration()

    private val image =
        ImageFromDockerfile("test-python-a2a-server:latest", false) // "false" prevents deleting intermediate images
            /*
             * Pass only the files the Dockerfile needs: Testcontainers ignores .dockerignore, and a local `.venv`
             * with symlinks pointing outside the context breaks the build context tar.
             */
            .withFileFromPath("Dockerfile", Path("../test-python-a2a-server/Dockerfile"))
            .withFileFromPath("pyproject.toml", Path("../test-python-a2a-server/pyproject.toml"))
            .withFileFromPath("uv.lock", Path("../test-python-a2a-server/uv.lock"))
            .withFileFromPath("src", Path("../test-python-a2a-server/src"))
    private val container: GenericContainer<*> =
        GenericContainer(image)
            .withTmpFs(mapOf("/tmp" to "rw,noexec,size=16m"))
            .withExposedPorts(EXPOSED_PORT)
            .withReuse(true)
            .waitingFor(Wait.forListeningPort())
            .withLogConsumer(Slf4jLogConsumer(LoggerFactory.getLogger(TestA2AServerContainer::class.java)))
            .withStartupTimeout(STARTUP_TIMEOUT)

    init {
        container.start()
    }

    fun shutdown() = runCatching { container.stop() }

    val host: String by lazy {
        container.host
    }

    val port: Int by lazy {
        container.getMappedPort(EXPOSED_PORT)
    }
}
