# Phase 7: A2A docs structure (1.0 + deprecated 0.3)

**Sources checked:** Koog `eugenethedev/a2a-1.0` @ `138088727` (2026-12-20): `a2a/plan.md` (Phase 5A, 7), `docs/` (mkdocs.yml,
build.gradle.kts, knit.properties, knit.code.include, hooks/process_api_links.py, README.md, stylesheets/extra.css,
snippets/), `docs/docs/a2a/*.md`, the same pages at `origin/develop` merge-base `16d83270f`, KDocs of `a2a/*` and
`agents-features-a2a-*`, `.agents/research/review-2026-11-07/KDOC-scope.md`, `.agents/state.md` (K1-K4),
`V0_3-PRESERVATION.md`, kotlinx-knit 0.5.1 sources, `https://api.koog.ai/navigation.html` (fetched 2026-12-20).
No spec/Python/TCK check needed: this is a docs-structure question.
**Confidence:** high for the inventory, Knit facts and owner mapping; the IA and slicing are proposals.

## Answer

- The 4 A2A pages (1272 lines) are a mix: `a2a-client.md` and `a2a-koog-integration.md` are entirely 0.3, `a2a-server.md`
  is about half 1.0 (executor, errors, stream delivery, shutdown) and half 0.3 or stale (card, standalone transport,
  storage, quickstart), and `index.md` says "v0.3.0".
- Proposed: one **version-neutral overview** (`a2a/index.md`) plus a 1.0 tree of about 14 short pages (getting started,
  8 server pages in `a2a/server/`, 2 client pages in `a2a/client/`, errors, Koog integration, migration). The 0.3 docs
  become a **frozen copy from `origin/develop`** under `a2a/v0_3/`, marked deprecated. Old URLs redirect to the 1.0
  pages.
- **Knit is feasible and recommended for the 1.0 pages.** The docs module already depends on the 6 `a2a/*` library
  modules. Snippets also need the 3 feature modules and a few Ktor artifacts (`ktor-server-auth` isn't in the catalog
  yet). There is one trap: the Koog `knit.pattern` forbids digits in snippet names, so `example-a2a-…` fails. Don't Knit
  the 0.3 pages.
- Recommended slicing: 9 slices. S1 = IA skeleton + 0.3 relocation + nav/redirects. S2 = Knit setup + getting started.
  The server, client, Koog integration and migration pages follow, then a final consistency pass.

---

## 1. Inventory of the current A2A docs

| Page | Lines | Sections | Status |
|---|---|---|---|
| `a2a/index.md` | 48 | What is the A2A protocol; Getting Started (links to deps sections); Key A2A components; examples link | Version-neutral apart from `:34` "protocol v0.3.0". Thin: no concepts. |
| `a2a/a2a-client.md` | 225 | Dependencies; Overview; Core components (A2AClient, ClientTransport/HTTP JSON-RPC, AgentCardResolver/URL resolver); Quickstart 1-5 (create, connect, send, stream, tasks) | **All 0.3**: `A2AClient(transport, resolver)` + `connect()`/`cachedAgentCard()`, `HttpJSONRPCClientTransport(url=…)`, `Request(data=MessageSendParams)`, `response.data`, `Role.User`, `TaskEvent.final`, `TaskQueryParams`, `TaskIdParams`, `TaskState.Working`. Dependencies block is still valid (artifact ids unchanged in 1.0). |
| `a2a/a2a-server.md` | 636 (develop: 376) | Dependencies; Overview; A2AServer; AgentExecutor (+ RequestContext, TurnEventProcessor, error handling, `failureMessage`); AgentCard; Transport Layer (HTTP JSON-RPC, routes, customizing the call context, heartbeat); Storage; Stream delivery; Shutting down; Quickstart (card, executor, server, transport); Agent implementation patterns | **Mixed.** 1.0 and correct: AgentExecutor, error handling, `failureMessage`, routes, `customizeCallContext` via route, heartbeat on routes, Stream delivery, most of Shutting down, the patterns (raw events, no helpers). **0.3 or stale:** AgentCard (`protocolVersion`, `url`, `preferredTransport`, `additionalInterfaces`, `stateTransitionHistory`, `In.Header`, `security`, `supportsAuthenticatedExtendedCard`); `HttpJSONRPCServerTransport(server).start(...)` (the standalone server was deleted in 1.0, so `transport.start(customizeCallContext=…, heartbeatPeriod=…)` and `transport.stop()` no longer exist); Storage lists `MessageStorage` as server storage (removed by D-A2); Shutting down names `checkAccepting` (now `checkRequest`); Quickstart (0.3 card + standalone transport). **Missing:** card caching route, push notifications, ListTasks/SubscribeToTask/GetTask, extended card, extensions, `A2A-Version`/`supportedVersions`, tenant, storage scoping, security (`checkRequest`, auth errors), `loadReferencedTasks`, event helpers (`sendTask`/`sendStatusUpdate`/`sendArtifact`/`agentMessage`), message-storage helper, `PushDeliveryConfig`, `historyLength`. |
| `a2a/a2a-koog-integration.md` | 363 | Dependencies (server/client); Overview; Exposing Koog agents (agent with A2A feature, feature mechanism, start server); Connecting Koog agents (client, A2AAgentClient feature with `nodeA2AClient*` nodes) | **All 0.3** (only `SessionEventProcessor`→`TurnEventProcessor` renamed on this branch): `RequestContext<MessageSendParams>`, `TaskState.Submitted`, `Role.Agent`, `nodeA2AClientGetAgentCard`/`SendMessage(Streaming)` (dropped in 5.2), `A2AClientRequest`, 0.3 card, standalone transport. |

