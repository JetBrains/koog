# V-CLIENT: validating the "own JSON + own SSE parser" direction for the client HTTP transport

Commit: d487f7b98. Ktor 3.3.3 sources (`ktor-client-core`, `-cio`, `-okhttp`, `-darwin`, `ktor-client-core-js`/`-wasm-js`,
`ktor-io`, `ktor-http-cio`, `ktor-client-logging`, `ktor-server-test-host`) from the Gradle cache. a2a-python `main`
28f8a62 (2026-11-05, `pull --ff-only` said up to date). Spec: `spec-v1.0.1/specification.md`.

Artifacts in this folder:
- `V-CLIENT-prototype-own-sse.diff.txt`: the prototype (transport, its build file, two existing test edits, one
  call-site rename in the a2a-client integration test).
- `V-CLIENT-repro-VClientPrototypeTest.kt.txt` (11 tests), `V-CLIENT-repro-VClientAlternativeTest.kt.txt` (2 tests,
  the `sse {}`-in-`channelFlow` alternative), `V-CLIENT-repro-VClientIdleTest.kt.txt` (1 observation). All go into
  `a2a-transport-client-jsonrpc-http/src/jvmTest/kotlin/ai/koog/a2a/transport/client/jsonrpc/http/`.
- `V-CLIENT-repro-output.txt`: every `VCLIENT …` and `INTWIRE …` line from the final runs.

