package com.github.dave08

import com.github.dave08.kacheable.CacheEvent
import com.github.dave08.kacheable.CacheOutcome
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.CacheResilienceResult
import com.github.dave08.kacheable.CacheResilienceStage
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.internal.CacheLoadTimeoutException
import com.github.dave08.kacheable.keyPart
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.AdmissionAwareDistributedSingleFlightStore
import com.github.dave08.kacheable.store.DistributedLoadLease
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import com.github.dave08.kacheable.store.KacheableStore
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

val RedisCleanupDeadlineSpec by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    for (loaderTimesOut in listOf(false, true)) {
        test("${if (loaderTimesOut) "timed out" else "successful"} Redis loader frees admission before stalled cleanup ends") {
            withTimeout(5.seconds) {
                coroutineScope {
                    val cleanupStarted = CompletableDeferred<Unit>()
                    val finishCleanup = CompletableDeferred<Unit>()
                    val store = CleanupLeaseStore(onRelease = { number ->
                        if (number == 1) {
                            cleanupStarted.complete(Unit)
                            finishCleanup.await()
                        }
                    })
                    val cache = Kacheable(store, defaultResilience = cleanupResilience(
                        execution = 80.milliseconds, cleanup = 2.seconds, maxConcurrent = 1,
                    ))
                    val first = async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching {
                            cache.cache("cleanup-capacity", 1) {
                                if (loaderTimesOut) awaitCancellation()
                                "first"
                            }
                        }
                    }
                    try {
                        cleanupStarted.await()
                        assertEquals("second", withTimeout(500.milliseconds) {
                            cache.cache("cleanup-capacity", 2) { "second" }
                        })
                        assertFalse(first.isCompleted, "The first invocation must still be inside lease cleanup")
                    } finally {
                        finishCleanup.complete(Unit)
                    }
                    val result = first.await()
                    if (loaderTimesOut) assertIs<CacheLoadTimeoutException>(result.exceptionOrNull())
                    else assertEquals("first", result.getOrThrow())
                }
            }
        }
    }

    test("a cleanup failure preserves a successful value") {
        val telemetry = CacheRecorder()
        val store = CleanupLeaseStore(onRelease = { throw IllegalArgumentException("cleanup failed") })
        val cache = Kacheable(store, defaultResilience = cleanupResilience())
        withTestSpan(telemetry) { assertEquals("loaded", cache.cache("cleanup-failure", 1) { "loaded" }) }
        val operation = telemetry.operations.single { it.cacheName == "cleanup-failure" }
        assertEquals(
            CacheEvent.ResilienceFailure(CacheResilienceStage.Cleanup, CacheResilienceResult.Failure),
            operation.events.filterIsInstance<CacheEvent.ResilienceFailure>().single(),
        )
        assertEquals(CacheOutcome.Loaded, operation.outcome)
    }

    test("a cleanup failure preserves the original loader failure") {
        val store = CleanupLeaseStore(onRelease = { throw IllegalArgumentException("cleanup failed") })
        val cache = Kacheable(store, defaultResilience = cleanupResilience())
        val original = IllegalStateException("loader failed")
        val failure = runCatching { cache.cache<String>("cleanup-failure", 2) { throw original } }.exceptionOrNull()
        assertIs<IllegalStateException>(failure)
        assertEquals(original.message, failure.message)
    }

    test("all selected-entry leases share one cleanup budget") {
        withTimeout(5.seconds) {
            val store = CleanupLeaseStore(onRelease = { delay(120.milliseconds) })
            val telemetry = CacheRecorder()
            val cache = Kacheable(
                store, defaultResilience = cleanupResilience(cleanup = 200.milliseconds),
            )
            val id = keyPart<Int>("id")
            val values = cacheKey("cleanup-batch", returns<String>(), exact(id))
            withTestSpan(telemetry) {
                assertEquals(mapOf(1 to "v1", 2 to "v2", 3 to "v3"), cache.cache(values.many(1, 2, 3)) { keys, _ ->
                    keys.associateWith { "v$it" }
                })
            }
            assertEquals(3, store.acquiredLeases)
            assertEquals(2, store.releaseCalls, "A fresh cleanup timeout per lease would attempt all three releases")
            val operation = telemetry.operations.single { it.cacheName == "cleanup-batch" }
            assertEquals(
                CacheEvent.ResilienceFailure(CacheResilienceStage.Cleanup, CacheResilienceResult.Timeout),
                operation.events.filterIsInstance<CacheEvent.ResilienceFailure>().single(),
            )
        }
    }

    test("cancellation at lease ownership return still cleans the captured lease") {
        val cancelled = CancellationException("cancelled at ownership return")
        val store = CleanupLeaseStore(onAcquire = { _, _, _ ->
            currentCoroutineContext()[Job]!!.cancel(cancelled)
        })
        val cache = Kacheable(store, defaultResilience = cleanupResilience())
        val failure = runCatching { cache.cache<String>("cleanup-handoff", 1) { error("loader must not run") } }
            .exceptionOrNull()
        assertIs<CancellationException>(failure)
        assertEquals(1, store.releaseCalls, "Ownership must be retained before timed acquisition returns")
    }

    test("stalled acquisition releases admission and abandoned fake lease expires before retry") {
        withTimeout(5.seconds) {
            coroutineScope {
                val acquired = CompletableDeferred<Unit>()
                var firstExpiry: TimeSource.Monotonic.ValueTimeMark? = null
                var firstKey: String? = null
                var acquisitionCalls = 0
                val durations = mutableListOf<Duration>()
                val delegate = InMemoryKacheableStore()
                val store = object : KacheableStore by delegate, AdmissionAwareDistributedSingleFlightStore {
                    override suspend fun tryAcquireDistributedLoadLease(key: String, lockLease: Duration): DistributedLoadLease? {
                        durations.add(lockLease)
                        acquisitionCalls++
                        if (firstKey == null) {
                            firstKey = key
                            firstExpiry = TimeSource.Monotonic.markNow() + lockLease
                            acquired.complete(Unit)
                            // The server has acquired the lock, but its response is lost. Only TTL can recover it.
                            awaitCancellation()
                        }
                        if (key == firstKey && firstExpiry!!.hasNotPassedNow()) return null
                        return object : DistributedLoadLease { override suspend fun release() = Unit }
                    }

                    override suspend fun <R> runWithDistributedSingleFlight(
                        key: String, lockLease: Duration, waitTimeout: Duration, pollInterval: Duration,
                        readCached: suspend () -> R?, loadAndSave: suspend () -> R,
                    ): R = error("The lease path must be used")
                }
                val cache = Kacheable(store, defaultResilience = cleanupResilience(
                    execution = 100.milliseconds, coordination = 80.milliseconds,
                    cleanup = 50.milliseconds, maxConcurrent = 1,
                ))
                val first = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { cache.cache<String>("cleanup-expiry", 1) { error("loader must not run") } }
                }
                acquired.await()
                assertIs<CacheLoadTimeoutException>(first.await().exceptionOrNull())
                assertEquals("other", cache.cache("cleanup-expiry", 2) { "other" })
                assertTrue(durations.all { it.isFinite() && it.isPositive() })
                assertTrue(firstExpiry!!.hasNotPassedNow(), "The fake orphan should still be protected by its lease")
                delay((-firstExpiry!!.elapsedNow()).coerceAtLeast(Duration.ZERO) + 10.milliseconds)
                assertEquals("recovered", cache.cache("cleanup-expiry", 1) { "recovered" })
                assertTrue(acquisitionCalls >= 3)
            }
        }
    }
}

