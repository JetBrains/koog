# TR-JSONRPC: JSON-RPC core transport (`a2a-transport-core-jsonrpc`)

Commit: d487f7b98. Files (relative to `a2a/a2a-transport/a2a-transport-core-jsonrpc/`):
`src/commonMain/kotlin/ai/koog/a2a/transport/jsonrpc/JSONRPCServerTransport.kt`, `JSONRPCClientTransport.kt`,
`model/Messages.kt`, `model/RequestId.kt`, `serialization/Serialization.kt`, `serialization/SnakeCaseKeyNormalizer.kt`,
`build.gradle.kts`, `Module.md`, and the tests under `src/commonTest/`. For context I also read
`a2a-core/.../transport/{A2AMethod,ServerTransport}.kt`, `a2a-core/.../exceptions/Exceptions.kt`,
`a2a-core/.../validation/VersionValidation.kt`, and the two HTTP transports (`Routes.kt`, `HttpJSONRPCClientTransport.kt`).

Upstream checked: spec `a2a-protocol` at `v1.0.1` (checkout at `v1.0.1-93-g9fff3e0`), Python SDK `a2a-python` at
`v1.3.0-19-g28f8a62`, TCK at `104a7b4` (research checkout) and at the pinned `d4d6fae` (`test-tck/setup_tck.sh:9`).

Repro: `TR-JSONRPC-repro-envelope-and-streaming.kt.txt` (next to this report). To run it, place it as
`src/commonTest/kotlin/ai/koog/a2a/transport/jsonrpc/TrJsonRpcReproTest.kt` in the module and run
`./gradlew :a2a:a2a-transport:a2a-transport-core-jsonrpc:jvmTest --tests ai.koog.a2a.transport.jsonrpc.TrJsonRpcReproTest`.
Result: 10/10 pass, so every behavior it asserts is confirmed. Tests R1 to R10 are cited below.

## Summary

The module is small and mostly sound. The server side is one open class. `handleRequest` (final) parses the body in two
steps, so errors can carry the request id, then sets the tenant, runs `customizeCallContext`, checks the version and
dispatches. The open `onRequest`/`onRequestStreaming` dispatchers call `RequestHandler` through reified helpers. For
streaming, the class waits for the first element before choosing a plain response or SSE (decision 3). The client side
is the mirror: an abstract class with two abstract I/O hooks. Error mapping (code, message, `data` with a leading
`ErrorInfo`) matches spec §9.5, and the snake_case normaliser is narrowly scoped and backed by a descriptor-walking
coverage test.

The main problems are in the streaming glue around `respondStreaming`:
- (01) A failure while streaming (for example the client going away) falls into the generic catch, which then calls
  `respond` a second time on a response that is already committed.
- (02) A collector that stops after the first event makes `handleRequest` hang and leaks the handler's stream. This
  contradicts both the KDoc and the inline comment.

Smaller issues:
- JSON-RPC envelope validation returns the wrong code in several edge cases (03).
- An empty `tenant` is not treated as absent (04).
- The method dispatch uses strings again, though the enum is already resolved (05).
- Some protected or public API serves no one (06, 07).
- Several comments are stale (they cite "the A2A TCK" for checks the 1.0 TCK no longer has).

## Findings

### TR-JSONRPC-01 [Medium] [correctness] A failure inside `respondStreaming`/`respond` triggers a second `respond`
- Where: `a2a-transport/a2a-transport-core-jsonrpc/src/commonMain/kotlin/ai/koog/a2a/transport/jsonrpc/JSONRPCServerTransport.kt:121-136`
  (and the `catch (e: Throwable) { events.cancel(); throw e }` at `:186-189`).
- Problem: `respondStreamingOrError(...)` and `respond(onRequest(...))` sit inside the same `try` as
  `customizeCallContext` and `checkVersion`, and that `try` catches every non-cancellation `Exception` with
  `respond(toJSONRPCErrorResponse(e, id))`. So when the transport's own response callback fails, the transport tries to
  answer again. If SSE has already started, this is a second response on a committed HTTP response. The non-A2A
  exception is also logged as a warning with a stack trace ("Non-A2A exception was detected when responding…",
  `:358`) and turned into an internal error.
