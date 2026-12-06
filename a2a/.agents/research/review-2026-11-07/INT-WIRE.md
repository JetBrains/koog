# INT-WIRE: the JSON-RPC wire path, client to server and back

Commit: d487f7b98. Files (relative to `a2a/`):
- `a2a-client/src/commonMain/kotlin/ai/koog/a2a/client/{A2AClient,AgentCardResolver}.kt`
- `a2a-transport/a2a-transport-core-jsonrpc/src/commonMain/kotlin/ai/koog/a2a/transport/jsonrpc/{JSONRPCClientTransport,JSONRPCServerTransport}.kt`, `.../serialization/Serialization.kt`
- `a2a-transport/a2a-transport-client-jsonrpc-http/.../HttpJSONRPCClientTransport.kt`
- `a2a-transport/a2a-transport-server-jsonrpc-http/.../{Routes,HttpJSONRPCServerTransport}.kt`
- `a2a-core/src/commonMain/kotlin/ai/koog/a2a/{exceptions/Exceptions.kt,exceptions/ErrorData.kt,transport/ServerTransport.kt,transport/ClientTransport.kt}`
- `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/{A2AServer.kt,notifications/SimplePushNotificationSender.kt}`
- Ktor 3.3.3 sources (`ktor-client-core`, `ktor-client-okhttp`, `ktor-server-core`).

Phase 1 reports read: CORE, CLIENT, TR-JSONRPC, TR-CLIENT-HTTP, TR-SERVER-HTTP, TEST, SRV-API.

Upstream: the spec checkout (`/Users/eugene/Documents/JetBrains/projects/a2a-protocol`) is on branch
`eugenethedev/rfd-rate-limits-quotas`. The worktree guard blocks `git -C` on other repositories, so I could neither
refresh it nor run `git show v1.0.1:…`. The `v1.0.1` tag exists locally (`3303592`, from `packed-refs`). Spec text below
is the working copy's `docs/specification.md`; the sections I quote (§3.2.6, §3.3.2, §8.6, §9.2, §9.4.2, §9.5) match
the v1.0.1 text the Phase 1 reports quoted. Python SDK: `a2a-python` working copy (read only, not refreshed).

## Repro

`INT-WIRE-repro-IntWireReproTest.kt.txt`, output in `INT-WIRE-repro-output.txt` (both next to this report).

The test runs the real `A2AClient` + `HttpJSONRPCClientTransport` (CIO client) against `A2AServer` +
`JSONRPCServerTransport` mounted with `a2aJsonRpcTransportRoute` in a real `embeddedServer` (Netty, and CIO for one
case). A `JSONRPCServerTransport` subclass records what reaches `toJSONRPCErrorResponse`. A send-pipeline interceptor
records every response body Ktor is asked to send, and a `CallFailed` hook records exceptions that escape the route.

To run it:
- Place the file at `a2a-server/src/jvmTest/kotlin/ai/koog/a2a/server/jsonrpc/IntWireReproTest.kt`.
- Temporarily add `implementation(libs.ktor.client.okhttp)` and `implementation(libs.ktor.server.sse)` to `a2a-server`'s
  `jvmTest` dependencies.
- Run `./gradlew :a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.jsonrpc.IntWireReproTest" -i` (with the brief's
  JAVA_HOME flags).

Result: 10/10 tests run. The tests print observations ("INTWIRE …") and don't assert. My worktree is reverted.

## Summary

The happy path is sound end to end. The pieces that work across the wire:
- One ProtoJSON `Json` on both JSON-RPC ends.
- `A2A-Version` is added by `A2AClient` and checked by the server.
- `A2A-Extensions` comma lists are parsed on the server.
- The tenant goes from the card into params and from there into `ServerCallContext`.
- Pre-stream errors come back as plain `200 application/json`, and the client turns them into typed `A2AException`s.
- Mid-stream errors become typed exceptions in the flow.
- When the client stops reading a stream, the server's handler flow is cancelled while the agent finishes its task.

Every one of these was observed in the repro.

