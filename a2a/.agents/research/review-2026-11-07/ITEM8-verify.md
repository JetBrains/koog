# ITEM 8 / D-A3 re-verification at HEAD: status timestamps, ListTasks ordering, agent event helpers

**Sources checked:**
- Koog `a2a/` @ `664611a4a` (branch `eugenethedev/a2a-1.0`); review was at `d487f7b98`.
- A2A spec repo (`a2a-protocol`) tag `v1.0.1` (`3303592`) as baseline; `origin/main` `bf25688` has the same text for everything cited. The local checkout is on a feature branch (`eugenethedev/rfd-rate-limits-quotas`), so all reads used `git show <tag>:<path>`.
- a2a-python `main` @ `30c76b0` = tag `v1.4.1` (latest 1.x).
- a2a-tck upstream @ `5e6f37c` (2026-11-18), pinned clone `a2a/test-tck/a2a-tck` @ `d4d6fae`.

**Confidence:** high. Everything below comes from reading the code and spec text. Nothing was built or run.

## Answer

- The claim mostly holds at HEAD, with three corrections:
  - The server does stamp `status.timestamp`, but only on the events it builds itself: the forced cancel and the FAILED mark.
  - `InMemoryTaskStorage` already sorts by status timestamp. Only the tasks without a timestamp fall back to descending-id order (random for UUIDs), and they always come after the timestamped ones.
  - Python's TCK SUT does **not** use `TaskUpdater`: it builds its events by hand with `datetime.now()`.
- Python's position matches Koog's today:
  - Python's server does not stamp agent events either (it stamps only one of its two FAILED paths).
  - Its stores sort by `status.timestamp` with NULLs last, and drop tasks without a timestamp from `status_timestamp_after` filtering.
  - The difference is `TaskUpdater`, an agent-side helper that stamps `now()` on every status update and generates message and artifact ids.
- The spec never says who sets `TaskStatus.timestamp`. The field is optional. ListTasks MUST sort "by their status timestamp … descending".
- Recommendation, given the user's "building blocks, no custom behaviour beyond MUST" preference: option **(b)**, a small agent-side helper that stamps timestamps and fills ids. Add one KDoc line on `TaskStatus` and `TaskStorage.list` about ordering and missing timestamps. No server-side stamping (option (a) or (c)) unless the user wants ListTasks ordering to stay correct for agents that never use the helper.

## Requirements

| # | Requirement | Tier | Bindings | Citation |
|---|---|---|---|---|
| R1 | "Tasks MUST be sorted by last update time in descending order." | MUST | all (JSON-RPC relevant) | spec v1.0.1 §3.1.4 "Behavior", `docs/specification.md:254` |
| R2 | "Implementations MUST return tasks sorted by their status timestamp time in descending order (most recently updated tasks first)." | MUST | all | §3.1.4 "Ordering", `docs/specification.md:262` |
| R3 | `TaskStatus.timestamp`: "ISO 8601 Timestamp when the status was recorded." No `REQUIRED` annotation (only `state` is REQUIRED), so the field is optional. The spec doesn't say who records it (agent or server). | optional field | all | `specification/a2a.proto:211-219` (v1.0.1); §4.1.2 `docs/specification.md:780-782` (proto table) |
| R4 | `status_timestamp_after`: "Only tasks with a status timestamp time greater than or equal to this value will be returned." | MUST (filter semantics) | all | `specification/a2a.proto:694-696` (v1.0.1) |
| R5 | Timestamps on the wire are ISO 8601 UTC with `Z`. Millisecond precision SHOULD be used; fractional seconds MAY be omitted. | MUST / SHOULD | JSON-based | §5.6.1 `docs/specification.md:1228-1255` |
| R6 | Server must stamp timestamps | **not stated anywhere** | — | grep of `docs/specification.md` and `a2a.proto` at v1.0.1 for `timestamp`: only R2–R5 and examples |

