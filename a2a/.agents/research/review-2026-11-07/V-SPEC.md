# V-SPEC: verification of spec and Python-SDK claims behind Medium+ findings and open questions

Commit: d487f7b98 (Koog code read with `git show d487f7b98:…`; the worktree HEAD is 6a600781b and was not touched).

Sources:
- Spec: `spec-v1.0.1/specification.md` and `spec-v1.0.1/a2a.proto` in this folder (exported from tag `v1.0.1`, commit
  `3303592` of `a2a-protocol`). ADR-001 read at `v1.0.1`. `branch-vs-v1.0.1.diff` checked. It is editorial only (link
  fixes, `PushNotificationConfig` → `TaskPushNotificationConfig` names, signing links, one `AgentInterface.url` comment).
  None of the claims below depends on branch-only text.
- Python SDK: tag **v1.3.0** read with `git show v1.3.0:…`. The local checkout is `28f8a62` = `v1.3.0-19`, `pull --ff-only`
  says it is up to date. v1.3.0 is also what the Koog Python test server pins at d487f7b98
  (`a2a/test-python-a2a-server/uv.lock`: `a2a-sdk 1.3.0`, `sse-starlette 3.0.2`). `DefaultRequestHandler` is
  `DefaultRequestHandlerV2` (`src/a2a/server/request_handlers/__init__.py:46`).