The problems sit at the edges. Three of them are serious and confirmed end to end:
1. On the client, the transport's protocol behaviour depends on the caller's `HttpClient` plugins. With SSE reconnection
   enabled on a shared base client, one `sendMessageStreaming` re-POSTed the message 46 times in 3 s. That is 46 agent
   runs and 46 tasks, and the flow never ended (INT-WIRE-01).
2. Cancelling a stream before the server's first event leaks the HTTP call. The Koog server's stream then stays open,
   heartbeats included, because the leaked connection is never closed (INT-WIRE-02).
3. Raw exception messages from agents or storages are sent to clients. In the other direction, a custom `ErrorInfo`
   replaces the A2A `reason` on the wire (INT-WIRE-03, INT-WIRE-04).

Smaller issues:
- A normal client disconnect produces a WARN with a stack trace and a second (dead) response (INT-WIRE-05).
- The exception types a client user sees depend on the call style and on what sits in front of the server
  (INT-WIRE-06).
- An empty tenant is sent as `""` and kept as `""` on the server (INT-WIRE-07).
- `HttpClient` ownership is undefined in three classes with the same pattern (INT-WIRE-08).
- JSON settings are split over four places (INT-WIRE-09).

Architecture in one paragraph: the client-side split is right: `A2AClient` handles per-client policy, the
`JSONRPCClientTransport` builds and reads the JSON-RPC envelope and maps errors, and the HTTP class moves bytes. The
server side mirrors it: `A2AServer` is the semantics, `JSONRPCServerTransport.handleRequest` handles the envelope,
errors and the first-element wait, and `Routes.kt` adapts to Ktor. The weak points are both HTTP adapters:
- The client adapter delegates framing to Ktor plugins it does not control.
- The server core treats a failure of the response callbacks like a handler error.