private fun cleanupResilience(
    execution: Duration = 1.seconds,
    coordination: Duration = 1.seconds,
    cleanup: Duration = 100.milliseconds,
    maxConcurrent: Int? = null,
) = CacheResilienceConfig(
    singleFlight = SingleFlightMode.Redis,
    executionTimeout = execution,
    coordinationTimeout = coordination,
    cleanupTimeout = cleanup,
    maxConcurrentLoads = maxConcurrent,
)

private class CleanupLeaseStore(
    delegate: KacheableStore = InMemoryKacheableStore(),
    private val onAcquire: suspend (String, Duration, Int) -> Unit = { _, _, _ -> },
    private val onRelease: suspend (Int) -> Unit = {},
) : KacheableStore by delegate, AdmissionAwareDistributedSingleFlightStore {
    var acquiredLeases = 0
        private set
    var releaseCalls = 0
        private set

    override suspend fun tryAcquireDistributedLoadLease(key: String, lockLease: Duration): DistributedLoadLease {
        val number = ++acquiredLeases
        onAcquire(key, lockLease, number)
        return object : DistributedLoadLease {
            override suspend fun release() {
                releaseCalls++
                onRelease(number)
            }
        }
    }

    override suspend fun <R> runWithDistributedSingleFlight(
        key: String, lockLease: Duration, waitTimeout: Duration, pollInterval: Duration,
        readCached: suspend () -> R?, loadAndSave: suspend () -> R,
    ): R = error("The lease path must be used")
}
