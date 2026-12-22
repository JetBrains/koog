# A2A Module Development Guidelines

## Module Overview

The A2A (Agent-to-Agent) module is a **meta-module** within the larger Koog project that implements a comprehensive client and server library for the A2A protocol, a standardized communication protocol for AI agents based on the specification at https://a2a-protocol.org/v1.0.1/specification/.

**Important**: Since this is a meta-module inside a bigger root project, the Gradle wrapper executable is located one directory up. All Gradle commands must use `../gradlew` when running from the a2a directory.

### Purpose
- **Agent Discovery**: Through AgentCard manifests describing agent capabilities and interfaces
- **Message Exchange**: Standardized message format with support for different content types
- **Task Management**: Long-running operations with state tracking and lifecycle management
- **Push Notifications**: Asynchronous notifications for task updates
- **Transport Protocol**: JSON-RPC over HTTP
- **Authentication & Security**: OpenAPI 3.0 compatible security schemes

### Submodules Architecture

1. **a2a-core**: Core abstractions, data models, and transport interfaces
   - AgentCard, Message, Task, Event hierarchy
   - Transport interfaces: ClientTransport, ServerTransport, RequestHandler
   - Depends only on kotlinx-serialization and kotlinx-coroutines

2. **a2a-client**: High-level client library for communicating with A2A servers
   - A2AClient wrapper, AgentCardResolver
   - Capability validation, request/response handling
   - Depends on: a2a-core, Ktor HTTP client

3. **a2a-server**: Server-side implementation for hosting A2A agents
   - A2AServer, AgentExecutor interface, turn management
   - Storage abstractions with in-memory implementations
   - Push notification sending over a Ktor HTTP client
   - Depends on: a2a-core, Ktor HTTP client, agents-utils (`RWLock`), logging

4. **a2a-transport**: Transport implementations
   - a2a-transport-core-jsonrpc: JSON-RPC protocol base classes
   - a2a-transport-client-jsonrpc-http: HTTP JSON-RPC client transport
   - a2a-transport-server-jsonrpc-http: HTTP JSON-RPC server transport

5. **a2a-test**: Shared test fixtures, not published
   - `BaseHelloWorldInteropTest`: interop scenarios run by the client tests against the Python server and by the server
     tests against the Koog server

6. **Test servers**
   - test-python-a2a-server: Python a2a-sdk server, run in Docker by the a2a-client integration tests
   - test-tck: the Koog server under test (`a2a-test-server-tck`) and scripts that run the official A2A TCK against it

## Technologies & Libraries

### Core Dependencies (from gradle/libs.versions.toml)
- **Kotlin Multiplatform**
- **kotlinx-serialization**: JSON serialization for protocol messages
- **kotlinx-coroutines**: Async/concurrent programming, Flow APIs
- **kotlin.time**: Timestamp handling in protocol messages (`Instant`)
- **ktor3**: HTTP client/server for transport implementations
- **oshai-kotlin-logging**: Structured logging

### Testing Libraries
- **kotlin-test**: Multiplatform test framework
- **kotest-assertions**: Rich assertion library for complex objects
- **kotlinx-coroutines-test**: Testing coroutines with runTest
- **testcontainers**: Docker-based integration testing
- **logback-classic**: Runtime logging for tests

### Platform Support
- All modules are Kotlin Multiplatform with the client and server code in `commonMain`, built for JVM, JS, wasmJs,
  Android, and iOS
- Tests run on JVM (`jvmTest`) and JS (`jsTest`); the HTTP integration tests and the Docker-based client tests are
  JVM-only

## Development Guidelines

### Architecture Decisions
⚠️ **CRITICAL**: Never make design and architecture decisions independently. Always ask the user for confirmation before:
- Adding new transport protocols
- Changing storage interfaces
- Modifying core protocol message formats
- Adding new authentication schemes
- Changing turn management behavior
- Doing other sorts of major architectural changes

### API Visibility
- Use `explicitApi()` - all public APIs must have explicit visibility modifiers
- Prefer `public` declarations for APIs, `internal` for implementation details
- Use `@InternalA2AApi` annotation for APIs that are public but internal to the module

### Naming Conventions
- Classes: PascalCase (`A2AServer`, `TurnManager`, `AgentExecutor`)
- Interfaces: Same as classes, often ending in -or/-er for behaviors (`AgentExecutor`)
- Functions: camelCase with descriptive names (`onSendMessage`, `getByContext`)
- Properties: camelCase (`agentCard`, `turnMutex`)
- Acronyms: two-letter acronyms stay uppercase, longer ones are capitalized like words (`JsonRpcRequest`,
  `HttpJsonRpcClientTransport`, `baseUrl`). Exceptions: `A2A` (the protocol name), and model classes, which mirror the
  a2a.proto names exactly (`APIKeySecurityScheme`, `HTTPAuthSecurityScheme`).

