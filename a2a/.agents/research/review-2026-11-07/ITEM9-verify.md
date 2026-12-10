# Item 9 re-verification: storage SPI rules and contract

**Sources checked:** Koog `a2a/` @ `65ba1f8ee` (HEAD, a2a-server tree clean; call-site lines re-checked after that
commit landed). a2a-python @ `3cf42e4` (`v1.4.0-14`, main, pulled 2026-12-07). Review inputs: REVIEW.md §9, INT-ARCH-05,
SRV-TASKS-01/02/04/05, INT-STORAGE-05..08, V-SPEC (SRV-TASKS-02).
**Confidence:** high for the Koog facts (read + grep); high for the Python facts (read); the failure scenarios are
reasoned, not re-run.

Paths: `S/` = `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/`, `py/` = a2a-python `src/a2a/server/`.

## Sub-claims

### 1. Rules in every storage: **yes, but the Python half needs a correction**
- Contract: `S/tasks/TaskStorage.kt:53-67`. The whole folding spec is one sentence (`:56-58`). It doesn't say how
  metadata merges (shallow, event wins), what `append` keeps, what happens on an append to a missing artifact, or whether
  artifact-event metadata is used.
- Helpers are still `internal`: `plusIfAbsent` (`S/tasks/TaskHistory.kt:12`) and `withAppendedHistory` (`:21`). No public
  `apply` exists: `S/tasks/TaskEvents.kt:11` has only an internal `isTerminal`. `Task.project` is public
  (`S/tasks/TaskProjection.kt:34`).
- The in-memory fold is in `S/tasks/InMemoryTaskStorage.kt:80-138`.
- Failure scenario (unchanged): a DB storage reads "replaces the status" literally and doesn't move the old status
  message into history. The input-required prompt then never reaches the history. If it moves the message but skips the
  messageId check, repeated agent messages are duplicated. Either way, GetTask history differs between storages, and
  the in-memory tests can't catch it.
