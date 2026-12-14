# C1/C2 verification: stream end at interrupted states; `TurnNotActiveException` from CancelTask

**Sources checked:**
- Spec: `a2aproject/A2A` checkout at `36bf3f4` (main, `v1.0.1-112`). The baseline is tag `v1.0.1`. I read `docs/specification.md` and `specification/a2a.proto` with `git show v1.0.1:…`. The `v1.0.1..main` diff touches none of the cited passages. The only related change on main is the new §7.6.4 "In-Task Authorization Scope", which is unreleased and says nothing about streams.
- Python SDK: `a2aproject/a2a-python` at the pinned **v1.3.0** (`test-python-a2a-server/pyproject.toml:7`, `a2a-sdk[http-server]==1.3.0`) and at **main `a8e1276`** (`v1.4.1-1`). Both versions behave the same on every point below. Only line numbers differ, and both are given (`1.3.0:` / `main:`).
- TCK: research checkout `a2aproject/a2a-tck` at `5e6f37c`. The pinned SUT commit is `d4d6fae` (`test-tck/setup_tck.sh:9`), 3 commits behind. In the cited files the only difference is two unrelated lines in `tck/requirements/core_operations.py` (ContentTypeNotSupported binding).
- Koog: branch `eugenethedev/a2a-1.0`, working tree.

**Confidence:** high for Q1 (spec text, Python code and tests, and TCK agree). High for the Q2 paths. Medium for the recommended Q2 mapping: the spec doesn't cover the race, and Python is inconsistent between its local and cluster paths.

## Verdict

| # | Question | Verdict |
|---|---|---|
| Q1.1 | Does the spec require closing a SendStreamingMessage stream at INPUT_REQUIRED/AUTH_REQUIRED? | **No.** §3.1.2 has a MUST only for terminal states. Closing at an interrupted state appears only in a non-normative sentence of the HTTP+JSON binding (§11.7, no RFC 2119 keyword) and in a topic doc. §7.6.1 says agents **SHOULD keep** streams open after AUTH_REQUIRED. Blocking SendMessage MUST return at interrupted states (§3.2.2), but that rule covers only blocking SendMessage, and §3.2.2 itself says it doesn't apply to streaming. |
| Q1.1 | SubscribeToTask? | MUST terminate at a terminal state (§3.1.6). Interrupted states aren't mentioned. |
| Q1.2 | Python streaming send | **Doesn't close at interrupted states.** The default handler (V2) ends the stream when the agent's `execute` returns, at a terminal state, or after a Message. That is the same as Koog today. A test asserts that the stream stays open past AUTH_REQUIRED and delivers the later COMPLETED. Only the non-default `LegacyRequestHandler` closes at INPUT_REQUIRED (not AUTH_REQUIRED). |
| Q1.2 | Python resubscribe | Local (default): stays open across interrupted states and across turns until terminal (tested). The cluster remote path (`event_stream` set, task on another replica) closes at interrupted states. That is an internal Python inconsistency. |
| Q1.3 | TCK | No test checks closing at an interrupted state. STREAM-SUB-002 **requires** SubscribeToTask on an INPUT_REQUIRED task to stay open until a later turn makes it terminal. AUTH-INTASK-005 (SHOULD keep streams open at AUTH_REQUIRED) is defined but has no test. |
| Q1.5 | Recommendation | **(a) Relax the RequestHandler contract.** Wording is below. Option (b) would differ from the Python default and cut off events of agents that keep running. If it included AUTH_REQUIRED, it would also break the §7.6.1 SHOULD. |
| Q2.1 | When can `TurnNotActiveException` escape `onCancelTask`? | Only when an agent or storage breaks its contract. **(i) Non-terminal task:** the executor's `cancel` sends through a stale processor (kept from an earlier `execute`/`cancel`) or rethrows an unrelated `TurnNotActiveException`, or the task disappears from storage. **(ii) Terminal task:** a coroutine started outside the agent job stores a terminal event between the last read and the server's forced CANCELED publish (`TurnManager.kt:929`, unguarded). The ordinary race, where the running turn completes during the cancel, is **already mapped**: `TurnManager.kt:881-914` returns NotCancelable, or the CANCELED task, and tests exist. |
| Q2.2 | Python | Sending to a closed queue never throws: the event is dropped with a warning. The server then forces CANCELED on a non-terminal task and returns the stored task. Local path: if the task finished during the cancel, it **returns the terminal task as is**, even COMPLETED. Cluster path: if the task finished during the cancel, it returns CANCELED if the stored state is CANCELED, else raises TaskNotCancelableError. Exceptions from `executor.cancel` mark the task FAILED and are re-raised. |
| Q2.3 | Spec | It doesn't define the race. §3.1.5: "success is not guaranteed (e.g., the task might have already completed or failed…)". TaskNotCancelableError is for "not in a cancelable state (e.g., already completed, failed, or canceled)". |
| Q2.4 | Mapping | Terminal → keep the existing rule: CANCELED → return the stored task, other terminal state → `A2ATaskNotCancelableException`. Non-terminal → **treat it like an executor that returned normally**: force CANCELED (cancel and join the agent job, publish CANCELED) and return the stored task. Log a warning. Task vanished → `A2ATaskNotFoundException`. Also guard the forced publish at `:929` the same way. |

