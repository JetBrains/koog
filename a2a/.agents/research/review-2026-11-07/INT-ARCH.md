# INT-ARCH: architecture of the whole SDK (modules, server structure, public API, comments)

Commit: d487f7b98. Files: every `build.gradle.kts` under `a2a/` (except the TCK clone); all main sources of `a2a-core`,
`a2a-client`, `a2a-server`, `a2a-transport/*`; read for structure, not line by line: `A2AServer.kt`, `turn/*`,
`agent/AgentExecutor.kt`, `tasks/*`, `messages/*`, `notifications/*`, `JSONRPCServerTransport.kt`, `Routes.kt`,
`HttpJSONRPCServerTransport.kt`, `A2AClient.kt`, `AgentCardResolver.kt`, the TCK SUT, `jvmTest/TestAgentExecutor.kt`.
Consumers read only to judge the API: `agents/agents-features/agents-features-a2a-{server,client}/…`,
`examples/simple-examples/…/a2a/*`, `docs/docs/a2a/a2a-koog-integration.md`. All 13 Phase 1 reports read in full.
Paths are relative to `a2a/` unless they start with `agents/`, `examples/` or `docs/`.

Upstream: a2a-python @ `28f8a62` (`v1.3.0-19`, checkout last fetched 2026-11-05; not refreshed, git against other repos
is blocked from the worktree). Spec text: `git show v1.0.1:docs/specification.md` in the spec checkout.

Repro: `INT-ARCH-repro-internal-turn-layer.kt.txt` (a compile check, described there; reverted).

## Summary

The architecture is sound and proportionate, but its surface is wider and its prose heavier than it needs to be.
- **Layering is right.** core (models, binding-neutral SPI) → transports (JSON-RPC envelope, HTTP adapters) → client and
  server (protocol logic). Inside the server, the facade (`A2AServer`) shapes responses, `TurnManager` serializes turns and
  owns the lifecycle, `TaskEventStream` persists and broadcasts per task, and `TurnEventProcessor` validates agent events.
  Storages and the push dispatcher hang off the stream.
- **The amount of code is proportionate.** The facade plus the turn layer is about 1,330 code lines. Python's equivalent
  (`DefaultRequestHandlerV2` + `ActiveTask` + `ActiveTaskRegistry` + `EventQueueV2` + `TaskManager`) is about 2,030 code
  lines, and part of that serves clustering. Nothing needs to be merged or removed for size.
- **The comments are not proportionate.** a2a-server has 1,892 comment lines for 1,964 code lines. In the turn machinery
  the ratio is about 1:1, against about 0.3:1 in Python.

What hurts most:
1. The internal turn layer leaks into the public API through `A2AServer`'s extension surface. Closing it costs nothing
   (confirmed by compiling), and CancelTask's algorithm should move to where its invariants live (INT-ARCH-01).
2. Binding-neutral pieces sit in JSON-RPC modules or are hard-wired to JSON-RPC. A REST binding would have to depend on the
   JSON-RPC modules or copy them (INT-ARCH-02).
3. Agents build every event by hand, and the SUT, the test executors and the examples each re-invent the same helper
   (INT-ARCH-03).
4. `MessageStorage` is agent memory, not protocol. It should leave `A2AServer`/`RequestContext` (INT-ARCH-04).
5. The comments repeat the same rules in five or six places, and several examples are stale or don't compile (INT-ARCH-06).

A prioritized list of structural changes, with benefit and cost, is at the end.

