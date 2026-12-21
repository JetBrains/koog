# plan.md stale rows — verified at HEAD 26fd98b36 (2026-12-21)

Researcher report (read-only); key claims spot-checked by the orchestrator (A2AClient.card is a val and
getExtendedAgentCard doesn't replace it; JsonRpcClientTransport.withInterfaceTenant + A2A-Version from
agentInterface.protocolVersion; a2aAgentCardRoute ETag/304/cacheMaxAge; heartbeatPeriod in Routes.kt).

## 1. Row ~147 "Error model (JSON-RPC)" 🟡 → ✅
Replacement:
| Error model (JSON-RPC)             | ✅. `data` is an array of `@type` objects; for A2A errors it starts with `ErrorInfo{reason, domain: "a2a-protocol.org"}`, followed by the exception's `details` (3.16). The server sends `"id": null` when the id is unknown (3.19) and pre-stream errors as plain JSON (3.17). The client parses `data` leniently (missing, string or object still give the typed `A2AException`, 2.1). InvalidParams describes the problem in `message` only, with no `google.rpc.BadRequest` (optional). |

Row 3.16 replacement (dedup note is stale, removed in 184b75c41):
| 3.16 | Emit ErrorInfo in `error.data` | JSONRPC-ERR-003 (the TCK treats it as MUST) | ✅ | Overridable `JsonRpcServerTransport.toErrorData`: for errors with an `A2AException.reason`, `ErrorInfo{reason, domain: "a2a-protocol.org"}` always comes first, followed by all `details`. Standard JSON-RPC codes have no reason and keep `details` as is. Tests: `JsonRpcServerTransportTest.testA2AErrorIncludesErrorInfo`, `testA2AErrorKeepsA2AErrorInfoFirstAndAllDetails`. |
(keep the row's existing column layout; only status/notes change)

## 2. Row ~150 "Agent Card discovery"
| Agent Card discovery               | `/.well-known/agent-card.json` ✅. Interface selection by `protocolBinding` + `protocolVersion` ⏭ by decision: there is no selection API; the caller picks the entry from `supportedInterfaces` (e.g. `first { it.protocolBinding == TransportProtocol.JSONRPC && hasMajorVersion(it.protocolVersion, major = 1) }`), and the JSON-RPC transport rejects any other binding or major version. |

## 3. Tenant rows
Row ~143:
| Multi-tenancy                      | Model ✅. Client ✅: the JSON-RPC transport fills `tenant` from its `AgentInterface` into every request without a non-blank one (2.4). Server ✅: the transport puts the request's `tenant` into `ServerCallContext.tenant`; `A2AServer` passes it to the storages and sets it on push configs. Scoping by tenant is up to the storage; the in-memory storages ignore it. |

Row 2.4 (Item column unchanged), status ⏭:
**Tenant ✅:** `JsonRpcClientTransport` is built from one `AgentInterface` and fills its `tenant` into every request whose tenant is missing or blank; a non-blank request tenant wins, and a blank interface tenant counts as unset. The inline `SendMessageConfiguration.taskPushNotificationConfig` is not touched. `A2AClient` doesn't handle the tenant. Tests: `JsonRpcClientTransportTest`. **Interface selection ⏭ by decision:** no selection API; the caller picks the `AgentInterface` from `supportedInterfaces`, and the transport requires a JSONRPC binding with a 1.x `protocolVersion`. `AgentCardResolver` only fetches the card.

## 4. Other stale rows
a) Line 3 status header → "Status snapshot: Koog `26fd98b36` (branch `eugenethedev/a2a-1.0`), 2026-12-21. Phases 1, 3, 5, 5A and 7 are done. Phase 2 is done, with 2.4 interface selection and 2.6 skipped by decision. Phase 4 is done except re-enabling the TCK CI (4.3)."
b) TL;DR line ~39: "Tenant propagation is done on the client. Not done: client interface selection (deferred)." → "The client transport fills `tenant` from its `AgentInterface`; interface selection is left to the caller (⏭ by decision)."
   Lines ~43-45 (features/examples/docs not migrated, root build broken) → "`a2a-test`, `test-python-a2a-server`, the server tests, the TCK SUT, `agents-features-a2a-{core,client,server}`, the examples and the docs are migrated (Phases 4, 5, 7)."
c) Row ~140 GetExtendedAgentCard → | GetExtendedAgentCard | Client, transport and server ✅ (3.6). The client returns the extended card and keeps its own `card`; to use the extended card, build a new `A2AClient` from it. |
d) Row ~148 A2A-Version header → | A2A-Version header | The JSON-RPC client transport sends its `AgentInterface.protocolVersion` unless the call context sets the header ✅. The server transport validates it before resolving the method ✅ (3.7). |
e) Row 3.21 card caching ⏭ → Status ✅, Notes: "`a2aAgentCardRoute` sends a weak `ETag`, `Cache-Control: max-age` (`cacheMaxAge`, default 1 h; `null` omits it) and `Last-Modified`, and answers matching `If-None-Match` / `If-Modified-Since` with 304. CARD-CACHE-001..003 pass (4.4)."
f) Renamed API names (c30a78a2d JSONRPC*→JsonRpc*; db111a8ba removed HttpJSONRPCServerTransport):
   - 2.1: `JSONRPCClientTransport.toErrorDetails`, `JSONRPCClientTransportTest` → `JsonRpcClientTransport`, `JsonRpcClientTransportTest`
   - 2.2, 2.8: `HttpJSONRPCClientTransport(Test)` → `HttpJsonRpcClientTransport(Test)`
   - 2.7: `HttpJSONRPCClientTransportTest`, `HttpJSONRPCServerTransportTest` → `HttpJsonRpcClientTransportTest`, `JsonRpcServerTransportTest`
   - 3.7, 3.17: `JSONRPCServerTransport` → `JsonRpcServerTransport`
   - 3.18: `JSONRPCServerTransport.toRequest`, `HttpJSONRPCServerTransportTest.testRequestWithoutParams` → `JsonRpcServerTransport`, `JsonRpcServerTransportTest.testRequestWithoutParams`
   - 3.19: `JSONRPCErrorResponseSerializer`, `testJSONRPCErrorResponseNullId`, `HttpJSONRPCServerTransportTest.testInvalidJsonRequest` → `JsonRpcErrorResponseSerializer`, `testJsonRpcErrorResponseNullId`, `JsonRpcServerTransportTest.testInvalidJsonRequest`
   - 3.34, 3.36: drop `HttpJSONRPCServerTransport.start` → "`a2aJsonRpcTransportRoute` and `JsonRpcServerTransport.handleRequest`" (3.34); "`a2aJsonRpcTransportRoute` takes an opt-in `heartbeatPeriod`…" (3.36).
   - Leave the 5A decisions line alone (its `HttpJSONRPCClientTransportTest` is the 0.3 copy).
g) 3.5: "without a live session" → "without a live turn".
h) Phase 6 (line ~330): "Commit `.agents/research/`" is done (105 files tracked) → mark done.

Note (not a plan change): spec §8.3.2 rule 4 says the client MUST set `tenant` to exactly the selected AgentInterface's value; Koog lets a non-blank request tenant win, by earlier decision #11.