The spec is ambiguous internally: line 254 says "last update time" and line 262 says "status timestamp". An artifact update or a follow-up user message changes the task without changing the status timestamp. The TCK requirement uses the narrower reading: `CORE-LIST-003` "ListTasks sorts by status timestamp descending" (`a2a-tck/tck/requirements/core_operations.py:278-295`). No test or validator implements CORE-LIST-003 in upstream (`5e6f37c`) or the pinned TCK; the pinned TCK only has a backlog note, `backlog/tasks/task-11.2 …:31`. Nothing in the TCK catches a wrong order.

## Koog status at HEAD (sub-claim by sub-claim)

### 1a. "The server never stamps `TaskStatus.timestamp`": partly true, as before

- **The server stamps only the events it builds itself:**
  - Forced cancel when the agent job was cancelled → FAILED: `turn/TurnManager.kt:891-901` (`timestamp = Clock.System.now()` at :898).
  - Forced CANCELED: `turn/TurnManager.kt:927-938` (:935).
  - `markFailed` when a turn fails: `turn/TaskEventStream.kt:418-438` (:431).
- **Agent events pass through unchanged:**
  - `TurnEventProcessor.sendTaskEvent` (`turn/TurnEventProcessor.kt:149-189`) only checks the ids.
  - `TaskEventStream.publish` (`turn/TaskEventStream.kt:291-331`) changes only one thing: it adds the user message to a new `Task`'s history (`:311-315`). It never touches `status`.
- **`Task.apply` (`tasks/TaskEvents.kt:41-60`):**
  - A `Task` replaces the whole task.
  - A status update replaces `status` wholesale (`:52-56`), so a status update without a timestamp **clears** the previous timestamp.
  - An artifact update leaves `status` alone (`:58`).
- **Storages:** neither `TaskStorage.update` (`tasks/TaskStorage.kt:53-78`) nor `InMemoryTaskStorage.update` (`tasks/InMemoryTaskStorage.kt:77-84`) stamps anything.
- **Model:** `TaskStatus.timestamp: Instant? = null`, whose KDoc says "use [Clock.System] to provide the current time when creating a new status" (`a2a-core/.../model/Task.kt:86-93`). The `null` default is plan decision 1.8 (`plan.md:171`: "The server and the TCK SUT must set it explicitly").

### 1b. ListTasks ordering in `InMemoryTaskStorage`: holds, in the qualified form

- `TASK_ORDER` (`tasks/InMemoryTaskStorage.kt:145-157`):
  - newest status timestamp first;
  - `null` timestamps after all non-null ones;
  - ties and nulls by **descending task id**, compared as strings (`:155`).
  - The class KDoc says the same (`:25-30`).
- Tasks without a timestamp therefore always sort last, in effectively random order for UUID ids. Unchanged since `d487f7b98` (same comparator, KDoc reworded in `8a9ce0e42`).
- The page token encodes `timestamp|id` (`:119-140`), which stays valid with nulls.

### 1c. `statusTimestampAfter`: holds, now documented

- Filter: `task.status.timestamp?.let { it >= timestampFilter } == true` (`tasks/InMemoryTaskStorage.kt:57`), so tasks without a timestamp never match.
- Documented on the DTO: "so tasks without one never match" (`a2a-core/.../model/Requests.kt:77-78`).

### 1d. Whose job is ordering?

- `A2AServer.onListTasks` validates `pageSize`/`historyLength` and returns `taskStorage.list(request, ctx)` as-is (`A2AServer.kt:692-708`). The storage is responsible for ordering.
- The `TaskStorage.list` KDoc says nothing about ordering or filtering (`tasks/TaskStorage.kt:45-51`: "Serves `ListTasks`. @return The requested page…").
- The contract shows up only on the DTO `ListTasksResponse.tasks`, "sorted by status timestamp in descending order (most recently updated first)" (`a2a-core/.../model/Responses.kt:17-18`), and in the `InMemoryTaskStorage` class KDoc.
- So "most recently updated" means "newest `status.timestamp`" everywhere in Koog. When timestamps are missing there is no notion of "updated": no store-side updated-at exists.

### 1e. "Agents build every event by hand; 4+ places": holds