- Python:
  - The plain store is whole-task CRUD, scoped by context: `py/tasks/task_store.py:13-33` (`save/get/list/delete`).
  - Folding happens once, in `TaskManager.save_task_event` (`py/tasks/task_manager.py:223-295`; status at `:277-285`) and
    in `append_artifact_to_task` (`:34-98`).
  - **New since the review's citation:** the v2 handler writes through `VersionedTaskStore.save(task, *, event, prev,
    prev_version, context)` (`py/cluster/task_store.py:29-63`, released in v1.2.0), and wraps plain stores in
    `LegacyTaskStoreAdapter` (`:84-107`, `py/request_handlers/default_request_handler_v2.py:167-171`). So Python's store
    gets the folded task **and** the event and the previous task ("for implementations that diff"), plus optimistic
    versioning. "Dumb CRUD" is still accurate for the plain `TaskStore`.
  - Python's status fold doesn't deduplicate by messageId (`task_manager.py:281-282`). Only the user message is
    deduplicated (`py/agent_execution/active_task.py:367-380`). Koog's dedup (decision 8) is stricter than Python.

### 2. SRV-TASKS-02, artifact fold vs Python: **yes, all three points still hold at HEAD**
| Point | Koog (`InMemoryTaskStorage.kt`) | Python (`task_manager.py`) |
|---|---|---|
| (1) `TaskArtifactUpdateEvent.metadata` | merged into `task.metadata` (`:128-133`) | not touched (`:286-288`). Only status-event metadata is merged (`:283-284`) |
| (2) append keeps... | the existing artifact + new parts. Chunk `artifact.metadata` is dropped (`:119-120`) | parts + **`artifact.metadata.update`** (`:82-86`) |
| (2') chunk `name`/`description`/`extensions` | dropped | dropped (same as Koog, per V-SPEC) |
| (3) `append=true`, artifact missing | silently added (`:124-125`) | `InvalidAgentResponseError` (`:87-98`) |

The processor doesn't check (3) either: `S/turn/TurnEventProcessor.kt` has no append check. None of the three is
tested.

### 3. INT-STORAGE-06/08 contract gaps: what the current KDoc says
The current `TaskStorage` class KDoc (`TaskStorage.kt:13-23`) covers only scoping and visibility. It also says
"Implementations must ensure concurrency safety." `TurnManager` is now `internal` (`S/turn/TurnManager.kt:196`), so its
lock and storage-I/O KDoc (`:85-113`) isn't visible to implementers.

| Gap | Still missing? | Evidence | Failure scenario |
|---|---|---|---|
| (a) Writes serialized only per process | **Yes, missing.** "must ensure concurrency safety" (`:22`) implies the storage must cope, but doesn't say the server serializes per task | only writers: `TaskEventStream.kt:299` (`appendHistory`) and `:335` (`update`), under the stream lock (`:277`) | Two server instances over one DB: concurrent read-modify-writes lose updates, and the turn layer is per process anyway. Python supports this case with `VersionedTaskStore` compare-and-swap (`py/cluster/task_store.py:49-55`) |
| (b) Record the owner only on create | **Yes, and the KDoc still says the opposite**: "an owner-aware storage may record the owner from it" (`:63-64`) | CancelTask's forced CANCELED is published with the cancel caller's ctx (`TurnManager.kt:876` via `withTaskProcessor` → `:803 stream.publish(event, ctx)`). A follow-up is published with its own caller's ctx. Only the test fixture records on the first `Task` (`commonTest/.../OwnerScopedStorages.kt:96`) | Applies to storages whose visibility is wider than the recorded owner (ACL, tenant admin). Then a cancel or follow-up by another authorized caller takes the task over, and the creator loses it. With strict owner scoping, another owner can't reach the task at all. Python saves under `owner_resolver(context)` on every save (`py/tasks/inmemory_task_store.py:64-69`), so it has the same exposure |
| (c) Which calls run under which lock | **Yes, missing** from public KDoc | stream lock: `TaskEventStream.kt:281,299,314,335`. `update` runs in `NonCancellable` (`:334`). Gate: `TurnManager.kt:545` (follow-up read), `:787` (withTaskProcessor read), `:859-888` (cancel reads) | A slow storage stalls that task's fan-out, subscribe, turn start/end and cancel. Graceful shutdown waits for in-flight writes |
| (d) Read-your-writes | **Partly.** "Visibility: a task stays visible to the context that created or updated it, at least for the rest of that turn or cancellation" (`:19-20`) covers authorization, not consistency | `TaskEventStream.kt:281` (Task-event existence check), `TurnManager.kt:678` (`deletePushConfigsIfTaskAbsent`), `:888` (cancel read-back) | An eventually consistent replica read: a just-created task looks absent, so its push configs are deleted, a duplicate `Task` event is accepted, or the cancel result is stale |
| (e) What each exception leads to | **Yes, missing.** Only `@throws TaskOperationException If the event can't be applied` (`:65`), and `deleteAll`'s `@throws` (`:92`), which no server path ever sees | `TurnEventProcessor.kt:169-171` → `Turn.kt:121` `Rejected` → task FAILED + `A2AInvalidAgentResponseException` "rejected by the server" (`A2AServer.kt:509`). Other exceptions → Failed / internal error. `CancellationException` is rethrown by `JSONRPCServerTransport.kt:104,114,132,237`. Push cleanup only logs (`TurnManager.kt:681-683`) | A storage that wraps I/O errors in `TaskOperationException` reports outages as bad agent output. A `withTimeout` inside a storage produces no JSON-RPC response |

### 4. INT-STORAGE-07, default `appendHistory`: **yes, unchanged**
- `TaskStorage.kt:76-79`: `get(GetTaskRequest(id, tenant))` (historyLength unset), then `withAppendedHistory`, then
  `update(Task)`, which "creates or replaces" (`:55`).
- Nothing in `get`'s KDoc (`:25-31`) requires `historyLength = null` to return the full stored history. The proto
  lets a server cap it (`historyLength` unset = no client limit, server MAY apply a lower one; INT-STORAGE-07 cites
  `a2a.proto:668-671`, not re-checked here).
- Failure scenario: a storage that caps reads at 100 messages and keeps the default truncates the stored history on
  every follow-up. The agent's `RequestContext.task` is also capped (`TurnManager.kt:545`, same read).
