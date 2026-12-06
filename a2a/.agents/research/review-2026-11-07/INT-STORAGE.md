# INT-STORAGE: the server's use of its storage and push SPIs, as a contract for third-party implementations

Commit: d487f7b98. Files (relative to `a2a/`): `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/`
`A2AServer.kt`, `tasks/{TaskStorage,InMemoryTaskStorage,TaskHistory,TaskProjection}.kt`,
`notifications/{PushNotificationConfigStorage,InMemoryPushNotificationConfigStorage,PushNotificationSender,SimplePushNotificationSender,PushNotificationDispatcher}.kt`,
`turn/{TurnManager,TaskEventStream,TurnEventProcessor,IdGenerator}.kt`, `messages/MessageStorage.kt`;
`a2a-core/.../transport/ServerTransport.kt` (`ServerCallContext`);
`a2a-transport/a2a-transport-core-jsonrpc/.../JSONRPCServerTransport.kt`; test fixture `a2a-server/src/commonTest/.../OwnerScopedStorages.kt`.

Upstream: spec working tree `/Users/eugene/Documents/JetBrains/projects/a2a-protocol` (branch
`eugenethedev/rfd-rate-limits-quotas`, based on `v1.0.1`; git commands outside my worktree were blocked, so I read the
working-tree files, not `git show v1.0.1:`; the cited lines are long-standing v1.0 text). a2a-python working tree on `main`
(Phase 1 recorded `28f8a62`, not re-pulled for the same reason). a2a-tck working tree (grep only).

Phase 1 reports read: SRV-TASKS, SRV-PUSH, SRV-MSG, SRV-STREAM, SRV-TURN, SRV-API, SRV-TESTS, CORE, TR-JSONRPC.

## Summary

The storage SPI is an event-sourced write path (`TaskStorage.update(event, ctx)`, `appendHistory`) plus scoped reads
and an unscoped dispatch read for push. The server's side of the contract is sound in supported use: there is exactly one
`TaskEventStream` per task, every write goes through it under its stream lock, `update` and `onPersisted` are
non-cancellable, push is fed from `onPersisted` in storage order, and every server-built read is scoped with the right
context (the turn's, or the canceller's). I verified all 27 server → storage call sites (call matrix below).

The weak points show up when the storage is not the in-memory one:
1. **01 (Medium, repro):** a storage `update` that commits and then throws, e.g. a lost commit acknowledgement, strands
   the event. It is stored but neither delivered nor pushed. If it was terminal, SubscribeToTask streams hang forever
   (SSE heartbeats keep them alive), and the requester gets the storage's raw error although the task is COMPLETED.
2. **02 (Medium):** after d487f7b98, the DTOs the server *builds* carry `ctx.tenant`. The five DTOs it *passes through*
   (GetTask, ListTasks, push Get/List/Delete) still carry the wire tenant. A storage that reads `request.tenant`
   bypasses a `customizeCallContext` tenant.
3. **04 (Medium):** the server never stamps `TaskStatus.timestamp`, so the ListTasks MUST ordering degrades to random
   UUID order with typical agent code.
4. **05 (Low, repro):** the turn layer and push dispatch are keyed by task id only. Task ids must be globally unique
   across tenants and owners, but nothing says so. With a non-unique `IdGenerator`, tenant B's subscriber receives
   tenant A's events.

Smaller contract gaps: the default `appendHistory` writes back what `get` returned (07); the failure semantics are
undocumented (08); the owner is to be recorded only on create (06); `""` and `null` tenants differ (03). Overall, the SPI
works, but a third-party implementer must currently reverse-engineer most of the rules from `InMemoryTaskStorage` and
`TaskEventStream`.