- TCK: the pinned clone `a2a/test-tck/a2a-tck/`, read only (I couldn't run `git log` on it: worktree guard).

Line numbers: `spec:N` is `spec-v1.0.1/specification.md`, `proto:N` is `spec-v1.0.1/a2a.proto`, `py:` paths are
a2a-python at v1.3.0. Many Phase 1/2 reports cite branch line numbers (spec) or `main` line numbers (Python). They are
off by a few lines up to about 30. The sections are right unless the table says otherwise.

## Verdicts

| Question / finding | Verdict | Evidence (one line) |
|---|---|---|
| CORE-01 (implicit presence) | **Partly holds. Medium for ListTasksResponse and OAuth `scopes`; Low for the AgentCard arrays** | §5.7 spec:1263: REQUIRED fields "MUST be present and set", implementations "SHOULD validate … and reject"; "Arrays marked as required MUST contain at least one element". A conformant peer can omit only fields whose legitimate value is the proto default: `tasks: []`, `totalSize: 0`, and `scopes: {}` |
| CORE open question (§5.7 vs empty `tasks`) | **Holds: the spec contradicts itself** | spec:1263 "at least one element" vs proto:705 `repeated Task tasks … REQUIRED`, where an empty result is normal |
| CLIENT-01 (§8.3.2 tenant/interface) | **Holds, Medium; one more MUST supports it** | §8.3.2 spec:1995-2000 "Clients **MUST** … Set the `tenant` field … to exactly the value declared in the selected `AgentInterface`"; §3.6.3 spec:745 "SDKs … MUST provide mechanisms to help clients manage protocol versioning". Python cites hold at v1.3.0 |
| CLIENT-02 (extended card replacement scope) | **Holds as architecture, Medium. Not a spec violation** | §3.1.11 spec:425 and §13.3 spec:3158 make it a SHOULD: replace the cached card "for the duration of their authenticated session". Mutating is conformant; the problem is the missing session scope. Python mutates too (`py: client/base_client.py:368`, not :396) |
| SRV-API-01 (historyLength on streamed Task events) | **Holds, Medium** | proto:150-154 "The server MUST NOT return more messages than the provided value". Python projects every streamed `Task` (`py: default_request_handler_v2.py:503-504`; the legacy handler at :495-498) |
| Open question: blocking SendMessage returns in WORKING | **The claim holds. Koog = Python. The spec contradicts itself** | §3.2.2 spec:446 MUST wait for a terminal or interrupted state, vs §3.1.1 spec:180 "MUST return immediately" and §3.3.3 spec:567. Python v1.3.0 returns the stored WORKING task when the agent returns (`py: default_request_handler_v2.py:450-461`, `active_task.py:701, 829-838`) |
| INT-FLOWS-01 (TaskNotCancelable for terminal) | **Holds, Medium. The level is "defined error", not an RFC MUST** | §3.1.5 spec:276 lists `TaskNotCancelableError` "already completed, failed, or canceled", with no keyword; the §3.3.2 table is at spec:556. The overwrite of a terminal state is the real defect. In the race, Python returns the stored terminal task without an error (`py: active_task.py:934-958`) |
| INT-FLOWS-04 (task id uniqueness) | **Holds, Low** | §3.4.2 spec:611 "Agents **MUST** generate a unique `taskId` for each new task" |
| INT-STORAGE-04 (ListTasks ordering, statusTimestampAfter) | **Holds, Medium** | Two MUSTs: spec:254 "sorted by last update time", spec:262 "sorted by their status timestamp". `TaskStatus.timestamp` has no REQUIRED (proto:216-218). The Python server doesn't stamp either, only on FAILED (`py: active_task.py:186,195`); its `TaskUpdater` stamps. TCK: CORE-LIST-003 (MUST) is declared but no test uses it |
| SRV-STREAM-01 (§3.5.2 same events, same order) | **Holds, Medium** | spec:691-692 "Events MUST be broadcast to all active streams"; "Each stream MUST receive the same events in the same order". Python has no gap: its dispatcher is a separate task. Its evicted subscribers also end *without* an error, though |
| §3.1.6 Task-first on SubscribeToTask | **MUST (all bindings, capability: streaming). Koog conforms** | spec:311 "The operation MUST return a `Task` object as the first event in the stream". Koog: `TurnManager.subscribe` emits the snapshot first (`TurnManager.kt:659-670`) |
| SRV-PUSH: retries | **The spec contradicts itself: SHOULD (§13.2) vs MAY (§4.3.3). Python has none** | spec:3111 "Agents **SHOULD** implement retry logic with exponential backoff" vs spec:885 "Agents MAY implement retry logic". Python's sender is best-effort and never retries (`py: tasks/base_push_notification_sender.py:67-170`) |
| SRV-PUSH: at least one attempt | **MUST holds** | spec:884 "Agents MUST attempt delivery at least once for each configured webhook". Python skips delivery when reading the config store fails, same as Koog |
| SRV-PUSH-06: webhook Content-Type | **Holds, Low. Effectively a SHOULD, by reference** | §4.3.3 spec:851 shows `application/a2a+json` in an example with no keyword. §3.5.1 spec:677 says webhooks use "the JSON payloads as defined in the HTTP protocol binding", and §11.1 spec:2750 says "`application/a2a+json` **SHOULD** be used". Python posts `application/json` (httpx `json=`, `py: base_push_notification_sender.py:143-147`) |
| SRV-PUSH-09: owner scoping of configs | **Holds, Low** | §13.1 spec:3093: push config operations "**MUST** verify the client has appropriate access rights according to the agent's authorization model". The model is agent-defined. Python's default store scopes reads by owner and dispatches across owners (`py: tasks/inmemory_push_notification_config_store.py:23-100`) |
| SRV-PUSH-01: Python pushes inline | **Holds** | `py: active_task.py:389-411` awaits `send_notification` in the consumer; `base_push_notification_sender.py:97-98` uses `asyncio.gather` over the configs |
| TR-JSONRPC-03 (envelope codes, notifications, null ids) | **Holds, Low** | §9.3 spec:2270 "All JSON-RPC requests **MUST** follow the standard JSON-RPC 2.0 format"; §9.5 table spec:2440-2446. The A2A spec says nothing about notifications or null ids. Python: batch → -32600, `jsonrpc` must be exactly `"2.0"`, a null id is accepted (`py: routes/jsonrpc_dispatcher.py:233-262`) |
| TR-JSONRPC-04 / INT-STORAGE-03 (empty tenant = absent) | **Holds, Low** | `string tenant` has implicit presence (proto:350, 649, 678 …), so `""` and an omitted field are the same in ProtoJSON. §8.3.2 spec:2000 says "omit the field if `tenant` is not set". Python normalizes to `''` (`py: jsonrpc_dispatcher.py:320`) |
| TR-SERVER-HTTP-02 (CORS) | **Holds, Medium. The spec says nothing on CORS, but other MUSTs make the bug certain** | No CORS or browser text in the spec. §3.6.1 spec:712 says clients MUST send `A2A-Version`, and §9.2 spec:2242 says service parameters MUST be HTTP headers. So every conformant browser JSON-RPC client sends a preflight that lists `a2a-version`. Python ships no CORS at all (no `CORSMiddleware` in `src/a2a` at v1.3.0) |
| SSE heartbeat default | **The spec says nothing. Python pings every 15 s by default** | `py: routes/common.py:71` `EventSourceResponse(content)` passes no `ping`; sse-starlette 3.0.2 has `DEFAULT_PING_INTERVAL = 15` (checked in the test-server image) |
| SRV-TASKS-02 (artifact append vs Python) | **Holds, Medium; point (2) is narrower than stated** | (1) Python merges *status*-event metadata into the task, but not artifact-event metadata (`py: tasks/task_manager.py:263-268`). (2) On append Python merges only `parts` and `metadata`, and drops `name`/`description`/`extensions` like Koog (`:79-84`). (3) Python raises `InvalidAgentResponseError` (`:85-96`). The spec says nothing beyond proto:316-317 "appended to a previously sent artifact with the same ID" |
| SRV-API-02 / INT-WIRE-03 (error message content) | **No spec requirement. Keep Medium only as a Koog-internal inconsistency and security hygiene; not conformance** | §3.3.2 spec:500 "SHOULD provide actionable information"; spec:534 "SHOULD log system errors". The only no-leak wording is for authorization (spec:513, 516, 527, 3098). spec:3197 is about logs. Python echoes `str(e)` (`py: jsonrpc_dispatcher.py:359` unary, `:604` SSE) |
| Side check: TR-CLIENT-HTTP-03's A2AClient-level alternative | **Don't use the alternative; the transport fix is right** | "a stream ends normally only after a terminal or interrupted state" is too strong. §3.1.2 spec:210 requires a close *at* terminal states and doesn't forbid an earlier close. Python servers end the stream when the agent returns, even in WORKING (`py: active_task.py:829-838`) |
| Side check: SRV-STREAM and SRV-TURN open-question cites | **Wrong sections** | "spec line 3002, streaming section" is §11.7 (spec:2973, REST binding only). "spec:448, §3.1.1 area" is §3.2.2 |

## Details

### CORE-01: implicit presence (ProtoJSON omission)

What the release says:
- §5.7 spec:1263: "Fields marked with `[(google.api.field_behavior) = REQUIRED]` indicate that the field **MUST** be
  present and set in valid messages. Implementations **SHOULD** validate these requirements and reject messages with
  missing required fields. Arrays marked as required **MUST** contain at least one element."
- ADR-001 (v1.0.1, rationale) adopts ProtoJSON. By default, ProtoJSON omits fields that have no presence and hold their
  default value, and parsers accept them missing. §5.5 makes ProtoJSON normative for enums.
- §3.1.4 spec:246: "The `nextPageToken` field MUST always be present in the response. … the field MUST be set to an
  empty string ("")."

Field by field (all are proto3 fields without presence):

| Field | proto | Can a conformant ProtoJSON peer omit it? |
|---|---|---|
| `AgentCard.supportedInterfaces`, `defaultInputModes`, `defaultOutputModes`, `skills`; `AgentSkill.tags` | proto:370, 387, 389, 393, 443 (REQUIRED repeated) | **No.** They MUST contain at least one element (§5.7), so they are never empty and never omitted. Koog rejecting a card without them is the behavior §5.7 recommends (SHOULD). Leniency here is only robustness against non-conformant peers |
| `AuthorizationCodeOAuthFlow.scopes`, `ClientCredentialsOAuthFlow.scopes`, `DeviceCodeOAuthFlow.scopes` | proto:591, 604, 644 (REQUIRED map) | **Yes, in practice.** §5.7's "at least one element" rule covers arrays, not maps, and an empty map can't be "present" in proto3. The deprecated sibling flows say "The map MAY be empty" (proto:615-617, 628-630; CORE cited 614-616) |
| `ListTasksResponse.tasks` | proto:705 (REQUIRED repeated) | **Yes.** An empty result is normal. The "at least one element" rule contradicts this; that is a spec defect worth raising upstream |
| `ListTasksResponse.totalSize` | proto:711 (REQUIRED int32) | **Yes.** `0` is the default value and is omitted |
| `ListTasksResponse.pageSize` | proto:709 | In theory (`0`). In practice it is ≥ 1 |
| `ListTasksResponse.nextPageToken` | proto:707 | **No.** §3.1.4 requires it present as `""`. A peer that omits it is non-conformant, but accepting it costs nothing |

Python: the server avoids omission for ListTasks with `always_print_fields_with_no_presence=True`
(`py: routes/common.py:33-44`). For the card, it merges in a v0.3 compat dict (`py: request_handlers/response_helpers.py:88-115`;
`:89-91` only *warns* on missing required fields). CORE's cites hold at v1.3.0.

Severity: keep **Medium**, but narrow the scope to `ListTasksResponse.tasks/totalSize/pageSize` and the three REQUIRED
`scopes` maps. Then `A2AClient.listTasks` against an empty result from a server using default ProtoJSON settings, and a
card with an empty-scopes OAuth flow, both fail to decode today. The AgentCard arrays are **Low**: robustness only, and
strict decoding there follows a SHOULD.

Koog emission: `ListTasksResponse` (`a2a-core/.../model/Responses.kt:21-26` at d487f7b98) has no defaults, so kotlinx
always encodes all four fields. That satisfies the `nextPageToken` MUST. If defaults are added, `@EncodeDefault` on
`nextPageToken` is required (MUST), and is advisable on `tasks`/`totalSize`/`pageSize` for Python-like output.

### CLIENT-01 and CLIENT-02

- §8.3.2 spec:1995-2000 (CLIENT cited 2002-2010, branch lines): "Clients **MUST** follow these rules: 1. … select the
  first supported transport 2. Prefer earlier entries … 3. Use the correct URL for the selected transport 4. Set the
  `tenant` field in every request message to exactly the value declared in the selected `AgentInterface` entry (omit
  the field if `tenant` is not set in that entry)". MUST, all bindings; for Koog it applies to the JSON-RPC client.
- More support for the `protocolVersion` point: §3.6.3 spec:745 "Tooling libraries and SDKs that implement the A2A
  protocol MUST provide mechanisms to help clients manage protocol versioning, such as negotiation of the transport and
  protocol version used." `resolveTenant` (`A2AClient.kt:248-250` at d487f7b98) ignores `protocolVersion`.
- Python at v1.3.0: `_find_best_interface` prefers `protocolVersion` 1.0 (`py: client/client_factory.py:239-284`). The
  transport uses the selected interface's URL (`:383-385`). The tenant is pinned once with `TenantTransportDecorator`
  (`:388-391`), and a request-level tenant takes precedence (`py: client/transports/tenant_decorator.py:31-37`). The
  cites in CLIENT.md are correct.
- CLIENT-02: §3.1.11 spec:425 and §13.3 spec:3158 (CLIENT cited :3187) are SHOULDs: "replace their cached public Agent
  Card … for the duration of their authenticated session or until the card's version changes". Koog's mutation is
  allowed. What's missing is the session scope (INT-ARCH-63 says the same). Python mutates `self._card` at
  `py: client/base_client.py:368`. Medium as architecture is fair. Don't re-label it [spec].

### SRV-API-01 and the "blocking returns WORKING" question

- MUST source: proto:150-154 (`SendMessageConfiguration.history_length`): "The server MUST NOT return more messages
  than the provided value, but MAY apply a lower limit." §3.2.4 spec:467 says the semantics are "consistent across all
  operations" and apply to "responses". Whether stream events count as "the response" is interpretation. The reference
  settles it in practice: both handlers apply `apply_history_length` to every streamed `Task`
  (`py: default_request_handler_v2.py:503-504`, legacy `default_request_handler.py:495-498`). The verdict holds.
- Blocking: §3.2.2 spec:446: "The operation MUST wait until the task reaches a terminal state … or an interrupted state
  … before returning." This contradicts §3.1.1 spec:180 "The operation MUST return immediately with either task
  information or response message" and §3.3.3 spec:567 "Operations return immediately". Python v1.3.0: the request's
  subscription returns on `_RequestCompleted` when `execute` returns (`py: active_task.py:695-702, 829-838`). Then
  `on_message_send` falls through to `result = await active_task.get_task()` and returns the WORKING task
  (`py: default_request_handler_v2.py:422-461`). So Koog (`A2AServer.kt:645-647`) matches the reference. Strictly, both
  break §3.2.2 when an agent returns early, but nothing is "waiting" any more at that point. Suggestion: document it on
  `AgentExecutor.execute` and raise the §3.1.1/§3.2.2 conflict upstream.

### INT-FLOWS-01 and INT-FLOWS-04

- §3.1.5 spec:264-283. Errors: "`TaskNotCancelableError`: The task is not in a cancelable state (e.g., already
  completed, failed, or canceled)". The §3.3.2 table is at spec:556. There is no RFC 2119 keyword, so this is the defined
  error, binding-neutral, mapped to -32002 in JSON-RPC (§5.4). Terminal states are terminal per the `TaskState`
  comments (proto:194-205). The intro of §3.1.5 also says "success is not guaranteed (e.g., the task might have already
  completed …)".
