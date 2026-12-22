package ai.koog.a2a.server.notifications

import ai.koog.a2a.consts.A2AHeaders
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.serialization.A2AJson
import ai.koog.a2a.serialization.EventSerializer
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.ServerResponseException
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.job
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Simple implementation of a notification sender: performs an HTTP `POST` of the event to the config URL.
 *
 * ### Requests
 *
 * - The body is the [Event] serialized as a `StreamResponse` (for example, `{"task": {...}}`) with
 *   the `application/json` content type.
 * - The content type deliberately deviates from the specification: webhook calls use the payloads of the HTTP+JSON
 *   binding, whose `Content-Type` SHOULD be `application/a2a+json`. The sender uses `application/json`, like the
 *   Python A2A SDK, because receivers commonly accept only that.
 * - For another content type or any other request customization, implement [PushNotificationSender].
 * - If [TaskPushNotificationConfig.authentication] has non-empty credentials, the
 *   `Authorization: <scheme> <credentials>` header is set.
 * - If [TaskPushNotificationConfig.token] is non-empty, it is sent in the [A2AHeaders.X_A2A_NOTIFICATION_TOKEN] header.
 *   This is a convention of the Python A2A SDK, not a part of the specification.
 * - The request is bound by [timeout]. The specification recommends 10-30 seconds.
 * - Redirects are never followed, even if [baseHttpClient] follows them, so a notification only reaches the config URL.
 * - A failure is thrown:
 *   - an HTTP status of 300 or above as a [ResponseException] (for example, a [ServerResponseException] for a 5xx
 *     status);
 *   - the expiry of [timeout] as an [HttpRequestTimeoutException];
 *   - a connection or other I/O error as the exception of the client engine.
 *
 * Doesn't perform any configuration validation (for example, the safety of the URL).
 *
 * ### Client ownership
 *
 * - When [baseHttpClient] is `null`, the sender creates its own [HttpClient] with the default engine (on the JVM, a
 *   Ktor client engine must be on the classpath) and closes it, engine included, in [close].
 * - A supplied client stays owned by the caller: the sender derives its own client from it with [HttpClient.config],
 *   and [close] releases only that derived client, never the supplied client or its engine.
 *
 * ### Supplied client security
 *
 * The derived client keeps every plugin and default of [baseHttpClient] (default request headers and base URL,
 * authentication, cookies, logging, retries, etc.), and they all apply to webhook requests, whose URLs are chosen by
 * remote clients. Credentials configured on the client can leak to any registered URL.
 *
 * Don't reuse a client that makes trusted requests (for example, one carrying API keys or other credentials); pass a
 * dedicated client instead.
 *
 * @param baseHttpClient The client to derive the sender's client from, or `null` to create and own one.
 * @param timeout The timeout of the whole request. Defaults to 15 seconds.
 */
public class SimplePushNotificationSender(
    baseHttpClient: HttpClient? = null,
    timeout: Duration = DEFAULT_TIMEOUT,
) : PushNotificationSender, AutoCloseable {
    /**
     * Defaults of [SimplePushNotificationSender].
     */
    public companion object {
        private val logger = KotlinLogging.logger {}

        /**
         * The default timeout of a single notification request.
         */
        public val DEFAULT_TIMEOUT: Duration = 15.seconds
    }

    private val ownsHttpClient: Boolean = baseHttpClient == null

    internal val httpClient: HttpClient = run {
        val configure: HttpClientConfig<*>.() -> Unit = {
            install(HttpTimeout) {
                requestTimeoutMillis = timeout.inWholeMilliseconds
            }

            expectSuccess = true

            /*
             * A redirect would send the notification to a URL the config validation never saw.
             * followRedirects = false turns off the redirects of the JS fetch engine and the implicit HttpRedirect.
             * Installing HttpRedirect again overrides the config of one the base client installed explicitly, which
             * the derived client inherits: with checkHttpMethod, a POST is never redirected.
             */
            followRedirects = false
            install(HttpRedirect) {
                checkHttpMethod = true
            }
        }

        baseHttpClient?.config(configure) ?: HttpClient(configure)
    }

    override suspend fun send(config: TaskPushNotificationConfig, event: Event) {
        logger.debug { "Sending push notification configId='${config.id}' for taskId='${config.taskId}'" }

        val payload = A2AJson.encodeToString(EventSerializer, event)

        httpClient.post(config.url) {
            config.authentication?.let { auth ->
                auth.credentials?.takeIf { it.isNotEmpty() }?.let { credentials ->
                    headers[HttpHeaders.Authorization] = "${auth.scheme} $credentials"
                }
            }

            config.token?.takeIf { it.isNotEmpty() }?.let { token ->
                headers[A2AHeaders.X_A2A_NOTIFICATION_TOKEN] = token
            }

            contentType(ContentType.Application.Json)
            setBody(payload)
        }

        logger.debug { "Sent push notification successfully configId='${config.id}' for taskId='${config.taskId}'" }
    }

    override fun close() {
        if (ownsHttpClient) {
            httpClient.close()
        } else {
            /*
             * HttpClient.close() would also close the base client's engine when the base client owns it.
             * Completing the job relies on a Ktor internal (the client's job being a CompletableJob): Ktor has no
             * public way to release only a derived client. It may break with newer Ktor versions; check it when
             * upgrading.
             */
            (httpClient.coroutineContext.job as CompletableJob).complete()
        }
    }
}