## Interaction point verdicts
| IP | Verdict | Note |
|---|---|---|
| SRV-API-IP-06 | Partly → INT-STORAGE-08 | In-memory applies `historyLength` and page size 50, but the contract states neither the default page size (SRV-TASKS-05) nor what `TaskOperationException` causes (Rejected → FAILED + -32006). |
| SRV-API-IP-07 | Holds | Contract states all three (`PushNotificationConfigStorage.kt:30,43,63`). Unknown config → TaskNotFound matches spec §3.1.8 (`docs/specification.md:357`). |
| SRV-STREAM-IP-03 | Broken → INT-STORAGE-01 | Contract silent. Commit-then-throw confirmed by repro: event unpushed and undelivered, subscribers hang. |
| SRV-STREAM-IP-04 | Holds | `enqueue` is `NonCancellable`, takes only the leaf lock, and `launch(ATOMIC)` doesn't throw (`PushNotificationDispatcher.kt:59-79`). |
| SRV-TURN-IP-04 | Holds | Same as above. A key exists from enqueue until the worker empties the queue, so `awaitIdle` can't return early (`:92-119`). |
| SRV-TURN-IP-05 | Partly → INT-STORAGE-07 | Relies on `get(historyLength = null)` returning the full stored history, which the spec lets a server cap. Also relies on read-your-writes for `deletePushConfigsIfTaskAbsent`. |
| SRV-PUSH-IP-01 | Holds | One stream per task (`acquire`/`release` under `registryMutex`, `TurnManager.kt:870-894`). `appendHistory` isn't reported. The created `Task` includes the user message (`TaskEventStream.kt:270-276`). Caveat: a stray agent after SRV-TURN-01 (post-shutdown only) may hold a dropped stream instance. |
| SRV-PUSH-IP-02 | Holds | CancelTask during the drain is enqueued before `awaitIdle` returns, or dropped after the drain, as documented (`TurnManager.kt:785-786`). |
| SRV-PUSH-IP-03 | Holds | Lifecycle verified (table in Details). The default id = taskId replace is documented (`A2AServer.kt:436`). An inline `save` that throws after committing leaves an orphan, see 08. |
| SRV-PUSH-IP-04 | Partly → INT-STORAGE-05 | Clients can't choose new task ids. Uniqueness across tenants is still only as good as `IdGenerator`, whose contract doesn't require it. |
| SRV-PUSH-IP-05 | Holds | Never cleaned up, and Create is allowed on terminal tasks. Python does the same (`default_request_handler.py:563-590`). Spec §3.1.7 only requires persistence "until task completion or explicit deletion" (`docs/specification.md:335`). |
| SRV-TASKS-IP-01 | Holds (in-process) → INT-STORAGE-06 | The only writers are `TaskEventStream.kt:281,315`, under the stream lock, with one stream per task. This serialization exists only within one server process, and the contract doesn't say so. |
| SRV-TASKS-IP-02 | Partly → INT-STORAGE-05 | Holds only while ids are globally unique. The contract should make a scoped storage reject `update(Task)` for an id it holds under another scope. |
| SRV-TASKS-IP-03 | Holds | `pendingFollowUpMessage` is cleared only when `isApplied` (`TurnEventProcessor.kt:172-174`). The no-op-if-present rule is in the contract (`TaskStorage.kt:74-76`). |
| SRV-TASKS-IP-04 | Broken → INT-STORAGE-02 | Push Get/List/Delete pass the raw DTO too, not only GetTask/ListTasks. |
| SRV-TASKS-IP-05 | Broken → INT-STORAGE-04 | Only the forced cancel and FAILED are stamped. |
| SRV-TASKS-IP-06 | Holds, undocumented → INT-STORAGE-06 | See the call matrix: reads and writes run under the gate and/or the stream lock, some `NonCancellable`. |
| SRV-TASKS-IP-07 | Holds | Observation only. Up to 4 reads per cancel, all scoped with the canceller's ctx and `ctx.tenant` (`A2AServer.kt:799,823,835,853`). |
| SRV-TESTS-IP-01 | Broken → INT-STORAGE-02 | Not intended: `ServerCallContext.tenant` KDoc says the requests' fields are "kept only as wire fields" (`ServerTransport.kt:207-210`). |
| SRV-MSG-IP-02 | Holds | History stores `userMessage.copy(taskId, contextId)` (`TurnEventProcessor.kt:77,80`). Dedup is by `messageId` only. Nothing compares `params.message` with history. |
| TR-JSONRPC-IP-03 | Broken → INT-STORAGE-03 | `"tenant": ""` gives `ctx.tenant = ""`, while omission gives `null`. In-memory storages ignore tenants, so only custom storages are hit. |
| CORE-IP-04 | Holds | No production code compares or hashes `ServerCallContext` (grep over `a2a/*/src/commonMain`, transports, `agents-features-a2a-server`). Test-only use. |

## Findings

