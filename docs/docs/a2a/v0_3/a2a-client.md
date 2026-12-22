---
status: deprecated
---

# A2A 0.3 client

--8<-- "a2a-snippets.md:v0_3-deprecated"

--8<-- "versioning-snippets.md:beta"

The A2A client enables you to communicate with A2A-compliant agents over the network.
It provides a complete implementation of
the [A2A protocol specification](https://a2a-protocol.org/latest/specification/), handling agent discovery, message
exchange, task management, and real-time streaming responses.

## Dependencies

To use the A2A client in your project, add the following dependencies to your `build.gradle.kts`:

```kotlin
dependencies {
    // Core A2A client library
    implementation("ai.koog:a2a-v0_3-client:$koogVersion")

    // HTTP JSON-RPC transport (most common)
    implementation("ai.koog:a2a-v0_3-transport-client-jsonrpc-http:$koogVersion")

    // Ktor client engine (choose one that fits your needs)
    implementation("io.ktor:ktor-client-cio:$ktorVersion")
}
```

<!--- CLEAR -->

## Overview

The A2A client acts as a bridge between your application and A2A-compliant agents.
It orchestrates the entire communication lifecycle while maintaining protocol compliance and providing robust session
management.

## Core components

### A2AClient

The main client class implementing the complete A2A protocol. It serves as the central coordinator that:

- **Manages** connections and agent discovery through pluggable resolvers
- **Orchestrates** message exchange and task operations with automatic protocol compliance
- **Handles** streaming responses and real-time communication when supported by agents
- **Provides** comprehensive error handling and fallback mechanisms for robust applications

The `A2AClient` accepts two required parameters:

* `ClientTransport` which handles network communication layer
* `AgentCardResolver` which handles agent discovery and metadata retrieval

The `A2AClient` interface provides several key methods for interacting with A2A agents:

* `connect` method - To connect to the agent and retrieve its capabilities, which discovers what the agent can do and
  caches the AgentCard
* `sendMessage` method - To send a message to the agent and receive a single response for simple request-response
  patterns
* `sendMessageStreaming` method - To send a message with streaming support for real-time responses, which returns a Flow
  of events including partial messages and task updates
* `getTask` method - To query the status and details of a specific task
* `cancelTask` method - To cancel a running task if the agent supports cancellation
* `cachedAgentCard` method - To get the cached agent card without making a network request, which returns null if
  connect hasn't been called yet

### ClientTransport

The `ClientTransport` interface handles the low-level network communication while the A2A client manages the protocol
logic.
It abstracts away transport-specific details, allowing you to use different protocols seamlessly.

#### HTTP JSON-RPC Transport

The most common transport for A2A agents:

<!--- INCLUDE
import ai.koog.a2a.v0_3.transport.client.jsonrpc.http.HttpJSONRPCClientTransport
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json

-->
```kotlin
val transport = HttpJSONRPCClientTransport(
    url = "https://agent.example.com/a2a",        // Agent endpoint URL
    baseHttpClient = HttpClient(CIO) {            // Optional: custom HTTP client
        install(ContentNegotiation) {
            json()
        }
        install(HttpTimeout) {
            requestTimeoutMillis = 30000
        }
    }
)
```
<!--- KNIT example-agent-to-agent-legacy-client-01.kt -->

### AgentCardResolver

The `AgentCardResolver` interface retrieves agent metadata and capabilities.
It enables agent discovery from various sources and supports caching strategies for optimal performance.

#### URL Agent Card Resolver

Fetch agent cards from HTTP endpoints following A2A conventions:

<!--- INCLUDE
import ai.koog.a2a.v0_3.client.UrlAgentCardResolver
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO

-->
```kotlin
val agentCardResolver = UrlAgentCardResolver(
    baseUrl = "https://agent.example.com",           // Base URL of the agent service
    path = "/.well-known/agent-card.json",           // Standard agent card location
    baseHttpClient = HttpClient(CIO),                // Optional: custom HTTP client
)
```
<!--- KNIT example-agent-to-agent-legacy-client-02.kt -->

## Quickstart

### 1. Create the Client

Define the transport and agent card resolver and create the client.

<!--- INCLUDE
import ai.koog.a2a.v0_3.client.A2AClient
import ai.koog.a2a.v0_3.client.UrlAgentCardResolver
import ai.koog.a2a.v0_3.transport.client.jsonrpc.http.HttpJSONRPCClientTransport

-->
```kotlin
// HTTP JSON-RPC transport
val transport = HttpJSONRPCClientTransport(
    url = "https://agent.example.com/a2a"
)

// Agent card resolver
val agentCardResolver = UrlAgentCardResolver(
    baseUrl = "https://agent.example.com",
    path = "/.well-known/agent-card.json"
)

// Create client
val client = A2AClient(transport, agentCardResolver)
```
<!--- KNIT example-agent-to-agent-legacy-client-03.kt -->

### 2. Connect and Discover

Connect to the agent and retrieve its card.
Having agent's card enables you to query its capabilities and perform other operations, for example, check if it
supports streaming.

<!--- INCLUDE
import ai.koog.a2a.v0_3.client.A2AClient

suspend fun connect(client: A2AClient) {
-->
<!--- SUFFIX
}
-->
```kotlin
// Connect and retrieve agent capabilities
client.connect()
val agentCard = client.cachedAgentCard()

println("Connected to: ${agentCard.name}")
println("Supports streaming: ${agentCard.capabilities.streaming}")
```
<!--- KNIT example-agent-to-agent-legacy-client-04.kt -->

### 3. Send Messages

Send a message to the agent and receive a single response.
The response can be either the message if the agent responded directly, or a task event if the agent is performing a
task.

<!--- INCLUDE
import ai.koog.a2a.v0_3.client.A2AClient
import ai.koog.a2a.v0_3.model.Message
import ai.koog.a2a.v0_3.model.MessageSendParams
import ai.koog.a2a.v0_3.model.Role
import ai.koog.a2a.v0_3.model.Task
import ai.koog.a2a.v0_3.model.TaskState
import ai.koog.a2a.v0_3.model.TextPart
import ai.koog.a2a.v0_3.transport.Request
import java.util.UUID

suspend fun sendMessage(client: A2AClient) {
-->
<!--- SUFFIX
}
-->
```kotlin
val message = Message(
    messageId = UUID.randomUUID().toString(),
    role = Role.User,
    parts = listOf(TextPart("Hello, agent!")),
    contextId = "conversation-1"
)

val request = Request(data = MessageSendParams(message))
val response = client.sendMessage(request)

// Handle response
when (val event = response.data) {
    is Message -> {
        val text = event.parts
            .filterIsInstance<TextPart>()
            .joinToString { it.text }
        print(text) // Stream partial responses
    }
    is Task -> {
        if (event.status.state == TaskState.Completed) {
            println("\nTask completed")
        }
    }
}
```
<!--- KNIT example-agent-to-agent-legacy-client-05.kt -->

### 4. Send Messages Streaming

The A2A client supports streaming responses for real-time communication.
Instead of receiving a single response, it returns a `Flow` of events including messages and task updates.

<!--- INCLUDE
import ai.koog.a2a.v0_3.client.A2AClient
import ai.koog.a2a.v0_3.model.Message
import ai.koog.a2a.v0_3.model.MessageSendParams
import ai.koog.a2a.v0_3.model.TaskStatusUpdateEvent
import ai.koog.a2a.v0_3.model.TextPart
import ai.koog.a2a.v0_3.transport.Request

suspend fun sendMessageStreaming(client: A2AClient, request: Request<MessageSendParams>) {
-->
<!--- SUFFIX
}
-->
```kotlin
// Check if agent supports streaming
if (client.cachedAgentCard().capabilities.streaming == true) {
    client.sendMessageStreaming(request).collect { response ->
        when (val event = response.data) {
            is Message -> {
                val text = event.parts
                    .filterIsInstance<TextPart>()
                    .joinToString { it.text }
                print(text) // Stream partial responses
            }
            is TaskStatusUpdateEvent -> {
                if (event.final) {
                    println("\nTask completed")
                }
            }
            else -> {}
        }
    }
} else {
    // Fallback to non-streaming
    val response = client.sendMessage(request)
    // Handle single response
}
```
<!--- KNIT example-agent-to-agent-legacy-client-06.kt -->

### 5. Manage Tasks

A2A Client provides methods to control server tasks by asking for their status and cancelling them.

<!--- INCLUDE
import ai.koog.a2a.v0_3.client.A2AClient
import ai.koog.a2a.v0_3.model.TaskIdParams
import ai.koog.a2a.v0_3.model.TaskQueryParams
import ai.koog.a2a.v0_3.model.TaskState
import ai.koog.a2a.v0_3.transport.Request

suspend fun manageTasks(client: A2AClient) {
-->
<!--- SUFFIX
}
-->
```kotlin
// Query task status
val taskRequest = Request(data = TaskQueryParams(id = "task-123"))
val taskResponse = client.getTask(taskRequest)
val task = taskResponse.data

println("Task state: ${task.status.state}")

// Cancel running task
if (task.status.state == TaskState.Working) {
    val cancelRequest = Request(data = TaskIdParams(id = "task-123"))
    val cancelledTask = client.cancelTask(cancelRequest).data
    println("Task cancelled: ${cancelledTask.status.state}")
}
```
<!--- KNIT example-agent-to-agent-legacy-client-07.kt -->
