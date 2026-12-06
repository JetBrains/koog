# SRV-TURN: a2a-server turn layer (TurnManager, Turn, RequestContext, IdGenerator)

Commit: d487f7b98. Files: `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/turn/TurnManager.kt`, `Turn.kt`,
`RequestContext.kt`, `IdGenerator.kt` (tests: `turn/TurnManagerTest.kt`, `turn/TurnTestFixtures.kt`). Paths below are
relative to `a2a/` unless they start with `agents/`.

## Summary

The turn layer is careful and mostly correct. Per task, a fair keyed mutex (the "turn slot") runs turns one after
another. A per-task gate makes turn start, turn end, and `withTaskProcessor` (CancelTask) blocks happen one at a time.
A ref-counted registry holds the `TaskEventStream`s. A `shutdownSignal` job ends the views and subscriptions without
taking any lock, and an admitted-turn counter drives the graceful drain. I traced the lock order (slot → gate →
registry | stream, processor lock between gate and stream) through every path, and it matches the KDoc. I found no
deadlock in supported use. Cancellation while waiting for the slot, the gate, or the registry is cleaned up correctly,
and the ATOMIC monitor makes sure a turn admitted just before shutdown still ends.

Two confirmed problems. On shutdown, the monitor ends the turn without waiting for the cancelled agent, so `Turn.join()`
and the shutdown KDoc are wrong, and the agent's cleanup sends race `processor.close()` (01). If `startTurn` throws
after it has launched the agent, the agent keeps running with no `Turn` and no handle for CancelTask (02).

On API and architecture: `TurnManager`/`Turn` are public (`@InternalA2AApi`) and handed to `A2AServer` subclasses
through a protected property, but the members a subclass would need are `internal` (03). The class is a ~960-line
file whose KDoc covers four concerns (turns, the stream registry, lifecycle/drain, push), in places inaccurately (04,
05). The user-facing `RequestContext` and `IdGenerator` sit in the internal-flavoured `turn` package (06).

## Findings

