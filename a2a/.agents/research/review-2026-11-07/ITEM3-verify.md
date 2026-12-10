# Item 3 re-verification: cancellation during delivery, terminal finality, D-S1..D-S7

**Sources checked:** Koog `a2a/` @ `86e3b9639` (HEAD). The review was written at `d487f7b98`. A2A spec @ tag `v1.0.1`
(`3303592`, read with `git show`; `main` @ `33e0c1a` has no relevant change in `docs/specification.md`). a2a-python
`main` @ `3cf42e4` (`v1.4.0-14`, pulled 2026-12-07). Also `v1.3.0`, which Koog's Python test server pins
(`test-python-a2a-server/pyproject.toml`). TCK: not re-checked; the TCK statements below come from V-STREAM (a2a-tck @ `104a7b4`).
**Confidence:** high for the Koog facts: code read in full, and the old and new code diffed. Medium-high for the
failure scenarios: the code paths are byte-identical to the ones the repros ran on, but I did not re-run the repros.

Paths: `S/` = `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/`, `T/` = `a2a-server/src/commonTest/kotlin/ai/koog/a2a/server/`,
`py/` = a2a-python `src/a2a/server/`, `spec` = `docs/specification.md@v1.0.1`.

## What changed since d487f7b98 (relevant to item 3)

- In `TaskEventStream.kt` only comments changed. `git diff -w`, with comment and blank lines filtered out, is empty.
  `persistAndDeliver`/`persist` (`S/turn/TaskEventStream.kt:316-337`) are the prototype's base text verbatim.
- `TurnManager.monitorTurn` (`S/turn/TurnManager.kt:585-655`) has the same code; only the comment format changed.
- The cancel algorithm moved from `A2AServer.onCancelTask` to `TurnManager.cancelTask` (`S/turn/TurnManager.kt:840-898`,
  in `aec32be98`). The logic is unchanged. It still catches only `TurnNotActiveException` (`:852-857`).
- `Turn` and `TurnManager` are now `internal` (`S/turn/Turn.kt:36`). `Turn.join()` has no caller in the main code
  (grep shows only `Turn.kt:74`). So SRV-TURN-01's wrong guarantee is internal now.
- `TurnEventProcessor` is still a public class. Its isOpen handling is unchanged (`S/turn/TurnEventProcessor.kt:162-184`).
- `Task.apply` (`S/tasks/TaskEvents.kt:41`, `86e3b9639`) does **not** reject updates to a terminal task, so it doesn't
  close the overwrite path.
- `TaskStorage.update` (`S/tasks/TaskStorage.kt:53-69`) now lists when `TaskOperationException` is thrown. It still
  doesn't say what any other exception means.
- The 3 tests that pin the old behaviour still exist:
  - `T/turn/TaskEventStreamTest.kt:432` (`testCancelledPublisherReleasesStreamLock`);
  - `:454` (`testPublisherCancelledDuringTerminalFanOutStillClosesEverySubscriber`, which asserts the gap: `other` gets `emptyList()`);
  - `T/A2AServerCancelTest.kt:185` (`testCancelRequestCancelledDuringForcedCanceledFanOutStillEndsSubscribers`, where `other.events == [stored]`, without CANCELED).

## Sub-problems

### P1. Gaps when a publisher is cancelled mid-fan-out (SRV-STREAM-01, INT-FLOWS-02). Still true: **yes**
- **Evidence:**
  - `persist` is `NonCancellable` (`TaskEventStream.kt:334`), but `fanOut` is not (`:319-320`).
  - The `finally` only closes subscribers for a terminal event (`:321-326`).
  - The KDoc presents the gap as the design (`:92-94`). It contradicts the public `StreamDeliveryConfig` KDoc:
    "Events of a task reach every stream in the same order" (`S/StreamDeliveryConfig.kt:14`) and Suspend "Never drops
    an event" (`:30`).
- **Scenario:** CancelTask's `agentJob.cancelAndJoin()` (`TurnManager.kt:869`, or the executor's own call) cancels an
  agent whose fan-out is waiting for a slow Suspend subscriber, or for a full Evict queue within its timeout. The
  subscribers it hasn't reached miss an event that is already stored. If that event is terminal, they end cleanly
  without it.
- **Streaming requester:** the view is closed normally, and the outcome is `Completed`. `emitTurnEvents` then returns
  without the terminal event (`S/A2AServer.kt:497-520`).
- **Repro:** the gap is pinned as intended in the tree (`TaskEventStreamTest.kt:454`, `A2AServerCancelTest.kt:185`).
  The SRV-STREAM repro (`.kt.txt`) is not in the tree.
