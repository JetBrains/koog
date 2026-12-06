# INT-FLOWS: a2a-server request flows end to end

Commit: d487f7b98. Files: `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/A2AServer.kt`,
`.../server/turn/TurnManager.kt`, `.../turn/Turn.kt`, `.../turn/TaskEventStream.kt`, `.../turn/TurnEventProcessor.kt`,
`.../turn/RequestContext.kt`, `.../agent/AgentExecutor.kt`, `.../tasks/InMemoryTaskStorage.kt`,
`a2a-transport/a2a-transport-server-jsonrpc-http/.../HttpJSONRPCServerTransport.kt`, the TCK SUT
`test-tck/a2a-test-server-tck/.../TckAgentExecutor.kt`, `a2a-server/src/jvmTest/.../TestAgentExecutor.kt`,
`docs/docs/a2a/a2a-server.md` (outside a2a/). Paths are relative to `a2a/` unless they start with `docs/`.

Upstream: A2A spec read from the working tree of `/Users/eugene/Documents/JetBrains/projects/a2a-protocol` (branch
`eugenethedev/rfd-rate-limits-quotas`; `git show v1.0.1:…` was blocked by the worktree guard, so the tag content could
not be read directly; the cited lines match the v1.0.1 citations of the Phase 1 reports). a2a-python `main` @
`28f8a62` (`DefaultRequestHandler = DefaultRequestHandlerV2`, `src/a2a/server/request_handlers/__init__.py:46`).
a2a-tck `main` @ `104a7b4`. `git pull` was not possible for any of them (git outside the worktree is blocked).