### SRV-TURN-01 [Low] [correctness] On shutdown a turn "ends" before its cancelled agent stops; `Turn.join()` and KDoc claim otherwise
- Where: `a2a-server/.../turn/TurnManager.kt:554-560` (`agentJob.await()` in the monitor), `:576-580` (comment "the
  agent job has completed, so no supported send is in flight"), `:829` ("Running turns end once their cancelled agents
  stop"), `a2a-server/.../turn/Turn.kt:75-81` (`join`: "the agent job completed").
- Problem: `shutdown()` cancels the supervisor, so the monitor and the agent job are cancelled together. The monitor's
  `agentJob.await()` is cancellable, so it throws the monitor's own `CancellationException` right away. It does not
  wait for the agent to finish being cancelled. The monitor then closes the processor, ends the turn, releases the
  stream (possibly dropping it from the registry), unlocks the slot, and completes `Turn.join()`, all while the agent
  is still running its `finally` blocks.
- Failure scenario: the agent has `finally { withContext(NonCancellable) { processor.sendTaskEvent(...) } }` to record
  a final status. After `shutdown()`, `turn.join()` returns while `agentJob.isCompleted == false`. The cleanup send
  fails with `TurnNotActiveException`, depending on timing. If the agent was already inside a send (past the `isOpen`
  check, waiting for a slow storage), the event is persisted after the turn has ended, through a stream instance the
  registry may already have dropped.
- Harm is limited because the server is shut down (no new turns or subscriptions). What is wrong are the guarantees
  stated in three places, and the agent cleanup behaves non-deterministically.
- Direction: (a) in `monitorTurn`, when the await fails because the monitor itself was cancelled, run
  `withContext(NonCancellable) { agentJob.join() }` before ending the turn. Shutdown latency is unaffected, since
  `shutdown()` doesn't wait for monitors. Agents that ignore cancellation would then pin the slot and stream, but only
  after shutdown. Or (b) keep the behaviour and fix the three KDoc/comment spots so they say an agent's sends during
  shutdown cancellation may be rejected.
- Confidence: Confirmed. The repro `testShutdownEndsTurnBeforeAgentStops` in `SRV-TURN-repro-turn-lifecycle.kt.txt`,
  run with `./gradlew :a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.turn.SrvTurnReproTest"`, passes: after
  `turn.join()`, `agentJob.isCompleted == false`, `getTurn == null`, and the cleanup send fails with
  `TurnNotActiveException`.

### SRV-TURN-02 [Low] [correctness] `startTurn` can throw after launching the agent, leaving it running with no handle
- Where: `a2a-server/.../turn/TurnManager.kt:428-470`. `scope.async { runAgent… }` (428) and the monitor (437) are
  launched, then `started = true` (456), then `task?.project(TaskProjection(historyLength = …))` (466-468) runs. That
  call `require`s `historyLength >= 0` (`tasks/TaskProjection.kt:18`).
- Problem: anything that throws after the launch takes the `catch` at 477-481. That cancels the view and rethrows to
  the caller, but the agent keeps running. The `Turn` is never added to `turns`. So `getTurn` returns `null`,
  `withTaskProcessor` passes `agentJob = null`, and CancelTask publishes CANCELED while the agent keeps sending
  through an open processor.
- Failure scenario: call `startTurn` directly (public `@InternalA2AApi`) for a follow-up with
  `SendMessageConfiguration(historyLength = -1)`. The caller gets `IllegalArgumentException`, the agent runs, and its
  WORKING update is persisted. `A2AServer.onSendMessageCommon` validates `historyLength` first
  (`A2AServer.kt:494`), so this is not reachable through the server today. The structure is still fragile: the only
  thing preventing it is validation in another class.
- Direction: compute the snapshot (and anything else that can fail) before the side effects, e.g. right after
  `getFollowUpTask`, so that nothing between `scope.async` and `return turn` can throw.
- Confidence: Confirmed. Repro `testStartTurnFailingAfterLaunchLeavesHeadlessAgent` (same file and command) passes.

### SRV-TURN-03 [Medium] [api] `TurnManager`/`Turn` are public and given to subclasses, but can't be used correctly from outside
- Where: `a2a-server/.../turn/TurnManager.kt:180-181`, `:856-863` (`getTurn`, `activeTurns`),
  `a2a-server/.../turn/Turn.kt:31-35` (public `agentJob`, `events`, `join`), `a2a-server/.../A2AServer.kt:377-389`
  (`@InternalA2AApi protected val turnManager`).
- Problem: the only consumers are `A2AServer` and tests in the same module. Nothing outside `a2a-server` uses
  `turnManager` or the `turn` internals (checked with `rg` across the repo). The exposure is also half-done. A
  subclass that calls `startTurn` can't do what `onSendMessageCommon` does:
  - `Turn.cancelEvents()`, `Turn.outcome`, `Turn.taskSnapshot`, `TurnOutcome`, `ServerShutdownException`, and
    `LifecycleState` are all `internal`.
  - Without `cancelEvents()`, an uncollected view holds up every delivery to the task (until eviction, or forever
    with `Suspend`).
  - `withTaskProcessor` also exposes a lock contract with deadlock hazards ("must not wait for the turn to end") to
    subclasses.
  - `getTurn`/`activeTurns` are public but only used by tests, while `activeStreams` is `internal`.
- Direction: make `TurnManager` and `Turn` `internal` and make `turnManager` `private` (or `internal`). Tests are in
  the same module. If subclass extension is a goal, design a small public hook instead of exposing the lock layer.
- Confidence: Confirmed (code read and usage search).

### SRV-TURN-04 [Low] [architecture] TurnManager mixes four responsibilities; the stream registry and the lifecycle could be split out
- Where: `a2a-server/.../turn/TurnManager.kt` as a whole: turn admission and serialization (`startTurn`,
  `monitorTurn`), the stream registry with ref counts (`acquire`/`release`, `StreamEntry`), server lifecycle and drain
  (`isDraining`, `admittedTurns`, `shutdownSignal`, `endOnShutdown`, `shutdownGracefully`, `shutdown`, `LifecycleState`,
  `shutdownError`), and ownership of the push dispatcher.
- Problem: the class KDoc runs to ~120 lines (59-179) because it has to explain all four concerns and how they
  interact. `registryMutex` guards both the registry and the lifecycle check. The code itself is reasonable. The cost
  is readability and keeping the docs accurate (see 05 and 01).
- Direction: extract a `TaskStreamRegistry` (acquire/release by task id) and a `ServerLifecycle` (state, admission
  counter, shutdown signal, `endOnShutdown`, the drain wait). TurnManager would keep turns, `subscribe`, and
  `withTaskProcessor`. Optional; only worth it if the file keeps growing.
- Confidence: Plausible (design judgement).

### SRV-TURN-05 [Low] [comments] Lock/IO documentation claims that don't match the code
- `TurnManager.kt:99-101` says "Storage I/O happens under the gate: task reads and writes of the task stream". The
  agent's writes go through the processor lock and the stream lock without the gate (that is the point of the lock
  order at 94-96). `subscribe`'s snapshot read is under the stream lock only. Suggest: storage I/O of a task runs under
  that task's gate or stream lock, so a slow storage delays only that task.
- `TurnManager.kt:173-176`: `failureMessage` is "called ... with no lock held". The turn slot is still held until
  `monitorTurn` unlocks it (601), so a `failureMessage` that waits for a turn of the same task would wait forever. The
  same applies to the agent block ("under no lock", 195).