The pages share these facts:
- All 4 have `status: beta` + `--8<-- "versioning-snippets.md:beta"`.
- **None** has Knit markers (0 `INCLUDE`/`KNIT`); snippets have no imports.
- No `api:` links.
- Other mentions:
  - `docs/docs/index.md:172` (card, links `a2a/index.md`);
  - `docs/docs/examples.md:33` (A2A examples row);
  - `docs/docs/module-versioning.md:127-138` (the 1.0 rows; **the `a2a-v0_3-*` modules are missing**);
  - mkdocs nav `:64-68`, redirects `:159-162`, llms descriptions `:220-224`.
- The 0.3 originals are at `origin/develop` (merge-base `16d83270f`). Only `a2a-server.md` (+293/-33) and
  `a2a-koog-integration.md` (3 renames) changed on this branch. **Copy the 0.3 docs from develop, not from HEAD.**

## 2. Proposed information architecture

### 2.1 Page tree and nav (`mkdocs.yml`, replaces `:64-68`)

```yaml
      - A2A Protocol:
          - a2a/index.md                                  # Overview (version-neutral)
          - Getting started: a2a/getting-started.md
          - A2A server:
              - a2a/server/index.md                       # Server overview and setup
              - HTTP transport: a2a/server/transport.md
              - Agent executor: a2a/server/agent-executor.md
              - Responses and streaming: a2a/server/streaming.md
              - Storage and tenants: a2a/server/storage.md
              - Push notifications: a2a/server/push-notifications.md
              - Security: a2a/server/security.md
              - Shutdown: a2a/server/shutdown.md
          - A2A client:
              - a2a/client/index.md                       # Client setup and connection
              - Calls and streaming: a2a/client/calls.md
          - Errors: a2a/errors.md
          - Koog integration: a2a/a2a-koog-integration.md # same file name, so the URL stays
          - Migrating from 0.3: a2a/migration-from-v0_3.md
          - A2A 0.3 (deprecated):
              - a2a/v0_3/index.md
              - A2A 0.3 server: a2a/v0_3/a2a-server.md
              - A2A 0.3 client: a2a/v0_3/a2a-client.md
              - A2A 0.3 and Koog integration: a2a/v0_3/a2a-koog-integration.md
```

- Section index pages must be `index.md`: `navigation.indexes` attaches only `index.md`/`README.md`. Every existing
  section in `mkdocs.yml` follows this, which is why the server and client sections are directories.
- Sizes are targets for the 1.0 pages (lines of Markdown incl. code). Existing pages run 250-620 lines; MCP 380, ACP 465.

### 2.2 Pages: purpose and outline

**`a2a/index.md` Overview (version-neutral, shared by 1.0 and 0.3), ~120**
Purpose: what A2A is and how Koog supports it, for readers of either version. Protocol-level content only, no Koog API
names that differ between versions.
- What is A2A (spec link to `v1.0.1`).
- Concepts:
  - agent card and discovery;
  - message and parts;
  - task, its lifecycle, terminal and interrupted states;
  - artifacts;
  - context;
  - the 3 ways to get results (blocking or non-blocking SendMessage, streaming, push notifications);
  - extensions;
  - tenants.
  Maybe a short mermaid sequence.
- How Koog implements it: SDK (client, server, transports) vs Koog agent integration (features). A module table with the
  1.0 artifact ids and what each is for. A2A is not in `koog-agents`.