- Python: an already-terminal task → `TaskNotCancelableError` (`py: default_request_handler_v2.py:256-258`). In the
  *race*, `ActiveTask.cancel` waits for the consumer, re-reads, and writes CANCELED only `if task.status.state not in
  TERMINAL_TASK_STATES` (`py: active_task.py:934-958`). So it returns the COMPLETED task as a success response, never an
  error, and never overwrites. Koog's tested behavior (NotCancelable in the race) is stricter than Python. Both answers
  are defensible. Overwriting COMPLETED with CANCELED is not. The severity and the fix direction stand.
- INT-FLOWS-04: spec:611 "Agents **MUST** generate a unique `taskId` for each new task they create". spec:614-616
  says a client-provided `taskId` must reference an existing task, and client-chosen ids for new tasks are "**NOT**
  supported". It holds; Low is right, because only a custom `IdGenerator` can trigger it.

### INT-STORAGE-04: ordering and `statusTimestampAfter`

- spec:254 "Tasks MUST be sorted by last update time in descending order" and spec:262 "Implementations MUST return
  tasks sorted by their status timestamp time in descending order". These are two MUSTs with different keys. That is a
  spec ambiguity; "status timestamp" is the more specific one.
- proto:694-696 `status_timestamp_after`: "Only tasks with a status timestamp time greater than or equal to this value
  will be returned." `TaskStatus.timestamp` (proto:216-218) is not REQUIRED.
