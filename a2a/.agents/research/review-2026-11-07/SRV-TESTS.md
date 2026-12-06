# SRV-TESTS: structure and quality of the a2a-server test suite

Commit: d487f7b98. Files: everything under `a2a-server/src/commonTest/kotlin/ai/koog/a2a/server/**` (fixtures
`A2AServerTestFixtures.kt`, `TestEvents.kt`, `OwnerScopedStorages.kt`, `turn/TurnTestFixtures.kt`,
`notifications/PushNotificationTestFixtures.kt`; 12 `A2AServer*Test`, `turn/{TurnManager,TaskEventStream,TurnEventProcessor}Test`,
storage and push tests) and `a2a-server/src/jvmTest/**` (`TestAgentExecutor`, `jsonrpc/*`). Product code read for
reference: `A2AServer.kt`, `turn/TurnManager.kt`, `turn/TurnEventProcessor.kt`.

## Summary

The suite is in good shape overall. Nearly all of it runs on virtual time, agents are scripted and gated with
`CompletableDeferred`, results are compared as whole objects as `AGENTS.md` asks, and shutdown, cancellation races,
back-pressure, eviction and leaks are covered thoroughly. Runtime and stability: `:a2a:a2a-server:jvmTest` with
`--rerun` takes 16–17 s (Gradle wall time). It ran 328 tests, 3 of them skipped (all from the `@Disabled` stress
class), and was green in all 4 uncached runs plus 1 cached run. `wasmJsNodeTest` is green too.

The layers are organized like this: storage unit tests, then `TaskEventStream` → `TurnEventProcessor` → `TurnManager`
unit tests of the internal turn layer, then `A2AServer*Test`, which tests the public `RequestHandler` per concern
(send, subscribe, cancel, push, shutdown, delivery, capabilities, extensions, storage context, failure message, leaks),
then the JVM integration over real HTTP. The main problems are structural:
1. **Duplication across layers (01).** Decision 14 says it is done, but a large overlap remains: about 25 turn-layer
   tests re-check scenarios that `A2AServer*Test` already checks through the public API.
2. **Visibility untested (02).** At server level, nothing checks that a caller who doesn't own a task can't see it
   through GetTask, ListTasks, CancelTask, SubscribeToTask or a follow-up message, although KDoc documents this.
   `OwnerScopedTaskStorage.list` exists for that test and is never used. A repro shows the behavior is correct today.
3. **Implementation details (05).** Some tests pin exact storage read counts and call sequences.

Smaller issues: unrealistic turn-layer setups (04), duplicated fixtures (07), servers on real dispatchers that are
never cancelled (08), and broken failure messages in the one real-concurrency cancel test (09). The `@Disabled`
stress class is still green: 610 repetitions in 10.6 s. It is cheap rather than "heavy", so the TODO that disables it
has no target (06).

## Findings