- Protocol versions, as a table:
  - 1.0: current, `ai.koog.a2a`, `a2a-*` artifacts, link to Getting started;
  - 0.3: deprecated, `ai.koog.a2a.v0_3`, `a2a-v0_3-*` artifacts, links to `v0_3/index.md` and the migration page.
  Interop note: a 1.0 server rejects requests without `A2A-Version` (= 0.3) with -32009.
- Where to go next.
- Keep `status: beta` + the beta snippet.

**`a2a/getting-started.md` Getting started (1.0), ~150**
- Dependencies (server + client + Ktor engine).
- Echo server: `AgentExecutor` using the `sendTask`/`sendStatusUpdate`/`agentMessage` helpers, a 1.0 `AgentCard` with
  `supportedInterfaces`, `A2AServer`, `JsonRpcServerTransport`, `embeddedServer` + `install(SSE)` +
  `a2aJsonRpcTransportRoute` + `a2aAgentCardRoute(A2APaths.AGENT_CARD_WELL_KNOWN_PATH, …)`.
- Client: `UrlAgentCardResolver` → `card.selectInterface()` → `HttpJsonRpcClientTransport` → `A2AClient(card, transport)`
  → `sendMessage` → handle `Message` / `Task`.
- Run the joke examples (link). Next steps.

**`a2a/server/index.md` A2A server (1.0), ~170**
- Dependencies.
- How the server works: transport → `A2AServer` → turn → `AgentExecutor` + `TurnEventProcessor` → storages; push sender.
  One paragraph or a mermaid diagram, from the A2AServer class KDoc.
- Complete setup (KDoc example).
- `A2AServer` parameters table, each row linking to its page: `taskStorage`, `pushConfigStorage`/`pushSender`/
  `pushDelivery`, `streamDelivery`, `idGenerator`, `coroutineScope`, `loadReferencedTasks`, `agentCardExtended`.
- Agent card (1.0 fields: `supportedInterfaces` with `protocolVersion` and `tenant`, `capabilities`, `securitySchemes` +
  `securityRequirements`, skills, `extendedAgentCard`).
- Extended agent card.
- Extending `A2AServer` (open hooks: `checkRequest`, `failureMessage`, `validatePushNotificationConfig`, `shutdown`/
  `cancel` "Overriding").

**`a2a/server/transport.md` HTTP transport (1.0), ~150**
- `JsonRpcServerTransport` (`supportedVersions`, `A2A-Version` check, request envelope).
- Routes: `a2aJsonRpcTransportRoute` (needs `SSE`, installs no `ContentNegotiation`) and mounting several agents
  (KDoc example).
- Agent card route: caching (`ETag`/`Cache-Control`/`Last-Modified`, 304, `cacheMaxAge`, `lastModified`).
- Call context: `ServerCallContext` (headers, typed state, `StateKey`) and `customizeCallContext` (KDoc examples).
- Extensions header (`A2A-Extensions` in context, required-extension check -32008).
- SSE heartbeat (`heartbeatPeriod`). Most of the text is already on the current page.

**`a2a/server/agent-executor.md` Agent executor (1.0), ~230**
- `execute`: one call = one turn.
- `RequestContext`: `contextId`, `taskId`, `params`, `task`, `referencedTasks` + `loadReferencedTasks`, `callContext`.
- Replying: a `Message` vs a task, the helpers vs raw `sendTaskEvent`.
- Event rules (from `TurnEventProcessor` "Rules", "Where to send from").
- Task state on return: end in a terminal or interrupted state.
- Turns and follow-ups (serialization and the deadlock warning).
- History: the server stores the user message.
- Failures (`A2AException` before the first event vs FAILED, `failureMessage`).
- Cancellation (`cancel`, `agentJob`, forced CANCELED, `onCancelTask` semantics).
- Conversation memory: `MessageStorage`/`ContextMessageStorage`/`InMemoryMessageStorage`, bound by the executor (plan
  7.1).
- Mostly reuses the current 1.0 text.

**`a2a/server/streaming.md` Responses and streaming (1.0), ~150**
- SendMessage response: Message; `returnImmediately`; blocking (the default) until terminal/interrupted/turn end.
- `historyLength` semantics (GetTask, ListTasks, SendMessage).
- SendStreamingMessage: begins with the Task snapshot; ends at Message, terminal, or end of turn. Interrupted states keep
  it open; advice to end turns there.
- SubscribeToTask (snapshot first, ends at terminal).
- Slow clients: `StreamDeliveryConfig.Evict`/`Suspend`, `SLOW_CONSUMER` and how to recover. Move the current Stream
  delivery section here.
- Disconnects (link heartbeat); a disconnect doesn't cancel the task.

