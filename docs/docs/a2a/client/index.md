---
status: beta
---

# A2A client

--8<-- "versioning-snippets.md:beta"

The A2A client sends requests to an A2A server.
This page describes how to connect a client to an agent: how to find the agent card, choose the interface,
create the transport, and configure tenants, headers, and timeouts.
To send messages and manage tasks, see [Calls and streaming](calls.md).
For a minimal working client, see [Getting started](../getting-started.md#call-the-agent-from-a-client).

## Dependencies

A2A dependencies are **not** included in `koog-agents`. Add the following to your `build.gradle.kts`:

```kotlin
dependencies {
    // A2A client and agent card resolvers
    implementation("ai.koog:a2a-client:$koogVersion")

    // HTTP JSON-RPC transport
    implementation("ai.koog:a2a-transport-client-jsonrpc-http:$koogVersion")

    // Ktor client engine (choose one that fits your needs)
    implementation("io.ktor:ktor-client-cio:$ktorVersion")
}
```

<!--- CLEAR -->

## How the client is built

An [`A2AClient`](api:a2a-client::ai.koog.a2a.client.A2AClient) is bound to one agent card and one transport:

* The **agent card** describes the agent. The client reads its capabilities to fail early, before it sends a request,
  when you call an operation that the agent does not support. See [Capability checks](calls.md#capability-checks).
* The **transport** sends the requests. It knows the URL of the agent, its tenant, and its protocol version,
  which it takes from an `AgentInterface` of the card.

To create a client:

1. Resolve the agent card with an `AgentCardResolver`.
2. Select the interface that you want to use from the card.
3. Create a transport for that interface.
4. Create an `A2AClient` from the card and the transport.

A client does not change after it is created.
To use another card, for example, the extended card of an authenticated user, create another client.

## Resolve the agent card

An [`AgentCardResolver`](api:a2a-client::ai.koog.a2a.client.AgentCardResolver) fetches the agent card.
The SDK provides two resolvers:

* `UrlAgentCardResolver` downloads the card over HTTP from `baseUrl` + `path`.
  The path is `/.well-known/agent-card.json` by default.
  It accepts cards with snake_case field names and rejects a card that has the same field in both spellings.
  Any failure, such as a network error, a non-2xx status, or a malformed card, is thrown as an `A2AClientException`.
* `ExplicitAgentCardResolver` returns the card that you give it. Use it when you already have the card,
  for example, from a configuration file.

You can implement `AgentCardResolver` yourself to get the card in another way.

A `UrlAgentCardResolver` is `AutoCloseable`.
It creates its own HTTP client, and closes it in `close()`.
If you pass your own client as `baseHttpClient`, the resolver derives its own client from it,
keeps its plugins, and never closes yours.

<!--- INCLUDE
import ai.koog.a2a.client.ExplicitAgentCardResolver
import ai.koog.a2a.client.UrlAgentCardResolver
import ai.koog.a2a.model.AgentCard

-->
```kotlin
suspend fun resolveCards(knownCard: AgentCard) {
    // Fetch the card from https://agent.example.com/.well-known/agent-card.json
    val wellKnownCard = UrlAgentCardResolver(baseUrl = "https://agent.example.com").use { it.resolve() }

    // Fetch the card from another path
    val customPathCard = UrlAgentCardResolver(
        baseUrl = "https://agent.example.com",
        path = "/cards/recipes.json",
    ).use { it.resolve() }

    // Use a card that you already have
    val explicitCard = ExplicitAgentCardResolver(knownCard).resolve()

    println(listOf(wellKnownCard, customPathCard, explicitCard).map { it.name })
}
```
<!--- KNIT example-agent-to-agent-client-01.kt -->

## Select an interface

A card lists the ways to reach the agent in `supportedInterfaces`.
Each [`AgentInterface`](api:a2a-core::ai.koog.a2a.model.AgentInterface) has a URL, a protocol binding,
a protocol version, and optionally a tenant.

The client chooses one interface from this list.
The card lists the interfaces in the agent's order of preference, as the A2A specification
([section 8.3.2](https://a2a-protocol.org/v1.0.1/specification/#832-client-protocol-selection)) says,
so the first interface that you can use is the best one.

An interface is usable if its binding has a transport and its protocol version is 1.x.
Check both: a card can also list `0.3` interfaces, and the server rejects every call to such an interface
with the error `-32009`.
`JSONRPC` is the only binding that the SDK has a transport for.

Pass the chosen interface to the transport, so that the URL and the tenant stay together.

## Create the transport and the client

[`HttpJsonRpcClientTransport`](api:a2a-transport-client-jsonrpc-http::ai.koog.a2a.transport.client.jsonrpc.http.HttpJsonRpcClientTransport)
sends JSON-RPC requests over HTTP to the URL of the interface.
Unary operations are plain HTTP POST requests, and streaming operations read the response as Server-Sent Events.
The transport throws `IllegalArgumentException` if the interface is not a JSON-RPC interface of protocol version 1.x.

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.client.UrlAgentCardResolver
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.transport.client.jsonrpc.http.HttpJsonRpcClientTransport
import ai.koog.a2a.validation.hasMajorVersion

-->
```kotlin
suspend fun connect(baseUrl: String): A2AClient {
    val card = UrlAgentCardResolver(baseUrl).use { it.resolve() }
    val agentInterface = card.supportedInterfaces.firstOrNull {
        it.protocolBinding == TransportProtocol.JSONRPC && hasMajorVersion(it.protocolVersion, major = 1)
    } ?: error("The agent has no JSON-RPC interface of protocol version 1.x")

    return A2AClient(card, HttpJsonRpcClientTransport(agentInterface))
}
```
<!--- KNIT example-agent-to-agent-client-02.kt -->

The client takes ownership of the transport, so closing the client closes the transport.
`A2AClient` is `AutoCloseable`: use `use { }` or call `close()` when you are done.

The transport and the HTTP client behind it follow these rules:

* Without `baseHttpClient`, the transport creates its own Ktor HTTP client with the default engine
  and closes it, engine included.
  On the JVM, a Ktor client engine must be on the classpath.
* With a `baseHttpClient`, the transport derives its own client from it and keeps its engine, proxy, authentication,
  default request, logging, and timeout settings.
  Closing the transport never closes your client or its engine: close it yourself, after the A2A client.
* The transport always disables SSE reconnection, fails on non-2xx responses, and serializes requests and responses
  with its own JSON configuration, ignoring the `ContentNegotiation` of your client.
* If your client has `HttpRequestRetry`, it also applies to the transport and can resend `SendMessage`,
  which is not idempotent. Configure the retries with that in mind.

## Tenant and protocol version

The transport applies two things from the `AgentInterface` to every request, as the A2A specification asks a client to:

* **Tenant.** If the request has no `tenant`, or a blank one, the transport sets it to the `tenant` of the interface.
  A tenant that you set on the request wins.
* **Protocol version.** The transport sends the `A2A-Version` header with the `protocolVersion` of the interface.
  A server rejects requests without a supported version, see [HTTP transport](../server/transport.md#json-rpc-transport).
  If the [call context](#call-context) already has an `A2A-Version` header, the transport keeps it.
  Header names are case-insensitive.

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.transport.client.jsonrpc.http.HttpJsonRpcClientTransport

-->
```kotlin
suspend fun sendWithTenant(card: AgentCard, message: Message) {
    // Usually you pick this interface from card.supportedInterfaces
    val agentInterface = AgentInterface(
        url = "https://agent.example.com/a2a",
        protocolBinding = TransportProtocol.JSONRPC,
        protocolVersion = "1.0",
        tenant = "kitchen",
    )

    A2AClient(card, HttpJsonRpcClientTransport(agentInterface)).use { client ->
        // Sent with the tenant "kitchen" and the header "A2A-Version: 1.0"
        client.sendMessage(SendMessageRequest(message))

        // The tenant of the request wins: sent with the tenant "bakery"
        client.sendMessage(SendMessageRequest(message, tenant = "bakery"))
    }
}
```
<!--- KNIT example-agent-to-agent-client-03.kt -->

The server decides what a tenant means, see [Tenants](../server/storage.md#tenants).

## Call context

Every operation of the client takes an optional
[`ClientCallContext`](api:a2a-core::ai.koog.a2a.transport.ClientCallContext) as its last argument.
It has two parts:

* `headers` are HTTP headers that the transport adds to the request, for example, `Authorization`.
* `state` is a map of your own typed values, keyed by `StateKey`.
  The transport does not send it. Your code in a client or transport subclass reads it,
  for example, to choose the credentials of the user who makes the call.
  Read it with `getFromState` or `getFromStateOrNull`.

To add headers to every call in one place, override `prepareContext` in a subclass of `A2AClient`.
Every operation passes its context through it before it reaches the transport.
The transport adds the tenant and the `A2A-Version` header afterwards, so you do not set them there.

### Extensions

The client does not manage the `A2A-Extensions` header.
To activate extensions, add the header with the URIs of the extensions to the context, either per call or in
`prepareContext`.
If the agent card marks an extension as required, the server rejects the calls that do not activate it with
the `-32008` error, see [Extensions](../server/transport.md#extensions).

The following client reads the user from the call state, and adds the user header and an extension to every call:

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.consts.A2AHeaders
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.transport.ClientCallContext
import ai.koog.a2a.transport.ClientTransport
import ai.koog.a2a.transport.StateKey
import io.ktor.http.HttpHeaders

-->
```kotlin
data class User(val id: String)

object StateKeys {
    val USER = StateKey<User>("user")
}

class UserA2AClient(card: AgentCard, transport: ClientTransport) : A2AClient(card, transport) {
    override fun prepareContext(ctx: ClientCallContext): ClientCallContext {
        val user = ctx.getFromStateOrNull(StateKeys.USER) ?: return ctx

        return ctx.copy(
            headers = ctx.headers + mapOf(
                "X-User-Id" to listOf(user.id),
                A2AHeaders.A2A_EXTENSIONS to listOf("https://example.com/extensions/units/v1"),
            )
        )
    }
}

suspend fun callAsUser(client: UserA2AClient, request: SendMessageRequest, token: String) {
    val ctx = ClientCallContext(
        headers = mapOf(HttpHeaders.Authorization to listOf("Bearer $token")),
        state = mapOf(StateKeys.USER to User("42")),
    )

    client.sendMessage(request, ctx)
}
```
<!--- KNIT example-agent-to-agent-client-04.kt -->

## Timeouts

The transport sets no timeouts: the timeouts of the engine and of your `baseHttpClient` apply.

* A stream can stay idle for a long time, for example, while a task waits for input,
  or before the agent sends its first event.
  Some engines cut off such a stream by default: OkHttp after 10 seconds of reading,
  and Apache5 after 10 seconds of socket inactivity.
* A blocking `sendMessage` can take as long as the agent works on the task.
  Use `returnImmediately` or a long request timeout, see [Calls and streaming](calls.md#send-a-message).

Install `HttpTimeout` on your HTTP client with an infinite socket timeout for streams,
and a request timeout for unary calls.
Ktor does not apply the request timeout to SSE requests, so it limits only unary calls, and you own the timeout
of a long `SendMessage`.

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.transport.client.jsonrpc.http.HttpJsonRpcClientTransport
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig

-->
```kotlin
suspend fun callWithTimeouts(card: AgentCard, agentInterface: AgentInterface) {
    HttpClient(CIO) {
        install(HttpTimeout) {
            socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
            requestTimeoutMillis = 60_000
        }
    }.use { httpClient ->
        // Closing the A2A client does not close httpClient: this block does
        A2AClient(card, HttpJsonRpcClientTransport(agentInterface, httpClient)).use { client ->
            println(client.card.name)
        }
    }
}
```
<!--- KNIT example-agent-to-agent-client-05.kt -->

## What's next

* Send messages, stream results, and manage tasks in [Calls and streaming](calls.md).
* See how clients get errors in [Errors](../errors.md#how-the-client-reports-errors).
* Call A2A agents from a Koog agent in [A2A and Koog integration](../a2a-koog-integration.md#call-a2a-agents-from-a-koog-agent).
* For a complete client, see the
  [A2A examples](https://github.com/JetBrains/koog/tree/develop/examples/simple-examples/src/main/kotlin/ai/koog/agents/example/a2a).
