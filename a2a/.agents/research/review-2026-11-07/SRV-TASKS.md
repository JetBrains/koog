# SRV-TASKS: a2a-server task storage (`server/tasks/`)

Commit: d487f7b98. Files: `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/tasks/{TaskStorage,InMemoryTaskStorage,TaskEvents,TaskHistory,TaskProjection}.kt`; tests (briefly): `tasks/InMemoryTaskStorageTest.kt`, `tasks/InMemoryTaskStorageListTest.kt`, `A2AServerStorageContextTest.kt`, `OwnerScopedStorages.kt`.

Upstream checked (files read from the working trees; `git pull` was blocked by worktree isolation, but both checkouts were fetched today, 2026-11-07 12:37): A2A spec repo @ `9fff3e08` (branch `eugenethedev/rfd-rate-limits-quotas`; the sections cited match the v1.0 text), a2a-python @ `main` `28f8a62f`. No repro tests were needed: all findings were confirmed by reading the code paths end to end.

## Summary

The package is small, readable and mostly correct. The in-memory storage is safe under concurrency, and its ListTasks (filters, total order, keyset cursor, totalSize, projection) matches the spec and the Python reference closely. The weak point is the `TaskStorage` SPI. It hands **event application** to every implementation (`update(event)`), which covers the history rule promised by decision 8, the status-message move, artifact append and the metadata merges. But the contract describes this in one sentence, and the helpers that implement the rules (`plusIfAbsent`, `withAppendedHistory`) are `internal`. A DB-backed or owner-scoped storage has to re-derive the rules. The in-memory storage also follows rules the contract doesn't state: it merges artifact-event metadata into the task, drops a chunk's artifact metadata on append, and silently creates the artifact for an append to a missing one. Some of these differ from the Python SDK. Second, storages receive the protocol DTOs with the **client's raw `tenant`**, while the decided source of truth is `callContext.tenant` (possibly overridden by `customizeCallContext`). A storage that filters by `request.tenant` can bypass the tenant scoping. The SPI also carries surface the server never uses: unscoped `getAll`/`deleteAll`, and a general `TaskProjection` that the server only ever uses as `STATUS_ONLY`. The storage itself is simple: a `mutableMapOf<String, Task>` behind an `RWLock`, with event folding in `update`, history folding in `appendHistory`, and projection helpers.

## Findings

### SRV-TASKS-01 [Medium] [architecture] Event application is reimplemented per storage, with an under-specified contract and no public helper
- Where: `a2a-server/.../tasks/TaskStorage.kt:59-71` (the `update` contract), `TaskStorage.kt:73-87`, `TaskHistory.kt:12,21` (`internal`), `InMemoryTaskStorage.kt:78-136`.
- Problem: `update(event)` makes each storage fold the event into the task itself. The KDoc gives these rules in one sentence: "a status update replaces the status, moving the replaced status message into the history unless a message with its messageId is there, and merges metadata; an artifact update adds, replaces or appends to an artifact". Several things are left open:
  - the merge type (shallow, event wins);
  - what `append` does to the chunk's `name`/`description`/`metadata`/`extensions`;
  - an append to a missing artifact;
  - whether `TaskArtifactUpdateEvent.metadata` goes anywhere;
  - contextId mismatches;
  - `lastChunk`.

  The code that implements the rules (`plusIfAbsent`, `withAppendedHistory`) is `internal`. A third-party storage can't reuse it and must re-derive the dedup-by-messageId logic that the server promises as a protocol-visible guarantee (decision 8). Python keeps its `TaskStore` "dumb" (`save/get/list/delete` of whole tasks, `a2a-python: src/a2a/server/tasks/task_store.py:7-32`). There, the folding lives once in `TaskManager.save_task_event` (`task_manager.py:277-288`) and `append_artifact_to_task` (`task_manager.py:34-98`).
