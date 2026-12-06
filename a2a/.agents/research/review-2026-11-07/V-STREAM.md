# V-STREAM: cancellation during delivery, terminal finality, failed writes, shutdown and failed executor cancel

Commit: d487f7b98 (worktree detached at it). Spec: `spec-v1.0.1/specification.md`. Python: a2a-python `main` @ `28f8a62`
(nearest tag v1.3.0, `git pull --ff-only` was up to date). TCK: a2a-tck `main` @ `104a7b4` (not refreshed).

Prototype: `V-STREAM-prototype-stream-terminal-cancel.diff.txt` (product code, 3 files, about 100 added lines, mostly
KDoc). Tests that check the fixed behavior: `V-STREAM-repro-VStreamStreamTest.kt.txt` (7 tests, placed as
`a2a-server/src/commonTest/kotlin/ai/koog/a2a/server/turn/VStreamStreamTest.kt`) and
`V-STREAM-repro-VStreamServerTest.kt.txt` (4 tests, placed as `.../server/VStreamServerTest.kt`). Command:
`./gradlew :a2a:a2a-server:jvmTest` with the JDK 17 flags from the brief. No extra dependencies. Worktree reverted
afterwards.

## Verdicts

| Question / finding | Verdict | Evidence (one line) |
|---|---|---|
| SRV-STREAM-01 / INT-FLOWS-02: fix direction | **(b) wins**: run the whole publish of a `TaskEvent` non-cancellably (write, push report, fan-out, terminal close). Reject (a) | With (b), `testEvictCancelledPublisherStillDelivers` and `testSuspendCancelledPublisherStillDeliversToOthers` get every event. (a) would fail a blocking SendMessage whose view is being waited on. |
| (b) with Suspend mode | **Acceptable, needs one KDoc sentence.** A cancelled publisher now waits for a stuck Suspend reader, like any other publisher. It adds no new kind of hang | Today CancelTask's own forced CANCELED already waits for that reader. The only cases that change are a cancelled *terminal* fan-out and a CancelTask whose caller gave up (3 existing tests pin the old behavior and now hang, see Details). |
| (b) with shutdown, `cancel()` | **Holds, not delayed** | Shutdown ends every channel first, and `deliver` then returns `false` at once also under `NonCancellable`. `testShutdownUnblocksNonCancellableFanOut` passes. |
| (b) with the blocking SendMessage collector | **Holds** | It reads promptly, and `firstOrNull` + `cancelEvents()` cancel the view, so deliveries to it fail fast. No special case is needed (unlike (a)). |
| SRV-STREAM-02 / INT-FLOWS-01: "terminated" flag | **Confirmed as the right invariant.** Keep it even with (b) | Set when a terminal event is stored. `publish` (processor and `withTaskProcessor` paths) throws `TurnNotActiveException`. `testTimedOutTerminalSendKeepsTaskTerminal` and `testCancelCannotOverwriteCompleted` pass: CancelTask → `A2ATaskNotCancelableException`, the task stays COMPLETED, and the slow subscriber gets COMPLETED. |
| INT-STORAGE-01: commit-then-throw | **Server: end every subscriber with a new "stream interrupted" error. For a terminal event, re-read the status and set the flag if it is terminal. Contract: a throw means "not applied" for `TaskOperationException` only, otherwise "unknown"** | `testCommitThenThrowEndsSubscriberAndKeepsTaskTerminal` and `testFailedWriteEndsSubscribersAndTerminatesIfStoredTerminal` pass. The subscriber fails with `STREAM_INTERRUPTED` instead of hanging, and the agent's later send is rejected. |
| SRV-TURN-01 + INT-FLOWS caveat | **Caveat confirmed. Hybrid fix works**: on shutdown, end the turn and release the slot at once, but keep the processor and stream until the agent stops | Plain (a) (join the agent before unlocking): a queued follow-up is still waiting after 60 s when the agent ignores cancellation (run 3). Hybrid: it is rejected with the shutdown error, `Turn.join()` waits for the agent, and the cleanup send is accepted (`testShutdownTurnJoinWaitsForAgentCleanup`, `testQueuedFollowUpRejectedAtShutdownDespiteStuckAgent`). |
| INT-FLOWS-03: executor cancel stops the agent, then throws | **Fix in `onCancelTask`: if the executor throws and the agent job is cancelled, join it, mark the task FAILED if it is non-terminal, and rethrow** | `testFailedExecutorCancelMarksTaskFailed` passes (blocking requester and storage: FAILED). `testUnsupportedExecutorCancelLeavesAgentRunning` (default `cancel` throws NotCancelable) passes: the agent goes on and the task completes. |
| Regressions in the existing suite | **3 existing tests pin the old behavior and hang forever** (no false failures elsewhere) | `TaskEventStreamTest.testCancelledPublisherReleasesStreamLock` (`:428`), `testPublisherCancelledDuringTerminalFanOutStillClosesEverySubscriber` (`:450`), `A2AServerCancelTest.testCancelRequestCancelledDuringForcedCanceledFanOutStillEndsSubscribers` (`:175`). Every other test passes: 351 tests, 0 unexpected failures. |