- **Spec:**
  - §3.5.2: "Events MUST be broadcast to all active streams" and "Each stream MUST receive the same events in the same
    order" (`spec:691-692`), MUST, all bindings, so it applies to JSON-RPC.
  - §3.1.6: "The stream MUST terminate when the task reaches a terminal state" (`spec:309`).
- **Python:** storage and fan-out run in the consumer task, not in the agent's producer:
  - the consumer handles each event (`py/agent_execution/active_task.py:255-290`) and enqueues it for subscribers
    (`:434-453`);
  - subscribers are fed by a separate dispatch loop: `py/events/event_queue_v2.py:113-130` (dispatch loop) and
    `:248-253` (enqueue);
  - so cancelling the producer (`active_task.py:950-951`) can't cut the delivery of an event the consumer already took.
    This is the same property as fix (b).
- **Prototype:** applies cleanly in code (identical base). The KDoc hunk must be redone, since that paragraph is now
  its own `####` subsection at `:86-94`. The prototype's single-line `/** … */` KDocs break the new comment rules
  (`a2a/CLAUDE.md`, "Start every KDoc on a new line"). The imports `TaskOperationException` and
  `TurnNotActiveException` are needed.

### P2. A terminal state can be undone (SRV-STREAM-02, INT-FLOWS-01). Still true: **yes**
- **Evidence:**
  - `sendTaskEvent` sets `isOpen=false` only after `publish` returns (`TurnEventProcessor.kt:182-184`). On a cancelled
    publish it rethrows at `:169-172`, so the processor stays open.
  - The stream has no finality check (`TaskEventStream.kt:272-309`).
  - `cancelTask` accepts the executor's CANCELED and re-reads CANCELED (`TurnManager.kt:852-897`).
- **Scenario:**
  1. CancelTask reads WORKING.
  2. The agent persists COMPLETED, and its fan-out is stuck on a slow subscriber.
  3. The executor's `agentJob?.cancelAndJoin()` (the KDoc example `S/agent/AgentExecutor.kt:141`, the TCK SUT
     `TckAgentExecutor.kt:159`, the test executor `TestAgentExecutor.kt:144`) cuts the fan-out.
  4. `sendTaskEvent(CANCELED)` goes through the still-open processor and overwrites COMPLETED. CancelTask returns
     success.
- **Repro:** `INT-FLOWS-repro-flows.kt.txt` (`reproCancelOverwritesCompletedAfterInterruptedTerminalFanOut`), not in
  the tree. `A2AServerCancelTest.kt:340` covers only the race without a slow subscriber, which passes.
- **Spec:** `TaskNotCancelableError` covers a task that "has already reached a terminal state like `TASK_STATE_COMPLETED`"
  (§3.3.2 table, `spec:556`; §3.1.5 `spec:278`). This is a defined error, not an RFC keyword (as V-SPEC said).
- **Python:** fixed exactly this bug in `ac48ce1` "prevent failed cancel from overwriting terminal task state (#1405)",
  released in v1.4.0, **not in v1.3.0**:
  - the consumer drops status and artifact updates for an already-terminal task (`active_task.py:264-278`);
  - `_mark_task_as_failed` skips terminal tasks (`:1100-1121`).

  The citation in V-STREAM/INT-FLOWS (`default_request_handler_v2.py:555-560`) is wrong at both v1.3.0 and main.
- **Prototype (the terminated flag):** applies cleanly (`publish` `:272-277`, `persistAndDeliver`).

### P3. A storage `update` that commits and then throws (INT-STORAGE-01). Still true: **yes**
- **Evidence:** `persist` (`TaskEventStream.kt:334-337`) throws before `onPersisted`, the fan-out, and `closeAll`.
  `markFailed` then sees a terminal task and writes nothing (`:373-376`).
- **Scenario:** the storage commits COMPLETED and then throws `IllegalStateException`. Every SubscribeToTask stream
  hangs; heartbeats keep the connection alive until shutdown. The requester gets the raw -32603.
- **Repro:** `INT-STORAGE-repro-storage-integration.kt.txt` (`reproUpdateThatThrowsAfterApplyingTerminalLeavesSubscriberHanging`),
  not in the tree.
- **Already "outcome unknown" in Koog:** `TurnEventProcessor` calls `onPublished()` on every failed publish "since the
  storage may have been written by then" (`TurnEventProcessor.kt:51-52`, `:169-171`).
