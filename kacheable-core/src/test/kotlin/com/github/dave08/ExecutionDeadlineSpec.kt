package com.github.dave08

import com.github.dave08.kacheable.CacheConfig
import com.github.dave08.kacheable.CacheMissPolicy
import com.github.dave08.kacheable.CacheResilienceConfig
import com.github.dave08.kacheable.Kacheable
import com.github.dave08.kacheable.LoadConcurrencyConfig
import com.github.dave08.kacheable.LoadConcurrencySettings
import com.github.dave08.kacheable.SingleFlightMode
import com.github.dave08.kacheable.cache
import com.github.dave08.kacheable.cacheKey
import com.github.dave08.kacheable.exact
import com.github.dave08.kacheable.internal.CacheLoadCoordinator
import com.github.dave08.kacheable.internal.CacheLoadTimeoutException
import com.github.dave08.kacheable.keyPart
import com.github.dave08.kacheable.loadConcurrencyGroup
import com.github.dave08.kacheable.returns
import com.github.dave08.kacheable.store.InMemoryKacheableStore
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.aroundEachTest
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val deadlineKey = cacheKey("execution-deadline", returns<String>(), exact(keyPart<Int>("id")))

val ExecutionDeadlineSpec by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false)
        .aroundEachTest { action -> withTimeout(5.seconds) { action() } },
) {
    test("unconfigured deadlines resolve to finite defaults even with bounded admission") {
        val coordinator = CacheLoadCoordinator(
            CacheResilienceConfig(maxConcurrentLoads = 1), LoadConcurrencySettings(),
        )
        val resolved = coordinator.resilienceFor(null)
        assertEquals(1.minutes, resolved.executionTimeout)
        assertEquals(30.seconds, resolved.coordinationTimeout)
        assertEquals(5.seconds, resolved.cleanupTimeout)
    }

    for (mode in listOf(SingleFlightMode.None, SingleFlightMode.Local)) {
        test("$mode execution timeout cancels an unresolved future and permits a successful retry") {
            val future = CompletableFuture<String>()
            val cache = Kacheable(
                InMemoryKacheableStore(),
                defaultResilience = CacheResilienceConfig(
                    singleFlight = mode, maxConcurrentLoads = 1, executionTimeout = 50.milliseconds,
                ),
            )

            assertFailsWith<CacheLoadTimeoutException> { cache.cache(deadlineKey(1)) { future.await() } }
            assertTrue(future.isCancelled)
            assertEquals("recovered", cache.cache(deadlineKey(1)) { "recovered" })
            assertEquals("recovered", cache.cache(deadlineKey(1)) { error("Expected a cache hit") })
        }

        test("$mode cannot publish a value returned after catching execution cancellation") {
            val cache = Kacheable(
                InMemoryKacheableStore(),
                defaultResilience = CacheResilienceConfig(
                    singleFlight = mode, maxConcurrentLoads = 1, executionTimeout = 50.milliseconds,
                ),
            )
            assertFailsWith<CacheLoadTimeoutException> {
                cache.cache(deadlineKey(2)) {
                    try { awaitCancellation() } catch (_: CancellationException) { "too-late" }
                }
            }
            assertEquals("new-owner", cache.cache(deadlineKey(2)) { "new-owner" })
        }
    }

    test("a per-cache resilience override inherits the global execution deadline") {
        val cache = Kacheable(
            InMemoryKacheableStore(),
            defaultResilience = CacheResilienceConfig(executionTimeout = 50.milliseconds),
            configs = mapOf("execution-deadline" to CacheConfig(
                "execution-deadline", resilience = CacheResilienceConfig(singleFlight = SingleFlightMode.Local),
            )),
        )
        assertFailsWith<CacheLoadTimeoutException> { cache.cache(deadlineKey(3)) { awaitCancellation() } }
        assertEquals("retry", cache.cache(deadlineKey(3)) { "retry" })
    }

    test("a finite per-cache execution deadline overrides global unlimited") {
        val cache = Kacheable(
            InMemoryKacheableStore(),
            defaultResilience = CacheResilienceConfig(executionTimeout = Duration.INFINITE),
            configs = mapOf("execution-deadline" to CacheConfig(
                "execution-deadline", resilience = CacheResilienceConfig(executionTimeout = 50.milliseconds),
            )),
        )
        assertFailsWith<CacheLoadTimeoutException> { cache.cache(deadlineKey(4)) { awaitCancellation() } }
    }

    test("explicit per-cache unlimited allows work beyond the global execution deadline") {
        val cache = Kacheable(
            InMemoryKacheableStore(),
            defaultResilience = CacheResilienceConfig(executionTimeout = 20.milliseconds),
            configs = mapOf("execution-deadline" to CacheConfig(
                "execution-deadline", resilience = CacheResilienceConfig(executionTimeout = Duration.INFINITE),
            )),
        )
        assertEquals("finished", cache.cache(deadlineKey(5)) { delay(80.milliseconds); "finished" })
    }

    test("explicit execution unlimited does not disable the legacy timeout") {
        val cache = Kacheable(
            InMemoryKacheableStore(),
            defaultResilience = CacheResilienceConfig(
                executionTimeout = Duration.INFINITE, loadTimeout = 50.milliseconds,
            ),
        )
        assertFailsWith<TimeoutCancellationException> { cache.cache(deadlineKey(6)) { awaitCancellation() } }
    }

    test("admission waiting does not consume the owned execution budget") {
        coroutineScope {
            val group = loadConcurrencyGroup("deadline-admission", LoadConcurrencyConfig(maxConcurrentLoads = 1))
            val id = keyPart<Int>("id")
            val blocker = cacheKey("deadline-blocker", returns<String>(), exact(id), loadConcurrency = group)
            val target = cacheKey("deadline-target", returns<String>(), exact(id), loadConcurrency = group)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val cache = Kacheable(
                InMemoryKacheableStore(),
                defaultResilience = CacheResilienceConfig(executionTimeout = 150.milliseconds, coordinationTimeout = 2.seconds),
                configs = mapOf("deadline-blocker" to CacheConfig(
                    "deadline-blocker", resilience = CacheResilienceConfig(executionTimeout = Duration.INFINITE),
                )),
            )
            val owner = async(start = CoroutineStart.UNDISPATCHED) {
                cache.cache(blocker(1)) { entered.complete(Unit); release.await(); "blocker" }
            }
            entered.await()
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                cache.cache(target(1)) { delay(50.milliseconds); "built" }
            }
            try {
                delay(250.milliseconds)
                assertTrue(!queued.isCompleted, "The queued caller consumed its execution budget before admission")
            } finally { release.complete(Unit) }
            assertEquals("built", queued.await())
            assertEquals("blocker", owner.await())
        }
    }

    test("useful background work survives cancellation of the initiating caller") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val fallbackReturned = CompletableDeferred<String>()
            val store = InMemoryKacheableStore()
            val cache = Kacheable(
                store, backgroundScope = this,
                defaultResilience = CacheResilienceConfig(singleFlight = SingleFlightMode.Local, executionTimeout = 2.seconds),
            )
            val caller = async(start = CoroutineStart.UNDISPATCHED) {
                fallbackReturned.complete(cache.cache(
                    deadlineKey(7), missPolicy = CacheMissPolicy.loadInBackground { "fallback" },
                ) { entered.complete(Unit); release.await(); "useful" })
                awaitCancellation()
            }
            try {
                assertEquals("fallback", fallbackReturned.await())
                entered.await()
                caller.cancelAndJoin()
                release.complete(Unit)
                awaitDeadlineValue(store, "useful")
                assertEquals("useful", cache.cache(deadlineKey(7)) { error("Background build should be cached") })
            } finally {
                release.complete(Unit)
                caller.cancelAndJoin()
            }
        }
    }

    test("background timeout releases capacity and allows retry followed by a cache hit") {
        coroutineScope {
            val future = CompletableFuture<String>()
            val store = InMemoryKacheableStore()
            val cache = Kacheable(
                store, backgroundScope = this,
                defaultResilience = CacheResilienceConfig(
                    singleFlight = SingleFlightMode.Local, maxConcurrentLoads = 1, executionTimeout = 50.milliseconds,
                ),
            )
            assertEquals("fallback", cache.cache(
                deadlineKey(8), missPolicy = CacheMissPolicy.loadInBackground { "fallback" },
            ) { future.await() })
            while (!future.isCancelled) delay(5.milliseconds)
            // A different key must be admitted even while the first attempt finishes its bookkeeping.
            assertEquals("capacity-returned", cache.cache(deadlineKey(9)) { "capacity-returned" })
            assertEquals("retry", cache.cache(deadlineKey(8)) { "retry" })
            assertEquals("retry", cache.cache(deadlineKey(8)) { error("Expected a cache hit") })
        }
    }
}

private suspend fun awaitDeadlineValue(store: InMemoryKacheableStore, value: String) {
    while (store.map.values.none { it == "\"$value\"" }) delay(5.milliseconds)
}
