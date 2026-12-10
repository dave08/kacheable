package com.github.dave08

import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheDiagnosticStage
import com.github.dave08.kacheable.CacheMissPolicy
import com.github.dave08.kacheable.CacheReadAttempt
import com.github.dave08.kacheable.CacheRefreshPolicy
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.InMemoryCacheTelemetry
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.blocking.BlockingKacheable
import com.github.dave08.kacheable.blocking.cache
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.keyPart
import com.github.dave08.kacheable.persistentSnapshot
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration

val ScalarValueLifecycleSpec by testSuite {
    test("scalar misses only re-read after a configured snapshot and always recheck local admission") {
        val telemetry = InMemoryCacheTelemetry(recentEventCapacity = 64)
        val snapshotName = "scalar-with-snapshot"
        val cache = Kacheable(
            InMemoryKacheableStore(),
            configs = mapOf(snapshotName to CacheConfig(snapshotName, snapshot = persistentSnapshot(flushInterval = Duration.ZERO))),
            defaultResilience = CacheResilienceConfig(singleFlight = SingleFlightMode.Local, maxConcurrentLoads = 1),
            telemetry = telemetry,
        )
        val typed = cacheKey("typed-scalar", returns<String>(), exact(keyPart<Int>("id")))
        val snapshotted = cacheKey(snapshotName, returns<String>(), exact(keyPart<Int>("id")))

        assertEquals("raw", cache.cache("raw-scalar", 1) { "raw" })
        assertEquals("typed", cache.cache(typed(1)) { "typed" })
        assertEquals("snapshot", cache.cache(snapshotted(1)) { "snapshot" })

        val attempts = telemetry.recentEvents()
            .mapNotNull { event ->
                (event.stage as? CacheDiagnosticStage.StorageRead)?.let { event.context.cacheName to it.attempt }
            }
            .groupBy({ it.first }, { it.second })
        val withoutSnapshot = listOf(CacheReadAttempt.Hot, CacheReadAttempt.SingleFlightRecheck)
        assertEquals(withoutSnapshot, attempts["raw-scalar"])
        assertEquals(withoutSnapshot, attempts["typed-scalar"])
        assertEquals(
            listOf(CacheReadAttempt.Hot, CacheReadAttempt.AfterSnapshot, CacheReadAttempt.SingleFlightRecheck),
            attempts[snapshotName],
        )
    }

    test("blocking ordinary cache treats a stored null placeholder as a cache hit") {
        val store = InMemoryBlockingKacheableStore()
        val cacheName = "blocking-null-hit"
        val cache = BlockingKacheable(
            store,
            configs = mapOf(cacheName to CacheConfig(cacheName, nullPlaceholder = "<null>")),
        )
        val nullableValue = cacheKey(cacheName, returns<String?>(), exact(keyPart<Int>("id")))
        var loads = 0

        val first = cache.cache(nullableValue(1)) {
            loads++
            null
        }
        val second = cache.cache(nullableValue(1)) {
            loads++
            "unexpected"
        }

        assertNull(first)
        assertNull(second)
        assertEquals(1, loads)
    }

    test("configured null placeholder still respects suspending storeResultIf") {
        val store = InMemoryKacheableStore()
        val cacheName = "suspending-rejected-null"
        val cache = Kacheable(
            store,
            configs = mapOf(cacheName to CacheConfig(cacheName, nullPlaceholder = "<null>")),
        )
        val nullableValue = cacheKey(cacheName, returns<String?>(), exact(keyPart<Int>("id")))

        val result = cache.cache(
            nullableValue(1),
            missPolicy = CacheMissPolicy.load(),
            refreshPolicy = CacheRefreshPolicy.neverRefresh(),
            storeResultIf = { false },
        ) { null }

        assertNull(result)
        assertNull(store.map["$cacheName:1"])
    }

    test("configured null placeholder still respects blocking cacheIf") {
        val store = InMemoryBlockingKacheableStore()
        val cacheName = "blocking-rejected-null"
        val cache = BlockingKacheable(
            store,
            configs = mapOf(cacheName to CacheConfig(cacheName, nullPlaceholder = "<null>")),
        )
        val nullableValue = cacheKey(cacheName, returns<String?>(), exact(keyPart<Int>("id")))

        val result = cache.cache(nullableValue(1), cacheIf = { false }) { null }

        assertNull(result)
        assertNull(store.map["$cacheName:1"])
    }

    test("nullable failure fallback may deliberately return null") {
        val cacheName = "nullable-failure-fallback"
        val cache = Kacheable(InMemoryKacheableStore())
        val nullableValue = cacheKey(cacheName, returns<String?>(), exact(keyPart<Int>("id")))

        val result = cache.cache(
            nullableValue(1),
            missPolicy = CacheMissPolicy.load(fallbackOnFailure = { null }),
        ) {
            error("load failed")
        }

        assertNull(result)
    }
}