- **Spec:** §3.1.6 MUST terminate at a terminal state (`spec:309`). Today the streams hang instead.
- **Python:** any consumer failure, storage errors included (`active_task.py:144-159`):
  - re-reads the task and writes FAILED unless it is terminal (`_write_failed_status`, `:162-200`);
  - in a `finally`, enqueues the error to every subscriber, so the streams end with an error.

  This matches the prototype's `interruptAll` (end with an error, re-read the terminal state). Python also writes FAILED
  itself; Koog leaves that to the turn's `markFailed`.
- **Prototype:** applies cleanly. The ErrorInfo reason `STREAM_INTERRUPTED` is new and visible on the wire. It extends
  the Q11 pattern (`SLOW_CONSUMER`/`SERVER_SHUTDOWN`) and doesn't reverse it.

### P4. Executor `cancel` stops the agent, then throws (INT-FLOWS-03). Still true: **yes**
- **Evidence:** only `TurnNotActiveException` is caught (`TurnManager.kt:852-857`). A cancelled agent job counts as
  `Completed` (`S/turn/Turn.kt:118-119`), so `markFailed` never runs.
- **Scenario:** the executor does `cancelAndJoin`, then its CANCELED is rejected (wrong contextId) or its storage call
  throws. The task stays WORKING with no agent, and the blocking requester gets WORKING. A second CancelTask repairs it.
- **Repro:** `reproFailedExecutorCancelOrphansWorkingTask` (`.kt.txt`), not in the tree.
- **Python:** on *any* `Exception` from `executor.cancel` it calls `_mark_task_as_failed(e)` (FAILED unless terminal),
  re-raises, and in a `finally` always cancels the producer (`active_task.py:940-951`, `:1100-1121`). Python's
  `AgentExecutor.cancel` is abstract (`py/agent_execution/agent_executor.py:70`).
- **Prototype:** must be **ported**, not applied: the hunk targets `A2AServer`, and the code is now in
  `TurnManager.cancelTask`.
  - **What changed:** the prototype calls `failureMessage(...)` inside the `withTaskProcessor` block, i.e. **under the
    gate**. That breaks TurnManager's rule that "failureMessage … runs under no lock" (`TurnManager.kt:206-215`). It
    also breaks the public hook's KDoc, "holding no lock" and "Not called when … its job was cancelled (e.g. by
    CancelTask)" (`S/A2AServer.kt:897-914`).
  - **Port:** use `idGenerator.genericFailureMessage` only.

### P5. On shutdown a turn "ends" before its agent stops (SRV-TURN-01). Still true: **yes; the harm is smaller now**
- **Evidence:**
  - `agentJob.await()` throws as soon as the monitor is cancelled (`TurnManager.kt:597-602`), then
    `processor.close()`/`endTurn`/`release`/`unlock` run (`:627-647`).
  - Three internal docs are wrong: "the agent job has completed, so no supported send is in flight" (`:619-620`),
    "Running turns end once their cancelled agents stop" (`:966-967`), and `Turn.join()` "the agent job completed"
    (`S/turn/Turn.kt:69-72`).
- **Public docs:** already correct. "An agent that ignores cancellation may keep running after that" (`S/A2AServer.kt:1032`).
- **Scenario:** an agent's `finally { withContext(NonCancellable) { sendTaskEvent(...) } }` during shutdown is accepted
  or rejected (`TurnNotActiveException`) depending on timing.
- **Repro:** `SrvTurnReproTest.testShutdownEndsTurnBeforeAgentStops` (`.kt.txt`).
- **Python:** `DefaultRequestHandlerV2.aclose` → `ActiveTask.aclose` (`py/request_handlers/default_request_handler_v2.py:234-241`,
  `active_task.py:1003-1027`):
  - closes the queues `immediate=True` first, so the agent's cleanup events are **dropped**;
  - then cancels the producer and consumer and **awaits** them.

  So Python waits for the agent but doesn't persist its cleanup sends.
- **Prototype (hybrid):** applies cleanly (same code). The monitor's `admittedTurns` decrement (`:493-496`) then
  happens after `agentJob.join()`. That is harmless, since it runs only after shutdown.

## D-S items