### INT-STORAGE-01 [Medium] [correctness] An `update` that commits and then throws strands the event: unpushed, undelivered, and a terminal one hangs every subscriber
Resolves SRV-STREAM-IP-03; same class as SRV-STREAM-01/02 (persisted but not fanned out); shows SRV-API-02 from the storage side.
- Where: `a2a-server/.../turn/TaskEventStream.kt:296-317` (`persistAndDeliver`/`persist`); `TurnEventProcessor.kt:156-178`;
  `turn/TurnManager.kt:582-592` (`endTurn` → `markFailed` reads the task as terminal and does nothing);
  `A2AServer.kt:561-562` (`Failed → throw outcome.cause`); contract `tasks/TaskStorage.kt:59-71` (silent).
- Problem: `persist` runs `taskStorage.update` and then `onPersisted`. If `update` throws, `onPersisted` and the fan-out are
  skipped, so the server treats the event as not stored. With a networked DB, "committed, but the call failed" is a normal
  failure mode (lost ack, client-side timeout after the commit, a driver that throws on close). No storage can promise
  "throws ⇒ not applied". After a commit-then-throw:
  - Non-terminal event: it is stored, but push configs and every stream miss it, with no error (a silent gap, like SRV-STREAM-01).
  - Terminal event: `closeAll()` never runs, and `markFailed` sees a terminal task and writes nothing, so SubscribeToTask
    streams are never closed. The SSE heartbeats keep the connection alive, so the stream hangs until the client gives up
    or the server shuts down. The subscriber also pins the `TaskEventStream` entry. The requester receives the storage's
    raw exception as `-32603 "Internal error: <storage message>"`, although GetTask returns COMPLETED. The terminal
    state is never pushed.
- Failure scenario (repro): the storage applies `COMPLETED`, then throws `IllegalStateException("connection reset after
  commit")`. Results: stored state `TASK_STATE_COMPLETED`; blocking requester fails with that raw message; the subscriber
  has received `[Task, WORKING, artifact]` and is still active after `advanceUntilIdle()`.
- Direction:
  - Treat a failed `update` as "outcome unknown". In `persistAndDeliver`, catch the failure and re-read the status
    (`STATUS_ONLY`, `NonCancellable`). End every task subscriber with a resync error, the `slowConsumerError`-like error
    SRV-STREAM-01 proposes ("resubscribe or GetTask"). If the stored state is terminal, also close the processor/stream,
    as SRV-STREAM-02 (a) proposes.
  - Document in `TaskStorage.update`: "if this throws, the server assumes nothing about whether it was applied: it ends
    the task's streams with a resync error and doesn't push the event."
  - Map the requester's error as SRV-API-02 suggests.
- Confidence: Confirmed by repro `INT-STORAGE-repro-storage-integration.kt.txt`,
  `reproUpdateThatThrowsAfterApplyingTerminalLeavesSubscriberHanging`. Command: `./gradlew :a2a:a2a-server:jvmTest --tests
  "ai.koog.a2a.server.IntStorageReproTest"` (JDK 17 flags from the brief). It passes, i.e. the behavior is reproduced.
  Output: `requester failure: java.lang.IllegalStateException: connection reset after commit`, `stored state:
  TASK_STATE_COMPLETED`, `subscriber events: [Task, TaskStatusUpdateEvent, TaskArtifactUpdateEvent], active=true`.

### INT-STORAGE-02 [Medium] [api] Five RPC paths pass the client's raw `tenant` to storages; every other path passes `ctx.tenant`
Merges SRV-TASKS-03, SRV-TESTS-IP-01, SRV-TASKS-IP-04; the push part is new.
- Where: raw DTO passed through: `A2AServer.kt:733` (GetTask), `:752` (ListTasks), `:930` (push Get), `:945` (push List),
  `:957` (push Delete). Built with `ctx.tenant`: `:605` (inline config), `:619` (referenced tasks), `:689` (blocking
  result), `:799` (CancelTask lookup), `:914` (Create), `TurnManager.kt:502,664`, `TaskStorage.kt:45,85`. Transport:
  `JSONRPCServerTransport.kt:122` sets `ctx.tenant` and lets `customizeCallContext` replace it, but doesn't touch the
  decoded request. SPI KDocs `TaskStorage.kt:16-18` and `PushNotificationConfigStorage.kt:14-16` don't warn.
- Problem: d487f7b98 made `ctx.tenant` the single source and normalized every DTO the server builds, but not the ones it
  forwards. Within one server, `request.tenant` is now authoritative on some calls and a wire value on others. Only
  `ServerCallContext.tenant`'s KDoc (`a2a-core/.../ServerTransport.kt:207-210`) says the request fields are wire-only. An
  implementer of `TaskStorage.get(request, ctx)` that sees `request.tenant` will filter by it, and the server's own
  CancelTask/SendMessage reads give no hint that this is wrong, since they carry the right value.