- Failure scenario: a `SendStreamingMessage` stream is running and the client disconnects. Ktor's `send(ServerSentEvent)`
  inside `SSEServerContent` throws an I/O exception (not a `CancellationException`), and that exception leaves
  `respondStreaming`. `handleRequest` then calls `respond`, so `Routes.kt:127`
  (`call.respondText(...)`) runs after the SSE response. Ktor rejects it (most likely `ResponseAlreadySentException`),
  which escapes the route and Ktor logs it as an unhandled error. Each disconnect produces two misleading error logs.
  The same happens in the non-streaming path when `respond` fails at the I/O level. R1 confirms the core behavior:
  `respond` receives a -32603 after one event was streamed and `respondStreaming` threw.
- Direction: restrict the `try` to producing the response, not delivering it. For example, compute
  `callCtx`/`checkVersion` in the `try`, and call `respond`/`respondStreaming` outside it. Inside
  `respondStreamingOrError`, only the pre-first-event phase should map to a plain error response. Delivery failures
  should propagate (or be logged at debug level) without a second `respond`.
- Confidence: Confirmed for the transport (R1, code path read end to end). Plausible for the Ktor consequence: it needs
  a Ktor test where the client drops mid-stream and checks the exception type thrown by `send` and by the second
  `respondText`.