| Place | What it builds by hand | Citation |
|---|---|---|
| TCK SUT | Its own private helper class `Events` (`sendTask`, `sendStatus`, `sendArtifact`) plus `agentMessage(...)`: ids, `Uuid.random()` message ids, `Clock.System.now()`. The cancel path repeats the status-update construction. This is the D-A3 helper, hand-rolled. | `test-tck/a2a-test-server-tck/src/main/kotlin/ai/koog/a2a/test/tck/TckAgentExecutor.kt:70-77` (Message reply, no taskId), `:154-171` (cancel), `:173-215` (`agentMessage` + `Events`) |
| Server jvmTest executor | `agentMessage`, `agentStatus` ×2, `submittedTask`: same shape as the SUT | `a2a-server/src/jvmTest/kotlin/ai/koog/a2a/server/TestAgentExecutor.kt:24-52` |
| Server commonTest builders | `userMessage`, `agentMessage`, `task`, `statusUpdate`, `artifactChunk`, with deterministic ids and a fixed `TIMESTAMP` constant (tests compare events by equality) | `a2a-server/src/commonTest/kotlin/ai/koog/a2a/server/TestEvents.kt:31-120` |
| Example `advancedjoke` | 5 events built by hand. The final COMPLETED update has **no timestamp** (`:294-296`) and still passes `final = true` (`:297`), a field that no longer exists. Examples don't compile at HEAD (Phase 5). | `examples/simple-examples/src/main/kotlin/ai/koog/agents/example/a2a/advancedjoke/JokeWriterAgentExecutor.kt:154-165, 180-193, 202-213, 248-267, 274-300` |
| Example `simplejoke` | Message reply with `Uuid.random()` and contextId | `…/simplejoke/SimpleJokeAgentExecutor.kt:60-71` |
| `AgentExecutor` KDoc example | Task + status update by hand; the `Message` still lacks the required `messageId`, so it doesn't compile | `a2a-server/.../agent/AgentExecutor.kt:91-125` (Message at :114-121) |
| `A2AServer` KDoc example | By hand, with `messageId` and timestamps | `a2a-server/.../A2AServer.kt:~225-262` |
| `agents-features-a2a-server` | The nodes forward the events the user's graph built (`nodeA2ARespondMessage`, `nodeA2ARespondTaskEvent`). Helpers on `TurnEventProcessor` would reach graph code through `withA2AAgentServer { eventProcessor… }`. The module doesn't compile now (Phase 5). | `agents/agents-features/agents-features-a2a-server/src/commonMain/kotlin/ai/koog/agents/a2a/server/feature/A2AAgentServerNodes.kt:20-55` |

`TurnEventProcessor` is public and already exposes `contextId` and `taskId` (`turn/TurnEventProcessor.kt:55-57`). Extension functions can fill both without access to `RequestContext`. The server's `IdGenerator.generateMessageId` is not reachable from the processor (it lives in `TaskEventStream`), so a helper would use `Uuid.random()` or take a generator.

## Python v1.4.1 (`30c76b0`)

### `TaskUpdater` (`src/a2a/server/tasks/task_updater.py`)

- Constructor `(event_queue, task_id, context_id, artifact_id_generator=UUID, message_id_generator=UUID)` (`:33-61`).
- **`update_status(state, message=None, timestamp=None, metadata=None)`** (`:63-106`):
  - always sets `status.timestamp`: the given ISO string, else `datetime.now(timezone.utc)` (`:84-96`);
  - fills `task_id`/`context_id` (`:98-103`);
  - after a terminal state, raises `RuntimeError` on any further update (`:79-82, 104-105`).
  - There is no `final` flag (1.0 has none).
- State shortcuts that all call `update_status`, each taking an optional `message`:
  - `complete` `:152`, `failed` `:159`, `reject` `:166`, `submit` `:173`, `start_work` `:180`;
  - `cancel` `:187`, `requires_input` `:194`, `requires_auth` `:201`.
- **`add_artifact(parts, artifact_id=None, name, metadata, append, last_chunk, extensions)`** (`:108-150`): generates the artifact id when missing (`:129-134`) and fills task/context ids. No timestamp, since artifacts have none.
- **`new_agent_message(parts, metadata)`** (`:207-235`): builds an `ROLE_AGENT` message with task_id, context_id and a generated message_id. It does **not** send the message.
- There is **no Task-creation helper**. Proto helpers create Tasks **without** timestamps:
  - `new_task_from_user_message` `src/a2a/helpers/proto_helpers.py:277-292`;
  - `new_task` `:295-317`;
  - `new_text_status_update_event` `:456-475`;
  - `new_message` `:28-41` generates the message id.