- Failure scenario: `customizeCallContext` sets `tenant = "acme"` from the token, and the storage filters by
  `request.tenant`. `GetTask {id, tenant:"other"}` or `GetTaskPushNotificationConfig {taskId, id, tenant:"other"}` then
  reads tenant `other`'s data. The `checkTaskExists` guard before push Get/List/Delete uses `ctx.tenant`. So for push
  CRUD, the attacker also needs a visible task with the same id in their own tenant, which after 05 should be impossible,
  but the storage still gets a misleading DTO.
- Direction: `request.copy(tenant = ctx.tenant)` at the five sites, plus one line in both storage KDocs: "the requests'
  `tenant` always equals `callContext.tenant`; scope by the context". Pin it in `A2AServerStorageContextTest`, next to
  `A2AServerSendMessageTest.kt:828`.
- Confidence: Confirmed (all call sites read; grep of `taskStorage.`/`pushStorage.` in `a2a-server/src/commonMain`).

### INT-STORAGE-03 [Low] [spec] `"tenant": ""` and an omitted tenant give different `ctx.tenant` values
Merges TR-JSONRPC-04, resolves TR-JSONRPC-IP-03.
- Where: `JSONRPCServerTransport.kt:122,143-144`; `ServerTransport.kt:207-217` (`tenant: String?`, no rule for `""`).
- Problem: proto `tenant` is a plain proto3 `string` (`specification/a2a.proto:471-473, 650-652, 663-665`), so in ProtoJSON
  `""` means absent. Python normalizes both to `''` (TR-JSONRPC cites `jsonrpc_dispatcher.py:322`). Koog yields `""` or
  `null`. Neither in-memory storage looks at tenants, so only custom storages are affected. For them, the problem is
  systematic: protobuf-based clients that serialize defaults land in tenant `""`, and clients that omit the field land in
  `null`. Each group sees the other's tasks as not found.
- Direction: normalize in the transport (`takeIf { it.isNotEmpty() }`), and state on `ServerCallContext.tenant`: "`null`
  when absent or empty, never `""`". After 02, the DTOs carry the same value.
- Confidence: Confirmed for the transport (read); the storage impact follows from the code.

### INT-STORAGE-04 [Medium] [spec] The server never stamps `TaskStatus.timestamp`, so ListTasks ordering (MUST) degrades with typical agent code
Confirms SRV-TASKS-IP-05.
- Where: stamping only at `A2AServer.kt:847` (forced CANCELED) and `TaskEventStream.kt:366` (FAILED); none in
  `TurnEventProcessor.sendTaskEvent` (`:139-178`) or `TaskEventStream.publish`. Ordering and filter:
  `InMemoryTaskStorage.kt:58,179-188`.
- Problem: spec §3.1.4: "Tasks MUST be sorted by last update time in descending order" and "MUST return tasks sorted by
  their status timestamp … descending" (`docs/specification.md:254,262`). Decision 1 made the timestamp nullable with
  default `null`, and Koog has no agent-side updater. Python's `TaskUpdater` stamps by default (SRV-TASKS cites
  `task_updater.py:67-86`). Python's server doesn't stamp raw events either: `active_task.py:182,191` stamps only
  FAILED. So an agent that writes `TaskStatus(state = WORKING)` gets tasks without timestamps. In-memory then orders them
  by descending random UUID (effectively random), and `statusTimestampAfter` never matches them. Python's
  `DatabaseTaskStore` keys `last_updated` on the same field (`database_task_store.py:153-156,282-286`), so a DB storage
  modelled on it degrades the same way. The TCK doesn't test ListTasks ordering (grep of `tests/compatibility`), so
  nothing catches it.
- Failure scenario: three tasks created a minute apart by an agent that doesn't set timestamps. ListTasks returns them in
  UUID order, and a client polling "most recent first" with `pageSize = 1` gets an arbitrary task.
- Direction: stamp `Clock.System.now()` in `TurnEventProcessor.sendTaskEvent` when a `Task`'s or a status update's
  `status.timestamp` is `null`, before publishing. The stored, delivered and pushed event is then the same. Optionally
  bump it for artifact updates too (spec line 254 says "last update time"; line 262 says "status timestamp", an
  internal ambiguity of the spec). Alternatively, document it prominently on `TaskStatus` and `AgentExecutor`. This
  doesn't touch decision 1, which concerns the model type only.
