# Module agents-features-a2a-client

Agent feature that gives Koog agents a registry of A2A clients.

## Overview

The `A2AAgentClient` feature holds the `A2AClient`s of the remote A2A agents, keyed by agent id.
Any node of the agent can get a client through `withA2AAgentClient { a2aClientOrThrow(agentId) }`.

The module ships no nodes: write the nodes your workflow needs and call the clients from them.

## Example

Install the feature with the clients:

```kotlin
val agent = AIAgent(promptExecutor, strategy = strategy, llmModel = model) {
    install(A2AAgentClient) {
        a2aClients = mapOf("weather" to weatherClient)
    }
}
```

Write a node factory that uses a client:

```kotlin
fun nodeAskA2AAgent(agentId: String, name: String? = null): AIAgentNodeDelegate<String, String> =
    node(name) { question ->
        withA2AAgentClient {
            val request = SendMessageRequest(
                message = Message(
                    messageId = Uuid.random().toString(),
                    role = Role.ROLE_USER,
                    parts = listOf(TextPart(question)),
                )
            )
            val parts = when (val response = a2aClientOrThrow(agentId).sendMessage(request)) {
                is Message -> response.parts
                is Task -> response.status.message?.parts.orEmpty()
            }
            parts.filterIsInstance<TextPart>().joinToString("\n") { it.text }
        }
    }
```

## Key Components

- **`A2AAgentClient`**: The feature, with the registry of `A2AClient`s (`a2aClients`)
- **`withA2AAgentClient`**, **`a2aAgentClient()`**: Access to the feature from a node
- **`a2aClientOrThrow`**: The client registered with an agent id

## Related Modules

- `agents-features-a2a-server`: Server-side A2A agent feature
- `agents-features-a2a-core`: Core A2A utilities and converters
