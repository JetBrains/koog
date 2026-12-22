---
status: beta
---

# HTTP transport

--8<-- "versioning-snippets.md:beta"

An [`A2AServer`](api:a2a-server::ai.koog.a2a.server.A2AServer) knows nothing about HTTP.
A transport connects it to the network.
Koog provides the JSON-RPC transport over HTTP, which consists of two parts:

* [`JsonRpcServerTransport`](api:a2a-transport-core-jsonrpc::ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport)
  parses JSON-RPC requests, passes them to the server, and turns the results and the errors into JSON-RPC responses.
  It does not depend on any HTTP framework, so you can use it with any server framework,
  see [Use another server framework](#use-another-server-framework).
* The Ktor routes `a2aJsonRpcTransportRoute` and `a2aAgentCardRoute`
  from the `a2a-transport-server-jsonrpc-http` module mount the transport and the agent card
  into a Ktor application.

For the dependencies, see [A2A server](index.md#dependencies).

## JSON-RPC transport

Create the transport from a server:

<!--- INCLUDE
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport

val a2aServer = A2AServer(
    agentExecutor = object : AgentExecutor {
        override suspend fun execute(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor) {}
    },
    agentCard = AgentCard(
        name = "Echo Agent",
        description = "An agent that repeats what you say",
        version = "1.0.0",
        supportedInterfaces = listOf(AgentInterface("http://localhost:8080/a2a", TransportProtocol.JSONRPC, "1.0")),
        capabilities = AgentCapabilities(streaming = true),
        defaultInputModes = listOf("text/plain"),
        defaultOutputModes = listOf("text/plain"),
        skills = emptyList(),
    ),
)

-->
```kotlin
val transport = JsonRpcServerTransport(a2aServer)
```
<!--- KNIT example-agent-to-agent-transport-01.kt -->

The transport checks every request before it passes it to the server:

* **Request envelope.** A request must be a JSON object with `"jsonrpc": "2.0"`, a string `method`,
  and a string or integer `id`. A body that is not valid JSON gets a parse error (`-32700`),
  and any other malformed request gets an Invalid Request error (`-32600`).
  Requests without an `id` and batches are not supported, because every A2A operation returns a result.
* **Protocol version.** The client states the A2A version that it speaks in the `A2A-Version` header.
  Only the header is read: the JSON-RPC binding requires service parameters to be sent as HTTP headers
  ([section 9.2](https://a2a-protocol.org/v1.0.1/specification/#92-service-parameter-transmission)),
  so an `A2A-Version` query parameter is ignored.
  The transport accepts only the versions in `supportedVersions`, which is `1.0` by default.
  Versions are compared by their major and minor numbers.
  A request without the header is treated as a version `0.3` request, as the specification requires,
  so it gets the `-32009` "version not supported" error. See [Errors](../errors.md).
  The check runs before the method name is resolved, so a 0.3 request with a 0.3 method name, such as `message/send`,
  gets the `-32009` error too, not "method not found". A malformed request, as described in the previous item,
  gets `-32700` or `-32600` whatever its version.
  See [Migrating from 0.3](../migration-from-v0_3.md#wire-compatibility).

See the [`JsonRpcServerTransport`](api:a2a-transport-core-jsonrpc::ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport)
API reference for details.

!!! note

    Adding `0.3` to `supportedVersions` lets requests without the header pass the version check,
    but it does not make the SDK understand the 0.3 protocol.

## Use another server framework

`JsonRpcServerTransport` is in the `a2a-transport-core-jsonrpc` module, which depends on no HTTP framework.
To serve an agent with a framework other than Ktor, such as Spring, Quarkus, or Micronaut,
depend on that module and write an endpoint that passes each request to the transport:

```kotlin
dependencies {
    implementation("ai.koog:a2a-server:$koogVersion")
    implementation("ai.koog:a2a-transport-core-jsonrpc:$koogVersion")
    // Your server framework
}
```

<!--- CLEAR -->

The `handleRequest` function of the transport is the entry point.
It already does everything that [the transport does](#json-rpc-transport): it parses and validates the request,
checks the protocol version, resolves the method, calls the server, and turns errors into JSON-RPC error responses.
Your endpoint only does the HTTP part:

* **Request.** Read the raw body of a `POST` request and pass it as `requestRaw`.
  Pass the request headers in a `ServerCallContext`, with case-insensitive names, see
  `withCaseInsensitiveNames`.
  The context reads the `A2A-Version` and `A2A-Extensions` headers by itself, so pass all headers as they are.
  To add your own data to the context, such as the authenticated user, pass `customizeCallContext`,
  see [Call context](#call-context).
* **Single response.** `respond` gets a JSON-RPC response, which is either a result or an error.
  Send it as `application/json`. The Ktor route always uses the `200` status code, because
  a JSON-RPC error is a part of the response body.
* **Stream.** `respondStreaming` gets a `Flow` of JSON-RPC responses for SendStreamingMessage and SubscribeToTask.
  Send each response as one Server-Sent Event with `text/event-stream` content type.
  Collect the flow inside the lambda, or in a coroutine that runs concurrently, because `handleRequest` returns only after the stream ends.
  When the client disconnects, cancel the collection, and the task continues without the stream.

The following example is a Spring WebFlux controller.
It writes the response itself, so that it can choose between a JSON response and a stream:

<!--- INCLUDE
import ai.koog.a2a.serialization.A2AJson
import ai.koog.a2a.transport.ServerCallContext
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport
import ai.koog.a2a.transport.withCaseInsensitiveNames
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.reactor.asFlux
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

-->
```kotlin
@RestController
class A2AController(private val transport: JsonRpcServerTransport) {

    @PostMapping("/a2a")
    suspend fun handle(@RequestBody body: String, exchange: ServerWebExchange) {
        val response = exchange.response
        fun bytes(text: String) = response.bufferFactory().wrap(text.encodeToByteArray())

        transport.handleRequest(
            requestRaw = body,
            ctx = ServerCallContext(headers = exchange.request.headers.withCaseInsensitiveNames()),
            respond = { jsonRpcResponse ->
                response.headers.contentType = MediaType.APPLICATION_JSON
                response.writeWith(Mono.just(bytes(A2AJson.encodeToString(jsonRpcResponse)))).awaitSingleOrNull()
            },
            respondStreaming = { jsonRpcResponses ->
                response.headers.contentType = MediaType.TEXT_EVENT_STREAM
                response.headers.cacheControl = "no-store"
                response.headers.add("X-Accel-Buffering", "no")

                // One flushed SSE event per response; the call returns when the stream ends or the client leaves
                val events = jsonRpcResponses.map { Mono.just(bytes("data: ${A2AJson.encodeToString(it)}\n\n")) }
                response.writeAndFlushWith(events.asFlux()).awaitSingleOrNull()
            },
        )
    }
}
```
<!--- KNIT example-agent-to-agent-transport-02.kt -->

Provide the `JsonRpcServerTransport` as a bean, like any other dependency of the controller.
A `suspend` handler needs `kotlinx-coroutines-reactor` and `kotlin-reflect` on the classpath,
which Spring Boot WebFlux applications with Kotlin usually have.

The Ktor routes do more than the example above. Replicate the following if you need it:

* **Agent card.** The transport does not serve the agent card.
  Serve the card as JSON on a `GET` path, ideally at `/.well-known/agent-card.json`, so that clients can find the agent.
  `a2aAgentCardRoute` adds `ETag`, `Cache-Control`, and `Last-Modified` headers, and answers `304 Not Modified`
  to conditional requests, see [Agent card route](#agent-card-route).
* **SSE headers.** For a stream, the Ktor route also sets `Cache-Control: no-store`, `Connection: keep-alive`,
  and `X-Accel-Buffering: no`, which stops reverse proxies such as nginx from buffering the events.
* **Heartbeat.** The Ktor route can write an SSE comment line (`: heartbeat`) every `heartbeatPeriod`,
  so that a stream whose client has gone away is released, see [SSE heartbeat](#sse-heartbeat).
  Without it, the stream is released only when the task ends or a write fails.

## Mount the transport in Ktor

`a2aJsonRpcTransportRoute` mounts the transport at a path of your Ktor application.
The route handles all A2A operations at that single path:
regular operations get a JSON response, and the streaming operations
(SendStreamingMessage and SubscribeToTask) get a stream of Server-Sent Events,
in which every event is a JSON-RPC response, see [Responses and streaming](streaming.md).
An error that happens before a stream starts is still a regular JSON response.

The route has the following requirements and parameters:

* The `SSE` plugin must be installed in the application. Otherwise, mounting the route fails.
* The route does not install `ContentNegotiation`, so you can mount it into an application that installs it.
* `heartbeatPeriod` enables a heartbeat on streams, see [SSE heartbeat](#sse-heartbeat).
* `customizeCallContext` enriches the context of each call, see [Call context](#call-context).

The route does not serve the agent card, use [`a2aAgentCardRoute`](#agent-card-route) for it.

### Mount several agents

To serve several agents from one application, create a server and a transport for each agent
and mount them under different paths:

<!--- INCLUDE
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport
import ai.koog.a2a.transport.server.jsonrpc.http.a2aAgentCardRoute
import ai.koog.a2a.transport.server.jsonrpc.http.a2aJsonRpcTransportRoute
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE

class SilentAgentExecutor : AgentExecutor {
    override suspend fun execute(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor) {}
}

fun cardAt(path: String) = AgentCard(
    name = "Agent at $path",
    description = "An agent served at $path",
    version = "1.0.0",
    supportedInterfaces = listOf(AgentInterface("http://localhost:8080/a2a$path", TransportProtocol.JSONRPC, "1.0")),
    capabilities = AgentCapabilities(streaming = true),
    defaultInputModes = listOf("text/plain"),
    defaultOutputModes = listOf("text/plain"),
    skills = emptyList(),
)

val firstAgentCard = cardAt("/agent-1")
val secondAgentCard = cardAt("/agent-2")

-->
```kotlin
fun main() {
    val firstTransport = JsonRpcServerTransport(A2AServer(SilentAgentExecutor(), firstAgentCard)) // First agent
    val secondTransport = JsonRpcServerTransport(A2AServer(SilentAgentExecutor(), secondAgentCard)) // Second agent

    embeddedServer(CIO, port = 8080) {
        install(SSE)

        // Other configurations...

        routing {
            // Other routes...

            // Transport routes of the agents
            route("/a2a") {
                a2aJsonRpcTransportRoute("/agent-1", firstTransport)
                a2aJsonRpcTransportRoute("/agent-2", secondTransport)
            }

            // Agent card routes of the agents
            route("/agent-cards") {
                a2aAgentCardRoute("/agent-1", firstAgentCard)
                a2aAgentCardRoute("/agent-2", secondAgentCard)
            }
        }
    }.start(wait = true)
}
```
<!--- KNIT example-agent-to-agent-transport-03.kt -->

Each server has its own storages, so the agents do not share tasks.

## Agent card route

`a2aAgentCardRoute` serves an agent card at a path with HTTP caching headers.
Serve the card at the well-known path `A2APaths.AGENT_CARD_WELL_KNOWN_PATH` (`/.well-known/agent-card.json`),
so that clients can discover the agent from its base URL.

The route serializes the card once when it is created, so the cache validators always match the body.
This also means that the route does not see later changes to the card.
Every response carries the following headers:

* `ETag`: a weak tag derived from the body.
* `Cache-Control: max-age=...`: how long clients may reuse the card. It is one hour by default.
  The route does not add `public`, because the route may be behind authentication.
* `Last-Modified`: the time of the last change of the card. It is the time when the route is created by default.

A request that has a matching `If-None-Match` header, or, if it has none, an `If-Modified-Since` header
that is not earlier than `Last-Modified`, gets the `304 Not Modified` response without a body.

The following example sets the cache lifetime to ten minutes, and fixes `Last-Modified`
so that it stays the same after restarts and across replicas of the server:

<!--- INCLUDE
import ai.koog.a2a.consts.A2APaths
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.transport.server.jsonrpc.http.a2aAgentCardRoute
import io.ktor.server.application.Application
import io.ktor.server.routing.routing
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

val agentCard = AgentCard(
    name = "Echo Agent",
    description = "An agent that repeats what you say",
    version = "1.0.0",
    supportedInterfaces = listOf(AgentInterface("http://localhost:8080/a2a", TransportProtocol.JSONRPC, "1.0")),
    capabilities = AgentCapabilities(streaming = true),
    defaultInputModes = listOf("text/plain"),
    defaultOutputModes = listOf("text/plain"),
    skills = emptyList(),
)

-->
```kotlin
fun Application.agentCardModule() {
    routing {
        a2aAgentCardRoute(
            path = A2APaths.AGENT_CARD_WELL_KNOWN_PATH,
            agentCard = agentCard,
            cacheMaxAge = 10.minutes,
            lastModified = Instant.parse("2026-01-15T00:00:00Z"),
        )
    }
}
```
<!--- KNIT example-agent-to-agent-transport-04.kt -->

Pass `null` as `cacheMaxAge` to omit `Cache-Control`, and `null` as `lastModified` to omit `Last-Modified`.
A negative `cacheMaxAge` throws `IllegalArgumentException`.

## Call context

Every request is handled with a [`ServerCallContext`](api:a2a-core::ai.koog.a2a.transport.ServerCallContext).
The server passes it to its storages, and your agent reads it from `RequestContext.callContext`.
It holds the following:

* `headers`: the HTTP headers of the request. Look them up with case-insensitive names.
* `state`: a map of your own typed values. It is empty by default.
  Keys are `StateKey<T>` objects, and `getFromState` and `getFromStateOrNull` read the values by key.
  If the type of a stored value does not match the type of its key, they throw `IllegalStateException`.
* `requestedVersion`: the A2A version from the `A2A-Version` header.
* `requestedExtensions`: the extensions that the client activated, see [Extensions](#extensions).
* `tenant`: the tenant of the call, from the `tenant` field of the request. See [Tenants](storage.md#tenants).

The transport builds the context from the request, and then calls `customizeCallContext` of the route.
Use it to put data from the HTTP call into `state`, for example, the authenticated user.
The function is suspending, runs for every request that passed the version and method checks,
and has the Ktor `ApplicationCall` as its receiver.
The context that it returns is passed to the server as is.

<!--- INCLUDE
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.transport.StateKey
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport
import ai.koog.a2a.transport.server.jsonrpc.http.a2aJsonRpcTransportRoute
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.basic
import io.ktor.server.auth.principal
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE

fun isValidUser(name: String, password: String): Boolean = name.isNotEmpty() && password.isNotEmpty()

-->
```kotlin
// A key for the authenticated user in the call context
val UserKey = StateKey<String>("user")

fun Application.a2aModule(transport: JsonRpcServerTransport) {
    install(SSE)
    install(Authentication) { // Requires io.ktor:ktor-server-auth
        basic("auth-basic") {
            validate { credentials ->
                // Check the credentials against your user store
                if (isValidUser(credentials.name, credentials.password)) UserIdPrincipal(credentials.name) else null
            }
        }
    }

    routing {
        authenticate("auth-basic") {
            a2aJsonRpcTransportRoute("/a2a", transport) { ctx ->
                // Pass the authenticated user to the server and the agent
                ctx.copy(state = ctx.state + (UserKey to principal<UserIdPrincipal>()!!.name))
            }
        }
    }
}

class GreetingAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        // Read the user in the agent
        val user = context.callContext.getFromStateOrNull(UserKey) ?: "stranger"

        eventProcessor.sendMessage(
            eventProcessor.agentMessage(listOf(TextPart("Hello, $user!")), taskId = null)
        )
    }
}
```
<!--- KNIT example-agent-to-agent-transport-05.kt -->

Some details of `customizeCallContext`:

* It runs after the transport has checked the version, resolved the method, and set `tenant` from the request,
  so it is not called for requests rejected by those checks.
  It can change `tenant`, and the server and its storages use the tenant of the returned context.
* It is meant to enrich the context, but it can reject a request by throwing.
  An `A2AException` is answered as a JSON-RPC error with the code and details of the exception,
  any other exception as an internal error, and the server is not called.
  A streaming request then gets a plain JSON error, not a stream.
* Reject unauthenticated requests with Ktor authentication on the route, as above,
  and authorize the operations in `checkRequest`.
  Throw from `customizeCallContext` only when the context can't be built.
  See [Security](security.md) for a complete example of the authorization.

## Extensions

A client activates the extensions it wants to use with the `A2A-Extensions` header,
which holds a comma-separated list of extension URIs.
The transport puts them into `ServerCallContext.requestedExtensions`.

* If the card declares an extension as `required`, the server rejects all operations except GetExtendedAgentCard
  from clients that do not activate it, with the `-32008` "extension support required" error, see [Errors](../errors.md).
  You can change this check by overriding `checkRequest`, see [Extending A2AServer](index.md#extending-a2aserver).
* Optional extensions are up to your agent.
  The agent reads `requestedExtensions` to find out which of them the client activated:

<!--- INCLUDE
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor

-->
```kotlin
const val UNITS_EXTENSION = "https://example.com/extensions/units/v1"

class RecipeAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        val convertUnits = UNITS_EXTENSION in context.callContext.requestedExtensions
        // ...
        println("Convert units: $convertUnits")
    }
}
```
<!--- KNIT example-agent-to-agent-transport-06.kt -->

## SSE heartbeat

A server notices that a streaming client has gone away only when a write to it fails.
A stream that stays idle, such as a subscription to a task that waits for input,
would otherwise be held until the task ends or the server stops.

To release such streams, pass `heartbeatPeriod` to `a2aJsonRpcTransportRoute`.
The server then writes an SSE comment line (`: heartbeat`) every period, so that a stream is released
after its connection is closed. A shorter period gives a faster cleanup.
By default, `heartbeatPeriod` is `null` and no heartbeat is sent.

<!--- INCLUDE
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport
import ai.koog.a2a.transport.server.jsonrpc.http.a2aJsonRpcTransportRoute
import io.ktor.server.routing.Route
import kotlin.time.Duration.Companion.seconds

-->
```kotlin
fun Route.heartbeatRoute(transport: JsonRpcServerTransport) {
    a2aJsonRpcTransportRoute("/a2a", transport, heartbeatPeriod = 5.seconds)
}
```
<!--- KNIT example-agent-to-agent-transport-07.kt -->

The heartbeat also keeps idle streams alive for clients that rely on a read or inactivity timeout.
Without it, a stream that stays silent may time out on the client side.

Disconnect detection is best-effort and depends on the engine: it needs a failing write and takes a few periods.
With Ktor 3.3.3 on Netty, a client that closes the connection with unread data (a TCP reset) may not be detected,
and its stream then ends with the task or when the server stops.