Runs, all with the prototype in place (brief's JAVA_HOME flags):
- `:a2a:a2a-transport:a2a-transport-client-jsonrpc-http:jvmTest`: green. That is 8 existing tests, 2 of them adapted,
  plus 11 + 2 + 1 V-CLIENT tests.
- `:a2a:a2a-client:jvmTest`: green. That is 4 unit tests plus 8 integration tests against the Python container
  (Docker, 0 skipped).
- Extra: `:a2a:a2a-server:jvmTest` for `A2AServerJsonRpcIntegrationTest` (12), `A2AServerJsonRpcTransportIntegrationTest`
  (6) and the INT-WIRE repro `IntWireReproTest` (10). All green. These exercise the real Koog server, including a base
  client with `HttpTimeout(requestTimeoutMillis)` and `Logging(ALL)` (`BaseA2AServerJsonRpcTest.kt:78-86`). For this I
  temporarily added `ktor-client-okhttp`, `ktor-server-sse`, `ktor-client-content-negotiation` and
  `ktor-serialization-kotlinx-json` to `a2a-server`'s `jvmTest`. The last two used to arrive transitively through the
  transport's `api`.
- `compileKotlinJs` and `compileKotlinWasmJs` of the transport: green.

The worktree has been reverted.

## Verdicts

| Question / finding | Verdict | Evidence (one line) |
|---|---|---|
| TR-CLIENT-HTTP-01 / INT-WIRE-02: cancel before headers leaks the call | **Fixed** by the direction | Server stream ends after the collector times out: CIO and OkHttp against a JDK server, and the Koog server via the INT-WIRE repro (`serverStreamEndedWithin3s=true`; before the fix: `false`). |
| TR-CLIENT-HTTP-02 / INT-WIRE-01: base-client plugins change protocol behavior | **Fixed** | SSE `maxReconnectionAttempts=2` + `showCommentEvents()` + `showRetryEvents()` + `ContentNegotiation{json()}` + `expectSuccess=true` on the base: 1 POST, flow completes, comments skipped, foreign envelope key decodes (Koog server: `posts=1 flowCompleted=true`, before: `posts=46`). |
| Heartbeat comments (`showCommentEvents`) | **Fixed** | `basePlugins` and INT-WIRE `baseClientShowCommentEvents: result=2` (before: `IllegalArgumentException`). |
| Foreign `json()` on the base | **Fixed** | Unary with `unknownTopLevel` decodes (before: `JsonConvertException`). |
| TR-CLIENT-HTTP-03: truncated stream completes normally | **Partly fixed, engine-dependent** | OkHttp: every truncation fails the flow. CIO: a reset and a cut inside a chunk fail the flow. **A cut at a chunk boundary or short of Content-Length still completes normally**, because Ktor CIO closes the body channel without an error (`ChunkedTransferEncoding.kt:72`, `HttpBody.kt:102-104`). The alternative fixes none of these cases. |
| TR-CLIENT-HTTP-05: data-less and empty events | **Fixed** | `retry:`, `id:`, `event:`-only, `data:` empty and bare `data` are skipped. Multi-line `data`, CRLF, and `data:` without a space work. An incomplete event at EOF is dropped. 3/3 events (`sseParsing`). |
| Incremental body on JVM CIO / OkHttp | **Yes** | The server sends event 2 only after the client has seen event 1: `firstEventBeforeServerContinued=true` on both engines, with and without `Logging(ALL)`. |
| Incremental body on Ktor JS (browser fetch) and wasmJs | **Yes, high confidence from source; not run** | `readBodyBrowser` reads `response.body` through a `ReadableStreamDefaultReader` and does `writeFully` + `flush` per chunk (`ktor-client-core-js jsMain/.../browser/BrowserFetch.kt:18-38`; the wasm copy is the same). This is the same channel Ktor's own SSE plugin consumes (`JsClientEngine.kt:55-58`). A read rejection is rethrown into the channel, and cancellation aborts the fetch (`compatibility/Utils.kt:33`). Darwin also streams per chunk (`DarwinTaskHandler.kt:32-41`). |
| INT-WIRE caveat: `HttpTimeout.requestTimeoutMillis` kills own-parsed streams | **Confirmed, and wider than stated** | Without a per-call override, the stream dies at 300 ms with the plugin, and **also without the plugin on CIO**: CIO's engine `requestTimeout` (default 15 s) exempts only Ktor SSE requests (`Endpoint.kt:335-351`). The fix is to set `timeout { requestTimeoutMillis = INFINITE }` whenever the engine supports `HttpTimeoutCapability`. With the fix, the stream gets 5/5 events and unary still times out. |
| Caller auth/proxy/engine/logging settings | **Keep working** | `defaultRequest` headers and a custom `onRequest` plugin (stand-in for `Auth`) arrive on both paths. Engine, proxy and Logging are untouched because the client is used as is. |
| `expectSuccess` | **Neutralized per request** | `expectSuccess = false` per request (the attribute wins over the client default, `HttpCallValidator.kt:124`). The mapping is the same with `expectSuccess` true or false on the base. |
| Exception types, unary vs streaming (CLIENT-IP-02, TR-CLIENT-HTTP-06, INT-WIRE-06) | **Unified** | 401 text → `ClientRequestException` on both paths. 500 + JSON-RPC body → `A2ATaskNotFoundException` on both. 502 + non-JSON-RPC JSON → `ServerResponseException` on both. Connection refused → `ConnectException` on both. Truncation → `ClosedByteChannelException` (an `IOException`). Before the fix, streaming wrapped everything in `SSEClientException`. |
| Ownership (TR-CLIENT-HTTP-04, INT-WIRE-08) | **Rule validated** | `httpClient: HttpClient? = null`: with `null`, the owned client's engine job completes on `close()`. A passed-in client stays usable after `close()`. This is Python's rule too (`client_factory.py:99-107`, `jsonrpc.py:283-296`). |
| Alternative: Ktor `sse {}` inside `channelFlow`, SSE options reset per call | **Does not fix the leak or truncation** | Cancel before headers on CIO: `serverStreamEnded=false`. OkHttp chunked without terminator: `Success(1)`. Every SSE builder runs the request in `launch` on the HttpClient's scope (`sse/builders.kt:1170-1201`), and binding it to the collector would need `HttpRequestBuilder.executionContext`, whose setter is `internal` (`HttpRequest.kt:126-127`, compile error confirmed). |

## Details

### What the prototype does

See the diff. In short:

- Constructor `HttpJSONRPCClientTransport(url, httpClient: HttpClient? = null)`. The transport no longer calls
  `config {}`. It uses the caller's client as is, or creates and owns `HttpClient()`.
- Every request sets `expectSuccess = false` and the caller's `ctx.headers`. The body is
  `TextContent(JSONRPCJson.encodeToString(request), Application.Json)`.
- Unary: `post(url) { accept(json) }`, then `readJSONRPCResponse()`:
  - 2xx: decode with `JSONRPCJson`. A non-JSON content type throws `SerializationException`.
  - non-2xx with JSON: try to decode a JSON-RPC response. If that fails, throw the Ktor `ResponseException` subtype
    for the status, with the decode error suppressed.
  - non-2xx without JSON: throw the Ktor `ResponseException` subtype.
- Streaming, inside `flow {}`:
  `preparePost(url) { accept(text/event-stream); accept(json); timeout{INFINITE} if supported }.execute { response -> … }`.
  - Not an event stream: handle it like unary and emit the result (the pre-stream error path).
  - Event stream with an error status: throw the `ResponseException` subtype.
  - Otherwise, `bodyAsChannel().forEachSSEData { emit(decode(it)) }`.
- `forEachSSEData` is about 25 lines and follows the W3C processing model, like Python's `parse_sse_stream`
  (`a2a-python src/a2a/client/transports/http_helpers.py:68-105`, `:152-154`). It reads lines with Ktor's
  `readUTF8Line`, which accepts CR, LF and CRLF (`ktor-io ByteReadChannelOperations.kt:148-163`). It joins `data`
  values with `\n` and skips comments and other fields. It dispatches on a blank line only when the data is non-empty,
  and drops a trailing incomplete event. A channel closed with a cause rethrows that cause: the `readBuffer` getter
  throws it (`ByteChannel.kt:43-48`). The event name is ignored. Python servers send `event: error` with a JSON-RPC
  error in `data` (TR-CLIENT-HTTP-IP-01), which decodes to an `A2AException` as before.
- `close()` closes the client only if the transport created it.
- Build: `ktor-client-content-negotiation`, `ktor-serialization-kotlinx-json` (`api`) and `oshai-kotlin-logging` are
  removed. The `jvmTest` dependencies get `ktor-client-okhttp` and `ktor-client-logging`, and CN + kotlinx-json for the
  base-client repro.

Why the leak is gone: `HttpStatement.execute(block)` runs the call in the caller's coroutine
(`HttpStatement.kt:54-62`). The engine's call job is attached to that coroutine's job (the `attachToUserJob` path in
`HttpClientEngine.executeWithinCallContext`, `HttpClientEngine.kt:174-185`). Cancelling the collector at any point,
before or after the headers, therefore cancels the call, and the `finally { cleanup() }` cancels the body. The
emission happens inside `execute`'s block, in the collector's context, so `flow {}` invariants hold. A downstream
exception passes through `execute`'s `finally` unchanged: `testStreamingCollectorExceptionPropagatesUnchanged` still
asserts `assertSame`. The only rewrite is Ktor's `unwrapRequestTimeoutException`, which turns a `CancellationException`
*with a non-cancellation cause* into that cause (`HttpTimeout.kt:307-313`). `AbortFlowException` (from `first()`/`take()`)
has no cause and passes unchanged, which `testStreamingFirstAndTakeCloseTheConnection` confirms.

### Repro by repro

All observations are in `V-CLIENT-repro-output.txt`.

- **Leak (TR-CLIENT-HTTP-01 / INT-WIRE-02).** `testCancelBeforeHeadersReleasesStreamReal` uses a JDK server that holds
  the headers until the collector has timed out, then streams. CIO and OkHttp both give `serverStreamEnded=true`. The
  INT-WIRE repro against `A2AServer` + Netty gives `serverStreamEndedWithin3s=true`, with the server flow completing
  with `JobCancellationException`.
  - Caveat: the same test on Ktor's `testApplication` engine still shows `false`. `TestHttpClientEngine` runs the
    server call with `app.handleRequest` outside the client call's job (`TestHttpClientEngine.kt:43-77`), so a client
    cancellation before the response never reaches the server handler. A regression test for this must use a real
    socket (CIO/OkHttp client against an embedded or JDK server), not `testApplication`.
  - Side effect on the server: now that the client really disconnects, the Koog server notices the disconnect at its
    first write and logs INT-WIRE-05's WARN ("Non-A2A exception … when responding"), plus a `CallFailed`
    (`ClosedWriteChannelException`). This is INT-WIRE-05, not new, but the fix makes it more frequent until INT-WIRE-05
    is fixed.
- **Re-POSTs.** Base client `install(SSE) { maxReconnectionAttempts = 2 }`: test engine `requests=1`, Koog server
  `posts=1 flowCompleted=true events=2`. Ktor's SSE plugin acts only on requests marked with `sseRequestAttr`
  (`sse/builders.kt:1182`), and the transport no longer creates such requests.
- **Heartbeat comments.** `showCommentEvents()` on the base: comments are skipped (`basePlugins`, and INT-WIRE
  `baseClientShowCommentEvents result=2`).
- **Foreign JSON.** `ContentNegotiation { json() }` on the base: the unary response with an extra top-level key
  decodes. CN is no longer on the transport's path, because `TextContent` and `bodyAsText()` bypass it.
- **Truncation.** `testTruncatedStreamFails` uses a raw socket server, so the abort is unambiguous.

  | Engine | clean (control) | chunked, no terminator, cut at a chunk boundary | cut inside a chunk | Content-Length short | TCP reset |
  |---|---|---|---|---|---|
  | CIO | completed | **completed** | `ClosedByteChannelException: Invalid chunk…` | **completed** | `ClosedByteChannelException: Connection reset` |
  | OkHttp | completed | `ClosedByteChannelException` | `…: unexpected end of stream` | `…: unexpected end of stream` | `…: Connection reset` |

  The CIO gaps are in Ktor, below the transport. In `decodeChunked`, `readUTF8LineTo` returns `false` at EOF and the
  loop exits into `flushAndClose()` (`ChunkedTransferEncoding.kt:72-101`). `copyTo(out, contentLength)` stops at EOF
  without an error (`HttpBody.kt:102-104`). The body channel looks exactly like a clean end, and no transport-level
  parser can tell them apart. A server that dies between events (FIN) or a proxy that cuts an idle stream produces
  exactly the boundary case. The TR-CLIENT-HTTP repro (JDK server throwing in the handler) also landed in it.
  - JS: browser fetch rejects the reader on an incomplete chunked body, which `channelFromStream` rethrows
    (`BrowserFetch.kt:34-37`). I'm fairly sure of this from the Fetch spec, but it is not run.
  - The old code and the alternative complete normally in every case, OkHttp included, because Ktor's SSE parser maps
    `ClosedByteChannelException` to end of stream (`DefaultClientSSESession.kt:152-163`). The alternative test shows
    `Success(1)`.
  - Full detection on CIO needs a protocol-level check. A2A defines when a stream legitimately ends: after a `Message`,
    or after a task reaches a terminal or interrupted state (spec §3.1.2 outputs "Final completion indicator"; Koog's
    server ends streams that way). That check belongs in `A2AClient` (TR-CLIENT-HTTP-IP-02).
- **Data-less events.** `testSseParsing`; the existing test is now `testStreamingEventWithoutDataIsIgnored`.
  Behavior change: a 200 `text/plain` body on a streaming call used to throw `SSEClientException`. Now it throws
  `SerializationException("Expected a JSON-RPC response, got content type text/plain")` (the adapted
  `testStreamingNonJsonNonSseResponseFails`). Side finding: a 200 JSON body that is not an object (e.g. `"x"`) makes
  `JSONRPCResponseSerializer` throw `IllegalArgumentException`, not `SerializationException`. That is core-jsonrpc
  territory; see Open questions.

### Streaming incrementality (JVM)

`testBodyStreamsIncrementally` uses a JDK server that writes event 1, then blocks until the client signals that it has
received event 1 (with a 5 s cap), then writes event 2. CIO and OkHttp, each with and without `Logging(LogLevel.ALL)`,
give `firstEventBeforeServerContinued=true events=2`. Mechanisms:
- OkHttp: a writer that does `source.read(buffer)` + `channel.flush()` per read (`OkHttpEngine.kt:159-176`).
- Logging: for a body that isn't saved, Logging tees it through `ResponseObserver` (`Logging.kt:648-660`,
  `ResponseObserver.kt:66-82`). The original side keeps streaming, but the logged copy of a stream is held until the
  stream ends. This is a memory cost only for users who enable BODY logging on a base client. I did not check whether
  Ktor's own SSE responses take the same path. Worth one KDoc line.