---

# Q1: When does a SendStreamingMessage stream end at an interrupted state?

## Answer

The spec doesn't require it. For SendStreamingMessage, the only RFC 2119 close rules are: after a Message, and when the task reaches a **terminal** state (§3.1.2). Interrupted states appear in an informal sentence of the HTTP+JSON binding section and in an explanatory topic doc, not in any MUST, SHOULD, or MAY. §7.6.1 even says the agent SHOULD keep active streams open after AUTH_REQUIRED. The Python reference's default handler behaves exactly like Koog's `A2AServer`: the stream ends at a Message, at a terminal state, or when the agent's `execute` returns. The TCK checks nothing about closing at interrupted states. Koog's RequestHandler contract is stricter than the spec, Python, and Koog's own implementation. Relaxing it (option a) is the evidence-backed choice.

## Requirements

| # | Requirement | Tier | Bindings | Citation |
|---|---|---|---|---|
| R1 | Message-only stream: exactly one Message, then close immediately | MUST | all | spec v1.0.1 §3.1.2, `docs/specification.md:208` |
| R2 | Task stream: begins with the Task, then 0+ status/artifact updates. "The stream MUST close when the task reaches a terminal state (COMPLETED, FAILED, CANCELED, REJECTED)." | MUST, capability:`streaming` | all | §3.1.2, `:210` |
| R3 | SubscribeToTask: "The stream MUST terminate when the task reaches a terminal state." The first event MUST be the Task. | MUST, capability:`streaming` | all | §3.1.6, `:309-311` |
| R4 | Blocking SendMessage "MUST wait until the task reaches a terminal state … or an interrupted state (INPUT_REQUIRED, AUTH_REQUIRED) before returning". `return_immediately` "has no effect … for streaming operations, which always return updates in real-time". | MUST (SendMessage only) | all | §3.2.2, `:446`, `:450-454`; proto `a2a.proto:155-160` (v1.0.1) |
| R5 | "If the credential is received out-of-band, the agent SHOULD maintain any active response streams with the client after setting the TaskState to TASK_STATE_AUTH_REQUIRED. The agent MAY immediately continue Task processing after receiving the credential…" | SHOULD | all | §7.6.1, `:1931` |
| R6 | "Streaming responses are simple, linearly ordered sequences: first a Task (or single Message), then zero or more status or artifact update events until the task reaches a terminal or interrupted state, at which point the stream closes." | **No RFC 2119 keyword.** Descriptive. In the **HTTP+JSON** binding section only. | HTTP+JSON (§11.7) | `docs/specification.md:2973` |
| R7 | "Stream Termination: When a task reaches a terminal or interrupted state (e.g., … INPUT_REQUIRED), the server closes the stream and sends no further updates." | Explanatory topic doc, not normative | n/a | `docs/topics/streaming-and-async.md:23` (v1.0.1) |
| R8 | Proto enum comments: INPUT_REQUIRED and AUTH_REQUIRED are "an interrupted state". No stream semantics. | Definition | all | `a2a.proto:199-207` (v1.0.1) |
| R9 | The JSON-RPC binding §9.4.2 (`:2316-2330`) and the gRPC binding §10.7 (`:2737-2741`) say nothing about stream end. | n/a | JSON-RPC, gRPC | |