Repro: `INT-FLOWS-repro-flows.kt.txt` (5 tests, placed temporarily as
`a2a-server/src/commonTest/kotlin/ai/koog/a2a/server/IntFlowsReproTest.kt`). Command:
`./gradlew :a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.IntFlowsReproTest"` (brief's JDK 17 flags). Result:
5/5 pass, i.e. each faulty behavior is reproduced. Worktree reverted afterwards.

## Summary

The flows hold together well. I traced new-task and follow-up SendMessage (blocking and streaming), CancelTask (idle and
running), SubscribeToTask, agent failure, requester disconnect, `shutdown(grace)` and `cancel()` through all five
components. The lock order (slot, then gate, then registry or stream lock; processor lock between gate and stream lock)
holds on every path, and I found no deadlock in supported use. The documented guarantees hold: `Turn.outcome` before the
view ends, no event lost between snapshot and registration, cleanup of views, the lifecycle check right before side
effects, and shutdown translation. Most Phase 1 interaction points hold.

The real cross-component problems all sit where **cancellation meets a publish in progress**:
- The canonical executor `cancel` (`agentJob?.cancelAndJoin()` then `sendTaskEvent(CANCELED)`, used by the TCK SUT and the
  test executor) can overwrite a COMPLETED task and report success (01). This is the user-visible form of SRV-STREAM-02.
- SRV-STREAM-01 (cancelled fan-out leaves silent gaps) is triggered by CancelTask in normal operation. Its proposed fix
  (end unreached subscribers with an error) would also fail a blocking SendMessage whose result is read from storage
  anyway. A non-cancellable fan-out of already persisted events fixes both 01 and SRV-STREAM-01 more simply (02).
- An executor `cancel` that stops the agent and then throws leaves the task WORKING with no agent (03). Python marks it
  FAILED.

Smaller: generated task id collisions are not detected, so a "new" turn updates an existing, even terminal, task (04).
The shutdown order with the transport appears only in the docs page, not in the KDoc (05). On the open questions: the
blocking SendMessage that returns in WORKING and the unbounded follow-up wait both match Python `main`. The first
contradicts spec §3.2.2 and is pinned by a test. Both need a doc decision, not a code fix.

## Interaction point verdicts

| IP | Verdict | Note |
|---|---|---|
| SRV-API-IP-01 | Holds | The only path that runs `execute` is `startTurn`. Its check (`TurnManager.kt:406-410`) runs after slot, gate and view registration, before the push config save and the agent launch. Config saved only once admitted (`:415`), deleted by the monitor if no task (`:597`). The CancelTask path is not covered: see SRV-TURN-IP-03. |
| SRV-API-IP-02 | Holds | `outcomeRecorder.complete(failure)` is evaluated as the argument of `endTurn` before `closeTurnView` (`TurnManager.kt:587`). Failed with an existing task: `markFailed` delivers FAILED to the view (`TaskEventStream.kt:342`). Rejected: view closed first (`:344`). Snapshot projected (`TurnManager.kt:466-468`). Exception: an interrupted terminal fan-out closes the view without the terminal event, then `outcome` is `Completed` and the stream ends normally without it (02). |
| SRV-API-IP-03 | Partly → INT-FLOWS-01 | The gate does linearize turn start, end and the block. But a turn's processor is not always closed after a terminal event: an interrupted terminal send leaves it open (SRV-STREAM-02). The executor's CANCELED is then accepted over COMPLETED instead of failing with `TurnNotActiveException`. `publish` semantics as assumed (`TurnManager.kt:751-755`). |
| SRV-API-IP-04 | Holds | Views and subscriptions are ended only with `ServerShutdownException` (`TaskEventStream.kt:155`), normal `close()`, eviction (`A2AInternalErrorException`), or by their own consumer. No other `CancellationException` subtype comes from the turn layer. A storage that throws `TimeoutCancellationException` from `get`/`update` would escape untranslated; that is a storage contract issue. |
| SRV-STREAM-IP-01 | Holds | Only `startTurn` opens a view: under the gate, holding the slot (`TurnManager.kt:395-399`). `endTurn` runs under the gate before release and unlock (`:582-601`). Two stream instances per task can coexist only after shutdown (SRV-TURN-01) or for a headless agent (SRV-TURN-02); each instance still has at most one view. |
| SRV-STREAM-IP-02 | Holds | `subscribe` finally (`TurnManager.kt:679-683`), `onSendMessageCommon` finally (`A2AServer.kt:513-517`). There is no suspension point between `startTurn` returning (the `NonCancellable` block uses the same dispatcher, so it returns undispatched) and the `try`. Streaming requester disconnect confirmed: `reproStreamingRequesterDisconnectLeavesTurnRunning`. |
| SRV-STREAM-IP-05 | Partly → INT-FLOWS-01, -02 | The server's forced path is safe: it re-reads after `cancelAndJoin` (`A2AServer.kt:833-837`), and nothing else publishes under the gate once the agent has stopped. But `cancelAndJoin` (by the server or by the executor) is the main real trigger of SRV-STREAM-01. The executor path then publishes through the still-open turn processor (01). |
| SRV-TURN-IP-01 | Holds | `endTurn`'s `finally { closeTurnView() }` (`TaskEventStream.kt:348-350`). The call is under `NonCancellable` (`TurnManager.kt:574`), and the Evict `withTimeoutOrNull` still works there. Only a Suspend collector can make it wait, and shutdown or the consumer's cancel unblocks it. |
| SRV-TURN-IP-02 | Broken (on shutdown only) → confirms SRV-TURN-01 | The monitor's `agentJob.await()` throws as soon as the supervisor is cancelled (`TurnManager.kt:555-560`), so `close()` and `endTurn` run while the agent may still be sending. An agent mid-`persist` holds the stream lock, so `endTurn` waits for it. Sends in the agent's `NonCancellable` cleanup race `close()`. |
| SRV-TURN-IP-03 | Partly (merges SRV-API-05) | `historyLength` validated first (`A2AServer.kt:489`), `cancelEvents` always called, the server's own cancel block never waits for turn end. But `withTaskProcessor` has no lifecycle check: an override of `checkAccepting` that skips `super` lets CancelTask run `AgentExecutor.cancel` and persist CANCELED after shutdown. The push is dropped in the cancelled scope. |
| SRV-MSG-IP-01 | Holds (undocumented) | `newRequestContext(ctx = canceller's ctx, contextId = turn processor's)` (`A2AServer.kt:806-813`). A standalone processor uses `task.contextId.orEmpty()` (`TurnManager.kt:742`). That is unreachable for tasks created through the server, since every persisted event passed the processor's non-null `contextId` check. |
| SRV-MSG-IP-03 | Holds (by design) | Slots are per task (`TurnManager.kt:377`). Python `main` also serializes per task only (`ActiveTask._request_lock`, `active_task.py:537`). Spec §3.4.1 lets agents use `contextId` for state (MAY) and says nothing about serialization. Needs a sentence in the turn KDoc and in `MessageStorage`. |
| SRV-TESTS-IP-02 | Broken → INT-FLOWS-04 | A generated id that already exists is not detected. The "new" turn's `Task` is ignored (`TaskEventStream.kt:262-268`), the terminal check is skipped (`isFollowUp = false`), and its updates are applied to the existing, even COMPLETED, task. |
| TEST-IP-01 | Holds (matches Python) | `sendMessage` checks only `contextId` (`TurnEventProcessor.kt:113`). The agent gets `RequestContext.taskId` for a task that may never exist, and Python behaves the same. Worth one KDoc line on `RequestContext.taskId` ("don't put it on a Message reply"). Becomes more visible if SRV-MSG-01 is fixed by stamping ids (see below). |
| TEST-IP-04 | Holds | Follow-up processor: `taskExists = true`. A `Task` is not given the pending user message (`TurnEventProcessor.kt:154`), and `publish` finds the task and returns `false` (`TaskEventStream.kt:262-268`). So it is not delivered, not counted as published, doesn't close the processor even if terminal, and isn't followed by a snapshot duplicate (the snapshot is emitted only before the first *delivered* event, `A2AServer.kt:543-549`). |
| TR-SERVER-HTTP-IP-03 | Holds | The cancelled flow runs `turn.cancelEvents()`. The agent job lives in the TurnManager scope and goes on, events are still persisted, and the turn view is dropped at the next fan-out. A failed SSE write (not a cancellation) leaves `emit` through the same `finally`. Confirmed: `reproStreamingRequesterDisconnectLeavesTurnRunning`. |
| TR-SERVER-HTTP-IP-04 | Partly → INT-FLOWS-05 | The order "A2AServer.shutdown, then the transport" is documented in `docs/docs/a2a/a2a-server.md` ("Shutting down") but not in the KDoc of `A2AServer.shutdown`/`cancel` or `HttpJSONRPCServerTransport.stop`. With `start(wait = true)` it can't be followed for the standalone transport (TR-SERVER-HTTP-01). |

## Findings

### INT-FLOWS-01 [Medium] [correctness] CancelTask can overwrite a COMPLETED task and report success
- Merges: SRV-STREAM-02 (confirms it at server level and shows its user-visible impact); relates to SRV-API-IP-03, SRV-STREAM-IP-05.
- Where: `a2a-server/.../turn/TurnEventProcessor.kt:156-178` (`isOpen` cleared only when `publish` returns);
  `.../turn/TaskEventStream.kt:296-307`; `A2AServer.kt:801-863`; the canonical executor cancel in
  `test-tck/a2a-test-server-tck/.../TckAgentExecutor.kt:154-171` and `a2a-server/src/jvmTest/.../TestAgentExecutor.kt:140-147`
  (also the `A2AServer` KDoc example `A2AServer.kt:202-208`).
- Problem: CancelTask reads the task as WORKING (`A2AServer.kt:802`). Meanwhile the agent persists COMPLETED, and its
  fan-out waits for a slow subscriber. The executor's `agentJob?.cancelAndJoin()` cancels that fan-out:
  `closeAll()` runs, but `isOpen` stays `true`. The executor's `sendTaskEvent(CANCELED)` through the same processor
  is then accepted, persisted over COMPLETED, and pushed. `onCancelTask` re-reads CANCELED and returns success. Spec
  §3.1.5 / §3.3.2 table (`docs/specification.md:556` in the spec repo): `TaskNotCancelableError` when the task "has already reached a
  terminal state like `TASK_STATE_COMPLETED`". The requester was answered COMPLETED. GetTask, push consumers and new
  readers see CANCELED.
- Failure scenario: Suspend delivery (or Evict with a full queue), one slow SubscribeToTask client, the agent finishing
  just as a CancelTask arrives. The repro `reproCancelOverwritesCompletedAfterInterruptedTerminalFanOut` gets
  `CancelTask` result CANCELED and stored state CANCELED, after COMPLETED was persisted first. Without the slow
  subscriber, the same race correctly fails with NotCancelable (`A2AServerCancelTest.testCancelRacingWithTurnReachingCompletedFailsWithNotCancelable`).
  TCK checks only cancel of an already terminal task (`tests/compatibility/core_operations/test_task_lifecycle.py:216`,
  CORE-CANCEL-002), not this race.
- Direction: SRV-STREAM-02 option (a), a "terminated" flag on the `TaskEventStream` instance, set in `persistAndDeliver`
  before the fan-out, that makes later publishes throw `TurnNotActiveException`. `onCancelTask` already maps that to
  NotCancelable (`A2AServer.kt:816-825`, `:858`). This is an invariant check on the stream, so it also covers the
  `publish` bypass. Python enforces the same invariant in its consumer ("an event after a terminal state" is rejected,
  `src/a2a/server/request_handlers/default_request_handler_v2.py:555-560`). 02 removes the main trigger as well.
- Confidence: Confirmed (repro).

### INT-FLOWS-02 [Medium] [concurrency] SRV-STREAM-01 in real flows, and a simpler fix than error-closing the unreached streams
- Merges: SRV-STREAM-01 (confirms the triggers across components and refines the direction).
- Where: `TaskEventStream.kt:296-307` (`fanOut` is cancellable after the non-cancellable `persist`), `:393-447`;
  `A2AServer.kt:833` (`agentJob.cancelAndJoin()`); `A2AServer.kt:541-583` (`emitTurnEvents`).
- Problem, in the flows:
  - **Triggers.** In normal operation the publisher is cancelled mid-fan-out by CancelTask (the server's forced
    `cancelAndJoin`, or the executor's own), by the agent's own timeouts, or by a sibling failure. Shutdown also
    cancels it, but there the channels are ended first, so the gap is not observable.
  - **Effect on the requester.** If the interrupted event is terminal, `closeAll()` also closes the requester's turn view
    normally. `emitTurnEvents` then awaits `outcome` (`Completed`, the agent was cancelled), and `isFirstEvent` is false,
    so it returns normally: a streaming SendMessage ends without its terminal event, indistinguishable from a proper
    end. A blocking SendMessage is unaffected: it reads the result from storage (`A2AServer.kt:689-692`).
  - **Effect of the proposed fix on the requester.** SRV-STREAM-01 proposes closing unreached subscribers with an error.
    The blocking requester's view is `Suspend(0)` and is often the subscriber being waited for. Then `firstOrNull` throws
    and the blocking SendMessage fails with -32603, although the stored task it would return is fine. The facade would
    need an extra special case for that.
- Direction: make the fan-out of an already persisted `TaskEvent` non-cancellable (`withContext(NonCancellable)` around
  `fanOut` in `persistAndDeliver`). It stays bounded:
  - Evict: by its timeout, with the existing eviction.
  - Suspend: by the reader, its disconnect, or shutdown. The KDoc already documents that a Suspend reader holds up the
    publisher and `withTaskProcessor` publishing.
  - Shutdown: still not delayed, since a cancelled channel makes `deliver` return `false` right away (`TaskEventStream.kt:170-174`).

  The cost is that `cancelAndJoin` in CancelTask may wait up to one Evict timeout. CancelTask's own `publish` of CANCELED
  already waits the same way, holding the gate. It also removes the main trigger of 01 (the processor then closes
  normally), but keep 01's flag as the invariant. Update the stream KDoc (`TaskEventStream.kt:73-76`) and
  `TaskEventStreamTest.testPublisherCancelledDuringTerminalFanOutStillClosesEverySubscriber` accordingly.
- Confidence: Confirmed for the gap (SRV-STREAM repro, plus the code path through `emitTurnEvents` read end to end);
  the fix direction is Plausible (not implemented).

### INT-FLOWS-03 [Low] [correctness] An executor `cancel` that stops the agent and then fails leaves the task non-terminal with no agent
- Where: `A2AServer.kt:816-821` (only `TurnNotActiveException` is caught); `TurnManager.kt:555-560`, `Turn.kt:119-120`
  (a cancelled agent job is `TurnOutcome.Completed`, so `markFailed` never runs).
- Problem: the executor runs `agentJob?.cancelAndJoin()` and then throws, for example its CANCELED event is rejected
  (wrong `contextId`, which also records a rejection on the *turn's* outcome) or its storage call fails. The exception
  propagates out of `onCancelTask`. The turn then ends as `Completed`, because the cancellation came from outside, so
  nobody marks the task. It stays WORKING with no agent, and the blocking requester gets the WORKING task. A second
  CancelTask can recover it, through the standalone processor and the forced CANCELED. Python handles this case: on an
  exception from `executor.cancel` it marks the task FAILED, cancels the producer and re-raises
  (`src/a2a/server/agent_execution/active_task.py:941-951`).
- Failure scenario: repro `reproFailedExecutorCancelOrphansWorkingTask`. CancelTask fails with the executor's
  `IllegalStateException`, the blocking SendMessage returns `TASK_STATE_WORKING`, and the stored task stays WORKING.
- Direction: in the cancel algorithm, when `AgentExecutor.cancel` throws anything other than `TurnNotActiveException`
  and the agent job is now cancelled or completed while the task is non-terminal, publish FAILED (like Python) or the
  forced CANCELED under the gate, then rethrow. This depends on the turn's outcome rules, which is one more reason to
  move the algorithm into `TurnManager` (SRV-API-03).
- Confidence: Confirmed (repro).

### INT-FLOWS-04 [Low] [correctness] A generated task id that already exists is not detected; the "new" turn updates the existing task
- Merges: SRV-TESTS-IP-02.
- Where: `A2AServer.kt:491` (`idGenerator.generateTaskId(message)`), `TurnManager.kt:372`, `:396`, `:423`
  (`isFollowUp = false`, so no read, no terminal check, `taskExists = false`); `TaskEventStream.kt:262-268`.
- Problem: spec §3.4.2 (`docs/specification.md:611`): "Agents **MUST** generate a unique `taskId` for each new task"
  (MUST, all bindings). The default UUID generator satisfies that. `IdGenerator` is a public extension point, though,
  and gets the message: a generator derived from `messageId`, for example for idempotent retries, collides on a resend.
  Then:
  - the turn waits for that task's slot;
  - the agent's initial `Task` is silently ignored, because the task exists;
  - its status and artifact updates are applied to the existing task, even a terminal one;
  - a `Message` reply is accepted for it.

  With an owner-scoped storage the ignore check doesn't see another owner's task, and the `Task` is written over it,
  depending on the storage (`InMemoryTaskStorage.update` replaces a same-context task, `tasks/InMemoryTaskStorage.kt:80-87`).
- Failure scenario: repro `reproTaskIdCollisionUpdatesExistingTerminalTask`. A stored COMPLETED task plus a new message
  whose generated id equals it ends with the task back in WORKING.
- Direction: at minimum, state on `IdGenerator.generateTaskId` that ids must be unique across all tasks, never derived
  from client data. Optionally, in `startTurn` for a new task, read `STATUS_ONLY` under the gate and fail with
  `A2AInternalErrorException` if the task exists. That doesn't cover other owners' tasks, so the KDoc rule is the
  real fix.
- Confidence: Confirmed (repro).

### INT-FLOWS-05 [Low] [comments] Shutdown order with the transport is documented only in the docs page
- Where: `A2AServer.kt:1095-1145` (`shutdown`, `cancel`); `a2a-transport/a2a-transport-server-jsonrpc-http/.../HttpJSONRPCServerTransport.kt:114-127`
  (`stop`); `docs/docs/a2a/a2a-server.md` ("Shutting down": "Call `a2aServer.shutdown(...)` **before** stopping the
  transport").
- Problem: if the transport stops first, handler flows are cancelled. The turns go on, but the clients get a cut
  connection instead of the final event or the "Server is shut down" error, and the agents run until someone shuts the
  `A2AServer` down. Neither KDoc says so. Neither the TCK SUT (`test-tck/.../Main.kt`) nor the examples shut the server
  down at all. With `start(wait = true)`, `stop()` can't be called anyway (TR-SERVER-HTTP-01).
- Direction: one sentence in `A2AServer.shutdown` and `HttpJSONRPCServerTransport.stop`. Fixing TR-SERVER-HTTP-01 makes
  the order applicable for the standalone transport.
- Confidence: Confirmed (code and docs read).

## Reconciled Phase 1 findings

- **SRV-STREAM-01**: confirmed; see 02 for the cross-component triggers, the requester-side effect, and why I prefer a
  non-cancellable fan-out over error-closing.
- **SRV-STREAM-02**: confirmed and raised in practical impact by 01. Its direction (a) is the right one.
- **SRV-TURN-01**: confirmed (SRV-TURN-IP-02 row), Low is right since it happens only after shutdown. One integration
  caveat for direction (a) (monitor joins the agent non-cancellably): a request already waiting for the task's slot when
  shutdown starts (a follow-up queued behind the running turn) is released today when the monitor unlocks. With (a), it
  would wait as long as an agent that ignores cancellation, i.e. the HTTP request hangs until the engine stops. Pair (a)
  with a shutdown-aware slot wait (race `turnSlots.lock` against `shutdownSignal` and reject with the shutdown error),
  or choose (b), the KDoc-only fix.
- **SRV-API-03**: agreed. 01 and 03 add two more cases where the facade's cancel code depends on turn-layer rules
  (processor closing, `Completed` for a cancelled agent). A `TurnManager.cancelTask(lookup, ctx, executorCancel)` that
  owns re-reads, forced CANCELED, the FAILED fallback of 03, and the `TurnNotActiveException` mapping would keep these
  rules in one file. The executor call stays one gate-held lambda, as today. Medium is arguable; I'd keep it Medium
  because the fixes for 01 and 03 land in this code.
- **SRV-MSG-01** fix direction (stamp the resolved ids into the message the agent gets): verified as safe.
  - `startTurn` uses its own `request` (`TurnManager.kt:367`, `:424`), so the processor and the history are unaffected.
  - History dedup is by `messageId`.
  - No Koog agent, example, SUT or Koog feature node tests `params.message.taskId/contextId` for null (grep over
    `agents/`, `examples/`, `a2a/test-tck`, `a2a-server/src/jvmTest`: none).
  - It matches Python (`src/a2a/server/agent_execution/context.py:74`, `:80`).
  - Implementation: in the `startTurn` block, `params = request.copy(message = request.message.copy(taskId =
    eventProcessor.taskId, contextId = eventProcessor.contextId))`. The ids are known only there, and `historyLength`,
    the inline config, and the referenced tasks are computed earlier from the original request.
  - Side effects: `RequestContext.params` then differs from the wire request (document it in `RequestContext.params`),
    and a message-only turn's user message carries the id of a task that never exists (TEST-IP-01), as in Python.
  - Repro `reproAgentSeesFollowUpMessageWithoutContextId` shows the current gap also for a follow-up that sets only
    `taskId`: the agent sees `contextId = null` while the stored history has it.

## Comments and KDoc

- `TurnManager.kt:576-578`: "the agent job has completed, so no supported send is in flight" doesn't hold on shutdown
  (SRV-TURN-01). Fix it together with that finding.
- `TaskEventStream.kt:302`: "Even if the publisher is cancelled mid-fan-out: the task is terminal, so nothing else
  would close them" names the case that leaves the processor open (01) without saying so.
- `AgentExecutor.kt:21-60` and `RequestContext.kt:14-17`: nothing says that `execute`/`cancel` must not send
  SendMessage, CancelTask or SubscribeToTask *for their own task* through the server. A follow-up waits forever for the
  running turn's slot. A CancelTask from inside `execute` ends in `agentJob.cancelAndJoin()` joining itself. One line next
  to SRV-API-08's contract items is enough.
- `A2AServer.kt:202-208` (class KDoc example), `TckAgentExecutor.kt:154-171`, `TestAgentExecutor.kt:140-147`: the
  canonical `cancelAndJoin()` + `sendTaskEvent(CANCELED)` is the pattern that exposes 01. That pattern is correct once 01
  is fixed, so no change is needed then.

## Open questions

- **Blocking SendMessage returning in WORKING** (spec §3.2.2, `docs/specification.md:446`, MUST, all bindings: wait
  for a terminal or interrupted state). Koog returns the stored task when the turn ends (`A2AServer.kt:645-647`). That is
  pinned by `A2AServerSendMessageTest.testBlockingWithoutStopStateReturnsStoredTaskAtEndOfTurn`, so it is intended.
  Python `main` does the same (`default_request_handler_v2.py:518-520`, `result = await active_task.get_task()` when the
  request's subscription ends). The spec is internally inconsistent: §3.1.1 (`:180`) says "The operation MUST return
  immediately with either task information or response message", and §3.3 (`:567`) says operations "return
  immediately". Not tested by the TCK. Suggest keeping the behavior, saying in `AgentExecutor.execute` KDoc that
  returning in a non-terminal, non-interrupted state ends a blocking SendMessage with that state, and raising the §3.1.1
  vs §3.2.2 conflict upstream.
- **Follow-ups waiting without limit for the running turn.** The spec is silent. §3.3 says agents "MAY accept
  additional messages for tasks in non-terminal states" (`:567`). Python `main` has the same model: requests of a task
  are queued and processed one at a time with no timeout (`active_task.py:537`, `:676-677`). During a graceful drain a
  waiting follow-up is rejected once the running turn ends, which is correct. One open point: with
  `returnImmediately = true` the follow-up still waits for the slot. §3.2.2 requires returning "immediately after
  creating the task", which doesn't apply to a follow-up, where nothing is created. I recommend keeping the behavior
  and documenting it under decision 6. If a bound is wanted, the natural knob is a `startTurn` wait timeout that fails
  with an `A2AException`; that is a design decision for the user.
- TEST-IP-01 / SRV-STREAM open question: should `sendMessage` reject or strip a `Message.taskId` on a message-only turn?
  Python doesn't. Docs-only is my suggestion.