### Timeouts

- `HttpTimeout` exempts only Ktor's own SSE and WebSocket requests from `requestTimeoutMillis`
  (`HttpTimeout.kt:172-177`). CIO's engine-level `requestTimeout` (default **15 s**, `CIOEngineConfig.kt:47`) also
  exempts only SSE requests, or requests that carry the timeout capability (`Endpoint.kt:335-351`).
- Negative control: the prototype with the override disabled gives `HttpRequestTimeoutException` at 300 ms with the
  plugin, and also on bare CIO with `engine { requestTimeout = 300 }` and no plugin. In production, every CIO stream
  would die after 15 s. The INT-WIRE caveat ("only with the plugin, harmless without") understated this.
- Fix in the prototype: `if (HttpTimeoutCapability in httpClient.engine.supportedCapabilities) timeout { requestTimeoutMillis = INFINITE }`.
  The guard matters because the engine rejects capabilities it doesn't support (`HttpClientEngine.kt:187-191`). CIO,
  OkHttp, JS/wasm, Darwin and the test engine all support it. Connect and socket timeouts keep the caller's values: the
  plugin merges them (`HttpTimeout.kt:159-166`), and CIO falls back to its endpoint config (`Endpoint.kt:293-298`).
- Unchanged and worth knowing: OkHttp's default read timeout of 10 s ends a stream that is idle for longer than that
  (`VClientIdleTest`: OkHttp fails after an 11 s gap, CIO succeeds). The old SSE path behaves the same, because it
  rethrows `SocketTimeoutException` (`DefaultClientSSESession.kt:156-159`). The Koog server's `heartbeatPeriod` is
  `null` by default, so OkHttp clients drop quiet streams. Python's httpx default read timeout of 5 s has the same
  effect (see Open questions).

