package com.github.dave08.kacheable.micrometer

import com.github.dave08.kacheable.CacheExecution
import com.github.dave08.kacheable.CacheLoadResult
import com.github.dave08.kacheable.CacheLoadRole
import com.github.dave08.kacheable.CacheLoadTrigger
import com.github.dave08.kacheable.CacheMaintenanceEvent
import com.github.dave08.kacheable.CacheMaintenanceOperation
import com.github.dave08.kacheable.CacheMaintenanceResult
import com.github.dave08.kacheable.CacheObservation
import com.github.dave08.kacheable.CacheOperation
import com.github.dave08.kacheable.CacheOperationResult
import com.github.dave08.kacheable.CacheReadAttempt
import com.github.dave08.kacheable.CacheReadResult
import com.github.dave08.kacheable.CacheResilienceObservation
import com.github.dave08.kacheable.CacheResilienceResult
import com.github.dave08.kacheable.CacheResilienceStage
import com.github.dave08.kacheable.CacheStorageKind
import com.github.dave08.kacheable.CacheTelemetry
import com.github.dave08.kacheable.CacheWaitReason
import com.github.dave08.kacheable.CacheWriteResult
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
) : CacheTelemetry {
    private val latencySlo = latencySlo.toTypedArray().also { boundaries ->
        require(boundaries.all { !it.isNegative && !it.isZero }) {
            "Cache latency objectives must be positive durations."
        }
    }
    private val operations = ConcurrentHashMap<OperationSeries, OperationMeters>()
    private val maintenance = ConcurrentHashMap<MaintenanceSeries, MaintenanceMeters>()

    override fun begin(operation: CacheOperation): CacheObservation {
        val key = OperationSeries(operation.cacheName, operation.storage, operation.loadConcurrencyGroup ?: "none")
        return Observation(operations.meter(key) {
            OperationMeters(
                Tags.of(
                    "cache", key.cacheName,
                    "storage", key.storage.metricValue(),
                    "concurrency_group", key.concurrencyGroup,
                ),
            )
        })
    }

    override fun maintenance(event: CacheMaintenanceEvent) {
        val key = MaintenanceSeries(event.cacheName, event.storage, event.operation, event.result)
        val meters = maintenance.meter(key) {
            val tags = Tags.of(
                "cache", event.cacheName,
                "storage", event.storage.metricValue(),
                "operation", event.operation.metricValue(),
                "result", event.result.metricValue(),
            )
            MaintenanceMeters(tags, timed(MAINTENANCE_TOTAL, MAINTENANCE_DURATION, tags))
        }
        meters.elapsed.record(event.durationNanos)
        event.affectedEntries?.let { affected ->
            meters.affectedEntries.increment(affected.toDouble())
        }
    }

    private inner class Observation(private val meters: OperationMeters) : CacheResilienceObservation {
        // A start callback has no token. Track exact reference counts and time each
        // observation's busy interval until its last matching stage finishes.
        private var loads: MutableMap<Int, ActiveObservation>? = null
        private var waits: MutableMap<CacheWaitReason, ActiveObservation>? = null

        override fun storageRead(attempt: CacheReadAttempt, result: CacheReadResult, durationNanos: Long) {
            val key = attempt.ordinal * CacheReadResult.entries.size + result.ordinal
            meters.reads.meter(key) {
                timed(
                    STORAGE_READS_TOTAL,
                    STORAGE_READ_DURATION,
                    meters.tags.and("attempt", attempt.metricValue(), "result", result.metricValue()),
                )
            }.record(durationNanos)
        }

        override fun loadWait(reason: CacheWaitReason, role: CacheLoadRole, durationNanos: Long) {
            // A Redis joiner can end as a leader. End the activity recorded for the start role.
            synchronized(this) { waits?.let { endActivity(it, reason) } }
            meters.waits.meter(waitKey(reason, role)) {
                timed(LOAD_WAITS_TOTAL, LOAD_WAIT_DURATION, meters.waitTags(reason, role))
            }.record(durationNanos)
        }

        override fun loadWaitStarted(reason: CacheWaitReason, role: CacheLoadRole) {
            synchronized(this) {
                val activities = waits ?: mutableMapOf<CacheWaitReason, ActiveObservation>().also { waits = it }
                startActivity(activities, reason) {
                    meters.activeWaits.meter(waitKey(reason, role)) {
                        activity(LOAD_WAIT_OBSERVATION_AGE, LOAD_WAITS_ACTIVE, meters.waitTags(reason, role))
                    }
                }
            }
        }

        override fun loaderCompleted(
            trigger: CacheLoadTrigger, execution: CacheExecution, result: CacheLoadResult, durationNanos: Long,
        ) {
            val key = loadKey(trigger, execution)
            synchronized(this) { loads?.let { endActivity(it, key) } }
            meters.loads.meter(key * CacheLoadResult.entries.size + result.ordinal) {
                timed(
                    LOADS_TOTAL, LOAD_DURATION,
                    meters.loadTags(trigger, execution).and("result", result.metricValue()),
                    recordLatencySlo = true,
                )
            }.record(durationNanos)
        }

        override fun loaderStarted(trigger: CacheLoadTrigger, execution: CacheExecution) {
            synchronized(this) {
                val key = loadKey(trigger, execution)
                val activities = loads ?: mutableMapOf<Int, ActiveObservation>().also { loads = it }
                startActivity(activities, key) {
                    meters.activeLoads.meter(key) {
                        activity(LOAD_OBSERVATION_AGE, LOADS_ACTIVE, meters.loadTags(trigger, execution))
                    }
                }
            }
        }

        override fun storageWrite(result: CacheWriteResult, durationNanos: Long) {
            meters.writes.meter(result) {
                timed(STORAGE_WRITES_TOTAL, STORAGE_WRITE_DURATION, meters.tags.and("result", result.metricValue()))
            }.record(durationNanos)
        }

        override fun partitionConflict(attempt: Int, willRetry: Boolean) {
            val key = PartitionSeries(attempt, willRetry)
            meters.partitionConflicts.meter(key) {
                counter(PARTITION_CONFLICTS_TOTAL, meters.tags.and("attempt", attempt.toString(), "will_retry", willRetry.toString()))
            }.increment()
        }

        override fun resilienceFailure(stage: CacheResilienceStage, result: CacheResilienceResult) {
            val key = stage.ordinal * CacheResilienceResult.entries.size + result.ordinal
            meters.resilienceFailures.meter(key) {
                counter(RESILIENCE_FAILURES_TOTAL, meters.tags.and("stage", stage.metricValue(), "result", result.metricValue()))
            }.increment()
        }

        override fun complete(result: CacheOperationResult, durationNanos: Long) {
            // A detached loader can finish after the caller. Its own callbacks close its activity.
            meters.operations.meter(result) {
                timed(
                    OPERATIONS_TOTAL, OPERATION_DURATION, meters.tags.and("result", result.metricValue()),
                    recordLatencySlo = true,
                )
            }.record(durationNanos)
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
            .description("Busy observation age; an upper bound for overlapping stage ages")
            .register(meterRegistry)
        val count = AtomicLong()
        Gauge.builder(countName, count) { it.toDouble() }.tags(tags).register(meterRegistry)
        return ActivityMetrics(timer, count)
    }

    private inner class MaintenanceMeters(tags: Tags, val elapsed: CountedTimer) {
        val affectedEntries by lazy { counter(MAINTENANCE_AFFECTED_ENTRIES, tags) }
    }
}

private class OperationMeters(val tags: Tags) {
    val operations = ConcurrentHashMap<CacheOperationResult, CountedTimer>()
    val reads = ConcurrentHashMap<Int, CountedTimer>()
    val writes = ConcurrentHashMap<CacheWriteResult, CountedTimer>()
    val waits = ConcurrentHashMap<Int, CountedTimer>()
    val loads = ConcurrentHashMap<Int, CountedTimer>()
    val activeWaits = ConcurrentHashMap<Int, ActivityMetrics>()
    val activeLoads = ConcurrentHashMap<Int, ActivityMetrics>()
    val partitionConflicts = ConcurrentHashMap<PartitionSeries, Counter>()
    val resilienceFailures = ConcurrentHashMap<Int, Counter>()

    fun waitTags(reason: CacheWaitReason, role: CacheLoadRole): Tags =
        tags.and("reason", reason.metricValue(), "role", role.metricValue())

    fun loadTags(trigger: CacheLoadTrigger, execution: CacheExecution): Tags =
        tags.and("trigger", trigger.metricValue(), "execution", execution.metricValue())
}

private data class OperationSeries(val cacheName: String, val storage: CacheStorageKind, val concurrencyGroup: String)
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

private class ActiveObservation(
    val metrics: ActivityMetrics,
    val sample: LongTaskTimer.Sample,
    var references: Int = 0,
)

private class ActivityMetrics(val timer: LongTaskTimer, val count: AtomicLong)

private inline fun <K> startActivity(
    activities: MutableMap<K, ActiveObservation>, key: K, create: () -> ActivityMetrics,
) {
    val activity = activities.getOrPut(key) {
        val metrics = create()
        ActiveObservation(metrics, metrics.timer.start())
    }
    activity.references++
    activity.metrics.count.incrementAndGet()
}

private fun <K> endActivity(activities: MutableMap<K, ActiveObservation>, key: K) {
    val activity = activities[key] ?: return
    activity.metrics.count.decrementAndGet()
    if (--activity.references == 0) {
        activities.remove(key)
        activity.sample.stop()
    }
}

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
