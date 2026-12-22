# Module agents-features-a2a-server

Agent feature that gives Koog agents access to the current A2A turn.

## Overview

The `A2AAgentServer` feature holds the `RequestContext` and the `TurnEventProcessor` of the A2A turn the agent runs
in. Any node of the agent can read them through `withA2AAgentServer { context / eventProcessor }`.

The module ships no nodes: write the nodes your workflow needs and send the events from them. Message storage is
yours too: bind `ContextMessageStorage(context.contextId, context.callContext, storage)` where you need it.

## Turn rules

The rules are owned by `AgentExecutor.execute` and `TurnEventProcessor` in `a2a-server`. In short:

- The turn ends when `execute` returns, so the executor must run the agent to completion.
- Before the agent finishes, send a terminal or an interrupted task status.
- A `Message` reply closes the turn, and is allowed only for a turn that doesn't continue a task.

## Example

Install the feature in an executor, which creates the agent for each turn:

```kotlin
class MyAgentExecutor : AgentExecutor {
    override suspend fun execute(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor) {
        val agent = AIAgent(promptExecutor, strategy = strategy, llmModel = model) {
            install(A2AAgentServer) {
                this.context = context
                this.eventProcessor = eventProcessor
            }
        }
        agent.run(context.params.message.parts.filterIsInstance<TextPart>().joinToString("\n") { it.text })
    }
}
```

Write a node factory that sends the events:

```kotlin
fun nodeCompleteA2ATask(name: String? = null): AIAgentNodeDelegate<String, String> =
    node(name) { answer ->
        withA2AAgentServer {
            eventProcessor.sendTask(TaskState.TASK_STATE_WORKING)
            eventProcessor.sendStatusUpdate(
                TaskState.TASK_STATE_COMPLETED,
                eventProcessor.agentMessage(listOf(TextPart(answer))),
            )
        }
        answer
    }
```

## Key Components

- **`A2AAgentServer`**: The feature, with the turn's `context` and `eventProcessor`
- **`withA2AAgentServer`**, **`a2aAgentServer()`**: Access to the feature from a node

## Related Modules

- `agents-features-a2a-client`: Client-side A2A agent feature
- `agents-features-a2a-core`: Core A2A utilities and converters
