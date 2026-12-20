# Phase 5: migrating the Koog A2A features and examples to the 1.0 SDK

**Question:** What has to change in `agents-features-a2a-{core,client,server}` and the `simplejoke`/`advancedjoke`
examples (plan rows 5.1–5.5), and which decisions does the user have to make first?

**Sources checked:** Koog repo at HEAD `8318e9243` (`eugenethedev/a2a-1.0`): feature modules, examples, the 1.0 SDK
(`a2a/a2a-core`, `a2a-client`, `a2a-server`), the frozen 0.3 copies (`a2a-v0_3/agents-features-a2a-v0_3-*`),
`origin/develop` (0.3 SDK), `docs/docs/a2a/a2a-koog-integration.md`, the vendored `a2a/a2a.proto` (byte-identical to
v1.0.1, see `a2a/plan.md:29`). Compile errors are from real compiler runs (details in §0). No upstream skill was
needed: the only protocol questions (`Part`, `Role`) are answered by the vendored proto.

**Confidence:** high for the inventory and the compile errors (compiler output); medium for the recommendations
(API taste, the user decides).

---

## 0. How the compile errors were collected

- `:agents:agents-features:agents-features-a2a-core:compileKotlinJvm` at HEAD: 16 errors, all in `MessageConverters.kt`.
- Client and server depend on core, so their errors only show once core compiles. To list them, the tree was exported
  with `git archive` to a scratch directory outside the repo, core was stubbed (`TODO()` for file parts), and the
  client and server compiled there. Then the node files of client and server were removed, and the examples build
  (`examples/simple-examples`, composite build) was compiled. The scratch directory has been deleted, and no tracked
  file was changed.
- The core test (`MessageConvertersTest.kt`) was not compiled. Reading it shows that it uses `FilePart`/`FileWithBytes`/`FileWithUri`
  (lines 4–6, 45–46, 182–190) and must be rewritten as well.

---

## 1. Summary of decisions