**`a2a/server/storage.md` Storage and tenants (1.0), ~150**
- The 3 SPIs and the in-memory defaults.
- `TaskStorage`:
  - server guarantees and errors;
  - who applies `historyLength`/`includeArtifacts`;
  - `TaskProjection`;
  - relaxed `update` (retention/redaction);
  - id uniqueness with `IdGenerator`.
- Scoping by `ServerCallContext`: "not visible = not found".
- Tenants: `ServerCallContext.tenant` comes from the request and can be replaced in `customizeCallContext`; storages read
  it only from the context.
- CancellationException rule for storages.
- `PushNotificationConfigStorage` and `MessageStorage` one-liners linking to their pages.

**`a2a/server/push-notifications.md` Push notifications (1.0), ~120**
- Enabling them: the card flag + storage + sender.
- `SimplePushNotificationSender`: requests, client ownership, supplied client security.
- Config CRUD: server-assigned ids, `validatePushNotificationConfig`.
- Inline config on SendMessage.
- Which events are pushed; queueing and order (`PushDeliveryConfig.Resync`).
- Failures and retries (`PushNotificationSender.send`).
- A custom sender (e.g. auth headers).

**`a2a/server/security.md` Security (1.0), ~130**
- Authenticate in Ktor (401 + `WWW-Authenticate`), user → state via `customizeCallContext`.
- Authorize in `checkRequest`.
- Errors: `A2AUnauthenticatedException`/`A2APermissionDeniedException` (a2a-go codes, HTTP 200).
- Don't reveal other users' resources: scope storages.
- Reading the user in the executor.
- Extended card access.
- KDoc examples: authorization, user data in the executor.

**`a2a/server/shutdown.md` Shutdown (1.0), ~100**
- Move the current section here and fix `checkAccepting`→`checkRequest`.
- Drop the standalone `transport.stop()`; order with `embeddedServer.stop`.

**`a2a/client/index.md` A2A client (1.0), ~150**
- Dependencies.
- Resolving the card: `UrlAgentCardResolver` (well-known path default, snake_case accepted, client ownership) or
  `ExplicitAgentCardResolver`.
- Interface selection: `AgentCard.selectInterface(bindings)`, JSON-RPC and 1.x only.
- Transport: `HttpJsonRpcClientTransport`, client ownership and derived client, the `HttpRequestRetry` caveat.
- Tenant and `A2A-Version`: from the `AgentInterface`, a request tenant wins, a header in the context wins.
- Call context: `ClientCallContext` (KDoc example) and `prepareContext`.
- Extensions header.
- Timeouts (KDoc example; OkHttp/Apache5 10 s idle cut-off).
- Lifecycle (`close`).

**`a2a/client/calls.md` Calls and streaming (1.0), ~130**
- `sendMessage` (blocking vs `returnImmediately`, Message vs Task).
- `sendMessageStreaming`: the stream may end before terminal, so follow with `getTask`/`subscribeToTask`; network cut =
  end of stream.
- `subscribeToTask`.
- `getTask`/`listTasks` (`historyLength`, paging).
- `cancelTask`.
- Push config CRUD.
- Extended card: a new client from the extended card (KDoc example).
- Capability checks (they throw before any request).

**`a2a/errors.md` Errors (1.0, server + client), ~100**
- A2A error codes table (`A2AErrorCodes`, exception class, when).
- `ErrorInfo` details (`A2AErrorReasons`: `SLOW_CONSUMER`, `SERVER_SHUTDOWN`).
- Server mapping (`ServerTransport`: A2A exceptions keep their code; others → -32603 "Internal error"; pre-stream →
  plain JSON; mid-stream → last event).
- Client side (`A2AException` vs `A2AClientException`, cancellation never wrapped).
- Auth errors link.

**`a2a/a2a-koog-integration.md` Koog integration (1.0), ~200**
- Dependencies.
- Serving a Koog agent: `A2AAgentServer` installed in an executor; `withA2AAgentServer`; the turn rules in short (link
  executor page); your own node factory (Module.md example); message storage binding.
- Calling A2A agents: `A2AAgentClient` registry, `a2aClientOrThrow`, node factory example.
- Message converters: `toKoogMessage`/`toA2AMessage`/`toA2APart`/`toKoogPart`, the part mapping table (media type →
  Image/Video/Audio/File, `PlainText`↔`TextPart`, `DataPart` as JSON text, `ROLE_UNSPECIFIED` throws),
  `MessageA2AMetadata`/`PartA2AMetadata` under key `a2a_metadata`.
- Examples (`simplejoke`, `advancedjoke`).