## Interaction point verdicts
| IP | Verdict | Note |
|---|---|---|
| TEST-IP-03 | Broken → INT-ARCH-03 | Confirmed: no event helper exists. `TckAgentExecutor.Events`, `jvmTest/TestAgentExecutor.kt:24-52`, `commonTest/TestEvents.kt:40-82` and both examples each rebuild `Message`/`Task`/`TaskStatusUpdateEvent` with ids and `Clock.System.now()`. Python ships `TaskUpdater` (`src/a2a/server/tasks/task_updater.py:27`). |
| SRV-MSG-IP-04 | Holds (feeds INT-ARCH-04) | The nodes `nodeA2ARespondMessage(saveToStorage)`, `nodeA2AMessageStorageSave/Load/Replace` (`A2AAgentServerNodes.kt:21-106`) and both examples (`SimpleJokeAgentExecutor.kt:44,47,68`, `JokeWriterAgentExecutor.kt:110,167,191`) are the only users. The same file still calls the removed `context.taskStorage` (`:121-176`), so it needs the Phase 5 rewrite anyway. Moving the storage now costs no extra churn. |
| CLIENT-IP-05 | Partly (harm reachable) | `A2AAgentClient` holds `Map<String, A2AClient>` for the feature's lifetime (`A2AAgentClient.kt`). Its nodes take a per-request `ClientCallContext` (`A2AAgentClientNodes.kt:29-33`), including the extended-card node (`:105-118`). The docs build one client and install it (`docs/docs/a2a/a2a-koog-integration.md:343`). An app that reuses its `A2AClient` across users (likely, since construction needs a card fetch) hits CLIENT-02. The feature uses the removed `cachedAgentCard`/`getAuthenticatedExtendedAgentCard`/`Request(data=)`, so this is judged by intent, not by a compile. |
| TR-SERVER-HTTP-IP-06 | Holds (stale) → INT-ARCH-06 | `A2AServer.kt:291-320` builds `HttpJSONRPCServerTransport(a2aServer)` for a route, calls the nonexistent `transport.transportRoutes(this, "/a2a")`, and serves the card at `/a2a/agent-card.json` through `ContentNegotiation`. That card uses the default `Json`, which emits nulls, and gets no caching headers. The correct calls are `a2aJsonRpcTransportRoute(path, JSONRPCServerTransport(server))` and `a2aAgentCardRoute(AGENT_CARD_WELL_KNOWN_PATH, card)` (`Routes.kt:105,169`). Merges SRV-API-04 (first bullet). |

## Reconciliation of the Phase 1 architecture findings

| Finding | Verdict | Note |
|---|---|---|
| SRV-API-03 (cancel algorithm in the facade) | Agree, do it with INT-ARCH-01 | Python puts the same algorithm in the turn layer: the handler only routes (`default_request_handler_v2.py:279-326`), and `ActiveTask.cancel` (`agent_execution/active_task.py:883`) does the work. In Koog the `withTaskProcessor` block takes a `publish` callback that runs under the gate. That is exactly what TurnManager's own design rule (`TurnManager.kt:191-197`) says to avoid. |
| SRV-TURN-03 (TurnManager/Turn public) | Agree, confirmed cheap | Making `TurnManager`/`Turn` `internal` and `turnManager` `internal` compiles: a2a-server main and tests and the TCK SUT (repro, attempt 2). These are the only three `@InternalA2AApi` declarations in the SDK. |
| SRV-TURN-04 (TurnManager has four responsibilities) | Partly | Cheap part, do it: move the gate into `StreamEntry` (merges SRV-STREAM-03), so the per-task registry entry owns stream + gate + ref count. Defer the `ServerLifecycle` extraction. Moving cancel in (SRV-API-03) adds about 50 lines to TurnManager, so do the split only if the file keeps growing. The real fix for its 120-line KDoc is INT-ARCH-06, not a class split. |
| SRV-TURN-06 (`RequestContext`/`IdGenerator` in `turn`) | Agree | Move `RequestContext` and `TurnEventProcessor` to `server.agent`, next to `AgentExecutor`, which is their only reason to be public. Move `IdGenerator` to `server`. Then `turn` holds only internal machinery and can be `internal` as a package. The package was already renamed since 0.5.0, so the move breaks nothing extra. |
| SRV-STREAM-03 (`processorGate` on the stream) | Agree | See SRV-TURN-04. |
| SRV-MSG-03 (should MessageStorage be in the SDK?) | Answer: not in `A2AServer`/`RequestContext` | See INT-ARCH-04. |
| SRV-TASKS-01 (event folding per storage) | Agree, top priority among the SPIs | See INT-ARCH-05. |
| CORE-02 (ProtoJSON config outside core) | Agree, extend | Also the binding-neutral card route and the server pipeline, see INT-ARCH-02. |
| TEST-01 (fixture-specific "compliance" suite) | Agree, low priority | It is an interop suite. Rename it, make the extended card an abstract member, and make `a2a-test` a JVM test-fixture module (TEST-07). Don't turn it into a reusable conformance kit: the TCK is that. |
| TR-SERVER-HTTP-05 (standalone server subclasses the protocol transport) | Agree, low priority | Composition (`startA2AJsonRpcServer(transport, host, port, configure: Application.() -> Unit, …)`) also fixes CORS (TR-SERVER-HTTP-02) and standalone auth. It is an API change of a 0.5.0 class, so the user must decide. |
| CLIENT-02 (extended card mutates client-wide state) | Partly | Spec §3.1.11 asks clients to replace the cached card "for the duration of their authenticated session" (`docs/specification.md:425` @ v1.0.1), so replacing is right. What's missing is the session boundary. Direction: document "one `A2AClient` per authenticated session", keep the public card's `extendedAgentCard` flag for the check (CLIENT-03), and pin the tenant to the interface the transport uses (CLIENT-01). With those, `_card` can be `private` (CLIENT-06). |

