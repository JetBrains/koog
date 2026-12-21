---
status: beta
---

# Security

--8<-- "versioning-snippets.md:beta"

`A2AServer` authenticates nothing and authorizes nothing itself.
Before you expose an agent to untrusted clients, add the following:

1. [Authentication](#authenticate-in-ktor) in the HTTP layer.
2. [The user in the call context](#pass-the-user-to-the-server), so that the server, its storages, and your agent can
   read it.
3. [Authorization](#authorize-the-operations) of every operation in `checkRequest`.
4. [Scoped storages](#hide-the-data-of-other-users), so that users cannot see each other's data.

The `securitySchemes` and `securityRequirements` fields of the agent card only describe the authentication to clients,
the server does not enforce them.

## Authenticate in Ktor

Authenticate requests in the HTTP layer, so that a request without valid credentials is answered with HTTP 401 and
a `WWW-Authenticate` challenge before A2A runs.
Wrap the transport route in the `authenticate { }` block of the Ktor Authentication plugin
(`io.ktor:ktor-server-auth`).

Keep the agent card route outside of the block, so that clients can discover how to authenticate.
If the card must not be public, wrap its route as well: it sets no `public` in `Cache-Control` for this reason.

## Pass the user to the server

The route can put data from the HTTP call into the call context with its `customizeCallContext` lambda,
see [Call context](transport.md#call-context).
The following example authenticates a bearer token and passes the user on:

<!--- INCLUDE
import ai.koog.a2a.exceptions.A2APermissionDeniedException
import ai.koog.a2a.exceptions.A2AUnauthenticatedException
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.tasks.TaskStorage
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.transport.A2AMethod
import ai.koog.a2a.transport.ServerCallContext
import ai.koog.a2a.transport.StateKey
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport
import ai.koog.a2a.transport.server.jsonrpc.http.a2aJsonRpcTransportRoute
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.server.auth.principal
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE

fun userForToken(token: String): AuthenticatedUser? =
    if (token.isNotEmpty()) AuthenticatedUser(id = token, permissions = setOf("SendMessage", "GetTask")) else null

-->
```kotlin
// The data of the authenticated user, and the key that passes it through the call context
data class AuthenticatedUser(val id: String, val permissions: Set<String>)

val UserKey = StateKey<AuthenticatedUser>("authenticated_user")

// The principal that the Ktor authentication provider produces
data class UserPrincipal(val user: AuthenticatedUser)

fun Application.a2aModule(transport: JsonRpcServerTransport) {
    install(SSE)
    install(Authentication) {
        bearer("auth-bearer") {
            authenticate { credential ->
                // Look the token up in your user store
                userForToken(credential.token)?.let { UserPrincipal(it) }
            }
        }
    }

    routing {
        authenticate("auth-bearer") {
            a2aJsonRpcTransportRoute("/a2a", transport) { ctx ->
                // Pass the authenticated user on
                val principal = principal<UserPrincipal>()
                if (principal == null) ctx else ctx.copy(state = ctx.state + (UserKey to principal.user))
            }
        }
    }
}
```
<!--- KNIT example-agent-to-agent-security-01.kt -->

Ktor's default 401 response has an empty body.
To send a body, such as a JSON error, use an authentication provider with a customizable challenge,
for example, `jwt { challenge { ... } }`, or a `StatusPages` handler for the 401.

## Authorize the operations

Override `checkRequest` in `A2AServer` to authorize every operation in one place.
It runs for every operation, including the streaming, subscribe, cancel, list, and push notification operations,
before the operation validates its request and does anything.
It is called after the check of a shutdown, and after the version check of the transport.

`checkRequest` receives only the method and the call context, not the request.
To authorize only some operations, or to decide by the content of a request, override the
[protocol methods](index.md#protocol-methods) instead, for example, `onCancelTask`, and call `super` in them.

* Call `super.checkRequest` to keep the check of the required extensions.
* Throw `A2AUnauthenticatedException` when there is no user, for example, if the route is not wrapped in `authenticate`.
* Throw `A2APermissionDeniedException` when the user may not call the method.

<!--- INCLUDE
import ai.koog.a2a.exceptions.A2APermissionDeniedException
import ai.koog.a2a.exceptions.A2AUnauthenticatedException
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.tasks.TaskStorage
import ai.koog.a2a.transport.A2AMethod
import ai.koog.a2a.transport.ServerCallContext
import ai.koog.a2a.transport.StateKey

data class AuthenticatedUser(val id: String, val permissions: Set<String>)

val UserKey = StateKey<AuthenticatedUser>("authenticated_user")
-->
```kotlin
class AuthorizedA2AServer(
    agentExecutor: AgentExecutor,
    agentCard: AgentCard,
    taskStorage: TaskStorage,
) : A2AServer(agentExecutor = agentExecutor, agentCard = agentCard, taskStorage = taskStorage) {
    override suspend fun checkRequest(method: A2AMethod, ctx: ServerCallContext) {
        super.checkRequest(method, ctx) // Keeps the required extensions check

        val user = ctx.getFromStateOrNull(UserKey)
            ?: throw A2AUnauthenticatedException("Authentication required")
        if (method.value !in user.permissions) {
            throw A2APermissionDeniedException("Insufficient permissions for ${method.value}")
        }
    }
}
```
<!--- KNIT example-agent-to-agent-security-02.kt -->

This also restricts the [extended agent card](index.md#extended-agent-card): by default, everyone who can call
the server gets it, so allow `GetExtendedAgentCard` only to the users that may read it.

### Authentication errors

The A2A specification defines no error for authentication and authorization, so the SDK uses the codes of
the a2a-go SDK.
Like every other A2A error, these errors are sent as a JSON-RPC error with HTTP status 200.
For the full list of codes, see [Errors](../errors.md).

| Exception                      | Code     | When                                    |
|--------------------------------|----------|-----------------------------------------|
| `A2AUnauthenticatedException`  | `-31401` | The credentials are missing or invalid. |
| `A2APermissionDeniedException` | `-31403` | The user may not call the operation.    |

To answer with HTTP 401 and a challenge instead, authenticate in the HTTP layer as described above.

## Hide the data of other users

Do not use the errors above for a task or a push notification config of another user:
the specification forbids revealing that a resource exists.
Scope the [`TaskStorage`](storage.md#scope-the-data) by the user in the call context state,
so that the tasks of other users are reported as not found.

## Read the user in the agent

The agent reads the user that you passed through the call context from `RequestContext.callContext`:

<!--- INCLUDE
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.transport.StateKey

data class AuthenticatedUser(val id: String, val permissions: Set<String>)

val UserKey = StateKey<AuthenticatedUser>("authenticated_user")
-->
```kotlin
class PersonalAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        // Retrieve the authenticated user from the context
        val user = context.callContext.getFromState(UserKey)

        // Use the user information for the personalized behavior of the agent
        eventProcessor.sendMessage(
            eventProcessor.agentMessage(
                parts = listOf(TextPart("Hello ${user.id}, how can I help you today?")),
                taskId = null,
            )
        )
    }
}
```
<!--- KNIT example-agent-to-agent-security-03.kt -->
