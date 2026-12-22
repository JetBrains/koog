# Agent-to-Agent (A2A) Examples

Examples demonstrating the A2A protocol (version 1.0) for inter-agent communication with standardized message/task workflows, streaming responses, and artifact delivery.

## Examples

### Simple Joke Agent (`simplejoke/`)

Basic message-based communication without tasks. The conversation history of each context is kept in a message storage.

**Run:**
```bash
# Terminal 1: Start server (port 9998)
./gradlew runExampleSimpleJokeAgentServer

# Terminal 2: Run client
./gradlew runExampleSimpleJokeAgentClient
```

### Advanced Joke Agent (`advancedjoke/`)

Task-based workflow with:
- Interactive clarification (`TASK_STATE_INPUT_REQUIRED` state): the agent asks a question and ends the turn; the client
  answers with a new message for the same task
- Artifact delivery for results
- Graph-based agent strategy with documented nodes/edges
- Streaming response events

**Run:**
```bash
# Terminal 1: Start server (port 9999)
./gradlew runExampleAdvancedJokeAgentServer

# Terminal 2: Run client
./gradlew runExampleAdvancedJokeAgentClient
```

## Key Patterns

**Simple Agent:** `sendMessage()` → single response (a `Message`)
**Advanced Agent:** `sendMessageStreaming()` → `Flow<Event>` (`Task`, `TaskStatusUpdateEvent`, `TaskArtifactUpdateEvent`,
`Message`)

**Task States:** `SUBMITTED` → `INPUT_REQUIRED` (optional, the stream ends; the next message continues the task) →
`WORKING` → `COMPLETED`

**Server side:** the executor installs the `A2AAgentServer` feature, which gives the agent's nodes the current turn
(`context` and `eventProcessor`) through `withA2AAgentServer { }`. The nodes send events with the `TurnEventProcessor`
helpers (`sendTask`, `sendStatusUpdate`, `sendArtifact`, `agentMessage`).

The examples for the deprecated A2A 0.3 SDK are in `v0_3/`.

See code comments in `JokeWriterAgentExecutor.kt` for detailed flow documentation.