- Confidence: Confirmed (read). The spec MUST is clear. The degradation depends on agents leaving the timestamp `null`;
  `JokeWriterAgentExecutor.kt:294-296` does so for its COMPLETED update.

### INT-STORAGE-05 [Low] [architecture] Task ids must be globally unique across tenants and owners, but no contract says so; a collision merges the two tasks' streams
Resolves SRV-PUSH-IP-04, SRV-TASKS-IP-02, SRV-TESTS-IP-02.
- Where: keyed by task id alone: `TurnManager.kt:250` (turn slots), `:263` (streams), `:269` (turns), `PushNotificationDispatcher.kt:50`
  (queues), `PushNotificationConfigStorage.getAll(taskId)` (`:71-77`). `IdGenerator.kt:25-31` ("a unique task ID based on
  the given message"). `TaskStorage.kt:16-18` (scoping, no namespace rule).
- Problem: storages may scope by tenant and owner, so a storage can legitimately hold task `t1` in tenant A and `t1` in
  tenant B. The server can't: every per-task structure is keyed by the id, so both tasks share one turn slot, one event
  stream, and one push queue. `getAll(t1)` returns both tenants' configs. Today, ids come from `UuidIdGenerator`, and a
  client can't choose a new task's id (a `message.taskId` must name a visible task), so this needs either a custom
  `IdGenerator` that isn't globally unique, or tasks imported into the storage. `generateTaskId(message)` takes the
  client's message, which invites ids derived from it (e.g. from `messageId`, for idempotent creation). Python has the
  same global-id assumption: `ActiveTaskRegistry` keyed by `task_id` (`active_task_registry.py:47`), dispatch across
  owners (`inmemory_push_notification_config_store.py:88-100`), and an owner → task_id store that allows duplicates.
- Failure scenario (repro): a tenant-scoped storage with `FixedIdGenerator`. Tenants A and B each create task `task-1`,
  waiting for input. B subscribes to its own task. A sends a follow-up that completes A's task. B's subscription receives
  A's `WORKING`, artifact and `COMPLETED`, then ends, although B's task is still INPUT_REQUIRED. B's push configs would
  receive A's events the same way.
- Direction: document it as a hard rule. On `IdGenerator.generateTaskId`: "globally unique across all tenants and
  owners; never derived from client input". On `TaskStorage`: "task ids are global; scoping hides tasks, it doesn't
  namespace them; `update(Task)` for an id held under another scope must throw `TaskOperationException`". That last rule
  also closes SRV-TASKS-IP-02, the overwrite of an invisible task. Keying the turn layer by (tenant, id) is the
  alternative, but it doesn't help owner scoping, and Python doesn't do it either.
- Confidence: Confirmed by repro `reproSameTaskIdInTwoTenantsSharesTheEventStream` (same file and command). Output:
  `tenant B subscriber received: [Task, TaskStatusUpdateEvent, TaskArtifactUpdateEvent, TaskStatusUpdateEvent],
  completed=true`.

### INT-STORAGE-06 [Medium] [architecture] The `TaskStorage` contract leaves out what the server guarantees and requires; a public `Task.apply(event)` is the right direction
Confirms SRV-TASKS-01 and extends it; covers SRV-TASKS-IP-01/06 and SRV-TURN-05 (lock doc).
- Where: `tasks/TaskStorage.kt:13-23,59-71`; `TaskHistory.kt:12,21` (`internal`); `InMemoryTaskStorage.kt:78-136`;
  `OwnerScopedStorages.kt:77-81` (records the owner only on create); `TurnManager.kt:99-101` (wrong "under the gate" claim).
- Problem: the call matrix in Details is the real contract, and almost none of it is written down. Missing, beyond
  SRV-TASKS-01's folding rules:
  - (a) **Serialization:** writes of a task are serialized by the server, but only within one process. A multi-instance
    deployment over a shared DB gets concurrent read-modify-writes, and the turn layer itself is per-process too, so
    this is unsupported. Say so.
  - (b) **Whose context an update carries:** not always the creator's. A follow-up by another authorized caller, and
    the forced CANCELED and standalone-processor events of a CancelTask, are persisted with that caller's ctx
    (`A2AServer.kt:775-777`, `TurnManager.kt:700`). The `update` KDoc says "an owner-aware storage may record the owner
    from it". A storage that records the owner on every write therefore hands the task to whoever cancelled it. Only the
    test fixture shows the right pattern: record on the first `Task`.
  - (c) **Locks:** reads and writes run under per-task locks, some `NonCancellable`. A slow storage stalls that task's
    fan-out, subscribe, turn start/end and cancel, and graceful shutdown waits for in-flight writes.
  - (d) **Read-your-writes** with the same ctx: needed by the `Task`-event existence check and by
    `deletePushConfigsIfTaskAbsent`. An eventually consistent replica read deletes a just-created task's configs.
  - (e) The `appendHistory` default's dependency on full reads, see 07.
- On SRV-TASKS-01's proposal: a public, pure `Task.apply(event: TaskEvent): Task` (throwing `TaskOperationException` for
  a missing task or a contextId change), together with a public `Task.withAppendedHistory`, is the right direction.
  - It keeps the decided `update(event)` shape, which allows append-only and SQL-native storages.
  - It turns the rules into one testable function that `InMemoryTaskStorage` uses.
  - It gives every snapshot-style storage a one-line read-apply-write, which (a) makes safe within a process.
  - Phrase the contract as "a read must return `apply(previous, event)`, up to the allowed trimming".
  - The SRV-TASKS-02 decisions (artifact-event metadata, append to a missing artifact) should be made in that function.
  - The alternative, Python's dumb `save(task)` with folding in the server, would cost a full read plus write per
    artifact chunk and would reverse decision 12. `apply` gives the same simplicity without that.
