package ai.koog.a2a.server.notifications

import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskEvent
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.server.tasks.TaskStorage
import ai.koog.a2a.transport.ServerCallContext
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Sends a push notification for every persisted task event to every push notification config of its task.
 *
 * Each task with pending events has a router, which takes all of them at once, reads the task's configs once for that
 * batch, and appends its events in enqueue order to every config's queue; each config with pending events has a worker
 * that sends them in order, so a slow webhook delays neither the other configs of its task nor other tasks. Configs are
 * read when the router reaches a batch: a config missing then drops its pending events (one deleted after the task's
 * last event still gets them), and a new one may get events persisted before it was created.
 *
 * In [PushDeliveryConfig.Resync] mode the router's queue is bounded too, so it stays small while the config storage is
 * slow or stalled: on overflow, its events are replaced by a marker that resyncs every config of the task.
 */
internal class PushNotificationDispatcher(
    private val scope: CoroutineScope,
    private val configStorage: PushNotificationConfigStorage,
    private val taskStorage: TaskStorage,
    private val sender: PushNotificationSender,
    private val delivery: PushDeliveryConfig,
) {
    private companion object {
        private val logger = KotlinLogging.logger {}
    }

    /**
     * An entry of a task's router queue.
     */
    private sealed interface Routed

    /**
     * A persisted event with the call context of the turn that published it.
     */
    private class Persisted(val event: TaskEvent, val callContext: ServerCallContext) : Routed

    /**
     * Replaces the events dropped when the router queue overflowed: resyncs every config of the task with the current
     * task, read with [callContext], the call context of the last dropped event.
     */
    private class ResyncAll(val callContext: ServerCallContext) : Routed

    /**
     * The pending events of one config of a task.
     */
    private class ConfigQueue(var config: TaskPushNotificationConfig) {
        val events = ArrayDeque<TaskEvent>()

        /**
         * Set on a resync: the call context to read the current task with, which is sent before [events].
         */
        var resyncContext: ServerCallContext? = null

        fun clear() {
            events.clear()
            resyncContext = null
        }

        fun resync(callContext: ServerCallContext) {
            events.clear()
            resyncContext = callContext
        }
    }

    /**
     * The next push of a worker: [event], or the current task read with [resyncContext].
     */
    private class Push(
        val config: TaskPushNotificationConfig,
        val event: TaskEvent?,
        val resyncContext: ServerCallContext?,
    )

    /**
     * A leaf lock: held only for map and queue operations, never while suspending on anything else.
     */
    private val lock = Mutex()

    /**
     * Events waiting for their router, by task id. A key exists if and only if the router of that task runs.
     */
    private val taskQueues = mutableMapOf<String, ArrayDeque<Routed>>()

    /**
     * Queues by task id and config id. A config's entry exists if and only if its worker runs, and a task's entry
     * only while it has one.
     */
    private val configQueues = mutableMapOf<String, MutableMap<String?, ConfigQueue>>()

    /**
     * The number of running routers and workers, updated under [lock] with every change of the maps, for [awaitIdle].
     */
    private val workers = MutableStateFlow(0)

    /**
     * The capacity of [PushDeliveryConfig.Resync], or `null` for [PushDeliveryConfig.Unbounded].
     */
    private val capacity: Int? = (delivery as? PushDeliveryConfig.Resync)?.capacity

    /**
     * Queues [event] of [taskId], starting a router if the task has none. Waits only for the leaf lock and isn't
     * cancellable, so a persisted event is never lost here; only an overflow in Resync mode replaces it.
     */
    suspend fun enqueue(taskId: String, event: TaskEvent, callContext: ServerCallContext): Unit =
        withContext(NonCancellable) {
            val persisted = Persisted(event, callContext)
            val newQueue = lock.withLock {
                val queue = taskQueues[taskId]

                if (queue == null) {
                    ArrayDeque<Routed>(listOf(persisted)).also {
                        taskQueues[taskId] = it
                        workers.value += 1
                    }
                } else {
                    // A resync marker, if any, is the first entry: it is never added behind an event.
                    val events = if (queue.firstOrNull() is ResyncAll) queue.size - 1 else queue.size
                    if (capacity != null && events >= capacity) {
                        logger.warn {
                            "Push notification router queue for taskId='$taskId' is full; " +
                                "dropping its events and sending the current task to every config instead"
                        }
                        // The same deque, not a new one: the router holds it.
                        queue.clear()
                        queue.addLast(ResyncAll(callContext))
                    } else {
                        queue.addLast(persisted)
                    }
                    null
                }
            }

            if (newQueue != null) start { route(taskId, newQueue) }
        }

    /**
     * Suspends until no router or worker runs, also waiting for events queued meanwhile.
     */
    suspend fun awaitIdle() {
        workers.first { it == 0 }
    }

    private fun start(block: suspend () -> Unit) {
        // ATOMIC: the job runs even if the scope is already cancelled, so its finally removes its queue.
        @OptIn(DelicateCoroutinesApi::class)
        scope.launch(start = CoroutineStart.ATOMIC) { block() }
    }

    private suspend fun route(taskId: String, queue: ArrayDeque<Routed>) {
        try {
            while (true) {
                currentCoroutineContext().ensureActive()

                /*
                 * The emptiness check and the removal of the key are atomic, so a concurrent enqueue either lands in
                 * this queue or starts a new router.
                 */
                val batch = lock.withLock {
                    if (queue.isEmpty()) {
                        taskQueues -= taskId
                        workers.value -= 1
                        null
                    } else {
                        queue.toList().also { queue.clear() }
                    }
                } ?: return

                val configs = try {
                    configStorage.getAll(taskId)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    logger.warn(e) {
                        "Failed to load push notification configs for taskId='$taskId'; " +
                            "dropping ${batch.size} pending notifications"
                    }
                    continue
                }

                lock.withLock { append(taskId, batch, configs) }
                    .forEach { (configId, newQueue) -> start { deliver(taskId, configId, newQueue) } }
            }
        } finally {
            // Drops the queue if the router was cancelled; once removed, the key may belong to a new router.
            withContext(NonCancellable) {
                lock.withLock {
                    if (taskQueues[taskId] === queue) {
                        taskQueues -= taskId
                        workers.value -= 1
                    }
                }
            }
        }
    }

    /**
     * Appends [batch] in order to the queue of every config in [configs], and drops the pending events of the task's
     * other configs. Returns the queues created, whose workers must be started. Called under [lock].
     */
    private fun append(
        taskId: String,
        batch: List<Routed>,
        configs: List<TaskPushNotificationConfig>,
    ): List<Pair<String?, ConfigQueue>> {
        val configIds = configs.mapTo(HashSet()) { it.id }
        configQueues[taskId]?.forEach { (configId, queue) -> if (configId !in configIds) queue.clear() }

        return configs.mapNotNull { config ->
            val queues = configQueues.getOrPut(taskId) { mutableMapOf() }
            val existing = queues[config.id]
            val queue = existing ?: ConfigQueue(config).also {
                queues[config.id] = it
                workers.value += 1
            }
            queue.config = config

            batch.forEach { routed ->
                when (routed) {
                    is ResyncAll -> queue.resync(routed.callContext)

                    is Persisted -> if (capacity != null && queue.events.size >= capacity) {
                        logger.warn {
                            "Push notification queue for taskId='$taskId' configId='${config.id}' is full; " +
                                "dropping its events and sending the current task instead"
                        }
                        queue.resync(routed.callContext)
                    } else {
                        queue.events.addLast(routed.event)
                    }
                }
            }

            if (existing == null) config.id to queue else null
        }
    }

    private suspend fun deliver(taskId: String, configId: String?, queue: ConfigQueue) {
        try {
            while (true) {
                currentCoroutineContext().ensureActive()

                // Atomic with the removal of the key, as in route.
                val push = lock.withLock {
                    val resyncContext = queue.resyncContext
                    queue.resyncContext = null
                    val event = if (resyncContext == null) queue.events.removeFirstOrNull() else null

                    if (resyncContext == null && event == null) {
                        removeConfigQueue(taskId, configId)
                        null
                    } else {
                        Push(queue.config, event, resyncContext)
                    }
                } ?: return

                val event = push.event ?: push.resyncContext?.let { currentTask(taskId, it) } ?: continue
                send(taskId, push.config, event)
            }
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    if (configQueues[taskId]?.get(configId) === queue) removeConfigQueue(taskId, configId)
                }
            }
        }
    }

    /**
     * Removes the queue of the config [configId] of the task [taskId]. Called under [lock].
     */
    private fun removeConfigQueue(taskId: String, configId: String?) {
        val queues = configQueues.getValue(taskId)
        queues -= configId
        if (queues.isEmpty()) configQueues -= taskId
        workers.value -= 1
    }

    /**
     * Reads the task to resync a config after an overflow, or returns `null` if that fails.
     */
    private suspend fun currentTask(taskId: String, callContext: ServerCallContext): Task? {
        val task = try {
            taskStorage.get(GetTaskRequest(id = taskId, tenant = callContext.tenant), callContext)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            logger.warn(e) { "Failed to read taskId='$taskId' to resync its push notifications" }
            return null
        }

        if (task == null) logger.warn { "Task taskId='$taskId' not found to resync its push notifications" }
        return task
    }

    private suspend fun send(taskId: String, config: TaskPushNotificationConfig, event: TaskEvent) {
        try {
            sender.send(config, event)
        } catch (e: Exception) {
            // A CancellationException not caused by our own cancellation is a failure of the sender.
            if (e is CancellationException) currentCoroutineContext().ensureActive()
            logger.warn(e) { "Failed to send push notification for taskId='$taskId' configId='${config.id}'" }
        }
    }
}