- Failure scenario: a DB storage implements `update(TaskStatusUpdateEvent)` by just replacing `status`, which is a reasonable reading of "replaces the status". The input-required prompt then never reaches the history. A storage that appends the old status message without the messageId check duplicates agent messages that are repeated across updates. Both look correct and work with the in-memory tests, but GetTask history differs between storages.
- Direction: keep `update(event)` (decided), but add one public pure function, e.g. `Task.apply(event: TaskEvent): Task` next to `Task.project`, and `Task.withAppendedHistory` made public. Have `InMemoryTaskStorage` use them, and phrase the contract as "the stored task must equal `task.apply(event)`, up to the allowed trimming/redaction". The rules then exist once, and every storage gets them as a one-liner read-modify-write or as a spec for its own query.
- Confidence: Confirmed (read: the contract text, the `internal` helpers, and the server's only write paths `TaskEventStream.kt:281,315`).

### SRV-TASKS-02 [Medium] [correctness] The in-memory artifact update has undocumented semantics, some diverging from Python
- Where: `InMemoryTaskStorage.kt:107-134`.
- Problem: three behaviors that neither the `TaskStorage` contract nor the KDoc mention:
  1. **The event metadata is merged into the task metadata** (`:126-131`). Per the proto, `TaskArtifactUpdateEvent.metadata` is "Metadata associated with the artifact update" (`a2a-protocol: specification/a2a.proto:320-321`), not with the task. Python doesn't touch `task.metadata` for artifact events (`task_manager.py:286-288`).
  2. **`append = true` keeps only the existing artifact's fields plus the new parts** (`:117-118`). The chunk's `metadata` (and `name`, `description`, `extensions`) is dropped. Python merges the chunk's artifact metadata into the existing artifact (`task_manager.py:83-86`).
  3. **`append = true` for a missing artifact silently adds it** (`:122-123`). Python rejects this as an agent protocol violation, `InvalidAgentResponseError` (`task_manager.py:87-98`, citing spec §4.2.2). The processor doesn't validate it either (`turn/TurnEventProcessor.kt:146-152` checks only the ids).
- Failure scenario: an agent streams an artifact in chunks and attaches per-chunk event metadata, e.g. `{"chunkIndex": 3}`. Every chunk overwrites the task's `metadata.chunkIndex`, so GetTask shows a task-level key that the agent never set on the task. A chunk carrying a final `artifact.metadata` (e.g. a checksum on the last chunk) loses it in storage, although streaming clients saw it.
- Direction: don't merge the artifact-event metadata into the task. On append, merge the chunk's artifact `metadata`, as Python does. Decide whether to reject or accept an append to a missing artifact, and document the decision in the contract (ideally in the shared helper from SRV-TASKS-01). Add tests for each.
- Confidence: Confirmed (read). Spec position on (1)/(2) is interpretive (the proto doesn't say "merge"); the divergence from Python is factual.

### SRV-TASKS-03 [Medium] [api] Storages receive the client's raw `tenant` in the request DTOs, which may differ from `callContext.tenant`
- Where: `A2AServer.kt:733` (`taskStorage.get(request, ctx)`), `A2AServer.kt:752` (`taskStorage.list(request, ctx)`). Compare `TaskStorage.kt:45,85` and the server's own lookups (`A2AServer.kt:619,689,822`, `TurnManager.kt:502,664`), which build DTOs with `tenant = ctx.tenant`. Transport: `a2a-transport-core-jsonrpc/.../JSONRPCServerTransport.kt:122` sets `ctx.tenant` from the request and then lets `customizeCallContext` replace it, but leaves the decoded request's `tenant` unchanged.
- Problem: decision 12 says that "the server and storages read the tenant only from the context". `TaskStorage`'s KDoc only says that storages "may scope … by `ServerCallContext.tenant`" (`TaskStorage.kt:16-18`). It doesn't warn that `GetTaskRequest.tenant`/`ListTasksRequest.tenant` must be ignored. Their value is also inconsistent: it is the raw wire value for GetTask/ListTasks and `ctx.tenant` for every other call. An implementer who sees a `tenant` field on the request will naturally filter by it.
- Failure scenario: `customizeCallContext` derives the tenant from the auth token (`tenant = "acme"`), and the storage filters by `request.tenant`. A caller sends `GetTask {id, tenant: "other"}` and reads another tenant's task. A tenant-less request (`tenant` absent → `request.tenant = null`) may also match everything, depending on the query.
- Direction: in `onGetTask`/`onListTasks`, pass `request.copy(tenant = ctx.tenant)`, so the DTO and the context always agree. Also add a line to the `TaskStorage` KDoc: "the requests' `tenant` equals `callContext.tenant`; scope by the context". The same probably applies to the push-config DTOs (outside this scope, see IP-04).
- Confidence: Confirmed (read the path end to end: transport → `customizeCallContext` → `onGetTask` → storage).

### SRV-TASKS-04 [Low] [architecture] The SPI carries methods and generality that the server never uses (challenges decision 12)
- Where: `TaskStorage.kt:35-47` (`get(taskId, TaskProjection, ctx)`), `TaskStorage.kt:89-104` (`getAll`, `deleteAll`), `TaskProjection.kt:13-25`.
- Problem: every implementer must implement `getAll`/`deleteAll`. They are unscoped (they bypass owner/tenant scoping by design), and nothing in the repository calls them except InMemory's own tests and one list test (`InMemoryTaskStorageListTest.kt:180`). The bookkeeping overload accepts an arbitrary `TaskProjection`, but the server only ever passes `STATUS_ONLY` (`A2AServer.kt:1017`, `TurnManager.kt:633`, `TaskEventStream.kt:294`), and `STATUS_ONLY` is `internal`. An implementer can't tell which projections must be efficient, and the API has two `get` overloads with different shapes. Concrete harm: a larger, partly unscoped surface in a security-relevant SPI, plus code and tests to maintain with no consumer.
- Direction: drop `getAll`/`deleteAll` from the interface (keep them on `InMemoryTaskStorage` if tests need them). Replace the projection overload with a purpose-named default method, e.g. `getStatus(taskId, ctx): Task?` (id, contextId, status, metadata), keeping `TaskProjection`/`project` only as a public helper.
- Confidence: Confirmed (grep for all call sites).

### SRV-TASKS-05 [Low] [api] The `list` contract doesn't state the protocol obligations it delegates to the storage
- Where: `TaskStorage.kt:49-57`.
- Problem: decision 7 moved ListTasks semantics into the storage. The KDoc only says "Serves `ListTasks`". A third-party storage must know, and currently has to read the spec or `InMemoryTaskStorage` to learn:
  - the MUST ordering by status timestamp descending (spec §3.1.4, `docs/specification.md:256,264`);
  - the stable total order needed for cursors;
  - `nextPageToken` = `""` on the last page (MUST, `:246`);
  - the default page size of 50;
  - `includeArtifacts` absent ⇒ artifacts omitted (MUST, `:240`);
  - `historyLength` per `GetTaskRequest`;
  - the meaning of `totalSize`;
  - TASK_STATE_UNSPECIFIED = no filter;
  - the server pre-validating `pageSize ∈ 1..100` and `historyLength ≥ 0` (`A2AServer.kt:741-750`).
- Direction: list these obligations briefly in the KDoc, or have the server apply what it can itself (the default page size, the projection with `Task.project` on the returned page) so storages only filter, order and page.
- Confidence: Confirmed (read).

### SRV-TASKS-06 [Low] [spec] `ListTasksRequest.contextId = ""` filters for an empty context instead of meaning "no filter"
- Where: `InMemoryTaskStorage.kt:51,56`.
- Problem: `context_id` is a proto3 implicit-presence `string` (`a2a.proto:681`), so under ProtoJSON `""` is the unset value. Python treats it as no filter (`inmemory_task_store.py:113`). Koog returns an empty page. `pageToken` already gets this treatment (`:49`).
- Failure scenario: a client (e.g. a proto-based SDK serializing defaults) sends `{"contextId": ""}` and gets no tasks.
- Direction: `request.contextId?.takeIf { it.isNotEmpty() }`. Better still, normalize implicit-presence empty strings once at the model or transport boundary.
- Confidence: Confirmed (read). Not covered by any TCK test that I know of (not checked in the TCK).

### SRV-TASKS-07 [Low] [comments] `InMemoryTaskStorage` never evicts, and the server never deletes tasks
- Where: `InMemoryTaskStorage.kt:23-35`.
- Problem: the default storage of `A2AServer` grows without bound (every task, with full history and artifacts). The server never calls `deleteAll`, and the KDoc doesn't say so. Python's in-memory store has the same property. Still, this is the default for a long-running server.
- Direction: state in the KDoc that it is unbounded and meant for tests and development, and that `deleteAll` is the only cleanup. Optionally offer a retention bound.
- Confidence: Confirmed (read, grep).

### SRV-TASKS-08 [Nit] [simplification] Small simplifications in the in-memory storage
- `InMemoryTaskStorage.kt:36`: `RWLock` buys little here, because every critical section is a short, non-suspending map operation. Its writer-starvation property (`agents-utils/.../RWLock.kt:24-27`) means steady `list`/`get` traffic can delay agent event writes. A plain `Mutex` (or a copy-on-write immutable map) is simpler.
- `InMemoryTaskStorage.kt:24`: "using a thread-safe map": it is a plain `mutableMapOf` guarded by a lock.
- `InMemoryTaskStorage.kt:33`: `@OptIn(InternalA2AApi::class)` opts into nothing; no `@InternalA2AApi` symbol is used.
- `InMemoryTaskStorage.kt:161-169`: the cursor is decoded into a fake `Task` with `TASK_STATE_UNSPECIFIED` so it can reuse the `Task` comparator. A tiny `SortKey(timestamp, id)` would be clearer. The caught exception isn't kept as `cause`.
- `InMemoryTaskStorage.kt:90-105` vs `:80-88`: the `Task` branch rejects a contextId change, but status and artifact updates don't compare `event.contextId` with the task's (the processor checks it, but the storage is inconsistent with itself).
- `TaskProjection.kt:41`: `projectedHistory == history` deep-compares whole message lists on every projected read (`takeLast` copies when `n >= size`). Compare sizes instead (`historyLength >= history.size`).

### SRV-TASKS-09 [Low] [tests] Gaps in the storage tests
- Untested: the artifact-event metadata merge into the task (SRV-TASKS-02, 1), append to a missing artifact (2, 3), append with chunk metadata, `update(Task)` rejecting a contextId change, and the status-update path that skips a status message already in the history (only the `appendHistory` variant is tested, `InMemoryTaskStorageTest.kt:388`).
- `OwnerScopedTaskStorage.update` (`OwnerScopedStorages.kt:77-81`) applies status and artifact updates without a visibility check. It is fine as a fixture, but it is the only "reference" owner-scoped storage in the repo, and it doesn't model what a real one should do for an invisible task.
- The other tests are focused and use whole-object asserts. `testTaskStatusUpdateEvent`/`testTaskArtifactUpdate*` carry step-narrating comments ("// Create and store initial task"); no need to act.

## Interaction points

### SRV-TASKS-IP-01 With: SRV-STREAM / TaskEventStream, SRV-TURN / TurnManager
- Assumption: all writes of a task (`update`, `appendHistory`) are serialized by that task's stream lock (`TaskEventStream.kt:181,312-316`). That is what makes the default `appendHistory` (a read-modify-write via `get` + `update(Task)`, `TaskStorage.kt:84-87`) correct for storages that don't override it, and it is why the in-memory storage needs no per-task CAS.
- To check: at most one `TaskEventStream` exists per task id at any time (`TurnManager.acquire/release` and "recreated from TaskStorage" at `TurnManager.kt:69`), and no write bypasses the stream (grep shows no other `update`/`appendHistory` callers). If two streams for one task can coexist, a default `appendHistory` can lose a concurrent status/artifact write.

### SRV-TASKS-IP-02 With: SRV-STREAM / TaskEventStream, SRV-MSG (new-task id generation)
- Assumption: the "task exists" check before persisting a `Task` event is a *scoped* `STATUS_ONLY` read (`TaskEventStream.kt:263,294`). With an owner-scoped storage, an existing task of another owner reads as absent, so `update(Task)` is called. Per the contract, that "creates or replaces" (`TaskStorage.kt:60`), i.e. it could overwrite another owner's task.
- To check: a `Task` event can only carry a task id that the server generated for a new task, or that is visible to the caller (follow-up). `TurnEventProcessor` enforces `event.taskId == taskId` (`TurnEventProcessor.kt:150`). Confirm that a client can't choose the id of a new task, and say in the contract what an owner-aware storage should do with `update(Task)` for an id it holds under another owner (throw `TaskOperationException`).

### SRV-TASKS-IP-03 With: SRV-STREAM / TaskEventStream, SRV-TURN / TurnEventProcessor
- Assumption: `appendHistory` may be called more than once for the same follow-up message. It runs outside `NonCancellable` (`TaskEventStream.kt:280-282`, unlike `persist` at `:312-316`), and it is idempotent only through the messageId dedup (`TaskHistory.kt:21-22`).
- To check: `pendingFollowUpMessage` is cleared only after a successful apply (`TurnEventProcessor.kt:154,172`). A third-party `appendHistory` must keep the "no-op if the messageId is present" rule, otherwise retries duplicate the user message. The contract states the rule (`TaskStorage.kt:74-76`), which is good, but it doesn't say *why* (idempotency).

### SRV-TASKS-IP-04 With: SRV-API / A2AServer, SRV-PUSH
- Assumption: storages scope by `callContext.tenant` only (decision 12).
- To check: every RPC-facing storage call passes a DTO whose `tenant` equals `ctx.tenant`, or the storage KDocs say to ignore the DTO's tenant (see SRV-TASKS-03). The push-config CRUD DTOs (`A2AServer.kt:605` builds the inline config with `tenant = ctx.tenant`, but other push calls may pass the raw request) probably have the same issue.

### SRV-TASKS-IP-05 With: SRV-TURN / TurnEventProcessor (agent events), docs
- Assumption: ListTasks ordering and the `statusTimestampAfter` filter rely on `TaskStatus.timestamp`. Tasks without one sort last (by id) and never match the filter (`InMemoryTaskStorage.kt:58,179-188`; Python does the same, `inmemory_task_store.py:25-34`).
- To check: the server stamps only its own updates (forced cancel `A2AServer.kt:847`, failure `TaskEventStream.kt:366`). Agent events keep `timestamp = null` unless the agent sets it (decision 1 made it nullable, default `null`). Python's `TaskUpdater` defaults it to now (`task_updater.py:67-86`). Koog has no such helper, so with typical agent code, ListTasks "most recently updated first" (spec §3.1.4, MUST) silently degrades to id order. Decide whether the processor should stamp missing timestamps, or document it prominently for agent authors.

### SRV-TASKS-IP-06 With: SRV-STREAM / TaskEventStream, SRV-TURN / TurnManager
- Assumption: `TaskStorage.get` is fast. It is called under the stream lock (`TaskEventStream.kt:201-212`, the `Task`-event existence check at `:263`) and under the processor gate (`TurnManager.kt:738`), so a slow DB read blocks fan-out and turn start/finish for that task.
- To check: whether this belongs in the `TaskStorage` KDoc ("calls may be made under per-task locks; avoid long blocking").

### SRV-TASKS-IP-07 With: SRV-API / A2AServer
- Observation: CancelTask reads with `get(GetTaskRequest(historyLength = 0))` (`A2AServer.kt:822,823,835,853`). Its result needs artifacts, so it doesn't use `STATUS_ONLY`. That's fine, but it makes the "bookkeeping read" boundary fuzzy, and it reads the task up to four times per cancel. No action needed unless SRV-TASKS-04 is adopted.

## Comments and KDoc
- `TaskStorage.kt:16-18`: "storages may scope every method that takes a [ServerCallContext] by it, e.g. … by [ServerCallContext.tenant]". Add that the requests' `tenant` must not be used (SRV-TASKS-03).
- `TaskStorage.kt:60-62`: "merges metadata" doesn't say shallow or event-wins, and doesn't mention that the in-memory storage also merges artifact-event metadata into the task (SRV-TASKS-02).
- `TaskStorage.kt:22`: "Implementations must ensure concurrency safety". Say what the server already guarantees (per-task writes are serialized, IP-01), so implementers know what is actually required (concurrent reads, cross-task writes).
- `TaskHistory.kt:9-10`: "The single rule by which the server adds messages to [Task.history]". Third-party storages can't use it (it is `internal`), so for them it isn't "the single rule" (SRV-TASKS-01).
- `InMemoryTaskStorage.kt:24`: "thread-safe map" is inaccurate (SRV-TASKS-08).
- `TaskEvents.kt:7`: fine. `A2AServer.isInterrupted` (`A2AServer.kt:720-724`) is its twin and could live next to it.

## Open questions
1. Should an artifact `append` to a missing artifact be an agent error (Python: `InvalidAgentResponseError`) or accepted? This decides SRV-TASKS-02 (3), and whether the check belongs in the processor or the storage.
2. Should `TaskArtifactUpdateEvent.metadata` be persisted anywhere at all? Python drops it from the stored task. The spec only says it is "associated with the artifact update".
3. Is it intended that the server never stamps `TaskStatus.timestamp` on agent events (IP-05)? This determines whether the ListTasks ordering MUST holds in practice.
4. Would changing the SPI along SRV-TASKS-01/04 (a public `Task.apply`, dropping `getAll`/`deleteAll`, a purpose-named status read) be acceptable after decision 12, given that the module is not released yet?