### Async Patterns
- Use `suspend` functions for all async operations
- Prefer `Flow` for streaming APIs (task events, message streams)
- Use `RWLock` pattern: `rwLock.withReadLock/withWriteLock` for concurrent access
- Use `Mutex` for single-threaded critical sections: `mutex.withLock`

### Error Handling
- Use domain-specific exceptions (`A2AInternalErrorException`, `TaskOperationException`)
- Propagate errors properly in async contexts
- Include contextual information in exception messages

### Comments and KDoc
Comments explain intent, constraints, protocol requirements, lifecycle and concurrency subtleties, or non-obvious
trade-offs.

- Keep comments concise, concrete, and in plain language. Comment only where the code is non-trivial or needs context;
  never restate the code.
- No narration of history or refactors ("previously...", "after M8...") and no slice, milestone, or decision ids (`D-3`).
- Use a block comment (`/* ... */`) for a multi-line non-KDoc comment, never consecutive `//` lines.
- Start every KDoc on a new line after `/**`, even a one-sentence one: no `/** Sends one frame. */`.

```kotlin
/*
 * Release the stream lock before publishing, so a slow subscriber can't block the agent.
 */

/**
 * Sends one event to every subscriber of the task.
 */
```

#### Public versus internal
All public APIs have KDoc (`explicitApi()`).
- Public KDoc documents the contract: parameters, results, exceptions (`@throws` with conditions), cancellation,
  ownership, lifecycle, when the signature doesn't make them evident. It may be detailed. Link with `[Type]` /
  `[Type.member]`; add an example only for complex APIs.
- Internal and private declarations get a few short sentences: why it exists and what it does.
- Explain an implementation detail inline, at the line it concerns, not in the KDoc above.
- A self-evident declaration (a wire constant, an enum entry whose name is its value) gets
  `@Suppress("MissingKDocForPublicAPI")` instead of a KDoc that restates the name. Put it on the declaration, or on the
  enclosing object or class when all its members are such declarations.
  A public companion object without KDoc gets the suppression on the companion object itself, not on its members.
- Drop what a reader wouldn't get wrong without it: restatements, "see [X]" chains, invariants stated in another KDoc.
  If a short comment leaves the code unclear, prefer a clearer name or extraction over a longer comment.
- Code examples in KDoc are not compiled. When an API or behaviour changes, update the example snippets in the affected
  KDocs too.

#### Properties and parameters
- A public primary-constructor property: `@property` in the class KDoc, never a KDoc above the property.
- A property declared in the class body: a KDoc directly above it.
- A constructor argument that isn't a public property: `@param` in the class KDoc.
- Tag only what name and type don't make evident. Tag text starts with a capital letter and ends with a period.

#### Long comments
Long comments must be easy to scan; never a wall of text.
- Short paragraphs, one idea each. Put enumerations, alternatives, and case lists in bullets, not chained clauses.
- Split a KDoc with several topics into `###` sections (`####` for subsections), each heading on its own line followed
  by a blank KDoc line. Keep a one- or two-paragraph KDoc as plain prose.
- A long block comment gets the same structure (paragraphs, lists); headings are optional.

```kotlin
/**
 * Shuts the server down after letting running turns finish for [gracePeriod].
 *
 * ### Requests
 *
 * New turns are rejected at once; reads stay accepted until the grace period ends.
 *
 * ### Failure
 *
 * Turns still running after [gracePeriod] are cancelled, and their tasks keep their last persisted state.
 */
```

## Testing Requirements

### Mandatory Test Execution
⚠️ **ALWAYS** run the specific test suite using Gradle's jvmTest task to ensure changes work correctly:

```bash
# Run all tests in a specific module
../gradlew :a2a:a2a-server:jvmTest

# Run a specific test class
../gradlew :a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.tasks.InMemoryTaskStorageTest"

# Run a specific test method
../gradlew :a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.tasks.InMemoryTaskStorageTest.testStoreAndRetrieveTask"
```

### Testing Approach: Crucial Minimum
- **Focus on core functionality** - test essential behavior, not implementation details
- **Separate dedicated tests** - one test method per core scenario/edge case
- **Avoid verbose, unnecessary tests** - don't test trivial getters/setters
- **Test error conditions** - verify proper exception handling and error states
- **Server test layers** - `A2AServer*Test` covers every documented behaviour of the server. The turn-layer tests
  (`TurnManager`, `TaskEventStream`, `TurnEventProcessor`) cover only internal mechanisms (turn slot, gate, teardown
  order, stream lock, eviction timing, storage write failures) and the agent-facing contract of the public
  `TurnEventProcessor`. Don't repeat a server-level scenario in the turn layer.
- **Stress tests are opt-in** - `StressA2AServerJsonRpcIntegrationTest` is skipped unless `A2A_STRESS_TESTS=true`. After
  concurrency changes in the server or turn layer, run it: `A2A_STRESS_TESTS=true ../gradlew :a2a:a2a-server:jvmTest
  --tests "ai.koog.a2a.server.jsonrpc.StressA2AServerJsonRpcIntegrationTest" --rerun`.