### Server and request handler stamping

| Path | Stamps? | Citation |
|---|---|---|
| `TaskManager.save_task_event` (applies every agent event) | No; copies `event.status` as-is | `src/a2a/server/tasks/task_manager.py:223-296` (status copy `:283`) |
| `TaskManager._init_task_obj` (implicit SUBMITTED task) | No | `task_manager.py:370-391` |
| `_write_failed_status` (producer failed) | **Yes**, `datetime.now(utc)` | `src/a2a/server/agent_execution/active_task.py:162-196` (`:182`, `:191`; comment: "which DatabaseTaskStore also uses for last_updated") |
| `_mark_task_as_failed` | **No** (FAILED status without timestamp) | `active_task.py:1100-1121` (`:1114-1116`) |
| Forced cancel (request handler v2) | **No**: copies the old status and changes only `state`, so it keeps the **old** timestamp and status message | `src/a2a/server/request_handlers/default_request_handler_v2.py:353-367` |
| Forced cancel (active task) | **No**, same pattern | `active_task.py:979-983` |

Python's server is inconsistent: only one of its four server-built terminal writes is stamped. Koog stamps all three of its own.

### Python task stores: ordering and filter

- **`InMemoryTaskStore`:**
  - sort key `(has timestamp, status.timestamp ns, id)`, descending (`src/a2a/server/tasks/inmemory_task_store.py:25-33`, sort at `:139`), so tasks without a timestamp come last, ordered by descending id;
  - the `status_timestamp_after` filter requires `status.HasField('timestamp')` (`:121-133`).
  - This is the same as Koog.
- **`DatabaseTaskStore`:**
  - the `last_updated` column is **derived from `task.status.timestamp`** on every save, else NULL (`src/a2a/server/tasks/database_task_store.py:156-160`; column `src/a2a/server/models.py:78-80`);
  - sorted NULLs last, then `last_updated DESC, id DESC` (`database_task_store.py:285-290`);
  - filter `last_updated >= after` (`:277-279`), so NULLs never match.
  - There is no store-side "updated at" clock independent of the status timestamp.
- **TCK SUT** (`tck/sut_agent.py`): builds every event by hand, with `datetime.now(timezone.utc)` on each status (`:68-77, 105-120, 139-148`). The Task comes from `new_task_from_user_message` with **no** timestamp (`:93-96`). **Correction to INT-ARCH-03 and TEST-IP-03**: the SUT does not use `TaskUpdater`. Only `samples/hello_world_agent.py:56-116` does.

## What a helper would save

- In the SUT, `Events` and `agentMessage` (~45 lines, `TckAgentExecutor.kt:173-215`) and the cancel block (`:160-170`) would collapse to calls such as `eventProcessor.updateStatus(state, text)`.
- `TestAgentExecutor.kt:24-52` (~30 lines) would go away.
- The examples and the KDoc examples would shrink to one line per event and could no longer forget `messageId` or `timestamp`. The `JokeWriterAgentExecutor` COMPLETED update and the `AgentExecutor` KDoc have both bugs today.
- `TestEvents.kt` should stay as is: tests need deterministic ids and timestamps for equality.

## Options

### (a) Server-side stamping only

- **Where:** in `TaskEventStream.publish` (or `TurnEventProcessor.sendTaskEvent`) before `persistAndDeliver`, copy the event with `status.copy(timestamp = now)` for `Task` and `TaskStatusUpdateEvent`.
  - The object that is stored, pushed (`onPersisted`, `:356`) and fanned out to every stream (`:359`) is the same object. Clients, push receivers, GetTask and ListTasks therefore all see the stamped value.
  - There is precedent: `publish` already rewrites a new `Task` (`:311-315`).
  - Stamping **inside the storage** (in `update` or `Task.apply`) would break that: streamed events would differ from what GetTask returns. It would also add clock behaviour to the `Task.apply` contract (`TaskStorage.kt:54-56`), which every custom storage must reproduce.
