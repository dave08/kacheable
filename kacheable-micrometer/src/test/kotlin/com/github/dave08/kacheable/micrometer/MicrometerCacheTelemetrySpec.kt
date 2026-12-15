package com.github.dave08.kacheable.micrometer

import com.github.dave08.kacheable.CacheExecution
import com.github.dave08.kacheable.CacheLoadResult
import com.github.dave08.kacheable.CacheLoadRole
import com.github.dave08.kacheable.CacheLoadTimeoutException
import com.github.dave08.kacheable.CacheLoadTrigger
import com.github.dave08.kacheable.CacheMaintenanceEvent
import com.github.dave08.kacheable.CacheMaintenanceOperation
import com.github.dave08.kacheable.CacheMaintenanceResult
import com.github.dave08.kacheable.CacheOperation
import com.github.dave08.kacheable.CacheOperationResult
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.CacheResilienceObservation
import com.github.dave08.kacheable.CacheResilienceResult
import com.github.dave08.kacheable.CacheResilienceStage
import com.github.dave08.kacheable.CacheStorageKind
import com.github.dave08.kacheable.CacheWaitReason
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.noStorage
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.testSuite
import io.micrometer.core.instrument.MockClock
import io.micrometer.core.instrument.simple.SimpleConfig
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.awaitCancellation
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val MicrometerCacheTelemetrySpec by testSuite {
    test("tracks active loads and waits until their matching completion events") {
        val meterRegistry = SimpleMeterRegistry()
        val observation = MicrometerCacheTelemetry(meterRegistry).begin(
            CacheOperation(
                cacheName = "home-group-cache",
                storage = CacheStorageKind.HashMap,
                loadConcurrencyGroup = "home-probes",
            )
        )

        observation.loaderStarted(CacheLoadTrigger.Miss, CacheExecution.Background)
        observation.loadWaitStarted(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader)

        meterRegistry.assertGauge(
            LOADS_ACTIVE,
            expected = 1.0,
            "trigger" to "miss",
            "execution" to "background",
        )
        meterRegistry.assertGauge(
            LOAD_WAITS_ACTIVE,
            expected = 1.0,
            "reason" to "concurrency_limit",
            "role" to "leader",
        )

        observation.loadWait(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader, durationNanos = 1)
        observation.loaderCompleted(
            trigger = CacheLoadTrigger.Miss,
            execution = CacheExecution.Background,
            result = CacheLoadResult.Success,
            durationNanos = 1,
        )

        meterRegistry.assertGauge(
            LOADS_ACTIVE,
            expected = 0.0,
            "trigger" to "miss",
            "execution" to "background",
        )
        meterRegistry.assertGauge(
            LOAD_WAITS_ACTIVE,
            expected = 0.0,
            "reason" to "concurrency_limit",
            "role" to "leader",
        )
    }

    test("oldest active loader age follows the remaining loader after the oldest completes") {
        val clock = MockClock()
        val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
        val telemetry = MicrometerCacheTelemetry(meters)
        val older = telemetry.begin(CacheOperation("overlapping-loads", CacheStorageKind.HashMap))
        val newer = telemetry.begin(CacheOperation("overlapping-loads", CacheStorageKind.HashMap))
        older.loaderStarted(CacheLoadTrigger.Miss, CacheExecution.Foreground)
        clock.addSeconds(3)
        newer.loaderStarted(CacheLoadTrigger.Miss, CacheExecution.Foreground)
        clock.addSeconds(2)

        meters.assertInFlight(LOAD_OBSERVATION_AGE, active = 2, oldestSeconds = 5.0)
        older.loaderCompleted(CacheLoadTrigger.Miss, CacheExecution.Foreground, CacheLoadResult.Success, 5)
        meters.assertInFlight(LOAD_OBSERVATION_AGE, active = 1, oldestSeconds = 2.0)
        meters.assertGauge(LOADS_ACTIVE, 1.0)
        newer.loaderCompleted(CacheLoadTrigger.Miss, CacheExecution.Foreground, CacheLoadResult.Success, 2)
        clock.addSeconds(10)
        meters.assertInFlight(LOAD_OBSERVATION_AGE, active = 0, oldestSeconds = 0.0)
        meters.assertGauge(LOADS_ACTIVE, 0.0)
    }

    test("concurrency wait age keeps the oldest remaining waiter rather than the completed duration") {
        val clock = MockClock()
        val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
        val telemetry = MicrometerCacheTelemetry(meters)
        val older = telemetry.begin(CacheOperation("overlapping-waits", CacheStorageKind.HashMap))
        val newer = telemetry.begin(CacheOperation("overlapping-waits", CacheStorageKind.HashMap))
        older.loadWaitStarted(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader)
        clock.addSeconds(4)
        newer.loadWaitStarted(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader)
        clock.addSeconds(1)
        meters.assertInFlight(LOAD_WAIT_OBSERVATION_AGE, active = 2, oldestSeconds = 5.0)
        older.loadWait(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader, 5)
        meters.assertInFlight(LOAD_WAIT_OBSERVATION_AGE, active = 1, oldestSeconds = 1.0)
        newer.loadWait(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader, 1)
        meters.assertInFlight(LOAD_WAIT_OBSERVATION_AGE, active = 0, oldestSeconds = 0.0)
    }

    test("Redis wait role transition retires the starting Joiner activity") {
        val clock = MockClock()
        val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
        val observation = MicrometerCacheTelemetry(meters).begin(CacheOperation("redis-fallback", CacheStorageKind.HashMap))
        observation.loadWaitStarted(CacheWaitReason.RedisSingleFlight, CacheLoadRole.Joiner)
        clock.addSeconds(7)
        meters.assertInFlight(LOAD_WAIT_OBSERVATION_AGE, active = 1, oldestSeconds = 7.0)
        observation.loadWait(CacheWaitReason.RedisSingleFlight, CacheLoadRole.Leader, 10)
        meters.assertInFlight(LOAD_WAIT_OBSERVATION_AGE, active = 0, oldestSeconds = 0.0)
        meters.assertGauge(LOAD_WAITS_ACTIVE, 0.0, "role" to "joiner")
        assertEquals(1.0, meters.get(LOAD_WAITS_TOTAL).tag("role", "leader").counter().count())
    }

    test("overlapping stages in one observation retain exact counts and conservative age until the last completion") {
        val clock = MockClock()
        val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
        val observation = MicrometerCacheTelemetry(meters).begin(CacheOperation("overlapping-stages", CacheStorageKind.HashMap))
        observation.loaderStarted(CacheLoadTrigger.Miss, CacheExecution.Background)
        observation.loadWaitStarted(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader)
        clock.addSeconds(5)
        observation.loaderStarted(CacheLoadTrigger.Miss, CacheExecution.Background)
        observation.loadWaitStarted(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader)
        clock.addSeconds(2)
        meters.assertGauge(LOADS_ACTIVE, 2.0)
        meters.assertGauge(LOAD_WAITS_ACTIVE, 2.0)
        observation.loaderCompleted(CacheLoadTrigger.Miss, CacheExecution.Background, CacheLoadResult.Success, 1)
        observation.loadWait(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader, 1)
        meters.assertGauge(LOADS_ACTIVE, 1.0)
        meters.assertGauge(LOAD_WAITS_ACTIVE, 1.0)
        // With no stage IDs, the busy interval safely overestimates the remaining
        // two-second stage rather than reporting a false zero or guessing its identity.
        meters.assertInFlight(LOAD_OBSERVATION_AGE, active = 1, oldestSeconds = 7.0)
        meters.assertInFlight(LOAD_WAIT_OBSERVATION_AGE, active = 1, oldestSeconds = 7.0)
        observation.loaderCompleted(CacheLoadTrigger.Miss, CacheExecution.Background, CacheLoadResult.Success, 1)
        observation.loadWait(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader, 1)
        // Extra completions cannot decrement another observation's series below zero.
        observation.loaderCompleted(CacheLoadTrigger.Miss, CacheExecution.Background, CacheLoadResult.Success, 1)
        observation.loadWait(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader, 1)
        meters.assertGauge(LOADS_ACTIVE, 0.0)
        meters.assertGauge(LOAD_WAITS_ACTIVE, 0.0)
        meters.assertInFlight(LOAD_OBSERVATION_AGE, active = 0, oldestSeconds = 0.0)
        meters.assertInFlight(LOAD_WAIT_OBSERVATION_AGE, active = 0, oldestSeconds = 0.0)
    }

    for (result in listOf(CacheLoadResult.Cancelled, CacheLoadResult.Failure, CacheLoadResult.Timeout)) {
        test("loader $result completion clears active age without waiting for operation completion") {
            val clock = MockClock()
            val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
            val observation = MicrometerCacheTelemetry(meters).begin(CacheOperation("loader-end", CacheStorageKind.HashMap))
            observation.loaderStarted(CacheLoadTrigger.Miss, CacheExecution.Foreground)
            clock.addSeconds(9)
            observation.loaderCompleted(CacheLoadTrigger.Miss, CacheExecution.Foreground, result, 1)
            meters.assertInFlight(LOAD_OBSERVATION_AGE, active = 0, oldestSeconds = 0.0)
        }
    }

    test("caller completion preserves detached background loader age until its own completion") {
        val clock = MockClock()
        val meters = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
        val observation = MicrometerCacheTelemetry(meters).begin(CacheOperation("background-loader", CacheStorageKind.HashMap))
        observation.loaderStarted(CacheLoadTrigger.Refresh, CacheExecution.Background)
        observation.complete(CacheOperationResult.Cancelled, 1)
        clock.addSeconds(6)
        meters.assertInFlight(LOAD_OBSERVATION_AGE, active = 1, oldestSeconds = 6.0)
        observation.loaderCompleted(CacheLoadTrigger.Refresh, CacheExecution.Background, CacheLoadResult.Success, 1)
        meters.assertInFlight(LOAD_OBSERVATION_AGE, active = 0, oldestSeconds = 0.0)
    }

    test("busy observation telemetry exports bounded labels without histogram buckets") {
        val clock = MockClock()
        val meters = PrometheusMeterRegistry(PrometheusConfig.DEFAULT, io.prometheus.metrics.model.registry.PrometheusRegistry(), clock)
        val telemetry = MicrometerCacheTelemetry(meters)
        repeat(20) { id ->
            val observation = telemetry.begin(CacheOperation("bounded-activity", CacheStorageKind.HashMap, correlationId = "private-$id"))
            observation.loaderStarted(CacheLoadTrigger.Miss, CacheExecution.Foreground)
            observation.loadWaitStarted(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader)
            clock.addSeconds(1)
            observation.loaderCompleted(CacheLoadTrigger.Miss, CacheExecution.Foreground, CacheLoadResult.Success, 1)
            observation.loadWait(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader, 1)
        }
        val observation = telemetry.begin(CacheOperation("bounded-activity", CacheStorageKind.HashMap))
        observation.loaderStarted(CacheLoadTrigger.Miss, CacheExecution.Foreground)
        observation.loadWaitStarted(CacheWaitReason.ConcurrencyLimit, CacheLoadRole.Leader)
        clock.addSeconds(8)
        val exposition = meters.scrape()
        assertContains(exposition, "kacheable_cache_load_observation_age_seconds_max{")
        assertContains(exposition, "kacheable_cache_load_wait_observation_age_seconds_max{")
        assertFalse(exposition.contains("private-"))
        assertFalse(exposition.lineSequence().any { "observation_age" in it && "_bucket" in it })
        assertEquals(2, meters.meters.count { it.id.name in setOf(LOAD_OBSERVATION_AGE, LOAD_WAIT_OBSERVATION_AGE) })
    }

    test("exports only the configured latency SLO buckets") {
        val meterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val observation = MicrometerCacheTelemetry(meterRegistry).begin(
            CacheOperation("home-group-cache", CacheStorageKind.HashMap, "home-probes")
        )

        observation.loaderStarted(CacheLoadTrigger.Miss, CacheExecution.Background)
        observation.loaderCompleted(
            trigger = CacheLoadTrigger.Miss,
            execution = CacheExecution.Background,
            result = CacheLoadResult.Success,
            durationNanos = 2.seconds.inWholeNanoseconds,
        )
        observation.complete(CacheOperationResult.Loaded, 2.seconds.inWholeNanoseconds)

        meterRegistry.assertSloBuckets(LOAD_DURATION)
        meterRegistry.assertSloBuckets(OPERATION_DURATION)
    }

    test("exports the existing metric names and enum labels for stored hits and misses") {
        val meters = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val cache = Kacheable(InMemoryKacheableStore(), telemetry = MicrometerCacheTelemetry(meters))
        val key = cacheKey("example", returns<String>(), exact())

        assertEquals("value", cache.cache(key()) { "value" })
        assertEquals("value", cache.cache(key()) { error("Unexpected load on a hit") })

        val exported = meters.scrape()
        assertContains(exported, "kacheable_cache_operations_total{cache=\"example\",concurrency_group=\"none\",result=\"cached_value\",storage=\"string\"} 1.0")
        assertContains(exported, "kacheable_cache_storage_reads_total{attempt=\"hot\",cache=\"example\",concurrency_group=\"none\",result=\"present\",storage=\"string\"} 1.0")
        assertContains(exported, "kacheable_cache_operation_seconds_count{cache=\"example\",concurrency_group=\"none\",result=\"loaded\",storage=\"string\"} 1")
        assertEquals(1L, meters.get(STORAGE_WRITE_DURATION).timer().count())
    }

    test("exports a real load deadline and clears the active gauge") {
        val meters = SimpleMeterRegistry()
        val cache = Kacheable(
            InMemoryKacheableStore(),
            telemetry = MicrometerCacheTelemetry(meters),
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

    test("exports resilience failures independently of caller-visible operation results") {
        val meters = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val observation = assertIs<CacheResilienceObservation>(
            MicrometerCacheTelemetry(meters).begin(CacheOperation("example", CacheStorageKind.HashMap, "shared")),
        )
        observation.resilienceFailure(CacheResilienceStage.Cleanup, CacheResilienceResult.Failure)
        observation.complete(CacheOperationResult.Loaded, 40)

        val exported = meters.scrape()
        assertContains(exported, "kacheable_cache_resilience_failures_total{cache=\"example\",concurrency_group=\"shared\",result=\"failure\",stage=\"cleanup\",storage=\"hash_map\"} 1.0")
        assertEquals(1.0, meters.get(OPERATIONS_TOTAL).tag("result", "loaded").counter().count())
    }

    test("uses custom SLO buckets and allows omitting them") {
        for (slo in listOf(listOf(Duration.ofMillis(250)), emptyList())) {
            val meters = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
            val observation = MicrometerCacheTelemetry(meters, latencySlo = slo)
                .begin(CacheOperation("example", CacheStorageKind.String))
            observation.complete(CacheOperationResult.CachedValue, 100)

            meters.assertSloBuckets(OPERATION_DURATION, expected = if (slo.isEmpty()) 0 else 2)
            if (slo.isNotEmpty()) assertContains(meters.scrape(), "le=\"0.25\"")
        }
    }

    test("records maintenance counts and affected entries for registered series") {
        val meters = SimpleMeterRegistry()
        val telemetry = MicrometerCacheTelemetry(meters)
        val operation = CacheMaintenanceEvent(
            cacheName = "example",
            storage = CacheStorageKind.String,
            operation = CacheMaintenanceOperation.InvalidateEntry,
            result = CacheMaintenanceResult.Success,
            durationNanos = 40,
        )
        telemetry.maintenance(operation)
        assertTrue(meters.find(MAINTENANCE_AFFECTED_ENTRIES).meters().isEmpty())
        telemetry.maintenance(operation.copy(affectedEntries = 2))
        telemetry.maintenance(operation.copy(affectedEntries = 3))

        assertEquals(3.0, meters.get(MAINTENANCE_TOTAL).tag("operation", "invalidate_entry").counter().count())
        assertEquals(3L, meters.get(MAINTENANCE_DURATION).timer().count())
        assertEquals(5.0, meters.get(MAINTENANCE_AFFECTED_ENTRIES).counter().count())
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
