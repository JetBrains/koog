# SRV-STREAM: per-task event stream and TurnEventProcessor

Commit: d487f7b98. Files: `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/turn/TaskEventStream.kt`,
`a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/turn/TurnEventProcessor.kt` (context read:
`TurnManager.kt`, `Turn.kt`, `StreamDeliveryConfig.kt`, `A2AServer.kt` send/cancel handlers, `TaskStorage.kt`,
`InMemoryTaskStorage.kt`, `PushNotificationDispatcher.enqueue`). Tests skimmed: `turn/TaskEventStreamTest.kt`,
`turn/TurnEventProcessorTest.kt`, `A2AServerStreamDeliveryTest.kt`.

## Summary

The design is sound and well contained. `TaskEventStream` is a per-task broadcaster with one lock (the stream
lock) around persist, `onPersisted`, fan-out and the subscriber list. That lock makes ordering, snapshot+register
atomicity and persist-before-publish straightforward. Delivery is per-subscriber channels: `Suspend` uses `send`,
`Evict` uses `trySend` and then one shared `withTimeoutOrNull` round, evicting with `-32603 SLOW_CONSUMER` after
the queued events. Cancelling a channel without the lock (consumer gone, shutdown) unblocks a stuck fan-out.
`TurnEventProcessor` is a thin validator (turn mode, ids, closed state) on top of `publish`. I checked the
ordering, snapshot/live race, lock order (processor lock → stream lock; gate → processor lock → stream lock;
`onPersisted` takes only a leaf lock), eviction maths, `NonCancellable` + timeout interplay in `markFailed`, and
cleanup. They are correct.

The one real weakness is **publisher cancellation in the middle of a fan-out**. The event is already persisted,
but subscribers not reached yet stay subscribed and silently miss it, which breaks spec §3.5.2 "each stream MUST
receive the same events in the same order". On a terminal event they are closed *normally*, without the terminal
event. Also, a terminal send that throws after persisting leaves the processor open, so the agent can move a
terminal task back to WORKING. Both are confirmed with repro tests. The rest is Low/Nit: `processorGate` placement,
a validation-order slip, history order, and heavy duplicated KDoc.

## Findings

### SRV-STREAM-01 [Medium] [concurrency] A publisher cancelled mid-fan-out leaves silent gaps in other streams
- Where: `a2a-server/.../turn/TaskEventStream.kt:296-307` (`persistAndDeliver`), `:393-416` (`fanOut`),
  `:422-428` (`awaitOrEvict`); behavior described as intended at `:73-76`.
- Problem: `persist` is non-cancellable, but the fan-out isn't. If the publishing coroutine is cancelled while
  `fanOut` suspends, some subscribers lose the event. In `Suspend` mode, those are the subscribers after the one
  being waited for. In `Evict` mode, those are the full queues waiting in `awaitOrEvict`: the `coroutineScope`
  throws before the eviction loop runs, so they are neither delivered to nor evicted. They stay registered and get
  later events, so their stream has a hole and no error. For a terminal event, `closeAll()` in `finally` closes them
  with `close()` (no cause), so the SubscribeToTask/streaming flow *completes normally* without the terminal event.
  The client can't tell this apart from a proper end (`TurnManager.subscribe` just exits the `for` loop).
- Failure scenario: Evict (the default) with one lagging SubscribeToTask client whose queue is full. The agent
  publishes an artifact chunk (`append=true`), which waits in `awaitOrEvict` (up to 30 s). Then CancelTask runs
  `agentJob.cancelAndJoin()` (`A2AServer.kt:833`), or the agent's own `withTimeout`/sibling failure cancels the send.
  The chunk is stored and pushed, but the lagging client never gets it. It then receives `CANCELED`, or the next
  chunks if the agent goes on, so the artifact it rebuilds is corrupt and nothing tells it to resync. Spec
  (`a2a-protocol/docs/specification.md:690-693`, §3.5.2): "Events MUST be broadcast to all active streams… Each
  stream MUST receive the same events in the same order".
- Direction: make every addressed subscriber either receive the event or end with an error, even when the
  publisher is cancelled. In a `catch (CancellationException)`/`finally` of `fanOut`, close each addressed
  subscriber not yet handed the event with `slowConsumerError` (or a dedicated "stream interrupted" error with the
  same resync hint) and remove it. This is non-suspending, so it is safe in a cancelled `finally`. For a terminal
  event, close the reached ones normally and the others with that error. Update the class KDoc (`:73-76`) and
  `testPublisherCancelledDuringTerminalFanOutStillClosesEverySubscriber`, which currently pins the normal
  completion (`assertEquals(emptyList(), other.await())`).
