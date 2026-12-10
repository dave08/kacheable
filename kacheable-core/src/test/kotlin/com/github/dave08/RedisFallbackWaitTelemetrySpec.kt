package com.github.dave08

import com.github.dave08.kacheable.CacheDiagnosticStage
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.CacheWaitReason
import com.github.dave08.kacheable.InMemoryCacheTelemetry
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.store.DistributedSingleFlightStore
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import com.github.dave08.kacheable.store.KacheableStore
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.time.Duration

val RedisFallbackWaitTelemetrySpec by testSuite {
    test("Redis fallback wait starts and completes with a matching role when its loader executes") {
        val telemetry = InMemoryCacheTelemetry(recentEventCapacity = 20)
        val cache = Kacheable(
            store = CallbackDistributedStore(),
            defaultResilience = CacheResilienceConfig(singleFlight = SingleFlightMode.Redis),
            telemetry = telemetry,
        )

        assertEquals("value", cache.cache("redis-fallback-wait", 1) { "value" })

        val stages = telemetry.recentEvents().map { it.stage }
        val started = stages.filterIsInstance<CacheDiagnosticStage.LoadWaitStarted>()
            .single { it.reason == CacheWaitReason.RedisSingleFlight }
        val completed = stages.filterIsInstance<CacheDiagnosticStage.LoadWait>()
            .single { it.reason == CacheWaitReason.RedisSingleFlight }
        assertEquals(started.role, completed.role)
        assertEquals(0, telemetry.snapshot()["redis-fallback-wait"].single().waiters.current)
    }
}

private class CallbackDistributedStore(
    delegate: KacheableStore = InMemoryKacheableStore(),
) : KacheableStore by delegate, DistributedSingleFlightStore {
    override suspend fun <R> runWithDistributedSingleFlight(
        key: String,
        lockLease: Duration,
        waitTimeout: Duration,
        pollInterval: Duration,
        readCached: suspend () -> R?,
        loadAndSave: suspend () -> R,
    ): R = readCached() ?: loadAndSave()
}
