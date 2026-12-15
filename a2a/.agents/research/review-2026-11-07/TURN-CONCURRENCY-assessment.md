# Turn-layer concurrency: can TurnManager be simplified? Can `withTaskProcessor` go private?

**Sources checked:** koog `eugenethedev/a2a-1.0` @ `52089b534` (worktree, comments before K1); A2A spec v1.0.1
(`.agents/research/review-2026-11-07/spec-v1.0.1/specification.md`); a2a-python local checkout, `main` @ `a8e12763c`.
The python checkout was **not refreshed**: the worktree sandbox blocks git commands on other repositories.
**Confidence:** high for the inventory, the requirements and the prototype (it compiles, and the suite plus the stress
test pass). Medium for the effort estimates of options not prototyped.

## Verdict

**Partly. The core is genuine; the extras around it are accidental and can go.** Three per-task mechanisms are each
forced by a separate requirement, and Python needs the same three:
- the **turn slot**: one turn at a time, in FIFO order;
- the **turn gate**: a cancel against turn start and turn end;
- the **stream lock**: ordered persist and fan-out, and an atomic snapshot.

None of them can be merged into another without a reentrant lock or an actor rewrite. What can go is accidental, and
the prototype removes it with no behavior change:
- the generic `withTaskProcessor` API. It is inlined into `cancelTask` and gone, with its leakable `publish` callback,
  the `isBlockRunning` flag, and one exception to the "no callbacks under our locks" rule;