Events after INPUT_REQUIRED within the same request: the spec neither forbids nor requires them. §3.1.2 allows "zero or more" updates before the terminal close. §3.4.3 (`:630-633`) describes input-required only as "the client continues the interaction by sending a new message with the same taskId". §7.6.1 explicitly expects processing to continue after AUTH_REQUIRED, on the same stream if the credential arrives out of band.

## Details: Python reference (V2 handler, the default: `request_handlers/__init__.py:46` `DefaultRequestHandler = DefaultRequestHandlerV2` in both 1.3.0 and main)

**Streaming send** (`default_request_handler_v2.py` 1.3.0:481-510, main:555-585). The handler iterates `active_task.subscribe(request=…)` and never breaks: "Do NOT break here as we rely on AgentExecutor to yield control." (1.3.0:496, main:572). `ActiveTask.subscribe` (`active_task.py` 1.3.0:753ff, main:774-881) returns when it dequeues **its own request's `_RequestCompleted`** (main:851-861). The producer enqueues that only after `agent_executor.execute(...)` returns (main:709-719). The subscription also ends on `QueueShutDown` (main:872). The queue shuts down at a terminal state (`_handle_terminal_state`, main:425-432) or after a Message (`_handle_message_completion`, main:292-299). The stream therefore ends **at a Message, at a terminal state, or when `execute` returns**, never because the state is INPUT_REQUIRED or AUTH_REQUIRED.

**Blocking send** (1.3.0:439, main:503-515). It breaks on a Task in `TERMINAL | INTERRUPTED` states. "AgentExecutor will continue to run in the background."

**Resubscribe** (1.3.0:572ff, main:661-700):
- Local / single-process: `active.subscribe(include_initial_task=True)` with no request, so `request_id` is `None` and every `_RequestCompleted` is skipped (`continue`, main:861). The stream stays open **across interrupted states and across turns** until the queue shuts down at a terminal state, a Message, or teardown. (On main, `interrupted_task_timeout` can also release an idle interrupted ActiveTask, main:1045-1075. It is opt-in, default `None`.)
- Cluster remote (`event_stream` configured, task on another replica): `_subscribe_remote` returns on a Message or on a status update or Task in **`TERMINAL | INTERRUPTED`** states (1.3.0:633-638, main:730-737). Python's local and remote resubscribe therefore disagree.

**Legacy handler** (`LegacyRequestHandler`, `default_request_handler.py:81`, not the default). `EventConsumer.consume_all` treats INPUT_REQUIRED (but not AUTH_REQUIRED) as a final event and closes (`events/event_consumer.py:70-90`, line 79 in both versions). Its streaming send (`default_request_handler.py:482-516`) and subscribe (`:651-690`) therefore close at INPUT_REQUIRED.

**Tests (main):**
- `tests/integration/test_scenarios.py:1305` `test_scenario_auth_required_side_channel[v2|legacy × streaming]`. The agent sends WORKING, then AUTH_REQUIRED, waits for a side channel, then sends COMPLETED. In streaming mode the test reads AUTH_REQUIRED, releases the side channel, and asserts that the **same stream** then yields COMPLETED. The stream doesn't close at AUTH_REQUIRED, for either handler.
- `test_scenarios.py:1220` `test_scenario_resumption_from_interrupted`. The agent sends INPUT_REQUIRED and returns. The stream yields `[INPUT_REQUIRED]` and ends; the follow-up stream yields `[COMPLETED]`. The test can't tell "closed at interrupted" from "closed at end of turn".
- `test_scenarios.py:1964` `test_restore_task_input_required_state[sub_listen]`. A SubscribeToTask opened on an INPUT_REQUIRED task stays open through the follow-up turn and ends with COMPLETED (V2). Legacy streaming is documented as broken there.
- `tests/server/request_handlers/test_default_request_handler_v2.py:2715` `_ParkThenHangAgent` sends INPUT_REQUIRED and keeps running. It is used with blocking `return_immediately=True` only.

I found no Python test of "streaming send, INPUT_REQUIRED, agent keeps sending". The behavior above follows from the code, and the AUTH_REQUIRED test shows the same mechanism.

## Details: TCK