- Python v1.3.0 server: no stamping on ingest, except FAILED (`py: active_task.py:186, 195`). `TaskUpdater.update_status`
  stamps `now()` by default (`py: tasks/task_updater.py:67-95`). The in-memory store sorts by `(has timestamp, timestamp,
  id)` descending and drops timestamp-less tasks from `statusTimestampAfter` (`py: tasks/inmemory_task_store.py:23-38,
  121-133`), the same as Koog. So Koog matches Python's server. The gap is the missing agent-side helper. Medium stands,
  because the MUST is on the server and typical Koog agent code leaves the timestamp `null`.
- TCK: `CORE-LIST-003` "ListTasks sorts by status timestamp descending" (MUST,
  `tck/requirements/core_operations.py:277-282`) is declared, but no file under `tests/` references any CORE-LIST id.
  It is untested.

### SRV-STREAM-01 and §3.1.6

- spec:691-692 (§3.5.2), capability: streaming, all bindings: "Events MUST be broadcast to all active streams for that
  task" and "Each stream MUST receive the same events in the same order". A silent hole that later events follow
  breaks this. The claim holds.
- Python comparison, relevant to the fix direction: the fan-out runs in its own dispatcher task
  (`py: events/event_queue_v2.py:113-135`), so a cancelled producer can't interrupt a fan-out half-way. A full
  `evict_on_full` sink is closed immediately (`:101-111`), and its subscriber's generator just `break`s on `QueueShutDown`
  (`py: active_task.py:851-852`). So the stream ends *normally*, with no error and no terminal event. Python has no gaps
  but does end silently. SRV-STREAM-01's direction, error-closing the unreached subscribers, is stricter than the
  reference. That's fine and recommended.
