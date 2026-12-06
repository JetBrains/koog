# SRV-MSG: a2a-server message storage (`MessageStorage`, `ContextMessageStorage`, `InMemoryMessageStorage`)

Commit: d487f7b98. Files: `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/messages/MessageStorage.kt`,
`a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/messages/InMemoryMessageStorage.kt`,
`a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/turn/RequestContext.kt` (the `messageStorage` part),
`a2a-server/src/commonTest/kotlin/ai/koog/a2a/server/messages/InMemoryMessageStorageTest.kt`. For context I also read the
wiring in `A2AServer.kt`, the Koog feature nodes in
`agents/agents-features/agents-features-a2a-server/.../A2AAgentServerNodes.kt` and the two A2A examples.

Repro: `SRV-MSG-repro-message-storage.kt.txt` (in the main checkout's review folder), run as
`./gradlew :a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.SrvMsgReproTest"`. Both tests passed, which confirms
both findings they check.

## Summary

`MessageStorage` is not an A2A concept. It is a per-context message log that only agents use. The server never reads
or writes it. `A2AServer` takes it as a constructor parameter (default: an unscoped, unbounded
`InMemoryMessageStorage`) and only wraps it into a `ContextMessageStorage(contextId, callContext, storage)` for each
`RequestContext` (`A2AServer.kt:622-636`). The wrapper checks the context id and passes the call context. Message-only
interactions persist nothing else, so for them this log is the agent's only memory. That is the reason it exists.
For task-based agents it sits next to the task history that the server already keeps.

The code itself is small and mostly correct. The in-memory implementation's locking is right. The problems are in how
it is used:
1. The most natural call, `context.messageStorage.save(context.params.message)`, throws `IllegalArgumentException`
   whenever the client left out `contextId` (normally the first message of a conversation). The server passes the raw
   client message and never puts the resolved ids into it. Both shipped A2A examples make this call, so both fail on
   the first message.
2. Turns of one context run concurrently, because turns are serialized per task only. The storage has no atomic update,
   so the Load→Replace pattern that the Koog nodes offer loses updates.
3. The KDoc never says who populates the storage or how it relates to task history. `A2AServer` even calls it
   "storage for persisting messages", which suggests the server writes it.

On architecture: holding this storage in `A2AServer` and `RequestContext` is a convenience pass-through, not server
responsibility. It is acceptable, but it could just as well belong to the executor.

## Findings

### SRV-MSG-01 [High] [correctness] Saving the incoming message fails when the client omitted `contextId`
- Where: `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/messages/MessageStorage.kt:75-81` (the `require` in
  `ContextMessageStorage.save`); `A2AServer.kt:501-508` (passes `params = request` unchanged);
  `turn/TurnManager.kt:397` (resolves `contextId` without stamping it onto the message);
  `turn/RequestContext.kt:12` (`params` KDoc says nothing about this).
- Problem: `RequestContext.params.message` is the client's message as sent. `contextId` is optional in a request. The
  server resolves it (from the task, from the message, or by generating one) only into `RequestContext.contextId` and
  the processor. `ContextMessageStorage.save` requires `message.contextId == contextId`, so a message with
  `contextId == null` is rejected. The same happens for a follow-up that sets only `taskId`: the context comes from the
  task and the message's `contextId` stays null. The server already builds a normalized copy internally
  (`TurnEventProcessor.kt:77`, `userMessage?.copy(taskId = taskId, contextId = contextId)`) but doesn't expose it. The
  Python reference stamps the resolved ids into the request's message before the executor runs
  (a2a-python @ 28f8a62 / v1.3.0, `src/a2a/server/agent_execution/context.py:72-84`).
- Failure scenario: a client starts a conversation without `contextId`. The agent calls
  `context.messageStorage.save(context.params.message)`, the `require` throws, the turn of the new task fails before
  any event, and the server rethrows the exception to the requester. Over JSON-RPC that is presumably -32603 (the
  transport's mapping, which I didn't check). Both
  `examples/.../simplejoke/SimpleJokeAgentExecutor.kt:44` and `examples/.../advancedjoke/JokeWriterAgentExecutor.kt:167`
  (input from `context.params.message`, line 67) do exactly this. Repro `testSaveOfIncomingMessageWithoutContextIdFails`:
  `IllegalArgumentException: contextId of message must be same as current contextId`. Existing tests don't catch it
  because the `request()` fixture always sets `CONTEXT_ID` (`TestEvents.kt:56`).
- Direction: give the agent the message with the resolved ids, as Python does. Either build `params` with
  `message.copy(taskId = taskId, contextId = contextId)` (cheap, and it matches what goes into history), or add a
  `RequestContext.userMessage`. Alternatively, `ContextMessageStorage.save` could fill in a null `contextId` and reject
  only a different one. The first option fixes every agent-side use of the message, not only this one.
- Confidence: Confirmed (repro, and the code path read end to end).

### SRV-MSG-02 [Medium] [concurrency] Turns of one context run concurrently; read-modify-write through the storage loses updates
- Where: `messages/MessageStorage.kt:16-53` (no contract for concurrent turns of a context, no atomic update);
  `turn/TurnManager.kt:377` (`turnSlots.lock(taskId)`, so turns are serialized per task); `A2AServer.kt:491` (each
  message without `taskId` gets a new task id); Koog nodes `nodeA2AMessageStorageLoad` / `nodeA2AMessageStorageReplace`
  (`agents/agents-features/agents-features-a2a-server/.../A2AAgentServerNodes.kt:82-106`).
- Problem: two messages with the same `contextId` and no `taskId` (or for two different tasks of the context) start two
  turns at once. The storage gives only per-call atomicity. `getAll()` followed by `replaceAll(...)`, which is how
  memory compression or summarization is written with the Koog nodes, has no compare-and-set or per-context lock, so
  the last writer wins. Plain `save` calls from concurrent turns also interleave (user A, user B, agent A, agent B),
  which mixes up a linear conversation log. The KDoc says only "Implementations must ensure concurrency safety", which
  covers a single call, not this.
- Failure scenario: repro `testConcurrentTurnsOfOneContextLoseReplaceUpdate`. Both turns read the empty log, then each
  replaces it with `all + itsMessage`. The final log is `[user-a]` and `user-b` is lost. If turns of one context were
  serialized, the test would hang on its gate instead.
- Direction: at minimum, document on `MessageStorage` / `ContextMessageStorage` / `RequestContext.messageStorage` that
  turns of one context can run concurrently and that only single calls are atomic. If the read-modify-write use case is
  meant to be supported, add an atomic `update(contextId, callContext) { old -> new }` (the in-memory implementation can
  do it under its write lock) and build the Replace node on it.
- Confidence: Confirmed (repro).

### SRV-MSG-03 [Low] [architecture] `A2AServer` owns a storage it never uses
- Where: `A2AServer.kt:355` (constructor parameter), `A2AServer.kt:632` (only use), `A2AServer.kt:109-116, 326, 345`
  (KDoc and sample), `turn/RequestContext.kt:31`.
- Problem: the server never reads or writes messages there. It only binds the storage to the turn's `contextId` and
  `callContext`, which an executor can do just as easily with `RequestContext.contextId` / `callContext`. Keeping it in
  the server costs:
  - an extra parameter on an open class that subclasses must thread through (see the KDoc sample);
  - a silently created default store that is unscoped (ignores `callContext`, `InMemoryMessageStorage.kt:12`) and
    unbounded, with no eviction;
  - the impression that the server manages conversation memory. That impression feeds SRV-MSG-01 and SRV-MSG-04.
  Decision 12 keeps `ContextMessageStorage` and gives `MessageStorage` a `callContext`. It doesn't say who owns the
  instance, so this is not a challenge to the decision. It is an alternative that keeps both types.
- Direction (options): (a) keep as is, but document that it's a convenience pass-through for agents and that the server
  never touches it (see SRV-MSG-04). (b) Move the dependency to the executor or the Koog `A2AAgentServer` feature
  config, with a small helper `MessageStorage.forRequest(context)` returning `ContextMessageStorage`. Option (b) removes
  the parameter from `A2AServer` and `RequestContext` but changes the Koog nodes and the examples.
- Confidence: Confirmed (all usages grepped: the server's only use is `A2AServer.kt:632`).

### SRV-MSG-04 [Low] [comments] The contract doesn't say who populates the storage or how it relates to task history
- Where: `messages/MessageStorage.kt:7-15`, `turn/RequestContext.kt:13`, `A2AServer.kt:326` ("Storage implementation
  for persisting messages"), `A2AServer.kt:345` ("@see MessageStorage for persisting messages").
- Problem: a reader can't tell whether the server saves the user and agent messages there (it doesn't). Nor can they
  tell that this log is separate from `Task.history`, which the server does fill (decision 8). Agents that reply with
  `Message` must save both sides themselves (the examples do). Agents that use tasks would duplicate the history if
  they also save there.
- Direction: in `MessageStorage`, one or two sentences saying it is the agent's own message log per context: the
  server never writes or reads it, it is independent of task history, and it is mainly useful for message-only
  interactions. In `A2AServer`, replace "for persisting messages" with something like "message log for agents, see
  `RequestContext.messageStorage`". In `RequestContext.messageStorage`, say what it is bound to (`contextId`,
  `callContext`) and that the server doesn't populate it.
- Confidence: Confirmed (code read).

### SRV-MSG-05 [Low] [api] Context-id validation is duplicated and throws different exception types
- Where: `messages/MessageStorage.kt:76-78, 109-111` (`require`, so `IllegalArgumentException`) and
  `MessageStorage.kt:22, 50` (`@throws MessageOperationException ... e.g. it has no context id / one has another
  context id`); `InMemoryMessageStorage.kt:20-21, 42-48`.
- Problem: through the wrapper, which is the only path the server exposes, a context-id mismatch is an
  `IllegalArgumentException`. Through the raw storage it is a `MessageOperationException`, as the interface KDoc
  promises. The wrapper's `save`/`replaceAll` KDoc doesn't document the exception at all. Because the wrapper already
  validates, the storage's checks are dead for the server path, and implementers can't tell whether they must
  re-validate. Neither exception is an `A2AException`, so if the agent doesn't catch it, the requester gets an internal
  error. That is acceptable for an agent bug, but it should be stated.
- Direction: pick one place and one type. For example, make the wrapper the only validator and document `@throws
  IllegalArgumentException`, and drop the "e.g. no context id" examples from `MessageStorage` (implementations can
  then trust their input). Or make the wrapper throw `MessageOperationException`.
- Confidence: Confirmed (code read).

### SRV-MSG-06 [Low] [tests] `replaceByContext` and `ContextMessageStorage` are untested
- Where: `a2a-server/src/commonTest/kotlin/ai/koog/a2a/server/messages/InMemoryMessageStorageTest.kt`.
- Problem: no test for `replaceByContext`, neither replacing nor rejecting a foreign `contextId`, and nothing tests
  the wrapper's checks. The server-level test `A2AServerStorageContextTest.kt:242` covers only owner scoping, and
  always with a `contextId` in the request, which is why SRV-MSG-01 slipped through. The existing tests assert element
  by element where a whole-list `assertEquals(listOf(m1, m2), …)` would be shorter (nit).
- Direction: add a replace test (with a foreign-context rejection) and a server-level test that sends a message
  without `contextId` to an agent that saves it. The second one becomes the regression test for SRV-MSG-01.
- Confidence: Confirmed.

## Interaction points

### SRV-MSG-IP-01 With: SRV-API / `A2AServer.newRequestContext`, SRV-TURN / `TurnManager.withTaskProcessor`
- Assumption: the agent's `ContextMessageStorage` is bound to the turn's resolved `contextId` and to the `ctx` of the
  request being handled.
- To check: for CancelTask while a turn runs, `contextId` comes from the running turn's processor, but `ctx` is the
  canceller's, not the turn owner's (`A2AServer.kt:806-813`). With an owner-scoped storage, `cancel()` sees the
  canceller's partition. That is probably intended, but it is undocumented. Also, `TurnManager.kt:742` uses
  `task.contextId.orEmpty()` (`Task.contextId` is nullable in `a2a-core` `Task.kt:22`), so a stored task without a
  context would bind the storage to `""`. Not reachable through the server's own event validation as far as I can see.
- Where: `A2AServer.kt:622-636`, `A2AServer.kt:806-813`, `turn/TurnManager.kt:397, 742`.

### SRV-MSG-IP-02 With: SRV-TURN / `TurnEventProcessor`
- Assumption (for the SRV-MSG-01 fix): the normalized user message (`TurnEventProcessor.kt:77`) is the same message that
  goes into the history, so exposing it to the agent is consistent.
- To check: whether making `RequestContext.params` carry the stamped message changes anything that compares
  `params.message` with the stored history (deduplication by `messageId` doesn't depend on `contextId`).
- Where: `turn/TurnEventProcessor.kt:77`, `A2AServer.kt:501-508`.

### SRV-MSG-IP-03 With: SRV-TURN / turn slots
- Assumption: turns are serialized per task only (`TurnManager.kt:377`), never per context. SRV-MSG-02 depends on this
  and the repro confirms it.
- To check: whether per-task-only serialization is the intended model. If it is, the turn-layer docs should say so
  too, since any per-context agent state, not only this storage, is exposed to the same race.

### SRV-MSG-IP-04 With: Koog `agents-features-a2a-server`, examples (outside a2a/)
- Assumption: these are the main consumers: `nodeA2ARespondMessage(saveToStorage)`, `nodeA2AMessageStorageSave/Load/
  Replace` (`A2AAgentServerNodes.kt:21-106`) and both A2A examples.
- To check: the examples break on contextless first messages (SRV-MSG-01). The Load→Replace node pair is the
  read-modify-write that SRV-MSG-02 breaks. Any API change from SRV-MSG-01/02/03 touches these files.

## Comments and KDoc

- `messages/MessageStorage.kt:7`: "Storage of the messages of a context". It stores the messages of all contexts.
  Covered by SRV-MSG-04.
- `messages/MessageStorage.kt:56-58`: "Wrapper class around [MessageStorage] … Provides convenience methods and
  verification for context ID". OK, but `save`/`replaceAll` (`:69-74`, `:102-107`) don't document the
  `IllegalArgumentException` (SRV-MSG-05).
- `messages/InMemoryMessageStorage.kt:10`: "using a thread-safe map". It is a plain `mutableMapOf` guarded by an
  `RWLock`. Say "guarded by a read-write lock", and mention that it is unbounded.
- `messages/InMemoryMessageStorage.kt:41` and `:50`: "Validate that all messages have the correct contextId" and
  "Replace all messages for the context" just restate the code. Remove them.
- `turn/RequestContext.kt:13`: "[ContextMessageStorage] associated with the request" restates the type (SRV-MSG-04).
- `turn/RequestContext.kt:12`: `params` should say that its message is as sent by the client and may lack the resolved
  `contextId`/`taskId`, unless SRV-MSG-01 is fixed by stamping them.
- `A2AServer.kt:326, 345`: "for persisting messages" is misleading (SRV-MSG-04).
- Outside a2a/: `docs/docs/a2a/a2a-server.md:376`: "MessageStorage: Conversation history - manages message history
  within conversation contexts". Same ambiguity with task history.

## Open questions

- Is `MessageStorage` meant to stay a long-term part of the A2A server SDK, or is it a bridge until the Koog agent
  side has its own A2A-aware memory/persistence feature? The answer decides between SRV-MSG-03 (a) and (b).
- Is read-modify-write of a context's log (the Replace node) a supported use case? If yes, SRV-MSG-02 needs an atomic
  update. If no, the Replace node should document its race.