## Findings

### INT-ARCH-01 [Medium] [architecture] The turn layer leaks through `A2AServer`'s extension surface; close it and give subclasses one hook
- Merges SRV-TURN-03, SRV-API-03, SRV-API-05, SRV-API-06, and the `turnManager` part of SRV-API-10. Confirms SRV-STREAM-03.
- Where: `a2a-server/.../A2AServer.kt:380-389` (`@InternalA2AApi protected val turnManager`), `:477` (`protected open
  onSendMessageCommon`), `:1041` (`checkAccepting`), `:1068` (`checkStreamingSupport`), `:1083`
  (`storageIfPushNotificationSupported`), `:783-864` (cancel). Also `turn/TurnManager.kt:180-181`, `:723-768`
  (`withTaskProcessor` with `publish`), and `turn/Turn.kt:31-32`.
- Problem: `A2AServer` is an open class, and its extension points fall into three kinds:
  - Needed: the eleven operations (for authorization), `failureMessage`, `validatePushNotificationConfig`, and a
    per-request check.
  - Accidental: `turnManager`, which drags `TurnManager`/`Turn` into the public API. Also `onSendMessageCommon`, whose only
    overrider is a test that adds a collector delay (`A2AServerStreamDeliveryTest.kt:64-70`; repro attempt 1).
    Also `storageIfPushNotificationSupported`/`checkStreamingSupport`: overriding them desyncs the facade from the turn
    layer, as SRV-API-06 confirmed.
  - Mis-shaped: `checkAccepting`, which mixes the lifecycle check with the extension check and can't suspend
    (SRV-API-05).

  Meanwhile the cancel algorithm sits in the facade but depends on gate semantics, on processors closing at terminal
  events, and on the bypass `publish`. The facade comments have to restate all of these (`A2AServer.kt:792-798, 815, 830,
  840`). Python keeps it in the turn layer (`active_task.py:883`).
- Failure scenario: today, nothing breaks; the harm is in maintenance and API. A subclass that uses `turnManager.startTurn`
  can't call `Turn.cancelEvents()` (internal), so one uncollected view stalls the task (SRV-TURN-03). Any change to gate
  or close rules must be mirrored in another file. Every accidental hook is binary API of a 1.0 class.
- Direction:
  1. Make `TurnManager`/`Turn` `internal` and `turnManager` `internal`/`private`, and drop the three `@InternalA2AApi`
     uses. Confirmed to compile.
  2. Move the cancel algorithm into `TurnManager.cancelTask(lookup, ctx, executorCancel): Task`, so `publish` and `agentJob`
     stay inside.
  3. Make `onSendMessageCommon`, `checkStreamingSupport` and `storageIfPushNotificationSupported` private. Give the test
     a slow collector some other way, e.g. by overriding `onSendMessageStreaming`.
  4. Replace `checkAccepting` with a private, unconditional lifecycle check plus one `protected open suspend fun
     checkRequest(method: A2AMethod, ctx)` that holds the extension check by default.

  The remaining extension surface is then: operations, `checkRequest`, `failureMessage`, `validatePushNotificationConfig`,
  plus the SPIs.
- Confidence: Confirmed (usage search: `rg TurnManager|turnManager` finds only a2a-server tests; compile repro).

### INT-ARCH-02 [Medium] [architecture] Binding-neutral pieces live in the JSON-RPC modules or are hard-wired to JSON-RPC; a second binding would duplicate them
- Merges CORE-02, CORE-12, CLIENT-08, TR-SERVER-HTTP-IP-05, and the binding half of CLIENT-01. Relates to TEST-IP-02.
- Where:
  - ProtoJSON settings: `a2a-transport-core-jsonrpc/.../serialization/Serialization.kt:35` (`JSONRPCJson`), copied as
    `a2a-server/.../SimplePushNotificationSender.kt:48` and as `a2a-client/.../AgentCardResolver.kt:50-54` (a different
    config). The snake_case normalizer is `internal` to the JSON-RPC module.
  - The agent card route, which is the same for every binding: `a2a-transport-server-jsonrpc-http/.../Routes.kt:169`
    (encodes with `JSONRPCJson`, `:177`).
  - The server request pipeline in `JSONRPCServerTransport.handleRequest` (`:94-136`): tenant into context, then
    `customizeCallContext`, then version check (decision 2), then the "await the first element before committing"
    streaming rule (decision 3, `respondStreamingOrError` `:161`). None of these are JSON-RPC specific.
  - Client: `A2AClient.resolveTenant` picks "the first `TransportProtocol.JSONRPC` interface" (`A2AClient.kt:247-250`,
    with a TODO), although `A2AClient` is the binding-neutral layer over `ClientTransport`.