- **When missing vs always:**
  - *When missing*: keeps agent timestamps (agents may record when work actually happened). Existing tests, which use the fixed `TIMESTAMP`, keep their values. Tests that send `TaskStatus(state=…)` through a turn and compare by equality might change (not run; hypothesis).
  - *Always*: one clock and monotonic per task. But it silently overwrites agent data, breaks the deterministic tests, and departs further from Python.
- **Consequences:**
  - The ListTasks MUST (R2) holds for every agent, including graph code in `agents-features-a2a-server`.
  - This is custom behaviour the spec doesn't require (R6). Python doesn't do it.
  - Artifact updates and follow-up messages still don't bump the order, which matches R2 and CORE-LIST-003 but not the looser line 254.
  - About 10 lines plus a test.

### (b) Agent-side helpers only

API sketch, as extension functions on `TurnEventProcessor` in `ai.koog.a2a.server.agent` (or `turn`). All take `taskId`/`contextId` from the processor.

```kotlin
suspend fun TurnEventProcessor.createTask(state: TaskState = TASK_STATE_SUBMITTED, message: Message? = null, metadata: JsonObject? = null)
suspend fun TurnEventProcessor.updateStatus(state: TaskState, message: Message? = null, metadata: JsonObject? = null, timestamp: Instant = Clock.System.now())
suspend fun TurnEventProcessor.updateStatus(state: TaskState, text: String)            // wraps agentMessage(text)
// optional shortcuts mirroring Python: working(...), complete(...), fail(...), reject(...), requireInput(...), requireAuth(...), cancel(...)
suspend fun TurnEventProcessor.addArtifact(parts: List<Part>, artifactId: String = Uuid.random().toString(), name: String? = null, append: Boolean? = null, lastChunk: Boolean? = null, metadata: JsonObject? = null)
fun TurnEventProcessor.agentMessage(parts: List<Part>, metadata: JsonObject? = null): Message   // ROLE_AGENT, taskId, contextId, random messageId; not sent
suspend fun TurnEventProcessor.reply(parts: List<Part>)                                    // sendMessage with contextId only, taskId = null
```

- **Design points:**
  - Python's shortcuts are a convenience. A minimal set (`createTask`, `updateStatus`, `addArtifact`, `agentMessage`) covers every site above.
  - A direct `Message` reply should **not** carry the processor's `taskId`: no task exists, and the SUT omits it (`TckAgentExecutor.kt:70-77`). A status-message `agentMessage` should carry it.
  - `createTask` is beyond Python; it replaces the SUT's `sendTask`.
  - The terminal guard is already in the processor (`TurnNotActiveException`), so it doesn't need repeating.
- **With timestamps** (recommended, as Python does): fixes ordering for agents that use the helpers.
- **Without timestamps:** only saves ids; ordering is unchanged.
- **Consequences:**
  - No server behaviour change, and it fits "building blocks".
  - Raw `sendTaskEvent` stays, and agents that bypass the helpers still produce tasks without timestamps, which sort last.
  - About 60 lines plus tests.
  - Migrate the SUT, `TestAgentExecutor`, the KDoc examples, and later the examples (Phase 5).

### (c) Both

- Helpers for ergonomics, plus stamping when missing as a safety net. Ordering is always meaningful.
- It costs the sum of (a) and (b). It also holds two sources of truth for "now" (agent clock vs server clock), though in one process they are the same clock.
- It goes furthest beyond the spec and Python.

### (d) Neither (documentation only)

- Add KDoc on `TaskStatus.timestamp`, `AgentExecutor` and `TaskStorage.list`: "set the timestamp on every Task and status update; ListTasks orders and filters by it; tasks without one sort last and never match `statusTimestampAfter`".
- Zero code and the same as Python's server. But the SUT and examples keep their boilerplate, and the "forgot the timestamp" bug (`JokeWriterAgentExecutor.kt:294-296`) stays easy to write.

### (e) Storage-side "last updated" bookkeeping

