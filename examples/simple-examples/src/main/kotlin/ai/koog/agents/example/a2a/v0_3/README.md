# Agent-to-Agent (A2A) Examples

**Deprecated.** These examples use the deprecated A2A 0.3 SDK (`ai.koog.a2a.v0_3`, `ai.koog.agents.a2a.v0_3`). See `../README.md` for the A2A 1.0 SDK examples.

Examples demonstrating the A2A protocol for inter-agent communication with standardized message/task workflows, streaming responses, and artifact delivery.

## Examples

### Simple Joke Agent (`simplejoke/`)

Basic message-based communication without tasks.

**Run:**
```bash
# Terminal 1: Start server (port 9998)
./gradlew runExampleSimpleJokeAgentServerV0_3

# Terminal 2: Run client
./gradlew runExampleSimpleJokeAgentClientV0_3
```

### Advanced Joke Agent (`advancedjoke/`)

Task-based workflow with:
- Interactive clarification (InputRequired state)
- Artifact delivery for results
- Graph-based agent strategy with documented nodes/edges
- Streaming response events

**Run:**
```bash
# Terminal 1: Start server (port 9999)
./gradlew runExampleAdvancedJokeAgentServerV0_3

# Terminal 2: Run client
./gradlew runExampleAdvancedJokeAgentClientV0_3
```

## Key Patterns

**Simple Agent:** `sendMessage()` → single response
**Advanced Agent:** `sendMessageStreaming()` → Flow of events (Task, TaskStatusUpdateEvent, TaskArtifactUpdateEvent)

**Task States:** Submitted → Working → InputRequired (optional) → Completed

See code comments in `JokeWriterAgentExecutor.kt` for detailed flow documentation.