- Problem: core's SPI (`RequestHandler`, `ClientTransport`, call contexts) is binding-neutral, and CORE confirmed that.
  The glue around it is not:
  - an HTTP+JSON server module would depend on the JSON-RPC modules for the `Json`, the card route and the pipeline, or
    copy them (three copies of the `Json` exist already);
  - an HTTP+JSON client through `A2AClient` would send the JSON-RPC interface's tenant.
  - The decision-3 contract ("fail the flow before the first element; the transport waits for it") is stated nowhere on
    `RequestHandler` (CORE-12). A second binding's author has only the JSON-RPC class as documentation.
- Failure scenario: a REST transport is added. Either `a2a-transport-server-rest-http` depends on
  `a2a-transport-core-jsonrpc` (for `JSONRPCJson`, `a2aAgentCardRoute`), or the version policy, the tenant/customizer
  order and the pre-stream handling are reimplemented and drift. The first drift already exists: snake_case cards are
  accepted on the JSON-RPC path and rejected by `AgentCardResolver` (CORE-02).
- Direction:
  - Now, cheap: one `A2AJson` plus the normalizer in `a2a-core.serialization`, used by both transports, the resolver
    and the push sender.
  - Now, cheap: the contract lines on `RequestHandler` (CORE-12).
  - When the second binding starts: move the pipeline steps into small `@InternalA2AApi` helpers in core (version check,
    first-element await). Move `a2aAgentCardRoute` to a binding-neutral Ktor server module, or into the server-http
    module renamed to drop "jsonrpc". Have `A2AClient` take the `AgentInterface` it talks to (CLIENT-01).
  - Optionally serve `requestHandler`'s card by default instead of a second `agentCard` argument (TEST-IP-02).
- Confidence: Confirmed (read; `rg JSONRPCJson` call sites).

### INT-ARCH-03 [Medium] [api] Writing an agent means building every event by hand; the SDK has no event helper (TEST-IP-03)
- Where: `TurnEventProcessor` (`turn/TurnEventProcessor.kt:103,139`) takes raw `Message`/`TaskEvent`. The hand-rolled
  copies are: `test-tck/.../TckAgentExecutor.kt:173-215` (inner class `Events`), `a2a-server/src/jvmTest/.../TestAgentExecutor.kt:24-52`,
  `a2a-server/src/commonTest/.../TestEvents.kt:40-82`, `examples/.../advancedjoke/JokeWriterAgentExecutor.kt:153-191`, and
  the `AgentExecutor` KDoc examples, which don't compile (SRV-API-08).
- Problem: the processor already knows `taskId` and `contextId` (`TurnEventProcessor.kt:53-54`). Even so, every agent
  repeats them in each `Task`, `TaskStatusUpdateEvent`, `TaskArtifactUpdateEvent` and agent `Message`, plus a
  `messageId` and a timestamp. The cost is not only boilerplate:
  - The server stamps no timestamp on agent events (SRV-TASKS-IP-05), so ListTasks' MUST ordering by update time
    silently degrades to id order for agents that forget `timestamp`.
  - The `AgentExecutor` KDoc examples already forget the required `messageId`.

  Python's reference SUT and samples are written against `TaskUpdater` (`task_updater.py:27`: `start_work`, `complete`,
  `requires_input`, `add_artifact`, `new_agent_message`).
- Failure scenario: an agent author writes `TaskStatusUpdateEvent(taskId, contextId, TaskStatus(TASK_STATE_COMPLETED))`
  without a timestamp. ListTasks then orders that task by id.
- Direction: add about 60 lines of extension functions on `TurnEventProcessor` in `server.agent`:
  - `createTask(state = SUBMITTED)`;
  - `updateStatus(state, message: Message? = null)`;
  - `addArtifact(parts, artifactId, append, lastChunk)`;
  - `agentMessage(parts)` / `agentMessage(text)`.

  They fill ids and `Clock.System.now()`. Use them in the SUT, the test executors, the KDoc and the examples. Keep the raw
  `send*` methods. This is new public API, so ask the user. It is also the cheapest fix for SRV-TASKS-IP-05.