- Confidence: Confirmed by repro. `SRV-STREAM-repro-cancelled-fanout.kt.txt`, tests
  `reproEvictCancelledPublisherLeavesSilentGap` (subscriber receives `[e1, e3, COMPLETED]`, `e2` missing, no error)
  and `reproSuspendCancelledPublisherLeavesSilentGapForOthers` (other subscriber receives `[e2, COMPLETED]`, `e1`
  missing). Command: `./gradlew :a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.turn.SrvStreamReproTest"`
  (JDK 17 flags from the brief, file placed in `a2a-server/src/commonTest/kotlin/ai/koog/a2a/server/turn/`).
  Result: 3/3 pass, i.e. the faulty behavior is reproduced.

### SRV-STREAM-02 [Medium] [correctness] A terminal send that throws after persisting leaves the processor open; the task can leave its terminal state
- Where: `a2a-server/.../turn/TurnEventProcessor.kt:156-178`; `TaskEventStream.kt:296-307`.
- Problem: `isOpen` is cleared only when `publish` returns normally (`:176-178`). If the terminal event is persisted
  and the fan-out then throws (cancellation as in -01), the processor stays open and the task is terminal in the
  storage. All subscribers are already closed by `closeAll()`. Nothing in the stream or the storage rejects later
  events for a terminal task (`InMemoryTaskStorage.update` applies status updates unconditionally), so the agent's
  next `sendTaskEvent` is persisted and pushed. The KDoc promise "an event with a terminal state closes the
  processor" (`:26`) and the server-wide invariant that terminal is final (startTurn/subscribe/cancel all rely on it)
  are broken.
- Failure scenario: a `Suspend` server, or `Evict` with an agent timeout shorter than the eviction timeout, with a
  slow subscriber. The agent runs `withTimeoutOrNull(5.seconds) { processor.sendTaskEvent(COMPLETED) }`, it returns
  `null`, and then the agent sends `WORKING`. The stored task is now WORKING after it was COMPLETED. Its subscribers
  were closed and push consumers saw COMPLETED then WORKING. New SubscribeToTask/SendMessage calls are accepted again.
- Direction: either (a) give `TaskEventStream` a cheap "terminated" flag, set in `persistAndDeliver` before the
  fan-out, which makes later non-`Task` publishes fail with `TurnNotActiveException`/`InvalidEventException`. This
  also covers the `withTaskProcessor` `publish` path. Or (b) have the processor close itself for a terminal,
  non-ignored event in a `finally` once the stream reports that it was persisted. (a) is simpler and is a real
  invariant check, not a per-path one.
- Confidence: Confirmed by repro (`reproInterruptedTerminalSendLeavesProcessorOpenAndTaskCanLeaveTerminalState`,
  same file and command: stored state ends up `TASK_STATE_WORKING`).

### SRV-STREAM-03 [Low] [architecture] `processorGate` lives on `TaskEventStream` but belongs to `TurnManager`
- Where: `TaskEventStream.kt:185-190`; used only in `TurnManager.kt` (`:395`, `:582`, `:737`).
- Problem: the stream never touches the gate. It is turn coordination (turn start/end vs. `withTaskProcessor`), and
  its KDoc talks about `TurnManager` internals. That contradicts the stream's own description ("the single place
  where events… are persisted and broadcast", "keeps no task state"), and it couples the two classes' lock
  documentation.
- Direction: move it to `TurnManager.StreamEntry` (the per-task registry entry, which already has the same
  lifetime), or to a small per-task holder that owns both the stream and the gate.
- Confidence: Confirmed (grep: no other use).

### SRV-STREAM-04 [Low] [correctness] `isTaskEventSent` is set before validation
- Where: `TurnEventProcessor.kt:144`.
- Problem: a task event rejected for a wrong contextId/taskId still flips the processor into task mode, so a later
  valid `sendMessage` fails with "Task has already been initialized in this turn". The task was never initialized.
- Direction: set the flag after the id checks, or after a successful/attempted publish.
- Confidence: Confirmed by reading.