- CORE-STREAM-003 (`tck/requirements/core_operations.py:178-195`, MUST): "closes at terminal state". Interrupted states aren't mentioned.
- STREAM-SUB-002 (`tck/requirements/streaming.py:100-113`, MUST). The test `tests/compatibility/core_operations/test_task_lifecycle.py:360-410` creates the task with `create_working_task`. That helper puts the task in **INPUT_REQUIRED** (`_task_helpers.py:55-64`, prefix `tck-input-required`). The test subscribes, sends a follow-up "Complete" message 0.5 s later, and asserts that the stream closes with a terminal last event. A SubscribeToTask that closed at the interrupted snapshot, or at the end of a turn, **fails** this test.
- STREAM-ORDER-001 (`test_stream_ordering.py:165-208`) checks only that states don't regress. INPUT_REQUIRED and AUTH_REQUIRED rank with WORKING (`:58-67`). The docstring says "last event is terminal", but the code doesn't check it.
- CORE-EXECUTION-MODE-001 (`core_operations.py:388-405`, blocking returns at terminal or interrupted) is defined, but no test references it.
- AUTH-INTASK-005 (`tck/requirements/auth.py:139-151`, SHOULD keep streams open at AUTH_REQUIRED) is defined, but no test references it.

## Koog status

- Contract: `a2a-core/src/commonMain/kotlin/ai/koog/a2a/transport/ServerTransport.kt:63-64`: "The flow completes when the stream must close: after the [Message], at a terminal task state, or, for SendStreamingMessage only, at an interrupted one (e.g. input required)."
- Implementation: `a2a-server/.../A2AServer.kt:453-497` `emitTurnEvents` stops at a `Message` or a terminal event (`:470`). Otherwise it waits for `turn.outcome` (`:475`), so the stream ends when the turn ends, whatever the task state. `onSendMessageStreaming` KDoc `:646-650` already says "the end of the turn (e.g. at an interrupted state)". Blocking `onSendMessage` returns at interrupted states (`:616`).
- SubscribeToTask: `TurnManager.kt:740-746` ends only after a terminal event. That matches the spec, the Python local path, and TCK STREAM-SUB-002.
- Gap: only the contract text. The implementation matches the Python default.

### Consequence table

Setup: the stream request starts a new task. Every row assumes `capabilities.streaming = true`.

| Agent behavior | Koog today (end of turn) | Python V2 1.3.0 / main (default) | Koog under option (b) (close at INPUT/AUTH_REQUIRED) |
|---|---|---|---|
| **A.** Task(WORKING), then INPUT_REQUIRED, **keeps running**: artifact, then COMPLETED (or a later status), then returns | The stream delivers INPUT_REQUIRED, the artifact, and COMPLETED, and closes at COMPLETED (or when `execute` returns). A follow-up message sent meanwhile waits for the turn to end (turn slot). | Same. The stream ends at COMPLETED or at `_RequestCompleted`. A follow-up waits on `_request_lock` (`active_task.py` main:677). | The stream closes right after INPUT_REQUIRED. The artifact and COMPLETED reach only SubscribeToTask streams and push. The requester must GetTask or SubscribeToTask to see them. If it answers the "input request", its follow-up blocks until the still-running turn ends. |
| **A′.** Same, but AUTH_REQUIRED with an out-of-band credential | Stream kept open: satisfies the §7.6.1 SHOULD. | Same (tested: `test_scenarios.py:1305`). | Stream closed at AUTH_REQUIRED: **breaks the §7.6.1 SHOULD** (TCK AUTH-INTASK-005, untested). |
| **B.** Task, then INPUT_REQUIRED, then **returns** | The stream delivers INPUT_REQUIRED and closes when the turn ends, immediately after. | Same. | It closes at INPUT_REQUIRED. The client sees the same thing. The difference shows only if the agent sends events between INPUT_REQUIRED and returning: (b) drops them from this stream. |
| **B′.** Task, INPUT_REQUIRED, artifact (e.g. a draft), then returns | Delivers all three. | Delivers all three. | Delivers the first two. The artifact appears only through GetTask, SubscribeToTask, or push. |
| **C.** (D-S5) Task(WORKING), then **returns** without an interrupted or terminal state | The stream ends in WORKING. | Same (`_RequestCompleted`). | Unchanged: still ends in WORKING. |
| Legacy Python handler (for reference) | — | `LegacyRequestHandler`: A and B close at INPUT_REQUIRED. A′ stays open. | — |