- `InMemoryTaskStorage` overrides it atomically (`:140-144`), so the bug is invisible in tests.
- Python has no store-level append: `update_with_message` works in memory, then saves the whole task
  (`active_task.py:367-380`, `task_manager.py:427-445`). So the same truncation would hit a Python store that caps
  `get`.

### 5. INT-STORAGE-05, global task ids: **yes, unchanged**
- `IdGenerator.generateTaskId` says only "Generates a unique task ID for [message]" (`S/turn/IdGenerator.kt:21-24`). It
  doesn't say unique across tenants and owners, and doesn't forbid deriving the id from client input. `TaskStorage`
  says nothing about it (`TaskStorage.kt:16-18`: scoping only).
- Everything per task is keyed by the bare id: `TurnManager.kt:273` (slots), `:288` (streams), `:294` (turns), and
  `PushNotificationDispatcher.kt:51` (queues).
- Failure scenario (INT-STORAGE repro): a tenant-scoped storage with a non-unique `IdGenerator`. Tenant B's subscriber
  to `task-1` receives tenant A's events for its own `task-1`, then completes.
- Python has the same assumption (INT-STORAGE-05; not re-read).

### 6. SRV-TASKS-04, call sites: **yes**
- `getAll(taskIds)`/`deleteAll(taskIds)` (`TaskStorage.kt:81-94`):
  - no main-source caller in `a2a/`;
  - test callers: `InMemoryTaskStorageTest.kt:87,97,98,100`, `InMemoryTaskStorageListTest.kt:180`;
  - fixture delegation: `OwnerScopedStorages.kt:109,115`.
  - Outside `a2a/`: `agents/agents-features/agents-features-a2a-server/.../A2AAgentServerNodes.kt:170` calls the
    **old** `getAll(taskIds, historyLength, includeArtifacts)` signature. It's stale Phase 5 code, and `nodeA2ATaskGetAll`
    is already scheduled to be dropped (plan.md §4 d12, 5.3).
- Projection overload (`TaskStorage.kt:40-43`): exactly 3 callers, all with the `internal STATUS_ONLY`
  (`TaskProjection.kt:27`): `A2AServer.kt:950` (`checkTaskExists`), `TurnManager.kt:678`, `TaskEventStream.kt:314`.
  Other `TaskProjection` uses go through `Task.project` directly (`TurnManager.kt:509-511`, `InMemoryTaskStorage.kt:41,50`),
  not through the overload. An implementer can't name `STATUS_ONLY`; the fixture can only because it is in-module
  (`OwnerScopedStorages.kt:21,81`).

## Decision points

Decision 12 refs: `plan.md:335-357`; the user's servicing choice is in `state.md:35`.

**D1. Where the folding rules live** (sub-claims 1, 2)
- A. Keep as is and only spell out the rules in the KDoc. Each storage still reimplements them.
- B. **(rec.)** Add a public pure `Task.apply(event: TaskEvent): Task`, which throws `TaskOperationException` for a
  missing task or a contextId change, next to `Task.project`, and make `withAppendedHistory` public. The contract becomes
  "reads return `apply(previous, event)` up to allowed trimming", and `InMemoryTaskStorage` uses `apply`.
  - Reverses nothing: `update(event)` stays.
  - Cost: new public API in `tasks/` (new file or `TaskHistory.kt`), `InMemoryTaskStorage.kt:80-144` shrinks,
    `TaskStorage.kt` KDoc, moved tests.
- C. Python-style `save(task)`, with the server folding. **Reverses d12 `update(event)`.** It costs a read plus a write
  per artifact chunk.
- D. A Python v2 hybrid: `update(event, applied, prev, ctx)`. It needs the same per-event read as C. Not recommended.

**D2. Artifact semantics, decided inside `apply` or in-memory** (SRV-TASKS-02). Three independent toggles:
- (1) Artifact-event metadata → task metadata: **drop (rec., Python)** / keep and document.
- (2) Chunk `artifact.metadata` on append: **merge, event wins (rec., Python)** / drop and document.
- (3) Append to a missing artifact: **reject via `TaskOperationException` → Rejected, task FAILED, -32006 (rec., Python
  `InvalidAgentResponseError`)** / accept as add and document.
- Reverses nothing. Cost: `InMemoryTaskStorage.kt:109-136` (or `apply`), plus 3 tests. Each is a wire-visible GetTask
  change.