- `TurnManager.kt:191-197` (design rule: "The only lambdas are …"): caller-supplied code also runs under the locks.
  `IdGenerator.generateContextId` runs under the slot and the gate (397). `generateMessageId` runs under the stream
  lock via `markFailed` (`TaskEventStream.kt:359`). The storages are called under the gate or stream lock. Either
  mention these or narrow the rule to "lambdas".
- `TurnManager.kt:74-77`: "start in the order their `startTurn` calls began to wait". `KeyedMutex.lock` first
  registers the waiter under `mapMutex` and then queues on the per-key mutex
  (`agents/agents-utils/src/commonMain/kotlin/ai/koog/agents/lock/KeyedMutex.kt:44-58`). On a multi-threaded
  dispatcher two nearly simultaneous callers can swap places in that window. FIFO holds from the moment a caller
  queues on the per-key mutex. Nit-level.
- Confidence: Confirmed (code read).

### SRV-TURN-06 [Low] [architecture] User-facing `RequestContext` and `IdGenerator` live in the `turn` package
- Where: `a2a-server/.../turn/RequestContext.kt`, `a2a-server/.../turn/IdGenerator.kt`. Imported by
  `a2a-server/.../agent/AgentExecutor.kt:12-13`, `agents/agents-features/agents-features-a2a-server/.../A2AAgentServer.kt:4-5`,
  examples, and the TCK SUT.
- Problem: the `turn` package otherwise holds the turn/stream machinery. `RequestContext` is the agent-facing input of
  `AgentExecutor` (also for CancelTask, which is not a turn). `IdGenerator` also generates task ids and push config ids
  for `A2AServer`. The package was already renamed (`session` → `turn`) since 0.5.0, so moving them now costs no
  extra API break: `RequestContext` (and arguably `TurnEventProcessor`) to `server.agent`, `IdGenerator` to `server`.
- Confidence: Confirmed (usage search; 0.5.0 had them in `server.session`).

### SRV-TURN-07 [Low] [correctness] A throwing `IdGenerator.generateMessageId` leaves a failed task non-terminal
- Where: `TurnManager.kt:187-188` (default `failureMessage` calls `idGenerator.genericFailureMessage`), `:616-623`
  (`buildFailureMessage` falls back to `null`), `TaskEventStream.kt:359` (`markFailed` calls `genericFailureMessage`
  again, under the stream lock).
- Problem: if `generateMessageId` throws, it throws twice: once in `buildFailureMessage`, where it is caught, and
  again in `markFailed`. The second throw propagates out of `endTurn`, and `monitorTurn` only logs it (608). The
  FAILED update is never persisted, so the task stays WORKING forever after its agent crashed.
- Direction: in `markFailed`, use a fallback id that can't fail (e.g. `Uuid.random()`) when the generator throws, or
  generate the message id once, outside the lock, and pass it in.
- Confidence: Confirmed by reading the code path; not reproduced. It needs a misbehaving custom `IdGenerator`.

### SRV-TURN-08 [Nit] [api] The parent scope can't complete normally while the TurnManager is alive
- Where: `TurnManager.kt:204` (`SupervisorJob(coroutineScope.coroutineContext[Job])`), KDoc `:164-167`.
- Problem: the supervisor is an active child of the caller's job and is only ever cancelled. If an `A2AServer` is
  created with `coroutineScope = this` inside `coroutineScope {}` or `runBlocking {}`, the block doesn't return until
  `shutdown()`/`cancel()` is called. That is standard for long-lived scopes, but it is not documented.
- Direction: add one sentence to the `coroutineScope` KDoc here (and on `A2AServer`).
- Confidence: Confirmed (code read).

## Interaction points

### SRV-TURN-IP-01 With: SRV-STREAM / TaskEventStream
- Assumption: `endTurn` always removes the turn view, even when `markFailed` throws (its `finally`). Otherwise the
  next turn's `openTurnView` `check(none isTurnView)` fails. `endTurn` must also never be cancellable, since it is
  called under `NonCancellable`. It may wait for a slow `Suspend` collector; only `shutdownSignal` unblocks that.
- To check: every path in `endTurn`/`markFailed` keeps that invariant, and the "at most one view" invariant survives a
  stream that was dropped and recreated while a stray agent (01/02) still holds the old instance.
- Where: `TurnManager.kt:582-592`; `TaskEventStream.kt:333-351, 380-387`.

### SRV-TURN-IP-02 With: SRV-STREAM / TurnEventProcessor
- Assumption: `processor.close()` "doesn't wait for an event being sent". `monitorTurn` relies on the agent job having
  completed, and on gate-held `withTaskProcessor` blocks having finished, so that no send is in flight. This doesn't
  hold on shutdown (01).
