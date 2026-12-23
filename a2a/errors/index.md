# Errors

Beta

This feature is part of a beta module (`1.5.0-beta`). The API may change in future releases. See [module versioning](../../module-versioning/) for details.

The A2A server and client report protocol errors with the same set of exceptions. The server turns an exception into an error response that carries a code, a message, and details, and the client turns the response back into the same type of exception. This page lists the error codes and describes how the server and the client handle errors.

## Error codes

All errors are subclasses of the sealed class [`A2AException`](api:a2a-core::ai.koog.a2a.exceptions.A2AException). The codes are constants of [`A2AErrorCodes`](api:a2a-core::ai.koog.a2a.exceptions.A2AErrorCodes).

| Code     | Exception                                    | When                                                                                                                                                                       |
| -------- | -------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `-32700` | `A2AParseException`                          | The request body is not valid JSON.                                                                                                                                        |
| `-32600` | `A2AInvalidRequestException`                 | The JSON is not a valid JSON-RPC request. For example, the request has no `id`, or is a batch.                                                                             |
| `-32601` | `A2AMethodNotFoundException`                 | The method does not exist.                                                                                                                                                 |
| `-32602` | `A2AInvalidParamsException`                  | The parameters are invalid. For example, a message with no parts, a negative `historyLength`, a `pageSize` out of range, or a blank webhook URL.                           |
| `-32603` | `A2AInternalErrorException`                  | An unexpected error, a [slow client stream](../server/streaming/#evict), or a [shutdown](../server/shutdown/).                                                             |
| `-32001` | `A2ATaskNotFoundException`                   | The task does not exist, or is not visible to the caller.                                                                                                                  |
| `-32002` | `A2ATaskNotCancelableException`              | The task is already in a terminal state, or ends in a terminal state other than canceled.                                                                                  |
| `-32003` | `A2APushNotificationNotSupportedException`   | [Push notifications](../server/push-notifications/#enable-push-notifications) are not enabled.                                                                             |
| `-32004` | `A2AUnsupportedOperationException`           | The operation is not supported. For example, streaming is not declared in the card, or the task to continue is already terminal.                                           |
| `-32005` | `A2AContentTypeNotSupportedException`        | The agent does not support a media type of the message. The agent throws it, see [Failures](../server/agent-executor/#failures).                                           |
| `-32006` | `A2AInvalidAgentResponseException`           | The agent sent an invalid event, or no event at all for a new task.                                                                                                        |
| `-32007` | `A2AExtendedAgentCardNotConfiguredException` | The card declares an extended card, but the server has none.                                                                                                               |
| `-32008` | `A2AExtensionSupportRequiredException`       | The client did not activate an extension that the card marks as required. See [Extensions](../server/transport/#extensions).                                               |
| `-32009` | `A2AVersionNotSupportedException`            | The `A2A-Version` of the request is not supported, or the header is missing, even if the method is unknown. See [HTTP transport](../server/transport/#json-rpc-transport). |
| `-31401` | `A2AUnauthenticatedException`                | The credentials are missing or invalid. See [Security](../server/security/#authentication-errors).                                                                         |
| `-31403` | `A2APermissionDeniedException`               | The user may not call the operation. See [Security](../server/security/#authentication-errors).                                                                            |

The A2A specification does not define the last two codes. The SDK uses the codes of the a2a-go SDK. A code that the client does not know becomes `A2AUnknownException`, which keeps the `errorCode` of the response.

## Error details

An error has a message and a list of `details`, which are structured entries that are sent along with it. For every error with an A2A-specific code, the first entry is an [`ErrorInfo`](api:a2a-core::ai.koog.a2a.exceptions.ErrorInfo) with the domain `a2a-protocol.org`, and the reason that is the name of the error in upper case, for example, `TASK_NOT_FOUND`. If the `details` of an exception that the server sends already contain this entry, for example, with metadata, or because the exception was received from another agent, the server moves it to the front instead of adding another one.

`A2AException.reason` does not read the details. It is derived from the error code of the exception, so it is `null` for the standard JSON-RPC codes, such as `-32603`.

The server adds the following reasons to internal errors (`-32603`). They exist only as `ErrorInfo` entries in `details`, with the `taskId` in their metadata, so `A2AException.reason` is `null` for them. Match the reason of the entry as a string:

| Reason               | When                                                                                                                              |
| -------------------- | --------------------------------------------------------------------------------------------------------------------------------- |
| `SLOW_CONSUMER`      | The client did not read a stream fast enough, and the server ended it. See [Slow clients](../server/streaming/#slow-clients).     |
| `STREAM_INTERRUPTED` | The storage failed to write an event of the task, so its streams ended. The client should resync with GetTask or SubscribeToTask. |
| `SERVER_SHUTDOWN`    | The server is shutting down or is shut down. See [Shutdown](../server/shutdown/).                                                 |

For an example that matches these reasons on the client, see [Recover from an ended stream](../client/calls/#recover-from-an-ended-stream).

## How the server reports errors

The server transport turns every exception into an error response:

- An `A2AException` keeps its code, message, and details.
- Any other exception becomes an internal error (`-32603`) with the fixed message "Internal error". The server logs the exception, and never sends its message to the client, so that no internal details leak.
- The JSON-RPC transport sends every error as a JSON-RPC error object, with HTTP status 200. The exceptions to this are the authentication errors that Ktor answers itself with HTTP 401 before A2A runs.
- An error that happens before a stream starts is a regular JSON response, not a stream. An error after the first event of a stream is the last event of the stream.

You can throw an `A2AException` from your own code, and the client gets it with the same code:

- From the `execute` of the agent, before it sends the first event, to reject a request. See [Failures](../server/agent-executor/#failures). After the first event, any exception fails the task.
- From `checkRequest`, to reject an operation, see [Security](../server/security/).
- From `validatePushNotificationConfig`, to reject a webhook config, see [Validate the configs](../server/push-notifications/#validate-the-configs).
- From `customizeCallContext` of the route, see [Call context](../server/transport/#call-context).

## How the client reports errors

A client call throws one of two types:

- `A2AException` for a protocol error that the server returned. The client restores the concrete subclass from the error code, so you can catch, for example, `A2ATaskNotFoundException`. The details are in `details`. The client also throws it, before it sends any request, when the call needs a capability that the agent card does not declare: `A2AUnsupportedOperationException` for streaming and the extended card, and `A2APushNotificationNotSupportedException` for push notification configs.
- [`A2AClientException`](api:a2a-core::ai.koog.a2a.exceptions.A2AClientException) for every other failure: a network failure, a timeout, an unexpected HTTP status, or a malformed response. The original failure is its `cause`.

Cancellation is never wrapped: a `CancellationException` reaches the caller as it is. For the operations of the client, see [Calls and streaming](../client/calls/).

```
suspend fun findTask(client: A2AClient, taskId: String): Task? = try {
    client.getTask(GetTaskRequest(id = taskId))
} catch (e: A2ATaskNotFoundException) {
    // The task does not exist, or is not visible to this client
    null
} catch (e: A2AException) {
    // Any other error that the server returned
    println("The server rejected the request: ${e.errorCode} ${e.message}")
    throw e
} catch (e: A2AClientException) {
    // The call itself failed
    println("The call failed: ${e.message}")
    throw e
}
```

A stream can end without an error before the task is terminal. A stream that the network cut off also ends as if the server had ended it. If you depend on the outcome of a task, check its last state with GetTask. See [Responses and streaming](../server/streaming/), and [Recover from an ended stream](../client/calls/#recover-from-an-ended-stream).