### SRV-STREAM-05 [Low] [correctness] The user message is appended after agent-provided history when a task is created
- Where: `TaskEventStream.kt:270-274` (`event.history.plusIfAbsent(userMessage)`).
- Problem: if the agent's initial `Task` already carries history, e.g. agent messages produced while handling the
  request, the request's user message goes *after* them. A client rendering history then sees the reply before the
  question. For follow-ups the order is right, because the message is appended before the turn's first update.
- Direction: prepend when absent (`listOf(userMessage) + history`), or document the order.
- Confidence: Confirmed by reading. Impact depends on agents putting their own messages in `Task.history`.

### SRV-STREAM-06 [Nit] [simplification] `TaskEventStream.unsubscribe(channel)` doesn't use the stream
- Where: `TaskEventStream.kt:226-233`; callers `TurnManager.kt:480,682`, while `Turn.cancelEvents` calls
  `view.cancel()` directly (`Turn.kt:72`).
- Problem: it is `channel.cancel()` on an arbitrary channel behind a stream method. The two call styles for the
  same operation are inconsistent, and the KDoc claim "The subscriber is removed by the next fan-out, registration,
  or terminal event" describes `fanOut`, not this method.
- Direction: put a `Subscriber.cancel()` next to `close`/`endOnShutdown` and use it everywhere, or call
  `channel.cancel()` directly.
- Confidence: Confirmed.

### SRV-STREAM-07 [Low] [comments] Delivery/History/Push semantics are documented five times
- Where: `TaskEventStream.kt:43-109` (~65 lines), `TurnManager.kt:127-162`, `StreamDeliveryConfig.kt:6-72`,
  `Turn.kt:55-66`, `A2AServer.kt:448-463`, plus `TurnEventProcessor.kt:125-133`.
- Problem: the same rules (queue per stream, Suspend vs. Evict effects, lazy follow-up history, push after persist,
  cancelled-collector behavior) are restated in each place with slightly different wording. This is hard to keep in
  sync, e.g. finding -01 changes four of them. The internal class KDoc of `TaskEventStream` is much longer than the
  class needs. The AGENTS.md rule is "keep KDoc short; longer only for genuinely complex behavior": the locking
  invariants qualify, the History/Push restatements don't.
- Direction: keep the normative description in one place (public: `StreamDeliveryConfig` and `A2AServer`;
  internal: `TaskEventStream` for lock/ordering only) and link to it elsewhere.
- Confidence: Confirmed.

### SRV-STREAM-08 [Low] [tests] Coverage gaps and one test that pins questionable behavior
- `TaskEventStreamTest.testPublisherCancelledDuringTerminalFanOutStillClosesEverySubscriber` (`:450-472`) asserts
  that the unreached subscriber completes normally with no events (see -01).
- No test for a cancelled *non-terminal* fan-out (-01), or for a send after an interrupted terminal send (-02).
- No stream-level test that a failing `taskStorage.update` delivers nothing, doesn't call `onPersisted`, and leaves
  subscribers open. It may be covered end to end in `A2AServerSendMessageTest`, which overrides `update`, but the
  stream contract itself isn't pinned.
- No test of mixed delivery modes on one stream (Suspend(0) turn view of a blocking SendMessage plus Evict
  subscribers). The Evict deadline starts only after the sequential Suspend deliveries, which is worth one test.
- The remaining tests are focused. I found none that are needless.

## Interaction points

### SRV-STREAM-IP-01 With: SRV-TURN / TurnManager
- Assumption: at most one turn view at a time, and `openTurnView` only after the previous turn's `endTurn`.
  Otherwise `register` throws `IllegalStateException` (`TaskEventStream.kt:384`).
- To check: `endTurn` runs under the gate before the slot is released (`TurnManager.kt:582-601`), and `startTurn`
  opens the view under the gate while holding the slot (`:395-399`). This looks right; recorded so SRV-TURN confirms
  no other path opens a view.

### SRV-STREAM-IP-02 With: SRV-MSG / A2AServer, SRV-TURN / TurnManager.subscribe
- Assumption: every consumer of a subscriber channel cancels it when it stops reading. Otherwise a Suspend
  (rendezvous) view blocks the whole task.
