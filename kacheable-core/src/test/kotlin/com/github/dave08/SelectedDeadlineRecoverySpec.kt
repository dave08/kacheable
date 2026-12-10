package com.github.dave08

import com.github.dave08.kacheable.CacheMissPolicy
import com.github.dave08.kacheable.CacheRefreshPolicy
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.CacheResilienceMetric
import com.github.dave08.kacheable.CacheResilienceResult
import com.github.dave08.kacheable.CacheResilienceStage
import com.github.dave08.kacheable.InMemoryCacheTelemetry
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.internal.CacheLoadTimeoutException
import com.github.dave08.kacheable.keyPart
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import com.github.dave08.kacheable.store.KacheableStore
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.aroundEachTest
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val SelectedDeadlineRecoverySpec by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false)
        .aroundEachTest { action -> withTimeout(5.seconds) { action() } },
) {
    test("selected Local join reports one expired coordination budget and retains completed entries") {
        coroutineScope {
            val key = cacheKey("selected-wait", returns<String>(), exact(keyPart<Int>("id")))
            val telemetry = InMemoryCacheTelemetry()
            val cache = Kacheable(
                InMemoryKacheableStore(),
                telemetry = telemetry,
                defaultResilience = CacheResilienceConfig(
                    singleFlight = SingleFlightMode.Local,
                    executionTimeout = 2.seconds,
                    coordinationTimeout = 100.milliseconds,
                ),
            )
            val release = CompletableDeferred<Unit>()
            val owner = async(start = CoroutineStart.UNDISPATCHED) {
                cache.cache(key.many(1, 2, 3)) { keys, _ ->
                    release.await()
                    keys.associateWith { "owned by another call" }
                }
            }

            try {
                val result = cache.cache(key.many(1, 2, 3, 4), missPolicy = CacheMissPolicy.load {
                    check(it is CacheLoadTimeoutException)
                    "fallback"
                }) { keys, _ ->
                    assertEquals(listOf(4), keys)
                    mapOf(4 to "completed")
                }
                assertEquals(mapOf(1 to "fallback", 2 to "fallback", 3 to "fallback", 4 to "completed"), result)

                val series = telemetry.snapshot()["selected-wait"].single()
                val timeout = CacheResilienceMetric(CacheResilienceStage.Coordination, CacheResilienceResult.Timeout)
                assertEquals(1L, series.resilienceFailures[timeout])
                assertEquals(0, series.waiters.current)
            } finally {
                release.complete(Unit)
                owner.await()
            }
        }
    }

    test("an owner deadline does not prevent a selected caller from collecting other joined values") {
        coroutineScope {
            val key = cacheKey("selected-owner-timeout", returns<String>(), exact(keyPart<Int>("id")))
            val cache = Kacheable(
                InMemoryKacheableStore(),
                defaultResilience = CacheResilienceConfig(singleFlight = SingleFlightMode.Local),
            )
            val release = CompletableDeferred<Unit>()
            val timedOut = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    cache.cache(key(1)) {
                        release.await()
                        throw CacheLoadTimeoutException("first owner timed out")
                    }
                }
            }
            val successful = async(start = CoroutineStart.UNDISPATCHED) {
                cache.cache(key(2), cacheIf = { false }) {
                    release.await()
                    "success"
                }
            }
            val joiner = async(start = CoroutineStart.UNDISPATCHED) {
                cache.cache(key.many(1, 2), missPolicy = CacheMissPolicy.load {
                    check(it is CacheLoadTimeoutException)
                    "fallback"
                }) { _, _ -> error("Both requested entries already have owners.") }
            }

            release.complete(Unit)
            assertEquals(mapOf(1 to "fallback", 2 to "success"), joiner.await())
            assertEquals("success", successful.await())
            check(timedOut.await().exceptionOrNull() is CacheLoadTimeoutException)
        }
    }

    for (legacy in listOf(false, true)) {
        test("selected refresh with disabled stale recovery stops on the ${if (legacy) "legacy" else "execution"} deadline") {
            val key = cacheKey("selected-refresh", returns<String>(), exact(keyPart<Int>("id")))
            val backend = InMemoryKacheableStore()
            var countReads = false
            var reads = 0
            val store = object : KacheableStore by backend {
                override suspend fun getValues(keys: List<String>): Map<String, String> {
                    if (countReads && ++reads > 2) awaitCancellation()
                    return backend.getValues(keys)
                }
            }
            val timeout = 50.milliseconds
            val resilience = if (legacy) CacheResilienceConfig(loadTimeout = timeout)
            else CacheResilienceConfig(executionTimeout = timeout)
            val cache = Kacheable(store, defaultResilience = resilience)
            cache.cache(key.many(1, 2)) { keys, _ -> keys.associateWith { "cached" } }

            countReads = true
            val result = withTimeout(2.seconds) {
                cache.cache(
                    key.many(1, 2),
                    missPolicy = CacheMissPolicy.load(),
                    refreshPolicy = CacheRefreshPolicy.refreshIf { true },
                ) { _, _ -> awaitCancellation() }
            }

            assertEquals(mapOf(1 to "cached", 2 to "cached"), result)
            assertEquals(2, reads)
        }
    }
}
