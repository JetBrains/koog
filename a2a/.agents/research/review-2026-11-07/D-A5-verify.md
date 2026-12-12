# D-A5 re-verification at HEAD `150ed074c`: test policy, the stress class, and "a follow-up stream reads its task once"

**Sources checked:** Koog `a2a/` @ `150ed074c` (branch `eugenethedev/a2a-1.0`); the review baseline `d487f7b98`; the v1.0.1 spec copy
in `spec-v1.0.1/specification.md`; Koog build logic (`convention-plugin-ai`) and CI (`.github/workflows`). Python SDK and
TCK not consulted: none of the three questions depends on upstream runtime behaviour.
**Confidence:** high. I read every turn-layer test and the A2AServer tests that map to them, ran the stress class 3 times,
and traced the follow-up path in the code. The mapping is per scenario: "duplicate" means an `A2AServer*Test` asserts the
same observable outcome, sometimes with different assertions.

Paths are relative to `a2a/a2a-server/src/` unless stated otherwise. `cT` = `commonTest/kotlin/ai/koog/a2a/server/`,
`cM` = `commonMain/kotlin/ai/koog/a2a/server/`, `jT` = `jvmTest/kotlin/ai/koog/a2a/server/`.

## Answer

1. **SRV-TESTS-01 still holds, and the overlap is larger than "about 25".** The internal turn layer has 84 tests at HEAD
   (TurnManager 40, TaskEventStream 30, TurnEventProcessor 14), up from 79. About 50 of them re-check a scenario that an
   `A2AServer*Test` covers: 27 + 17 + 6, a few of them only smoke or indirect. All 14 deletions the review proposed still
   apply. `plan.md:258` and `:362` still say "duplicate turn-layer tests are gone". Recommendation: adopt the rule and
   delete in one pass, with three caveats (below).
2. **SRV-TESTS-06 still holds.** The class is still `@Disabled` with a TODO that points nowhere. It is green and cheap:
   610/610 passed in all 3 runs, about 10.5 s of test time each. 8.4 s of that is the 10 subscribe repetitions, which are
   slow because the test agent waits in real time. Koog has a heavy-test switch (`KOOG_HEAVY_TESTS`), but CI only uses it
   for `:integration-tests`, so an a2a class behind it would never run in CI. Recommendation: enable the class with only
   the cancel race (×50–100, under 1 s) and drop the other two methods.
3. **"Reads its task exactly once"** is asserted only by `A2AServerSendMessageTest.testStreamingFollowUpReadsTaskOnceForCaller`
   (`cT/A2AServerSendMessageTest.kt:902`), whose comment at `:911` states it. No public KDoc promises it, and no spec
   requirement or client-visible behaviour depends on how many times the task is read. The real guarantee is that the
   snapshot is the stored state right before the turn's first event. The turn gate and the turn slot ensure that, not
   the read count. Recommendation: keep the test but stop counting reads. Assert only the caller context and the tenant
   (decision 12), and rename the test.

## Requirements

| # | Requirement | Tier | Bindings | Citation |
|---|---|---|---|---|
| R1 | A task stream of SendStreamingMessage begins with the Task | MUST | all | spec §3.1.2, `specification.md:210` |
| R2 | Stream events are linearly ordered; implementations avoid re-ordering | SHOULD | all | spec §11.7, `specification.md:2973` |
| R3 | Number or order of storage reads | none (the spec doesn't define it, and clients can't observe it) | n/a | n/a |

Questions 1 and 2 are about test policy, which the spec doesn't cover.

## Details

### Q1: Turn-layer test policy (SRV-TESTS-01)

**State at HEAD.** Since D-A1 (`aec32be98`), `TurnManager` (`cM/turn/TurnManager.kt:205`), `TaskEventStream`
(`cM/turn/TaskEventStream.kt:130`) and `Turn` (`cM/turn/Turn.kt:37`) are `internal`. `TurnEventProcessor` is public with an
internal constructor (`cM/turn/TurnEventProcessor.kt:58`). It is the agent-facing API, so its rejection rules are a public
contract. The D-A3 helpers in `TurnEvents.kt` are public too.