### SRV-TESTS-01 [Medium] [tests] Large overlap between turn-layer unit tests and A2AServer tests remains
- Where (groups of tests that check the same scenario; paths relative to `a2a-server/src/commonTest/kotlin/ai/koog/a2a/server/`):
  - A2A error before the follow-up's first event leaves the task unchanged:
    - `turn/TurnManagerTest.kt:877`, `:884` (`testInternalA2AError…`), `:891`;
    - `A2AServerSendMessageTest.kt:285`, which runs both error types, with a subscriber, then continues the
      conversation;
    - `turn/TaskEventStreamTest.kt:303`;
    - `A2AServerFailureMessageTest` (`testFailureMessageNotCalledForCompletedOrRequestError`);
    - the transport test `jvmTest/.../A2AServerJsonRpcTransportIntegrationTest.kt:467`.
  - Non-A2A error before the first event marks the task failed without the user message: `TurnManagerTest.kt:904`
    and `A2AServerSendMessageTest.kt:336` (case 2).
  - The agent's own timeout or cancellation counts as a failure: `TurnManagerTest.kt:283`, the
    `CancellationException` case at `TurnManagerTest.kt:906`, `A2AServerSendMessageTest.kt:379` and `:425`, and
    `A2AServerFailureMessageTest` (`testAgentOwnCancellationIsPassedUnwrapped`).
  - A failing agent doesn't cancel a non-supervisor scope: `TurnManagerTest.kt:338` and `A2AServerSendMessageTest.kt:442`.
  - Follow-up validation (unknown task, terminal task, other context): `TurnManagerTest.kt:735`, `:748`, `:757` and
    `A2AServerSendMessageTest.kt:746`, `:756`, `:800`.
  - Lazy persistence of the follow-up's user message:
    - `TaskEventStreamTest.kt:117`, `:150`;
    - `TurnManagerTest.kt:679`, `:705`;
    - `A2AServerSendMessageTest.kt:604`, `:955`, and the history assertions in `:772`;
    - `jvmTest/.../A2AServerJsonRpcIntegrationTest.kt:227`.
  - User message of a new task: `TaskEventStreamTest.kt:170`, `:185`, `turn/TurnEventProcessorTest.kt`
    (`testNewTaskGetsUserMessageInHistory`) and `A2AServerSendMessageTest.kt:918`, `:936`, `:977`.
  - An agent's `Task` for an existing task is ignored: `TurnEventProcessorTest` (`testTaskEventForExistingTaskIsIgnored`),
    `TaskEventStreamTest.kt:196` and `A2AServerSendMessageTest.kt:553`, `:588`.
  - Back-pressure from a slow subscriber: `TaskEventStreamTest.kt:361` and `A2AServerSubscribeTest.kt:281`.
  - A cancelled collector unblocks the others:
    - `TaskEventStreamTest.kt:402`, `:497`;
    - `TurnManagerTest.kt:1002`;
    - `A2AServerSubscribeTest.kt:137`;
    - `A2AServerStreamDeliveryTest.kt:251`.
  - Snapshot history length: `TurnManagerTest.kt:775` and `A2AServerSendMessageTest.kt:615`, `:812`, `:993`.
- Problem: `a2a/plan.md` §4, decision 14, says "duplicate turn-layer tests are gone". At the scenario level they are
  not. `TurnManager` and `TaskEventStream` are internal (`@InternalA2AApi` / `internal`). When the same contract is
  asserted at 2–4 layers, every behavior change means updating 2–4 tests with slightly different fixtures. The
  turn-layer copies add no observability: each one also passes through `A2AServer`.
- Failure scenario: a planned change, say to how a pre-first-event A2A error is reported, breaks
  `TaskEventStreamTest`, `TurnManagerTest` ×3, `A2AServerSendMessageTest` ×2, `A2AServerFailureMessageTest` and the
  transport test. Reviewers then can't tell which test is authoritative.
- Direction: adopt a rule and apply it once.
  - `A2AServer*Test` owns every documented behavior.
  - Turn-layer tests cover only what the public API can't observe or control: slot FIFO order and waiting
    (`TurnManagerTest.kt:173`, `:203`, `:234`), the gate and teardown order (`:463`, `:589`), stuck fan-out isolation
    and reservation release (`:1046`, `:1109`), and the stream-lock and eviction mechanics in `TaskEventStreamTest`.
  - Candidates to delete:
    - `TurnManagerTest`: the three `assertFollowUpFails` tests, `testA2AError…`/`testInternalA2AError…`,
      `testNonA2AError…`, `testFailedTurnDoesNotCancelNonSupervisorScope`, `testFollowUpTurnPersists…`/`WithoutTaskEvents…`,
      `testFollowUpAgentGetsFullTask…`, `testAgentOwnTimeout…`;
    - `TurnEventProcessorTest.testNewTaskGetsUserMessageInHistory` and `testTaskEventForExistingTaskIsIgnored`;
    - `A2AServerSubscribeTest.testSlowSubscriber…`, which `TaskEventStreamTest` covers.
- Confidence: Confirmed (read every listed test).