- `KeyedMutex`, with its hidden global internal lock (lock 5b in the current comment) and the second per-task map;
- the gate living on `TaskEventStream` (Architecture #7). The slot and the gate now live in one per-task `TaskEntry`,
  next to the stream and the ref count.

The gain is mostly in concepts, not lines:
- `TurnManager` code goes from 533 to 527 lines, and comment lines drop by about 28;
- one test is removed, as it only tested the leaked `publish`;
- the lock list goes from 5 levels with 2 leaf locks to 5 levels with 1 leaf lock.

The comment's real problem is wording, not logic. "A follow-up holding or waiting for it may wait for the very turn a
withTaskProcessor block must end" means this: a cancel must not queue on the slot behind the turn it cancels. A draft
in plain words is below.

**Recommended path:** (a) + (b2) + (c2) as prototyped (patch: `TURN-CONCURRENCY-prototype.patch`), then (e), the new
comment. Optionally (f), folding the processor lock into the stream lock, later. Do not do (b1), (c1), (c3) or (d).

## 1. Inventory

Path prefix: `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/`. Line numbers are those at `52089b534`.

### Locks

| Lock | Guards | Breaks without it (concrete interleaving) | Taken by, held for | Real or accidental |
|---|---|---|---|---|
| `turnSlots` (`KeyedMutex<String>`, fair). `TaskEntry.turnSlot` in the prototype. `turn/TurnManager.kt:283`, `:428`, `:668`. | "At most one turn per task", plus FIFO start order. | Two SendMessage requests for task T: both read T as INPUT_REQUIRED and both launch agents. Their events interleave, both snapshots are the same, and the order is lost. `TurnManagerTest.testFollowUpsWaitForRunningTurnAndStartOneAfterAnotherInArrivalOrder`, `testFollowUpCancelledWhileWaitingNeverStartsAndDoesNotBlockNextOne`. | Only `startTurn`. Held from `startTurn` until the monitor's teardown: the whole turn, possibly minutes. | **Real** (user decision A1). |
| `KeyedMutex.mapMutex` (`agents-utils/.../lock/KeyedMutex.kt:37`) | The map of per-key mutexes and their ref counts. | Nothing: it only exists because the slots live in their own map. | Every lock/unlock of a slot. Very short, global. | **Accidental.** The prototype removes it. |
| `processorGate`, the "turn gate". `TaskEntry.turnGate` in the prototype. `turn/TaskEventStream.kt:228`; `turn/TurnManager.kt:448`, `:642`, `:808`. | Three links. The pair (`turns[taskId]`, whether the turn's processor is open). The task read at turn start up to the turn's launch. The task read in a cancel up to the end of the cancel. | (i) A cancel of an idle task reads "no turn" and creates a standalone processor. Meanwhile a SendMessage for the task reads it as INPUT_REQUIRED and launches its agent. The cancel publishes CANCELED, and the new agent runs on uncancelled, with all its sends rejected (`A2AServerCancelTest.testFollowUpStartedDuringIdleCancelIsRejectedAndNeverRuns`, `testCancelOfRunningTurnRejectsFollowUpWaitingForIt`). (ii) A cancel gets the running turn's processor, then the agent returns and the monitor closes the processor and the requester's view. The executor's CANCELED is rejected or never reaches the requester (`testCancelRunningTaskEndsRequesterWithCanceledTaskWhenExecutorCancels`, `testCancelRacing*`, `TurnManagerTest.testJoinReturnsOnlyAfterTurnTeardown`). (iii) The turn snapshot isn't "as of right before the turn's first event". | `startTurn` (short: read, open the view, the admission check, the inline config save, launch, register). The monitor's turn end (`endTurn`; may publish FAILED and wait for a slow collector). `cancelTask` (long: `AgentExecutor.cancel` + `cancelAndJoin`). | **Real.** Its placement on the stream is accidental (SRV-STREAM-03). |
| Stream lock (`TaskEventStream.mutex`, `turn/TaskEventStream.kt:214`) | The storage write, `isTerminated`, the `onPersisted` order, fan-out, and the subscriber set. | Agent A writes E1 while the forced CANCELED of a cancel writes E2. Stored E1,E2 but delivered E2,E1, or in different orders on different streams (spec §3.5.2). Subscribe reads the snapshot while E is written: E is missed or repeated. A late CANCELED overwrites COMPLETED. | Every `publish`, `subscribe`, `openTurnView`, `endTurn`. Held for the write and the delivery (it may wait for a Suspend collector, or an Evict timeout). | **Real.** |
| Processor lock (`TurnEventProcessor.turnMutex`, `turn/TurnEventProcessor.kt:104`) | `isTaskEventSent`, `pendingFollowUpMessage`, the single-Message rule. | The agent sends from two child coroutines: two Messages both pass `isOpen`, so two replies. Or two status updates both persist the user message (`appendHistory` twice, and the status message is moved twice). | Every agent send, and executor-cancel sends through it. Held for one validated publish, including the wait for the stream lock. | **Real need, but its layer is optional.** See (f): the stream lock already serializes every send of the task. |
| `registryMutex` (global, `turn/TurnManager.kt:297`) | The entry map with its ref counts, `turns`, `isDraining` plus the admission increment. | (1) An entry is dropped while being acquired: two streams for one task, so no common order. (2) The drain sees `admittedTurns == 0`, then a turn is admitted. | Everyone. Short and non-suspending. | **Real.** It keeps `getTurn` and `activeTurns` from waiting on any task. |
| Push queue lock (`notifications/PushNotificationDispatcher.kt:86`) | The task and config queues, the worker count. | Lost or reordered pushes, and a wrong `awaitIdle`. | `enqueue` (under the stream lock, from `onPersisted`), the routers and the workers. Bookkeeping only, never during a send. | **Real** (push never blocks). Leaf. |

### Flags and atomics

| Flag or atomic | Why it exists | Real or accidental |
|---|---|---|
| `TurnEventProcessor.isOpen` (`AtomicBoolean`, `:97`) | The monitor closes the processor without its lock, so a send stuck on the stream lock can't delay the turn's end. | Real. |
| `TaskEventStream.isTerminated` (stream lock, `:221`) | A terminal state is final (P2). | Real. |
| `Subscriber.isEnded` (CAS, `:157`) | A subscriber is ended exactly once, by the stream or by the shutdown, so a shutdown never drops a buffered terminal event (C2 D8). | Real. |
| `isDraining` (`@Volatile`, written under the registry lock) and `admittedTurns` (`MutableStateFlow`) | The decisive admission check, and a drain that is final at zero (C2). | Real. |
| `shutdownSignal` (`Job` handler list) | The forced phase ends the channels without taking any lock (D8). | Real. |
| `TurnOutcomeRecorder.isEventPublished` (`@Volatile`) | `endsFailed` runs before the gate, so that `failureMessage` runs under no lock. | Real, follows from R11. |
| `StreamEntry.holders` | Idle tasks hold no memory. | Real. |
| `isBlockRunning` (plain var, `:821`) | Exists only because `withTaskProcessor` hands out a `publish` that can leak. | **Accidental.** The prototype removes it. |

## 2. Requirements that force the design

| # | Requirement | Source | Forces |
|---|---|---|---|
| R1 | The turns of a task never overlap and start in FIFO order. | **User decision** A1 (`state.md:226-227`). The spec is silent. Python does the same: `_request_queue` + `_request_lock` (`active_task.py:671-677`). | Slot |
| R2 | CancelTask runs while a turn is running and interrupts it. The executor gets the running turn's processor (or a standalone one when the task is idle), and the requester sees the cancellation. | Spec §3.1.5 ("attempt to cancel", TaskNotCancelable, `specification.md:264-283`). The algorithm is **our decision** (`state.md` "Decisions recorded" 3.10, M8e B6). Python also holds a per-task lock (`_lock`) around `executor.cancel` (`active_task.py:915-955`). | Gate, plus "the cancel must not take the slot" |
| R3 | A turn waiting to start, or starting, during a cancel sees the result of the cancel and is rejected if the task is canceled. | Spec: a message to a terminal task gets UnsupportedOperation (`specification.md:175`). The linearization is **our decision** (B1, `state.md:346`). | Gate |
| R4 | Subscribe starts with a snapshot, with nothing missed or repeated after it. | Spec §3.1.6 MUST: the Task is the first event (`specification.md:311`). "Nothing missed or repeated" is **our choice**: Python taps the queue first and then reads, so it can repeat (`active_task.py:805-816`). | Stream lock |
| R5 | Events are persisted before delivery, in storage order, and every stream gets the same order. | Spec §3.5.2 MUST (`specification.md:683`, `:691-692`). Persisting first is **our choice**. | Stream lock |
| R6 | Delivery can't be cancelled once the write has started. | **User decision** D-S1 (ITEM3-verify). | `NonCancellable` under the stream lock |
| R7 | Back-pressure per subscriber (Suspend or Evict). | **User decision** (2026-12-07, `state.md:122`). Spec: "Closing one stream MUST NOT affect other active streams" (`:693`). | Fan-out under the stream lock |
| R8 | Push never blocks the agent or the streams, and keeps the order per config. | **Our design** (decision 3.13, M8e, SRV-PUSH fixes). | Push queue lock, a leaf |
| R9 | Shutdown: the admission check is decisive, the drain covers the admitted turns, the forced phase is lock-free. | **User decisions** C2 D1-D8 (`state.md:223`). | Registry lock, `admittedTurns`, `shutdownSignal` |
| R10 | Storage I/O blocks only its own task. | **Our choice** (M8a3; decision D-5 in `state.md` "Decisions recorded"). | No storage I/O under the registry lock |
| R11 | The `failureMessage` hook runs under no lock. | **User decision** (H1, the design rule). | `endsFailed` before the gate |
| R12 | A terminal state is final. | **User decision** P2 (ITEM3). | `isTerminated` |

## 3. `withTaskProcessor`

- **Call sites:** one in production, `cancelTask` (`TurnManager.kt:870`). Five in tests, all in `TurnManagerTest`:
  - `testWithTaskProcessorReadsTaskUnderGate` (`:231`, `:239`);
  - `testJoinReturnsOnlyAfterTurnTeardown` (`:283`): it holds the gate;
  - `testServerPublishAfterWithTaskProcessorReturnsFails` (`:309`): it only tests the leaked `publish`;
  - the `stickStream` helper (`:330`): it holds the gate and the stream lock, and is used by
    `testStuckFanOutOfOneTaskDoesNotBlockOtherTasks` and `testCancelledStartTurnReleasesReservation`.
- **Can it be private?** Yes, and better still, inlined. The tests only need "hold the gate" and "send through a
  standalone processor under the gate", and `cancelTask`'s `executorCancel` gives them both.
- **What disappears:**
  - the generic `<T>` block API and its ~35-line KDoc;
  - the `publish` lambda: `cancelTask` calls `stream.publish(event, ctx)` itself;
  - `isBlockRunning` and its `check`, and the event-taskId `require`;
  - one of the two "callbacks under the gate" in the design rule;
  - one test.
- **Prototype:** `cancelTask` = acquire, gate, read, terminal check, pick the processor, then the private
  `cancelUnderGate(...)`. The algorithm is unchanged.

## 4. Options

| Option | Steps | What disappears | Risk, and the tests that guard it | Effort | Recommendation |
|---|---|---|---|---|---|
| (a) Inline `withTaskProcessor` into `cancelTask` | As in §3. | See §3. | Low. The 35 tests in `A2AServerCancelTest`, the 4 rewritten `TurnManagerTest` tests. | S (done) | **Yes** |
| (b1) Merge the gate and the stream lock | — | One lock. | **Not feasible.** `cancelTask` holds the gate while `AgentExecutor.cancel` sends through the processor, which takes the stream lock. A `Mutex` isn't reentrant, so this deadlocks. A fix needs a reentrancy marker in the coroutine context, or an "already locked" publish path the agent-facing processor can't know about. It would also make every agent send wait behind a running cancel's `cancelAndJoin`. | — | No |
| (b2) Move the gate into the per-task entry (REVIEW Architecture #7) | `TaskEntry(stream, turnSlot, turnGate, holders)`; `acquire` returns the entry. | `TaskEventStream.processorGate` and its TurnManager-specific KDoc; the coupling between the classes. | Low, a pure move. | S (done) | **Yes** |
| (c1) Remove the slot | — | — | Breaks R1. The gate can't be held for a whole turn, because a cancel must get in during the turn. Python has the same split (`_request_lock` and `_lock`). | — | No |
| (c2) Move the slot into the per-task entry, drop `KeyedMutex` | A waiting turn pins the entry (`acquire` before `turnSlot.lock()`). The monitor unlocks, then releases. | `KeyedMutex`, its global internal lock, the second map keyed by task id, the `entry.stream === stream` identity check. | Low. A waiting turn now pins one small stream object. `testFollowUps*`, `testCancelledStartTurnReleasesReservation`, `testTurnOfOtherTaskDoesNotWaitForBusyTask`, stress. | S (done) | **Yes** |
| (c3) One per-task queue that runs turns and cancels in turn | — | Slot and gate, nominally. | A cancel must overtake the queued turns and enter during the running turn, so the queue needs a priority lane plus a "turn running" state. That rebuilds both locks by hand. | M | No |
| (d) An actor per task (mailbox: StartTurn, TurnEnded, Cancel, Subscribe, Publish) | — | Stream lock, gate, slot and processor lock, in exchange for a mailbox and a state machine. | `AgentExecutor.cancel` is user code that sends through the processor. If the actor ran it inline, it would wait on itself, so it must run outside the actor while the actor buffers StartTurn and TurnEnded: the gate again, as state. A Suspend collector blocks the actor just as it blocks the stream lock. The registry stays (actor lifetime), and the forced shutdown must bypass the mailbox. | L, high (a rewrite of ~600 lines and most turn-layer tests) | No (see below) |
| (e) Rename and rewrite the comment | Draft below. | "follow-up", "processorGate", the dense item 1. | None. | S | **Yes, with (a), (b2), (c2)** |
| (f) Fold the processor lock into the stream lock | The processor's checks and state updates (non-suspending) run inside `stream.publish`'s critical section. | Lock level 3, and the sentence "the agent takes it, then the stream lock, without the gate". A late send after `close()` is then rejected deterministically. | Medium. The stream calls back into processor state under its lock (cyclic, and against the design rule even though it is internal). It also works against #7's "the stream only persists and broadcasts". Guarded by `TurnEventProcessorTest` and the turn-type and single-message tests. | M | Optional, later |

**Python model, for (d).** Python is not a pure actor either (`src/a2a/server/agent_execution/active_task.py`):
- `_request_lock` serializes requests; it is released by the consumer on `_RequestCompleted` (`:14-22`, `:244`, `:677`).
- `_lock` covers the lifecycle: start, subscriber count, cleanup, and it is held around `executor.cancel` (`:532-537`,
  `:915-955`).
- A single `EventConsumer` task persists and fans out (`:108`).

That is the same three mechanisms as ours, with the consumer task in place of the stream lock. Python buys its
simplicity with weaker guarantees, each of which conflicts with one of our decisions:
- subscribe taps, then reads, so it can repeat an event (R4);
- a cancel's terminal write may not reach the open streams (docstring `:888-892`);
- delivery is Evict-only, with no Suspend option (R7);
- a cancel kills the whole ActiveTask and drops the queued requests (`:952`, `:741`), instead of rejecting them (R3).

## 5. Prototype ((a) + (b2) + (c2))

- **Files:** `turn/TurnManager.kt`, `turn/TaskEventStream.kt`, `turn/TurnManagerTest.kt`; 3 files, +133/−178. The
  patch is in `TURN-CONCURRENCY-prototype.patch`, against `52089b534`, before K1. Comment edits are minimal, and since
  K1 rewrites the same comments, re-apply the code part by hand.
- **Test changes:**
  - `testWithTaskProcessorReadsTaskUnderGate` → `testCancelTaskReadsTaskUnderGate`: the second cancel waits for the
    gate and then fails with NotCancelable, without calling its executor;
  - `testJoinReturnsOnlyAfterTurnTeardown`: the executor now sends CANCELED, and the view expects it;
  - `stickStream`: the executor sends WORKING and then throws, so no CANCELED is forced;
  - `testServerPublishAfterWithTaskProcessorReturnsFails` is deleted.
- **Results:**
  - `:a2a:a2a-server:jvmTest --rerun-tasks`: **314 run / 3 skipped / 0 failed**, run twice. The baseline is 315/3;
    the difference is the deleted test.
  - Stress, `A2A_STRESS_TESTS=true`: **610/610**.
  - `ktlintCheck`: green.

## 6. Draft lock comment (above `TaskEntry`)

```kotlin
/*
 * Locks, in the order they are taken: a lock is never acquired while holding one that comes later in this list.
 *
 * 1. Turn slot (TaskEntry.turnSlot), per task: one turn at a time. startTurn takes it, and the turn keeps it until it
 *    has ended, so a second SendMessage for the same task waits here, in arrival order, for the running turn.
 *    cancelTask and subscribe never take it: a cancel must reach the running turn, not queue behind it.
 * 2. Turn gate (TaskEntry.turnGate), per task: held briefly while a turn starts and while it ends, and for the whole
 *    of cancelTask. So a cancel either sees the running turn, which can't end until the cancel is done, or sees no
 *    turn, and then no turn starts until the cancel is done; a turn waiting to start then finds the task canceled.
 * 3. Processor lock (TurnEventProcessor), per turn: makes each send's check and publish one step. The agent takes it
 *    without the gate; cancelTask takes it under the gate when the executor sends through the turn's processor.
 * 4. Either the registry lock (one for all tasks; short, never suspends) or the stream lock (per task: storage write,
 *    delivery to every stream, subscriber set), never both, so a task stuck on a slow reader blocks no other task.
 * 5. The push queue lock (one for all tasks): queue bookkeeping only, taken under the stream lock.
 *
 * Storage I/O runs only under per-task locks (the gate and the stream lock), so a slow storage delays only its task.
 */
```

## Open questions

1. Go ahead with (a) + (b2) + (c2) + (e) as one slice? It changes turn-management internals (`a2a/CLAUDE.md` requires
   the user's OK), but no behavior.
2. `stickStream` now stalls the stream through a cancel whose executor throws. Is that acceptable, or should the turn
   layer keep a test-only hook?
3. Explore (f), folding the processor lock into the stream lock, which removes one more lock level?
4. `a2a-core/src/commonTest/.../utils/KeyedMutexTest.kt` tests `agents-utils`' `KeyedMutex`. Once nothing in a2a uses
   it, delete or move the test?
5. The python checkout couldn't be pulled from this sandbox; re-check `active_task.py` on a fresh `main`.