| #   | Slice  | Decision | Recommendation |
|-----|--------|----------|----------------|
| D1  | 5.1 core | `Role.ROLE_UNSPECIFIED` in `toKoogMessage` | Throw `A2AInvalidParamsException` (server request then fails with -32602 instead of -32603) |
| D2  | 5.1 core | Which Koog `AttachmentSource` an A2A file part becomes (now always `File`, `format = ""`) | Map by media type: `image/*`→`Image`, `video/*`→`Video`, `audio/*`→`Audio`, else `File`; `format` from the filename extension, else the MIME subtype |
| D3  | 5.1 core | Plain-text attachments (`AttachmentContent.PlainText`) on the wire | Send them as a `TextPart` with `filename`+`mediaType`; read a `TextPart` that has a `filename` back as a plain-text `File` attachment |
| D4  | 5.1 core | Data the converters drop: `DataPart` structure, part-level `metadata`, `mediaType`/`filename` on plain text parts | Keep dropping it (as in 0.3), and document it in KDoc |
| D5  | 5.2 client | Node input shape now that `Request<T>` is gone and `ClientCallContext` is not `@Serializable` | `@Serializable A2AClientRequest<T : Request>(agentId, request, @Transient callContext = Default)` |
| D6  | 5.2 client | Agent card nodes: 1.0 `A2AClient` has no `getAgentCard()`/`cachedAgentCard()`; it is bound to `card` | Replace both with one node that returns `client.card`, and say in KDoc that it makes no network call |
| D7  | 5.2 client | Node names and the node set | Use the 1.0 RPC names (`SubscribeToTask`, `CreateTaskPushNotificationConfig`, `ListTaskPushNotificationConfigs`, `GetExtendedAgentCard`) and add `nodeA2AClientListTasks`: all 11 RPCs covered |
| D8  | 5.2 client | Output of the list nodes (paged in 1.0) | Return the response DTOs (`ListTasksResponse`, `ListTaskPushNotificationConfigsResponse`) |
| D9  | 5.2 client | Streaming nodes return a cold `Flow<Event>` | Keep `Flow<Event>` and document it: the request runs when the flow is collected, and the stream may end at `INPUT_REQUIRED` |
| D10 | 5.3 server | Where the message storage nodes get a `MessageStorage` (D-A2) | `A2AAgentServer.Config.messageStorage: MessageStorage? = null`. The feature binds `ContextMessageStorage(context.contextId, context.callContext, it)`, and the nodes throw a clear `IllegalStateException` when it is not set |
| D11 | 5.3 server | Task nodes `nodeA2ATaskGet`/`GetAll` (already decided in plan #12 to drop) | Confirm the drop with no replacement node; `context.task`/`context.referencedTasks` are available through `withA2AAgentServer` |
| D12 | 5.3 server | New convenience nodes for the 1.0 turn helpers (`sendTask`, `sendStatusUpdate`, `sendArtifact`, `agentMessage`) | Not now: keep the two generic event nodes and revisit with the Phase 7 docs |
| D13 | 5.4 examples | How `JokeWriterAgentExecutor` builds events | Use the SDK helpers, stop using the user message as a status message (the server records it itself), and reply to a direct message with `taskId = null` |
| D14 | all | Test scope (the quality gates require tests; client and server have none today) | Run the server nodes against an in-process `A2AServer` with a mock-LLM Koog agent; test the client nodes with a fake `ClientTransport` |

Section 6 has the order, slicing and effort: about 2.5–3.5 programmer-days in total.

---

## 2. Slice 5.1: `agents-features-a2a-core`

### 2.1 Current state at HEAD

Compile errors (16, all in
`agents/agents-features/agents-features-a2a-core/src/commonMain/kotlin/ai/koog/agents/a2a/core/MessageConverters.kt`):
- `:4-6, 113, 120, 126, 133, 146, 157-158`: unresolved `FilePart`, `FileWithBytes`, `FileWithUri`, `.file`, `.bytes`,
  `.uri`.
- `:51`: `when (role)` is not exhaustive, because `ROLE_UNSPECIFIED` has no branch.
- `:140`: `when (Part)` is missing the `FileBytesPart` and `FileUrlPart` branches.

The `Role` values were already renamed to `ROLE_USER`/`ROLE_AGENT` (diff against the 0.3 copy).

Public API and the 1.0 counterparts:

| Declaration | File:line | Maps to in 1.0 |
|---|---|---|
| `typealias A2AMessage = ai.koog.a2a.model.Message` | `MessageConverters.kt:25` | same class, fields unchanged (`a2a-core/.../model/Message.kt:41-50`) |
| `A2AMessage.toKoogMessage(clock)` | `MessageConverters.kt:34-68` | `Role` now has 3 values (`Message.kt:10-25`) |
| `Message.toA2AMessage(a2aMetadata)` | `MessageConverters.kt:79-102` | unchanged |
| `MessagePart.ContentPart.toA2APart()` | `MessageConverters.kt:107-135` | `FileBytesPart(raw: ByteArray)`, `FileUrlPart(url)`, flat `filename`/`mediaType`/`metadata` on every `Part` (`model/Parts.kt:13-121`) |
| `Part.toKoogPart()` | `MessageConverters.kt:140-165` | same |
| `MESSAGE_A2A_METADATA_KEY = "a2a_metadata"` | `MessageA2AMetadata.kt:12` | unchanged. The 0.3 copy uses `a2a_0_3_metadata` (plan 5A.4), so the two don't clash |
| `MessageA2AMetadata(messageId, contextId, taskId, referenceTaskIds, metadata, extensions)` | `MessageA2AMetadata.kt:18-26` | mirrors the 1.0 `Message` fields one to one, no change |
| `MessageMetaInfo.getA2AMetadata()`, `JsonObject.withA2AMetadata()` | `MessageA2AMetadata.kt:31-48` | unchanged |
| `internal A2AFeatureJson` | `Serialization.kt:5` | unchanged |

### 2.2 Mechanical changes

- Koog → A2A:
  - `AttachmentContent.Binary` → `FileBytesPart(raw = content.asBytes(), filename, mediaType)`;
  - `AttachmentContent.URL` → `FileUrlPart(url, filename, mediaType)`;
  - `AttachmentContent.PlainText` → see D3.
- A2A → Koog:
  - `FileBytesPart` → `AttachmentContent.Binary.Bytes(raw)`, not `Base64(...)`, as plan 5.1 suggests. The bytes are
    already decoded, so this avoids an encode/decode round trip. Koog's LLM clients call `asBase64()`/`asBytes()`, so
    both forms work;
  - `FileUrlPart` → `AttachmentContent.URL(url)`.
- `mediaType ?: "application/octet-stream"` stays (`:154`).
- Rewrite `MessageConvertersTest` for the new part types: it asserts `Binary.Base64` at line 62.
- KDoc: the `[ai.koog.a2a.model.Message]` links still resolve.

### 2.3 Decisions

#### D1: `Role.ROLE_UNSPECIFIED` in `toKoogMessage`

- **Problem.** The 1.0 `Role` has `ROLE_UNSPECIFIED`, the proto default (`a2a/a2a.proto:245-252`;
  `Message.kt:11-14`: "should not be used by senders").
- **What happens today.** The SDK server never checks the role. `rg ROLE_` over `a2a-server`, `a2a-core` and
  `a2a-transport` main finds no check, so an explicit `"role": "ROLE_UNSPECIFIED"` reaches the executor and the
  converter. Today it doesn't compile (`MessageConverters.kt:51`).
- **Options:**
  - (a) `IllegalArgumentException`. Consistent with `toA2AMessage` (`:87`). In a server, that is a non-A2A exception
    before any event, so the client gets -32603 internal error (`AgentExecutor.kt:74-80`).
  - (b) `A2AInvalidParamsException` (`a2a-core/.../exceptions/Exceptions.kt:148`). On the server, an A2A exception
    before any event rejects the request with -32602, which is the correct answer to a malformed message. On the
    client side (converting a remote agent's reply) it is still an `A2AException`, if slightly mislabelled.
  - (c) Treat it as `User` (or as `Agent`). Lenient, but it invents meaning the sender didn't give.
- **Recommendation:** (b).

#### D2: Which `AttachmentSource` an incoming file part becomes

- **What happens today.** Every A2A file part becomes `AttachmentSource.File(format = "", mimeType = …)`
  (`MessageConverters.kt:149-160`); the 0.3 copy does the same.
- **Why it matters.** Koog's LLM clients dispatch on the source type. For example, `AbstractOpenAILLMClient.kt:355-405`
  (`prompt/prompt-executor/prompt-executor-clients/prompt-executor-openai-client-base/...`):
  - `Image` → `image_url`, which needs vision;
  - `Audio` → `input_audio`, which needs `format`;
  - `File` → document file data, which needs `LLMCapability.Document`.

  So an image a remote agent sends is passed to the LLM as a "document", and audio can't work at all.
- **Options:**
  - (a) Keep it as is.
  - (b) Map by `mediaType` prefix: `image/` → `Image`, `video/` → `Video`, `audio/` → `Audio`, otherwise `File`.
    `format` comes from the `filename` extension, else the MIME subtype (`image/png` → `png`). None of these types
    accepts `PlainText`, which can't come from a file part anyway.
  - (c) Like (b), plus an optional mapper parameter on `toKoogMessage`/`toKoogPart`.
- **Recommendation:** (b). (c) only if a user asks.

#### D3: Plain-text attachments

- **What happens today.** Koog `PlainText` is sent as base64 bytes (`FileWithBytes`, `:113-118`). An incoming text
  part always becomes `MessagePart.Text`.
- **What 1.0 adds.** Every part has `filename` and `media_type` (`a2a.proto:237-241`: "This field is available for
  all part types"), so a text file can travel as text.
- **Options:**
  - (a) Keep it: `PlainText` → `FileBytesPart(text.encodeToByteArray(), filename, mediaType)`.
    - Plus: identical to the 0.3 wire output.
    - Minus: 33 % base64 overhead, and the receiver gets bytes for what is text.
  - (b) `PlainText` → `TextPart(text, filename, mediaType)`, and in the other direction a `TextPart` with a non-null
    `filename` → `Attachment(File(PlainText))` (OpenAI sends a plain-text `File` as text, `AbstractOpenAILLMClient.kt:396-398`).
    A `TextPart` without a filename stays `MessagePart.Text`.
    - Plus: a lossless round trip.
    - Minus: receivers that ignore `filename` show the file inline as text.
- **Recommendation:** (b).

#### D4: Data the converters drop

- **What is lost.** `DataPart` becomes `MessagePart.Text(prettyPrinted JSON)` (`:144`). Part-level `metadata`, and
  `filename`/`mediaType` on text and data parts, are lost: Koog's `MessagePart.Text`/`Attachment` only have
  `cacheControl` (`prompt-model/.../Message.kt:278-292`). 1.0 `DataPart.data` can now be any JSON value
  (`Parts.kt:108-112`); encoding it as text still works.
- **Options:**
  - (a) Keep it lossy and document it in KDoc.
  - (b) Carry per-part A2A details in `MessageA2AMetadata` (for example `parts: List<PartInfo?>`) so that
    `toA2AMessage` restores them.
  - (c) `DataPart` → `File(PlainText, mimeType = "application/json")` attachment.
- **Recommendation:** (a). (b) is extra public surface for a rare need.

---

## 3. Slice 5.2: `agents-features-a2a-client`

### 3.1 Current state at HEAD

Compile errors, about 45, all in `A2AAgentClientNodes.kt` (`A2AAgentClient.kt` compiles):
- unresolved `TaskIdParams`, `TaskPushNotificationConfigParams`, `TaskQueryParams`, `transport.Request`/`Response`,
  `.data`;
- no serializer for `ClientCallContext` (`:31`);
- unresolved `cachedAgentCard` (`:61`, `:95`), `getAgentCard` (`:79`), `getAuthenticatedExtendedAgentCard` (`:111`),
  `resubscribeTask` (`:209`), `setTaskPushNotificationConfig` (`:228`), `listTaskPushNotificationConfig` (`:268`).

Public API and the 1.0 counterparts (1.0 client: `a2a/a2a-client/src/commonMain/kotlin/ai/koog/a2a/client/A2AClient.kt`):

| Declaration (`A2AAgentClientNodes.kt` unless noted) | Input → output today | 1.0 `A2AClient` |
|---|---|---|
| `A2AAgentClient(a2aClients: Map<String, A2AClient>)`, `Config`, `Feature` key `"agents-features-a2a-client"` (`A2AAgentClient.kt:40-95`) | – | unchanged. `A2AClient` is now `AutoCloseable` (`:70-73`); the feature never closes it |
| `a2aAgentClient()`, `withA2AAgentClient{}`, `a2aClientOrThrow(id)` (`A2AAgentClient.kt:103-131`) | – | unchanged |
| `@Serializable A2AClientRequest<T>(agentId, callContext, params)` `:28-33` | – | D5 |
| `A2AClientAgentInfo(agentId, agentCard)` `:41-44` | – | unchanged |
| `nodeA2AClientGetAllAgents` `:53-65` | `Unit → List<A2AClientAgentInfo>` | `cachedAgentCard()` → `card` |
| `nodeA2AClientGetAgentCard` `:74-81` | `String → AgentCard` (network fetch) | **none**: the card is fixed at construction (`:30-31`). D6 |
| `nodeA2AClientCachedAgentCard` `:90-97` | `String → AgentCard` | `card`. D6 |
| `nodeA2AClientGetAuthenticatedExtendedAgentCard` `:105-116` | `A2AClientRequest<Nothing?> → Response<AgentCard>` | `getExtendedAgentCard(GetExtendedAgentCardRequest, ctx): AgentCard` (`:87`) |
| `nodeA2AClientSendMessage` `:124-136` | `…<SendMessageRequest> → ResponseEvent` | `sendMessage(SendMessageRequest, ctx): ResponseEvent` (`:101`) |
| `nodeA2AClientSendMessageStreaming` `:144-155` | `… → Flow<Response<Event>>` | `sendMessageStreaming(…): Flow<Event>` (`:117`) |
| `nodeA2AClientGetTask` `:163-175` | `…<TaskQueryParams> → Task` | `getTask(GetTaskRequest, ctx): Task` (`:131`) |
| `nodeA2AClientCancelTask` `:183-195` | `…<TaskIdParams> → Task` | `cancelTask(CancelTaskRequest, ctx): Task` (`:155`) |
| `nodeA2AClientResubscribeTask` `:203-214` | `…<TaskIdParams> → Flow<Response<Event>>` | `subscribeToTask(SubscribeToTaskRequest, ctx): Flow<Event>` (`:168`) |
| `nodeA2AClientSetTaskPushNotificationConfig` `:222-234` | `…<TaskPushNotificationConfig> → TaskPushNotificationConfig` | `createTaskPushNotificationConfig(TaskPushNotificationConfig, ctx)` (`:184`) |
| `nodeA2AClientGetTaskPushNotificationConfig` `:242-254` | `…<TaskPushNotificationConfigParams> → TaskPushNotificationConfig` | `getTaskPushNotificationConfig(GetTaskPushNotificationConfigRequest, ctx)` (`:200`) |
| `nodeA2AClientListTaskPushNotificationConfig` `:262-274` | `…<TaskIdParams> → List<TaskPushNotificationConfig>` | `listTaskPushNotificationConfigs(ListTaskPushNotificationConfigsRequest, ctx): ListTaskPushNotificationConfigsResponse` (paged, `:216`) |
| `nodeA2AClientDeleteTaskPushNotificationConfig` `:282-293` | `…<TaskPushNotificationConfigParams> → Unit` | `deleteTaskPushNotificationConfig(DeleteTaskPushNotificationConfigRequest, ctx)` (`:232`) |
| – (missing) | – | `listTasks(ListTasksRequest, ctx): ListTasksResponse` (`:143`) |

### 3.2 Mechanical changes

- Drop the `Request(data = …)` wrapping and `.data`: the 1.0 client takes and returns the DTOs directly.
- Swap the parameter types per the table above.
- Fix the wrong KDoc link (`A2AClientRequest.callContext` "The [io.ktor.server.application.CallContext]", `:25`).
- Update `Module.md` to the 1.0 node list.
- KDoc that `A2AAgentClient` doesn't own or close the registered clients.
- Capability checks now run inside `A2AClient`: an `A2AUnsupportedOperationException` or
  `A2APushNotificationNotSupportedException` is thrown before any call (`A2AClient.kt:271-299`). Mention it in the
  node KDoc.
- `nodeA2AClientSendMessage`: 1.0 SendMessage blocks by default. Clients that want the 0.3 behaviour set
  `SendMessageConfiguration.returnImmediately = true` (`model/Requests.kt:43-48`). The node passes the request
  through, so this only needs KDoc.

### 3.3 Decisions

#### D5: Node input shape

- **Problem.** `A2AClientRequest<T>` is `@Serializable` and holds `callContext: ClientCallContext`. The 0.3
  `ClientCallContext` was a `@Serializable data class(additionalHeaders)` (`origin/develop`
  `a2a-core/.../transport/ClientTransport.kt:135-138`); the 1.0 one is a plain class with `headers` and
  `state: Map<StateKey<*>, Any>` (`a2a-core/.../transport/ClientTransport.kt:197-243`) and can't be serialized.
- **Why serializability matters (softly).** Koog serializes node inputs and outputs for the Debugger
  (`agents-core/.../feature/debugger/Debugger.kt:568-576`) and for Persistence checkpoints
  (`agents-features-snapshot/.../Persistence.kt:361-370`). Both skip values that don't serialize, with a warning, so
  a non-serializable input never crashes. Side note: in 0.3 the auth headers were serialized into checkpoints and
  debugger events.
- **Options:**
  - (a) `@Serializable data class A2AClientRequest<T : Request>(val agentId: String, val request: T, @Transient val callContext: ClientCallContext = ClientCallContext.Default)`.
    - Serializable without the context, so no secrets end up in checkpoints or debugger events.
    - Per-call context is kept.
    - After a checkpoint restore the context is `Default`, so the call fails visibly (for example 401) instead of
      leaking.
    - All 10 request DTOs, including `TaskPushNotificationConfig`, implement the sealed `ai.koog.a2a.model.Request`
      (`Requests.kt:10`, `TaskPushNotificationConfig.kt:28`), so the bound `T : Request` works. Rename `params` →
      `request`.
  - (b) Remove `callContext` from the input; the context comes from an `A2AClient` subclass overriding
    `prepareContext` (`A2AClient.kt:264`) or from a per-agent provider in `A2AAgentClient.Config`.
    - The input is fully serializable.
    - Minus: a per-call context (for example the end user the agent acts for) has to go through agent storage or a
      custom client.
  - (c) Keep the field and drop `@Serializable`. Simplest, but the debugger and checkpoints silently lose the node
    data.
- **Recommendation:** (a).

#### D6: Agent card nodes

- **Problem.** The 1.0 `A2AClient` is immutable and bound to `card` (commit `a55140862`). There is no
  `getAgentCard()` (network) and no `cachedAgentCard()`. Fetching is `AgentCardResolver`'s job
  (`AgentCardResolver.kt:23-59`) before the client is built. The current docs use `nodeA2AClientGetAgentCard` to
  check `capabilities.streaming` (`docs/docs/a2a/a2a-koog-integration.md:274`); `client.card` serves that.
- **Options:**
  - (a) One node returning `client.card`, named `nodeA2AClientAgentCard` (no "Get", because there is no call).
    Delete both old nodes.
  - (b) Keep the name `nodeA2AClientGetAgentCard` (fewer doc changes), returning `client.card`; delete
    `nodeA2AClientCachedAgentCard`.
  - (c) Keep a refreshing node: the config also holds `AgentCardResolver`s and the feature rebuilds clients. This
    conflicts with the immutable-client design and adds scope.
- **Recommendation:** (a). The user may prefer (b) for familiarity.

#### D7: Node names and the node set

- **Problem.** Four nodes are named after 0.3 RPCs, and `ListTasks` has no node.
- **Options:**
  - (a) Rename to the 1.0 RPC and SDK method names:
    - `nodeA2AClientGetExtendedAgentCard`;
    - `nodeA2AClientSubscribeToTask`;
    - `nodeA2AClientCreateTaskPushNotificationConfig`;
    - `nodeA2AClientListTaskPushNotificationConfigs`;
    - add `nodeA2AClientListTasks`.

    Then the node set matches the 11 RPCs one to one.
  - (b) Keep the 0.3 names and only add `ListTasks`.
- **Recommendation:** (a). Breaking is allowed, and the names should match the `A2AClient` methods and the spec.

#### D8: Output of the list nodes

- **Problem.** 1.0 `ListTasks` and `ListTaskPushNotificationConfigs` are paged (`model/Responses.kt:25-46`). The 0.3
  push-config list node returned a bare `List`.
- **Options:**
  - (a) Return the response DTO.
    - Pagination stays possible (`nextPageToken`).
    - Mirrors the SDK.
  - (b) Return `List<…>` (the first page only); simpler edges, but pages are lost silently.
  - (c) Collect all pages inside the node; hides cost and has no upper bound.
- **Recommendation:** (a).

#### D9: Streaming nodes

- **Problem.** `nodeA2AClientSendMessageStreaming` and `…SubscribeToTask` return a cold `Flow<Event>`:
  - the request is sent when a later node collects the flow, not in this node;
  - the output can't be serialized, so no checkpoint is taken there;
  - in 1.0 the stream can end without a terminal state (`A2AClient.kt:111-112`, for example at `INPUT_REQUIRED`).
- **Options:**
  - (a) Keep `Flow<Event>` and document all three points.
  - (b) Collect into `List<Event>` inside the node: eager and serializable, but no incremental processing.
  - (c) Offer both: the `Flow` node plus a `…Collected` variant.
- **Recommendation:** (a), the same as 0.3.

---

## 4. Slice 5.3: `agents-features-a2a-server`

### 4.1 Current state at HEAD

Compile errors (8, all in `A2AAgentServerNodes.kt`; `A2AAgentServer.kt` compiles, since it was already moved to
`turn.RequestContext`/`TurnEventProcessor`):
- `:29, 68, 87, 104`: unresolved `messageStorage`;
- `:135, 170`: unresolved `taskStorage`;
- follow-on inference errors at `:67` and `:134`.

Public API and the 1.0 counterparts:

| Declaration | File:line | 1.0 |
|---|---|---|
| `A2AAgentServer(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor)`, `Config` with `lateinit` `context`/`eventProcessor`, key `"agents-features-a2a-server"` | `A2AAgentServer.kt:43-106` | types unchanged. `RequestContext` now has `callContext, params, contextId, taskId, task, referencedTasks` and no storages (`a2a-server/.../turn/RequestContext.kt:25-32`) |
| `a2aAgentServer()`, `withA2AAgentServer{}` | `A2AAgentServer.kt:114-131` | unchanged |
| `nodeA2ARespondMessage(name, saveToStorage)` | `A2AAgentServerNodes.kt:21-34` | `eventProcessor.sendMessage` unchanged; storage → D10 |
| `nodeA2ARespondTaskEvent` | `:44-53` | `sendTaskEvent(TaskEvent)` unchanged (`TurnEventProcessor.kt:145`) |
| `nodeA2AMessageStorageSave` / `Load` / `Replace` | `:63-106` | `ContextMessageStorage.save/getAll/replaceAll` (`messages/MessageStorage.kt:55-98`), which the feature must now bind itself (D10) |
| `A2ATaskGetParams`, `nodeA2ATaskGet`, `A2ATaskGetAllParams`, `nodeA2ATaskGetAll` | `:115-176` | **removed in the SDK** (`ContextTaskStorage`/`RequestContext.taskStorage` dropped, `plan.md:392-398`). D11 |

### 4.2 Mechanical changes

- Delete the task nodes and their param classes (D11).
- Rebind the message nodes according to D10.
- KDoc of the feature and nodes:
  - returning from `AgentExecutor.execute` is the only end-of-turn signal for non-terminal states;
  - send a terminal or interrupted status before the graph finishes (`AgentExecutor.kt:32-46`);
  - a `Message` closes the processor, and a `Task` for an existing task is ignored (`TurnEventProcessor.kt:27-35`);
  - the server records the user message in the task history itself (`AgentExecutor.kt:60-70`);
  - `context.task` carries the full history as of the turn start.
- Fix the `@see ai.koog.a2a.server.messages.MessageStorage.getByContext` and `replaceByContext` links, which now take
  a `callContext`.
- Update `Module.md` (it mentions "storage operations").

### 4.3 Decisions

#### D10: Where the message storage comes from (D-A2)

- **Background.** `RequestContext.messageStorage` was removed (commit `65ba1f8ee`). `MessageStorage` (+
  `ContextMessageStorage`, `InMemoryMessageStorage`) stays in `a2a-server` as an optional helper that the agent binds
  itself (`AgentExecutor.kt:27-29`). Plan 5.3 already says that the nodes "get a `MessageStorage` from the feature
  config and bind `ContextMessageStorage` themselves".
- **Options:**
  - (a) `Config.messageStorage: MessageStorage? = null`. The feature binds
    `ContextMessageStorage(context.contextId, context.callContext, storage)` and exposes it as
    `A2AAgentServer.messageStorage: ContextMessageStorage?`. The storage nodes and `saveToStorage = true` throw
    `IllegalStateException("…set messageStorage in A2AAgentServer config")` when it is not set. Storage stays
    optional; scoping to the caller and tenant is correct by construction.
  - (b) `Config.messageStorage: ContextMessageStorage?`, which the executor binds itself. Gives the user full
    control, for example to bind another context; more boilerplate in every executor.
  - (c) Drop the storage nodes: the agent uses Koog's own memory or chat-history features. Smallest API, but users
    lose the pre-made A2A conversation storage.
- **Recommendation:** (a). It is what the plan already describes.

#### D11: Task nodes

- **Already decided** (plan #12, `plan.md:397`): `nodeA2ATaskGet`/`nodeA2ATaskGetAll` are dropped.
- **Replacements:**
  - `context.task` (the full stored task at turn start);
  - `context.referencedTasks` (loaded when `A2AServer(loadReferencedTasks = true)`).

  Both can be reached in any node through `withA2AAgentServer { context.task }`.
- **Options:**
  - (a) No replacement node.
  - (b) Add `nodeA2ACurrentTask: Unit → Task?`.
- **Recommendation:** (a). A node with no input that only reads a property adds little.

#### D12: Convenience nodes for the 1.0 turn helpers

- **What 1.0 offers.** `TurnEventProcessor.sendTask/sendStatusUpdate/sendArtifact/agentMessage`
  (`turn/TurnEvents.kt:43, 74, 108, 144`) fill in the ids and timestamps.
- **The footgun.** The current docs send a full `Task` for every update
  (`docs/docs/a2a/a2a-koog-integration.md:162-188`). In 1.0 that is ignored for an existing task.
- **Options:**
  - (a) No new nodes. Users call the helpers inside their own nodes through `withA2AAgentServer { eventProcessor.sendStatusUpdate(...) }`.
  - (b) Add typed nodes now, for example `nodeA2ARespondStatusUpdate(state)`, `nodeA2ARespondArtifact()`, and a
    Koog `Message.Assistant` → turn-bound A2A message node.
  - (c) Decide during the Phase 7 docs rewrite, when the integration doc is rewritten.
- **Recommendation:** (a) now, then (c). This keeps 5.3 a migration rather than a feature.

### 4.4 Turn semantics and the feature

There is nothing to change in code, but it is worth stating:
- Blocking is the default, there is no `final` flag, and the turn ends when `execute` returns.
- So a Koog graph agent ends its turn by reaching `nodeFinish` (`agent.run` returns).
- The feature can't enforce "send an interrupted or terminal status before finishing": `TurnEventProcessor` exposes
  no state. Covering it in KDoc is enough.
- `AgentExecutor.cancel` gets `RequestContext<CancelTaskRequest>`. The feature remains SendMessage-only, which is
  fine.

---

## 5. Slice 5.4: examples (`examples/simple-examples/.../example/a2a/{simplejoke,advancedjoke}`)

### 5.1 Current state at HEAD

The examples build is a composite build (`examples/simple-examples/settings.gradle.kts` → `includeBuild("../../.")`),
so the root `./gradlew build` does not compile it. Compile errors (with the features stubbed):

| File | Errors |
|---|---|
| `simplejoke/Client.kt` | `:11, 68` `transport.Request`; `:71` `.data` |
| `simplejoke/Server.kt`, `advancedjoke/Server.kt` | 0.3 card fields at `:29-61`: `protocolVersion`, `url`, `preferredTransport` on `AgentCard`; `AgentInterface.protocolVersion` missing; `stateTransitionHistory`; `supportsAuthenticatedExtendedCard` |
| `simplejoke/SimpleJokeAgentExecutor.kt` | `:44, 47, 68` `context.messageStorage` |
| `advancedjoke/Client.kt` | `:16, 74` `Request`; `:75` `.data`; `:76` `event.kind` (masked by the earlier error); `:114, 121` `event.final` |
| `advancedjoke/JokeWriterAgentExecutor.kt` | `:110, 167, 191` `messageStorage`; `:127-129` `taskStorage.get`; `:156` `Task.contextId` is now `String?`; `:162, 264, 297` `final =` |

### 5.2 Mechanical changes

- **Cards:**
  - drop `protocolVersion`, `url` and `preferredTransport` from `AgentCard`;
  - `AgentInterface(url, TransportProtocol.JSONRPC, protocolVersion = "1.0")` (`model/AgentCard.kt:124-129`);
  - `AgentCapabilities(streaming, pushNotifications)`; `supportsAuthenticatedExtendedCard` →
    `capabilities.extendedAgentCard` (`:152-157`);
  - `defaultInputModes`/`defaultOutputModes`: `"text"` → `"text/plain"` (media types in 1.0).
- **Clients:**
  - `client.sendMessage(SendMessageRequest(message))` returns a `ResponseEvent`;
  - `sendMessageStreaming(...)` returns `Flow<Event>`;
  - print `event::class.simpleName` instead of `event.kind`;
  - decide "task finished" by terminal state (`COMPLETED/FAILED/CANCELED/REJECTED`) instead of `final`, and keep
    `currentTaskId` at `INPUT_REQUIRED`;
  - call `client.close()` (the client owns the transport) instead of `transport.close()`.
- **`SimpleJokeAgentExecutor`:** `private val messageStorage = InMemoryMessageStorage()` and, per call,
  `ContextMessageStorage(context.contextId, context.callContext, messageStorage)` (plan 5.4).
- **`JokeWriterAgentExecutor`:**
  - read `context.task` instead of `taskStorage.get(id, historyLength = null)`. `context.task` already has the full
    history plus the pending status message (`RequestContext.kt:16-18`), so
    `history + status.message + userInput` (`:134`) stays correct;
  - remove `final`;
  - set the message storage through the feature config (D10). The executor owns one storage instance across turns,
    so it must be a field of `JokeWriterAgentExecutor`, not created per turn.

### 5.3 Plan bullets checked

- **"Must return after `INPUT_REQUIRED`, which relied on `final = true`".** Already true: `askMoreInfo` →
  `nodeFinish` (`JokeWriterAgentExecutor.kt:357`), so `agent.run` returns and `execute` returns. Only the `final =`
  arguments need deleting.
- **"Blocking is now the default, so results change".** Neither example is affected:
  - `simplejoke` replies with a `Message`, which blocking doesn't change;
  - `advancedjoke` uses streaming.

  No code change is needed. The other 1.0 change visible here: the stream now ends after `INPUT_REQUIRED`
  (`A2AClient.kt:111-112`); the client loop already copes.

### 5.4 Decision D13: event idioms in `JokeWriterAgentExecutor`

- **What happens today:**
  - `setupTaskContext` sends `WORKING` with `status.message = userInput` (`:154-163`);
  - `createTask` sends `SUBMITTED` with `status.message = userInput` (`:202-213`);
  - the fallback direct reply carries `taskId = context.taskId` (`:186-188`).
- **What 1.0 does:**
  - the server already adds the user message to the history (plan #8, `AgentExecutor.kt:60-70`). The duplicate is
    removed by `messageId`, but a user-role message as the agent's status message is odd;
  - the KDoc of `agentMessage` says a direct reply should have `taskId = null` (`TurnEvents.kt:135-137`).
- **Options:**
  - (a) Use `eventProcessor.sendTask(SUBMITTED)`, `sendStatusUpdate(WORKING)`, `sendArtifact(...)`,
    `sendStatusUpdate(INPUT_REQUIRED, agentMessage(...))`, `sendStatusUpdate(COMPLETED)` and
    `agentMessage(parts, taskId = null)` for the fallback. This is the canonical 1.0 example and shorter.
  - (b) Minimal fix: only remove `final` and the storage calls.
- **Recommendation:** (a). The examples are what users copy.

### 5.5 Running the examples

The LLM part needs valid keys:
- per `state.md`, the advanced joker works end to end on Gemini 2.5 Flash, its own model;
- `SimpleJokeAgentExecutor` uses `AnthropicModels.Sonnet_4`, and the Anthropic test key was still 401.

A full joker run therefore needs either a working Anthropic key, or a temporary local switch of the model (not
committed).

---

## 6. Cross-cutting

### 6.1 Naming conventions and storage keys

- The feature names already follow the rules:
  - `A2A` is the protocol exception to the acronym rule;
  - no `JSONRPC`/`Http` names occur in the features;
  - `MessageA2AMetadata`, `MESSAGE_A2A_METADATA_KEY` are fine.
- Plan #12 rule: Koog's own parameter types have no protocol-like suffix (`*Request`, `*Params`) (`plan.md:384-386`).
  - `A2ATaskGetParams`/`A2ATaskGetAllParams` disappear with D11.
  - `A2AClientRequest` is a wrapper, not a protocol DTO. Keep it, or rename it to `A2AClientCall<T>` if the user
    wants to avoid the clash with the SDK's sealed `Request`. Not needed.
- Storage keys stay `agents-features-a2a-client` / `agents-features-a2a-server`. The 0.3 copies use
  `agents-features-a2a-v0_3-*` (plan 5A.4), so both can be installed in one agent.

### 6.2 What the 1.0 SDK no longer supports, and what is new

| Gone (feature or example code must drop it) | New (the features can use it) |
|---|---|
| `A2AClient.getAgentCard()` / `cachedAgentCard()` | `A2AClient.listTasks`, paged push-config list |
| `transport.Request<T>` / `Response<T>` wrappers, `*Params` | `A2AClient.prepareContext`, `ClientCallContext.state` |
| `@Serializable ClientCallContext` | `RequestContext.task` (full history), `RequestContext.referencedTasks` |
| `RequestContext.messageStorage` / `taskStorage`, `ContextTaskStorage` | `TurnEventProcessor` helpers `sendTask/sendStatusUpdate/sendArtifact/agentMessage` |
| `final` on status updates, `kind` on events | `filename`/`mediaType`/`metadata` on every `Part`; `DataPart.data` any JSON |
| `FilePart(FileWithBytes/FileWithUri)` | `FileBytesPart(raw: ByteArray)`, `FileUrlPart(url)` |
| 0.3 card fields (`url`, `preferredTransport`, `protocolVersion`, `supportsAuthenticatedExtendedCard`, `stateTransitionHistory`) | `SendMessageConfiguration.returnImmediately`; `ServerCallContext.tenant` |

### 6.3 D14: tests (quality gates)

- **Today.** Only core has a test (`MessageConvertersTest`); client and server have no tests at all. `TESTING.md`
  "Quality Gates" requires tests for every modified code path.
- **Constraint.** `TurnEventProcessor` has an `internal` constructor (`TurnEventProcessor.kt:49`), so feature tests
  can't build one directly.
- **Options:**
  - (a) Server: drive a real in-process `A2AServer` (its `onSendMessage`/`onSendMessageStreaming` are public
    `RequestHandler` methods, `A2AServer.kt:540, 616`), with an `AgentExecutor` that runs a Koog agent built with
    `getMockExecutor` and the feature installed; assert on the returned events and the storage. Client: a fake
    `ClientTransport` (a public interface, `ClientTransport.kt:35`) that records requests and returns canned
    responses, checking that each node passes `request` + `callContext` through and that
    `card`/`GetAllAgents` read the bound card.
  - (b) Client tests against an in-process server too, through a small `ClientTransport` → `RequestHandler` adapter.
    More realistic, but needs `a2a-server` as a test dependency of the client feature.
  - (c) Converter tests only (core). Not enough for the gates.
- **Recommendation:** (a). The converter tests also cover D1–D3: role error, attachment kind and format, and text
  file round trip.

### 6.4 5.5 Dokka

- Mechanical: add three lines to the root `build.gradle.kts` `dokka(project(...))` list, in alphabetical order:
  `:agents:agents-features:agents-features-a2a-{client,core,server}`.
- Today the list holds the `:a2a:*` and `:a2a-v0_3:*` library modules (`build.gradle.kts:245-256`) and other features
  (`:259-265`), but not the A2A features, neither 1.0 nor 0.3.
- Then run `:dokkaGenerate` and fix unresolved links.

---

## 7. Effort, order and slicing (one programmer at a time)

| Order | Slice | Content | Effort |
|---|---|---|---|
| 1 | 5.1 core | converters (D1–D4), rewrite `MessageConvertersTest` and add cases for D1–D3 | 0.5 d |
| 2 | 5.3 server | D10, D11 (drop), KDoc, new tests (D14a, in-process `A2AServer` + mock LLM) | 0.5–1 d |
| 3 | 5.2 client | D5–D9, `ListTasks` node, KDoc, fake-transport tests | 0.5–1 d |
| 4 | 5.5 Dokka | 3 lines + `:dokkaGenerate` link fixes (could be folded into slice 3) | 0.25 d |
| 5 | 5.4 examples | mechanical + D13; compile the composite build; run both jokers (keys) | 0.5 d + run |

- **Why this order:**
  - core blocks both features;
  - server before client because the examples need only core and server;
  - the root `./gradlew build` turns green after slices 1–3;
  - examples go last because they need a manual LLM run.
- **Alternative:** 5.2 and 5.3 are independent and can swap.
- **Each slice compiles and tests on its own:** `:agents:agents-features:agents-features-a2a-<m>:jvmTest` (+ `jsTest`
  if the module has JS).

---

## Open questions (route elsewhere)

- **SDK, not features.** Should `A2AServer` reject `Role.ROLE_UNSPECIFIED` (or `ROLE_AGENT`) in an incoming
  SendMessage with -32602 itself? Today no layer checks the role. It needs a spec, Python SDK and TCK check
  (`check-specification` / `check-python-sdk` / `check-a2a-tck`). If the SDK starts rejecting it, D1 becomes
  client-side only.
- **Dokka for the 0.3 features.** Should 5.5 also add `:a2a-v0_3:agents-features-a2a-v0_3-*`? 5A.6 added only the
  0.3 library modules.
- **Docs.** `docs/docs/a2a/a2a-koog-integration.md` must be rewritten against whatever D5–D12 decide (Phase 7.1).
  The `Task`-per-update pattern at `:162-188` is wrong in 1.0.