The phase-1 direction for the client (own the JSON and SSE handling, keep the caller's client only for connectivity)
is right, with one caveat about `HttpTimeout` (see INT-WIRE-01).

## Interaction point verdicts

| IP | Verdict | Note |
|---|---|---|
| CLIENT-IP-01 | Holds, ownership still undefined → INT-WIRE-08 | Closing one `A2AClient` doesn't break a sibling on the same base client, on CIO or OkHttp (repro `sharedBaseClientClose`). The default `HttpClient()` engine still leaks (TR-CLIENT-HTTP-04). |
| CLIENT-IP-02 | Partly → INT-WIRE-06 | Koog and Python answer JSON-RPC errors with 200 (`Routes.kt:127`; `a2a-python jsonrpc_dispatcher.py:206-208`). Anything in front (auth, gateway) yields `ClientRequestException` for unary calls and `SSEClientException` for streaming calls (repro `non2xx`). |
| CLIENT-IP-03 | Broken → INT-WIRE-02 | The flow does not release the connection when cancelled before headers (confirmed against the Koog server). Truncation completes normally (TR-CLIENT-HTTP-03, not re-run). The `ClientTransport` KDoc states no contract. |
| CLIENT-IP-04 | Broken (confirms CLIENT-03) | `A2AServer.onGetExtendedAgentCard` returns `agentCardExtended` as configured (`A2AServer.kt:406-412`). Nothing makes it repeat `extendedAgentCard = true`, so Koog↔Koog setups hit CLIENT-03 unless the user copies the flag. Fix on the client side (CLIENT-03). |
| CORE-IP-01 | Broken → INT-WIRE-03, INT-WIRE-04 | Both halves reproduced over HTTP: the raw message, and `reason=MY_REASON` replacing `UNSUPPORTED_OPERATION`. |
| CORE-IP-02 | Partly → INT-WIRE-09 | Koog↔Koog works, because the card route and resolver are compatible (decoding is lenient). The configs differ in snake_case tolerance and are overridable through the base client's `ContentNegotiation`. |
| CORE-IP-03 | Holds for JSON-RPC; REST unclear | The code restores the type over the wire (repro: `A2AUnsupportedOperationException`, `A2ATaskNotFoundException`). `A2AException.reason` reports the code's reason, not the received one (repro). REST is not implemented. |
| SRV-API-IP-05 | Partly → INT-WIRE-03 | The first-element wait holds: pre-stream agent errors arrive as typed errors on both unary and streaming calls (repro `errorRoundTrip`). The message policy is broken. |
| TEST-IP-02 | Holds as described → INT-WIRE-10 | The card served by `HttpJSONRPCServerTransport.start(agentCard)` and the one `A2AServer` checks against are independent. Nothing ties or compares them. |
| TR-CLIENT-HTTP-IP-01 | Holds with default client config | Plain JSON pre-stream errors, unnamed `data:` events and comment heartbeats all work (repro, plus `A2AServerJsonRpcTransportIntegrationTest.testClientSubscriptionIgnoresHeartbeats`). They break once the base client sets `showCommentEvents()` (repro: `IllegalArgumentException: SSE data must not be null`) → INT-WIRE-01. |
| TR-CLIENT-HTTP-IP-02 | Partly | `A2A-Version` is forwarded (every repro call passed the -32009 check). Close and ownership: see CLIENT-IP-01. Truncation is not detectable by `A2AClient`. |
| TR-CLIENT-HTTP-IP-03 | Holds; it widens INT-WIRE-02 | The server commits headers only at the first event (`JSONRPCServerTransport.kt:166-185`), so the leak window is the agent's time to its first event. |
| TR-CLIENT-HTTP-IP-04 | Holds | An error element ends the streaming flow with a typed `A2AException` (repro streaming errors). The id is not compared, which is harmless over HTTP. |
| TR-JSONRPC-IP-01 | Broken → INT-WIRE-05 | Without a heartbeat, a disconnect reaches `respondStreaming` as `ChannelWriteException` (an `IOException`), on Netty and on CIO. `handleRequest` then calls `respond` again. |
| TR-JSONRPC-IP-02 | Holds (SendStreamingMessage) | The handler flow is cancelled on disconnect (`streamCompletions=[CancellationException]`). The agent continued and the task ended COMPLETED. The first element was a `Task`. |
| TR-JSONRPC-IP-04 | Partly → INT-WIRE-06 | Same as CLIENT-IP-02. |
| TR-SERVER-HTTP-IP-01 | Broken → INT-WIRE-05 | The fix belongs in `handleRequest`, as the IP says. |
| TR-SERVER-HTTP-IP-02 | Holds | `respondStreaming` in `Routes.kt:129-146` collects the flow inside `call.respond(SSEServerContent)`, so it returns only once the flow ends or throws. TR-JSONRPC-02 can't trigger through the shipped route; see the reconciliation below. |
| TR-SERVER-HTTP-IP-05 | Holds functionally; placement wrong → INT-WIRE-09 | `JSONRPCJson` gives correct ProtoJSON for the card. It is the JSON-RPC module's object serving a binding-independent route. |

### Reconciled Phase 1 findings

- **TR-JSONRPC-01 + TR-SERVER-HTTP-03** are one issue, now INT-WIRE-05.
  - Confirmed end to end on Netty and CIO: a WARN with a stack trace, and a `TextContent` sent after the
    `SSEServerContent`.
  - The "Ktor logs ERROR with `ResponseAlreadySentException`" part (TR-SERVER-HTTP-03, Plausible) did *not* happen on
    either engine: nothing escaped the route (`callFailures=[]`).
  - Severity Low: it is frequent, but it is log noise only, and no work leaks.
- **TR-JSONRPC-02 + TR-SERVER-HTTP-IP-02**: the hang is real for a custom `handleRequest` host whose `respondStreaming`
  stops at the first element (TR-JSONRPC repro R8). It is unreachable through `a2aJsonRpcTransportRoute`, which always
  collects to the end or throws. I'd lower it to Low. The cheap fix still applies: `try { emit(first); emitAll(events) }
  finally { events.cancel() }`. The KDoc and the comment at `JSONRPCServerTransport.kt:85-87, 177-178` must be fixed
  either way.
- **SRV-API-02 + TR-JSONRPC-08 + CORE-IP-01**: merged into INT-WIRE-03 (raw messages) and INT-WIRE-04 (reason
  dropped). One fix point for the messages: the transport.
- **CORE-02**: confirmed. Four JSON configurations touch the wire, so it stays Medium. Merged into INT-WIRE-09.
- **TR-CLIENT-HTTP-01 (High)**: confirmed end to end against the Koog server, now INT-WIRE-02.
- **TR-CLIENT-HTTP-02 (High)**: confirmed end to end, now INT-WIRE-01. The reconnection case is worse than "re-POSTs":
  each re-POST is a new agent run and a new task. The documented `ContentNegotiation { json() }` base did not break
  Koog↔Koog calls (repro `baseClientDefaultJsonConverter`: all OK). That half matters only for peers that add envelope
  keys.
- **TR-CLIENT-HTTP direction** (drop `ContentNegotiation`, own SSE parsing): agreed, with additions in INT-WIRE-01.

## Findings

### INT-WIRE-01 [High] [correctness] The client transport's wire behaviour depends on the caller's HttpClient plugins
Merges TR-CLIENT-HTTP-02, and covers TR-CLIENT-HTTP-05 and the direction part of TR-CLIENT-HTTP-01/03.
- Where: `a2a-transport/a2a-transport-client-jsonrpc-http/.../HttpJSONRPCClientTransport.kt:41-54` (`baseHttpClient.config { … install(ContentNegotiation) … install(SSE) }`), `:70`, `:78`, `:99`.
- Problem: `config {}` keeps every plugin of the base client and its settings. The transport sets none of the SSE
  options its framing relies on. Ktor also uses the first `ContentNegotiation` registration that matches, which is the
  caller's.
- Failure scenarios, all from the repro against the Koog server:
  - Base client has `install(SSE) { maxReconnectionAttempts = 2 }`, for example because the app uses SSE elsewhere. One
    `sendMessageStreaming("hi")` gives `posts=46`, 46 `SendStreamingMessage` streams completed normally on the
    server, 90 events reached the collector, and the flow never ended in 3 s. Ktor reconnects after every normal end of
    stream and re-sends the original POST body (`DefaultClientSSESession.kt:50-70, 96-125`). So the same message
    starts a new agent turn and a new task every time. This is a duplicated side effect, not only a hang.
  - Base client has `install(SSE) { showCommentEvents() }`, and the server sends heartbeats. The stream fails at the
    first heartbeat with `IllegalArgumentException: SSE data must not be null` (`:99`).
  - The documented base client (`docs/docs/a2a/a2a-client.md:77-87`: `ContentNegotiation { json() }` plus `HttpTimeout`)
    works against the Koog server, but unary envelopes are then decoded with the caller's `Json`. TR-CLIENT-HTTP showed
    the failure with a foreign key.
- Direction (agreeing with TR-CLIENT-HTTP, made concrete):
  1. Drop `ContentNegotiation`. Send `TextContent(JSONRPCJson.encodeToString(req), Application.Json)`, set
     `accept(Application.Json)` explicitly (CN set it implicitly so far), and decode `bodyAsText()` with
     `JSONRPCJson`.
  2. Own the SSE framing. Run `preparePost { … accept(text/event-stream) }.execute { response -> … }` inside the `flow`,
     so the call is a child of the collector (this fixes INT-WIRE-02):
     - plain-JSON content type → decode one `JSONRPCResponse` (no `SSEClientException` path);
     - otherwise parse lines from `bodyAsChannel()`: join `data:` lines with `\n`, skip comments and events without data
       (TR-CLIENT-HTTP-05), accept `data:` with or without a space and CRLF line ends;
     - a channel closed with a cause is rethrown, so truncation is an error (TR-CLIENT-HTTP-03).
  3. Caveat the phase-1 direction missed: Ktor's `HttpTimeout` exempts SSE requests from `requestTimeoutMillis` only
     because their body is `SSEClientContent` (`ktor-client-core plugins/HttpTimeout.kt` `supportsRequestTimeout`).
     With own parsing, the docs' `requestTimeoutMillis = 30000` would kill every stream after 30 s. Set
     `timeout { requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS }` per streaming request. This only sets
     the capability, so it is harmless without the plugin.
  4. Keep inheriting the base client for connectivity (engine, proxy, Auth, Logging, socket and connect timeouts,
     HttpCache for cards). Don't build a fresh client. Document that `HttpRequestRetry` on the base client would retry
     a non-idempotent `SendMessage` POST. This follows from the same mechanism and was not reproduced.
  - The smaller alternative: keep Ktor SSE, call `httpClient.sse(request, showCommentEvents = false, showRetryEvents =
    false) { … }` inside a `channelFlow`, and set `maxReconnectionAttempts = 0` in the transport's own `install(SSE)`
    block, which runs after the base block. This fixes the reconnection, comment and leak problems but not truncation,
    because Ktor maps `ClosedByteChannelException` to end of stream (`DefaultClientSSESession.kt:152-163`). I'd take the
    own parser: it is about 40 lines, and it also removes `ktor-client-content-negotiation` and
    `ktor-serialization-kotlinx-json` from the module's `api`. The JS browser engine must stream `bodyAsChannel()` for
    this. Ktor 3's fetch engine does, but that is not verified here.
- Confidence: Confirmed (repro `baseClientSseReconnection`, `baseClientShowCommentEvents`,
  `baseClientDefaultJsonConverter`; Ktor source for the timeout caveat).

### INT-WIRE-02 [High] [correctness] Cancelling a stream before the first event leaks the call, and the Koog server keeps the stream
Confirms TR-CLIENT-HTTP-01 end to end, and covers TR-CLIENT-HTTP-IP-03 and CLIENT-IP-03.
- Where: `HttpJSONRPCClientTransport.kt:76-105` (Ktor `sseSession` runs the request on the client's scope),
  `JSONRPCServerTransport.kt:166-185` (headers only at the first element), `Routes.kt:138-145`.
- Problem: when the collector is cancelled while `sseSession` waits for the response headers, the in-flight request
  survives. The server's later response is put into a session nobody reads. Its `incoming` is a cold flow
  (`DefaultClientSSESession.kt:50`), so the connection is never read and never closed.
- Failure scenario: the repro's agent waits before its first event, and the server heartbeat is 50 ms.
  `withTimeoutOrNull(300.ms) { client.sendMessageStreaming(…).toList() }` returns `null`, then the agent emits. 3 s
  later the server's `SendStreamingMessage` flow is still running (`serverStreamEndedWithin3s=false`), heartbeats
  included. In the control run, which cancels after the first event, the flow ends within 3 s
  (`JobCancellationException`).
  - Each timed-out or UI-cancelled streaming call leaks a client connection and coroutine until the `HttpClient` closes.
    It also leaks a server stream until the turn ends.
  - With `StreamDeliveryConfig.Suspend`, an unread leaked stream would eventually back-pressure the agent once the TCP
    buffers fill. This follows from the cold `incoming` and was not reproduced.
- Direction: INT-WIRE-01 step 2 (request inside the collector). Add the repro as a regression test in
  `A2AServerJsonRpcTransportIntegrationTest`, and state in the `ClientTransport` KDoc that the streaming flows are cold,
  end when the server ends the stream, and release the connection on cancellation.
- Confidence: Confirmed (repro `cancelBeforeHeaders`, both variants).

### INT-WIRE-03 [Medium] [correctness] Non-A2A exception messages reach clients verbatim
Merges SRV-API-02, TR-JSONRPC-08 and the second half of CORE-IP-01.
- Where: `JSONRPCServerTransport.kt:357-359` (`A2AInternalErrorException("Internal error: ${e.message}")`);
  `A2AServer.kt:561` (`TurnOutcome.Failed -> throw outcome.cause`).
- Problem: any non-A2A exception from the agent (before a task exists), a storage, `customizeCallContext`, or a
  serializer has its message copied into `error.message`. The facade keeps exception details out of the message for
  existing tasks (`failureMessage`), so the two paths disagree. Spec §3.3.2 (System Errors) asks servers to log
  system errors. Its explicit no-leak wording is about authorization errors, so this is a policy issue rather than a MUST.
  Python echoes `str(e)` as well (`a2a-python src/a2a/server/routes/jsonrpc_dispatcher.py:186`).
- Failure scenario (repro `errorRoundTrip`): an agent fails with `error("connect to db-prod-3:5432 as svc_user failed")`
  before its first event. Both `sendMessage` and `sendMessageStreaming` raise `A2AInternalErrorException(code=-32603,
  message='Internal error: connect to db-prod-3:5432 as svc_user failed', details=[])` on the client.
- Direction: fix it once in the transport: a fixed `"Internal error"` message, with the cause logged together with the
  request id (the WARN is already there). The facade needs no change then. Explicit `A2AInternalErrorException`s
  thrown by user code keep their message. If needed, keep `toJSONRPCErrorResponse` as the opt-in override. The
  kotlinx messages in -32700/-32602 (`:317, 421, 429, 462`) quote the caller's own input and can stay.
- Confidence: Confirmed (repro).

### INT-WIRE-04 [Low] [spec] The A2A `ErrorInfo.reason` is dropped when details carry any `ErrorInfo`, and every `ErrorInfo` claims the A2A domain
Merges the first half of CORE-IP-01, and touches CORE-04.
- Where: `JSONRPCServerTransport.kt:386-394` (`toErrorData`); `a2a-core/.../exceptions/ErrorData.kt:43-44` (`domain`
  fixed); `Exceptions.kt:72` (client-side `reason` derived from the code).
- Problem:
  - `A2AUnsupportedOperationException("nope", details = listOf(ErrorInfo("MY_REASON")))` goes out as -32004 whose only
    `ErrorInfo` is `{reason: MY_REASON, domain: a2a-protocol.org}`. The protocol reason `UNSUPPORTED_OPERATION` is
    gone, and a foreign reason is labelled with the A2A domain. The server's own `SLOW_CONSUMER` eviction error does
    the same (`A2AServerJsonRpcTransportIntegrationTest.kt:451`).
  - On the client, `e.reason` says `UNSUPPORTED_OPERATION` (from the code), while the wire said `MY_REASON` (repro:
    `reason=UNSUPPORTED_OPERATION, details=[ErrorInfo(MY_REASON,a2a-protocol.org,{k=v})]`).
  - Plan §5 says to implement ErrorInfo for A2A errors as a MUST (the TCK enforces it; spec §9.5 says SHOULD).
  - Python always emits a *leading* A2A `ErrorInfo` (`a2a-python src/a2a/utils/error_handlers.py:52-67`), and its client
    reads the first `ErrorInfo` (`client/transports/jsonrpc.py:304-309`). So a Koog server with custom details hands
    Python clients the wrong metadata.
- Direction:
  - Always prepend the A2A `ErrorInfo` when `reason != null`, and append user details after it.
  - Let `ErrorInfo` take `domain` (CORE-04), and put `SLOW_CONSUMER` under a Koog domain.
  - Document that `A2AException.reason` is the code's protocol reason.
- Confidence: Confirmed (repro, and reading of the Python source).

### INT-WIRE-05 [Low] [correctness] A client disconnect without heartbeat is handled as a request error: WARN, stack trace, and a second response
Merges TR-JSONRPC-01 and TR-SERVER-HTTP-03.
- Where: `JSONRPCServerTransport.kt:121-136` (one `try` around producing and delivering the response), `:186-189`, `:358`; `Routes.kt:138-145`.
- Problem: an I/O failure inside `respondStreaming` is caught as if the handler had failed. It is logged at WARN with a
  stack trace as "Non-A2A exception…" and answered with `respond(-32603 "Internal error: Cannot write to channel")` on
  the already-committed SSE response.
- Failure scenario (repro `disconnectMidStream`, Netty and CIO, default `heartbeatPeriod = null`): the client takes the
  first event (`first()`), and the agent keeps emitting. The repro shows:
  - `transportErrorCauses=[io.ktor.util.cio.ChannelWriteException: Cannot write to channel]`;
  - `sends=[SSEServerContent, TextContent, …]`: the second response is attempted;
  - one WARN with the full stack trace per disconnect.

  Every client that stops reading early does this, including `A2AClient` users with `first()`/`takeWhile`/timeouts.
  Nothing escapes the route on either engine, and no work leaks: the handler flow was cancelled, and the task completed.
- Direction: in `handleRequest`, catch only what producing the response throws, and let delivery failures (exceptions
  from `respond`/`respondStreaming`) propagate unchanged. In `respondStreamingOrError`, map only the pre-first-event
  phase to a plain error. Add a disconnect-without-heartbeat test (the repro's shape).
- Confidence: Confirmed (repro on both engines).

### INT-WIRE-06 [Low] [api] The exception a client user sees depends on the call style and on what is in front of the server
Merges TR-CLIENT-HTTP-06, CLIENT-IP-02 and TR-JSONRPC-IP-04.
- Where: `HttpJSONRPCClientTransport.kt:53, 60-70, 77-101`; `A2AClient.kt` KDocs (`@throws A2AException` only);
  `ClientTransport.kt:31-32`.
- Problem: a 401 from an auth plugin in front of the route gives `io.ktor.client.plugins.ClientRequestException` for
  `getTask`, and `SSEClientException("Expected status code 200 but was 401")` for `sendMessageStreaming` (repro
  `non2xx`). Network errors before a stream also arrive as `SSEClientException`. Unary decode errors arrive as
  `JsonConvertException`, mid-stream errors as `SerializationException`/`IllegalArgumentException`, and truncation
  arrives as no error at all. The Koog and Python servers always answer JSON-RPC errors with 200, so typed
  `A2AException`s hold between them. Real deployments put gateways in front, though.
- Direction: after INT-WIRE-01, decode a JSON-RPC body on any status when the content type is JSON. Then wrap the rest
  in one documented transport exception type, or at least list the Ktor types in the `A2AClient`/`ClientTransport`
  KDoc. Mention that a 401/403 is not an `A2AException`.
- Confidence: Confirmed (repro).

### INT-WIRE-07 [Low] [spec] `tenant: ""` travels as a distinct tenant end to end
Merges CLIENT-11 (blank tenant) and TR-JSONRPC-04.
- Where: `A2AClient.kt:248-250`; `JSONRPCServerTransport.kt:122, 143-144`.
- Problem: a card interface with `tenant = ""` makes the client send `"tenant": ""`, and the server sets
  `ctx.tenant = ""`. A card without one gives `null` (repro `emptyTenant`: server tenants `['', null]`). `tenant` is a
  proto3 string without presence, so both mean "no tenant". Storages keyed by `ctx.tenant` then split one tenant in two.
- Direction: treat blank as unset on both sides: `takeIf { it.isNotEmpty() }` in `resolveTenant` and in
  `requestTenant`. Fixing the server alone covers foreign clients as well.
- Confidence: Confirmed (repro).

### INT-WIRE-08 [Medium] [api] HttpClient ownership is undefined, the same way, in all three HTTP users
Merges TR-CLIENT-HTTP-04, CLIENT-05 and the SRV-PUSH ownership repro, and settles CLIENT-IP-01.
- Where: `HttpJSONRPCClientTransport.kt:37-41, 126-128`; `AgentCardResolver.kt:38-58` (no `close`);
  `a2a-server/.../notifications/SimplePushNotificationSender.kt:58, 97-99`; Ktor `HttpClient.kt:1433-1440`
  (`config` shares the engine and `manageEngine`), `:1471-1489`.
- Problem: all three take `baseHttpClient: HttpClient = HttpClient()`, derive `config {}`, and close only the derived
  client, or nothing in the resolver's case.
  - The default engine is never released (TR-CLIENT-HTTP-04, confirmed there).
  - With a caller-supplied client, closing one derivative calls `engine.close()` on the shared engine. That did *not*
    break a sibling client on CIO or OkHttp: after `first.close()`, `second.getTask` and a stream still worked (repro
    `sharedBaseClientClose`). So the harm is the default-engine leak and undocumented semantics, not breakage.
- Direction: one rule for all three, for example: "`httpClient: HttpClient? = null`; when `null`, the class creates and
  closes its own client; a supplied client is borrowed and never closed". Make `UrlAgentCardResolver` `AutoCloseable`.
  Document in `A2AClient.close()` that it closes the transport. This is an API change, so it needs the user's call.
- Confidence: Confirmed (repro for the shared case; TR-CLIENT-HTTP repro for the leak).

### INT-WIRE-09 [Medium] [architecture] The ProtoJSON wire configuration lives in four places, and one of them is the caller's
Confirms CORE-02, and covers CORE-IP-02 and TR-SERVER-HTTP-IP-05.
- Where:
  - `a2a-transport-core-jsonrpc/.../serialization/Serialization.kt:35-39` (`JSONRPCJson`, used by both JSON-RPC
    transports and by the binding-independent card route, `Routes.kt:177`);
  - `SimplePushNotificationSender.kt:48-52` (an identical copy);
  - `AgentCardResolver.kt:49-55` (`Json { ignoreUnknownKeys = true }`, no snake_case normalizer);
  - the `ContentNegotiation` registrations in the client transport and the resolver, which the base client's own
    registration overrides (INT-WIRE-01).
- Problem: Koog↔Koog works today. In the repro every path decodes, the card route's output is read by the resolver, and
  the default-`Json` base client works. But:
  - the snake_case tolerance applies only to JSON-RPC `params`/`result`;
  - the resolver's effective `Json` is whatever the base client registered;
  - a REST binding would have to depend on the JSON-RPC module or copy the config again.
- Direction: one `@InternalA2AApi val A2AJson` and a decode helper that applies the normalizer, both in `a2a-core`. Use
  them in both transports, the card route, the resolver, and the push sender. Drop `ContentNegotiation` from the
  resolver too, and decode `bodyAsText()` with `A2AJson`.
- Confidence: Confirmed (all call sites read; the repro shows the current Koog↔Koog compatibility).

### INT-WIRE-10 [Low] [api] The standalone server serves a card it doesn't check against
Settles TEST-IP-02.
- Where: `HttpJSONRPCServerTransport.kt:85-110` (`start(agentCard = …)`); `A2AServer.kt:351-352` (`protected val agentCard`).
- Problem: the card that clients fetch, which drives client capability checks, interface URL and tenant, is a separate
  argument from the card `A2AServer` validates against. The transport only knows a `RequestHandler`, so it cannot
  default to the server's card. The SUT and the test fixture pass the same object twice. A mismatch fails silently: the
  client sees `streaming=true` while the server answers -32004, or the reverse.
- Direction: let `RequestHandler` (or `A2AServer`) expose its public card, and default `start(agentCard)` to it.
  Alternatively document that both must be the same object.
- Confidence: Confirmed (read).

## Comments and KDoc

- `JSONRPCServerTransport.kt:85-87, 177-178`: the "returns only once the stream is consumed…" and "emitAll cancels it"
  claims are wrong for an early stop at the first element (TR-JSONRPC-02). Through `a2aJsonRpcTransportRoute` they
  happen to hold.
- `JSONRPCServerTransport.kt:88-92`: "an exception thrown here is answered like an error raised by the
  requestHandler". True, but it should say that the message is sent to the client (INT-WIRE-03).
- `ClientTransport.kt:23-33`: no cancellation or completion contract for the streaming flows (INT-WIRE-02).
- `ClientTransport.kt:182-183`: "adding query parameters" can't be done (TR-CLIENT-HTTP-07).
- `HttpJSONRPCClientTransport.kt:35`: "which will be configured internally". The base client is neither configured nor
  closed, and its plugins apply (INT-WIRE-01, INT-WIRE-08).
- `HttpJSONRPCClientTransport.kt:96`: accurate, but this is the trade-off that causes INT-WIRE-02.
- `docs/docs/a2a/a2a-client.md:77-87`: the parameter is `baseHttpClient`, not `httpClient`. The example installs the two
  plugins that interact badly with the transport (`ContentNegotiation`, and `HttpTimeout.requestTimeoutMillis`, the
  latter after INT-WIRE-01). Docs are out of scope; flagged for their owner.
- `Routes.kt:92-98`: the heartbeat KDoc could add that, without a heartbeat, a client that stops reading is only noticed
  on the next event write.

## Open questions

- Should the default `heartbeatPeriod` be non-null (Python's sse-starlette pings every 15 s)? With INT-WIRE-05 fixed
  this is a pure resource question. Today it also decides whether every disconnect logs a WARN.
- Is `A2AException`-only the intended client error surface (INT-WIRE-06)? If yes, the transport must wrap Ktor
  exceptions. If no, the KDocs must list them.
- INT-WIRE-08 is an API change (nullable `httpClient`, `AutoCloseable` resolver). It needs the user's decision.
- I could not verify that the Ktor 3.3.3 JS (browser) engine streams `bodyAsChannel()` incrementally. That is a
  precondition for INT-WIRE-01's own SSE parser on JS.
