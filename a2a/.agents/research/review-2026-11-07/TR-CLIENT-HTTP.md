# TR-CLIENT-HTTP: JSON-RPC over HTTP client transport

Commit: d487f7b98. Files:
- `a2a-transport/a2a-transport-client-jsonrpc-http/src/commonMain/kotlin/ai/koog/a2a/transport/client/jsonrpc/http/HttpJSONRPCClientTransport.kt`
- `a2a-transport/a2a-transport-client-jsonrpc-http/src/jvmTest/kotlin/ai/koog/a2a/transport/client/jsonrpc/http/HttpJSONRPCClientTransportTest.kt`
- `a2a-transport/a2a-transport-client-jsonrpc-http/build.gradle.kts`
- Read for context: `a2a-transport/a2a-transport-core-jsonrpc/.../JSONRPCClientTransport.kt`, `a2a-core/.../transport/ClientTransport.kt`,
  `a2a-transport/a2a-transport-server-jsonrpc-http/.../Routes.kt`, `a2a-client/.../A2AClient.kt`, Ktor 3.3.3 sources
  (`ktor-client-core`, `ktor-client-content-negotiation`, `ktor-client-cio`).

Upstream checked: A2A spec `v1.0.1` (3303592); a2a-python `main` 28f8a62 (v1.3.0-19; the test server pins 1.3.0).

Repro: `TR-CLIENT-HTTP-repro-TrClientHttpReproTest.kt.txt`, output in `TR-CLIENT-HTTP-repro-output.txt`. Run with
`./gradlew :a2a:a2a-transport:a2a-transport-client-jsonrpc-http:jvmTest --tests ai.koog.a2a.transport.client.jsonrpc.http.TrClientHttpReproTest`
(the file was placed next to `HttpJSONRPCClientTransportTest.kt`).

## Summary