## Recommendation

**(a) Relax the contract.** Option (b) has no normative backing. It would make Koog differ from the Python default (the interop reference), cut off events of agents that keep running, and, if it included AUTH_REQUIRED, break a SHOULD. The only upstream text that favors (b) is the informal §11.7 sentence and the topic doc. Those support allowing the close, not requiring it.

Proposed wording for the RequestHandler bullet (`ServerTransport.kt:63-64`):

```
 * - The flow completes when the stream must close: after the [Message], or at a terminal task state. A
 *   SendStreamingMessage flow may also complete earlier, while the task isn't terminal: at an interrupted state
 *   (input required, auth required) or when the implementation stops streaming the request (e.g. at the end of the
 *   agent's turn). The client then follows the task with GetTask or SubscribeToTask. A SubscribeToTask flow
 *   completes only at a terminal state. The transport closes the stream when the flow completes.
```

`A2AServer.onSendMessageStreaming` keeps its own list and states the choice: "the end of the turn, whatever the task state: an agent that sends an interrupted state and keeps running keeps the stream open until it returns; one that returns while the task is working ends the stream without an interrupted or terminal state." It can link to the AUTH_REQUIRED SHOULD in §7.6.1.

## Testability notes

- Koog unit tests (A2AServer streaming): (1) The agent sends INPUT_REQUIRED, then an artifact, then COMPLETED. Assert that the requester stream gets all of them. This pins option (a). (2) The agent sends INPUT_REQUIRED and returns. Assert that the stream ends after INPUT_REQUIRED.
- TCK: STREAM-SUB-002 already pins the SubscribeToTask side. Nothing in the TCK distinguishes (a) from (b) for SendStreamingMessage.

---

# Q2: CancelTask leaking `TurnNotActiveException`

## Answer

`TurnNotActiveException` (`a2a-server/.../exceptions/Exceptions.kt:26`, not an `A2AException`) has two throw sites. One is a closed `TurnEventProcessor` (`TurnEventProcessor.kt:109-133`, `:150-152`). The other is `TaskEventStream.publish` once a terminal event is stored (`TaskEventStream.kt:297-299`). `TurnManager.cancelTask` already catches it from the executor (`TurnManager.kt:877-914`). It is swallowed when the task is terminal afterward, so the common race needs no change: the running turn completes during the cancel, the executor's later CANCELED is rejected, and the result is `A2ATaskNotCancelableException` (`testCancelRacingWithTurnReachingCompletedFailsWithNotCancelable`, `A2AServerCancelTest.kt:356`) or the CANCELED task (`:420`). It still escapes, and becomes "Internal error" on the wire, in these cases.

## Escape paths, with the task state

Under the turn gate held by `withTaskProcessor` (`TurnManager.kt:794-838`), the running turn's processor can't be closed by turn end: `monitorTurn` closes it and removes the turn under the same gate (`:631-650`). Agent-job completion alone doesn't close it. The processor that the executor receives therefore closes only after an **applied terminal event** (`TurnEventProcessor.kt:190`) or a Message (`:129`). A Message is impossible here, because the task exists. A standalone processor is closed only in the `finally` after the block (`:833`).