| Item | Still applies | Python | Reverses a prior decision? | Docs only? |
|---|---|---|---|---|
| D-S1 | yes (P1) | delivery decoupled from the producer = (b) | no: matches decision 13 / D-5 Q1 ("Suspend keeps back-pressure"), and the public Suspend KDoc already lists CancelTask as paused (`StreamDeliveryConfig.kt:35`) | no |
| D-S2 | yes (P4) | FAILED on any cancel exception | no: consistent with "Executor crash → FAILED, generic message" (state.md "Decisions recorded") | no |
| D-S3 | yes (P5) | awaits the agent, drops its sends | no | KDoc-only option is docs |
| D-S4 | yes (P3) | error to subscribers + FAILED unless terminal | no; consistent with ITEM9 D6 (TaskOperationException = rejected) | contract-only option is docs |
| D-S5 | yes | the same (`default_request_handler_v2.py:503-536`, `get_task()` fallback `:536`; same at v1.3.0 `:464`) | **already decided**: D-1 "returns at first terminal/interrupted state (or end of turn)" | **yes** (+ an optional upstream issue) |
| D-S6 | yes | the same: `_request_queue.get()` then `_request_lock.acquire()`, no timeout (`active_task.py:671-677`) | no prior decision; a limit would be new design | **yes** |
| D-S7 | yes, once P2 is fixed | v1.4.0+: the post-terminal CANCELED is dropped, and CancelTask **returns the stored COMPLETED task without an error** (`active_task.py:264-278`, `:960-984`) | keep = consistent with decision 3.10 and pinned by `A2AServerCancelTest.kt:340` | keep = no code beyond P2 |

### D-S1: Suspend mode, a cancelled publisher waits for a slow reader
- **Options:**
  - (i) Accept and document it. **Recommended.** The public KDoc already promises "never drops" and "CancelTask
    paused".
  - (ii) Under Suspend, end the unreached readers with an error. Needs tracking per subscriber, and it fails the
    blocking SendMessage view, which is `Suspend(0)` (`A2AServer.kt:629`).
- **Cost (with P2 and P3, one slice):** `TaskEventStream.kt` about 50 lines of code plus KDoc (`:72-94`, `:311-337`),
  one new internal error and reason.
- **Public KDoc changes:**
  - `StreamDeliveryConfig.Suspend`: one sentence, "cancelling the publisher, e.g. a CancelTask whose client gave up,
    doesn't release it";
  - `TurnEventProcessor.sendTaskEvent` `@throws`: `TurnNotActiveException` once the task is terminal, plus storage
    exceptions.
- **Tests:**
  - rewrite the 3 pinning tests so that a regression fails instead of hanging the JVM: unblock the reader before any
    `cancelAndJoin`;
  - port the 11 V-STREAM tests. They need a 3-argument `startTurn` lambda, and the `@file:OptIn(InternalA2AApi)` must
    go. The fixtures still exist.
- **Public API:** no signature change.
- **Evict cost:** a CancelTask may take up to one Evict timeout (30 s by default).

### D-S2: executor cancel that stopped the agent and then threw
- **Options:**
  - (a) FAILED. **Recommended.**
  - (b) CANCELED.
  - (c) Python's rule: FAILED on any exception. Rejected: Koog's default `cancel` throws NotCancelable and leaves the
    agent running (`AgentExecutor.kt:173`), so (c) would fail every task whose agent doesn't support cancel.
- **Trigger:** key on `agentJob?.isCancelled == true`. Then `join`, re-read, publish FAILED if the task is
  non-terminal, and rethrow.
- **Message:** the generic message, **not** the `failureMessage` hook (see P4, lock rule). This differs from the
  prototype.
- **Cost:** about 20 lines in `TurnManager.cancelTask` (`:852-857`), a sentence in the `AgentExecutor.cancel` KDoc
  (`:116-170`, what happens when it throws), and 2 tests. Public API: KDoc only.

### D-S3: shutdown monitor
- **Options:**
  - (a) Hybrid. The agent's cleanup sends are persisted deterministically, and `Turn.join()` becomes true. About 12
    lines in `monitorTurn` plus 2 tests.
  - (b) KDoc-only. Fix `TurnManager.kt:619-620`, `:966-967`, and `Turn.kt:69-72` (all internal), and add one public
    sentence to `AgentExecutor`: "sends during shutdown cancellation may be rejected".
- **Recommendation:** still (a), but (b) is now a stronger alternative than in the review:
  - since `aec32be98` the wrong guarantee is internal only;
  - Python drops cleanup sends too.

  Choose (a) if agents should get a working shutdown cleanup.
- Plain "join before unlock" stays rejected: a queued follow-up would hang (V-STREAM run 3).

### D-S4: commit-then-throw
- **Options:**
  - (a) Server defence plus contract. **Recommended.**
  - (b) Contract only (`TaskStorage.update` KDoc). Free, but streams still hang on a storage that breaks the contract.
- **Cost of the defence:** about 15 lines (`interruptAll`). It shares `persistAndDeliver` with D-S1 and sets the P2
  flag, so it must ship in the same slice.
- **Contract text:** "`TaskOperationException` only if not applied; any other exception = outcome unknown: the
  server ends the task's streams with a resync error and doesn't push the event". Add it to `TaskStorage.kt:66-68`
  (public KDoc).