The transport is small (129 lines) and its split of responsibilities is right: `JSONRPCClientTransport` (core-jsonrpc)
owns the JSON-RPC envelope and error mapping. This class only moves `JSONRPCRequest`/`JSONRPCResponse` over HTTP: a
unary POST decoded through Ktor `ContentNegotiation`, and a streaming POST through Ktor's `sseSession`, with a fallback
for a plain JSON response before the stream starts (the Koog server's pre-stream error path, decision 3). Header
forwarding from `ClientCallContext` is correct, and Ktor joins multi-valued headers with commas as spec §9.2 recommends.
The happy-path tests, collector-exception tests and early-close tests are good.

The problems come from building on a caller-supplied `HttpClient` through `config {}` and on Ktor's `sseSession`
convenience API:
1. If the collector is cancelled before the response headers arrive, the HTTP call is not cancelled. The stream then
   stays open, unread, on both client and server (High, confirmed). The Koog server holds the headers until the first
   event, which makes the window wider.
2. The protocol behavior picks up whatever plugins the caller configured on the base client. SSE reconnection on a
   shared client makes every streaming call re-POST the request forever (108 POSTs in 2 s in the repro). Comment events
   turn server heartbeats into a crash. A `json()` converter replaces `JSONRPCJson` for unary calls (High, confirmed).
3. A stream cut off mid-way completes normally, so callers cannot tell a dropped connection from a finished stream
   (Medium, confirmed with CIO).
4. Who owns the client is not defined: `close()` never releases the default `HttpClient()` engine (Medium, confirmed).

## Findings

### TR-CLIENT-HTTP-01 [High] [correctness] Cancelling a stream before its response headers arrive leaks the HTTP call and the server stream
- Where: `a2a-transport/a2a-transport-client-jsonrpc-http/src/commonMain/kotlin/ai/koog/a2a/transport/client/jsonrpc/http/HttpJSONRPCClientTransport.kt:76-105`.
  Ktor 3.3.3 `sse/builders.kt:1188-1199` (`processSession`).
- Problem: Ktor's `sseSession` runs the request in `launch { statement.body { session -> sessionDeferred.complete(session) } }`
  on the **HttpClient's** scope and returns `sessionDeferred.await()`. If the flow collector is cancelled while waiting
  in `await()`, only the wait is cancelled. The launched request keeps running. When the server later answers, the
  session is created, put into a deferred nobody reads, and never cancelled. The `finally { session.cancel() }` at line
  103 is not reached, because `session` was never assigned. The connection stays open and unread until the
  `HttpClient` is closed. The server never sees a disconnect, so its subscription stays alive; with heartbeats on, the
  server keeps writing into a full TCP window.
- Failure scenario: `withTimeout(30.seconds) { client.sendMessageStreaming(req).collect { … } }`, or a UI cancelling a
  pending stream, while the agent has not emitted its first event yet. The Koog server sends no headers until the first
  stream element (plan decision 3), so this window covers the agent's whole "thinking" time. Each such cancellation
  leaks one connection, one coroutine and one server-side stream. Repro `testCancelBeforeHeadersLeaksStream`: the
  collector times out after 500 ms, then the server starts streaming. The server's stream is still running 3 s later
  (`stream ended after collector cancellation: false`).
- Direction: don't use `sseSession` for this. For example, run `httpClient.sse(request = {...}) { incoming.collect { send(it) } }`
  inside a `channelFlow`/`callbackFlow`, so the request is a child of the collector. Collector exceptions then stay out
  of the `sse {}` block, which is why line 96 avoided it. Another option is `preparePost {}.execute { response -> … }`
  with a small SSE line parser over `bodyAsChannel()`, which also fixes 03 and 05. Add a regression test like the repro.
- Confidence: Confirmed (repro on the Ktor test engine, plus reading the Ktor source).

### TR-CLIENT-HTTP-02 [High] [correctness] The caller's base-client plugin config leaks into protocol behavior: endless re-POSTs, heartbeat crashes, foreign JSON config
- Where: `HttpJSONRPCClientTransport.kt:41-54` (`baseHttpClient.config { … install(ContentNegotiation) … install(SSE) }`), `:70`, `:99`.
- Problem: `HttpClient.config` keeps the base client's plugins. `HttpClientConfig.install` runs the earlier config block
  first and then the transport's block (Ktor `HttpClientConfig.kt:157-167, 220-228`). The transport sets none of the
  options its protocol logic depends on, so the caller's settings win:
  - **SSE reconnection** (`maxReconnectionAttempts > 0`): Ktor reconnects whenever the input ends, even after a normal
    end of stream, and re-sends the original POST with its body (`DefaultClientSSESession.kt:53-69, 134-141`). A
    finished `SendStreamingMessage` stream is re-sent again and again, each time with the same message, and the flow
    never completes. Repro `testBaseClientSseReconnectionResendsRequest`: `requests=108` in 2 s, flow still open.
  - **`showCommentEvents()`**: the Koog server's heartbeats are SSE comments (`Routes.kt:92, 140`). Ktor then emits
    them as events with `data == null`, and line 99 (`requireNotNull(event.data)`) fails the stream with
    `IllegalArgumentException` at the first heartbeat. Python servers (sse-starlette) also send comment pings.
  - **`ContentNegotiation { json() }`** on the base client: Ktor uses the first matching registration
    (`ContentNegotiation.kt:218-240`), so unary calls use the caller's `Json` instead of `JSONRPCJson`, while streaming
    calls use `JSONRPCJson` directly (line 100). Repro `testBaseClientJsonConverterOverridesJsonRpcJson`: a response
    with an extra top-level key fails the unary call with `JsonConvertException: Encountered an unknown key`. The same
    response works without the caller's converter. The user docs show exactly this setup
    (`docs/docs/a2a/a2a-client.md:77-87`).
  - `expectSuccess` is forced to `true`, overriding the caller's choice. That is harmless, but it shows the transport
    edits a shared client's behavior.
- Direction: keep protocol-critical behavior inside the transport.
  (a) Drop `ContentNegotiation`: send `TextContent(JSONRPCJson.encodeToString(request), ContentType.Application.Json)`
  and decode `JSONRPCJson.decodeFromString(response.bodyAsText())`, as the streaming path already does. This also
  removes two `api` dependencies.
  (b) In the transport's `install(SSE)` block set `maxReconnectionAttempts = 0`, and pass `showCommentEvents = false,
  showRetryEvents = false` on each `sse`/`sseSession` call; per-call attributes override the plugin config.
  (c) Ignore events without data (see 05).
- Confidence: Confirmed (reconnection and converter by repro; comment events by reading Ktor `DefaultClientSSESession.kt:57`
  and line 99).

### TR-CLIENT-HTTP-03 [Medium] [correctness] A stream cut off mid-way completes normally
- Where: `HttpJSONRPCClientTransport.kt:97-104`; Ktor `DefaultClientSSESession.kt:152-163` (`tryParseEvent`
  maps `ClosedByteChannelException` to end of stream, "expected when the server disconnects").
- Problem: when the connection drops (server crash, proxy idle timeout, network reset, chunked body without its final
  chunk), Ktor's SSE parser treats it as a normal end of the stream. The transport's flow then completes without an
  error. In A2A a stream ends normally only after a terminal or interrupted state, so a truncated stream is reported to
  `A2AClient` callers as a finished one. The Python client raises in this case: httpx raises `RemoteProtocolError` (a
  `RequestError`) and turns it into `A2AClientError` (`src/a2a/client/transports/http_helpers.py:37`).
- Failure scenario: a reverse proxy cuts a long `SendStreamingMessage` stream after 60 s. The caller's `collect` returns
  normally after the last `WORKING` update and treats the task as done. Repro `testAbortedChunkedStreamWithCio`: real
  CIO engine, the JDK `HttpServer` handler throws after one event (the connection closes without the terminating
  chunk), and the result is `Success(1)`. On the Ktor test engine a handler failing mid-stream gives the same result
  (`testMidStreamServerFailure`).
- Direction: read the body with your own SSE line parser over `bodyAsChannel()`, so a channel closed with a cause is
  rethrown (see 01). Or, at the `A2AClient` level, fail a stream that ends without a terminal or interrupted status
  (see IP-02). The transport fix is cleaner.
- Confidence: Confirmed (CIO + JDK HttpServer; Ktor test engine).

### TR-CLIENT-HTTP-04 [Medium] [correctness] Client ownership is undefined: `close()` never releases the default `HttpClient()`, and it partly closes a caller-supplied engine
- Where: `HttpJSONRPCClientTransport.kt:34-41, 126-128`; Ktor `HttpClient.kt:1433-1440` (`config` shares the engine and copies
  `manageEngine`), CIO `CIOEngine.kt:57-107`.
- Problem: the transport closes only the derived client. For an engine created by a factory (`manageEngine = true`, which
  includes the default `HttpClient()`), that calls `engine.close()`. This closes the engine's endpoints and completes
  its supervisor job. That job still has the base client's job as a child, so the engine never finishes shutting down,
  and the CIO selector is closed only after that job completes.
  - Default argument: the base `HttpClient()` is unreachable and never closed. Every `HttpJSONRPCClientTransport(url)` +
    `close()` therefore leaks an engine (selector, dispatcher resources). The docs and examples use this form
    (`examples/.../simplejoke/Client.kt:30`).
  - Caller-supplied client: `close()` closes the caller's idle connection pools and puts the caller's engine into a
    half-completed state. It keeps working (repro: `after close: 200 OK`, and a sibling stream on the same engine
    survives), but this is a side effect on an object the transport doesn't own. The KDoc says only "will be configured
    internally".
- Repro `testTransportCloseDoesNotReleaseEngineOfDefaultBase`: `engine job completed after transport.close(): false`,
  and it becomes `true` only after `base.close()`.
- Direction: make it explicit. For example, `httpClient: HttpClient? = null`: when it is `null`, the transport builds
  and owns `HttpClient { … }` and closes it; when one is supplied, the caller owns it and `close()` only closes what the
  transport created. Document the rule in the KDoc. On JVM, also mention that a Ktor engine dependency is needed for
  the default (the module only has `ktor-client-core`).
- Confidence: Confirmed (repro plus reading the Ktor/CIO source).

### TR-CLIENT-HTTP-05 [Low] [spec] Events without data, or with empty data, fail the stream instead of being skipped
- Where: `HttpJSONRPCClientTransport.kt:99-100`; asserted as intended by `HttpJSONRPCClientTransportTest.kt:356-374`.
- Problem: under the W3C SSE processing model, an event whose data buffer is empty is not dispatched. The Python client
  follows this: it skips comments (`http_helpers.py:90`) and empty data (`:153`). Koog throws `IllegalArgumentException`
  on an `event:`/`id:`-only block, and `SerializationException` on `data:` with an empty value. A2A spec §9.4.2 only
  defines that `data` carries a JSON-RPC response; it doesn't require failing on other events. A proxy or server that
  sends `event: ping` or `id:` lines without data breaks Koog clients.
- Direction: `val data = event.data?.takeIf { it.isNotEmpty() } ?: return@collect`, and change the test to "is ignored".
- Confidence: Confirmed (code and existing test).

### TR-CLIENT-HTTP-06 [Low] [api] Transport failures surface as different exception types for unary and streaming calls
- Where: `HttpJSONRPCClientTransport.kt:60-70` vs `:77-101`; `ClientTransport.kt:31-32` ("may throw … e.g. SerializationException").
- Problem:
  - Unary calls throw raw `IOException`/`ConnectException`, `ClientRequestException`/`ServerResponseException`
    (`expectSuccess`), and `JsonConvertException` for malformed bodies (repro output).
  - Streaming calls wrap every pre-stream failure in `SSEClientException` (Ktor `mapToSSEException`, including network
    errors and non-2xx validation), then throw raw `SerializationException` or `IllegalArgumentException` mid-stream.
  - A JSON-RPC error body with a non-2xx status is decoded on neither path. This matches Python, which raises a generic
    error (`http_helpers.py:64, 137`), and spec §9.4/§9.5 show only `200`, so it is not a conformance bug.

  `A2AClient` users therefore can't write one catch for "transport failure", and the documented `SerializationException`
  is not what unary calls throw.
- Direction: after 02(a), decoding throws `SerializationException` on both paths. Optionally document, or map, a single
  transport exception type.
- Confidence: Confirmed (code reading plus repro output for `JsonConvertException`).

### TR-CLIENT-HTTP-07 [Low] [api] The `open` class offers less customization than its documentation claims
- Where: `HttpJSONRPCClientTransport.kt:37-41` (`url` and `httpClient` are private); `a2a-core/.../ClientCallContext` KDoc
  example, `ClientTransport.kt:173-185`.
- Problem: a subclass can override `request`/`requestStreaming`, but it can't reach the configured client or URL. The
  only real customization is calling `super.request(request, ctx.copy(headers = …))`. The `ClientCallContext` KDoc says
  a subclass can "construct a custom request: adding query parameters, modifying headers", and adding query parameters
  is impossible.
- Direction: either fix the KDoc (headers only, via `super` with a modified context), or offer a small hook such as
  `protected open fun HttpRequestBuilder.customize(ctx: ClientCallContext)`, applied to both paths. Then `open` would
  pay for itself.
- Confidence: Confirmed (code reading).

### TR-CLIENT-HTTP-08 [Nit] [simplification] Unused and over-exposed dependencies
- Where: `a2a-transport/a2a-transport-client-jsonrpc-http/build.gradle.kts:15-21`.
- Problem: `oshai-kotlin-logging` is unused. `ktor-client-content-negotiation` and `ktor-serialization-kotlinx-json` are
  `api`, although the public API exposes neither, and both go away with 02(a). The `commonTest`/`jsTest` dependencies
  have no source sets.
- Confidence: Confirmed (grep).

### TR-CLIENT-HTTP-09 [Low] [tests] Test gaps for the risky paths; small helper overhead
- Missing tests: cancellation before the headers arrive (01), a truncated stream (03), base-client configuration
  (02), `close()` ownership (04). `ClientCallContext.headers` forwarding is not tested in this module. It is covered
  indirectly: the server JSON-RPC integration tests would fail with -32009 if `A2A-Version` were not forwarded on both
  paths.
- `testAPIMethod`/`testAPIMethodStreaming` (`HttpJSONRPCClientTransportTest.kt:115-173`) are generic reified helpers,
  each used by exactly one test, so they could be inlined. `createTransport` asserts inside the server route (`:75-76`),
  where a failure shows up as an HTTP 500 rather than a clear test failure.
- Confidence: Confirmed (reading).

## Interaction points

### TR-CLIENT-HTTP-IP-01 With: TR-SERVER-HTTP / `a2aJsonRpcTransportRoute`
- Assumption: pre-stream errors come back as `200` with `Content-Type: application/json` and a JSON-RPC error body.
  Stream events are unnamed `data:` lines, each holding one JSON-RPC response. Heartbeats are SSE comments.
- To check: verified on both sides (`Routes.kt:124-127, 140-142` and `HttpJSONRPCClientTransport.kt:89-94, 111-124`).
  If the server ever sent a non-2xx status or a named or data-less heartbeat event, the client would throw
  `SSEClientException` or `IllegalArgumentException`. Python servers send `event: error` with a JSON-RPC error in
  `data` (`jsonrpc_dispatcher.py:594-611`). Koog ignores the event name and decodes `data`, so it works.

### TR-CLIENT-HTTP-IP-02 With: CLIENT / `A2AClient`
- Assumptions:
  - `A2AClient.close()` closes the transport (`A2AClient.kt:211-213`), so `A2AClient` inherits the ownership question
    in 04.
  - `prepareContext` puts `A2A-Version` into `ctx.headers`, and the transport forwards it verbatim (`:228-237`).
  - A stream that completes normally means the server ended it. This does not hold after 03, so `A2AClient` (or its
    callers) can't detect truncation unless the transport reports it.
- To check: whether `A2AClient` should check that a stream ended on a terminal or interrupted state, if the transport
  fix for 03 is not taken.

### TR-CLIENT-HTTP-IP-03 With: SRV-STREAM / server streaming (plan decision 3)
- Assumption: the server sends no response headers until the first stream element. That is a decided design, but it
  makes the window for 01 as long as the agent's time to its first event. Fix 01 on the client side; the server side
  needs no change.

### TR-CLIENT-HTTP-IP-04 With: core-jsonrpc / `JSONRPCClientTransport`
- Assumption: `toResponse` throws `A2AException` for a `JSONRPCErrorResponse`, so an error event ends the streaming flow
  (`JSONRPCClientTransport.kt:98-110, 162-171`). The response `id` is never compared with the request `id`. That is
  harmless over HTTP, where requests and responses pair one to one, but worth knowing.

## Comments and KDoc

- `HttpJSONRPCClientTransport.kt:35`: "The base HttpClient instance, which will be configured internally". The base is
  not configured; a derived client sharing its engine is created. Ownership and close behavior should be stated (04).
- `HttpJSONRPCClientTransport.kt:29-32`: the class KDoc should mention the pre-stream plain-JSON fallback and that the
  caller's plugins (SSE, ContentNegotiation) are inherited, or drop the inheritance (02).
- `ClientTransport.kt:182-183` (`ClientCallContext` KDoc example): "adding query parameters" is not possible with this
  transport (07).
- `docs/docs/a2a/a2a-client.md:77-87`: the parameter is named `httpClient`, but the real name is `baseHttpClient`, so
  the snippet doesn't compile. It also installs `ContentNegotiation { json() }`, which triggers 02. (Docs are outside
  my scope; flagging for whoever owns them.)
- `HttpJSONRPCClientTransport.kt:96`: the comment is accurate. The trade-off it describes (`sseSession` instead of
  `sse {}`) is what causes 01.

## Open questions

- Should the transport own its `HttpClient` when none is passed, and never close a supplied one? This is an API
  decision for 04, and `UrlAgentCardResolver` uses the same `config {}` pattern.
- Is reporting truncated streams (03) the transport's job or `A2AClient`'s? I recommend the transport, as Python does.