- Confidence: Confirmed (read all copies).

### INT-ARCH-04 [Low] [architecture] `MessageStorage` is agent memory; take it out of `A2AServer` and `RequestContext` (resolves SRV-MSG-03)
- Merges SRV-MSG-03; context for SRV-MSG-01/02/04.
- Where: `A2AServer.kt:355` (parameter), `:622-636` (its only use: wrapping into `ContextMessageStorage`),
  `turn/RequestContext.kt:31`, `messages/*`; consumers `A2AAgentServerNodes.kt:21-106` and the two examples.
- Problem: the server never reads or writes it (SRV-MSG confirmed). It isn't an A2A concept. Python has nothing like it
  (`rg -i message_?stor src/a2a/server` finds nothing, and Python's `RequestContext` has no storage,
  `agent_execution/context.py:30-70`). Keeping it in the server API costs four things:
  - a constructor parameter on an open class, with a silent, unscoped, unbounded default;
  - a field on `RequestContext<CancelTaskRequest>`, too;
  - a parallel history next to `Task.history` that the server *does* keep (decision 8). The advanced example already
    branches "task exists → status update, else message storage" (`JokeWriterAgentExecutor.kt:149-168`);
  - the impression that the server manages conversation memory, which is the root of SRV-MSG-01/02/04.

  It earns its place only for message-only agents. That is an agent-framework concern, and the only framework-level
  consumer is the Koog feature.
- Direction: SRV-MSG-03 option (b). Remove `messageStorage` from `A2AServer` and `RequestContext`. Keep
  `MessageStorage`/`InMemoryMessageStorage`/`ContextMessageStorage` either as an optional helper the executor binds itself
  (`ContextMessageStorage(context.contextId, context.callContext, storage)`), or move them to
  `agents-features-a2a-server`, whose `Config` would take the storage. The second option is cleaner, because then the
  A2A SDK has no non-protocol storage at all. Fix SRV-MSG-01 independently, by putting the stamped user message into
  `params`, since that also matters to agents that don't use the storage. Decision 12 says `ContextMessageStorage` stays,
  not who owns it, so this is not a challenge to it.
- Cost: low now. The consumers need the Phase 5 rewrite anyway (see SRV-MSG-IP-04).
- Confidence: Confirmed (usage search); the "where should it live" part is a judgement.

### INT-ARCH-05 [Medium] [architecture] The `TaskStorage` SPI puts protocol rules into every implementation; move them into one public pure function and trim the SPI
- Confirms and merges SRV-TASKS-01, SRV-TASKS-04 (challenges decision 12 on `getAll`/`deleteAll` and the
  projection overload), and SRV-TASKS-05.
- Where: `tasks/TaskStorage.kt:59-104`, `tasks/TaskHistory.kt:12,21` (`internal`), `tasks/InMemoryTaskStorage.kt:78-136`.
- Problem: `update(event)` makes each storage implement the history rule of decision 8, the status-message move, the
  artifact append and the metadata merge. The only implementation of those rules is `internal`, so a third-party storage
  re-derives them from one KDoc sentence. The in-memory storage also has unstated rules that differ from Python
  (SRV-TASKS-02). Python keeps the store a dumb whole-task CRUD (`tasks/task_store.py:14-32`), with the folding once in
  `TaskManager`. The SPI also carries `getAll`/`deleteAll` (unscoped, never called by the server) and a general
  projection overload that is only ever used as `STATUS_ONLY`. For a security-relevant SPI that is the wrong direction:
  wider and partly unscoped.
- Failure scenario: SRV-TASKS-01's example. A DB storage implements "replaces the status" literally, and GetTask history
  then differs between storages.
- Direction:
  - Keep `update(event)` (decided), but add a public `Task.apply(event: TaskEvent): Task` next to `Task.project`, and
    state the contract as "the stored task equals `task.apply(event)` up to allowed trimming". In-memory uses it too.
  - Drop `getAll`/`deleteAll` from the interface; keep them on `InMemoryTaskStorage`.
  - Replace `get(taskId, TaskProjection, ctx)` with `getStatus(taskId, ctx)` (default implementation via `get`).

  Benefit: a custom storage becomes read-modify-write in about 10 lines, with the protocol rules in one place. Cost: an
  SPI change before release, with tests already in place.
