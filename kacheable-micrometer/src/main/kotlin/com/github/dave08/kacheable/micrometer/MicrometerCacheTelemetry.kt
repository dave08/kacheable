package com.github.dave08.kacheable.micrometer

import com.github.dave08.kacheable.*
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.LongTaskTimer
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.Timer
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Records Kacheable metrics in a Micrometer registry.
 *
 * Configure one adapter per registry and keep cache names and concurrency group names bounded.
 * Entry keys, values, and diagnostic correlation IDs are never metric tags.
 *
 * [latencySlo] supplies the histogram boundaries for operation and loader durations only.
 * An empty list skips those explicit buckets. Registry distribution filters still apply.
 */
class MicrometerCacheTelemetry @JvmOverloads constructor(
    private val meterRegistry: MeterRegistry,
    latencySlo: List<Duration> = defaultLatencySlo,
) {
    private val latencySlo = latencySlo.toTypedArray().also { boundaries ->
        require(boundaries.all { !it.isNegative && !it.isZero }) {
            "Cache latency objectives must be positive durations."
        }
    }
    private val clock = meterRegistry.config().clock()
    private val operations = ConcurrentHashMap<CacheOperationDescriptor, OperationMeters>()
    private val maintenance = ConcurrentHashMap<MaintenanceSeries, MaintenanceMeters>()

    /** Install this binding when recording metrics alone. */
    val binding: ObservationBinding = ObservationBinding(Scope(null))

    /** Wrap a tracing backend's root once. Its binding still controls context propagation. */
    fun wrap(delegate: Observer): Observer = Scope(delegate)

    private fun seriesFor(operation: CacheOperationDescriptor): OperationMeters {
        // Both spellings export the same label and must share a single active gauge.
        val key = if (operation.loadConcurrencyGroup == "none") operation.copy(loadConcurrencyGroup = null) else operation
        return operations.meter(key) {
            OperationMeters(
                Tags.of(
                    "cache", key.cacheName,
                    "storage", key.storage.metricValue(),
                    "concurrency_group", key.loadConcurrencyGroup ?: "none",
                ),
            )
        }
    }

    private fun recordMaintenance(event: CacheEvent.Maintenance) = recordMaintenance(
        event.cacheName, event.storage, event.operation, event.result, event.durationNanos, event.affectedEntries,
    )

    private fun recordMaintenance(
        cacheName: String,
        storage: CacheStorageKind,
        operation: CacheMaintenanceOperation,
        result: CacheMaintenanceResult,
        durationNanos: Long,
        affectedEntries: Long? = null,
    ) {
        val key = MaintenanceSeries(cacheName, storage, operation, result)
        val meters = maintenance.meter(key) {
            val tags = Tags.of(
                "cache", cacheName,
                "storage", storage.metricValue(),
                "operation", operation.metricValue(),
                "result", result.metricValue(),
            )
            MaintenanceMeters(tags, timed(MAINTENANCE_TOTAL, MAINTENANCE_DURATION, tags))
        }
        meters.elapsed.record(durationNanos)
        affectedEntries?.let { meters.affectedEntries.increment(it.toDouble()) }
    }

    private inner class Scope(
        private val delegate: Observer?,
        private val meters: OperationMeters? = null,
        private val descriptor: SpanDescriptor? = null,
    ) : Observer {
        private val activity = when (descriptor) {
            is CacheStep.Load -> meters?.activeLoad(descriptor.trigger, descriptor.execution)
            is CacheStep.Wait -> meters?.activeWait(descriptor.reason, descriptor.role)
            else -> null
        }
        private val started = if (descriptor == null || descriptor is CacheStep.Background) 0L else clock.monotonicTime()
        private val sample = activity?.timer?.start()
        private var decision: CacheOutcome? = null
        private var incomplete = false
        @Volatile private var redisWait: RedisWait? = null

        init {
            activity?.count?.incrementAndGet()
        }

        override suspend fun <T> span(descriptor: SpanDescriptor, block: SpanBody<T>): T {
            if (delegate != null) return delegate.span(descriptor) { child ->
                withSpanMetrics(descriptor, child, block)
            }
            // A detached worker does not inherit the binding for nested cache calls.
            if (descriptor is CacheStep.Background && currentCoroutineContext().isActive) return withContext(binding) {
                withSpanMetrics(descriptor, null, block)
            }
            return withSpanMetrics(descriptor, null, block)
        }

        override fun <T> blockingSpan(descriptor: SpanDescriptor, block: (Observer) -> T): T {
            if (delegate == null) return withSpanMetrics(descriptor, null, block)
            return delegate.blockingSpan(descriptor) { child -> withSpanMetrics(descriptor, child, block) }
        }

        // Keep the suspension point here so delegating span() needs no extra continuation.
        private suspend fun <T> withSpanMetrics(descriptor: SpanDescriptor, child: Observer?, block: SpanBody<T>): T =
            withSpanMetrics(descriptor, child, body = { block(it) })

        private inline fun <T> withSpanMetrics(descriptor: SpanDescriptor, child: Observer?, body: (Observer) -> T): T {
            val scope = safely {
                // Detached steps share only the family's meters. Each scope owns its own timing.
                val series = if (descriptor is CacheOperationDescriptor) seriesFor(descriptor) else meters
                Scope(child, series, descriptor)
            } ?: return body(child ?: binding.observer)

            val result = try {
                body(scope)
            } catch (failure: Throwable) {
                safely { scope.finish(failure) }
                throw failure
            }
            safely { scope.finish(null, skipped = result is Boolean && !result) }
            return result
        }

        override fun event(event: Event) {
            safely { record(event) }
            delegate?.event(event)
        }

        private fun record(event: Event) {
            when (event) {
                is CacheOutcome -> if (descriptor is CacheOperationDescriptor) decision = event
                LoadIncomplete -> if (descriptor is CacheStep.Load) incomplete = true
                is CacheEvent.Maintenance -> recordMaintenance(event)
                is CacheEvent.WaitStarted -> if (event.reason == CacheWaitReason.RedisSingleFlight) {
                    startRedisWait(meters?.activeWait(event.reason, event.role) ?: return)
                }
                is CacheEvent.WaitCompleted -> if (event.reason == CacheWaitReason.RedisSingleFlight) {
                    endRedisWait()
                    meters?.recordWait(event.reason, event.role, event.durationNanos)
                }
                is CacheEvent.ReadCompleted -> meters?.recordRead(event.attempt, event.result, event.durationNanos)
                is CacheEvent.WriteCompleted -> meters?.recordWrite(event.result, event.durationNanos)
                is CacheEvent.PartitionConflict -> meters?.onPartitionConflict(event)
                is CacheEvent.ResilienceFailure -> meters?.onResilienceFailure(event)
            }
        }

        @Synchronized
        private fun startRedisWait(activity: ActivityMetrics) {
            val wait = redisWait ?: RedisWait(activity).also { redisWait = it }
            wait.references++
            wait.metrics.count.incrementAndGet()
        }

        @Synchronized
        private fun endRedisWait(all: Boolean = false) {
            // A joiner can finish as a leader. Always retire its original gauge.
            val wait = redisWait ?: return
            val completed = if (all) wait.references else 1
            wait.metrics.count.addAndGet(-completed.toLong())
            wait.references -= completed
            if (wait.references == 0) {
                redisWait = null
                wait.sample.stop()
            }
        }

        private fun finish(failure: Throwable?, skipped: Boolean = false) {
            activity?.count?.decrementAndGet()
            sample?.stop()
            if (redisWait != null) endRedisWait(all = true)
            fun elapsed() = (clock.monotonicTime() - started).coerceAtLeast(0L)
            when (val step = descriptor) {
                null, is CacheStep.Background -> Unit
                is CacheOperationDescriptor -> meters?.recordOperation(decision.completedWith(failure) ?: return, elapsed())
                is CacheStep.Load -> meters?.recordLoad(step.trigger, step.execution, step.result(failure, incomplete), elapsed())
                is CacheStep.Wait -> meters?.recordWait(step.reason, step.role, elapsed())
                is CacheStep.Maintenance -> {
                    val duration = elapsed()
                    val result = when {
                        failure != null -> CacheMaintenanceResult.Failed
                        skipped -> CacheMaintenanceResult.Skipped
                        else -> CacheMaintenanceResult.Success
                    }
                    recordMaintenance(step.cacheName, step.storage, step.operation, result, duration)
                    step.additionalNames.forEach { name ->
                        recordMaintenance(name, step.storage, step.operation, result, duration)
                    }
                }
            }
        }
    }

    private inner class OperationMeters(private val tags: Tags) {
        private val operations = ConcurrentHashMap<CacheOutcome, CountedTimer>()
        private val reads = ConcurrentHashMap<Int, CountedTimer>()
        private val writes = ConcurrentHashMap<CacheWriteResult, CountedTimer>()
        private val waits = ConcurrentHashMap<Int, CountedTimer>()
        private val loads = ConcurrentHashMap<Int, CountedTimer>()
        private val activeWaits = ConcurrentHashMap<Int, ActivityMetrics>()
        private val activeLoads = ConcurrentHashMap<Int, ActivityMetrics>()
        private val partitionConflicts = ConcurrentHashMap<PartitionSeries, Counter>()
        private val resilienceFailures = ConcurrentHashMap<Int, Counter>()

        private fun waitTags(reason: CacheWaitReason, role: CacheLoadRole): Tags =
            tags.and("reason", reason.metricValue(), "role", role.metricValue())

        private fun loadTags(trigger: CacheLoadTrigger, execution: CacheExecution): Tags =
            tags.and("trigger", trigger.metricValue(), "execution", execution.metricValue())

        fun recordOperation(result: CacheOutcome, duration: Long) {
            operations.meter(result) {
                timed(
                    OPERATIONS_TOTAL, OPERATION_DURATION, tags.and("result", result.metricValue()),
                    recordLatencySlo = true,
                )
            }.record(duration)
        }

        fun recordRead(attempt: CacheReadAttempt, result: CacheReadResult, durationNanos: Long) {
            val key = attempt.ordinal * CacheReadResult.entries.size + result.ordinal
            reads.meter(key) {
                timed(
                    STORAGE_READS_TOTAL,
                    STORAGE_READ_DURATION,
                    tags.and("attempt", attempt.metricValue(), "result", result.metricValue()),
                )
            }.record(durationNanos)
        }

        fun activeWait(reason: CacheWaitReason, role: CacheLoadRole): ActivityMetrics =
            activeWaits.meter(waitKey(reason, role)) {
                activity(LOAD_WAIT_OBSERVATION_AGE, LOAD_WAITS_ACTIVE, waitTags(reason, role))
            }

        fun recordWait(reason: CacheWaitReason, role: CacheLoadRole, durationNanos: Long) {
            waits.meter(waitKey(reason, role)) {
                timed(LOAD_WAITS_TOTAL, LOAD_WAIT_DURATION, waitTags(reason, role))
            }.record(durationNanos)
        }

        fun activeLoad(trigger: CacheLoadTrigger, execution: CacheExecution): ActivityMetrics =
            activeLoads.meter(loadKey(trigger, execution)) {
                activity(LOAD_OBSERVATION_AGE, LOADS_ACTIVE, loadTags(trigger, execution))
            }

        fun recordLoad(trigger: CacheLoadTrigger, execution: CacheExecution, result: CacheLoadResult, durationNanos: Long) {
            val key = loadKey(trigger, execution)
            loads.meter(key * CacheLoadResult.entries.size + result.ordinal) {
                timed(
                    LOADS_TOTAL, LOAD_DURATION,
                    loadTags(trigger, execution).and("result", result.metricValue()),
                    recordLatencySlo = true,
                )
            }.record(durationNanos)
        }

        fun recordWrite(result: CacheWriteResult, durationNanos: Long) {
            writes.meter(result) {
                timed(STORAGE_WRITES_TOTAL, STORAGE_WRITE_DURATION, tags.and("result", result.metricValue()))
            }.record(durationNanos)
        }

        fun onPartitionConflict(event: CacheEvent.PartitionConflict) {
            val key = PartitionSeries(event.attempt, event.willRetry)
            partitionConflicts.meter(key) {
                val seriesTags = tags.and("attempt", event.attempt.toString(), "will_retry", event.willRetry.toString())
                counter(PARTITION_CONFLICTS_TOTAL, seriesTags)
            }.increment()
        }

        fun onResilienceFailure(event: CacheEvent.ResilienceFailure) {
            val key = event.stage.ordinal * CacheResilienceResult.entries.size + event.result.ordinal
            resilienceFailures.meter(key) {
                val seriesTags = tags.and("stage", event.stage.metricValue(), "result", event.result.metricValue())
                counter(RESILIENCE_FAILURES_TOTAL, seriesTags)
            }.increment()
        }
    }

    private fun counter(name: String, tags: Tags): Counter = meterRegistry.counter(name, tags)

    private fun timed(countName: String, durationName: String, tags: Tags, recordLatencySlo: Boolean = false): CountedTimer {
        val timer = Timer.builder(durationName).tags(tags)
        if (recordLatencySlo && latencySlo.isNotEmpty()) timer.serviceLevelObjectives(*latencySlo)
        return CountedTimer(counter(countName, tags), timer.register(meterRegistry))
    }

    private fun activity(ageName: String, countName: String, tags: Tags): ActivityMetrics {
        val timer = LongTaskTimer.builder(ageName)
            .tags(tags)
            .description("Active stage age, including the full interval of a segmented Redis wait")
            .register(meterRegistry)
        val count = AtomicLong()
        Gauge.builder(countName, count) { it.toDouble() }.tags(tags).register(meterRegistry)
        return ActivityMetrics(timer, count)
    }

    private inner class MaintenanceMeters(tags: Tags, val elapsed: CountedTimer) {
        val affectedEntries by lazy { counter(MAINTENANCE_AFFECTED_ENTRIES, tags) }
    }
}

