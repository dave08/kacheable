package com.github.dave08.kacheable.micrometer

import com.github.dave08.kacheable.*
import com.github.dave08.kacheable.CacheEvent.ResilienceFailure
import com.github.dave08.kacheable.CacheEvent.WaitCompleted
import com.github.dave08.kacheable.CacheEvent.WaitStarted
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.testSuite
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.MockClock
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.simple.SimpleConfig
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

private fun operation(name: String) = CacheOperationDescriptor(name, CacheStorageKind.String)
private val miss = CacheStep.Load(CacheLoadTrigger.Miss, CacheExecution.Foreground)
private val refresh = CacheStep.Load(CacheLoadTrigger.Refresh, CacheExecution.Background)
private val admission = CacheStep.Wait(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader)

val MicrometerCacheTelemetrySpec by testSuite {
    test("overlapping children retain independent clocks after the caller returns") {
        val clock = MockClock()
        val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
        val root = MicrometerCacheTelemetry(meters).binding.observer
        val parent = root.span(operation("refresh")) {
            it.event(CacheOutcome.Stale)
            it
        }
        parent.span(CacheStep.Background(CacheLoadTrigger.Refresh)) { background ->
            coroutineScope {
                val release = CompletableDeferred<Unit>()
                val first = launch(start = CoroutineStart.UNDISPATCHED) {
                    background.span(refresh) {
                        release.await()
                        it.event(LoadIncomplete)
                    }
                }
                clock.addSeconds(2)
                background.span(refresh) {
                    background.span(admission) {
                        meters.assertGauge(LOADS_ACTIVE, 2.0)
                        meters.assertGauge(LOAD_WAITS_ACTIVE, 1.0)
                        clock.addSeconds(1)
                        release.complete(Unit)
                        first.join()
                    }
                    meters.assertGauge(LOADS_ACTIVE, 1.0)
                    meters.assertGauge(LOAD_WAITS_ACTIVE, 0.0)
                    meters.assertInFlight(LOAD_OBSERVATION_AGE, active = 1, oldestSeconds = 1.0)
                    clock.addSeconds(3)
                }
            }
        }
        meters.assertGauge(LOADS_ACTIVE, 0.0)
        assertEquals(3.0, meters.get(LOAD_DURATION).tag("result", "failure").timer().totalTime(TimeUnit.SECONDS))
        assertEquals(4.0, meters.get(LOAD_DURATION).tag("result", "success").timer().totalTime(TimeUnit.SECONDS))
        assertEquals(1.0, meters.get(LOAD_WAIT_DURATION).timer().totalTime(TimeUnit.SECONDS))
        assertEquals(1.0, meters.get(OPERATIONS_TOTAL).counters().sumOf { it.count() })
    }

    test("a successful operation without an outcome still retires active stages") {
        val meters = SimpleMeterRegistry()
        val root = MicrometerCacheTelemetry(meters).binding.observer
        root.span(operation("unknown")) { call ->
            call.span(miss) {}
            call.span(admission) {}
        }
        meters.assertGauge(LOADS_ACTIVE, 0.0)
        meters.assertGauge(LOAD_WAITS_ACTIVE, 0.0)
        assertTrue(meters.find(OPERATIONS_TOTAL).meters().isEmpty())
        assertEquals(1.0, meters.get(LOADS_TOTAL).counter().count())
        assertEquals(1.0, meters.get(LOAD_WAITS_TOTAL).counter().count())
    }

    test("completed storage events preserve outcome labels and elapsed time") {
        val meters = SimpleMeterRegistry()
        val root = MicrometerCacheTelemetry(meters).binding.observer
        root.span(operation("batch")) { call ->
            call.event(CacheEvent.ReadCompleted(CacheReadAttempt.Hot, CacheReadResult.Conflict, 10))
            call.event(CacheEvent.ReadCompleted(CacheReadAttempt.Hot, CacheReadResult.Absent, 20))
            call.event(CacheEvent.WriteCompleted(CacheWriteResult.Skipped, 0))
            call.event(CacheEvent.WriteCompleted(CacheWriteResult.Failed, 40))
            call.event(CacheOutcome.Loaded)
        }
        for ((result, nanos) in listOf("conflict" to 10.0, "absent" to 20.0)) {
            assertEquals(1.0, meters.get(STORAGE_READS_TOTAL).tag("result", result).counter().count())
            assertEquals(nanos, meters.get(STORAGE_READ_DURATION).tag("result", result).timer().totalTime(TimeUnit.NANOSECONDS))
        }
        for ((result, nanos) in listOf("skipped" to 0.0, "failed" to 40.0)) {
            assertEquals(1.0, meters.get(STORAGE_WRITES_TOTAL).tag("result", result).counter().count())
            assertEquals(nanos, meters.get(STORAGE_WRITE_DURATION).tag("result", result).timer().totalTime(TimeUnit.NANOSECONDS))
        }
    }

    test("skipping publication before a write starts records zero storage time") {
        val meters = SimpleMeterRegistry()
        MicrometerCacheTelemetry(meters).binding.observer.blockingSpan(operation("policy")) {
            it.event(CacheEvent.WriteCompleted(CacheWriteResult.Skipped, 0L))
            it.event(CacheOutcome.Loaded)
        }
        val timer = meters.get(STORAGE_WRITE_DURATION).tag("result", "skipped").timer()
        assertEquals(1L, timer.count())
        assertEquals(0.0, timer.totalTime(TimeUnit.NANOSECONDS))
    }

    test("maintenance times every cache and distinguishes skipped and failed snapshots") {
        val clock = MockClock()
        val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
        val root = MicrometerCacheTelemetry(meters).binding.observer
        val step = CacheStep.Maintenance(
            "a", CacheStorageKind.String, CacheMaintenanceOperation.InvalidateEntry, additionalNames = listOf("b"),
        )
        root.blockingSpan(step) { clock.addSeconds(3) }
        for (name in listOf("a", "b")) {
            val timer = meters.get(MAINTENANCE_DURATION).tags("cache", name, "result", "success").timer()
            assertEquals(3.0, timer.totalTime(TimeUnit.SECONDS))
        }
        val flush = CacheStep.Maintenance("c", CacheStorageKind.HashMap, CacheMaintenanceOperation.SnapshotFlush)
        root.span(flush) { it.event(CacheMaintenanceResult.Skipped) }
        assertFailsWith<IllegalStateException> {
            root.span<Unit>(flush) {
                it.event(CacheMaintenanceResult.Skipped)
                error("failed flush")
            }
        }
        for (result in listOf("skipped", "failed")) {
            assertEquals(1.0, meters.get(MAINTENANCE_TOTAL).tags("cache", "c", "result", result).counter().count())
        }
        val restore = flush.copy(operation = CacheMaintenanceOperation.SnapshotRestore)
        root.span(restore) { it.event(CacheMaintenanceResult.Failed) }
        val failed = meters.get(MAINTENANCE_TOTAL).tags("operation", "snapshot_restore", "result", "failed")
        assertEquals(1.0, failed.counter().count())
        assertTrue(meters.find(OPERATIONS_TOTAL).meters().isEmpty())
    }

    test("overlapping maintenance scopes keep separate outcomes for the same descriptor") {
        val meters = SimpleMeterRegistry()
        val root = MicrometerCacheTelemetry(meters).binding.observer
        val step = CacheStep.Maintenance("shared", CacheStorageKind.HashMap, CacheMaintenanceOperation.SnapshotRestore)
        root.span(step) { outer ->
            outer.event(CacheMaintenanceResult.Skipped)
            root.blockingSpan(step) { it.event(CacheMaintenanceResult.Failed) }
        }
        for (result in listOf("skipped", "failed")) {
            assertEquals(1.0, meters.get(MAINTENANCE_TOTAL).tag("result", result).counter().count())
        }
    }

    test("the registry clock times operations across suspensions") {
        val clock = MockClock()
        val registry = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
        val root = MicrometerCacheTelemetry(registry).binding.observer
        root.span(operation("clock")) {
            clock.add(Duration.ofMillis(123))
            yield()
            it.event(CacheOutcome.Loaded)
        }
        val timer = registry.get(OPERATION_DURATION).tag("cache", "clock").timer()
        assertEquals(1L, timer.count())
        assertEquals(123.0, timer.totalTime(TimeUnit.MILLISECONDS))
    }

    test("a reusable binding preserves independent clocks and outcomes across nested operations") {
        val clock = MockClock()
        val registry = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
        val root = MicrometerCacheTelemetry(registry).binding.observer
        val descriptor = operation("overlap")
        root.span(descriptor) { outer ->
            clock.add(Duration.ofMillis(10))
            outer.span(descriptor) { inner ->
                assertNotSame(outer, inner)
                clock.add(Duration.ofMillis(5))
                inner.event(CacheOutcome.Loaded)
            }
            clock.add(Duration.ofMillis(1))
            outer.event(CacheOutcome.Loaded)
        }
        val timer = registry.get(OPERATION_DURATION).tag("cache", "overlap").timer()
        assertEquals(2L, timer.count())
        assertEquals(21.0, timer.totalTime(TimeUnit.MILLISECONDS))
    }

    test("decorating an observer records every operation and stage once for each registry") {
        val first = SimpleMeterRegistry()
        val second = SimpleMeterRegistry()
        val root = MicrometerCacheTelemetry(first).wrap(MicrometerCacheTelemetry(second).binding.observer)
        var runs = 0
        val value = root.span(operation("nested")) { call ->
            call.span(miss) { runs++ }
            call.event(CacheOutcome.Loaded)
            "loaded"
        }
        root.blockingSpan(operation("nested")) { call ->
            call.blockingSpan(admission) { runs++ }
            call.event(CacheOutcome.CachedValue)
        }
        assertEquals(2, runs)
        assertEquals("loaded", value)
        for (registry in listOf(first, second)) {
            assertEquals(2L, registry.get(OPERATION_DURATION).timers().sumOf { it.count() })
            assertEquals(1L, registry.get(LOAD_DURATION).timer().count())
            assertEquals(1L, registry.get(LOAD_WAIT_DURATION).timer().count())
        }
    }

    test("meter failures during start, events and completion preserve the other observer and the body") {
        val broken = SimpleMeterRegistry()
        var failures = 0
        broken.config().meterFilter(object : MeterFilter {
            override fun map(id: Meter.Id): Meter.Id {
                failures++
                error("registry failed")
            }
        })
        val working = SimpleMeterRegistry()
        val root = MicrometerCacheTelemetry(broken).wrap(MicrometerCacheTelemetry(working).binding.observer)
        val failure = IllegalStateException("original")
        var runs = 0
        val value = root.span(operation("success")) { call ->
            call.event(CacheEvent.ReadCompleted(CacheReadAttempt.Hot, CacheReadResult.Absent, 10))
            val result = call.span(miss) { runs++; "result" }
            call.event(CacheOutcome.Loaded)
            result
        }
        assertEquals("result", value)
        assertSame(failure, assertFailsWith<IllegalStateException> {
            root.blockingSpan<Unit>(operation("failure")) { runs++; throw failure }
        })
        assertTrue(failures >= 4)
        assertEquals(2, runs)
        assertEquals(1L, working.get(LOAD_DURATION).timer().count())
        assertEquals(1L, working.get(STORAGE_READ_DURATION).timer().count())
        assertEquals(1L, working.get(OPERATION_DURATION).tag("result", "loaded").timer().count())
        assertEquals(1L, working.get(OPERATION_DURATION).tag("result", "failed").timer().count())
    }

    test("tracks active loads and waits until their matching children end") {
        val meters = SimpleMeterRegistry()
        val root = MicrometerCacheTelemetry(meters).binding.observer
        root.span(CacheOperationDescriptor("home-group-cache", CacheStorageKind.HashMap, "home-probes")) { call ->
            call.span(refresh) {
                call.span(admission) {
                    meters.assertGauge(LOADS_ACTIVE, 1.0, "trigger" to "refresh", "execution" to "background")
                    meters.assertGauge(LOAD_WAITS_ACTIVE, 1.0, "reason" to "concurrency_limit", "role" to "leader")
                }
            }
            meters.assertGauge(LOADS_ACTIVE, 0.0, "trigger" to "refresh", "execution" to "background")
            meters.assertGauge(LOAD_WAITS_ACTIVE, 0.0, "reason" to "concurrency_limit", "role" to "leader")
        }
    }

    test("one observation keeps distinct load and wait activities independent across reuse") {
        val meters = SimpleMeterRegistry()
        val root = MicrometerCacheTelemetry(meters).binding.observer
        val partition = CacheStep.Wait(CacheWaitReason.PartitionCoordination, CacheLoadRole.Leader)
        root.span(operation("activity-slots")) { call ->
            call.span(miss) {
                call.span(admission) {
                    repeat(2) {
                        call.span(refresh) {
                            call.span(partition) {
                                meters.assertGauge(LOADS_ACTIVE, 1.0, "trigger" to "refresh")
                                meters.assertGauge(LOAD_WAITS_ACTIVE, 1.0, "reason" to "partition_coordination")
                                assertEquals(1, meters.get(LOAD_OBSERVATION_AGE).tag("trigger", "refresh").longTaskTimer().activeTasks())
                                assertEquals(1, meters.get(LOAD_WAIT_OBSERVATION_AGE).tag("reason", "partition_coordination").longTaskTimer().activeTasks())
                            }
                        }
                        meters.assertGauge(LOADS_ACTIVE, 0.0, "trigger" to "refresh")
                        meters.assertGauge(LOAD_WAITS_ACTIVE, 0.0, "reason" to "partition_coordination")
                        meters.assertGauge(LOADS_ACTIVE, 1.0, "trigger" to "miss")
                        meters.assertGauge(LOAD_WAITS_ACTIVE, 1.0, "reason" to "concurrency_limit")
                    }
                }
            }
        }
    }

    for ((step, age, active) in listOf(
        Triple(miss, LOAD_OBSERVATION_AGE, LOADS_ACTIVE),
        Triple(admission, LOAD_WAIT_OBSERVATION_AGE, LOAD_WAITS_ACTIVE),
    )) {
        test("$age tracks the oldest remaining stage after an overlapping operation completes") {
            val clock = MockClock()
            val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
            val root = MicrometerCacheTelemetry(meters).binding.observer
            val operation = operation("overlap")
            coroutineScope {
                val release = CompletableDeferred<Unit>()
                val older = launch(start = CoroutineStart.UNDISPATCHED) {
                    root.span(operation) { it.span(step) { release.await() } }
                }
                clock.addSeconds(3)
                root.span(operation) { call ->
                    call.span(step) {
                        clock.addSeconds(2)
                        meters.assertInFlight(age, active = 2, oldestSeconds = 5.0)
                        release.complete(Unit)
                        older.join()
                        meters.assertInFlight(age, active = 1, oldestSeconds = 2.0)
                        meters.assertGauge(active, 1.0)
                    }
                }
            }
            meters.assertInFlight(age, active = 0, oldestSeconds = 0.0)
            meters.assertGauge(active, 0.0)
        }
    }

    test("absent and explicit none concurrency groups share a gauge and timer") {
        val meters = SimpleMeterRegistry()
        val root = MicrometerCacheTelemetry(meters).binding.observer
        val ordinary = operation("group")
        root.span(ordinary) { first ->
            first.span(miss) {
                root.span(ordinary.copy(loadConcurrencyGroup = "none")) { second ->
                    second.span(miss) {
                        meters.assertGauge(LOADS_ACTIVE, 2.0, "concurrency_group" to "none")
                    }
                }
                meters.assertGauge(LOADS_ACTIVE, 1.0)
            }
        }
        meters.assertGauge(LOADS_ACTIVE, 0.0)
        assertEquals(2L, meters.get(LOAD_DURATION).timer().count())
    }

    test("interrupted Redis waits retire their activity without inventing a completed sample") {
        val meters = SimpleMeterRegistry()
        val root = MicrometerCacheTelemetry(meters).binding.observer
        assertFailsWith<CancellationException> {
            root.span<Unit>(operation("interrupted")) { call ->
                repeat(2) { call.event(WaitStarted(CacheWaitReason.RedisSingleFlight, CacheLoadRole.Joiner)) }
                meters.assertGauge(LOAD_WAITS_ACTIVE, 2.0)
                throw CancellationException("cancelled")
            }
        }
        meters.assertGauge(LOAD_WAITS_ACTIVE, 0.0)
        meters.assertInFlight(LOAD_WAIT_OBSERVATION_AGE, active = 0, oldestSeconds = 0.0)
        assertTrue(meters.find(LOAD_WAIT_DURATION).meters().isEmpty())
    }

    test("Redis wait role transition retires the starting Joiner activity") {
        val clock = MockClock()
        val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
        val root = MicrometerCacheTelemetry(meters).binding.observer
        root.span(operation("redis-fallback")) { call ->
            call.event(WaitStarted(CacheWaitReason.RedisSingleFlight, CacheLoadRole.Joiner))
            clock.addSeconds(7)
            meters.assertInFlight(LOAD_WAIT_OBSERVATION_AGE, active = 1, oldestSeconds = 7.0)
            call.event(WaitCompleted(CacheWaitReason.RedisSingleFlight, CacheLoadRole.Leader, 10))
            meters.assertInFlight(LOAD_WAIT_OBSERVATION_AGE, active = 0, oldestSeconds = 0.0)
            meters.assertGauge(LOAD_WAITS_ACTIVE, 0.0, "role" to "joiner")
        }
        assertEquals(1.0, meters.get(LOAD_WAITS_TOTAL).tag("role", "leader").counter().count())
        assertEquals(10.0, meters.get(LOAD_WAIT_DURATION).tag("role", "leader").timer().totalTime(TimeUnit.NANOSECONDS))
    }

    test("segmented Redis waits and timed poll children sharing a series close independently") {
        val clock = MockClock()
        val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
        val reason = CacheWaitReason.RedisSingleFlight
        val role = CacheLoadRole.Joiner
        MicrometerCacheTelemetry(meters).binding.observer.span(operation("redis")) { call ->
            call.event(WaitStarted(reason, role))
            clock.addSeconds(2)
            call.event(WaitStarted(reason, role))
            call.span(CacheStep.Wait(reason, role)) {
                clock.addSeconds(1)
                meters.assertGauge(LOAD_WAITS_ACTIVE, 3.0)
                call.event(WaitCompleted(reason, role, 1_000_000L))
                meters.assertGauge(LOAD_WAITS_ACTIVE, 2.0)
            }
            meters.assertInFlight(LOAD_WAIT_OBSERVATION_AGE, active = 1, oldestSeconds = 3.0)
            call.event(WaitCompleted(reason, role, 2_000_000L))
            meters.assertGauge(LOAD_WAITS_ACTIVE, 0.0)
            meters.assertInFlight(LOAD_WAIT_OBSERVATION_AGE, active = 0, oldestSeconds = 0.0)
        }
        assertEquals(3L, meters.get(LOAD_WAIT_DURATION).timer().count())
        assertEquals(1003.0, meters.get(LOAD_WAIT_DURATION).timer().totalTime(TimeUnit.MILLISECONDS))
    }

    test("partition conflicts distinguish retries from terminal conflicts") {
        val meters = SimpleMeterRegistry()
        MicrometerCacheTelemetry(meters).binding.observer.span(operation("partition")) { call ->
            call.event(CacheEvent.PartitionConflict(1, true))
            call.event(CacheEvent.PartitionConflict(2, false))
        }
        assertEquals(1.0, meters.get(PARTITION_CONFLICTS_TOTAL).tags("attempt", "1", "will_retry", "true").counter().count())
        assertEquals(1.0, meters.get(PARTITION_CONFLICTS_TOTAL).tags("attempt", "2", "will_retry", "false").counter().count())
    }

    for ((result, cause) in listOf(
        "cancelled" to CancellationException("cancelled"),
        "failure" to IllegalStateException("loader failed"),
        "timeout" to CacheLoadTimeoutException("timed out"),
    )) {
        test("loader $result completion clears active age and overrides a premature successful decision") {
            val clock = MockClock()
            val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
            val root = MicrometerCacheTelemetry(meters).binding.observer
            val caught = assertFailsWith<Throwable> {
                root.span<Unit>(operation("loader-end")) { call ->
                    call.event(CacheOutcome.Loaded)
                    try {
                        call.span<Unit>(miss) {
                            clock.addSeconds(9)
                            throw cause
                        }
                    } finally {
                        meters.assertInFlight(LOAD_OBSERVATION_AGE, active = 0, oldestSeconds = 0.0)
                        meters.assertGauge(LOADS_ACTIVE, 0.0)
                    }
                }
            }
            assertSame(cause, caught)
            assertEquals(9.0, meters.get(LOAD_DURATION).tag("result", result).timer().totalTime(TimeUnit.SECONDS))
            val outcome = if (cause is CancellationException) "cancelled" else "failed"
            assertEquals(1.0, meters.get(OPERATIONS_TOTAL).tag("result", outcome).counter().count())
        }
    }

    test("caller cancellation preserves detached background loader age until its own completion") {
        val clock = MockClock()
        val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
        val root = MicrometerCacheTelemetry(meters).binding.observer
        coroutineScope {
            val release = CompletableDeferred<Unit>()
            assertFailsWith<CancellationException> {
                root.span<Unit>(operation("background-loader")) { call ->
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        call.span(CacheStep.Background(CacheLoadTrigger.Refresh)) { worker ->
                            worker.span(refresh) { release.await() }
                        }
                    }
                    throw CancellationException("cancelled")
                }
            }
            clock.addSeconds(6)
            meters.assertInFlight(LOAD_OBSERVATION_AGE, active = 1, oldestSeconds = 6.0)
            release.complete(Unit)
        }
        meters.assertInFlight(LOAD_OBSERVATION_AGE, active = 0, oldestSeconds = 0.0)
    }

    test("an already cancelled worker still invokes its body once under the original cancellation") {
        val root = MicrometerCacheTelemetry(SimpleMeterRegistry()).binding.observer
        var runs = 0
        coroutineScope {
            val worker = launch {
                currentCoroutineContext().job.cancel()
                root.span(CacheStep.Background(CacheLoadTrigger.Refresh)) {
                    runs++
                    assertFalse(currentCoroutineContext().isActive)
                }
            }
            worker.join()
            assertTrue(worker.isCancelled)
        }
        assertEquals(1, runs)
    }

    test("late refresh uses the original binding for nested calls without a second caller outcome") {
        val meters = SimpleMeterRegistry()
        val binding = MicrometerCacheTelemetry(meters).binding
        val parent = binding.observer.span(operation("refresh")) {
            it.event(CacheOutcome.Stale)
            it
        }
        val other = MicrometerCacheTelemetry(SimpleMeterRegistry()).binding
        withContext(other) {
            parent.span(CacheStep.Background(CacheLoadTrigger.Refresh)) { child ->
                child.span(refresh) {
                    meters.assertGauge(LOADS_ACTIVE, 1.0)
                    val cache = Kacheable(InMemoryKacheableStore())
                    val key = cacheKey("nested", returns<String>(), exact())
                    cache.cache(key()) { "value" }
                }
            }
            assertSame(other, currentCoroutineContext()[ObservationBinding])
        }
        meters.assertGauge(LOADS_ACTIVE, 0.0, "cache" to "refresh")
        assertEquals(1.0, meters.get(LOADS_TOTAL).tag("execution", "background").counter().count())
        assertEquals(1.0, meters.get(OPERATIONS_TOTAL).tag("cache", "refresh").counter().count())
        assertEquals(1.0, meters.get(OPERATIONS_TOTAL).tag("cache", "nested").counter().count())
    }

    test("busy observation telemetry exports bounded labels without histogram buckets") {
        val clock = MockClock()
        val meters = PrometheusMeterRegistry(PrometheusConfig.DEFAULT, io.prometheus.metrics.model.registry.PrometheusRegistry(), clock)
        val root = MicrometerCacheTelemetry(meters).binding.observer
        val descriptor = operation("bounded-activity")
        repeat(20) { id ->
            root.span(descriptor) { call ->
                call.span(miss) { "private-$id" }
                call.span(admission) { clock.addSeconds(1) }
                call.event(CacheOutcome.Loaded)
            }
        }
        val exposition = root.span(descriptor) { call ->
            call.span(miss) {
                call.span(admission) {
                    clock.addSeconds(8)
                    meters.scrape()
                }
            }
        }
        assertContains(exposition, "kacheable_cache_load_observation_age_seconds_max{")
        assertContains(exposition, "kacheable_cache_load_wait_observation_age_seconds_max{")
        assertFalse(exposition.contains("private-"))
        assertFalse(exposition.lineSequence().any { "observation_age" in it && "_bucket" in it })
        assertEquals(2, meters.meters.count { it.id.name in setOf(LOAD_OBSERVATION_AGE, LOAD_WAIT_OBSERVATION_AGE) })
    }

    test("exports only the configured latency SLO buckets") {
        val clock = MockClock()
        val meters = PrometheusMeterRegistry(PrometheusConfig.DEFAULT, io.prometheus.metrics.model.registry.PrometheusRegistry(), clock)
        val root = MicrometerCacheTelemetry(meters).binding.observer
        root.span(CacheOperationDescriptor("home-group-cache", CacheStorageKind.HashMap, "home-probes")) { call ->
            call.span(refresh) { clock.addSeconds(2) }
            call.event(CacheOutcome.Loaded)
        }
        meters.assertSloBuckets(LOAD_DURATION)
        meters.assertSloBuckets(OPERATION_DURATION)
    }

    test("exports the existing metric names and enum labels for stored hits and misses") {
        val meters = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        withContext(MicrometerCacheTelemetry(meters).binding) {
            val cache = Kacheable(InMemoryKacheableStore())
            val key = cacheKey("example", returns<String>(), exact())

            assertEquals("value", cache.cache(key()) { "value" })
            assertEquals("value", cache.cache(key()) { error("Unexpected load on a hit") })

            val exported = meters.scrape()
            assertContains(exported, "kacheable_cache_operations_total{cache=\"example\",concurrency_group=\"none\",result=\"cached_value\",storage=\"string\"} 1.0")
            assertContains(exported, "kacheable_cache_storage_reads_total{attempt=\"hot\",cache=\"example\",concurrency_group=\"none\",result=\"present\",storage=\"string\"} 1.0")
            assertContains(exported, "kacheable_cache_operation_seconds_count{cache=\"example\",concurrency_group=\"none\",result=\"loaded\",storage=\"string\"} 1")
            assertEquals(1L, meters.get(STORAGE_WRITE_DURATION).timer().count())
        }
    }

    test("exports a real load deadline and clears the active gauge") {
        val meters = SimpleMeterRegistry()
        withContext(MicrometerCacheTelemetry(meters).binding) {
            val cache = Kacheable(
                InMemoryKacheableStore(),
                defaultResilience = CacheResilienceConfig(executionTimeout = 30.milliseconds),
            )
            val key = cacheKey("fresh", returns<String>(), exact(), storage = noStorage())

            assertFailsWith<CacheLoadTimeoutException> {
                cache.cache(key()) { awaitCancellation() }
            }

            assertEquals(1.0, meters.get(RESILIENCE_FAILURES_TOTAL).tags("stage", "execution", "result", "timeout").counter().count())
            assertEquals(1.0, meters.get(LOADS_TOTAL).tag("result", "timeout").counter().count())
            meters.assertGauge(LOADS_ACTIVE, 0.0)
        }
    }

    test("exports resilience failures independently of caller-visible operation results") {
        val meters = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val root = MicrometerCacheTelemetry(meters).binding.observer
        root.span(CacheOperationDescriptor("example", CacheStorageKind.HashMap, "shared")) {
            it.event(ResilienceFailure(CacheResilienceStage.Cleanup, CacheResilienceResult.Failure))
            it.event(CacheOutcome.Loaded)
        }

        val exported = meters.scrape()
        assertContains(exported, "kacheable_cache_resilience_failures_total{cache=\"example\",concurrency_group=\"shared\",result=\"failure\",stage=\"cleanup\",storage=\"hash_map\"} 1.0")
        assertEquals(1.0, meters.get(OPERATIONS_TOTAL).tag("result", "loaded").counter().count())
    }

    test("uses custom SLO buckets and allows omitting them") {
        for (slo in listOf(listOf(Duration.ofMillis(250)), emptyList())) {
            val meters = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
            val root = MicrometerCacheTelemetry(meters, latencySlo = slo).binding.observer
            root.span(operation("example")) { it.event(CacheOutcome.CachedValue) }

            meters.assertSloBuckets(OPERATION_DURATION, expected = if (slo.isEmpty()) 0 else 2)
            if (slo.isNotEmpty()) assertContains(meters.scrape(), "le=\"0.25\"")
        }
    }
}

private fun SimpleMeterRegistry.assertGauge(name: String, expected: Double, vararg tags: Pair<String, String>) {
    assertEquals(
        expected,
        get(name).tags(*tags.flatMap { listOf(it.first, it.second) }.toTypedArray()).gauge().value(),
        "Unexpected $name value",
    )
}

private fun PrometheusMeterRegistry.assertSloBuckets(metricName: String, expected: Int = 5) {
    val buckets = scrape().lineSequence()
        .filter { it.startsWith("${metricName.replace('.', '_')}_seconds_bucket{") }
        .toList()

    assertEquals(expected, buckets.size, "Unexpected SLO buckets for $metricName: $buckets")
}

private fun SimpleMeterRegistry.assertInFlight(name: String, active: Int, oldestSeconds: Double) {
    val timer = get(name).longTaskTimer()
    assertEquals(active, timer.activeTasks(), "Unexpected active count for $name")
    assertEquals(oldestSeconds, timer.max(TimeUnit.SECONDS), "Unexpected oldest active age for $name")
}
