# SRV-API: A2AServer facade, StreamDeliveryConfig, AgentExecutor, server exceptions

Commit: d487f7b98. Files: `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/A2AServer.kt`,
`.../server/StreamDeliveryConfig.kt`, `.../server/agent/AgentExecutor.kt`, `.../server/exceptions/Exceptions.kt`;
tests `a2a-server/src/commonTest/kotlin/ai/koog/a2a/server/A2AServer*Test.kt` (briefly).
Upstream checked: A2A spec @ `v1.0.1` (checkout `9fff3e0`), a2a-python @ `28f8a62` (nearest tag `v1.3.0`), a2a-tck @ `104a7b4`.

## Summary

The facade does what it should. Each `RequestHandler` operation checks lifecycle and extensions, validates the request,
and delegates to `TurnManager` or the storages. Error codes match spec §3.3.4 / §3.1.x for capabilities, extended
card, terminal tasks, unknown tasks, and push config CRUD. The file is 1146 lines but only about 390 of them are code:
about 590 are comments, 275 of them the class KDoc alone. So it is "thin" in code and very heavy in prose. Most of
the code is plain delegation. Two parts carry real logic: the response shaping of a turn (`emitTurnEvents`, mapping
`TurnOutcome` to protocol errors), which belongs here, and the CancelTask algorithm, which depends closely on
turn-layer invariants and would sit better in `TurnManager`.

Most important problems:
- `historyLength` is not applied to the `Task` events of a streaming SendMessage for a new task (confirmed by repro;
  the proto says MUST NOT).
- Raw agent exception messages reach clients when no task exists. This contradicts the careful `failureMessage`
  policy.
- The class KDoc is far too long and partly stale: `transportRoutes` doesn't exist, the agent card path is wrong, and
  the auth example uses the wrong error codes and skips the transport's `customizeCallContext`.
- The extension points are uneven. `checkAccepting` mixes the lifecycle check with the extension check and isn't
  `suspend`. `storageIfPushNotificationSupported` and `onSendMessageCommon` are overridable, but overriding them
  desyncs the facade from the turn layer (confirmed for push).

`AgentExecutor` KDoc examples don't compile, and the KDoc leaves out key contract points: scope, cancellation,
back-pressure, and the gate held during `cancel`.

## Findings