**D3. `getAll(taskIds)`/`deleteAll(taskIds)` on the interface** (SRV-TASKS-04)
- A. Keep (the user's decision). Every storage implements two unscoped methods that the server never calls.
- B. Move them to `InMemoryTaskStorage` only. Cost: `TaskStorage.kt:81-94`, `OwnerScopedStorages.kt:106-116`; the
  tests stay.
- C. Keep them, but in a separate optional interface (e.g. a `TaskStorage` admin extension).
- **B, C reverse the user's explicit "servicing" decision (d12).** Rec.: present B with that framing. If the user keeps
  A, only document "unscoped; for operators; the server never calls these" (already said at `:82,89`), and drop the
  `@throws` that no server path observes (`:92`).

**D4. The bookkeeping read** (SRV-TASKS-04)
- A. Keep `get(taskId, TaskProjection, ctx)` and document "the server only passes historyLength=0,
  includeArtifacts=false". Doc-only.
- B. Make `STATUS_ONLY` public, plus the same doc. Small API change.
- C. Replace it with `getStatus(taskId, ctx)`, with a default via `get` + `project`. **Changes the shape decided in d12**
  (the intent, a cheap status read, is unchanged; `ctx` stays last). Cost: `TaskStorage.kt:33-43`, `TaskProjection.kt:27`,
  3 call sites, the fixture, tests.
- Rec.: A (auto-fix). C only if the user wants the smaller SPI anyway.

**D5. Default `appendHistory`** (INT-STORAGE-07)
- A. Doc-only: `get` with `historyLength = null` must return the full stored history, because the server relies on it.
  Recommended as an auto-fix in any case.
- B. Also make `appendHistory` abstract. With a public `withAppendedHistory` (D1-B), it is a one-liner. It stays
  "kept" per d12, only without a default. Cost: `TaskStorage.kt:69-79`, the fixture.
- Rec.: A now, and B if D1-B is accepted.

**D6. Global task ids** (INT-STORAGE-05)
- Doc on `IdGenerator.generateTaskId` ("unique across all tenants and owners; never derived from client input") and on
  `TaskStorage` ("ids are global; scoping hides, doesn't namespace"). This is an **auto-fix**.
- A small decision on top: should `update(Task)` for an id held under another scope be required to throw
  `TaskOperationException`? Rec.: yes, as a "should" in the KDoc.
- Keying the turn layer by (tenant, id) is rejected: it doesn't fix owner scoping, and Python doesn't do it.

**Pure documentation, no decision needed (auto-fix bucket)**
- `TaskStorage.kt:63-64`: replace "may record the owner from it" with "record ownership only when a `Task` event
  creates the task; later events and cancellation may carry another authorized caller's context" (3b).
- Class KDoc, "Server guarantees / storage obligations":
  - writes of one task are serialized by the server within one process; several instances over one store are not
    supported (3a);
  - calls run under per-task locks and `update` isn't cancellable, so latency stalls that task (3c);
  - read-your-writes for the same context (3d);
  - the "Errors" mapping: `TaskOperationException` only for events that can't be applied (→ Rejected/FAILED/-32006);
    other exceptions → internal error; don't leak `CancellationException` from timeouts (3e).
- The D4-A note, D5-A, and the D6 docs.
- The folding sentence (`:56-58`): state the merge kind (shallow, event wins), whichever D2 options are chosen.

## Discrepancies
- The review's "Python keeps the store dumb" is outdated: since v1.2.0, Python's write path passes the event, the
  previous task and a version to the store (`py/cluster/task_store.py:33-63`). The folding is still done once in
  `TaskManager`.
- Koog deduplicates status messages by messageId; Python doesn't (`task_manager.py:281-282`). This is intended (decision 8).

## Open questions
- Multi-instance support: Python has `VersionedTaskStore` (CAS, `ConcurrentTaskModificationError`). Should Koog ever
  offer an equivalent? Not part of item 9; route separately if the user cares.
- The `CancellationException`-drops-response bug (INT-STORAGE-08) is a transport/server code issue, not documentation.
  It belongs with item 12 or the transport items.
- How Python surfaces `InvalidAgentResponseError` from an append (task state, error code) wasn't traced.