- To check: whether `close()` should wait for `turnMutex`, or whether a send in flight after close is acceptable.
- Where: `TurnManager.kt:576-583`; `TurnEventProcessor.kt:183-189`.

### SRV-TURN-IP-03 With: SRV-API / A2AServer
- Assumptions:
  - A2AServer validates `historyLength` before `startTurn` (02).
  - It always calls `turn.cancelEvents()` once it stops collecting (`A2AServer.kt:514-518`).
  - CancelTask's block cancels and joins the agent but never waits for the turn to end.
  - `checkAccepting` is the only lifecycle check for `withTaskProcessor`. `TurnManager.withTaskProcessor` itself
    accepts calls after shutdown, and `checkAccepting` is `protected open`, so an override that skips `super` lets
    CancelTask run against a shut-down server (`subscribe` fails at once through `endOnShutdown`).
- To check: that the `checkAccepting` override contract is documented strongly enough, or add a lifecycle check to
  `withTaskProcessor`.

### SRV-TURN-IP-04 With: SRV-PUSH / PushNotificationDispatcher
- Assumption: `enqueue` returns quickly and can't fail, since it is called non-cancellably under the stream lock via
  `onPersisted`. `awaitIdle()` also covers notifications enqueued after it started waiting. It may hang after the scope
  has been cancelled; `shutdownGracefully` guards that with `select { shutdownSignal.onJoin }`.
- Where: `TurnManager.kt:239-244, 814-818, 870-876`.

### SRV-TURN-IP-05 With: SRV-TASKS / TaskStorage
- Assumption: `get(GetTaskRequest(id, tenant), ctx)` returns the full history and artifacts for the follow-up check and
  the agent. `get(taskId, STATUS_ONLY, ctx)` sees a task created in the same turn with the turn's context, which
  `deletePushConfigsIfTaskAbsent` relies on.
- Where: `TurnManager.kt:500-518, 629-639`.

## Comments and KDoc

- `TurnManager.kt:59-179`: the class KDoc is ~120 lines. It repeats the "History" rules (also in
  `TaskEventStream.kt:85-95` and `TurnEventProcessor.kt:129-132`) and the "Shutdown"/"Delivery" rules (also in
  `A2AServer.shutdown`/`cancel` and `Turn.events`). Repeating them has already let the copies drift apart (01).
  Suggest keeping the locking and shutdown design in one place and linking to it from the others.
- `TurnManager.kt:65`: "A turn is one `AgentExecutor.execute` call". TurnManager runs an arbitrary `block`; the
  `AgentExecutor` mapping belongs to A2AServer. Minor.
- `IdGenerator.kt:11-14`: "preventing race conditions during concurrent agent execution" doesn't say anything. What
  matters is that the ids are unique and are generated only when the request lacks them.
- `IdGenerator.kt:64-66` (`UuidIdGenerator`): "IDs are generated only if the relevant existing ID ... is null". It is
  actually a precondition that throws `IllegalArgumentException`. Say so.
- `RequestContext.kt:8-9`: "providing essential information and repositories". There is only `messageStorage` now,
  since task storage was removed (decision 12).

## Tests (brief)

- Coverage is good for slot order and fairness, cancellation while waiting, gate behaviour, follow-up history,
  outcome classification, and push. Shutdown and drain are covered at the A2AServer level (`A2AServerShutdownTest`),
  which is enough.
- Gaps:
  - No test of agent cleanup during shutdown cancellation (01). Add one whichever direction is chosen.
  - No test that `startTurn` either fails before launching or returns the turn (02).
- I found no clearly needless tests. `testJoinReturnsOnlyAfterTurnTeardown` and
  `testWithTaskProcessorKeepsRunningTurnOpen` check observable guarantees, not internals.

## Open questions

- Follow-ups wait for the running turn's slot with no bound. A SendMessage, even with `returnImmediately: true`, to a
  task whose turn runs for hours holds its HTTP request open the whole time. Spec v1.0.1 doesn't say what happens to a
  message sent to a task that is still being processed. It only requires the non-blocking mode to "return immediately
  after creating the task" (`docs/specification.md:448`, §3.1.1 area, a2a-protocol @ v1.0.1). Is this intended under
  decision 6, or should a waiting follow-up be rejected or time out?
- Outside this scope: `a2a/a2a-core/src/commonTest/kotlin/ai/koog/a2a/utils/KeyedMutexTest.kt` (417 lines) tests
  `ai.koog.agents.lock.KeyedMutex` from `agents-utils`, which has its own `KeyedMutexTest`. Check whether it belongs in
  a2a-core.