**`a2a/migration-from-v0_3.md` Migrating from 0.3, ~180**
1. Keep 0.3 for now:
   - artifact table (`a2a-*` → `a2a-v0_3-*`, `agents-features-a2a-*` → `agents-features-a2a-v0_3-*`);
   - package rename `ai.koog.a2a.*` → `ai.koog.a2a.v0_3.*`, `ai.koog.agents.a2a.*` → `ai.koog.agents.a2a.v0_3.*`;
   - deprecation warnings;
   - **the metadata key is now `a2a_0_3_metadata`** (stored Koog messages with the old `a2a_metadata` key won't be read
     back as 0.3 metadata; verify and state);
   - storage keys of the feature modules.
2. Move to 1.0:
   - protocol changes, linked to the spec, not upstream `whats-new-v1.md` (it has known errors, plan §1);
   - Koog API mapping table: client construction and `connect`; `Request`/`Response` wrappers gone; enum names;
     `event.kind`/`final` gone; card fields; standalone server → routes; `SessionEventProcessor` → `TurnEventProcessor`;
     `context.messageStorage`/`taskStorage` removed; feature nodes removed; blocking by default;
   - wire interop: a 1.0 server rejects 0.3 clients (-32009).
3. Running both during a transition. Hypothesis, verify before writing: both SDKs can be on one classpath (distinct
   packages and artifacts) and served on different paths, but only one card can sit at the well-known path.

**`a2a/v0_3/` (deprecated copy of develop), ~4 pages / ~1000 lines, mostly copied**
- `v0_3/index.md`, ~60, new:
  - deprecated admonition;
  - what the 0.3 SDK is;
  - the dependency table with `a2a-v0_3-*` ids;
  - the package note (`ai.koog.a2a.v0_3.*`; the snippets have no imports, so only the text and dependency blocks change);
  - links to the 1.0 docs and the migration page;
  - the 0.3 examples (`.../example/a2a/v0_3/`).
- `v0_3/a2a-server.md`, `v0_3/a2a-client.md`, `v0_3/a2a-koog-integration.md`: develop's text with these changes:
  - the deprecated admonition on top;
  - artifact ids renamed in the dependency blocks;
  - the intro sentence "Koog provides …" removed (it moves to the common overview);
  - links to `index.md` → `../index.md`;
  - examples link → `v0_3`.
  No content updates otherwise (frozen).
- Mark the pages with `status: deprecated` front matter (Material has a built-in deprecated icon; add
  `extra.status.deprecated: "Deprecated — use A2A 1.0"`) and a shared admonition snippet, e.g.
  `docs/snippets/a2a-snippets.md:v0_3-deprecated` (`!!! warning "Deprecated"`), modeled on `versioning-snippets.md:beta`.
  Keep the beta snippet too: the modules are still `-beta`.
- General content that moves from develop's pages to the common `index.md`:
  - "What is the A2A protocol";
  - "Key A2A components" in neutral form;
  - "A2A dependencies are not in `koog-agents`".
  Everything with code stays version-specific.

### 2.3 Redirects (`mkdocs.yml` `redirect_maps`)

| Old | New |
|---|---|
| `a2a/a2a-server.md` (file moves) | `a2a/server/index.md` |
| `a2a/a2a-client.md` (file moves) | `a2a/client/index.md` |
| `a2a-server.md` (existing, `:160`) | `a2a/server/index.md` (retarget: redirect targets must exist) |
| `a2a-client.md` (existing, `:161`) | `a2a/client/index.md` (retarget) |
| `a2a-protocol-overview.md`, `a2a-koog-integration.md` | unchanged (targets still exist) |

- Old deep links like `a2a-server.md#dependencies` lose their anchors, which is acceptable.
- Old URLs point to 1.0, the current docs; 0.3 readers get there through the version table and the migration page
  (Decision D1).

### 2.4 llms.txt (`mkdocs.yml` `:220-224`)

- Add one description line per new 1.0 page; update `index.md`/`a2a-koog-integration.md` descriptions.
- Don't list the `v0_3/` pages (keeps deprecated API out of `llms.txt`), but keep them in site search (D12).

### 2.5 Plan 7.2 contracts: page and normative KDoc owner

KDoc is normative and the docs explain and link. The owners are those fixed in the KDoc consolidation (K1-K4,
`KDOC-scope.md` Part 1, plus the C1 decision that the streaming contract lives on `A2AServer.onSendMessageStreaming`/
`onSubscribeToTask` with mechanics on `RequestHandler`).