### D-S5: blocking SendMessage returns when the turn ends, also in WORKING
- **Code:** `A2AServer.kt:630-646`, documented in the public KDoc (`:570-573`, "or when the turn ends"). Pinned by
  `T/A2AServerSendMessageTest.kt:232`.
- **Spec:** contradicts itself:
  - §3.2.2 `spec:446` MUST wait for a terminal or interrupted state (likewise the proto's `return_immediately`
    comment, `a2a.proto:155-159`);
  - §3.1.1 `spec:180` "MUST return immediately"; §3.3.3 `spec:567`.
- **Recommendation:** no decision is needed, since D-1 already decided this.
  - Auto-fix: one sentence in `AgentExecutor.execute` (`:28-31`): "returning in a non-terminal, non-interrupted state
    ends a blocking SendMessage with that task state".
  - Ask only whether to file the §3.1.1 vs §3.2.2 conflict upstream. That is an external action.

### D-S6: a follow-up waits without limit for the running turn
- **Code:** `TurnManager.kt:415`, the KDoc at `:338-339`, and public `A2AServer.kt:582` ("starts once the previous turn …
  has ended").
- **Spec:** silent. §3.3.3 says agents "MAY accept additional messages" (`spec:567`).
- **Recommendation:** docs only (auto-fix). Add to `onSendMessage` "with no time limit, also with `returnImmediately`".
  Add to `AgentExecutor`: "don't send SendMessage/CancelTask for your own task from `execute` (deadlock)" (INT-FLOWS
  "Comments" section).
- A wait limit would be new API (a `startTurn` timeout); raise it only if the user wants one.

### D-S7: CancelTask racing a COMPLETED task
- **Options:**
  - (a) NotCancelable. **Recommended.** It is the spec's defined error (`spec:556`) and is already tested.
  - (b) Return the stored terminal task, as Python ≥ v1.4.0 does.
- **Dependency:** only P2's flag makes the race deterministic. Without it, the race can overwrite COMPLETED.
- **Cost:** (a) costs 0 beyond P2. (b) costs about 5 lines in `cancelTask` (`:861`, `:893-895`) plus test changes.
- The review's "as Python does" was based on Python main @ `28f8a62`. It still holds at v1.4.0, now through the
  #1405 drop.

## Dependencies and slicing

- **Slice A, "stream finality" (must ship together):**
  - D-S1 (non-cancellable delivery), the P2 terminated flag, and D-S4 (defence plus contract).
  - All edit `persistAndDeliver`/`publish`. `interruptAll` sets the flag. The flag is what makes D-S7 hold.
  - Includes the 3 test rewrites and the KDoc updates (`TaskEventStream`, `StreamDeliveryConfig`, `TaskStorage.update`,
    `TurnEventProcessor`).
  - The flag alone would fix the overwrite but leave the gaps. (b) alone would fix both triggers of P2, but not the
    storage trigger.
- **Slice B (can ride with A):** D-S2 in `TurnManager.cancelTask`. It is independent of A. With A, its `join()` may wait
  up to one Evict timeout, which is fine.
- **Slice C:** D-S3 in `monitorTurn`. Independent. If it ships with A, keep V-STREAM's
  `testShutdownUnblocksNonCancellableFanOut`: it shows that shutdown still unblocks the non-cancellable fan-out.
- **Docs bucket (no decision):** D-S5 and D-S6 sentences, plus `TaskEventStream.kt:322` and `:92-94`, which describe the
  gap as intended and become wrong once A ships. If D-S3 is (b), its KDoc fixes go here too.

## Discrepancies
- **Spec:** §3.1.1/§3.3.3 vs §3.2.2 (D-S5).
- **Python v1.3.0 vs v1.4.0:** Koog's test server (1.3.0) still has the overwrite bug that #1405 fixed. This doesn't
  matter for the client integration tests.
- **Python vs spec:** in the race, Python returns COMPLETED without `TaskNotCancelableError` (§3.3.2 table).
- **Earlier reports:** they cite the Python terminal invariant at `default_request_handler_v2.py:555-560`. That is wrong;
  it is at `active_task.py:264-278`, since v1.4.0.

## Open questions
- **`appendHistory` outside `NonCancellable`:** `TaskEventStream.kt:298-300` runs before `persistAndDeliver`. A
  commit-then-throw there leaves the user message stored, but the event isn't. No stream gap; flag for the storage
  item, not for this one.
- **TCK:** not refreshed. V-STREAM found no TCK test for cancellation races (CORE-CANCEL-002 covers only an
  already-terminal task).
