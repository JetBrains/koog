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
 * Each task with pending events has a router, which takes the events in enqueue order, reads the task's configs from
 * [configStorage] for each, and appends the event to the queue of every config. Each config with pending events has
 * its own worker, which sends them in order. So every config receives the events of its task in order, and a slow
 * config delays neither the other configs of its task nor other tasks.
 *
 * A config missing from the configs read for an event loses its pending events, but a send already running finishes.
 * Events queued for a config deleted after the task's last event are still sent, and a new config may get events
 * persisted before it was created. A config that falls behind is handled as [delivery] says.
 *
 * Exceptions from [sender] and from storage reads are logged and skipped, without retries. Queued events are dropped when
 * [scope] is cancelled.
 *
 * @param scope The scope the routers and the workers run in.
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
     * A persisted event with the call context of the turn that published it.
     */
    private class Persisted(val event: TaskEvent, val callContext: ServerCallContext)

    /**
     * The pending events of one config of a task.
     */
    private class ConfigQueue(var config: TaskPushNotificationConfig) {
        val events = ArrayDeque<TaskEvent>()

        /**
         * Set when the queue has overflowed: the call context to read the current task with, which is sent before
         * [events].
         */
        var resyncContext: ServerCallContext? = null

        fun clear() {
            events.clear()
            resyncContext = null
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
    private val taskQueues = mutableMapOf<String, ArrayDeque<Persisted>>()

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
     * Queues [event] of the task [taskId], published with [callContext], starting a router if the task has none. Waits
     * only for the leaf lock, and isn't interrupted by cancellation, so an event that has been persisted is never lost
     * here.
     */
    suspend fun enqueue(taskId: String, event: TaskEvent, callContext: ServerCallContext): Unit =
        withContext(NonCancellable) {
            val persisted = Persisted(event, callContext)
            val newQueue = lock.withLock {
                val queue = taskQueues[taskId]

                if (queue == null) {
                    ArrayDeque(listOf(persisted)).also {
                        taskQueues[taskId] = it
                        workers.value += 1
                    }
                } else {
                    queue.addLast(persisted)
                    null
                }
            }

            if (newQueue != null) start { route(taskId, newQueue) }
        }

    /**
     * Returns the number of running routers and workers.
     */
    internal fun activeWorkers(): Int = workers.value

    /**
     * Suspends until no router or worker runs: every queued event has been sent to every config (or failed). Events
     * queued meanwhile are waited for as well, so this may not return while events keep coming.
     */
    suspend fun awaitIdle() {
        workers.first { it == 0 }
    }

    private fun start(block: suspend () -> Unit) {
        // ATOMIC: the job runs even if the scope is already cancelled, so its finally removes its queue.
        @OptIn(DelicateCoroutinesApi::class)
        scope.launch(start = CoroutineStart.ATOMIC) { block() }
    }

    private suspend fun route(taskId: String, queue: ArrayDeque<Persisted>) {
        try {
            while (true) {
                currentCoroutineContext().ensureActive()

                /*
                 * The emptiness check and the removal of the key are atomic, so a concurrent enqueue either lands in
                 * this queue or starts a new router.
                 */
                val persisted = lock.withLock {
                    queue.removeFirstOrNull() ?: run {
                        taskQueues -= taskId
                        workers.value -= 1
                        null
                    }
                } ?: return

                val configs = try {
                    configStorage.getAll(taskId)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    logger.warn(e) { "Failed to load push notification configs for taskId='$taskId'" }
                    continue
                }

                lock.withLock { append(taskId, persisted, configs) }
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
     * Appends [persisted] to the queue of every config in [configs], and drops the pending events of the task's other
     * configs. Returns the queues created, whose workers must be started. Called under [lock].
     */
    private fun append(
        taskId: String,
        persisted: Persisted,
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

            val capacity = (delivery as? PushDeliveryConfig.Resync)?.capacity
            if (capacity != null && queue.events.size >= capacity) {
                logger.warn {
                    "Push notification queue for taskId='$taskId' configId='${config.id}' is full; " +
                        "dropping its events and sending the current task instead"
                }
                queue.events.clear()
                queue.resyncContext = persisted.callContext
            } else {
                queue.events.addLast(persisted.event)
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
     * Reads the task [taskId] with [callContext] to resync a config whose queue overflowed, or returns `null` if
     * that fails.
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