- Confidence: Confirmed (read; grep for call sites per SRV-TASKS).

### INT-ARCH-06 [Low] [comments] Comments: about as many lines as code, the same rules in five or six places, stale and non-compiling examples
- Merges the comment parts of SRV-API-04, SRV-API-08, SRV-TURN-04/05, SRV-STREAM-07, CORE-11, and TR-SERVER-HTTP-IP-06.
- Where, by volume (comment lines / code lines, counted by a line-prefix script over main sources):

  | Scope | Comment lines | Code lines |
  |---|---|---|
  | `a2a-server` | 1,892 | 1,964 |
  | `A2AServer.kt` | 584 | 467 |
  | `TurnManager.kt` | 406 | 471 |
  | `AgentExecutor.kt` | 135 | 23 |
  | `StreamDeliveryConfig.kt` | 49 | 20 |
  | `a2a-core` | 988 | 1,203 |
  | `a2a-transport-core-jsonrpc` | 213 | 689 |

  `a2a-transport-core-jsonrpc` is the right density. Python's equivalent server files: 627 comment lines for 2,027 code
  lines (`ast`-based count).
- Problems, worst first:
  1. **The same rules in many places.** The user-message history rule appears in `AgentExecutor.kt:39-45`,
     `TurnManager.kt:141-150`, `TaskEventStream.kt:85-95`, `TurnEventProcessor.kt:125-133`, `A2AServer.kt:415-475`
     (`onSendMessageCommon`) and `RequestContext.kt:18-21`. The delivery and eviction rules appear in
     `StreamDeliveryConfig.kt`, `TaskEventStream.kt:60-77`, `TurnManager.kt:127-139`, `Turn.kt:55-66`,
     `A2AServer.kt:335-337` and `:448-463`. The shutdown rules appear in `TurnManager.kt:103-125`, `:771-789`, and
     `A2AServer.shutdown/cancel`. The copies have already drifted (SRV-TURN-01, SRV-STREAM-01).
  2. **Examples that are wrong.**
     - The `A2AServer` class KDoc (275 lines) uses a nonexistent API and the wrong card path (TR-SERVER-HTTP-IP-06). Its
       auth example uses wrong error codes and the wrong hook (SRV-API-04).
     - Both `AgentExecutor` examples miss the required `messageId` (SRV-API-08).
     - `ServerCallContext`'s example doesn't type-check and points to the wrong hook (CORE-11).
     - The `ClientCallContext` KDoc promises query parameters that the transport can't add (TR-CLIENT-HTTP-07).
  3. **Statements about the code that are false.** These are the locking/IO claims (SRV-TURN-05), "every operation runs
     under the mutex" (SRV-STREAM), the `emitAll` cancellation comment (TR-JSONRPC-02), and the stale "according to A2A
     TCK" rationales (TR-JSONRPC).
  4. **Prose where there should be none:**
     - internal-constructor parameters documented on public classes (`TurnEventProcessor.kt:41-49`);
     - JSON-schema "Examples:"/"Best practices" blocks copied into model KDoc (`AgentCard.kt:14-34`);
     - version-pinned remarks ("Ktor 3.3.3 on Netty", `Routes.kt:95-96`);
     - default values repeated in parameter docs (`A2AServer.kt:335-337`).

  The good news: there is no history narration and no decision ids in main sources. Grep finds one legitimate TODO per
  module.
- Direction:
  - One normative place per rule: public behavior on `A2AServer`/`AgentExecutor`/`StreamDeliveryConfig`, and lock order
    and invariants only on `TurnManager`/`TaskEventStream`. Everything else links.
  - Cut the `A2AServer` class KDoc to a responsibility paragraph, one correct setup snippet (route functions), and one
    paragraph on where to authenticate (`customizeCallContext`) and authorize (storages or `checkRequest`). Move the long
    examples to `docs/`.
  - Make KDoc examples compile, e.g. via Knit as the docs already do, or keep them to two or three lines.
- Confidence: Confirmed (counts by script; the individual items were confirmed by the Phase 1 reviewers and spot-checked).