- Direction: add `Task.apply`; rewrite the `TaskStorage` class KDoc as a short "server guarantees / storage obligations"
  list covering (a)–(d). Fix `TurnManager.kt:99-101` to "under the task's gate or stream lock".
- Confidence: Confirmed (code read; call matrix built from all call sites).

### INT-STORAGE-07 [Low] [correctness] The default `appendHistory` persists whatever `get` returned, so a storage that caps history on reads loses history
Partly resolves SRV-TURN-IP-05.
- Where: `TaskStorage.kt:84-87` (default: `get(GetTaskRequest(id, tenant))` then `update(Task)`); `TurnManager.kt:502`
  (the agent's follow-up task, read the same way).
- Problem: `historyLength` unset means "the client does not impose any limit", and "the server … MAY apply a lower limit"
  (`specification/a2a.proto:668-671`). A DB storage that serves GetTask with a default cap, e.g. the last 100 messages,
  is spec-compliant. If it keeps the default `appendHistory`, every follow-up writes the capped view back through the
  "creates or replaces" `update(Task)` and truncates the stored history for good. The agent also gets the capped history
  as `RequestContext.task`, which the `startTurn` KDoc promises in full (`TurnManager.kt:318`).
- Direction: state in `get`'s KDoc that `historyLength = null` must return the full stored history, because the server
  relies on it. Apply any presentation cap only for explicit GetTask calls, for which a storage can't tell the
  difference, so better: drop the default `appendHistory` and make it abstract, which is a one-liner with a public
  `withAppendedHistory` (06).
- Confidence: Confirmed by reading. The harm needs a storage that caps reads.

### INT-STORAGE-08 [Low] [api] What a throwing storage causes is undocumented, and a `CancellationException` from a storage drops the response
Merges SRV-API-10 (storage part); covers SRV-API-IP-06 and the orphan part of SRV-PUSH-IP-03.
- Where: `TurnEventProcessor.kt:163-166`; `A2AServer.kt:566-569`; `JSONRPCServerTransport.kt:355` (rethrows
  `CancellationException`); `TurnManager.kt:413-415`, `:605-609`; `PushNotificationDispatcher.kt:123-129`.
- Problem: the observable effects, which no KDoc lists:
  - `TaskOperationException` from `update` makes the turn Rejected: the task is marked FAILED, and the requester gets
    `-32006 "Agent sent an event that was rejected by the server"`. A storage that wraps I/O errors in it, a natural
    reading of its one-line KDoc, reports outages as bad agent output.
  - Any other exception from a request-path storage call reaches the client as `-32603 "Internal error: <message>"` (see
    SRV-API-02 / TR-JSONRPC-08 for the leak).
  - A `CancellationException` from a storage, typically a `TimeoutCancellationException` from a `withTimeout` inside it,
    is rethrown by the transport, so the JSON-RPC call gets no error response. Inside a turn's `endTurn`, `monitorTurn`
    rethrows it without logging (`:605-606`), so the failure is silent.
  - An inline `save` that throws after committing: the turn doesn't start, but the config stays. For a follow-up it is
    live, although the request failed.
  - A failing `getAll` drops that one event for every config of the task.
- Direction: a short "Errors" paragraph on each storage interface: use `TaskOperationException` only for events that
  can't be applied; never let a `CancellationException` escape for a failure (wrap timeouts); and describe what each
  failure causes for the client and for push.
- Confidence: Confirmed by reading, except the end effect of the rethrown `CancellationException` at the Ktor level
  (Plausible: I didn't check whether Ktor answers 500 or drops the connection).

## Details

### Call matrix: every server → storage call (commit d487f7b98)

Legend: S = turn slot, G = per-task gate, L = stream lock; NC = runs in `NonCancellable`. "ctx" is the context passed
to the storage.

| Call | Site | Locks | NC | ctx | DTO tenant |
|---|---|---|---|---|---|
| `TaskStorage.get(GetTaskRequest)` GetTask | `A2AServer.kt:733` | none | no | caller | **wire** |
| `TaskStorage.list` ListTasks | `:752` | none | no | caller | **wire** |
| `get` referenced tasks | `:619` | none | no | caller | ctx |
| `get` blocking SendMessage result | `:691` | none | no | caller | ctx |
| `get` follow-up task | `TurnManager.kt:502` | S+G | no | turn | ctx |
| `get` subscribe snapshot | `TurnManager.kt:664` | L | no | subscriber | ctx |
| `get` CancelTask lookup + re-reads | `TurnManager.kt:738`, `A2AServer.kt:823,835,853` | G | no | canceller | ctx |
| `get(STATUS_ONLY)` push CRUD existence | `A2AServer.kt:1017` | none | no | caller | ctx (default impl) |
| `get(STATUS_ONLY)` Task-event existence | `TaskEventStream.kt:262` | L (+G in cancel) | no | turn / canceller | ctx |
| `get(STATUS_ONLY)` markFailed | `TaskEventStream.kt:354` | G+L | yes | turn | ctx |
| `get(STATUS_ONLY)` task absent after new-task turn | `TurnManager.kt:633` | S | yes | turn | ctx |
| `appendHistory` | `TaskEventStream.kt:281` | L (+G in cancel) | **no** | turn | — |
| `update` agent event / forced cancel / FAILED | `TaskEventStream.kt:315` | L (+G for cancel and FAILED) | yes | turn / canceller | — |
| `PushConfigStorage.save` Create | `A2AServer.kt:918` | none | no | caller | config.tenant = ctx |
| `save` inline | `TurnManager.kt:415` | S+G | yes | turn | config.tenant = ctx |
| `get`/`list`/`delete` push CRUD | `A2AServer.kt:930,945,957` | none | no | caller | **wire** |
| `deleteAll(taskId, ctx)` | `TurnManager.kt:634` | S | yes | turn | — |
| `getAll(taskId)` dispatch | `PushNotificationDispatcher.kt:124` | none | no | — (unscoped) | — |
| `PushNotificationSender.send` | `PushNotificationDispatcher.kt:135` | none | no | — | config.tenant |
| `MessageStorage.*` via `ContextMessageStorage` | `MessageStorage.kt:80-113` | none (agent code) | no | turn (cancel: canceller) | — |

The agent's own writes take the processor's lock and then L, without G. Only `withTaskProcessor` paths add G.

### Event application (who applies what)
- The storage folds `Task` (create/replace), status updates (replace status, move the old status message into history
  if absent, shallow-merge metadata) and artifact updates (add/replace/append) in `update`.
- The server adds the user message: to the new task's `Task` before `update` (`TaskEventStream.kt:270-274`), and for
  follow-ups via `appendHistory` right before the first non-`Task` event (`:280-282`).
- The server ignores `Task` events for existing (visible) tasks (`:262-268`).

### Push config lifecycle
| Path | Validation | Saved | tenant | Deleted |
|---|---|---|---|---|
| Inline (SendMessage) | url, `validatePushNotificationConfig`, before the slot wait (`A2AServer.kt:591-610`) | after admission, under S+G, NC (`TurnManager.kt:415`) | `ctx.tenant` | `deleteAll` if a new-task turn ends without a stored task (`:597,629-639`); otherwise never |
| Create | task id, url, scoped existence (no terminal check), validator (`A2AServer.kt:899-919`) | on request | `ctx.tenant` | only by Delete |

Dispatch reads `getAll(taskId)` per event, so every persisted event costs one config read, even for tasks with no configs.

### Push feed and ordering
`persist` → `onPersisted` → `enqueue` under L and NC (`TaskEventStream.kt:314-317`). One FIFO per task, one worker per task,
and per event a barrier across configs (`PushNotificationDispatcher.kt:131-145`).

## Reconciliation of Phase 1 findings
- **SRV-TASKS-01:** confirmed. Direction endorsed with additions in 06.
- **SRV-TASKS-03 + SRV-TESTS-IP-01:** confirmed and widened to push Get/List/Delete (02). d487f7b98 fixed every
  server-built DTO but not the forwarded ones. Since `customizeCallContext` may now replace the tenant, the gap matters
  more after that commit.
- **SRV-PUSH-01:** confirmed. Split it in two:
  - The **unbounded queue** is decision 13 ("The push queue stays unbounded (TODO)"), so that part is a known TODO, not
    a defect, and the bound is a "challenges decision 13" item only.
  - The **per-event barrier across configs** isn't covered by any decision and is the actual head-of-line problem.
    Per-(task, config) queues fix it without touching the decision. Read the configs in the task worker, then fan out
    into per-config queues, so no storage I/O moves under the stream lock.
- **SRV-PUSH-02:** confirmed by SRV-PUSH's repro (`testBaseClientDefaultHeadersLeakToWebhook`); not re-run. In-repo
  usages pass a fresh `HttpClient(CIO)` (TCK SUT `Main.kt:60`), so the risk is in user deployments only. Medium stands,
  since the webhook URL is client-controlled.
- **SRV-TASKS-IP-05:** confirmed (04).
- **TR-JSONRPC-04:** confirmed (03).

## Comments and KDoc
- `tasks/TaskStorage.kt:22` and `notifications/PushNotificationConfigStorage.kt:21`: "Implementations must ensure
  concurrency safety" says nothing useful. State what the server serializes (per task, in-process) and what remains
  (concurrent reads, cross-task writes).
- `tasks/TaskStorage.kt:68`: "an owner-aware storage may record the owner from it". Add "only when the task is created;
  later updates may carry another authorized caller's context" (06 b).
- `tasks/TaskStorage.kt:69`: `@throws TaskOperationException`: add what it causes (Rejected → FAILED, -32006) (08).
- `turn/TurnManager.kt:99-101`: "Storage I/O happens under the gate" is wrong for agent writes and subscribe snapshots;
  see the call matrix (same as SRV-TURN-05).
- `turn/IdGenerator.kt:9-14`: say that task ids must be globally unique across tenants and owners (05). Drop "preventing
  race conditions…".
- `turn/TaskEventStream.kt:310-312`: "the storage may commit the write and still throw on return to a cancelled
  publisher, and the stored event must be reported anyway". The same commit-then-throw case without cancellation is
  *not* reported (01). The comment acknowledges the failure mode but handles only half of it.

## Open questions
1. Is multi-instance deployment (several `A2AServer` processes over one shared storage) a non-goal? Per-task
   serialization, the turn slots, and SubscribeToTask fan-out are all in-process, so it can't work today. A sentence in
   the docs would stop DB-storage implementers from assuming otherwise.
2. Should the server stamp missing status timestamps (04)? It departs from Python's server, which leaves that to its
   agent-side `TaskUpdater`, but it is the only way the ListTasks MUST holds without such a helper.
3. For 01: should a failed `update` end the task's subscribers with a resync error (my suggestion), or should storages
   be required to be "throw ⇒ not applied", which networked stores can't strictly guarantee?

## Repro files
- `INT-STORAGE-repro-storage-integration.kt.txt` (place in `a2a-server/src/commonTest/kotlin/ai/koog/a2a/server/`):
  `reproUpdateThatThrowsAfterApplyingTerminalLeavesSubscriberHanging` (01) and
  `reproSameTaskIdInTwoTenantsSharesTheEventStream` (05). Command (from the koog root of the worktree):
  `JAVA_HOME=… ./gradlew :a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.IntStorageReproTest"
  -Porg.gradle.java.installations.paths=…`. Both pass, i.e. both behaviors are reproduced. Outputs are quoted in the
  findings.
