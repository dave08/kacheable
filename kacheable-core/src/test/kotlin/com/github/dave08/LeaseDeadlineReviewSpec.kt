package com.github.dave08

import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.LoadConcurrencySettings
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.internal.CacheLoadCoordinator
import com.github.dave08.kacheable.internal.LoadAttempt
import com.github.dave08.kacheable.internal.OperationObservation
import com.github.dave08.kacheable.store.AdmissionAwareDistributedSingleFlightStore
import com.github.dave08.kacheable.store.DistributedLoadLease
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import com.github.dave08.kacheable.store.KacheableStore
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.aroundEachTest
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

val LeaseDeadlineReviewSpec by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false)
        .aroundEachTest { action -> withTimeout(5.seconds) { action() } },
) {
    test("a positive sub-millisecond build policy still creates a Redis-compatible lease duration") {
        val policy = CacheLoadCoordinator(
            CacheResilienceConfig(
                executionTimeout = 1.nanoseconds,
                coordinationTimeout = 1.nanoseconds,
                cleanupTimeout = 1.nanoseconds,
            ),
            LoadConcurrencySettings(),
        ).resilienceFor(null)

        val lease = LoadAttempt(policy, OperationObservation.noop()).lockLease

        assertEquals(1L, lease.inWholeMilliseconds, "Redis PX requires at least one millisecond")
    }

    test("an ambiguous Redis acquisition uses the short legacy cap as its maximum lease") {
        val store = LegacyCleanupDeadlineStore(loseAcquireResponse = true)
        val cache = Kacheable(
            store,
            defaultResilience = CacheResilienceConfig(
                singleFlight = SingleFlightMode.Redis,
                loadTimeout = 100.milliseconds,
            ),
        )

        assertFailsWith<TimeoutCancellationException> {
            cache.cache("legacy-short-lease", 1) { error("Redis acquisition never returned") }
        }
        assertEquals(100.milliseconds, store.requestedLease)
    }

    test("infinite execution still uses a finite legacy cap for the actual Redis lease") {
        val store = LegacyCleanupDeadlineStore(cleanupDelay = Duration.ZERO)
        val cache = Kacheable(
            store,
            defaultResilience = CacheResilienceConfig(
                singleFlight = SingleFlightMode.Redis,
                loadTimeout = 5.minutes,
                executionTimeout = Duration.INFINITE,
            ),
        )

        assertEquals("loaded", cache.cache("legacy-capped-infinite-execution", 1) { "loaded" })
        assertEquals(5.minutes, store.requestedLease)
    }

    test("without a shorter legacy cap the Redis lease covers all independent finite budgets") {
        val independent = CacheResilienceConfig(
            executionTimeout = 2.seconds,
            coordinationTimeout = 3.seconds,
            cleanupTimeout = 1.seconds,
        )
        for (legacy in listOf(null, 10.seconds)) {
            val policy = CacheLoadCoordinator(
                independent.copy(loadTimeout = legacy),
                LoadConcurrencySettings(),
            ).resilienceFor(null)

            assertEquals(6.seconds, LoadAttempt(policy, OperationObservation.noop()).lockLease)
        }
    }

    testFixture { LegacyCleanupDeadlineStore() } asContextForEach {
        test("legacy load timeout still includes terminal Redis cleanup after a successful publication") {
            val cache = Kacheable(
                this,
                defaultResilience = CacheResilienceConfig(
                    singleFlight = SingleFlightMode.Redis,
                    loadTimeout = 100.milliseconds,
                    executionTimeout = 1.seconds,
                    cleanupTimeout = 1.seconds,
                ),
            )

            assertFailsWith<TimeoutCancellationException> {
                cache.cache<String>("legacy-cleanup-deadline", 1) { "published" }
            }

            assertTrue(cleanupFinished, "Bounded non-cancellable cleanup must finish despite the legacy timer")
            assertEquals("published", cache.cache<String>("legacy-cleanup-deadline", 1) { error("Expected the published value") })
        }
    }
}

private class LegacyCleanupDeadlineStore(
    backing: KacheableStore = InMemoryKacheableStore(),
    private val cleanupDelay: Duration = 200.milliseconds,
    private val loseAcquireResponse: Boolean = false,
) : KacheableStore by backing, AdmissionAwareDistributedSingleFlightStore {
    var requestedLease: Duration? = null
        private set
    var cleanupFinished = false
        private set

    override suspend fun tryAcquireDistributedLoadLease(key: String, lockLease: Duration): DistributedLoadLease {
        requestedLease = lockLease
        if (loseAcquireResponse) awaitCancellation()
        return object : DistributedLoadLease {
            override suspend fun release() {
                delay(cleanupDelay)
                cleanupFinished = true
            }
        }
    }

    override suspend fun <R> runWithDistributedSingleFlight(
        key: String,
        lockLease: Duration,
        waitTimeout: Duration,
        pollInterval: Duration,
        readCached: suspend () -> R?,
        loadAndSave: suspend () -> R,
    ): R = error("Expected core-controlled lease ownership")
}