### INT-ARCH-07 [Low] [architecture] Module dependency and visibility hygiene
- Merges CORE-08, CORE-09, TR-JSONRPC-07, TR-CLIENT-HTTP-08, TEST-07.
- Where and what:
  - `a2a-core/build.gradle.kts:22`: `agents-utils` dependency for a misplaced test only (CORE-08). It is the only thing
    that ties core to Koog.
  - `a2a-server/build.gradle.kts:17-19`: `api(ktor.client.core)` is needed only by the bundled
    `SimplePushNotificationSender`, and `api(ktor.client.content.negotiation)` plus `api(ktor.serialization.kotlinx.json)`
    are unused (no import in `a2a-server` main). Every server user gets the Ktor client as API. If the sender keeps the
    Ktor client, make the dependency `implementation`, apart from `ktor.client.core`, which its constructor exposes.
  - The client transport has the same unused-`api` pattern (TR-CLIENT-HTTP-08).
  - `@InternalA2AApi` is used for exactly three declarations, the turn layer, which INT-ARCH-01 makes `internal`. Meanwhile
    the genuinely internal-but-public things are plain public without KDoc:
    - the two generic serializer frameworks and nine serializer objects in core (CORE-09);
    - `JSONRPCMessage`/`JSONRPCNotification`/`JSONRPCMessageSerializer` (TR-JSONRPC-07);
    - the protected parse helpers of `JSONRPCServerTransport` (TR-JSONRPC-06).

    Apply the annotation where `internal` is impossible, and make the rest `internal`.
  - Five `@OptIn(InternalA2AApi::class)` opt into nothing: `InMemoryTaskStorage.kt:33`,
    `InMemoryMessageStorage.kt:14`, `InMemoryPushNotificationConfigStorage.kt:17`, `HttpJSONRPCServerTransport.kt:46`,
    and `JSONRPCServerTransport.kt:196`.
  - `a2a-test` is a KMP module with a JS stub for one JVM fixture class (TEST-07).
- Direction: as listed. Each item is small, and together they make the module graph match `a2a/CLAUDE.md` (core:
  stdlib and serialization only).
- Confidence: Confirmed (build files; `rg` for imports and annotation uses).

### INT-ARCH-08 [Nit] [api] Naming and type consistency across modules
- `JSONRPC` vs `JsonRpc` within one module: `JSONRPCServerTransport`, `HttpJSONRPCServerTransport`, `JSONRPCJson`, but
  `a2aJsonRpcTransportRoute` (`Routes.kt:105`). Kotlin style is `JsonRpc`. These are 0.5.0 names, so renaming is a
  break; at least don't add new `JSONRPC*` names.
- Exceptions: core has a sealed `A2A*Exception` hierarchy without `cause` (CORE-07). Server has five unprefixed
  `Exception`s with `cause` that aren't `A2AException`s (`server/exceptions/Exceptions.kt`). Two of them have protocol
  meaning: `TaskOperationException` → turn `Rejected` → -32006, and `TurnNotActiveException`, which `onCancelTask` catches.
  `PushNotificationException` is never thrown (SRV-API-10).
- The method name `SendMessageStreaming` everywhere vs the wire name `SendStreamingMessage` (CORE-14).
- The agent card is passed twice, to `A2AServer` and to the transport's `start`/route, with nothing tying them together
  (TEST-IP-02).
- `AgentExecutor.cancel` defaults to throwing NotCancelable (`AgentExecutor.kt:155-160`), although the server already
  has a forced-cancel fallback for an executor that returns normally (`A2AServer.kt:827-850`). A `{}` default would make
  every agent cancelable through the server's own algorithm. Optional: Python leaves `cancel` abstract.
- Confidence: Confirmed (read).

## Structural changes, prioritized