### SRV-TESTS-02 [Medium] [tests] No server-level test of task visibility for GetTask, ListTasks, CancelTask, SubscribeToTask, or a follow-up
- Where: `A2AServer.kt:424`, `:764` and `:874–875` document that a task the caller can't see is reported as not
  found. The only cross-owner tests are `A2AServerPushNotificationsTest.kt` (`testOperationsForTaskInvisibleToCallerFailWithTaskNotFound`,
  push operations only), `A2AServerStorageContextTest` (referenced tasks only) and `TurnManagerTest.kt:503`
  (`withTaskProcessor` only). `OwnerScopedStorages.kt:69–75` (`OwnerScopedTaskStorage.list`, with its comment
  "enough for the tests") is never called with two owners. `OwnerScopedPushConfigStorage.get/list/delete`
  (`OwnerScopedStorages.kt:150–170`) are never called at all.
- Problem: this is the authorization contract the class KDoc tells integrators to rely on ("scope the TaskStorage
  itself by the user", `A2AServer.kt:166–167`). A regression would not be caught, e.g. a refactor that reads the
  follow-up task, the subscription snapshot or the cancel lookup with an unscoped or different context.
- Failure scenario: `TurnManager.subscribe` changes to read the snapshot through a service read (`getAll`), and bob
  can subscribe to alice's task. All tests stay green.
- Direction: add one test per operation, or one table test, to `A2AServerStorageContextTest`: bob gets
  `A2ATaskNotFoundException` for GetTask, CancelTask, SubscribeToTask and SendMessage with `taskId`, an empty
  ListTasks, the agent isn't run, and alice's task is unchanged. Remove the owner-scoped fixture methods that stay
  unused afterwards.
- Confidence: Confirmed. Repro `SRV-TESTS-repro-gaps.kt.txt`, `testTaskOfAnotherOwnerIsInvisibleToEveryTaskOperation`:
  `./gradlew :a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.SrvTestsGapReproTest"` passed. The behavior is
  correct today; only the test is missing.

### SRV-TESTS-03 [Low] [tests] Other documented guarantees of A2AServer with no test
- Where:
  - `A2AServer.kt:422` and `:485–486`: empty message parts fail with `A2AInvalidParamsException` before any event. No
    server test (grep for empty `parts` finds nothing).
  - `A2AServer.kt:645–646` and `:370`: blocking SendMessage also returns at `TASK_STATE_AUTH_REQUIRED`. Only
    INPUT_REQUIRED is tested; `AUTH_REQUIRED` never appears in the suite.
  - `A2AServer.kt:644`: `returnImmediately` on a follow-up. It is used in `A2AServerShutdownTest.kt:394` and `:580`,
    but the response is never asserted.
  - `A2AServer.kt:1117–1118`: `shutdown()` with `Duration.ZERO` or a negative period acts like `cancel`. Every
    `shutdown` call passes a positive period.
  - `MessageStorage.replaceByContext` and `ContextMessageStorage.replaceAll/deleteAll` (`messages/MessageStorage.kt:52`,
    `:98`, `:108`) are untested. `InMemoryMessageStorageTest` covers save, get and delete only.
- Problem: these are documented and cheap to check. Empty parts and AUTH_REQUIRED are public-API behaviors that
  conformance checks probe.
- Direction: add three short tests (empty parts for blocking and streaming, AUTH_REQUIRED, `shutdown()` with
  `Duration.ZERO`) and a `replaceByContext` storage test.
- Confidence: Confirmed. Empty parts and AUTH_REQUIRED are verified by the repro (`testEmptyPartsAreRejectedBeforeTheAgentRuns`,
  `testBlockingSendMessageReturnsAtAuthRequiredWhileAgentStillRunning`, both passing). The others were found by
  grepping the suite.

### SRV-TESTS-04 [Low] [tests] Turn-layer tests run "new task" turns on stored tasks, a state the server never produces for follow-ups
- Where: the `TurnManagerTest.kt:100–110` helper defaults to `followUp = false`, i.e. `message.taskId == null`, so the
  processor has `taskExists = false` (`TurnManager.kt:372`, `:423`). It is combined with `storeTask()` in:
  - `testSubscribeFollowsTaskAcrossTurns` (`:405`);
  - `testJoinReturnsOnlyAfterTurnTeardown` (`:589`);
  - `testBlockedPushSenderDoesNotBlockAgentStreamsOrTurnEnd` (`:960`);
  - `testStuckFanOutOfOneTaskDoesNotBlockOtherTasks` (`:1060`, `:1075`, where task B is stored and its turn sends a
    `Message`);
  - `testCancelledStartTurnReleasesReservation` (`:1116`).

  The same pattern appears in `TurnEventProcessorTest.kt:116` (the comment says "Create processor with existing
  task", but the processor uses the default `taskExists = false`) and `:269`.
- Problem: through `A2AServer`, a turn on an existing task always has `message.taskId` set. It then persists the user
  message lazily and rejects a `Message`. These tests exercise a third path:
  - status updates are accepted only because the stream finds the task in storage;
  - the user message is never persisted;
  - a `Message` reply to an existing task is accepted.

  `testSubscribeFollowsTaskAcrossTurns` doesn't run a single follow-up. The setups are unrealistic, and they hide
  regressions in the real follow-up path from exactly the concurrency tests that should catch them.
- Direction: in the helper, derive `followUp` from whether the task is stored (or require it explicitly). In
  `testStuckFanOut…`, use a task event for B. Fix the `TurnEventProcessorTest` setups or their comments.
- Confidence: Confirmed by reading `TurnManager.startTurn` and `TurnEventProcessor.sendMessage`. `testStuckFanOut…`
  passes while sending a `Message` for the stored task B.

### SRV-TESTS-05 [Low] [tests] Tests pin storage read counts and exact call sequences
- Where:
  - `A2AServerCancelTest.kt:422–476`: four tests whose only distinct assertion is the number of `get` calls
    (`testCancelOf…ReadsTaskTwice` ×2, `…ReadsTaskThreeTimes`, `…ReadsTaskFourTimes`), plus
    `assertEquals(2, cancelReads.reads)` at `:337` and `:346`. Their results are already asserted by the other cancel
    tests.
  - `A2AServerStorageContextTest.kt:157`: the exact write log, including the position of `appendHistory`.
  - `A2AServerStorageContextTest.kt:199`: `taskStorage.calls` must equal exactly one status read.
  - `A2AServerSendMessageTest.kt:828`: the exact read list.
- Problem: `onCancelTask`'s KDoc (`A2AServer.kt:761–782`) promises no read count. Dropping a redundant re-read (a valid
  optimization) or adding a bookkeeping read breaks 5–7 tests that check no behavior. Decision 12 is about which
  context every storage call gets, not about how many calls there are or in what order.
- Direction: delete the four read-count tests and the two count assertions. In `StorageContextTest`, assert the set
  of contexts per phase (`calls.filter { … }.map { it.callContext }.toSet()`) and the writes that matter, not the full
  log. Keep `testStreamingFollowUpReadsTaskOnceForCaller` only if "one read" is meant as a guarantee, and then
  document it in `startTurn`.
- Confidence: Confirmed (read).

### SRV-TESTS-06 [Low] [tests] The `@Disabled` stress class is green and cheap, and nothing will ever enable it
- Where: `jvmTest/.../jsonrpc/StressA2AServerJsonRpcIntegrationTest.kt:18`, `@Disabled("TODO add stress tests in
  heavy tests only") // TODO add in heavy tests`. These are the suite's 3 skipped tests.
- Problem: the repository has no "heavy tests" setup (no tags, no `junit.jupiter.conditions.deactivate`, no task),
  so the TODO has no target. I removed `@Disabled` temporarily: 610 repetitions passed in 10.6 s. The class repeats
  `test cancel task` 300×, which exercises the real race between turn teardown and CancelTask over HTTP and has
  found races before (commit `5cfcc0514`). It also repeats `test send message` 300×, which is deterministic and adds
  nothing, and `test subscribe to task` 10×. Disabled, it is dead code that doesn't track the API: it duplicates the
  TODO and keeps `BaseA2AServerJsonRpcTest`'s lifecycle overrides alive.
- Direction: either enable it with smaller counts (cancel ×50, subscribe ×3, drop send-message; about 2 s), or delete
  it. The commonTest race tests (`A2AServerCancelTest.kt:601`, `A2AServerSubscribeTest.kt:184`) already cover similar
  ground without HTTP.
- Confidence: Confirmed. Ran `:a2a:a2a-server:jvmTest --tests "…StressA2AServerJsonRpcIntegrationTest"` with
  `@Disabled` removed: 610 tests, 0 failures. The change was reverted.

### SRV-TESTS-07 [Low] [tests] Fixture duplication across test files
- Where:
  - `RunningTask` (`A2AServerCancelTest.kt:127`) and `RunningAgent` (`A2AServerShutdownTest.kt:123`) are identical.
  - `ObservedServer` with `held()` is defined twice (`A2AServerLeakTest.kt:35`, `A2AServerShutdownTest.kt:65`), and a
    third variant exists in the transport test.
  - The script "creates the task and leaves it waiting for input" is defined 5 times (`SendMessageTest:127`,
    `SubscribeTest:67`, `LeakTest:52`, `CancelTest:112`, `PushNotificationsTest:299`). The "finish" scripts are
    repeated in 4 files.
  - The generic FAILED status ("Task failed due to an internal error") is built by hand 6 times
    (`SendMessageTest:346`, `:405`, `:481`, `SubscribeTest:262`, `PushNotificationsTest:501`,
    `FailureMessageTest:98`), although `turn/TurnTestFixtures.kt:22` (`failedStatus`) exists.
  - `evicted` and `described()` are defined twice (`TaskEventStreamTest.kt:518–525`, `A2AServerStreamDeliveryTest.kt:95–102`).
  - `request(text).let { it.copy(message = it.message.copy(taskId = TASK_ID)) }` appears 4 times in `A2AServerCancelTest`
    (`:260`, `:411`, `:506`, `:532`), although `request(text, TASK_ID)` does exactly that.
- Problem: decision 14 says "the fixtures are shared", yet copies keep diverging: three server subclasses, the
  failure message id taken from the stored status vs. a fixed id, and so on. A change to the default failure message
  needs 7 edits.
- Direction: move `RunningAgent`, an `idleTaskScript`, a `genericFailedStatus(messageId, timestamp)` and
  `evicted`/`described` into the shared fixtures. Give the shutdown and leak tests one observable server
  (`held()`, `turn()`). Use `request(text, TASK_ID)`.
- Confidence: Confirmed (grep).

### SRV-TESTS-08 [Low] [tests] Some servers run turns on real dispatchers and are never cancelled
- Where:
  - `A2AServerCapabilitiesTest.kt:73` and `A2AServerRequiredExtensionsTest.kt:59`, `:89`, `:156`: no
    `coroutineScope`, so the default `CoroutineScope(SupervisorJob())` (`A2AServer.kt:359`) runs real agent turns on
    `Dispatchers.Default` inside `runTest` (`testStreamingDisabledDoesNotAffectBlockingSendMessage`,
    `testEnabledStreamingAndPushOperationsSucceed`, `testAllRequiredExtensionsPresent…`).
  - The CRUD servers of `A2AServerPushNotificationsTest.kt:72` and `A2AServerTasksTest.kt:46` have the same default
    scope.
  - The transport test's `ObservedServer` (`jvmTest/.../A2AServerJsonRpcTransportIntegrationTest.kt:106`) is not
    cancelled in `tearDown` (`:272`).
  - `A2AServerCancelTest.kt:614` creates 50 `CoroutineScope(SupervisorJob() + Dispatchers.Default)` scopes and never
    cancels them.
- Problem: these tests aren't flaky now (5 runs). Still, they leave real coroutines running past the test, mix
  virtual and real time against the suite's own convention (`backgroundScope` elsewhere), and the scripted executor's
  plain `MutableList` gets written from another thread. A later script that gates or delays becomes timing-dependent
  without anyone noticing.
- Direction: pass `coroutineScope = backgroundScope` everywhere, call `server.cancel()` in the transport test's
  `tearDown`, and cancel the race test's scope after each attempt.
- Confidence: Confirmed (read). Not flaky in 4 uncached runs.

### SRV-TESTS-09 [Low] [tests] The real-concurrency cancel race test lost its diagnostics
- Where: `A2AServerCancelTest.kt:618`, `:626`, `:629`: `messageId = "finish-"`, and the assertion messages are
  `"attempt : "`. The `attempt` parameter of `repeat(50) { attempt -> … }` is unused. This has been so since the test
  was added.
- Problem: string templates were evidently lost. When this nondeterministic test fails, the message doesn't say which
  attempt failed or what the results were. That is the one piece of information a race test needs.
- Direction: `"attempt $attempt: $results"` and `messageId = "finish-$attempt"`, or drop the parameter.
- Confidence: Confirmed (read, `git log -L`).

### SRV-TESTS-10 [Low] [tests] TurnEventProcessorTest and InMemoryMessageStorageTest predate the project's test style
- Where:
  - `turn/TurnEventProcessorTest.kt`: comments that restate the code (`// Create task`, `// Verify final state`,
    `// Store a task first`).
  - `:230`: field-by-field assertions.
  - `:266`: a "Concurrent scenarios" header with no concurrency below it.
  - `:85` vs `:285`, and `:192` vs `:307`: overlapping "closed processor" tests.
  - `:285`, `:307`: `…EventStreamIsEmpty` names, although both assert that one event was delivered.
  - `messages/InMemoryMessageStorageTest.kt`: `size` plus `[0]` assertions instead of comparing whole lists.
- Problem: this goes against `AGENTS.md` (whole-object assertions, one test per scenario, comments explain why), and
  the misleading names make it hard to tell what is covered.
- Direction: merge the closed-processor tests into one, rename them, assert whole lists, and drop the narration.
- Confidence: Confirmed (read).

### SRV-TESTS-11 [Nit] [tests] Placement and consistency
- Where:
  - `A2AServerStreamDeliveryTest.kt:283` (`testRequestRejectedOnShutdownCarriesShutdownErrorInfo`) belongs in
    `A2AServerShutdownTest`.
  - `A2AServerPushNotificationsTest.kt:674` and `:686` test CRUD operations through `createTurnServer`, while the CRUD
    tests use `createServer` (`:72`).
  - `testHeartbeatIsSentOnlyWhenEnabled` and `testClientSubscriptionIgnoresHeartbeats` (`jvmTest/.../A2AServerJsonRpcTransportIntegrationTest.kt:316`,
    `:341`) test the transport and client only. They could live next to `HttpJSONRPCServerTransportTest`, which has
    no heartbeat test.
  - `openSubscription` and `openDechunkedSubscription` (`:159`, `:190`) duplicate the request writing.
  - 88 tests use plain `runTest {}` (60 s default timeout), the rest `runTest(timeout = TEST_TIMEOUT)`.
  - The new JVM tests use backticked names (`A2AServerJsonRpcIntegrationTest.kt:117`, `:205`, `:227`, `:278`) against
    the `testXxx` rule; the overrides are constrained by `BaseA2AProtocolTest`.
  - The global `ctx` (`TestEvents.kt:22`) is shadowed by lambda parameters named `ctx` (`A2AServerRequiredExtensionsTest`
    `forEach { ctx -> … }`).
  - `A2AServerTestFixtures.kt:37` says "fixtures of the A2AServer-level tests", but the turn tests use them too.
- Direction: move or merge them when touching these files.
- Confidence: Confirmed.

### SRV-TESTS-12 [Low] [tests] Real-time margins in the JVM integration tests
- Where:
  - `jvmTest/.../A2AServerJsonRpcIntegrationTest.kt:177`: `delay(400)` before cancelling, so that the subscriber
    joins before the cancel and sees a WORKING update first. The agent ticks every 200 ms (`TestAgentExecutor.kt:84–88`).
  - `A2AServerJsonRpcTransportIntegrationTest.kt:431`: `elapsed < evictTimeout * 5` (10 s) while flooding 200 ×
    256 KiB events.
  - `:328`: a 1 s heartbeat-absence window.
  - `BaseA2AServerJsonRpcTest.kt:42` and `A2AServerJsonRpcTransportIntegrationTest.kt:128`:
    `ServerSocket(0).use { it.localPort }` (the port is free when checked, but another process can take it before the
    server binds).
- Problem: these are reasonable, and stable locally (5 runs). They are the only places where a slow CI machine can
  change the outcome. The 400 ms margin is the tightest: with WORKING at about 200 ms, a subscription delayed past
  roughly 400 ms misses the cancel ordering.
- Direction: in the cancel-events test, wait for the subscriber's first WORKING event (a channel) instead of
  `delay(400)`. Bind to port 0 through Ktor and read the bound port back, if the transport API allows it.
- Confidence: Plausible (not reproduced; a CI history of this test would confirm it).

## Interaction points

### SRV-TESTS-IP-01 With: SRV-API / SRV-TASKS (A2AServer.onGetTask, onListTasks, tenant)
- Assumption: decision 12 says "the server and storages read the tenant only from the context". `onGetTask` and
  `onListTasks` (`A2AServer.kt:733`, `:752`) pass the client's request, wire `tenant` included, to the storage
  unchanged. SendMessage, CancelTask and the referenced-task reads build `GetTaskRequest(tenant = ctx.tenant)`
  (`:619`, `:689`, `:799`). `A2AServerSendMessageTest.kt:828` pins the latter. No test pins what GetTask or ListTasks
  pass.
- To check: whether the inconsistency is intended. If a `customizeCallContext` replaces the tenant, a storage that
  reads `request.tenant` serves GetTask from the wire tenant and SendMessage from the context tenant.
- Where: `A2AServer.kt:733`, `:752` vs `:619`, `:689`, `:799`.

### SRV-TESTS-IP-02 With: SRV-TURN (TurnManager.startTurn when a generated task id already exists)
- Assumption: the turn-layer tests in 04, and `FixedIdGenerator`-based server tests, rely on a turn with
  `message.taskId == null` behaving sensibly when the task already exists in storage. For example, the processor
  accepts a `Message` for an existing task (`TurnEventProcessor.kt` `sendMessage` checks only `taskExists`).
- To check: whether an `IdGenerator` collision, i.e. `generateTaskId` returning an existing id, must be detected.
  Otherwise a new-task turn silently updates someone else's task, with no Task-replacement guard.
- Where: `TurnManager.kt:372`, `:396`, `:423`; `A2AServer.kt:491`.

## Comments and KDoc

- `A2AServerSendMessageTest.kt:979`: "askScript creates the task with the user message…" is wrong. The script in this
  test is `selfPersisting`.
- `turn/TurnEventProcessorTest.kt:121`: "Create processor with existing task" is wrong; the processor uses
  `taskExists = false`.
- `turn/TurnEventProcessorTest.kt:266`: the "Concurrent scenarios" header is stale; nothing below it is concurrent.
- `jvmTest/.../StressA2AServerJsonRpcIntegrationTest.kt:18`: the TODO is duplicated in the annotation and in a
  trailing comment.
- `jvmTest/.../A2AServerJsonRpcIntegrationTest.kt:111–115`: the claim that the Python SDK "doesn't send events emitted
  in `cancel`" to the streams is unverified here and may be stale. Either cite a version or drop it.
- `jvmTest/.../A2AServerJsonRpcIntegrationTest.kt:42–46`: the class KDoc restates the class name.
- `OwnerScopedStorages.kt:69`: "enough for the tests" describes a method no test calls with two owners (see 02).

## Open questions

- Decision 14 says the duplicate turn-layer tests are gone. Should turn-layer tests stay strictly limited to what
  `A2AServer` can't observe (01)? If so, the listed tests can be deleted in one pass.
- Is "SendStreamingMessage reads a follow-up's task exactly once" (`A2AServerSendMessageTest.kt:812`) a guarantee?
  If yes, document it in `TurnManager.startTurn`. If not, relax the test (05).
- Stress class: enable it with small counts, or delete it (06)?