- §3.1.6 spec:311: "The operation MUST return a `Task` object as the first event in the stream, representing the current
  state of the task at the time of subscription." MUST, all bindings, capability: streaming. Koog conforms: the snapshot
  and the registration are atomic, and the snapshot is emitted first (`a2a-server/.../turn/TurnManager.kt:659-670`,
  `TaskEventStream.kt:197-201`).
- Interrupted states: the binding-neutral §3.1.2 (spec:210) and §3.1.6 (spec:309) require closing at *terminal* states
  only. "until … terminal or interrupted state, at which point the stream closes" appears only in §11.7 (spec:2973,
  HTTP+JSON). It isn't a JSON-RPC requirement.

### SRV-PUSH

- Retries: §13.2 spec:3111 SHOULD vs §4.3.3 spec:885 MAY. This contradiction is the spec's. Python v1.3.0 has no
  retries and no timeout of its own (it uses the httpx client's), and it logs and returns `False`
  (`py: base_push_notification_sender.py:67-170`). Koog's "no retries" matches the reference and meets the MAY. It falls
  short of the §13.2 SHOULD.
- At least once: spec:884 MUST. Delivery attempts in normal operation satisfy it. Dropping queued events on a hard
  `cancel()` is a shutdown policy. Skipping on a failed `getAll` is the same as Python (`:75-88`).
- Timeout: spec:886 and spec:3110 SHOULD, 10–30 s recommended. Koog's 15 s default (`SimplePushNotificationSender.kt:55`)
  complies.
- Content-Type: see the table. A SHOULD by reference (spec:677 + spec:2750), with Python deviating. SRV-PUSH-06 Low stands.
- Owner scoping: spec:3093 MUST, but "authorization models are agent-defined" (spec:3080-3096). An unauthenticated
  in-memory default doesn't break it by itself. Exposing other callers' `credentials`/`token` touches spec:3122 ("SHOULD
  securely store … credentials"). Low stands.

### TR-JSONRPC-03 and TR-JSONRPC-04 / INT-STORAGE-03

- §9.3 spec:2270 makes JSON-RPC 2.0 conformance a MUST, so the envelope codes follow JSON-RPC 2.0 (-32700 only for
  invalid JSON, -32600 for a non-object or a batch). The §9.5 table (spec:2440-2446) lists the standard codes. The A2A
  spec has no rule on notifications or `"id": null`. JSON-RPC 2.0 itself says not to reply to notifications. Python
  replies and accepts a null id. Python cites (`py: jsonrpc_dispatcher.py:233-262`) hold. Low is right.
- Tenant: all request `tenant` fields are plain `string` (proto:649, 663, 678, 716 …), and `AgentInterface.tenant` is
  proto:350. In ProtoJSON, `""` equals unset. Python sets `call_context.tenant = getattr(specific_request, 'tenant', '')`
  (`py: jsonrpc_dispatcher.py:320`; TR-JSONRPC cited :322), which never yields "absent". Normalizing `""` → `null` in Koog
  is correct. Low is right.

### TR-SERVER-HTTP-02 and the heartbeat default

- The spec has no CORS, browser, or keep-alive text (grep of the release for cors|cross-origin|browser|heartbeat|ping).
- §3.6.1 spec:712 "Clients MUST send the `A2A-Version` header with each request". §9.2 spec:2242-2246 service parameters
  "MUST be transmitted as HTTP header fields". So a conformant JSON-RPC browser client always triggers a preflight that
  lists `a2a-version`. The Koog standalone CORS rejects that preflight, which makes the finding certain for every
  cross-origin browser client, not just Koog's. Python ships no CORS (left to the Starlette app). Medium stands.
- Heartbeat: the spec says nothing. The Python reference's JSON-RPC SSE response pings every 15 s by default
  (`py: routes/common.py:71`, sse-starlette 3.0.2 `DEFAULT_PING_INTERVAL = 15`, the version the test server pins).

### SRV-TASKS-02

- Proto: `TaskArtifactUpdateEvent.metadata` is "Metadata associated with the artifact update" (proto:320-321), and
  `append` means "appended to a previously sent artifact with the same ID" (proto:316-317). The spec doesn't say how
  metadata merges.
- Python v1.3.0 `task_manager.py`: a status update merges `event.metadata` into `task.metadata` (`:263-264`); an artifact
  update doesn't (`:266-268`). On append it merges `parts` and `artifact.metadata` only (`:79-84`), so `name`,
  `description`, and `extensions` from the chunk are dropped, as in Koog. An append to a missing artifact raises
  `InvalidAgentResponseError` (`:85-96`). SRV-TASKS cited `main` lines (83-98, 286-288).
- Verdict: points (1) and (3) hold as stated. Narrow point (2) to "chunk `artifact.metadata` is dropped".

### SRV-API-02 / INT-WIRE-03

There is no spec text on error-message content for system errors. The relevant sentences are §3.3.2 spec:500 ("SHOULD
provide actionable information"), spec:534 ("SHOULD log system errors"), and the authorization and resource rules
(spec:513 "without leaking sensitive information about resources the client cannot access", spec:516, 527, 3098).
spec:3197 ("Logs MUST NOT include sensitive information") is about logs, not responses. Python echoes `str(e)` in both
the unary and SSE paths (`py: jsonrpc_dispatcher.py:359, 604`; INT-WIRE cited :186). This is a Koog policy finding. The
argument for Medium is that Koog's own `failureMessage` KDoc promises clients won't see exception details, and the other
path breaks that promise. Category: security/consistency, not spec.

## Recommended fix directions

1. **CORE-01 (narrowed).** Add defaults to `ListTasksResponse.tasks = emptyList()`, `totalSize = 0`, `pageSize = 0`,
   with `@EncodeDefault` on all four (so Koog keeps emitting `nextPageToken: ""`, MUST, and Python-like output). Add
   `scopes = emptyMap()` with `@EncodeDefault` to the three non-deprecated flows. Cost: a few annotations. Behavior: Koog
   accepts default-ProtoJSON peers for empty results and empty scopes. It rules out "missing field" errors as a signal
   for these fields, which nothing relies on. Leave the AgentCard arrays strict unless the user prefers leniency
   (question 2 below).
2. **CLIENT-01.** Tie the tenant to one selected interface: prefer `protocolVersion` 1.x (Python's order), pin it at
   construction, and don't let it follow `getExtendedAgentCard`. That matches §8.3.2 and Python's
   `TenantTransportDecorator`. It changes `testTenantFollowsReplacedCard`.
3. **SRV-API-01.** Project every requester-stream `Task` with `historyLength`, as Python does. It's cheap and invisible
   to callers that don't set `historyLength`.
4. **INT-FLOWS-01.** Keep the "terminated" flag direction. Both NotCancelable and returning the stored terminal task
   (Python) are defensible race outcomes. Keep Koog's tested NotCancelable.
5. **INT-STORAGE-04.** Stamp `Clock.System.now()` when `status.timestamp == null` on `Task` and status events in the
   processor, before persisting. This departs from Python's server, but it is the only way the MUST holds without an
   agent-side `TaskUpdater`. An alternative that matches Python: ship such a helper (INT-ARCH-03) and document it. Then
   the MUST still depends on agents using the helper.
6. **SRV-STREAM-01.** Error-close the subscribers that weren't reached (stricter than Python, which has no gaps but
   ends evicted streams silently). Or decouple the fan-out from the publisher's coroutine, which is Python's structure.
   The error-close is smaller.
7. **TR-SERVER-HTTP-02.** Allow `A2A-Version`, `A2A-Extensions`, and `Authorization` in the standalone CORS, or make CORS
   configurable with an off option. Python ships none, so "off by default and configurable" is also reference-aligned.
8. **TR-CLIENT-HTTP-03.** Use only the transport-level fix (detect a truncated body). Don't fail streams at the
   `A2AClient` level for "no terminal state seen": Python servers legitimately end streams when the agent returns in
   WORKING.
9. **TR-JSONRPC-04 / INT-STORAGE-03.** Normalize a `""` tenant to `null` in the transport and document it on
   `ServerCallContext.tenant`.
10. **SRV-TASKS-02.** Don't merge artifact-event metadata into the task. Merge chunk `artifact.metadata` on append. Decide
    whether an append to a missing artifact is accepted or rejected (Python rejects).
11. **SRV-API-02 / INT-WIRE-03.** Use a fixed "Internal error" message in the transport for non-A2A exceptions and log the
    cause. Koog policy; stricter than Python.

## Remaining open questions for the user

1. **Blocking SendMessage when the agent returns in WORKING.** Options: (a) keep the current behavior (= Python), document
   it on `AgentExecutor.execute`, and raise the §3.1.1/§3.2.2 conflict upstream; (b) reject it as an agent error;
   (c) keep the request open until a terminal or interrupted state arrives from a later turn. Recommendation: (a).
2. **Strictness for the AgentCard REQUIRED arrays** (`supportedInterfaces`, default modes, `skills`, `tags`).
   Options: strict (§5.7 SHOULD validate and reject) or lenient defaults (robust against non-conformant peers).
   Recommendation: lenient for `ListTasksResponse` and `scopes` (needed), and strict for the card arrays.
3. **Webhook Content-Type.** `application/a2a+json` (spec SHOULD by reference via §3.5.1 → §11.1) or `application/json`
   (Python, and the TCK doesn't check). Recommendation: keep `application/json` for parity with the reference, note it in
   KDoc, and raise the ambiguity upstream. Switch only if the user wants spec-first.
4. **Push retries.** §13.2 SHOULD vs §4.3.3 MAY; Python has none. Recommendation: no built-in retries now. Make the
   sender throw (SRV-PUSH-07) so a retry or circuit-breaker decorator can be added.
5. **SSE heartbeat default.** The spec says nothing; Python uses 15 s. Recommendation: default to 15 s and keep it
   configurable.
6. **JSON-RPC notifications and `"id": null`.** The A2A spec says nothing; Python is lenient. Recommendation: keep the
   current -32600 and document it. Only fix the -32700/-32600 mix-ups from TR-JSONRPC-03.
7. **CancelTask race outcome.** NotCancelable (Koog's tests) or return the stored terminal task (Python). Recommendation:
   keep NotCancelable.