## Details

### Runs

| Run | State | Result |
|---|---|---|
| 1 (baseline) | d487f7b98 + the 12 Phase 1/2 repro tests | 340 tests, 0 failures. Every repro passes, i.e. every bug reproduces. |
| 2 | prototype + repros + 11 V-STREAM tests, 6 hanging tests `@Ignore`d | 351 tests. The only 4 failures are repros that assert the old faulty behavior and now see the fixed one (table below). All 11 V-STREAM tests pass. |
| (killed) | as 2 without the `@Ignore`s | It hung. `jstack` of the test JVMs (my worktree's workers only) showed `TaskEventStreamTest.testCancelledPublisherReleasesStreamLock`, `testPublisherCancelledDuringTerminalFanOutStillClosesEverySubscriber`, `SrvStreamReproTest.reproSuspend…`, `reproInterrupted…` stuck. A test whose child is stuck in `NonCancellable` code can't be cancelled by `runTest`'s timeout. `A2AServerCancelTest:175` was not reached before the kill; its hang is confirmed by reading (it calls `cancelRequest.cancelAndJoin()` before `stuckGate.complete`). |
| 3 | pure SRV-TURN-01 (a): unlock the slot only after `agentJob.join()` | `testQueuedFollowUpRejectedAtShutdownDespiteStuckAgent` fails: the follow-up is still waiting after `withTimeoutOrNull(60.seconds)`. |
| 4 | hybrid restored | `VStreamStreamTest` 7/7. |

Phase 1/2 repros under the prototype:

| Repro | Result | Meaning |
|---|---|---|
| `SrvStreamReproTest.reproEvictCancelledPublisherLeavesSilentGap` | fails: the subscriber ends with `SLOW_CONSUMER` | Fixed: the cancelled publisher still waits up to the Evict timeout, then evicts, so there is no silent gap. The variant where the reader keeps up gets `[e1, e2, e3, COMPLETED]` (`testEvictCancelledPublisherStillDelivers`). |
| `…reproSuspendCancelledPublisherLeavesSilentGapForOthers` | hangs (ignored) | The test calls `cancelAndJoin` before it unsubscribes the stuck reader. The variant that unsubscribes first gets `[e1, e2, COMPLETED]`. |
| `…reproInterruptedTerminalSendLeavesProcessorOpenAndTaskCanLeaveTerminalState` | hangs (ignored) | The slow reader never reads. With a reader that reads after 10 s: the task stays COMPLETED, the next send gets `TurnNotActiveException`, and `stream.publish` gets it as well. |
| `IntFlowsReproTest.reproCancelOverwritesCompletedAfterInterruptedTerminalFanOut` | ignored (would hang) | Its subscriber never reads (`awaitCancellation`), so under Suspend, CancelTask waits for it. With a slow reader: NotCancelable, COMPLETED kept. |
| `IntFlowsReproTest.reproFailedExecutorCancelOrphansWorkingTask` | fails: state is FAILED | Fixed. |
| `IntStorageReproTest.reproUpdateThatThrowsAfterApplyingTerminalLeavesSubscriberHanging` | fails: the subscriber's collection throws the `STREAM_INTERRUPTED` error | Fixed: it no longer hangs. |
| `SrvTurnReproTest.testShutdownEndsTurnBeforeAgentStops` | fails: the agent job has completed after `join()` | Fixed. |
| `SrvTurnReproTest.testStartTurnFailingAfterLaunchLeavesHeadlessAgent`, the other `IntFlows`/`IntStorage` repros | pass | Out of scope, unchanged. |

### SRV-STREAM-01 / INT-FLOWS-02: why (b), and what it costs

Change: `persistAndDeliver` (`a2a-server/.../turn/TaskEventStream.kt:296-317` at d487f7b98) becomes one
`withContext(NonCancellable)` around the write, `onPersisted`, the fan-out and the terminal `closeAll()`. `Message`
fan-out (`:287`) stays cancellable: a message isn't persisted, so the task stream has no gap.

Why it is safe:
- `Subscriber.deliver` tells "the consumer cancelled the channel" apart from "the publisher was cancelled" with
  `ensureActive()` (`:167-177`). Under `NonCancellable`, that check always passes, so a cancelled consumer or a shutdown
  ends the delivery with `false` right away.
- `awaitOrEvict`'s `withTimeoutOrNull` still fires under `NonCancellable`. `endTurn` already depends on this
  (`TurnManager.kt:574`).
- On return, `withContext(NonCancellable)` keeps the dispatcher and returns undispatched. So `sendTaskEvent` reaches
  `isOpen.store(false)` (`TurnEventProcessor.kt:176-178`) even when its caller was cancelled during the fan-out.
  `testTimedOutTerminalSendKeepsTaskTerminal` shows this.

How long a cancelled publisher can wait:
- **Evict** (the default): at most one Evict timeout (default 30 s, `StreamDeliveryConfig.kt:66`). CancelTask's
  `agentJob.cancelAndJoin()` (`A2AServer.kt:833`, or in the executor) can now take that long. In exchange, its own
  CANCELED no longer waits, because the slow queue has been evicted by then.
- **Suspend**: until the reader reads, disconnects, or the server shuts down. Already today the forced CANCELED waits the
  same way. Since `closeAll()` has closed the reader, the old code avoided the wait only after a cancelled *terminal*
  fan-out, which is exactly the SRV-STREAM-01 bug. The one real behavior change is that cancelling a publisher no longer
  frees it: a CancelTask whose HTTP caller gave up keeps its coroutine and the gate until the stuck reader moves. This is
  what `testCancelRequestCancelledDuringForcedCanceledFanOutStillEndsSubscribers` pins, and it now hangs.
- **Shutdown / `cancel()`**: not delayed. `shutdown()` cancels `shutdownSignal` before the supervisor
  (`TurnManager.kt:838-842`), so every view and subscription is ended (`endOnShutdown`, `channel.cancel`) before the
  agents are cancelled. The pending `send` fails, and `deliver` returns `false`. `testShutdownUnblocksNonCancellableFanOut`
  checks this with a Suspend server, an agent stuck mid-fan-out on a non-reading subscriber, and `shutdown()` →
  `turn.join()` returns.
- **Graceful drain**: unchanged. A stuck agent already held up the drain until the grace deadline.
- **Blocking SendMessage**: its view is `Suspend(0)` (`A2AServer.kt:667`) and is read in-process. Once `firstOrNull`
  matches, `turn.cancelEvents()` (`:516`) cancels the view. The prototype needs no special case here. With (a), a
  publisher cancelled while it hands an event to this view would end the view with an error, and the blocking
  SendMessage would fail although its stored result is fine.

Why not (a): it is more code (track which subscribers got the event and error-close the others). It turns a CancelTask
race into client-visible errors, also for the requester. It keeps CancelTask fast only in the Suspend corner, where a
stuck reader already holds up everything by design (`TaskEventStream.kt:64-66`). Spec §3.5.2 (`specification.md:691-692`):
"Events MUST be broadcast to all active streams for that task" / "Each stream MUST receive the same events in the same
order". (b) meets this. (a) meets it only by ending the stream. The TCK covers the broadcast only in normal flows
(`tests/compatibility/core_operations/test_multi_stream.py`, STREAM-ORDER-002/003), not under cancellation.

### SRV-STREAM-02 / INT-FLOWS-01: terminated flag

`isTerminated` lives on the `TaskEventStream` instance and is guarded by the stream lock. It is set when a terminal
`update` returns. `publish` checks it first and throws `TurnNotActiveException("Task '…' is in a terminal state…")`.

- It covers the processor path and the `withTaskProcessor` `publish` bypass (`TurnManager.kt:751-755`).
- `markFailed` calls `persistAndDeliver` directly, so the flag doesn't gate it. It reads the task first and does nothing
  for a terminal task, so that is consistent.
- `onCancelTask` needs no change for 01. The executor's `sendTaskEvent(CANCELED)` now fails with
  `TurnNotActiveException` (the processor has closed itself after COMPLETED). The existing branch
  (`A2AServer.kt:816-825`, `:858`) then reports `A2ATaskNotCancelableException` on the re-read COMPLETED task. Spec
  §3.3.2 table (`specification.md:556`): TaskNotCancelableError when the task "has already reached a terminal state like
  `TASK_STATE_COMPLETED`".
- The TCK checks only cancel of an already terminal task (CORE-CANCEL-002, `test_task_lifecycle.py:222`), not this race.
- Python enforces the same invariant in its consumer (INT-FLOWS-01, `default_request_handler_v2.py:555-560`; not
  re-verified here).
- Limit: the flag lives only as long as the stream instance. That is enough, because a running turn and a
  `withTaskProcessor` block each hold the instance (`acquire`/`release`). Every other path re-reads the storage
  (`getFollowUpTask`, `subscribe`, the re-reads in `onCancelTask`).

(b) alone removes the cancellation trigger. The flag is still needed for the storage trigger (next section) and as the
invariant check SRV-STREAM-02 asked for.

### INT-STORAGE-01: what the server does and what the contract says

Server behavior (prototype `interruptAll`, about 15 lines):
- If `update` throws anything other than `TaskOperationException`, the write may have been applied. So:
  - every subscriber, the turn view included, is ended with the new `streamInterruptedError(taskId)`:
    `A2AInternalErrorException`, reason `STREAM_INTERRUPTED`, message "…resubscribe with SubscribeToTask or call
    GetTask", the same shape as `slowConsumerError`;
  - for a terminal event, the status is re-read (`STATUS_ONLY`; a failing read is logged and counts as not terminal),
    and `isTerminated` is set if the task is terminal;
  - the storage exception is rethrown to the publisher, and `onPersisted` is skipped.
- Spec §3.1.6 (`specification.md:309`): "The stream MUST terminate when the task reaches a terminal state". Today's
  hang breaks this. With the fix the stream ends with an error.
- `TaskOperationException` stays "rejected, not applied", so the Rejected outcome is unchanged.

Effects (from the prototype):
- The subscriber ends with the error instead of hanging.
- The blocking requester gets `A2AInternalErrorException` (stream interrupted) instead of the storage's raw message,
  which helps SRV-API-02.
- An agent that swallows the error and sends again gets `TurnNotActiveException`, so the task stays COMPLETED.
- If the write really did fail (the task is non-terminal), there is no flag: the agent may retry, and if the agent
  fails, the turn's `markFailed` marks the task FAILED as before.
- A failed write ends the task's streams even when nothing was applied. That is harmless (clients resync) and is the
  only safe choice when the outcome is unknown.

Residual: a commit-then-throw terminal event is not pushed. Pushing an event that may not be stored would be worse.
Push delivery is best effort, and a consumer that reads with GetTask still converges.

Contract text for `TaskStorage.update` (`tasks/TaskStorage.kt:59-71`), proposed:
> Throw [TaskOperationException] only if the event was not applied. Any other exception means the outcome is unknown:
> the server ends the task's streams with an error asking clients to resync, doesn't report the event to push
> notifications, and, for a terminal event, re-reads the task to decide whether it is terminal. Storages that can tell
> whether a failed write committed should resolve it (e.g. read back) and return normally if it did.

### SRV-TURN-01: hybrid shutdown monitor

Plain (a), `withContext(NonCancellable) { agentJob.join() }` before ending the turn, keeps the turn slot until the agent
stops. A follow-up already waiting in `turnSlots.lock` then waits as long as an agent that ignores cancellation (run 3).
With the documented order (A2AServer first, then the transport), only the transport's stop timeout ends that wait, as a
cut connection rather than "Server is shut down".

Hybrid (prototype, about 12 lines in `monitorTurn`, `TurnManager.kt:554-603`):
`isAgentStopping = !agentJob.isCompleted` after the await. It is true only when the monitor itself was cancelled
(shutdown) before the agent stopped. In that case:
1. under the gate: `endTurn` and the turn's removal as today, but `processor.close()` is skipped;
2. then `turnSlots.unlock(taskId)` right away. A waiting follow-up gets the slot, its view is ended on shutdown at once,
   and it is rejected by the lifecycle check under the gate (`:406-410`) with the shutdown error;
3. then `agentJob.join()` (`NonCancellable`) → `processor.close()` → `deletePushConfigsIfTaskAbsent` → `release(stream)`.
   The stream instance stays registered while the agent may still publish, so no second instance exists.

Result: `Turn.join()` really means "the agent job completed" (`Turn.kt:75-81`). The agent's cleanup sends are accepted
and persisted (push is dropped, and every stream has already ended). The comment at `TurnManager.kt:576-578` becomes
true. In the normal path (the agent completed first), nothing changes. Cost: one more branch in the monitor. An agent
that never stops pins one stream entry after shutdown (harmless). The outcome is decided before the agent's cleanup, so
a cleanup that throws doesn't mark the task FAILED, as today.

### INT-FLOWS-03: executor cancel that stops the agent and then fails

Prototype (`A2AServer.onCancelTask`, around `:816-821`): a new `catch (e: Exception)` after the `TurnNotActiveException`
one. If `e` isn't a `CancellationException` and `agentJob?.isCancelled == true`:
- `agentJob.join()`;
- re-read the task;
- if it is non-terminal, `publish` a FAILED status whose message comes from the `failureMessage(taskId, contextId, e)`
  hook, falling back to `genericFailureMessage`, with ids and role stamped as `markFailed` does;
- `throw e`.

Python (`src/a2a/server/agent_execution/active_task.py:941-951`) marks FAILED on *any* exception from
`executor.cancel` while the producer runs, and cancels the producer in `finally`. Koog's default `AgentExecutor.cancel`
throws `A2ATaskNotCancelableException` without touching the agent (`agent/AgentExecutor.kt:154-160`). Python's rule
would then turn every "cancel not supported" into FAILED plus a killed agent. So the prototype keys on "the executor
stopped the agent" (`isCancelled`). `testUnsupportedExecutorCancelLeavesAgentRunning` checks this. It is a deliberate,
documentable divergence from Python.

The `failureMessage` KDoc (`A2AServer.kt:982`) says `error` is "the exception the agent's job failed with". It would
need to mention the cancel case, or this path should use the generic message only. If the CancelTask caller is itself
cancelled, `join()` throws and FAILED isn't written. A second CancelTask still recovers through the forced CANCELED.
Python has the same residual for `CancelledError`.

## Recommended fix directions

1. **One mechanism in `TaskEventStream`: "once a `TaskEvent` write starts, the stream finishes the publish by itself,
   and a terminal state is final."**
   - What: non-cancellable `persistAndDeliver`, plus `isTerminated` checked in `publish`, plus `interruptAll` on a write
     that failed other than with `TaskOperationException`.
   - Covers: SRV-STREAM-01, SRV-STREAM-02, INT-FLOWS-01, INT-FLOWS-02, INT-STORAGE-01.
   - Cost: about 50 lines in one file, one new error constant, and KDoc updates:
     - `TaskEventStream.kt:73-76` (in the prototype);
     - the Suspend paragraph in `StreamDeliveryConfig` ("a cancelled publisher still waits");
     - `TurnEventProcessor.sendTaskEvent` `@throws` (`TurnNotActiveException` once the task is terminal; storage
       exceptions);
     - the `TaskStorage.update` contract (above).
   - Behavior change: cancelling a publisher no longer interrupts delivery. Under Evict, CancelTask may take up to one
     eviction timeout. Under Suspend, a cancelled CancelTask waits for a stuck reader.
   - Rules out: error-closing on cancellation (SRV-STREAM-01 (a)).
   - Tests: rewrite the 3 hanging tests to the new contract:
     - the cancelled publisher keeps the lock until the stuck reader is unsubscribed;
     - the unreached subscriber receives COMPLETED;
     - the cancelled CancelTask still delivers CANCELED once the stuck reader moves.

     Write them so that a regression fails instead of hanging the JVM: no `cancelAndJoin` on a publisher before
     unblocking its reader.
2. **SRV-TURN-01: the hybrid monitor** (end the turn and free the slot at once, keep the processor and stream until the
   agent stops).
   - Cost: about 12 lines. Fix the KDoc of `TurnManager.shutdown` (`:829`): "running turns end at once; `Turn.join()`
     returns once their cancelled agents stop".
   - Rules out: plain (a), which hangs a queued follow-up.
   - Alternative if this branch isn't wanted: KDoc-only (b).
3. **INT-FLOWS-03: FAILED after an executor cancel that stopped the agent and threw.**
   - Cost: about 20 lines in `onCancelTask`.
   - Better placed in the `TurnManager.cancelTask` that SRV-API-03 proposes, next to the other turn-layer rules it
     depends on (`isCancelled` ⇒ outcome `Completed` ⇒ nobody else marks the task).

## Remaining open questions for the user

1. **Suspend mode and cancellation.**
   - With fix 1, a cancelled publisher (including a CancelTask whose client gave up) waits for a stalled Suspend reader.
   - Options: (i) accept and document it. Suspend already means "slow readers hold up everyone", and Evict is the
     default. (ii) Under Suspend only, error-close the unreached subscribers when the publisher is cancelled.
   - Recommendation: (i). (ii) adds per-subscriber tracking for an opt-in mode and brings back the blocking-requester
     error.
2. **INT-FLOWS-03 state: FAILED or CANCELED?**
   - Python marks FAILED. The user asked to cancel, but the cancel failed.
   - Recommendation: FAILED, keyed on "the executor stopped the agent", which keeps the default "cancel not supported"
     harmless.
3. **SRV-TURN-01: hybrid or KDoc-only?**
   - Hybrid gives agents a working shutdown cleanup and a true `Turn.join()`, for one more branch in the monitor.
   - Recommendation: hybrid. KDoc-only is acceptable, since the issue occurs only after shutdown.
4. **INT-STORAGE-01: server defense in addition to the contract?**
   - Contract-only is free but leaves streams hanging with a storage that breaks it.
   - Recommendation: both. The defense is about 15 lines and only runs on a failed write.