| Contract | Page § | Normative owner |
|---|---|---|
| Streaming (server) | server/streaming "Streaming" | `A2AServer.onSendMessageStreaming` "Events"/"Errors", `A2AServer.onSubscribeToTask`; mechanics `RequestHandler` "Streaming" (`a2a-core` `ServerTransport.kt:50`) |
| Streaming (client) | client/calls "Streaming" | `A2AClient.sendMessageStreaming`/`subscribeToTask`; `HttpJsonRpcClientTransport` "Streams" |
| Agent contract | server/agent-executor | `AgentExecutor.execute` ("Task state on return", "Follow-ups", "Events", "History", "Failures", "Cancellation") |
| Event validation | server/agent-executor "Sending events" | `TurnEventProcessor` "Rules", "Where to send from"; helpers in `TurnEvents.kt` |
| Stream delivery / back-pressure | server/streaming "Slow clients" | `StreamDeliveryConfig` (`Evict`, `Suspend`) |
| Persistence, storage scoping | server/storage | `TaskStorage` ("Server guarantees", "Errors"; `update` "Failures"); `A2AServer` class "Storage" |
| Push delivery and failures | server/push-notifications | `PushDeliveryConfig` (which events, queueing, order); `PushNotificationSender.send` "Failure and cancellation"; `SimplePushNotificationSender`; enablement `A2AServer` `pushConfigStorage`; inline config `A2AServer.onSendMessage` "Inline push notification config" |
| historyLength | server/streaming "History length" (+ storage, client/calls) | `GetTaskRequest.historyLength` (semantics); `TaskStorage.get`/`list` (who applies); `A2AServer.onSendMessage` "Response" |
| Tenant source | server/storage "Tenants"; client/index "Tenant" | `ServerCallContext.tenant`; `JsonRpcClientTransport` "Agent interface" |
| Error mapping | errors | `ServerTransport` (server); `ClientTransport` + `A2AClient` "Errors" (client); `A2AErrorCodes`, `A2AErrorReasons`; `JsonRpcServerTransport` "Request envelope" |
| Cancellation | server/agent-executor "Cancellation" | `AgentExecutor.cancel` (executor); `A2AServer.onCancelTask` "Cancellation" (request) |
| Shutdown | server/shutdown | `A2AServer.shutdown` / `A2AServer.cancel` |
| Turn serialization | server/agent-executor "Turns and follow-ups" | `A2AServer.onSendMessage` "Turn"; `AgentExecutor.execute` "Follow-ups" (deadlock warning) |
| Client interface selection | client/index | `AgentCard.selectInterface`; `JsonRpcClientTransport` "Agent interface" |
| Client version header | client/index | `JsonRpcClientTransport` "Agent interface"; `A2AClient.prepareContext` |
| Client timeouts | client/index "Timeouts" | `HttpJsonRpcClientTransport` "Timeouts" |
| (7.1) Card caching | server/transport | `a2aAgentCardRoute` |
| (7.1) Version check (server) | server/transport | `JsonRpcServerTransport` `supportedVersions` |
| (7.1) Message-storage helper | server/agent-executor | `MessageStorage`, `ContextMessageStorage` |
| Extensions | server/transport; client/index | `A2AServer.checkRequest`; `A2AClient` "Extensions" |
| Security | server/security | `A2AServer` class "Production usage with authorization", "Authentication and authorization errors"; `checkRequest` |

**How to link to the API reference.** Koog docs use `[text](api:<dokka-module>::<fq.name>)`. The `hooks/process_api_links.py`
hook resolves it against `https://api.koog.ai/navigation.html`, members included. See e.g.
`api:agents-features-opentelemetry::ai.koog.agents.features.opentelemetry.integration.datadog.addDatadogExporter`.
- Module names are the project names, e.g. `api:a2a-server::ai.koog.a2a.server.agent.AgentExecutor`,
  `api:a2a-transport-server-jsonrpc-http::ai.koog.a2a.transport.server.jsonrpc.http.a2aAgentCardRoute`.