### Caller settings, `expectSuccess`, exception types

- What applies: the caller's engine, proxy, `defaultRequest`, `Auth`-style plugins, Logging, `HttpCookies`, socket and
  connect timeouts, and custom `HttpResponseValidator` blocks. Custom validators run on both paths, consistently.
- What no longer applies: `ContentNegotiation`, the SSE plugin options, the client-level `expectSuccess`, and
  `requestTimeoutMillis` for streams.
- `HttpRequestRetry` on the base client still applies to `SendMessage` POSTs. That is not idempotent, so the KDoc
  should warn about it (INT-WIRE-01 point 4). It retries only up to the response headers, never mid-stream.
- Exception surface after the change, the same for unary and streaming:
  - `A2AException`: a JSON-RPC error with any status.
  - Ktor `ResponseException` subtypes: non-2xx without a JSON-RPC body (`Redirect`/`ClientRequest`/`ServerResponse`).
  - `IOException` family: network failures (`ConnectException`), truncation (`ClosedByteChannelException`), and
    `HttpRequestTimeoutException`.
  - `SerializationException`: a malformed body or a wrong content type.
  - Decoding a JSON-RPC body on non-2xx goes beyond Python, which raises a generic `A2AClientError` on any HTTP status
    error (`http_helpers.py:33-36, 64, 137`). The spec shows only `200` responses for JSON-RPC (§9.4.2: "HTTP 200 with
    `Content-Type: text/event-stream`"), so this is a tolerance, not a requirement.
  - Wrapping all non-A2A failures in one Koog type is possible (Python has `A2AClientError`), but it is an API decision.
    See Open questions.

### Ownership

See the `testOwnership` output: an owned client's engine job completes on `close()`, and a passed-in client still
answers `200` afterwards. The rule: `null` means the transport creates and closes its client; a supplied client is
borrowed and never closed. It matches a2a-python (`is_shared_httpx`: a client passed in `ClientConfig` is never closed,
a client the factory created is). The same rule should apply to `UrlAgentCardResolver` and
`SimplePushNotificationSender` (INT-WIRE-08).

Costs:
- The parameter name changes (`baseHttpClient` → `httpClient`). Named call sites break: one test, and the docs
  already use `httpClient`.
- `A2AClient.close()` no longer releases a caller's engine. That was only a half-close anyway (TR-CLIENT-HTTP-04).

### The alternative: Ktor `sse {}` in `channelFlow`, plugins reset per call

`VClientAlternativeTest` builds it as INT-WIRE-01 described: `base.config { install(SSE) { maxReconnectionAttempts = 0 } }`,
`sse(request, showCommentEvents = false, showRetryEvents = false) { incoming.collect { send(…) } }` inside
`channelFlow`.
- It does fix the re-POSTs, the comment events and (with a direct encode) the foreign JSON.
- It does **not** fix the leak. `sse {}` → `serverSentEvents` → `serverSentEventsSession` → `processSession`, which
  does `launch { statement.body { … } }` on the HttpClient's scope and returns `sessionDeferred.await()`
  (`sse/builders.kt:180-199, 1170-1201`). Cancelling the `channelFlow` cancels only the await.
  - Measured: CIO, `serverStreamEnded=false`.
  - Binding the request to the collector would need `executionContext = Job(collectorJob)`, but the setter is
    `internal` (`HttpRequest.kt:126-127`; the attempt fails to compile).
- It does **not** fix truncation on any engine (OkHttp `Success(1)`).
- It still needs `config {}` (a derived client), which keeps the ownership problem, and it still depends on the
  engine's `SSECapability`.
- The leak could only be closed from the outside, for example by racing the session against the collector and
  cancelling the session on a late arrival. That is more code than the parser and depends on Ktor internals that are
  marked `@Deprecated("…InternalAPI…")` (`DefaultClientSSESession`).

## Recommended fix directions

### 1. Own JSON and own SSE parsing over `preparePost().execute {}` (covers TR-CLIENT-HTTP-01/02/03/05/06, INT-WIRE-01/02/06)

Take the prototype's shape.

What it costs:
- About 60 lines in place of the current `config {}`/`sseSession` code.
- One public constructor change (shared with direction 2).
- Two `api` dependencies dropped from the transport. Consumers that got `ContentNegotiation` transitively through it
  must declare it; `a2a-client` still exports it until `UrlAgentCardResolver` is migrated as well (INT-WIRE-09).
- Tests that need real sockets: the cancel-before-headers regression can't use `testApplication`.

What it changes in behavior:
- The flow is cold and bound to the collector.
- The caller's connectivity settings apply; protocol-level settings don't.
- Streams have no request timeout.
- Data-less events are ignored.
- Truncation fails the flow wherever the engine reports it.
- One exception surface for both call styles (listed above).
- Non-2xx responses with a JSON-RPC body become `A2AException`s.

What it rules out: relying on Ktor SSE features, such as `Last-Event-ID` reconnection and the SSE diagnostic buffers.
A2A doesn't use them; its reconnection is `SubscribeToTask` (§3.5.2: "A client reconnecting to a task after a network
interruption by opening a new stream").

Also do:
- Document the streaming contract in `ClientTransport` (cold, ends when the server ends the stream, releases the
  connection on cancellation). This is INT-WIRE-02's KDoc point.
- Add one KDoc line about the `HttpRequestRetry` and BODY-logging caveats.

### 2. Ownership: `httpClient: HttpClient? = null` (TR-CLIENT-HTTP-04, INT-WIRE-08)

As prototyped. Apply the same rule in `UrlAgentCardResolver` (make it `AutoCloseable`) and in
`SimplePushNotificationSender`. This is an API change and needs the user's approval. It matches Python.

### 3. Truncation completeness: an A2A-level end-of-stream check in `A2AClient` (complements 1)

Needed only because of the Ktor CIO gap. If a stream completes without a final element (a `Message`, or a `Task` or
status update in a terminal or interrupted state), fail it with a transport exception. This is cheap (one `onCompletion`
check) and engine-independent. It also covers a misbehaving proxy that sends a clean chunk terminator.

What it rules out: servers that end a stream early on purpose. In v1.0.1 the only legitimate early end is a client
cancel, which never reaches `onCompletion` normally. Optional: report the CIO behavior upstream to Ktor.

## Remaining open questions for the user

1. **API change for ownership (direction 2):** rename `baseHttpClient` → `httpClient: HttpClient? = null` with the
   borrow/own rule? Options: (a) rename plus nullable (recommended, matches Python and the docs); (b) keep the name and
   make it nullable (no named-argument break, but a misleading name); (c) keep the current non-null default and only
   document it (keeps the engine leak).
2. **Client error surface (INT-WIRE-06):** after direction 1 it is consistent but multi-typed. That means
   `A2AException`, Ktor `ResponseException`, `IOException` and `SerializationException`. Options: (a) keep that and
   list it in the `A2AClient`/`ClientTransport` KDoc (recommended for now, zero new API); (b) add one
   `A2ATransportException` wrapping everything that is not an `A2AException`, like Python's `A2AClientError`.
3. **Truncation check in `A2AClient` (direction 3):** add it, or accept CIO's chunk-boundary gap? I recommend adding it.
4. Not the user's call but adjacent: should the Koog server enable a heartbeat by default? OkHttp's 10 s and httpx's
   5 s read timeouts end quiet streams otherwise (`VClientIdleTest`). This is INT-WIRE's open question, with new
   evidence.

Adjacent, for routing (not answered here): `JSONRPCResponseSerializer` throws `IllegalArgumentException` instead of
`SerializationException` for a non-object JSON body (`"x"`), seen through the adapted
`testStreamingNonJsonNonSseResponseFails` before I added the content-type check. That is for TR-JSONRPC.
