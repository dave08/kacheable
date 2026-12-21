package com.github.dave08

import com.github.dave08.kacheable.CacheEvent
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.CacheWaitReason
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
        val telemetry = CacheRecorder()
        val cache = Kacheable(
            store = CallbackDistributedStore(),
            defaultResilience = CacheResilienceConfig(singleFlight = SingleFlightMode.Redis),
        )

        withTestSpan(telemetry) { assertEquals("value", cache.cache("redis-fallback-wait", 1) { "value" }) }

        val stages = telemetry.events
        val started = stages.filterIsInstance<CacheEvent.WaitStarted>()
            .single { it.reason == CacheWaitReason.RedisSingleFlight }
        val completed = stages.filterIsInstance<CacheEvent.WaitCompleted>()
            .single { it.reason == CacheWaitReason.RedisSingleFlight }
        assertEquals(started.role, completed.role)
        assertEquals(stages.count { it is CacheEvent.WaitStarted }, stages.count { it is CacheEvent.WaitCompleted })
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
