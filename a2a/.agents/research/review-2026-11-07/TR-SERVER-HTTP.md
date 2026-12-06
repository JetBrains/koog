# TR-SERVER-HTTP: JSON-RPC HTTP server transport (Ktor routes, standalone server)

Commit: d487f7b98. Files: `a2a-transport/a2a-transport-server-jsonrpc-http/src/commonMain/kotlin/ai/koog/a2a/transport/server/jsonrpc/http/Routes.kt`,
`.../HttpJSONRPCServerTransport.kt`, the module's jvmTest (`HttpJSONRPCServerTransportTest.kt`, `AgentCardRouteTest.kt`), and
briefly `a2a-server/src/jvmTest/.../jsonrpc/A2AServerJsonRpcTransportIntegrationTest.kt` (the heartbeat/disconnect tests that
exercise this module). Ktor 3.3.3 sources were read for SSE, CORS, and the engine response pipeline.

Repro: `TR-SERVER-HTTP-repro-http-transport.kt.txt` (three tests, put temporarily into this module's jvmTest). Command:
`./gradlew :a2a:a2a-transport:a2a-transport-server-jsonrpc-http:jvmTest --tests "ai.koog.a2a.transport.server.jsonrpc.http.TrServerHttpReproTest" -i`
(with the brief's JAVA_HOME flags). Output is quoted in the findings.

## Summary

The module is small and mostly sound. `a2aJsonRpcTransportRoute` is a thin Ktor adapter. It builds a `ServerCallContext` from
the headers (case-insensitive view), reads the body with `receiveText` (UTF-8 by default in Ktor 3.3.3, and unaffected by
`ContentNegotiation`), and hands two lambdas to `JSONRPCServerTransport.handleRequest`. The `respond` lambda writes plain JSON
and skips content negotiation. The `respondStreaming` lambda copies what Ktor's own `sse {}` handler does. That copy is
justified, because Ktor's `sse` routes can't pick between a JSON and an SSE reply inside one POST handler. The optional
heartbeat uses Ktor's `heartbeat {}`. Its job is a child of the call job, so a failed heartbeat write cancels the call and the
handler flow. `a2aAgentCardRoute` is correct and well tested: weak ETag, `max-age`, `Last-Modified`, RFC 9110 precedence of
`If-None-Match` over `If-Modified-Since`. It meets the spec's SHOULD/MAY (§8.6, `docs/specification.md:2219-2221` @ v1.0.1).

The weak part is the standalone `HttpJSONRPCServerTransport`:
- after `start(wait = true)`, `stop()` can never stop the server (it hangs);
- its fixed CORS setup turns away browser preflights for `A2A-Version`, a header the Koog client always sends (so the Koog JS
  browser client can't reach it cross-origin);
- it is a subclass of the protocol transport, which makes it unusable with a customized `JSONRPCServerTransport`.

Interaction issue with core-jsonrpc: when a client disconnects and no heartbeat is set, the next failed SSE write goes through
`handleRequest`'s request-error path. You get a WARN with a stack trace and a second JSON response attempted on a response
that is already committed.

## Findings

### TR-SERVER-HTTP-01 [Medium] [correctness] `stop()` cannot stop a server started with `wait = true`
- Where: `a2a-transport/a2a-transport-server-jsonrpc-http/src/commonMain/kotlin/ai/koog/a2a/transport/server/jsonrpc/http/HttpJSONRPCServerTransport.kt:93-111`, `:122-127`
- Problem: `start` runs `embeddedServer(...).startSuspend(wait = wait)` inside `serverMutex.withLock`, and only assigns `server`
  after `startSuspend` returns. With `wait = true`, `startSuspend` blocks until the engine stops. The whole time, the mutex is
  held and `server` is `null`.
- Failure scenario: one coroutine calls `transport.start(CIO, port, "/a2a", wait = true)`, which is what the `A2AServer` KDoc
  example and the TCK SUT do. Another coroutine later calls `transport.stop()`. That call waits on the mutex forever. If it
  ever got the lock, it would still fail `check(server != null)`. The server stays up until the JVM exits. Repro B output:
  `stop() completed within 3s: false`, `server still listening after stop attempt: true`. The `wait` KDoc ("block until it is
  stopped") implies `stop()` works here.
- Direction: create the `EmbeddedServer`, assign `server`, and release the lock before waiting. For example: under the lock,
  build the server, assign it, and call `startSuspend(wait = false)`. Then, outside the lock and only if `wait`, suspend until
  the server stops (subscribe to `ApplicationStopped`, or a `CompletableDeferred` that `stop()` completes). Have `stop()` reset
  `server` and complete the waiter. Alternatively drop `wait` and document `awaitCancellation()`.
- Confidence: Confirmed (repro B).

### TR-SERVER-HTTP-02 [Medium] [correctness] Standalone server's CORS rejects preflights carrying `A2A-Version` (and `Authorization`)
- Where: `HttpJSONRPCServerTransport.kt:100-103`
- Problem: the CORS setup is `anyHost(); allowNonSimpleContentTypes = true`, and it is fixed. Ktor's CORS returns 403 to a
  preflight whose `Access-Control-Request-Headers` lists any header that is not CORS-safelisted and not configured (Ktor
  `CORS.kt` `respondPreflight` → `corsCheckRequestHeaders`). `A2AClient` always adds `A2A-Version`
  (`a2a-client/src/commonMain/kotlin/ai/koog/a2a/client/A2AClient.kt:230-233`). Browsers always preflight a request with a
  non-safelisted header.
- Failure scenario: the Koog JS browser client (or any browser client) calls a standalone server on another origin. The
  preflight for `content-type, a2a-version` gets 403 and the browser blocks every JSON-RPC call. The same happens for
  `Authorization` and `A2A-Extensions`. Repro C output: `[content-type] -> 200 OK`, `[content-type, a2a-version] -> 403
  Forbidden`, `[content-type, authorization] -> 403 Forbidden`. The only thing CORS is installed for is cross-origin browser
  access, and that is exactly what fails. Users can't change the setup either.
- Direction: allow at least `A2AHeaders.A2A_VERSION`, `A2AHeaders.A2A_EXTENSIONS` and `HttpHeaders.Authorization`
  (`allowHeader(...)`). Better, let the caller pass a CORS config or an `Application.() -> Unit` hook (see 05), with "no CORS"
  as an option. Add a preflight test.
- Confidence: Confirmed (repro C, Ktor 3.3.3 CORS source).

### TR-SERVER-HTTP-03 [Low] [correctness] Client disconnect without heartbeat goes through the request-error path: WARN plus a second response on a committed SSE stream
- Where: `Routes.kt:129-146` together with `a2a-transport/a2a-transport-core-jsonrpc/src/commonMain/kotlin/ai/koog/a2a/transport/jsonrpc/JSONRPCServerTransport.kt:121-136` and `:357-359`
- Problem: when the client is gone, the next `send` in `SSEServerContent` fails with `ChannelWriteException` (an
  `IOException`). It propagates out of `call.respond` and `respondStreamingOrError`. `handleRequest`'s `catch (e: Exception)`
  then treats it as a request failure. `toJSONRPCErrorResponse` logs `warn(e) "Non-A2A exception was detected…"` with a stack
  trace, and `respond` sends a `-32603 "Internal error: Cannot write to channel"` `TextContent` on a response whose SSE headers
  and body are already committed. A failed unary `respondText` (client gone) takes the same path. The upstream handler flow
  is cancelled correctly ("Channel was consumed, consumer had failed"), so no work leaks.
- Failure scenario: a streaming client closes during an active stream on a server with the default `heartbeatPeriod = null`.
  Repro A output: the error path receives `io.ktor.util.cio.ChannelWriteException: Cannot write to channel`, and the send
  pipeline sees `[SSEServerContent, FAILED: ChannelWriteException…, TextContent[application/json] "{"id":"s","error":{"code":-326…]`.
  On CIO the second send failed silently. On other engines, `commitHeaders` throws `ResponseAlreadySentException`, which Ktor
  logs at ERROR because it isn't an `IOException`. That last part is Plausible, not reproduced. Every ordinary client
  disconnect then looks like a server bug in the logs. With a heartbeat the failure arrives as a cancellation and this does
  not happen.
- Direction: don't run failures of `respond`/`respondStreaming` through the request-error handler. In core: call them outside
  the `try` that maps handler errors, or rethrow their exceptions unchanged. Or, in the route: catch the `IOException` from
  `call.respond` in `respondStreaming` and rethrow it as a `CancellationException`. Add a disconnect-without-heartbeat test.
- Confidence: Confirmed on CIO (repro A).

### TR-SERVER-HTTP-04 [Low] [correctness] A cancelled or failed `start()` can leave a running server that `stop()` doesn't know about
- Where: `HttpJSONRPCServerTransport.kt:96-111`
- Problem: `server` is assigned from the result of `startSuspend`. That is `withContext(Dispatchers.IOBridge) { start(wait) }`
  (Ktor `EmbeddedServerJvm.kt:339-341`), and its blocking body can't be cancelled. If the calling coroutine is cancelled while
  the engine binds, `withContext` throws `CancellationException` after the engine has started (prompt cancellation). `server`
  stays `null` and the engine keeps listening.
- Failure scenario: `withTimeout(…) { transport.start(...) }` times out during a slow start. The port stays bound. `stop()`
  throws "not configured or running", and a new `start()` on the same port fails to bind.
- Direction: assign `server` before starting it (same restructuring as 01). On any failure of `startSuspend`, call
  `stopSuspend` and reset `server` in a `catch`/`finally`.
- Confidence: Plausible (follows from the `withContext` prompt-cancellation guarantee; not reproduced).

### TR-SERVER-HTTP-05 [Low] [architecture] The standalone server is a final subclass of the protocol transport, with no way to configure the application
- Where: `HttpJSONRPCServerTransport.kt:46-50`, `:82-93`
- Problem: `HttpJSONRPCServerTransport` adds nothing to the protocol transport. It only owns an `EmbeddedServer`. Because it
  inherits from `JSONRPCServerTransport` and is final, a user who subclasses the open `JSONRPCServerTransport` (protected
  hooks such as `checkVersion`, `toErrorData`, `onRequest`) can't use `start()`. `start()` also has no host parameter (binds
  0.0.0.0, combined with CORS `*`). It has no hook to install application plugins either, and without `Authentication` the
  documented `customizeCallContext` use case (reading a principal, `Routes.kt:78-88`) can't work in standalone mode. Its ten
  parameters mix server, card, and stream settings.
- Failure scenario: a user customizes `JSONRPCServerTransport` and wants the quick standalone server. They have to copy
  `start()`. A user who wants auth on the standalone server can't add it.
- Direction: composition. Either `HttpJSONRPCServerTransport(transport: JSONRPCServerTransport)` or a top-level
  `startA2AJsonRpcServer(transport, …)`, plus `host` and `configure: Application.() -> Unit` (which also covers CORS, see 02).
  This is an API change, so it needs the user's call.
- Confidence: Confirmed (code read).

### TR-SERVER-HTTP-06 [Nit] [api] `serverMutex` is a `var`
- Where: `HttpJSONRPCServerTransport.kt:56`
- Problem: it is never reassigned. Make it `val`.
- Confidence: Confirmed.

## Interaction points

### TR-SERVER-HTTP-IP-01 With: core-jsonrpc / `JSONRPCServerTransport.handleRequest`
- Assumption: exceptions from the `respond`/`respondStreaming` lambdas are transport failures and should not become JSON-RPC
  errors.
- To check: today they are caught by the same `catch (e: Exception)` as handler errors (`JSONRPCServerTransport.kt:121-136`).
  This is the cause of finding 03. Any fix probably belongs here, not in the route.
- Where: `JSONRPCServerTransport.kt:128-135`; `Routes.kt:124-146`.

### TR-SERVER-HTTP-IP-02 With: core-jsonrpc / `respondStreamingOrError`
- Assumption: core allows the stream to be collected after `respondStreaming` returns (`JSONRPCServerTransport.kt:177-178`).
  The route collects inside `call.respond`, and on real engines that runs `writeTo` inline (Ktor
  `BaseApplicationResponse.respondWriteChannelContent`). So `handleRequest` returns only after the stream ends, and
  cancellation of the call reaches the producer.
- To check: nothing in this module depends on the test-engine path. Just make sure that core comment stays accurate if
  `respondStreamingOrError` changes.

### TR-SERVER-HTTP-IP-03 With: SRV-STREAM / `A2AServer.onSendMessageStreaming`, `onSubscribeToTask`, `TurnManager`
- Assumption: when the transport cancels the handler flow (heartbeat write failure, or a failed event write as in 03), the
  server unregisters the stream and does not cancel the agent's turn. The Python SDK detaches the consumer and keeps the task
  running.
- To check: the release of the stream registration for SubscribeToTask is covered by
  `A2AServerJsonRpcTransportIntegrationTest.kt:302-312`. It is not clear that a cancelled `SendMessageStreaming` flow leaves
  the turn running and the task consistent.

### TR-SERVER-HTTP-IP-04 With: SRV (shutdown) / `A2AServer.shutdown`
- Assumption: callers run `A2AServer.shutdown(gracePeriod)` before `HttpJSONRPCServerTransport.stop()`.
- To check: `stop()` only stops Ktor (`gracePeriodMillis = 1000`, `timeoutMillis = 2000`). Open idle SSE streams are cut at the
  engine timeout with no final event, and new requests may still be admitted during the grace period. Neither class documents
  this order. Decide whether `stop()` should call into the handler, or only document the order.
- Where: `HttpJSONRPCServerTransport.kt:114-127`.

### TR-SERVER-HTTP-IP-05 With: CORE serialization / `JSONRPCJson`
- Assumption: `JSONRPCJson.encodeToString(AgentCard.serializer(), card)` produces the ProtoJSON agent card. The REST binding
  would serve the same card, since agent card serving is binding-independent.
- To check: whether `JSONRPCJson` is the right serializer for a binding-independent route. It lives in the JSON-RPC module.
- Where: `Routes.kt:177`.

### TR-SERVER-HTTP-IP-06 With: SRV / `A2AServer` KDoc
- `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/A2AServer.kt:310-318` is stale. It calls
  `transport.transportRoutes(this, "/a2a")`, which doesn't exist anymore; it should be `a2aJsonRpcTransportRoute("/a2a",
  transport)`. It also serves the card with `call.respond(agentCard)` through `ContentNegotiation { json(Json) }`. That uses
  default `Json`, not `JSONRPCJson`, and drops the caching headers; it should be `a2aAgentCardRoute`.

## Comments and KDoc

- `HttpJSONRPCServerTransport.kt:59`: "Starts Ktor embedded server with Netty engine". The engine is the `engineFactory`
  parameter.
- `HttpJSONRPCServerTransport.kt:67`: "If true, the server will block until it is stopped". With `wait = true` it can't be
  stopped through `stop()` (finding 01). The call suspends, it doesn't block.
- `Routes.kt:95-96`: "with Ktor 3.3.3 on Netty a client that closes with unread data (TCP reset) may not be detected". This is
  pinned to one version and will go stale when Ktor is upgraded. Shorten to "engine-dependent; a TCP reset may go
  undetected".
- `Routes.kt:99-103`: the `customizeCallContext` paragraph is hard to read ("its tenant set from the request; … so it may also
  set its own tenant"). Line 101 is far over the line-length limit.
- `Routes.kt:155`: "The card is serialized once, so the weak `ETag` always matches the body". Serializing once would justify a
  *strong* ETag. The reason it is weak (for example, the host app's `Compression` changing the encoding) isn't stated.
- `Routes.kt:111`, `:114`: "Check SSE plugin is installed" and "Handle incoming JSON-RPC requests…" restate the code.

## Tests (brief)

- Good: `AgentCardRouteTest` covers the conditional-request matrix. `HttpJSONRPCServerTransportTest` covers headers →
  `ServerCallContext`, `ContentNegotiation` coexistence, pre-stream errors as plain JSON, and the customizer in route and
  standalone mode. The heartbeat and disconnect behavior is covered in `a2a-server`'s transport integration test (Netty and
  CIO).
- Gaps:
  - no CORS preflight test (02);
  - no lifecycle tests: double `start` → `IllegalStateException`, `stop` without `start`, and `wait = true` (01);
  - no test that `start(agentCard = …)` serves the card at `agentCardPath`;
  - no disconnect-without-heartbeat test (03).
- No needless or duplicated tests worth flagging.

## Open questions

- Heartbeat default: Koog defaults `heartbeatPeriod` to `null` (plan 3.36). The Python reference server uses sse-starlette
  `EventSourceResponse(content)` with its default 15 s ping:
  - `a2a-python@28f8a62`: `src/a2a/server/routes/common.py:71`;
  - sse-starlette: `sse.py:248,264`.
  So by default, Python releases the idle streams of disconnected clients and keeps clients with read timeouts alive, and
  Koog does neither. Should the default be a non-null period, for example 15–30 s?
- Should the standalone server install CORS at all? If it does, which headers and origins, and should users be able to
  configure it (02, 05)?