private inline fun <T> safely(action: () -> T): T? = try {
    action()
} catch (failure: Throwable) {
    if (failure is VirtualMachineError || failure is ThreadDeath || failure is LinkageError) throw failure
    null
}

private data class PartitionSeries(val attempt: Int, val willRetry: Boolean)

private data class MaintenanceSeries(
    val cacheName: String,
    val storage: CacheStorageKind,
    val operation: CacheMaintenanceOperation,
    val result: CacheMaintenanceResult,
)

private class CountedTimer(private val counter: Counter, private val timer: Timer) {
    fun record(durationNanos: Long) {
        counter.increment()
        timer.record(durationNanos, TimeUnit.NANOSECONDS)
    }
}

private class RedisWait(val metrics: ActivityMetrics) {
    val sample = metrics.timer.start()
    var references = 0
}

private class ActivityMetrics(val timer: LongTaskTimer, val count: AtomicLong)

private inline fun <K : Any, V : Any> ConcurrentHashMap<K, V>.meter(key: K, crossinline create: () -> V): V =
    this[key] ?: computeIfAbsent(key) { create() }

private fun waitKey(reason: CacheWaitReason, role: CacheLoadRole): Int =
    reason.ordinal * CacheLoadRole.entries.size + role.ordinal

private fun loadKey(trigger: CacheLoadTrigger, execution: CacheExecution): Int =
    trigger.ordinal * CacheExecution.entries.size + execution.ordinal