| # | Change | Benefit | Cost |
|---|---|---|---|
| 1 | Close the turn layer: `internal` TurnManager/Turn; cancel algorithm into `TurnManager.cancelTask`; private `onSendMessageCommon`/`checkStreamingSupport`/`storageIfPushNotificationSupported`; `checkRequest` hook + unconditional lifecycle check (INT-ARCH-01) | Public server API shrinks to operations + 3 hooks + SPIs; cancel invariants in one file; no `@InternalA2AApi` needed; desync hazards gone | Low: compiles today (repro); one test reworked; cancel move about half a day with existing cancel tests (drop the read-count ones, SRV-TESTS-05) |
| 2 | `Task.apply(event)` public + contract by it; drop `getAll`/`deleteAll`/projection overload from `TaskStorage` (INT-ARCH-05) | Protocol rules once; custom storages trivial and consistent; smaller, fully scoped SPI | Low-medium: SPI change pre-release; challenges decision 12 for the two service methods |
| 3 | Single `A2AJson` + normalizer in core; contract lines on `RequestHandler` (INT-ARCH-02, first step) | Removes three diverging configs; fixes the snake_case card asymmetry; REST can start without depending on JSON-RPC | Low |
| 4 | Event helpers on `TurnEventProcessor` in `server.agent`; move `RequestContext`/`TurnEventProcessor`/`IdGenerator` out of `turn` (INT-ARCH-03, SRV-TURN-06) | Agents about 3x shorter; timestamps always set (ListTasks ordering); KDoc examples become short and correct | Low: about 60 lines + tests; package move is a break already being taken |
| 5 | `MessageStorage` out of `A2AServer`/`RequestContext`, into the Koog feature or an executor-bound helper (INT-ARCH-04) | Server API is protocol-only; ends the "who writes history" confusion; the per-context race becomes the feature's documented concern | Low now (consumers are rewritten in Phase 5 anyway); needs the user's call |
| 6 | KDoc consolidation: one normative place per rule; cut `A2AServer`/`TurnManager`/`AgentExecutor` class KDocs; compile-checked examples (INT-ARCH-06) | About 1,000 fewer comment lines in a2a-server; no more drift between copies | Medium effort, no risk |
| 7 | Gate into `StreamEntry` (SRV-STREAM-03); defer `ServerLifecycle` split (SRV-TURN-04) | Stream is purely persist+broadcast again; lock docs decouple | Low |
| 8 | Dependency/visibility hygiene (INT-ARCH-07) | Core free of Koog; fewer accidental public types | Low |
| 9 | When the second binding starts: shared server pipeline helpers, binding-neutral card route module, `A2AClient(…, interface)` (INT-ARCH-02 rest, CLIENT-01) | No duplication across bindings; correct tenant per interface | Medium; not needed before REST |
| 10 | Standalone HTTP server by composition with `configure` hook (TR-SERVER-HTTP-05); `a2a-test` renamed + JVM-only (TEST-01/07) | Works with customized transports; CORS/auth configurable; honest test module | Low-medium; API change to a 0.5.0 class |

I would not merge `TaskEventStream` into `TurnManager`, or `TurnEventProcessor` into the stream. Each has a single
lock-scoped job, and the Phase 1 reviewers found the per-class reasoning sound.

## Interaction points

### INT-ARCH-IP-01 With: SRV-TESTS (tests pinning the facade/turn split)
- Assumption: change 1 (cancel into TurnManager) and change 2 (storage SPI) are mostly test-neutral. That is true only if
  the read-count tests (`A2AServerCancelTest.kt:422-476`) and the exact storage call logs
  (`A2AServerStorageContextTest.kt:157,199`) are relaxed first (SRV-TESTS-05), and if the turn-layer duplicates
  (SRV-TESTS-01) are dropped instead of ported.

### INT-ARCH-IP-02 With: Phase 5 owners (`agents-features-a2a-*`, examples, docs)
- Assumption: these consumers are rewritten after the SDK API settles. Changes 1, 4 and 5 change what they import
  (`ai.koog.a2a.server.turn.RequestContext` → `server.agent`, `context.messageStorage` → feature config). The client
  feature also needs the "one client per authenticated session" rule from CLIENT-02 in its KDoc, because its nodes pass
  per-request credentials.

## Comments and KDoc
Covered as a whole by INT-ARCH-06. Additions that no Phase 1 report lists:
- `agents/agents-features/agents-features-a2a-server/.../A2AAgentServer.kt:25-33`: "Interact with message and task
  storage", "Manage the A2A turn lifecycle". Agents get no task storage (decision 12) and don't manage the turn.
- `agents/agents-features/agents-features-a2a-client/.../A2AAgentClientNodes.kt:25`: `callContext` is documented as
  `io.ktor.server.application.CallContext`, but it is a `ClientCallContext`.
- `a2a-server/.../A2AServer.kt:377-379`: "exposed to subclasses via opt-in". Goes away with INT-ARCH-01.

## Open questions
- Is subclassing `A2AServer` meant to support custom turn handling (calling `startTurn` directly)? If not, INT-ARCH-01
  can proceed as described. If yes, a small designed hook is needed instead of the turn layer.
- Should `MessageStorage` remain part of the A2A SDK at all (INT-ARCH-04: move it to the Koog feature), or stay as an
  optional executor-side helper in `a2a-server`?
- Are new agent-facing helpers (INT-ARCH-03) wanted in 1.0, or deferred like the client factory (decision 4)?
- Renames that break 0.5.0 API (`JSONRPC*` → `JsonRpc*`, `HttpJSONRPCServerTransport` by composition): take them now with
  the other 1.0 breaks, or never?