### TR-JSONRPC-02 [Medium] [concurrency] Stopping the stream collection after the first event hangs `handleRequest` and leaks the handler stream
- Where: `JSONRPCServerTransport.kt:166-185`, in particular the comment at `:177-178`.
- Problem: the streamed flow is `flow { emit(firstResponse); emitAll(events) }`. `emitAll(channel)` cancels the channel
  only once it has started. If the collector stops at the first `emit` (`first()`, `take(1)`, or any operator that
  aborts after one element and returns normally), `emitAll` is never reached. The `produceIn` producer is then neither
  consumed nor cancelled. It stays suspended in the handler's flow (or at the rendezvous `send`), and the enclosing
  `coroutineScope` never completes. The KDoc of `handleRequest` (`:85-87`, "returns only once the stream is consumed or
  its collection is cancelled") and the comment at `:177-178` ("emitAll cancels it if the collection stops early") both
  promise the opposite.
- Failure scenario: a custom integration (`handleRequest` is the public entry point for non-Ktor hosts) whose
  `respondStreaming` stops after the first event, for example to answer only the initial Task. The request coroutine
  hangs forever, and the A2AServer subscription and the turn's stream reader stay alive until server shutdown. R8
  confirms it: `take(1)` causes `handleRequest` to time out with the handler flow still active, while `take(2)`
  returns and cancels the handler flow. A `respondStreaming` that drops the flow altogether also hangs (R7). The KDoc
  forbids that case, but the transport could still clean up.
- Direction: cancel the channel whatever happens to the collection, for example
  `flow { try { emit(firstResponse); emitAll(events) } finally { events.cancel() } }`, and also call `events.cancel()`
  after `respondStreaming` returns once collection is known to have finished. If the "collected after
  `respondStreaming` returns" case (Ktor test engine) must be kept, document the dropped-flow hang explicitly rather
  than promising that the call returns.
- Confidence: Confirmed (R8, R7).

### TR-JSONRPC-03 [Low] [spec] JSON-RPC 2.0 envelope errors use the wrong code in several edge cases
- Where: `JSONRPCServerTransport.kt:417-479`.
- Problem (all confirmed by R2–R6):
  - Valid JSON that is not an object, i.e. a batch `[...]`, `[]`, or a scalar, gets -32700 Parse error. JSON-RPC 2.0
    defines -32700 for invalid JSON only; these are -32600 Invalid Request. Python answers batches with -32600
    "Batch requests are not supported" (`a2a-python: src/a2a/server/routes/jsonrpc_dispatcher.py:246-253`).
  - A non-primitive `jsonrpc` (`{}`) fails in `.jsonPrimitive` (`:467`) with an `IllegalArgumentException`. That
    exception is mapped to -32603 Internal error and logged as a warning, where it should be -32600.
  - A numeric `"jsonrpc": 2.0` is accepted, because the check uses `content`, not `isString`. Python requires exactly
    the string `"2.0"` (`jsonrpc_dispatcher.py:255-260`).
  - The method is resolved before `jsonrpc` and `id` are validated. So a request with an invalid version or a missing
    id but an unknown method gets -32601 instead of -32600.
  - `"id": null` is rejected with -32600. JSON-RPC 2.0 allows a null id ("SHOULD NOT"), and Python accepts it
    (`jsonrpc_dispatcher.py:235-242`).
  - `"params": null` is -32602, while omitted params are accepted (`toRequest`, `:312`).
  - A request without `id` (a JSON-RPC notification) is answered with -32600. JSON-RPC says notifications are not
    answered. Python processes them and replies, so this is only noted.
- Failure scenario: interop and diagnostics only. None of this is covered by the 1.0 TCK: the pinned TCK has no
  envelope tests (git grep in `d4d6fae`).
- Direction: check that the body is an object (else -32600), use `isString` for `jsonrpc`, and validate `jsonrpc`/`id`
  before resolving the method. Optionally treat `params: null` like omitted params. Leave the null-id and notification
  behavior as it is, but document it.
- Confidence: Confirmed (R2–R6).

### TR-JSONRPC-04 [Low] [spec] An empty `tenant` string becomes tenant `""` instead of "no tenant"
- Where: `JSONRPCServerTransport.kt:122,143-144`.
- Problem: `tenant` is a plain proto3 `string` with no presence (`specification/a2a.proto@v1.0.1:470-472, 649-651, …`),
  so in ProtoJSON `"tenant": ""` and an omitted field mean the same thing. The transport sets `ctx.tenant = ""` for
  the first and keeps `ctx.tenant` (usually `null`) for the second (R9). Python normalizes both to `''`
  (`jsonrpc_dispatcher.py:322`).
- Failure scenario: a client that always sends `tenant: ""` (protobuf-based clients serializing defaults) and one that
  omits it end up in different tenant scopes in a storage that keys by `ctx.tenant`. Tasks created by one are then
  "not found" for the other.
- Direction: `takeIf { it.isString && it.content.isNotEmpty() }`. Alternatively, define in `ServerCallContext.tenant`
  that blank means "none".
- Confidence: Confirmed for the transport (R9). The storage impact is Plausible (see IP-03).

### TR-JSONRPC-05 [Low] [simplification] Dispatch matches strings again after the method enum is resolved
- Where: `JSONRPCServerTransport.kt:127, 197-267, 441-449`.
- Problem: `parseJSONRPCRequest` already resolves an `A2AMethod`, and `handleRequest` branches on `a2aMethod.streaming`.
  Then `onRequest`/`onRequestStreaming` match `request.method` against `A2AMethod.X.value` strings and need `else`
  branches ("Non-streaming method not found", "Streaming method not found") that are unreachable through
  `handleRequest`. A new `A2AMethod` entry compiles fine and then fails at runtime with -32601.
- Direction: pass the resolved `A2AMethod` to the dispatchers and use an exhaustive `when` over the enum (non-streaming
  entries in one, streaming entries in the other, with `error()` for the impossible cross case). The compiler then
  flags missing methods.
- Confidence: Confirmed (read).

### TR-JSONRPC-06 [Low] [api] Protected extension surface: dead parse helpers, and streaming and non-streaming hooks handle errors differently
- Where: `JSONRPCServerTransport.kt:399-479` (`ParsedJsonRequest`, `ParsedJSONRPCRequest`, `parseJsonRequest`,
  `parseJSONRPCRequest`) and `:245-295`.
- Problem:
  - The parse helpers and their result classes are `protected` but final, and only the final `handleRequest` uses
    them. Subclasses can neither override parsing nor use these members for anything, yet they become binary API of a
    published `open` class.
  - The extension points are inconsistent. `onRequest` converts every exception, including invalid params, into an
    error response. `onRequestStreaming` decodes params and calls the handler eagerly, outside the flow, so an
    `A2AInvalidParamsException` (or a synchronous handler exception) is thrown from the function instead of becoming
    the flow's error element (R10). Its KDoc ("Handles exceptions, mapping all non A2AExceptions …") covers only
    exceptions raised during collection. Through `handleRequest` the result is the same, but an override that calls
    `super.onRequestStreaming` and adds operators gets different behavior than with `onRequest`.
  - The protected `inline` overloads share the names `onRequest`/`onRequestStreaming` with the open dispatchers, which
    makes overrides harder to read.
- Direction: make the parse helpers and classes `private`. Wrap the streaming helper in `flow { emitAll(...) }` so that
  decoding errors become flow errors. Consider renaming the inline helpers (`dispatch`, `dispatchStreaming`).
- Confidence: Confirmed (read, R10).

### TR-JSONRPC-07 [Low] [api] Unused or misleading public model and serializer API
- Where: `model/Messages.kt:17-20,33-38`, `serialization/Serialization.kt:35-65,118-142`, `model/RequestId.kt:14-21`.
- Problem:
  - `JSONRPCMessage`, `JSONRPCNotification` and `JSONRPCMessageSerializer` are public but used only by tests. The
    server parses by hand and the client decodes `JSONRPCResponse`.
  - `RequestId.StringId`/`NumberId` are annotated `@Serializable`, which generates object serializers
    (`{"value": …}`) that are never used and would produce the wrong wire shape if someone used them.
  - `RequestIdSerializer.descriptor` is an empty CLASS descriptor for what is a primitive on the wire.
  - `RequestIdSerializer.deserialize` throws `IllegalStateException` (`error(...)`, `:122`) where the other
    serializers throw `SerializationException`.
  - All these public serializer objects and the global `JSONRPCJson` have no KDoc (file-level
    `@Suppress("MissingKDocForPublicAPI")`).
- Direction: drop the notification and message types or make them `internal`. Remove `@Serializable` from the
  `RequestId` variants. Mark the serializer objects `@InternalA2AApi` or `internal` where possible, and add one-line
  KDoc to `JSONRPCJson` explaining its settings (`explicitNulls = false`, `encodeDefaults = false`,
  `ignoreUnknownKeys = true`), since other modules depend on them.
- Confidence: Confirmed (grep over the repo: no production users).

### TR-JSONRPC-08 [Low] [correctness] The internal-error message echoes arbitrary exception messages to clients
- Where: `JSONRPCServerTransport.kt:357-360`. Also `:421, 429, 462, 317`, which embed kotlinx messages that quote
  request JSON.
- Problem: any non-A2A exception from a handler, storage or `customizeCallContext` is sent as
  `"Internal error: ${e.message}"`. Such messages can contain SQL, paths, tokens or other internal details. The spec
  asks servers not to leak information (§13.x, "without leaking sensitive information", `specification.md@v1.0.1:513`).
  Python does the same (`InternalError(message=str(e))`, `jsonrpc_dispatcher.py:186,359`), so this is parity, not a
  regression.
- Direction: send a fixed "Internal error" message and log the cause on the server. If needed, add an opt-in or an
  override hook (which `toJSONRPCErrorResponse` already allows).
- Confidence: Confirmed (read).

### TR-JSONRPC-09 [Nit] [correctness] A handler stream with no events is answered with an empty SSE stream
- Where: `JSONRPCServerTransport.kt:175`.
- Problem: if the handler's flow completes without emitting, the client gets an empty `text/event-stream`. For
  `SendStreamingMessage`/`SubscribeToTask` that is a handler contract violation (§3.1.2/§3.1.6: the first event is a
  Task or Message), and the client cannot tell it from a stream that ended normally.
- Direction: answer with a plain -32603 (or `A2AInvalidAgentResponseException`), which is cheap now that the first
  element is awaited anyway.
- Confidence: Confirmed (read).

## Interaction points

### TR-JSONRPC-IP-01 With: SRV-HTTP / `Routes.kt` (`a2aJsonRpcTransportRoute`)
- Assumption: `respondStreaming` either collects the whole flow inside the call (Ktor's `SSEServerContent.writeTo`) or
  throws. Never returning while having stopped after one event, or dropping the flow, would hang (TR-JSONRPC-02).
- To check: how a client disconnect reaches `respondStreaming` on Netty/CIO, either as an I/O exception or as
  cancellation of the call coroutine. With an I/O exception, TR-JSONRPC-01 fires: a second `call.respondText` after the
  SSE response, plus error logs. Also check what the heartbeat's failed write does to the collecting coroutine.
- Where: `a2a-transport-server-jsonrpc-http/.../Routes.kt:124-146` ↔ `JSONRPCServerTransport.kt:121-136,161-190`.

### TR-JSONRPC-IP-02 With: SRV-API / `A2AServer` (`RequestHandler`)
- Assumption: streaming handlers return cold flows that raise pre-stream errors inside the flow (decision 3), and they
  react to cancellation. Cancelling the `produceIn` producer is the only way the transport ends a stream when the
  client goes away. Synchronous throws from `onSendMessageStreaming`/`onSubscribeToTask` are also handled (as a plain
  error), but only through `handleRequest`.
- To check: that `A2AServer` streaming flows emit a Task or Message first (TR-JSONRPC-09), that cancelling a collection
  releases the turn/subscriber registration, and that none of them does admission work at flow-construction time that
  would leak if the flow is never collected.
- Where: `JSONRPCServerTransport.kt:245-295` ↔ `a2a-server/.../A2AServer.kt` streaming handlers.

### TR-JSONRPC-IP-03 With: SRV-STORAGE (task/push storages), `ServerCallContext.tenant`
- Assumption: storages scope by `ctx.tenant`. The transport can produce both `null` and `""` for what ProtoJSON treats
  as the same "no tenant" (TR-JSONRPC-04).
- To check: whether `InMemoryTaskStorage`/push storages (or the documented contract for custom storages) compare
  tenants strictly. If they do, `""` and `null` callers do not see each other's tasks.
- Where: `JSONRPCServerTransport.kt:143-144` ↔ `a2a-server/.../A2AServer.kt:605,619,689,799,914`, `TaskStorage.kt:45,85`.

### TR-JSONRPC-IP-04 With: CLI-HTTP / `HttpJSONRPCClientTransport`
- Assumption: `JSONRPCClientTransport.toResponse` neither checks that the response `id` equals the request id nor
  checks `jsonrpc`. It relies on HTTP's one-response-per-request pairing. It also relies on the HTTP layer turning a
  pre-stream plain JSON error into a single `JSONRPCErrorResponse` element.
- To check: that `HttpJSONRPCClientTransport` with `expectSuccess = true` still yields a typed `A2AException` when a
  server answers a JSON-RPC error with a non-2xx status (some servers do). Otherwise the client gets a Ktor
  `ClientRequestException` instead.
- Where: `JSONRPCClientTransport.kt:98-110` ↔ `HttpJSONRPCClientTransport.kt:53,70,89-94`.

## Comments and KDoc

- `JSONRPCServerTransport.kt:424, 456`: "According to A2A TCK, …" is stale. The pinned 1.0 TCK (`d4d6fae`) has no test
  for early id parsing or empty parameter names. Explain the JSON-RPC reason instead (the id is echoed in errors), or
  drop the empty-key check if it serves only the old TCK.
- `JSONRPCServerTransport.kt:415, 439`: "Exceptions that A2A TCK excepts": typo ("expects"), and it is the wrong
  rationale (see above).
- `JSONRPCServerTransport.kt:177-178`: "emitAll cancels it if the collection stops early" is false when collection
  stops at the first element (TR-JSONRPC-02).
- `JSONRPCServerTransport.kt:85-87`: "returns only once the stream is consumed or its collection is cancelled" is not
  true for an early stop at the first event (TR-JSONRPC-02).
- `JSONRPCServerTransport.kt:51-55`: "Follows A2A specification in error handling." is vague, and the class KDoc
  repeats what `handleRequest`'s KDoc says. One sentence on the pipeline order would serve better.
- `JSONRPCServerTransport.kt:76-79`: "Parses the incoming JSON and resolves the A2A method, according to A2A spec, sets
  …" is a run-on sentence, and "according to A2A spec" attaches to nothing.
- `JSONRPCServerTransport.kt:240-244`: `onRequestStreaming` KDoc claims it maps all exceptions, but decoding errors are
  thrown eagerly (TR-JSONRPC-06).
- `JSONRPCServerTransport.kt:297-301`: `toRequest` says missing params are treated as an empty object. Explicit
  `"params": null` never reaches it (rejected at `:450-464`). Worth one clause.
- `JSONRPCClientTransport.kt:227`: the `Unit?` response type for Delete needs a short comment explaining why
  (`"result": null` from Python and `{}` from Koog both have to decode).
- `Module.md`: one generic sentence. It could name the two base classes and the normaliser.

## Tests (brief)

- Good: a descriptor-walking normaliser coverage test, the pre- and post-first-event streaming error tests, and the
  tenant and customizer ordering tests.
- Gaps:
  - JSON-RPC envelope errors: invalid or missing `id`, wrong or non-string `jsonrpc`, non-object `params`, a
    non-object body, empty param names. Only invalid JSON and unknown methods are tested.
  - Failure of `respondStreaming` (TR-JSONRPC-01), and early stop or cancellation of the stream (TR-JSONRPC-02).
  - On the client: an error response inside a stream surfacing as a typed `A2AException`.
- `JsonRpcSerializationTest.testJSONRPCNotification*` test types that production never uses (TR-JSONRPC-07).

## Open questions

- Should Koog follow JSON-RPC strictly for notifications (no reply) and null ids, or keep the current reject-with-
  -32600 policy? Neither the spec nor the TCK covers it, and Python is lenient.
- Is the "collected after `respondStreaming` returns" mode (`:177`, Ktor test engine) a real requirement? If not,
  `respondStreamingOrError` can cancel the channel once `respondStreaming` returns, which fixes TR-JSONRPC-02 outright.
- Should a blank tenant be normalized to `null` in the transport, or should `ServerCallContext.tenant` document `""`
  and `null` as equivalent for storages (TR-JSONRPC-04)?