private val metricCaseBoundary = Regex("([a-z])([A-Z])")

private fun Enum<*>.metricValue(): String = name.replace(metricCaseBoundary, "$1_$2").lowercase()

private val defaultLatencySlo = listOf(
    Duration.ofSeconds(1),
    Duration.ofSeconds(3),
    Duration.ofSeconds(5),
    Duration.ofSeconds(10),
)

internal const val OPERATIONS_TOTAL = "kacheable.cache.operations"
internal const val OPERATION_DURATION = "kacheable.cache.operation"
internal const val LOADS_TOTAL = "kacheable.cache.loads"
internal const val LOAD_DURATION = "kacheable.cache.load"
internal const val LOAD_OBSERVATION_AGE = "kacheable.cache.load.observation.age"
internal const val LOADS_ACTIVE = "kacheable.cache.loads.active"
internal const val LOAD_WAITS_TOTAL = "kacheable.cache.load.waits"
internal const val LOAD_WAIT_DURATION = "kacheable.cache.load.wait"
internal const val LOAD_WAIT_OBSERVATION_AGE = "kacheable.cache.load.wait.observation.age"
internal const val LOAD_WAITS_ACTIVE = "kacheable.cache.load.waits.active"
internal const val STORAGE_READS_TOTAL = "kacheable.cache.storage.reads"
internal const val STORAGE_READ_DURATION = "kacheable.cache.storage.read"
internal const val STORAGE_WRITES_TOTAL = "kacheable.cache.storage.writes"
internal const val STORAGE_WRITE_DURATION = "kacheable.cache.storage.write"
internal const val PARTITION_CONFLICTS_TOTAL = "kacheable.cache.partition.conflicts"
internal const val MAINTENANCE_TOTAL = "kacheable.cache.maintenance"
internal const val MAINTENANCE_DURATION = "kacheable.cache.maintenance.operation"
internal const val MAINTENANCE_AFFECTED_ENTRIES = "kacheable.cache.maintenance.affected.entries"
internal const val RESILIENCE_FAILURES_TOTAL = "kacheable.cache.resilience.failures"