- `InMemoryTaskStorage` keeps its own `updatedAt` (a clock value or a monotonic counter) per task:
  - bumped in `update` and `appendHistory`;
  - sorted by it;
  - page token `updatedAt|id`.
- **Problems:**
  - It contradicts R2's text: tasks are sorted by **status** timestamp. When the agent sets timestamps, the two orders can differ (backdated statuses, artifact-only updates).
  - `statusTimestampAfter` (R4) must still filter on `status.timestamp`, so filter and order would use different keys.
  - Clients see one value (status timestamp) but get ordered by an invisible other.
  - Every custom storage would have to replicate it.
  - Python's DB store keys `last_updated` on the status timestamp precisely to avoid this (`database_task_store.py:156-160`).
- Not recommended.

## Recommendation

**(b) with timestamps, plus the (d) KDoc lines.** No server stamping.

- **The spec puts no duty on the server** to stamp (R6). Koog already meets R2 literally: it sorts by status timestamp. The remaining gap is agents leaving the field `null`, which is agent data.
- **Building blocks:** a helper is opt-in, adds no server behaviour, and matches Python's split (agent-side `TaskUpdater` stamps, server doesn't).
- **Small and well defined:**
  - extensions on `TurnEventProcessor` with `createTask`, `updateStatus`, `addArtifact`, `agentMessage`, plus optional state shortcuts;
  - one KDoc sentence on `TaskStorage.list`: "order by `status.timestamp` descending, tasks without one last" (the contract now lives only on a DTO and the in-memory class);
  - one sentence on `TaskStatus.timestamp` saying ListTasks depends on it.
- If the user values "ListTasks order is right whatever the agent does" over minimalism, add (a) **when missing**, in `TaskEventStream.publish`, never in the storage or `Task.apply`. That makes it (c).

## Testability notes

- **Helpers:** unit tests on `TurnEventProcessor` with an in-memory stream, checking that ids are filled, the timestamp is non-null and within [before, after], and that a Message reply has no taskId. The SUT migration is covered by the TCK run (MUST 88 green baseline).
- **Ordering:** `InMemoryTaskStorageListTest.kt:78,112-113` already pins "no timestamp sorts last, ties by id".
- **If (a) is chosen:** add a server test where the agent sends `TaskStatus(state = WORKING)`, then check that the stored, streamed and pushed events carry the same non-null timestamp, and that an agent-supplied timestamp is kept.
- **TCK:** CORE-LIST-003 is declared but has no validator (upstream `5e6f37c`). The TCK observes nothing here.

## Discrepancies

- **Spec internal:** §3.1.4 line 254 says "last update time" and line 262 says "status timestamp". The TCK requirement text follows line 262.
- **Python internal:** stamping is inconsistent. `_write_failed_status` stamps, while `_mark_task_as_failed` and both forced-cancel paths don't; the cancel paths keep the previous status's timestamp and message (`default_request_handler_v2.py:360-367`, `active_task.py:979-983`).
- **Review report errors:** INT-ARCH-03 and TEST-IP-03 say Python's TCK SUT is written against `TaskUpdater`. At v1.4.1 it isn't (`tck/sut_agent.py:68-148`).
- **Koog vs Python:** none on ordering or filtering. Both sort by status timestamp, NULLs last, then id descending, and both filter out NULLs.

## Open questions

1. Choose between (b) alone, (c) with stamping when missing, or (d). (b) is recommended under the 2026-12-10 preference.
2. Helper surface: the minimal four functions, or also Python-style state shortcuts (`complete`, `fail`, `requireInput`, …)?
3. Should `createTask` exist? Python has no such helper; the SUT has one.
4. Should the helpers take an optional message-id generator, or always use `Uuid.random()`? The server's `IdGenerator` isn't reachable from the processor.
5. Should the stale `AgentExecutor` KDoc example (missing `messageId`, `AgentExecutor.kt:114-121`) be fixed now or with the helper slice? It's adjacent and not part of #8.
6. Should the spec's "last update time" vs "status timestamp" ambiguity (line 254 vs 262) be raised upstream? It only matters if someone wants artifact updates to bump the order.