#### Preferred Assertion Pattern
**✅ DO**: Assert on whole objects when possible (especially data classes):
```kotlin
assertEquals(expectedTask, actualTask)  // Compares all properties
assertEquals(listOf(expectedArtifact), retrieved?.artifacts)
```

**❌ AVOID**: Bunch of individual field assertions unless necessary:
```kotlin
// Avoid this pattern:
assertEquals(expected.id, actual.id)
assertEquals(expected.contextId, actual.contextId)
assertEquals(expected.status, actual.status)
// ... many more individual assertions
```

### Integration Tests
- **Docker-based testing**: a2a-client runs its integration tests against the Python test server in a Testcontainers
  container, built from `test-python-a2a-server`; they are skipped when Docker isn't available
- **Test isolation**: Each test should be independent and clean up after itself

### Test Structure Examples

**Unit Tests** (InMemoryTaskStorageTest pattern):
```kotlin
class InMemoryTaskStorageTest {
    private lateinit var storage: InMemoryTaskStorage

    @BeforeTest
    fun setUp() {
        storage = InMemoryTaskStorage()
    }

    @Test
    fun testStoreAndRetrieveTask() = runTest {
        val task = createTask(id = "task-1", contextId = "context-1")
        storage.update(task, ctx)

        assertEquals(task, storage.get("task-1", TaskProjection(), ctx))  // Whole object assertion
    }
}
```

**Interop Tests** (A2AClientJsonRpcIntegrationTest pattern): a concrete class extends `BaseHelloWorldInteropTest`
from a2a-test, supplies the client and the expected server-specific values, and re-declares each scenario with `@Test`:
```kotlin
@ExtendWith(DockerAvailableCondition::class)
class A2AClientJsonRpcIntegrationTest : BaseHelloWorldInteropTest() {
    override val expectedExtendedAgentCard = AgentCard(...)

    @Test
    override fun `test send message`() =
        super.`test send message`()
}
```

## Implementation Patterns

### Transport Layer Abstraction
- Implement `ClientTransport` interface for new client protocols
- Implement `ServerTransport` and `RequestHandler` for new server protocols
- Keep protocol logic separate from transport mechanism
- Use suspend functions for all transport operations

### Storage Interface Pattern
Storage methods are `suspend` and take the request's `ServerCallContext`, so an implementation can scope data per
caller. Each interface (`TaskStorage`, `MessageStorage`, `PushNotificationConfigStorage`) has an in-memory
implementation guarded by an `RWLock`:
```kotlin
public interface TaskStorage {
    public suspend fun get(request: GetTaskRequest, callContext: ServerCallContext): Task?
    public suspend fun update(event: TaskEvent, callContext: ServerCallContext)
    // ...
}

@OptIn(InternalA2AApi::class)
public class InMemoryTaskStorage : TaskStorage {
    private val tasks = mutableMapOf<String, Task>()
    private val rwLock = RWLock()

    override suspend fun get(request: GetTaskRequest, callContext: ServerCallContext): Task? = rwLock.withReadLock {
        // ...
    }
}
```

### Turn Management Pattern
- An agent publishes events only through the `TurnEventProcessor` passed to `AgentExecutor.execute` or `cancel`, and
  only from within that call; the processor's KDoc lists its rules
- The server's turn layer (`TurnManager`, `TaskEventStream`) owns the turn lifecycle: one turn at a time per task,
  and the teardown on completion, cancellation, or shutdown
- Use structured concurrency: launch an agent's child coroutines inside the `execute` call, never in an outside scope

### Agent Executor Implementation
```kotlin
public class MyAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        // Process request and send events through eventProcessor
        eventProcessor.sendTaskEvent(/* task event */)
    }
}
```

## Some Common Commands

```bash
# Build specific modules (a2a is a meta-module, build individual modules)
../gradlew :a2a:a2a-core:assemble
../gradlew :a2a:a2a-client:assemble
../gradlew :a2a:a2a-server:assemble

# Run JVM tests for specific modules
../gradlew :a2a:a2a-core:jvmTest
../gradlew :a2a:a2a-client:jvmTest
../gradlew :a2a:a2a-server:jvmTest
../gradlew :a2a:a2a-transport:a2a-transport-core-jsonrpc:jvmTest

# Run JS tests for specific modules
../gradlew :a2a:a2a-core:jsTest
../gradlew :a2a:a2a-client:jsTest
../gradlew :a2a:a2a-server:jsTest

# Build all non-transport a2a modules at once
../gradlew :a2a:a2a-core:assemble :a2a:a2a-client:assemble :a2a:a2a-server:assemble

# Run all JVM tests across a2a modules
../gradlew :a2a:a2a-core:jvmTest :a2a:a2a-client:jvmTest :a2a:a2a-server:jvmTest
```