- To check: done in `TurnManager.subscribe` `finally` (`:679-683`) and `onSendMessageCommon` `finally`
  (`A2AServer.kt:511-515`, `turn.cancelEvents()`). Blocking and `returnImmediately` SendMessage rely on
  `firstOrNull` aborting the flow so this `finally` runs. Any new consumer must do the same.

### SRV-STREAM-IP-03 With: SRV-TASKS / TaskStorage
- Assumption: `TaskStorage.update` either applies the event and returns, or throws without applying it.
- To check: the contract (`TaskStorage.kt:59-71`) doesn't say so. A storage that commits and then throws a
  non-cancellation exception produces an event that is stored but neither pushed (`onPersisted` is skipped) nor
  delivered. A terminal one then doesn't close the subscribers, which keep waiting forever for a task that is
  terminal in the storage. Either add "a thrown update must not have been applied" to the contract, or make the
  stream treat any `update` exception after a possible commit as "re-read and reconcile".

### SRV-STREAM-IP-04 With: SRV-PUSH / PushNotificationDispatcher
- Assumption: `onPersisted` (`dispatcher.enqueue`) is quick, non-cancellable and doesn't throw. It runs under the
  stream lock.
- To check: verified at `PushNotificationDispatcher.kt:59-79` (NonCancellable, leaf lock, launch). If it ever threw,
  the event would be stored but not delivered (same effect as IP-03).

### SRV-STREAM-IP-05 With: SRV-MSG / A2AServer.onCancelTask, SRV-TURN / withTaskProcessor
- Assumption: the `withTaskProcessor` `publish` path bypasses the processor, and nothing at stream level rejects
  events after terminal. `onCancelTask` guards itself by re-reading the task after `agentJob.cancelAndJoin()`
  (`A2AServer.kt:828-853`).
- To check: CancelTask's `cancelAndJoin` is exactly the trigger for -01 when the agent is mid-fan-out. The forced
  CANCELED then reaches subscribers that missed the agent's last event. Any other `publish` user must re-check
  terminal state itself until -02 is fixed in the stream.

## Comments and KDoc
- `TaskEventStream.kt:54`: "Every operation runs under [mutex]" isn't true for `unsubscribe`, which is
  deliberately lock-free. The exception is only explained later, at `:71-73`.
- `TaskEventStream.kt:46`: "an active [TurnEventProcessor] (e.g. during cancellation)" means a `withTaskProcessor`
  block. Better to name it.
- `TaskEventStream.kt:73-76`: documents the gap of -01 as intended. Update it together with the fix.
- `TaskEventStream.kt:132`: `internal class Subscriber` inside an `internal` class: the modifier is redundant.
- `TurnEventProcessor.kt:41-49`: the public class KDoc documents internal-constructor parameters (`callContext`,
  `taskExists`, `userMessage`, `onRejected`, `onPublished`), which public API users can't pass. Move them to a
  comment on the constructor.
- `TurnEventProcessor.kt:131`: the public KDoc links `[TurnManager]` (`@InternalA2AApi`) for user-facing
  behavior. Link `A2AServer` or describe it inline.
- `TurnEventProcessor.kt:134-137`: `sendTaskEvent` also rethrows the storage's `TaskOperationException` and other
  storage exceptions, which are missing from `@throws`. It also doesn't say that when the call throws (for example
  on cancellation) the event may still have been persisted and delivered to some streams.

## Open questions
- Should `TurnEventProcessor` validate more of the agent's `Message` reply: `role == ROLE_AGENT`, and
  `taskId == null` for a message-only turn, where no task exists? Today only `contextId` is checked
  (`TurnEventProcessor.kt:113`), so a reply that references a task that was never created reaches the client as is.
- Interrupted states (INPUT_REQUIRED/AUTH_REQUIRED) don't close the processor or the turn view. A streaming
  response ends only when `execute` returns, while spec line 3002 (streaming section) says the stream closes at a
  terminal *or interrupted* state. This is in A2AServer/SRV-MSG scope. Is it intended that an agent may keep sending
  after INPUT_REQUIRED within the same turn?
- Spec evidence was read from the local checkout `/Users/eugene/Documents/JetBrains/projects/a2a-protocol`
  (branch `eugenethedev/rfd-rate-limits-quotas`, not refreshed: git on paths outside the worktree was blocked in this
  session). The cited §3.1.6 (line 309) and §3.5.2 (lines 690-693) text is long-standing, but the orchestrator may
  want it re-checked against the `v1.0.1` tag.
