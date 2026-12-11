package ai.koog.a2a.server

import ai.koog.a2a.model.CancelTaskRequest
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.server.turn.sendStatusUpdate
import ai.koog.a2a.server.turn.sendTask
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay

private fun TurnEventProcessor.textMessage(text: String, taskId: String? = this.taskId) =
    agentMessage(listOf(TextPart(text)), taskId = taskId)

private suspend fun TurnEventProcessor.sendStatusText(state: TaskState, text: String) =
    sendStatusUpdate(state, textMessage(text))

private suspend fun sayHello(
    context: RequestContext<SendMessageRequest>,
    eventProcessor: TurnEventProcessor,
) {
    eventProcessor.sendMessage(eventProcessor.textMessage("Hello World", taskId = null))
}

private suspend fun doTask(
    context: RequestContext<SendMessageRequest>,
    eventProcessor: TurnEventProcessor,
) {
    eventProcessor.sendTask()
    eventProcessor.sendStatusText(TaskState.TASK_STATE_WORKING, "Working on task")
    eventProcessor.sendStatusText(TaskState.TASK_STATE_COMPLETED, "Task completed")
}

private suspend fun doCancelableTask(
    context: RequestContext<SendMessageRequest>,
    eventProcessor: TurnEventProcessor,
) {
    eventProcessor.sendTask()
}

private suspend fun doLongRunningTask(
    context: RequestContext<SendMessageRequest>,
    eventProcessor: TurnEventProcessor,
) {
    eventProcessor.sendTask()

    // Simulate long-running task
    repeat(4) {
        delay(200)

        eventProcessor.sendStatusText(TaskState.TASK_STATE_WORKING, "Still working $it")
    }

    // Complete the task, same as the Python test server does
    eventProcessor.sendStatusText(TaskState.TASK_STATE_COMPLETED, "Task completed")
}

/**
 * Creates a task and leaves it waiting for input; the turn ends.
 */
private suspend fun doInputRequiredTask(
    context: RequestContext<SendMessageRequest>,
    eventProcessor: TurnEventProcessor,
) {
    eventProcessor.sendTask()
    eventProcessor.sendStatusText(TaskState.TASK_STATE_INPUT_REQUIRED, "Please provide input")
}

class TestAgentExecutor : AgentExecutor {
    override suspend fun execute(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor) {
        val userMessage = context.params.message
        val userInput = userMessage.parts.filterIsInstance<TextPart>()
            .joinToString(" ") { it.text }
            .lowercase()

        when (userInput) {
            "hello world" -> sayHello(context, eventProcessor)

            "do task" -> doTask(context, eventProcessor)

            "do cancelable task" -> doCancelableTask(context, eventProcessor)

            "do long-running task" -> doLongRunningTask(context, eventProcessor)

            "do input-required task" -> doInputRequiredTask(context, eventProcessor)

            // A status update without a Task first is rejected by the server.
            "do invalid task" -> eventProcessor.sendStatusText(TaskState.TASK_STATE_WORKING, "Working")

            // Follow-up to a task waiting for input: completes it.
            "provide input" -> eventProcessor.sendStatusText(TaskState.TASK_STATE_COMPLETED, "Input received")

            else -> eventProcessor.sendMessage(
                eventProcessor.textMessage("Sorry, I don't understand you", taskId = null)
            )
        }
    }

    override suspend fun cancel(
        context: RequestContext<CancelTaskRequest>,
        eventProcessor: TurnEventProcessor,
        agentJob: Deferred<Unit>?
    ) {
        agentJob?.cancelAndJoin()

        eventProcessor.sendStatusText(TaskState.TASK_STATE_CANCELED, "Task canceled")
    }
}