| Class | Tests at `d487f7b98` | At HEAD | Change |
|---|---|---|---|
| `cT/turn/TurnManagerTest.kt` | 40 | 40 | renames and comments only (`aec32be98`, `f590b9ef4`, …) |
| `cT/turn/TaskEventStreamTest.kt` | 26 | 30 | +4 from item #3 (`f9f9e85d6`/`19d8a1cf8`): failing terminal writes ×2, a write rejected by storage, a cancelled publisher on full queues; 2 renamed |
| `cT/turn/TurnEventProcessorTest.kt` | 13 | 14 | +1: `testTerminalSendCancelledDuringDeliveryStillClosesProcessorAndKeepsTaskTerminal` (item #3) |
| `cT/turn/TurnEventsTest.kt` | — | 7 | new in D-A3 (`fb323b74d`): unit tests of the public helpers, not duplicates |
| `A2AServer*Test` (12 files) | 172 | 178 | |

#### TurnManagerTest (40): 27 duplicates, 13 to keep

| Turn test (`cT/turn/TurnManagerTest.kt`) | Covered at server level by (`cT/…`) | Verdict |
|---|---|---|
| `:137` testMessageTurn, `:151` testTaskTurn | `A2AServerSendMessageTest.kt:661`, `:204`, `:1026` | smoke dup |
| `:260` testMultipleTurns | `A2AServerSendMessageTest.kt:472` (two tasks) | smoke dup |
| `:284` testAgentOwnTimeout… | `A2AServerSendMessageTest.kt:405`, `A2AServerFailureMessageTest.kt:180`, `A2AServerSubscribeTest.kt:249` | dup (review list) |
| `:313` testCancelledAgentJobDoesNotMarkTaskFailed | `A2AServerCancelTest.kt:235`, `:253` (final state CANCELED, not FAILED) | indirect dup |
| `:341` testFailedTurnDoesNotCancelNonSupervisorScope | `A2AServerSendMessageTest.kt:472` | dup (review list) |
| `:388` testCancellingNonSupervisorScopeCancelsRunningAgent | `A2AServerShutdownTest.kt:222`, `:356` | dup |
| `:408` testSubscribeFollowsTaskAcrossTurns | `A2AServerSubscribeTest.kt:107` (and this test's setup is unrealistic, see SRV-TESTS-04) | dup |
| `:434` testWithTaskProcessorOnIdleTaskReachesSubscribers | `A2AServerCancelTest.kt:174` | dup |
| `:453` testStandaloneProcessorIsClosedAfterWithTaskProcessor | `A2AServerCancelTest.kt:691`, `:716` | dup |
| `:494` testWithTaskProcessorUnknownTaskSkipsBlock | `A2AServerCancelTest.kt:609` | dup |
| `:550` testTurnInCancelledScopeIsRejected | `A2AServerShutdownTest.kt:222` | dup |
| `:564` testWithTaskProcessorKeepsRunningTurnOpen | `A2AServerCancelTest.kt:235` | dup |
| `:625` testServerPublishDuringFollowUpTurnSkipsPendingUserMessage | `A2AServerCancelTest.kt:269`, `:305` | dup |
| `:682` testFollowUpTurnPersistsUserMessageOnFirstTaskEvent | `A2AServerSendMessageTest.kt:1045`, `:1085`, `:309` (history at its end) | dup (review list) |
| `:708` testFollowUpTurnWithoutTaskEventsDoesNotPersistUserMessage | `A2AServerSendMessageTest.kt:640` | dup (review list) |
| `:740` / `:753` / `:762` follow-up of a terminal or unknown task, or with another context id | `A2AServerSendMessageTest.kt:815` / `:805` / `:889` | dup (review list); `:762` also checks that the slot is free afterwards, which the server test doesn't |
| `:780` testFollowUpAgentGetsFullTaskAndSnapshotAppliesHistoryLength | `A2AServerSendMessageTest.kt:1085`, `:651`, `:902` | dup (review list) |
| `:822` testFollowUpWithoutMessageContextIdDoesNotGenerateContextId | `A2AServerSendMessageTest.kt:832`, `:876` | dup (the server tests don't count `IdGenerator` calls, which no public contract promises) |
| `:840` testNewTaskWithoutContextIdGeneratesContextIdOnce | `A2AServerSendMessageTest.kt:859` | dup (same caveat) |
| `:886` / `:893` A2A error (and internal A2A error) before the follow-up's first event | `A2AServerSendMessageTest.kt:309` (both error types, with a subscriber), `:347`, `jT/jsonrpc/A2AServerJsonRpcWireTest.kt:502` | dup (review list); only the "not pushed" assertion is missing at server level |
| `:913` testNonA2AErrorBeforeFirstEventOfFollowUpMarksTaskFailed | `A2AServerSendMessageTest.kt:360` (case 2) | dup (review list); the `CancellationException` case isn't covered at server level for a follow-up before its first event |
| `:939` testMessageReplyIsNotPushed | `A2AServerPushNotificationsTest.kt:471` | dup |
| `:1013` testCancellingRequesterViewUnblocksAgent | `A2AServerSendMessageTest.kt:769`, `A2AServerStreamDeliveryTest.kt:279` | dup |

**Keep:** these cover what `A2AServer` can't observe or control, or what no server test covers yet.

| Turn test | Why it stays |
|---|---|
| `:174` FIFO order of waiting follow-ups, `:204` a cancelled waiter neither runs nor blocks (`activeStreams()`) | slot internals |
| `:466` withTaskProcessor reads under the gate, `:592` join returns only after teardown, `:656` leaked `publish` lambda | gate and teardown order; an internal API |
| `:1057` a stuck fan-out doesn't block other tasks, `:1120` a cancelled startTurn releases its reservation | registry and stream-lock isolation |
| `:530` a leaked turn processor is closed after the turn | an agent could do this, but no server test does |
| `:235` a busy task doesn't hold up another task's turn | observable, but no server test; keep it or move it up |
| `:506` withTaskProcessor reads with the lookup and the caller's context (cross-owner) | **the only cross-owner test of the cancel lookup.** SRV-TESTS-02 is still open: the only `"bob"` uses are `A2AServerPushNotificationsTest.kt:194` and `A2AServerStorageContextTest.kt:135` |
| `:900` rejected and ignored events don't count as the follow-up's first event | observable but uncovered at server level; move it up |
| `:952` an ignored Task of an existing task isn't pushed | same |
| `:969` a blocked push sender doesn't block the agent, the streams or the turn's end | turn and dispatcher decoupling. `PushNotificationDispatcherTest.kt:115`/`:133` cover the dispatcher alone; no server test |

#### TaskEventStreamTest (30): 17 duplicates, 13 to keep

| Stream test (`cT/turn/TaskEventStreamTest.kt`) | Covered at server level by | Verdict |
|---|---|---|
| `:90` snapshot, then events until terminal | `A2AServerSubscribeTest.kt:107`, `:126` | dup |
| `:109` subscribing to an unknown or terminal task fails | `A2AServerSubscribeTest.kt:178` | dup |
| `:122` follow-up message persisted before the first task event | `A2AServerSendMessageTest.kt:1045`, `:309` | dup (review list group) |
| `:175` / `:190` published Task gets the user message, without duplicates | `A2AServerSendMessageTest.kt:1008`, `:1026` / `:1067` | dup (review list group) |
| `:201` Task for an existing task is ignored | `A2AServerSendMessageTest.kt:587`, `:625` | dup (the third layer, with TurnEventProcessorTest `:156`) |
| `:225` endTurn closes only its own turn view | `A2AServerSubscribeTest.kt:107`, `A2AServerSendMessageTest.kt:535` | dup |
| `:266` failure marks the task FAILED and ends every subscriber | `A2AServerSubscribeTest.kt:249`, `A2AServerSendMessageTest.kt:360` | dup |
| `:287` rejection: FAILED, not delivered to the turn view | `A2AServerSendMessageTest.kt:756`, `:745`, `A2AServerFailureMessageTest.kt:161` | dup |
| `:307` a RequestError leaves the task and subscribers alone | `A2AServerSendMessageTest.kt:309` | dup (review list group) |
| `:331` failure keeps a terminal task; cancellation isn't a failure | `A2AServerFailureMessageTest.kt:190`, `A2AServerCancelTest.kt:235` | partial dup |
| `:348` publish waits for the subscriber, `:366` a slow subscriber paces the others | `A2AServerSubscribeTest.kt:293` | dup. Under the rule the server test stays (`streamDelivery` is public behaviour). The review had proposed the opposite. |
| `:409` cancelling a stuck subscriber unblocks the publisher, `:513` a cancelled subscriber doesn't affect the others | `A2AServerStreamDeliveryTest.kt:279`, `A2AServerSubscribeTest.kt:147` | dup (review list group) |
| `:694` shutdown drops queued events unless drained | `A2AServerStreamDeliveryTest.kt:217`, `:238`, `:255` | dup |
| `:748` terminal event stored by a failing write | `A2AServerStreamDeliveryTest.kt:339` | dup |

**Keep:** `:155` (follow-up already in history; can't happen through the server), `:246` (one turn view at a time),
`:434`, `:462`, `:487` (stream lock while the publisher is cancelled), `:554`, `:579`, `:598`, `:619`, `:647`, `:675`
(eviction and queue timing, exact to the virtual millisecond; `A2AServerStreamDeliveryTest.kt:144`/`:169`/`:194` cover only
the basics), `:769` (terminal write fails and isn't stored), `:784` (an event rejected by storage keeps the subscribers).

#### TurnEventProcessorTest (14): 6 duplicates, 8 to keep

- Duplicates:
  - `:107` and `:258`: smoke tests; `A2AServerSendMessageTest.kt:204` covers them.
  - `:121`: a status update for a stored task, with the unrealistic `taskExists = false` setup (SRV-TESTS-04); see
    `:968`.
  - `:136` → `A2AServerSendMessageTest.kt:968`, `:745`.
  - `:156` → `:587` (review list).
  - `:175` → `:1008` (review list).
- Keep, as the public contract the agent sees, not asserted elsewhere: `:77` (events with the wrong context id), `:91`
  (events after a Message), `:194` (an event after the final one), `:217`, `:243` (sendMessage after a task event),
  `:308` + `:328`. Merge the last two, as SRV-TESTS-10 says. `:292` (a Message goes only to the turn view) can't happen
  through the server, because a Message is allowed only for a new task, which has no subscribers. Keep it as a stream
  invariant, or drop it.

**Totals:** 50 of 84 (27 + 17 + 6) duplicate a server-level scenario; 7 of them are smoke, indirect or partial.
SRV-TESTS-01 named groups rather than giving a precise count, which is where "about 25" came from. All 14 of its explicit
deletion candidates exist unchanged at HEAD: 11 in TurnManagerTest, 2 in TurnEventProcessorTest, plus
`A2AServerSubscribeTest.testSlowSubscriber…`. Under the rule above, I'd delete the TaskEventStreamTest copy instead of
that one.

**Options**

| Option | What | Size |
|---|---|---|
| A (recommended) | Adopt the rule in `a2a/AGENTS.md`'s testing section: `A2AServer*Test` owns every documented behaviour; turn-layer tests cover only internal mechanisms (slot, gate, teardown order, stream lock, eviction timing, write failures) and the agent-facing `TurnEventProcessor` contract. Delete the about 50 duplicates in one pass. Move `:900`, `:952` and `:969` up to server tests, or keep them. Delete `:506` only together with the SRV-TESTS-02 server test. Correct `plan.md:258/:362`. | M: about −1,100 test lines, +80 for the moved tests; half a day plus a full-suite run |
| B | Delete only the review's 14 | S: about −350 lines |
| C | Keep everything and correct the plan.md claim | XS |

Caveats for A:
- SRV-TESTS-02 is still open, so `TurnManagerTest:506` is the only cross-owner test of the cancel lookup.
- The kept tests `:592`, `:1057` and `:1120` still run new-task turns on stored tasks (SRV-TESTS-04). Fix their setups
  in the same pass.
- SRV-TESTS-10's naming and narration issues are still in TurnEventProcessorTest (`:104`, `:111`, `:289`, `:308`, `:328`).

### Q2: The `@Disabled` stress class (SRV-TESTS-06)

**State at HEAD:** `jT/jsonrpc/StressA2AServerJsonRpcIntegrationTest.kt:18`, `@Disabled("TODO add stress tests in heavy
tests only") // TODO add in heavy tests`. Its last real change predates the review (`9d5abf179` only touched comments).

| Method | Repeats | What it runs |
|---|---|---|
| `stress test cancel task` (`:33`) | 300 | Blocking SendMessage "do cancelable task": the agent sends a SUBMITTED Task and returns (`jT/TestAgentExecutor.kt:39-44`). Then CancelTask over HTTP right away. The blocking response returns when the turn's view completes (`cM/turn/TurnManager.kt:647`), before the turn leaves the registry (`:651`). So the cancel races the turn's teardown over a real socket. It found races before (`5cfcc0514`). |
| `stress test send message` (`:36`) | 300 | "hello world" → a Message. Deterministic; repeating it adds nothing. |
| `stress test subscribe to task` (`:40`) | 10 | "do long-running task": 4 × `delay(200)` in real time (`jT/TestAgentExecutor.kt:46-60`), so 0.83–0.88 s per repetition. |

**Run at HEAD, with no repo edit:** a Gradle init script outside the repo (`/tmp/da5/enable-disabled.init.gradle.kts`) sets the
`junit.jupiter.conditions.deactivate=org.junit.*DisabledCondition` system property on the test tasks:

```
mise exec java@temurin-17 -- ../gradlew --init-script /tmp/da5/enable-disabled.init.gradle.kts \
  :a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.jsonrpc.StressA2AServerJsonRpcIntegrationTest" --rerun
```

| Run | Result | Test time (XML) | Gradle wall |
|---|---|---|---|
| 1 | 610/610, 0 failures | 10.52 s | 35 s (incl. compilation) |
| 2 | 610/610 | 10.54 s | 22 s |
| 3 | 610/610 | 10.52 s | 22 s |

Per method: the subscribe repetitions take 8.41 s in total. The two 300× groups take 1.51 s and 0.48 s, 2–5 ms per
repetition after warm-up; both methods share the display names `n/300`, so the XML can't tell which is which. Not flaky:
0 failures in 3 × 610 here, plus 1 × 610 in the review. `git status` was clean afterwards.

**Overlap without HTTP:**
- `A2AServerCancelTest.kt:734` races a follow-up against a cancel, 50 attempts on `Dispatchers.Default`. Its failure
  messages are still `"attempt : "` and `"finish-"` (SRV-TESTS-09 is still open).
- `A2AServerCancelTest.kt:350`, `:375`, `:416` cover cancels racing turns that reach a terminal state, deterministically
  in virtual time.
- `A2AServerSubscribeTest.kt:195` runs 8 subscribers against 2,000 rapid events on real threads.
- `A2AServerJsonRpcIntegrationTest` runs each base test once.

The review said the disabled class "keeps BaseA2AServerJsonRpcTest's lifecycle overrides alive". That no longer holds:
`jT/jsonrpc/A2AServerJsonRpcIntegrationTest.kt:73-81` uses the same `@BeforeAll`/`@AfterAll` overrides.

**Koog conventions for heavy tests:**
- **`KOOG_HEAVY_TESTS` env var + `@EnabledIfEnvironmentVariable`:** used in `integration-tests/src/jvmTest/.../AgentCoreSTMIntegrationTest.kt`,
  `AgentCoreLTMIntegrationTest.kt` and `BedrockCredentialsSmokeTest.kt`, and set by `.github/workflows/heavy-tests.yml:22`.
  But that workflow only runs `./gradlew jvmIntegrationTest --tests <group>` with `ai.koog.integration.tests.*` groups
  (`heavy-tests.yml:37-81`, `:155`). An a2a-server class behind it would run only by hand.
- **`integration_*` method names:** routed to `jvmIntegrationTest` and excluded from `jvmTest`
  (`convention-plugin-ai/src/main/kotlin/ai/koog/gradle/tests/TestType.kt`, `JvmTestConfigure.kt:40-46`). Not run in CI
  for a2a either.
- **No `@Tag` use and no `-D` gating in a2a.** Only `integration-tests/build.gradle.kts:94-104` forwards system
  properties; a2a-server doesn't.
- **CI `checks.yml` runs `./gradlew jvmTest`** for every module, so an enabled class runs on every PR. Class-level JUnit
  parallelism is on (`JvmTestConfigure.kt:24-33`), so part of its time overlaps with other classes.

**Options**

| Option | What | Est. added time | Size |
|---|---|---|---|
| A (recommended) | Enable the class with only `test cancel task` ×50 (or ×100). Drop send (deterministic) and subscribe (8.4 s of real-time waiting, and already run once by the integration test). Remove the TODO and `@Disabled`. | < 0.5 s test time | XS (about 10 lines) |
| A′ | Like A, plus subscribe ×2 | about 2 s | XS |
| B | Delete the class | 0 | XS; loses the only repeated cancel race over HTTP |
| C | Keep it disabled behind `@EnabledIfEnvironmentVariable(named = "KOOG_HEAVY_TESTS", matches = "true")` instead of `@Disabled`, with a KDoc recipe (`KOOG_HEAVY_TESTS=true ../gradlew :a2a:a2a-server:jvmTest --tests "…Stress…"`). Reuses Koog's convention, but no CI job would run it, so it would rot as before. | 0 in CI | XS |

### Q3: "A streaming follow-up reads its task exactly once"

**Where it's claimed:**
- **Test:** `cT/A2AServerSendMessageTest.kt:902-915`, `testStreamingFollowUpReadsTaskOnceForCaller`. It asserts
  `storage.reads == listOf(GetTaskRequest(id = TASK_ID, tenant = "tenant-1") to callerCtx)`. `RequesterReadRecorder`
  (`:123-132`) records only the reads made in the `REQUEST_CALL` coroutine, so the agent's and the stream's reads aren't
  counted. The comment at `:911` says "The one read validates the task, and is the snapshot and the agent's task".
- **Internal KDoc:** `cM/turn/TurnManager.kt:352-358`. The task "is read with [TaskStorage.get] (with [ctx] and its
  tenant) and checked, under the turn gate"; the block "receives the task as read", and the turn "keeps it as its task
  snapshot". This implies one read, but it's internal.
- **Public KDoc never promises a count:**
  - `onSendMessageStreaming` (`cM/A2AServer.kt:643`): "the task as stored before the turn's first event is emitted
    first".
  - `onSendMessage` (`:563`): "Every storage call of the turn is made with [ctx]".
  - `RequestContext.task` (`cM/turn/RequestContext.kt:15-18`): "as stored when the request is handled … as of the turn
    start".

**What the code guarantees at HEAD:**
- `onSendMessageStreaming` (`cM/A2AServer.kt:664-672`) calls `onSendMessageCommon` (`:390-431`), which calls
  `turnManager.startTurn`. Under `stream.processorGate` (`cM/turn/TurnManager.kt:439-440`), `getFollowUpTask` does the
  one read (`:558`).
- That read serves three purposes: validation (`:561-572`), the block's task (`RequestContext.task`, via
  `cM/A2AServer.kt:414-421`), and `Turn.taskSnapshot` projected to `historyLength` (`cM/turn/TurnManager.kt:522-524`).
  `emitTurnEvents` emits that snapshot (`cM/A2AServer.kt:454`).
- So today there is exactly one requester-path read, but only:
  - while `loadReferencedTasks` is false (it defaults to false at `cM/A2AServer.kt:323`; with references,
    `readReferencedTasks` adds requester-path reads at `:407`, `:533-536`);
  - while no `checkRequest` override reads storage.
- The blocking path adds the result read (`cM/A2AServer.kt:630-633`), which `testBlockingResultIsReadForCaller`
  (`:918-932`, 3 reads in order) pins.

**What depends on it:**
- The read count doesn't matter to clients or the spec. R1 needs a leading Task, R2 needs no reordering, and neither
  says how often storage is read.
- What matters is that the snapshot is the state right before the first event, with no gap and no duplicate between the
  snapshot and the events. The gate and the turn slot provide that: no event of the task is persisted between the read
  and the turn's first event (`cM/turn/TurnManager.kt:431-438`). A second read under the gate would return the same
  task.
- It could differ only if something outside this server writes to the storage, e.g. several instances sharing a
  database. The server doesn't coordinate that anyway: turn slots are per process.
- For storage implementers, "one `get` per follow-up" is a cost property, not a correctness property.

**What else pins the meaningful parts:**
- Snapshot + `historyLength`: `A2AServerSendMessageTest.kt:651`.
- Snapshot taken before the follow-up message is persisted: `:573`.
- The agent gets the full stored task: `:1085`.
- Caller context and ctx tenant (not the wire tenant) on the streaming follow-up read: only `:902`. The blocking `:918`
  covers the same `getFollowUpTask` code.

**Options**

| Option | What | Size |
|---|---|---|
| A: guarantee | Add a public KDoc line on `onSendMessageStreaming`/`onSendMessage`: "a continued task is read once, with [ctx]", with the referenced-tasks and `checkRequest` caveats. Keep the test. This constrains future changes (e.g. a STATUS_ONLY validation followed by a full read) for a property no client can observe. | XS |
| B: relax (recommended) | Keep the test, but assert that every requester-path read is `GetTaskRequest(TASK_ID, tenant = "tenant-1") to callerCtx` (e.g. `assertEquals(setOf(…), storage.reads.toSet())`), plus the events and the agent's task. Rename it `testStreamingFollowUpReadsTaskForCaller` and drop "the one read" from the comment. Optionally say "one read" in the internal `startTurn` KDoc, as a description of the implementation. | XS (about 5 lines) |
| C: drop | Rely on `:918` and `:651`/`:1085`. This loses the only explicit check of the streaming read's context and tenant. | XS |

## Koog status

Summarized above. Still present at HEAD, outside D-A5's scope but adjacent:
- SRV-TESTS-02 (cross-owner visibility untested at server level);
- SRV-TESTS-04 (unrealistic setups in `TurnManagerTest:408`, `:592`, `:969`, `:1057`, `:1120` and
  `TurnEventProcessorTest:121`, `:292`);
- SRV-TESTS-05 (read-count tests `A2AServerCancelTest.kt:498`, `:512`, `:526`, `:539` and `A2AServerSendMessageTest.kt:918`);
- SRV-TESTS-09 (`A2AServerCancelTest.kt:752`, `:757`, `:760`);
- SRV-TESTS-10.

## Testability notes

- Of the tests to keep, only the three named in Q1 (`:900`, `:952`, `:969`) are server-observable but untested at server
  level. Each is about 20–30 lines with the existing `ScriptedAgentExecutor` and `GatedPushNotificationSender` fixtures.
- The stress recipe above works today without touching the repo, so it can document a manual run under any option.

## Discrepancies

None between sources. One correction to the review: `A2AServerFailureMessageTest.testFailureMessageNotCalledForCompletedOrRequestError`
(`:190`) covers an A2A error on a **new** task, not before a follow-up's first event as SRV-TESTS-01's first group implied.

## Open questions

- Should the same "no counts" policy apply to the other read-count tests of SRV-TESTS-05 (`A2AServerCancelTest.kt:498-539`,
  `A2AServerSendMessageTest.kt:918`)? Recommended: yes, in the same pass as Q3 B.
- Should D-A5's deletion pass wait for SRV-TESTS-02 (the server-level visibility tests), so `TurnManagerTest:506` can go
  too?