| # | Path | Line | Task state when it escapes | Contract broken |
|---|---|---|---|---|
| E1 | `executorCancel` sends through a **stale processor**, kept from an earlier `execute` (closed at that turn's end) or an earlier `cancel` (closed after that block) | rethrown at `:914` | **Non-terminal** (e.g. INPUT_REQUIRED idle, or WORKING with a running turn) | "Where to send from" (`TurnEventProcessor.kt:37-42`) |
| E2 | `executorCancel` throws a `TurnNotActiveException` from elsewhere, e.g. a nested server or processor | `:914` | Non-terminal | None strictly. It's indistinguishable from E1. |
| E3 | After a caught `TurnNotActiveException`, the re-read returns `null` (task deleted, or storage visibility changed) | `:914` (`current == null` branch) | Absent | `TaskStorage` |
| E4 | A coroutine **outside** the agent job (leaked from `execute`/`cancel`, sending through the still-open running or standalone processor) stores a terminal event after the `current` read at `:920`/`:910` and before the forced `publish` at `:929`. `stream.publish` then throws `TurnNotActiveException`, uncaught. | `:929` | **Terminal** (e.g. COMPLETED, or the executor's own late CANCELED) | "Where to send from" |
| E5 | The stream thinks the task is terminal but storage doesn't. Only possible if `TaskStorage.update` reports success without persisting. (`interruptAll` sets `isTerminated` from a read, `TaskEventStream.kt:370-381`, so it stays consistent.) | `:914` | Non-terminal | `TaskStorage.update` |

The FAILED publish inside the catch block (`:887-905`) is already guarded: its failure is added as suppressed.

In the supported model, then, the leak needs an agent or storage contract violation. Both the terminal case (E4) and the non-terminal case (E1-E3, E5) are reachable.

Note: `catch (e: TurnNotActiveException)` (`:881`) comes before `catch (e: Exception)`. So when an executor cancels `agentJob` and then hits a closed processor, the "cancelled job, then mark FAILED" handling (`:884-909`) doesn't run. That's harmless under the mapping below, because the forced-CANCELED path cancels and joins the job anyway.

## Python in the equivalent races

- Closed queue: `EventQueueSource.enqueue_event` catches `QueueShutDown`, logs "Queue was closed during enqueuing. Event dropped." and returns (`events/event_queue_v2.py:248-255`, same in both versions). `executor.cancel` therefore never sees an error for a closed channel. That is Python's analog of Koog's closed processor.
- `ActiveTask.cancel` (main:883-984, 1.3.0:862ff):
  - If the producer is live, it calls `executor.cancel`. If that raises an `Exception`, it marks the task FAILED (`_mark_task_as_failed`, main:944-948 and 1100-1121; only if the task isn't terminal) and re-raises. Any non-A2A error becomes an internal error. Tested: `test_scenarios.py:677`.
  - Then it waits for `_is_finished`, re-reads the task, and **forces CANCELED if the task isn't terminal** (main:960-983). Tested: `test_scenarios.py:2441` "cancel of parked task does not silently succeed". The docstring says either success or TaskNotCancelableError is acceptable, but silent no-op is not.
  - **Returns the task as stored, whatever its terminal state** (main:984). A task that completed during the cancel comes back as COMPLETED, with no error. `_cancel_local` returns it unchecked (`default_request_handler_v2.py` main:311-331). Only UnsupportedOperationError becomes TaskNotCancelableError (main:323-324), and a Message result becomes InternalError. `test_active_task.py:637` `test_active_task_cancel_already_finished` covers "already finished: executor.cancel not called" but doesn't assert the return value, so the COMPLETED return follows from the code, not from a test.
- Pre-check: a terminal task gets TaskNotCancelableError (main:299-301).
- Cluster remote cancel (main:333-351): on a concurrent modification it re-reads. A CANCELED task is returned; any other state raises TaskNotCancelableError. This **differs from the local path**, which returns COMPLETED as is.

## Spec

§3.1.5 (`docs/specification.md:264-283`): "The server will attempt to cancel the task, but success is not guaranteed (e.g., the task might have already completed or failed, or cancellation might not be supported at its current stage)." Output: "Updated Task with cancellation status". Errors: "TaskNotCancelableError: The task is not in a cancelable state (e.g., already completed, failed, or canceled)." The spec doesn't address a task that becomes terminal during the cancel. Koog's existing choice is consistent with the error definition and with Python's cluster path: return the CANCELED task, or `A2ATaskNotCancelableException` for any other terminal state. The TCK tests only the static cases: CORE-CANCEL-001/002/003 (`test_task_lifecycle.py:188-240`, `jsonrpc/test_error_codes.py:106`). It has no race tests.

## Recommended mapping (in `TurnManager.cancelTask`, so `A2AServer.onCancelTask` needs no change)

1. After a `TurnNotActiveException` from `executorCancel` (replaces `:914`):
   - `current == null`: throw `A2ATaskNotFoundException` (E3).
   - `current` terminal: unchanged. Fall through to the final check: CANCELED returns the task, otherwise `A2ATaskNotCancelableException`.
   - `current` not terminal: **log a warning and continue as if the executor had returned normally.** That means the existing forced path at `:917-941`: cancel and join `agentJob`, re-read, publish CANCELED, return the stored task (E1, E2, E5). Rationale: the closed processor means only the executor's events weren't accepted. The task is still cancelable, so `A2ATaskNotCancelableException` would be false. This matches Python, which drops the closed-channel event and then forces CANCELED. An acceptable minimal alternative is `A2ATaskNotCancelableException`, which Python's test `:2441` explicitly allows, but it leaves a cancelable task running.
2. Guard the forced `publish` at `:929` (E4): on `TurnNotActiveException`, re-read. If the task is terminal, fall through to the final check: CANCELED returns the task, otherwise `A2ATaskNotCancelableException`. If it isn't terminal (impossible per `TaskEventStream.kt:297`), rethrow as is.
3. Update the KDoc: drop `@throws TurnNotActiveException` (`TurnManager.kt:863-864`). `A2AServer.onCancelTask` and `AgentExecutor.cancel` (`:114-169`) then need no mention of it. Optionally add one line to `AgentExecutor.cancel`: "events sent through a closed processor are rejected; the server still cancels the task".

Don't adopt Python's local-path "return COMPLETED as is". Koog's `A2ATaskNotCancelableException` for a non-CANCELED terminal state follows the §3.1.5 error definition, matches Python's cluster path, and is already tested.

## Minimal tests (A2AServerCancelTest)

- **Stale processor, idle task (E1):** the executor stores the processor from `execute`. The agent sends Task, then INPUT_REQUIRED, and returns. `cancel` sends CANCELED through the stored (closed) processor. Expect `onCancelTask` to return a task with state CANCELED, with no status message (the forced one). Also expect `taskStorage.read(TASK_ID)` to be CANCELED and an open SubscribeToTask stream to end with that CANCELED update. Today this fails with `TurnNotActiveException`. The same test with a running turn: the stale processor is the one from a previous turn, and the agent job is cancelled.
- **Terminal at forced publish (E4):** a `TaskStorage` wrapper whose `get`, on the read after `agentJob.cancelAndJoin()` (or on the standalone read), launches a coroutine in `backgroundScope` that sends COMPLETED through a processor leaked from `execute` (the running turn's, still open), and yields. Expect `A2ATaskNotCancelableException` and a stored COMPLETED task. A variant where the leaked send is CANCELED expects the CANCELED task to be returned.
- **Vanished task (E3):** a storage wrapper that returns `null` after the executor's `TurnNotActiveException`. Expect `A2ATaskNotFoundException`.
- Keep `testCancelRacingWithTurnReachingCompletedFailsWithNotCancelable` (`:356`) and `testCancelRacingWithTurnReachingCanceledReturnsCanceledTask` (`:420`) as regression tests for the terminal mapping. `testProcessorLeakedByFailedIdleCancelRejectsEventsAfterCancelReturns` (`:691`) is unaffected: there the leaked send happens after `onCancelTask` returns.

## Discrepancies

- Spec: the §11.7 (HTTP+JSON) sentence and `docs/topics/streaming-and-async.md:23` describe closing at an interrupted state. §3.1.2 has no such rule, and §7.6.1 says SHOULD keep streams open at AUTH_REQUIRED. This is an internal spec inconsistency. The normative core (§3.1.2) wins.
- Python: the V2 local resubscribe stays open across interrupted states, but the V2 cluster remote resubscribe closes at them (`default_request_handler_v2.py` main:730-737). The legacy handler closes the stream at INPUT_REQUIRED but not AUTH_REQUIRED. On a cancel/finish race, the local cancel returns any terminal task, while the cluster cancel raises TaskNotCancelableError unless the task is CANCELED.
- TCK: the STREAM-ORDER-001 docstring claims a terminal-last-event check that the code doesn't perform (`test_stream_ordering.py:180` vs `:145-160`).

## Open questions

- C1 side effect: should `A2AServer` document D-S5 (a stream that ends in WORKING) as a hint that agents should end a turn in an interrupted or terminal state? That is a docs question, not a protocol one.
- Python's cluster resubscribe closes at interrupted states. If Koog ever adds multi-replica SubscribeToTask, decide this separately: TCK STREAM-SUB-002 would fail with that behavior.