### SRV-API-01 [Medium] [spec] `historyLength` is ignored for Task events of a streaming SendMessage of a new task
- Where: `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/A2AServer.kt:536-556` (`emitTurnEvents` emits the
  view's events as is); the limit is applied only to the follow-up snapshot (`turn/TurnManager.kt:451-453`) and to
  the blocking result (`A2AServer.kt:689`).
- Problem: the agent's initial `Task` for a new task, which the server enriches with the user message, is streamed
  with its full history regardless of `SendMessageConfiguration.historyLength`. Proto `SendMessageConfiguration.history_length`
  (spec repo `specification/a2a.proto:150-154` @ v1.0.1): "The server MUST NOT return more messages than the provided
  value". Python applies `apply_history_length` to every `Task` event of the stream
  (a2a-python `src/a2a/server/request_handlers/default_request_handler.py:489-492`).
- Failure scenario: SendStreamingMessage, new task, `historyLength = 0`, agent sends `Task(WORKING)` then COMPLETED →
  first stream event is a `Task` with `history = [userMessage]` (1 message instead of none).
- Direction: project every `Task` event of the requester's stream with `TaskProjection(historyLength)` in
  `emitTurnEvents` (only the requester's view; SubscribeToTask has no history limit).
- Confidence: Confirmed. Repro `SRV-API-repro-history-and-push-hooks.kt.txt`, `testStreamingNewTaskIgnoresHistoryLength`;
  `./gradlew :a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.SrvApiReproTest"`: passes, i.e. history size is 1.
  TCK covers only GetTask and blocking SendMessage history (`tests/compatibility/core_operations/test_task_history.py:133`),
  so this gap is untested.

### SRV-API-02 [Medium] [correctness] Raw agent exception messages are sent to clients for turns without a stored task
- Where: `A2AServer.kt:561-562` (`TurnOutcome.Failed -> throw outcome.cause`); transport
  `a2a-transport/a2a-transport-core-jsonrpc/src/commonMain/kotlin/ai/koog/a2a/transport/jsonrpc/JSONRPCServerTransport.kt:355-360`
  (`A2AInternalErrorException("Internal error: ${e.message}")`).
- Problem: when the agent throws a non-A2A exception and no task exists (new task, or the FAILED update couldn't be
  stored), the facade rethrows the agent's own exception. The transport then puts its message into the JSON-RPC
  error. For an existing task the client instead sees only `failureMessage`, whose KDoc (`A2AServer.kt:976-978`)
  warns "clients see the message, so don't put exception details in it". The two paths disagree. The agent's own
  `CancellationException` (wrapped as `AgentCancellationFailure`, `TurnManager.kt:930`) leaks its message the same
  way.
- Failure scenario: an agent fails with `IllegalStateException("connect to db-prod-3:5432 as svc_user failed")`
  before sending its Task → the client receives `-32603 "Internal error: connect to db-prod-3:5432 as svc_user failed"`.
  The existing test asserts the raw type surfaces (`A2AServerSendMessageTest.kt:258-265`).
- Direction: in `emitTurnEvents`, map `Failed` with a non-A2A cause to a generic `A2AInternalErrorException`
  (the cause is already logged by the monitor, `TurnManager.kt:563-566`). Alternatively, change the transport not to
  echo `e.message`. Python echoes `str(e)` too (`src/a2a/server/routes/jsonrpc_dispatcher.py:186`), so this is a
  Koog policy decision rather than a conformance question.
- Confidence: Confirmed (code path read end to end plus the existing test).

### SRV-API-03 [Medium] [architecture] The CancelTask algorithm lives in the facade but depends on turn-layer invariants
- Where: `A2AServer.kt:783-864`.
- Problem: `onCancelTask` runs the executor, interprets `TurnNotActiveException` as "the running agent ended the
  task", re-reads the task up to three times, cancels and joins the agent job, and publishes the forced CANCELED
  through the `publish` bypass. All of this happens inside `withTaskProcessor`'s gate. Its correctness depends on
  `TurnManager` internals that the facade's comments have to restate (`A2AServer.kt:792-798`, `815`, `830`, `840`):
  gate semantics, processors that close on terminal events, and the bypass not persisting a pending user message.
  `TurnManager`'s own KDoc refers back to `A2AServer.onCancelTask` (`TurnManager.kt:83`). Cancellation semantics are
  thus split across two files, and the facade needs internal API (`publish`, `agentJob`).
- Failure scenario: none today. The risk is maintenance: a change to processor-closing or gate rules in
  `TurnManager` silently breaks the cancel logic in another file.
- Direction: move the algorithm into a `TurnManager.cancelTask(lookup, ctx, executorCancel)` (or similar) that
  returns the final task or throws `A2ATaskNotCancelableException`. The facade keeps only the call to the executor and
  the mapping. That also lets `withTaskProcessor`'s `publish` parameter become private.
- Confidence: Confirmed (design observation from reading both sides).

### SRV-API-04 [Medium] [comments] Class KDoc is ~275 lines, partly stale and misleading; method KDocs duplicate the turn layer
- Where: `A2AServer.kt:75-349`; `onSendMessageCommon` KDoc `A2AServer.kt:415-475`.
- Problem:
  - Stale: `transport.transportRoutes(this, "/a2a")` (`:312`) doesn't exist. The real API is
    `a2aJsonRpcTransportRoute(path, transport)` / `a2aAgentCardRoute(...)` (`Routes.kt:105`, `:169`). The card is
    served at `/a2a/agent-card.json` (`:315`) instead of the well-known path, and `ContentNegotiation` is presented
    as needed only for that.
  - Misleading auth guidance (`:90-171`): a missing or invalid token is reported as `A2AInvalidParamsException`
    (-32602) and missing permissions as `A2AUnsupportedOperationException` (-32004). Spec §3.3.2 lists
    authentication and authorization as their own categories (HTTP 401/403 or a custom JSON-RPC error). The example
    secures only two of the eleven operations, so a copy leaves the rest open. It also does a redundant extra task
    read before `super.onGetTask`. It doesn't mention the transport's `customizeCallContext`
    (`Routes.kt:78-88`, which already shows Ktor `authenticate`), which is the natural place to authenticate and to
    put the principal into `ServerCallContext.state`.
  - The "complete server setup" executor duplicates `AgentExecutor.execute`'s example verbatim.
  - `onSendMessageCommon`'s ~60-line KDoc restates `TurnManager.startTurn`, the History section, and `TurnOutcome`.
    History persistence alone is described in `AgentExecutor.kt:39-45`, `TurnManager.kt:139-147`, and the user-facing
    example comment.
  - "Handles push notifications using [PushNotificationSender]" (`:88`) is wrong: the facade never touches the
    sender, `TurnManager` does.
- Direction: cut the class KDoc to a short responsibility statement, a minimal setup snippet using the real route
  functions, and one paragraph on where to authenticate (`customizeCallContext`) and authorize (scoped storages or
  overriding operations). Move the long examples to the docs. Keep the operation KDocs focused on protocol-visible
  behavior and link to `TurnManager` for the mechanics.
- Confidence: Confirmed (symbols checked with grep).

### SRV-API-05 [Low] [api] `checkAccepting` combines the lifecycle check and the extension check, and can't suspend
- Where: `A2AServer.kt:1040-1060`; the sanctioned override pattern in `A2AServerRequiredExtensionsTest.kt:155-168`.
- Problem: to relax the extension requirement for one operation, the subclass has to skip `super` for that
  operation, which also skips the shutdown/draining check. Only `startTurn` re-checks the lifecycle, so a relaxed
  SubscribeToTask is accepted while draining, and a relaxed read is served after shutdown. The KDoc admits half of
  this (`:1031-1033`). The method is also not `suspend`, although the KDoc invites "add checks", so per-operation
  authorization that needs I/O can't live here. Subclasses then have to override every operation (see 04).
- Direction: make the lifecycle check private and unconditional. Expose a `protected open suspend fun` hook (for
  example `checkRequest(method, ctx)`) that holds the extension check by default.
- Confidence: Confirmed (code and existing test).

### SRV-API-06 [Low] [api] Some overridable helpers desync the facade from the turn layer
- Where: `storageIfPushNotificationSupported` `A2AServer.kt:1083-1093` vs `resolveInlinePushConfig` `:598` and
  `TurnManager`'s own `pushConfigStorage`/dispatcher (`TurnManager.kt:240-245`, `:400`); `onSendMessageCommon` `:477-481`.
- Problem:
  - Overriding `storageIfPushNotificationSupported`, for example to return another storage or to relax the
    capability check, affects only the CRUD operations. Inline configs keep their own check and the turn layer saves
    and dispatches from the constructor's storage. CRUD and inline configs then disagree, or configs are stored where
    dispatch never reads them.
  - `onSendMessageCommon` is `protected open` and exposes internal knobs (`includeTaskSnapshot`, `viewDelivery`). An
    override that drops `viewDelivery` makes a blocking SendMessage evictable, which the design rules out.
- Failure scenario: card has `pushNotifications = false`, and the override returns the storage to enable push →
  `CreateTaskPushNotificationConfig` works, but the inline config of SendMessage is silently dropped.
- Direction: make `storageIfPushNotificationSupported`, `checkStreamingSupport` and `onSendMessageCommon`
  private (or final). The extension points would then be the operations, `checkAccepting`/hook (05),
  `failureMessage`, and `validatePushNotificationConfig`.
- Confidence: Confirmed for push (repro `testOverriddenPushSupportCheckIsNotUsedForInlineConfigs`, same command,
  passes, i.e. 0 configs); Plausible for `onSendMessageCommon` (by reading).

### SRV-API-07 [Low] [api] Inconsistent push configuration isn't detected at construction
- Where: `A2AServer.kt:350-362`, `:598`, `:1083-1093`.
- Problem: push works only if the card declares `pushNotifications` and both `pushConfigStorage` and `pushSender`
  are set. Any other combination fails only at runtime. A card that declares push without storage answers CRUD with
  PushNotificationNotSupported, although the card says it is supported (spec §3.3.4 ties that error to the card), and
  drops inline configs silently. Storage and sender without the card capability are silently unused.
- Direction: `require(...)` (or at least log a warning) in `init` when the card capability and the configured
  storage/sender disagree.
- Confidence: Confirmed (by reading).

### SRV-API-08 [Low] [comments] `AgentExecutor` KDoc: examples don't compile and contract points are missing
- Where: `agent/AgentExecutor.kt:21-160`.
- Problem:
  - Both examples build `Message(role = ..., ...)` without `messageId` (`:82`, `:133`), which is a required
    constructor parameter (`a2a-core/.../model/Message.kt:42`).
  - Missing contract items that agents need:
    - `execute` runs in the server's scope and keeps running after the response.
    - It is cancelled by CancelTask or shutdown, so it must cooperate with cancellation. The fact that an agent
      ignoring cancellation outlives shutdown is only mentioned in `A2AServer.shutdown`.
    - `sendTaskEvent` may suspend on slow readers or be evicted (`StreamDeliveryConfig`).
    - `cancel` runs holding the task's gate, so it must not wait for the turn to end or for a new turn of the same
      task (`TurnManager.kt:715-716`). "This should execute quickly" covers only part of this.
  - "(other than on cancellation)" (`:36`) is ambiguous.
  - "because there is no `final` flag" (`:27`) refers to the removed v0.3 field.
- Direction: fix the examples and add 3-4 short lines on scope, cancellation, back-pressure, and the gate. Drop the
  v0.3 remark.
- Confidence: Confirmed.

### SRV-API-09 [Low] [comments] "Referenced task" means two different things in `onSendMessageCommon`'s KDoc
- Where: `A2AServer.kt:419-430`.
- Problem: "the referenced task is validated", "differs from the referenced task's context id", and "the referenced
  task is in a terminal state" mean the task of `Message.taskId`. In the same paragraph, `loadReferencedTasks` /
  `RequestContext.referencedTasks` mean `Message.referenceTaskIds`. The same wording appears in
  `validatePushNotificationConfig`'s KDoc (`:992`).
- Direction: say "the continued task" (as `TurnManager` does) for `Message.taskId`.
- Confidence: Confirmed.

### SRV-API-10 [Low] [api] Server exceptions: semantics undocumented, public surface wider than needed
- Where: `exceptions/Exceptions.kt:3-26`; `turn/Turn.kt:119-124`; `A2AServer.kt:380-389`.
- Problem:
  - `TaskOperationException` has a behavioral meaning: thrown from `TaskStorage.update`, it makes the turn
    `Rejected`, so the task is marked FAILED and the requester gets -32006 "Agent sent an event that was rejected by
    the server" (`A2AServer.kt:566-569`). Its KDoc only says "an error with task-related operations", so a custom
    storage that wraps I/O failures in it (a natural reading) reports infrastructure errors as invalid agent
    responses.
  - `PushNotificationException` is never thrown or caught by server code (only named in storage `@throws`).
  - None of these are `A2AException`s, so they reach clients as "Internal error: <message>" (see 02).
  - Separately, `protected val turnManager` (`@InternalA2AApi`) exists only for tests in the same module
    (`A2AServerLeakTest.kt:47`, `A2AServerShutdownTest.kt:84-87`, `A2AServerFailureMessageTest.kt:73`). `internal`
    would suffice and keep it off subclasses' binary API.
- Direction: document what throwing each exception from a storage causes. Consider making `turnManager` `internal`.
- Confidence: Confirmed (grep for usages).

### SRV-API-11 [Low] [spec] The extended agent card is served to every caller by default
- Where: `A2AServer.kt:400-413`, param KDoc `:324`.
- Problem: spec §3.1.11 ("The client MUST authenticate") and §13.3 ("Get Extended Agent Card operation MUST require
  authentication") (`docs/specification.md:423`, `:3142` @ v1.0.1). The default implementation returns
  `agentCardExtended` to anyone. Only a code comment says so (`:410`); the `agentCardExtended` param doc says "for
  authenticated requests", which suggests the server enforces it.
- Direction: state in the param KDoc that the server doesn't authenticate and that callers must be authenticated in
  the transport (`customizeCallContext` / Ktor `authenticate`) or with an override.
- Confidence: Confirmed (by reading); intended "no auth by default" design, so only the docs need to change.

### SRV-API-12 [Low] [tests] Facade test gaps and implementation-detail assertions
- Where: `A2AServerCancelTest.kt:423-477`; `A2AServer.kt:485-487`.
- Problem:
  - Four cancel tests assert the exact number of storage reads (2/2/3/4). That pins the current algorithm, and any
    refactor such as 03 breaks them without a behavior change.
  - Empty `parts` → -32602 has no test anywhere (no `parts = emptyList()` in server, transport, or TCK SUT tests).
  - Streaming `historyLength` for a new task is untested (01).
- Direction: replace the read-count tests with behavior assertions (they already check results). Add the two
  missing cases.
- Confidence: Confirmed (grep).

### SRV-API-13 [Nit] [api] `cancel()` and `shutdown()` naming and openness
- Where: `A2AServer.kt:1121`, `:1143`.
- Problem: `cancel(cause)` on a server whose main operation set includes CancelTask (`onCancelTask`) is easy to
  confuse. Both are `public open` without a reason to override, and an override that skips `super` breaks the
  documented guarantees.
- Direction: consider `shutdownNow()` and make both final.
- Confidence: Confirmed.

## Interaction points

### SRV-API-IP-01 With: SRV-TURN / TurnManager.startTurn
- Assumption: `startTurn` re-checks the lifecycle under the registry lock after the slot and gate. That is the only
  guarantee left when a `checkAccepting` override skips `super`. `startTurn` also validates the continued task
  (found/visible, context id, not terminal), saves the inline config only once the turn is admitted, and deletes it
  if no task was created.
- To check: the check really covers every path that starts an agent. If not, a relaxed `checkAccepting` starts agents
  after shutdown.
- Where: `A2AServer.kt:500`, `:1031-1033`; `TurnManager.kt:359-491`.

### SRV-API-IP-02 With: SRV-TURN / Turn.outcome and Turn.events
- Assumption: `Turn.outcome` is completed before `events` completes (`emitTurnEvents` awaits it only after the view
  ends). For `Failed` with an existing task, the FAILED update is in the view, so the facade never throws for it. For
  `Rejected`, that update is excluded from the view. `taskSnapshot` already has the history limit applied.
- To check: ordering in `monitorTurn`/`TaskEventStream.endTurn`. If the view could complete first, `outcome.await()`
  still works, but a `Failed` for an existing task would surface as the raw exception instead of the FAILED task.
- Where: `A2AServer.kt:541-583`; `TurnManager.kt:580-590`; `Turn.kt:49-53`.

### SRV-API-IP-03 With: SRV-TURN / TurnManager.withTaskProcessor, TurnEventProcessor
- Assumption: under the gate no turn starts or ends. A turn's processor throws `TurnNotActiveException` only because
  the agent's terminal event closed it. `publish` persists with the cancel caller's ctx, pushes, and skips the pending
  user message.
- To check: `TurnEventProcessor` closes only on terminal events or turn end, never on other errors. Otherwise
  `onCancelTask` rethrows `TurnNotActiveException` as -32603 (`A2AServer.kt:825`).
- Where: `A2AServer.kt:801-863`; `TurnManager.kt:723-768`.

### SRV-API-IP-04 With: SRV-TURN / SRV-STREAM (ServerShutdownException)
- Assumption: turn views and subscriptions end on shutdown with `ServerShutdownException` (a `CancellationException`),
  which the facade translates in `failOnShutdown`. Eviction instead fails with an `A2AInternalErrorException` directly.
- To check: no other `CancellationException` subtype escapes the views. An untranslated one would reach the transport,
  which rethrows `CancellationException` (`JSONRPCServerTransport.kt:355`) and ends the stream without an error event.
- Where: `A2AServer.kt:525-532`; `TurnManager.kt:901-907`.

### SRV-API-IP-05 With: transport reviewer / JSONRPCServerTransport
- Assumption: the transport waits for the first stream element, so errors thrown before it become plain JSON-RPC
  errors (decision 3). It maps non-A2A exceptions to -32603 and includes `e.message` (see 02).
- To check: error-message policy for non-A2A exceptions.
- Where: `JSONRPCServerTransport.kt:342-370`.

### SRV-API-IP-06 With: SRV-TASKS / TaskStorage
- Assumption: `get(GetTaskRequest)` applies `historyLength` (0 → history omitted) and caller visibility. `list`
  applies the default page size of 50 when `pageSize` is null (the facade validates only 1..100). `update` throws
  `TaskOperationException` only for events that can't be applied, never for I/O (see 10).
- To check: `InMemoryTaskStorage` and the `TaskStorage` KDoc.
- Where: `A2AServer.kt:689-692`, `:733`, `:743-752`.

### SRV-API-IP-07 With: SRV-PUSH / PushNotificationConfigStorage
- Assumption: `save` returns the stored config (the facade returns it as the Create result), `get` returns `null` for
  an unknown id (→ TaskNotFound, which matches spec §3.1.8), and deleting a missing config is not an error.
- Where: `A2AServer.kt:918`, `:930-933`, `:957`.

## Comments and KDoc

- `A2AServer.kt:335-337`: the `streamDelivery` param doc repeats the default values (64, 30 s), which will go stale
  if the defaults change. Link to `StreamDeliveryConfig.Evict` instead.
- `A2AServer.kt:448-464`: "An event rejected as invalid ... is reported the same way ..., also when the agent
  swallowed the failure and produced nothing else" doesn't say that a swallowed rejection followed by other events
  is not reported (`:571-574` checks `isFirstEvent`).
- `A2AServer.kt:684-686`: the `checkNotNull` "Unreachable" message restates the invariant at length; a short message
  is enough.
- `A2AServer.kt:698-705`: odd line wrapping in the `onSendMessageStreaming` KDoc ("for a message to an / existing
  task", "limited to / [historyLength]").
- `StreamDeliveryConfig.kt:34`: "With [capacity] 0, a publisher always waits for every reader" repeats the
  `capacity` property doc (`:21-23`).
- `StreamDeliveryConfig.kt:51-56`: quotes the exact eviction error message, which belongs to the error's definition
  and can go stale; "-32603 with reason `SLOW_CONSUMER`" is enough.
- `Exceptions.kt:3-26`: one-line KDocs restate the class names ("Indicates an error with task-related operations").
  See 10 for what they should say.

## Open questions

- Blocking SendMessage returns when the turn ends even if the task is still WORKING (`A2AServer.kt:645-647`), while
  spec §3.2.2 (`docs/specification.md:446`) says the operation MUST wait for a terminal or interrupted state. Python
  behaves the same way (the queue closes when the agent returns). Is "agent returned = end of turn" the intended
  Koog semantic? If so, the `AgentExecutor.execute` KDoc should tell agents not to return in WORKING.
- Should SRV-API-01 also apply `historyLength` to the follow-up's later `Task` events? Today there are none, since
  the agent's Task events for existing tasks are ignored. The spec text "in the response" doesn't settle whether
  stream events count; Python projects every Task event.
- Who owns the error-message policy for non-A2A exceptions (02): the facade or the transport?