- Dokka has no anchors for KDoc `###` sections: link the member and name the section in prose ("see *Failures* in
  `AgentExecutor.execute`").
- **Caveat:** api.koog.ai has 0 A2A entries today (checked 2026-12-20; this branch added `:a2a:*` and the features to
  the root Dokka). Until a release deploys Dokka, the hook prints warnings and leaves the raw `api:` links (broken in
  local and PR builds; the CI `mkdocs build` isn't `--strict`, so it passes). `deploy-all-docs.yml` runs Dokka before
  mkdocs, so links resolve at release.

### 2.6 KDoc examples copied into the docs (plan 7.2; they stay in KDoc too)

| KDoc example | Page |
|---|---|
| `A2AServer` "Complete server setup example" | server/index (also the base of getting-started) |
| `A2AServer` "Production usage with authorization" (`checkRequest` + `customizeCallContext` + scoping note) | server/security |
| `A2AServer` "Accessing user data in AgentExecutor" | server/security ("Reading the user") |
| `AgentExecutor.execute` "Example" | server/agent-executor |
| `AgentExecutor.cancel` "Example" | server/agent-executor "Cancellation" |
| `ServerCallContext` example | server/transport "Call context" |
| `ClientCallContext` example | client/index "Call context" |
| Routes: "Mounting several agents", "Customizing the call context" | server/transport |
| `HttpJsonRpcClientTransport` "Timeouts" | client/index "Timeouts" |
| (extra) `A2AClient` "Extended agent card", `prepareContext` | client/calls, client/index |
| (extra) `A2AAgentServer`/`A2AAgentClient` KDoc + `Module.md` node factories | a2a-koog-integration |

## 3. Snippet strategy (Knit)

**Recommendation: Knit every Kotlin snippet on the 1.0 pages except dependency blocks; don't Knit the 0.3 copy.**

What it takes:
1. **Dependencies** (`docs/build.gradle.kts`). The 6 `a2a/*` library modules are already there (added by #1114 for
   Dokka, unused by Knit). Add:
   - `agents-features-a2a-{core,client,server}`;
   - `libs.ktor.server.cio` (or `netty`), `libs.ktor.server.sse`, `libs.ktor.client.cio`;
   - **`io.ktor:ktor-server-auth`**, new catalog entry: needed by the `authenticate { }` / `principal` snippets.
   The 0.3 modules aren't needed.
2. **Names.** `knit.pattern=example[a-zA-Z-]+##\.[a-zA-Z]+`, and Knit requires `KNIT` names to `matchEntire` it
   (`Knit.kt:302-303`; `##` becomes `([0-9a-z]+)`). **Digits are not allowed in the name part, so
   `example-a2a-server-01.kt` fails.** Options:
   - (a) a digit-free prefix, e.g. `example-agent-to-agent-server-01.kt`, `example-agent-to-agent-client-01.kt`;
   - (b) relax the pattern to `example[a-zA-Z0-9-]*[a-zA-Z-]##\.[a-zA-Z]+` (keeps `exampleFooJava01.java`), then verify
     that `:docs:knit` renumbers nothing.
   Recommended: (a), no build risk.
3. **Directives**, as on the MCP/ACP/nodes pages:
   - `<!--- INCLUDE … -->` for imports and hidden setup, e.g. a hidden `val agentCard = AgentCard(...)`, since KDoc-style
     `AgentCard(...)` placeholders don't compile;
   - `<!--- SUFFIX -->` to close wrappers;
   - `<!--- CLEAR -->` between independent snippets;
   - `<!--- KNIT example-…-NN.kt -->` after each block.
   `knit.code.include` already adds `package ai.koog.agents.example.<knitName>`, so top-level classes per snippet don't
   clash.
4. **Warnings are errors** (`allWarningsAsErrors = true`). Avoid unused locals (e.g. `val response = …` unused) and
   unchecked casts. This is also why the 0.3 pages can't be knitted cheaply: deprecated API means DEPRECATION warnings,
   which would need `@file:Suppress` in every INCLUDE.
5. **CI** already runs `:docs:knit` + `:docs:assemble` (`checks.yml:207-233`) on docs or source changes, so A2A API
   changes would break the docs build. That is the goal of plan 7.1. Locally: `./gradlew :docs:knitAssemble`.
6. **Not compiled:** Gradle dependency blocks (as elsewhere) and pseudo-fragments (e.g. part of an override). Wrap them
   with INCLUDE/SUFFIX rather than leaving them unknitted.
7. **No Java tabs.** The A2A SDK has no Java API (no `@JavaAPI`, suspend-only). The `add-java-code-snippets-in-docs`
   skill doesn't apply.

## 4. Slicing (one writer at a time; each slice: `mkdocs build` clean for a2a pages + `:docs:knitAssemble` green)

| # | Slice | Contents | Size |
|---|---|---|---|
| S1 | IA skeleton + 0.3 relocation | `v0_3/{index,a2a-server,a2a-client,a2a-koog-integration}.md` from `origin/develop` (admonition snippet, `status: deprecated`, renamed artifacts, links); new version-neutral `a2a/index.md`; nav for the 0.3 section + overview; `extra.status.deprecated`; `module-versioning.md` rows for `a2a-v0_3-*` / `agents-features-a2a-v0_3-*`; `examples.md` A2A row mentions `v0_3`. The current 1.0-ish pages stay as they are until replaced. | ~1100 lines, ~90% copied (review as a diff against develop) |
| S2 | Knit setup + Getting started | `docs/build.gradle.kts` deps, `ktor-server-auth` in catalog, naming convention; `getting-started.md` fully knitted (proves the setup) | ~200 |
| S3 | Server core | `server/index.md`, `server/transport.md`; delete old `a2a-server.md`, add its redirect; retarget `a2a-server.md` redirect; nav for the server section | ~330 |
| S4 | Agent executor | `server/agent-executor.md` (reuses current 1.0 text, adds helpers, cancellation, message storage) | ~230 |
| S5 | Server behaviours | `server/streaming.md`, `server/storage.md`, `server/push-notifications.md` | ~420 |
| S6 | Security, shutdown, errors | `server/security.md`, `server/shutdown.md`, `errors.md` | ~330 |
| S7 | Client | `client/index.md`, `client/calls.md`; delete old `a2a-client.md`, add its redirects | ~280 |
| S8 | Koog integration | rewrite `a2a-koog-integration.md` (features, converters, node factories, examples) | ~200 |
| S9 | Migration + final pass | `migration-from-v0_3.md` (needs all pages to link to); llms descriptions; cross-link check; plan 7.1/7.2/5A.5 rows | ~220 |

- S3-S8 are independent once S1/S2 land.
- If fewer reviews are wanted, merge S3+S4 and S5+S6 (about 550-750 lines each).

## 5. Decisions for the user

| # | Question | Options | Recommendation |
|---|---|---|---|
| D1 | Where old URLs (`a2a/a2a-server/`, `a2a/a2a-client/`, `a2a-koog-integration`) lead | (a) 1.0 pages; (b) 0.3 pages | **(a)**: current docs; 0.3 reached through the overview table and the migration page |
| D2 | Server docs shape | (a) one long page (~600+); (b) `a2a/server/` with ~8 short pages; (c) 3 medium pages (setup+transport, executor+streaming, storage+push+security+shutdown) | **(b)** (plan 7.2 "short, split, cross-referenced") |
| D3 | Client docs shape | (a) one page ~250; (b) `a2a/client/` index + calls | **(b)**, mirrors the server; (a) is acceptable too |
| D4 | Getting started | (a) own page; (b) in the overview; (c) quickstarts on the server and client pages (as today) | **(a)**: keeps the overview version-neutral |
| D5 | Migration guide | (a) one page: "stay on 0.3" (renames) + "move to 1.0" (API mapping + wire interop); (b) only the rename table on `v0_3/index.md`; (c) none, link the spec | **(a)**: the deprecation message and 5A.5 both point to it; 0.3 users break on upgrade anyway |
| D6 | How much 0.3 docs to keep | (a) frozen copy of develop's 3 pages + small index; (b) one summary page; (c) none | **(a)**: cheap, matches the frozen code |
| D7 | What goes to the common page | (a) protocol intro, concepts, modules/versions table, A2A not in `koog-agents`; (b) also dependencies and the card | **(a)**: code and artifacts differ per version |
| D8 | Knit | (a) Knit the 1.0 pages, not 0.3; (b) none; (c) both | **(a)**, with digit-free names `example-agent-to-agent-…` (or relax `knit.pattern`) |
| D9 | Where Koog-integration docs live | (a) one page in the A2A section; (b) under Features; (c) split server/client feature pages | **(a)**: the features are thin now (registry + holder) |
| D10 | Errors | (a) shared `a2a/errors.md`; (b) per server/client page | **(a)**: one code table serves both |
| D11 | API links | (a) `api:` links (Koog convention; resolve at release, warn until then); (b) GitHub source links; (c) none | **(a)** |
| D12 | 0.3 in llms.txt / search | (a) out of llms.txt, in search; (b) in both; (c) out of both | **(a)** |
| D13 | Deprecation marking | (a) `status: deprecated` + shared `!!! warning` snippet; (b) admonition only | **(a)** |
| D14 | 0.3 directory name | (a) `a2a/v0_3/` (as plan and packages); (b) `a2a/v0-3/` | **(a)** |
| D15 | Agent card placement | (a) in server/index (client links to it); (b) own `a2a/agent-card.md` | **(a)**; (b) if the server index gets long |

## Open questions

- The migration-page claim that stored Koog messages with the `a2a_metadata` key are not read back by the 0.3 features
  (now `a2a_0_3_metadata`) needs a quick check by the S9 writer.
- The same writer should check whether one app can serve the 0.3 and the 1.0 server side by side (paths, a single
  well-known card).
- `docs/docs/snippets/versioning-snippets.md` closes the beta snippet with `[start:beta]` instead of `[end:beta]`
  (`:11`). It works today, but fix it if a new A2A snippet file is modeled on it.
